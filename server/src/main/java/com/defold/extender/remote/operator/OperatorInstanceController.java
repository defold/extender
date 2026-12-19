package com.defold.extender.remote.operator;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.defold.extender.remote.RemoteInstanceController;

import com.defold.extender.remote.operator.TouchApiResponse.Failure;
import com.defold.extender.remote.operator.TouchApiResponse.Kind;
import com.defold.extender.remote.operator.TouchApiResponse.Ok;

/**
 * {@link RemoteInstanceController} backed by an extender operator's touch API (Kubernetes builders scaled from zero).
 *
 * <p>Controlled instances are the router's remote builders that are not {@code alwaysOn}; their
 * {@code instanceId} is the ExtenderBuilder name. {@link #touchInstance} is called before a build is
 * sent; it blocks until the builder is Ready or {@code wait-timeout} passes ({@link TimeoutException},
 * like the GCP controller). Upstream RemoteEngineBuilder logs any exception and sends the request
 * anyway, so waiting only decides how long a build is delayed. While the build runs,
 * {@link #keepInstanceAlive} sends the same touch in the background.
 *
 * <p>Waiting polls with touch, not state: touch is the heartbeat the scaler's idle clock runs on, so
 * a slow wake can't be scaled away mid-start. Builds waiting for the same builder share the polling,
 * so the request rate doesn't grow with their number.
 *
 * <p>Fail-open: if the operator can't answer (unreachable, 5xx, 429, 401) and the builder was seen
 * warm within {@link #FAIL_OPEN_MAX_AGE} (and no newer answer said otherwise), the build proceeds with a
 * WARN. Older knowledge doesn't count — the builder may have idled to zero since — so the build waits
 * like a cold one.
 */
public final class OperatorInstanceController implements RemoteInstanceController {

    /** Failures are logged at most this often per builder (401 once for all builders). */
    static final Duration LOG_INTERVAL = Duration.ofMinutes(1);
    /** Trust a "warm" observation this long; below the operator's default idleTTL (15m). */
    static final Duration FAIL_OPEN_MAX_AGE = Duration.ofMinutes(5);
    private static final Logger log = LoggerFactory.getLogger(OperatorInstanceController.class);
    /** The health report asks its questions about a builder within this time. */
    static final Duration SAME_REPORT = Duration.ofSeconds(1);
    private static final String UNAUTHORIZED_LOG_KEY = "\u0000unauthorized";

    private static final String FAIL_OPEN = "it was warm, proceeding (fail-open)";
    private static final String WAITING = "waiting for it";
    private static final String NOT_WAITING = "builds are sent to it without waiting";

    /** Sleeps for the controller; replaceable in tests. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    /** Timing knobs ({@code extender.operator.controller.*}); {@code waitTimeouts} overrides {@code waitTimeout} per instance id. */
    public record Timing(Duration waitTimeout, Duration pollInterval, Duration stateCacheTtl, Map<String, Duration> waitTimeouts) {
        public Timing {
            Objects.requireNonNull(waitTimeout, "waitTimeout");
            Objects.requireNonNull(pollInterval, "pollInterval");
            Objects.requireNonNull(stateCacheTtl, "stateCacheTtl");
            waitTimeouts = waitTimeouts == null ? Map.of() : Map.copyOf(waitTimeouts);
        }

        public Timing(Duration waitTimeout, Duration pollInterval, Duration stateCacheTtl) {
            this(waitTimeout, pollInterval, stateCacheTtl, Map.of());
        }

        Duration waitTimeoutFor(String instanceId) {
            return waitTimeouts.getOrDefault(instanceId, waitTimeout);
        }
    }

    /**
     * What we know about one builder. {@code state} is null until a request succeeds; {@code seenAt} and
     * {@code answeredAt} are the start and end of the request that returned it. {@code lookupFailedAt} is
     * the end of the latest failed state lookup (null if none), so failures are cached too. Touches don't
     * set it: a build that keeps touching must not keep the health report from asking.
     */
    private record Entry(BuilderState state, long seenAt, long answeredAt, Long lookupFailedAt) {
    }

    /** A touch that was sent at {@code start} and its outcome. */
    private record Touch(long start, TouchApiResponse response) {
    }

    /** Start and end of a state lookup that got no HTTP response. */
    private record Outage(long start, long end) {
    }

