package com.defold.extender.remote.operator;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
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
 * a slow wake can't be scaled away mid-start. Builds for the same builder share one touch at a time, so
 * a slow operator gets no pile of requests and the polling rate doesn't grow with the number of builds.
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
    private static final String UNAUTHORIZED_LOG_KEY = "\u0000unauthorized";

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
     * The newest definite answer about one builder, from a touch or a state lookup: its state, or null if
     * the operator has no such builder. {@code seenAt} and {@code answeredAt} are the start and end of the request.
     */
    private record Entry(BuilderState state, long seenAt, long answeredAt) {
    }

    /** Start, end and outcome of a touch. */
    private record Touch(long start, long end, TouchApiResponse response) {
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
    /**
     * End of the latest failed state lookup per builder, so failures are cached too. Touches don't set it:
     * a build that keeps touching must not keep the health report from asking.
     */
    private final Map<String, Long> lookupFailedAt = new ConcurrentHashMap<>();
    private final Map<String, Touch> lastTouches = new ConcurrentHashMap<>();
    /** At most one touch per builder at a time; whoever needs one meanwhile takes its outcome. */
    private final Map<String, CompletableFuture<Touch>> touchesInFlight = new ConcurrentHashMap<>();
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
    public void touchInstance(String instanceId) throws InterruptedException, ExecutionException, TimeoutException {
        if (!isInstanceControlled(instanceId)) {
            return;
        }
        long start = nanoTime.getAsLong();
        long deadline = start + timing.waitTimeoutFor(instanceId).toNanos();
        Touch touch = touch(instanceId, null);
        while (!canSend(instanceId, touch)) {
            long now = nanoTime.getAsLong();
            if (now - deadline >= 0) {
                throw new TimeoutException("builder '" + instanceId + "' not ready after "
                        + Duration.ofNanos(now - start).toSeconds() + "s (" + lastSeen(instanceId, touch.response()) + ")");
            }
            long untilNextTouch = touch.end() + pauseAfter(touch.response()).toNanos() - now;
            sleeper.sleep(Duration.ofNanos(Math.max(0, Math.min(untilNextTouch, deadline - now))));
            touch = touch(instanceId, touch);
        }
    }

    @Override
    public boolean tryTouchInstance(String instanceId) throws InterruptedException, ExecutionException {
        return !isInstanceControlled(instanceId) || canSend(instanceId, touch(instanceId, null));
    }

    @Override
    public void keepInstanceAlive(String instanceId) {
        if (!isInstanceControlled(instanceId)) {
            return;
        }
        Touch last = lastTouches.get(instanceId);
        if (last != null && nanoTime.getAsLong() - last.start() < timing.pollInterval().toNanos()) {
            return;
        }
        CompletableFuture<Touch> request = new CompletableFuture<>();
        if (touchesInFlight.putIfAbsent(instanceId, request) != null) {
            return;
        }
        // In the background: an operator that doesn't answer would cost the build a read timeout each time.
        try {
            keepAliveExecutor.execute(() -> {
                if (send(instanceId, null, request).response() instanceof Failure failure) {
                    logFailure(instanceId, failure, "keep-alive failed");
                }
            });
        } catch (RuntimeException | Error e) {
            touchesInFlight.remove(instanceId, request);
            request.completeExceptionally(e);
            throw e;
        }
    }

    /** A touch newer than {@code previous}: the one in flight, the last one another build sent, or an own one. */
    private Touch touch(String instanceId, Touch previous) throws InterruptedException, ExecutionException {
        CompletableFuture<Touch> request = new CompletableFuture<>();
        CompletableFuture<Touch> inFlight = touchesInFlight.putIfAbsent(instanceId, request);
        return inFlight != null ? inFlight.get() : send(instanceId, previous, request);
    }

    private Touch send(String instanceId, Touch previous, CompletableFuture<Touch> request) {
        try {
            Touch touch = lastTouches.get(instanceId);
            if (previous == null || touch.start() - previous.start() <= 0) {
                long start = nanoTime.getAsLong();
                TouchApiResponse response = client.touch(instanceId);
                noteAnswer(instanceId, response, start);
                touch = new Touch(start, nanoTime.getAsLong(), response);
                lastTouches.put(instanceId, touch);
            }
            request.complete(touch);
            return touch;
        } catch (RuntimeException | Error e) {
            request.completeExceptionally(e);
            throw e;
        } finally {
            touchesInFlight.remove(instanceId, request);
        }
    }

    private Duration pauseAfter(TouchApiResponse response) {
        Duration poll = timing.pollInterval();
        return response instanceof Failure failure
                ? failure.retryAfter().filter(d -> d.compareTo(poll) > 0).orElse(poll) : poll;
    }

    /** The newest definite answer decides. Without one since the touch was sent, a recently warm builder fails open. */
    private boolean canSend(String instanceId, Touch touch) {
        Entry known = entries.get(instanceId);
        boolean answered = known != null && known.seenAt() - touch.start() >= 0;
        Failure failure = touch.response() instanceof Failure f ? f : null;
        boolean failOpen = !answered && failure.kind().transientFailure() && recentlyWarm(known, touch.start());
        boolean send = answered ? known.state() == null || known.state().warm()
                // not transient: retrying can't help, and an exception would only be logged with a stack trace
                : failOpen || !failure.kind().transientFailure();
        if (failure != null) {
            logFailure(instanceId, failure, !send ? "waiting for it"
                    : failOpen ? "it was warm, proceeding (fail-open)" : "builds are sent to it without waiting");
        }
        return send;
    }

    @Override
    public boolean isInstanceRunning(String instanceId) {
        return getInstanceState(instanceId) == InstanceState.RUNNING;
    }

    @Override
    public boolean isInstanceSuspended(String instanceId) {
        return getInstanceState(instanceId) == InstanceState.SUSPENDED;
    }

    @Override
    public boolean isInstanceSuspending(String instanceId) {
        return getInstanceState(instanceId) == InstanceState.SUSPENDING;
    }

    @Override
    public boolean isInstanceStarting(String instanceId) {
        return getInstanceState(instanceId) == InstanceState.STARTING;
    }

    @Override
    public InstanceState getInstanceState(String instanceId) {
        BuilderState state = isInstanceControlled(instanceId) ? builderState(instanceId) : null;
        if (state == null) {
            return InstanceState.UNKNOWN;
        }
        return switch (state.alwaysOn() ? Phase.READY : state.phase()) {
            case READY -> InstanceState.RUNNING;
            case COLD -> InstanceState.SUSPENDED;
            case DRAINING -> InstanceState.SUSPENDING;
            case WAKING -> InstanceState.STARTING;
        };
    }

    /**
     * State for the health report: at most one request per state-cache-ttl, successful or not. If the operator
     * can't answer, the last state seen within {@link #FAIL_OPEN_MAX_AGE}; null if unknown.
     */
    private BuilderState builderState(String instanceId) {
        synchronized (lookupLocks.computeIfAbsent(instanceId, id -> new Object())) {
            long now = nanoTime.getAsLong();
            long ttl = timing.stateCacheTtl().toNanos();
            Entry entry = entries.get(instanceId);
            if (entry != null && now - entry.answeredAt() < ttl) {
                return entry.state();
            }
            // Don't pay a connect/read timeout for every builder in every health report.
            Long failedAt = lookupFailedAt.get(instanceId);
            if ((failedAt == null || now - failedAt >= ttl) && !operatorRecentlyUnreachable(now)) {
                lookup(instanceId, now);
                entry = entries.get(instanceId);
            }
            return entry != null && now - entry.seenAt() < FAIL_OPEN_MAX_AGE.toNanos() ? entry.state() : null;
        }
    }

    private void lookup(String instanceId, long start) {
        TouchApiResponse response = client.state(instanceId);
        noteAnswer(instanceId, response, start);
        if (response instanceof Failure failure) {
            long end = nanoTime.getAsLong();
            if (failure.kind() == Kind.UNREACHABLE) {
                outage = new Outage(start, end);
            }
            if (failure.kind() == Kind.UNKNOWN_BUILDER) {
                logFailure(instanceId, failure, "the health report shows it as unreachable");
            } else {
                lookupFailedAt.put(instanceId, end);
                logFailure(instanceId, failure, "the health report uses its last known phase, if it is recent");
            }
        }
    }

    private static boolean recentlyWarm(Entry entry, long now) {
        return entry != null && entry.state() != null && entry.state().warm()
                && now - entry.seenAt() < FAIL_OPEN_MAX_AGE.toNanos();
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

    private void noteAnswer(String instanceId, TouchApiResponse response, long requestStart) {
        if (response instanceof Failure failure && failure.kind() == Kind.UNREACHABLE) {
            return;
        }
        BuilderState state = response instanceof Ok ok ? ok.state() : null;
        if (state != null || ((Failure) response).kind() == Kind.UNKNOWN_BUILDER) {
            // The last request wins, not the last reply.
            entries.merge(instanceId, new Entry(state, requestStart, nanoTime.getAsLong()),
                    (old, fresh) -> fresh.seenAt() - old.seenAt() < 0 ? old : fresh);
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
        switch (failure.kind()) {
            case UNKNOWN_BUILDER -> log.error("Extender operator has no builder '{}' ({}); {}. Check that an ExtenderBuilder"
                    + " with this name exists in the router's namespace.", instanceId, describe(failure), outcome);
            case REJECTED -> log.error("Unexpected answer from the extender operator for builder '{}' ({}); {}",
                    instanceId, describe(failure), outcome);
            default -> log.warn("Extender operator can't answer for builder '{}' ({}); {}",
                    instanceId, describe(failure), outcome);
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