    private final TouchApiClient client;
    private final Set<String> controlled;
    private final Timing timing;
    private final LongSupplier nanoTime;
    private final Sleeper sleeper;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Map<String, Long> lastLogged = new ConcurrentHashMap<>();
    /** One lock per builder, so concurrent health reports share a state lookup. */
    private final Map<String, Object> lookupLocks = new ConcurrentHashMap<>();
    private final Map<String, Long> lastAskedAt = new ConcurrentHashMap<>();
    private final Map<String, Touch> lastTouches = new ConcurrentHashMap<>();
    /** Builders with a keep-alive that isn't answered yet. */
    private final Set<String> keepAlivesInFlight = ConcurrentHashMap.newKeySet();
    private final Executor keepAliveExecutor;
    /** The latest state lookup that got no HTTP response; null if none. */
    private volatile Outage outage;
    /** Start of the latest request that got any HTTP response; null if none. */
    private volatile Long operatorAnsweredAt;

    public OperatorInstanceController(TouchApiClient client, Set<String> controlledInstanceIds, Timing timing) {
        this(client, controlledInstanceIds, timing, System::nanoTime, d -> Thread.sleep(d),
                Thread::startVirtualThread);
    }

    OperatorInstanceController(TouchApiClient client, Set<String> controlledInstanceIds, Timing timing,
            LongSupplier nanoTime, Sleeper sleeper) {
        this(client, controlledInstanceIds, timing, nanoTime, sleeper, Runnable::run);
    }

    OperatorInstanceController(TouchApiClient client, Set<String> controlledInstanceIds, Timing timing,
            LongSupplier nanoTime, Sleeper sleeper, Executor keepAliveExecutor) {
        this.client = Objects.requireNonNull(client, "client");
        this.controlled = Set.copyOf(controlledInstanceIds);
        this.timing = Objects.requireNonNull(timing, "timing");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
        this.keepAliveExecutor = Objects.requireNonNull(keepAliveExecutor, "keepAliveExecutor");
        for (String id : controlled) {
            if (!TouchApiClient.validName(id)) {
                throw new IllegalArgumentException("instance id '" + id + "' is not a DNS-1123 label (ExtenderBuilder name)");
            }
        }
    }

    @Override
    public boolean isInstanceControlled(String instanceId) {
        // Set.copyOf().contains(null) throws; the health report asks for platforms without an id too.
        return instanceId != null && controlled.contains(instanceId);
    }

    @Override
    public void touchInstance(String instanceId) throws InterruptedException, TimeoutException {
        if (!isInstanceControlled(instanceId)) {
            return;
        }
        long start = nanoTime.getAsLong();
        long deadline = start + timing.waitTimeoutFor(instanceId).toNanos();
        Touch touch = null;
        while (true) {
            Touch latest = lastTouches.get(instanceId);
            boolean sentByOther = touch != null && latest != null && latest.start() - touch.start() > 0;
            touch = sentByOther ? latest : touch(instanceId);
            TouchApiResponse response = touch.response();
            Duration wait = timing.pollInterval();
            if (response instanceof Ok ok) {
                // a newer request may have been answered Waking already
                if (ok.state().warm() && !knownNotWarm(instanceId)) {
                    return;
                }
            } else if (response instanceof Failure failure) {
                if (!failure.kind().transientFailure()) {
                    // 404/other rejection: retrying can't help, and upstream would log an exception
                    // with a stack trace and proceed anyway.
                    logFailure(instanceId, failure, NOT_WAITING);
                    return;
                }
                // Decided now, not before the loop: a Waking/Draining answer during this wait cancels it.
                boolean warm = recentlyWarm(instanceId, touch.start());
                logFailure(instanceId, failure, warm ? FAIL_OPEN : WAITING);
                if (warm) {
                    return; // fail-open: the builder was serving moments ago
                }
                wait = failure.retryAfter().filter(d -> d.compareTo(timing.pollInterval()) > 0).orElse(wait);
            }
            long now = nanoTime.getAsLong();
            if (now - deadline >= 0) {
                throw new TimeoutException("builder '" + instanceId + "' not ready after "
                        + Duration.ofNanos(now - start).toSeconds() + "s (" + lastSeen(instanceId, response) + ")");
            }
            Duration remaining = Duration.ofNanos(deadline - now);
            sleeper.sleep(wait.compareTo(remaining) < 0 ? wait : remaining);
        }
    }

    @Override
    public void keepInstanceAlive(String instanceId) {
        if (!isInstanceControlled(instanceId)) {
            return;
        }
        // In the background: an operator that doesn't answer would cost the build a read timeout each time.
        if (keepAlivesInFlight.add(instanceId)) {
            keepAliveExecutor.execute(() -> {
                try {
                    if (touch(instanceId).response() instanceof Failure failure) {
                        logFailure(instanceId, failure, "keep-alive failed");
                    }
                } finally {
                    keepAlivesInFlight.remove(instanceId);
                }
            });
        }
    }

    @Override
    public boolean tryTouchInstance(String instanceId) {
        if (!isInstanceControlled(instanceId)) {
            return true;
        }
        Touch touch = touch(instanceId);
        if (touch.response() instanceof Ok ok) {
            return ok.state().warm() && !knownNotWarm(instanceId);
        }
        Failure failure = (Failure) touch.response();
        if (!failure.kind().transientFailure()) {
            logFailure(instanceId, failure, NOT_WAITING);
            return true;
        }
        boolean warm = recentlyWarm(instanceId, touch.start());
        logFailure(instanceId, failure, warm ? FAIL_OPEN : WAITING);
        return warm;
    }

    private Touch touch(String instanceId) {
        long requestStart = nanoTime.getAsLong();
        TouchApiResponse response = client.touch(instanceId);
        if (response instanceof Ok ok) {
            remember(instanceId, ok.state(), requestStart);
        }
        noteAnswer(response, requestStart);
        Touch touch = new Touch(requestStart, response);
        lastTouches.merge(instanceId, touch, (old, fresh) -> fresh.start() - old.start() >= 0 ? fresh : old);
        return touch;
    }

    @Override
    public boolean isInstanceRunning(String instanceId) {
        return phase(instanceId) == Phase.READY;
    }

    @Override
    public boolean isInstanceSuspended(String instanceId) {
        return phase(instanceId) == Phase.COLD;
    }

    @Override
    public boolean isInstanceSuspending(String instanceId) {
        return phase(instanceId) == Phase.DRAINING;
    }

    @Override
    public boolean isInstanceStarting(String instanceId) {
        return phase(instanceId) == Phase.WAKING;
    }

    /**
     * Phase for the health report, which asks up to four questions per builder in a row: at most one
     * request per state-cache-ttl, successful or not. If the operator can't answer, the last phase seen
     * within {@link #FAIL_OPEN_MAX_AGE}; otherwise null (unknown → every isInstance* is false).
     */
    private Phase phase(String instanceId) {
        if (!isInstanceControlled(instanceId)) {
            return null;
        }
        synchronized (lookupLocks.computeIfAbsent(instanceId, id -> new Object())) {
            long now = nanoTime.getAsLong();
            long ttl = timing.stateCacheTtl().toNanos();
            Long askedAt = lastAskedAt.put(instanceId, now);
            if (askedAt != null && now - askedAt < SAME_REPORT.toNanos()) {
                // Don't change the answer between two questions of one report: "not suspended" while
                // Draining and "not running" once Cold would add up to unreachable.
                ttl += SAME_REPORT.toNanos();
            }
            Entry entry = entries.get(instanceId);
            if (entry != null && entry.state() != null && now - entry.answeredAt() < ttl) {
                return effectivePhase(entry.state());
            }
            // Don't pay a connect/read timeout for every builder in every health report.
            if (entry != null && entry.lookupFailedAt() != null && now - entry.lookupFailedAt() < ttl
                    || operatorRecentlyUnreachable(now)) {
                return recentPhase(entry, now);
            }
            TouchApiResponse response = client.state(instanceId);
            noteAnswer(response, now);
            if (response instanceof Ok ok) {
                remember(instanceId, ok.state(), now);
                return effectivePhase(ok.state());
            }
            Failure failure = (Failure) response;
            lookupFailed(instanceId, failure, now);
            logFailure(instanceId, failure, "the health report uses its last known phase");
            return recentPhase(entries.get(instanceId), now);
        }
    }

    private static Phase recentPhase(Entry entry, long now) {
        if (entry == null || entry.state() == null || now - entry.seenAt() >= FAIL_OPEN_MAX_AGE.toNanos()) {
            return null;
        }
        return effectivePhase(entry.state());
    }

    private static Phase effectivePhase(BuilderState state) {
        return state.alwaysOn() ? Phase.READY : state.phase();
    }

    private boolean knownNotWarm(String instanceId) {
        Entry entry = entries.get(instanceId);
        return entry != null && entry.state() != null && !entry.state().warm();
    }

    private boolean recentlyWarm(String instanceId, long now) {
        Entry entry = entries.get(instanceId);
        return entry != null && entry.state() != null && entry.state().warm()
                && now - entry.seenAt() < FAIL_OPEN_MAX_AGE.toNanos();
    }

    /** Records a successful answer unless a newer request already did (last request wins, not last reply). */
    private void remember(String instanceId, BuilderState state, long requestStart) {
        entries.merge(instanceId, new Entry(state, requestStart, nanoTime.getAsLong(), null),
                (old, fresh) -> old.state() != null && fresh.seenAt() - old.seenAt() < 0 ? old : fresh);
    }

    private void lookupFailed(String instanceId, Failure failure, long requestStart) {
        long end = nanoTime.getAsLong();
        Entry unknown = new Entry(null, 0, 0, end);
        entries.merge(instanceId, unknown, (old, fresh) -> failure.kind() == Kind.UNKNOWN_BUILDER
                ? unknown // the operator does answer: it has no such builder anymore
                : new Entry(old.state(), old.seenAt(), old.answeredAt(), end));
        if (failure.kind() == Kind.UNREACHABLE) {
            outage = new Outage(requestStart, end);
        }
    }

    /**
     * Operator-wide: after a state lookup got no HTTP response at all (refused, timeout), further lookups
     * skip the network for one state-cache-ttl, or until a later request is answered. Touches neither
     * skip nor start this: a build keeps polling, and one unanswered touch says little about lookups.
     */
    private boolean operatorRecentlyUnreachable(long now) {
        Outage last = outage;
        Long answered = operatorAnsweredAt;
        return last != null && now - last.end() < timing.stateCacheTtl().toNanos()
                && (answered == null || answered - last.start() < 0);
    }

    private void noteAnswer(TouchApiResponse response, long requestStart) {
        if (response instanceof Failure failure && failure.kind() == Kind.UNREACHABLE) {
            return;
        }
        Long previous = operatorAnsweredAt;
        if (previous == null || requestStart - previous > 0) {
            operatorAnsweredAt = requestStart; // benign race: at worst one extra lookup or one skipped
        }
    }

    private String lastSeen(String instanceId, TouchApiResponse response) {
        if (response instanceof Failure failure) {
            return "operator: " + describe(failure);
        }
        return "last phase " + Optional.ofNullable(entries.get(instanceId)).map(Entry::state)
                .map(s -> s.phase().name()).orElse("unknown");
    }

    private static String describe(Failure failure) {
        return failure.status() == 0 ? failure.detail() : failure.status() + " " + failure.detail();
    }

    private void logFailure(String instanceId, Failure failure, String outcome) {
        if (failure.kind() == Kind.UNAUTHORIZED) {
            // Never the token itself; C1: a fresh token may be rejected until the operator re-reads it.
            if (shouldLog(UNAUTHORIZED_LOG_KEY)) {
                log.error("Extender operator rejected the router's bearer token (401); check the token Secret and"
                        + " its rotation. Treating the operator as unreachable.");
            }
            return;
        }
        if (!shouldLog(instanceId)) {
            return;
        }
        if (!failure.kind().transientFailure()) {
            log.error("Extender operator refused a request for builder '{}' ({}); {}. Check that an ExtenderBuilder"
                    + " with this name exists in the router's namespace.", instanceId, describe(failure), outcome);
        } else {
            log.warn("Extender operator can't answer for builder '{}' ({}); {}", instanceId, describe(failure), outcome);
        }
    }

    /** True at most once per {@link #LOG_INTERVAL} per key. */
    boolean shouldLog(String key) {
        long now = nanoTime.getAsLong();
        long interval = LOG_INTERVAL.toNanos();
        Long previous = lastLogged.get(key);
        if (previous != null && now - previous < interval) {
            return false;
        }
        // Only the thread that installs the new timestamp logs.
        return previous == null ? lastLogged.putIfAbsent(key, now) == null : lastLogged.replace(key, previous, now);
    }

    @Override
    public String toString() {
        return "OperatorInstanceController[" + client + ", controlled=" + controlled + "]";
    }
}
