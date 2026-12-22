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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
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
 * like the GCP controller). RemoteEngineBuilder logs any exception but an interrupt and sends the
 * request anyway, so waiting only decides how long a build is delayed. While the build runs,
 * {@link #keepInstanceAlive} sends the same touch without waiting for it.
 *
 * <p>Waiting polls with touch, not state: touch is the heartbeat the scaler's idle clock runs on, so
 * a slow wake can't be scaled away mid-start. Builds for the same builder share one touch at a time, so
 * a slow operator gets no pile of requests and the polling rate doesn't grow with the number of builds.
 *
 * <p>Fail-open: if the operator can't answer (unreachable, 5xx, 429, 401) and the builder was seen
 * warm within {@link #FAIL_OPEN_MAX_AGE} (and no newer answer said otherwise), the build proceeds
 * and the failure is logged. Older knowledge doesn't count — the builder may have idled to zero since — so the build waits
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
     * the operator has no such builder. {@code seenAt} and {@code answeredAt} say when the request was sent and answered.
     */
    private record Entry(BuilderState state, long seenAt, long answeredAt) {
    }

    /** Start, end and outcome of a touch; {@code response} is null as long as it is in flight. */
    private record Touch(long start, long end, TouchApiResponse response) {
    }

    private static final class PendingTouch extends CompletableFuture<Touch> {
        private final Touch unanswered;

        private PendingTouch(long start) {
            unanswered = new Touch(start, start, null);
        }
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
     * When the next state lookup is due after a failed one, so failures are cached too. Touches don't set it:
     * a build that keeps touching must not keep the health report from asking.
     */
    private final Map<String, Long> nextLookupAt = new ConcurrentHashMap<>();
    private final Map<String, Touch> lastTouches = new ConcurrentHashMap<>();
    /** At most one touch per builder at a time; whoever needs one meanwhile takes its outcome. */
    private final Map<String, PendingTouch> touchesInFlight = new ConcurrentHashMap<>();
    private final Executor touchExecutor;
    public OperatorInstanceController(TouchApiClient client, Set<String> controlledInstanceIds, Timing timing) {
        this(client, controlledInstanceIds, timing, System::nanoTime, d -> Thread.sleep(d),
                Thread::startVirtualThread);
    }

    OperatorInstanceController(TouchApiClient client, Set<String> controlledInstanceIds, Timing timing,
            LongSupplier nanoTime, Sleeper sleeper) {
        this(client, controlledInstanceIds, timing, nanoTime, sleeper, Runnable::run);
    }

    OperatorInstanceController(TouchApiClient client, Set<String> controlledInstanceIds, Timing timing,
            LongSupplier nanoTime, Sleeper sleeper, Executor touchExecutor) {
        this.client = Objects.requireNonNull(client, "client");
        this.controlled = Set.copyOf(controlledInstanceIds);
        this.timing = Objects.requireNonNull(timing, "timing");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
        this.touchExecutor = Objects.requireNonNull(touchExecutor, "touchExecutor");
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
            // In steps, because another request can bring a newer answer during a slow touch or a long Retry-After.
            long step = Math.min(timing.pollInterval().toNanos(), deadline - nanoTime.getAsLong());
            PendingTouch next = touch(instanceId);
            if (touch != null && canSend(instanceId, touch)) {
                return;
            }
            boolean ended = ended(next, step);
            if (ended || touch == null) {
                touch = ended ? next.join() : next.unanswered;
            }
            if (canSend(instanceId, touch)) {
                return;
            }
            long now = nanoTime.getAsLong();
            if (now - deadline >= 0) {
                if (recentlyWarm(entries.get(instanceId))) {
                    logFailure(instanceId, Failure.of(Kind.UNREACHABLE, 0, "no answer within the wait timeout"),
                            "it was warm, proceeding (fail-open)");
                    return;
                }
                throw new TimeoutException("builder '" + instanceId + "' not ready after "
                        + Duration.ofNanos(now - start).toSeconds() + "s (" + lastSeen(instanceId, touch.response()) + ")");
            }
            if (ended) {
                step = Math.min(timing.pollInterval().toNanos(), deadline - now);
                sleeper.sleep(Duration.ofNanos(Math.max(0, Math.min(step, untilNextTouch(touch, now)))));
            }
        }
    }

    private static boolean ended(PendingTouch touch, long nanos) throws InterruptedException {
        try {
            touch.get(nanos, TimeUnit.NANOSECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (ExecutionException e) {
            throw new IllegalStateException(e); // touch() reports every failure as a response
        }
    }

    @Override
    public boolean tryTouchInstance(String instanceId) throws InterruptedException, ExecutionException {
        if (!isInstanceControlled(instanceId)) {
            return true;
        }
        PendingTouch touch = touch(instanceId);
        while (!ended(touch, timing.pollInterval().toNanos())) {
            if (canSend(instanceId, touch.unanswered)) {
                return true;
            }
        }
        return canSend(instanceId, touch.join());
    }

    @Override
    public void keepInstanceAlive(String instanceId) {
        if (!isInstanceControlled(instanceId)) {
            return;
        }
        Touch last = lastTouches.get(instanceId);
        if (last != null && untilNextTouch(last, nanoTime.getAsLong()) > 0) {
            return;
        }
        touch(instanceId).thenAccept(touch -> {
            if (touch.response() instanceof Failure failure) {
                logFailure(instanceId, failure, "keep-alive failed");
            }
        });
    }

    /**
     * The touch that is in flight, the last one if the builder wasn't warm and the next isn't due yet, or a
     * new one. It is sent in the background, so that the end of one build doesn't end the touch that other builds wait for.
     */
    private PendingTouch touch(String instanceId) {
        long start = nanoTime.getAsLong();
        PendingTouch touch = new PendingTouch(start);
        PendingTouch inFlight = touchesInFlight.putIfAbsent(instanceId, touch);
        if (inFlight != null) {
            return inFlight;
        }
        Touch last = lastTouches.get(instanceId);
        boolean warm = last != null && last.response() instanceof Ok ok && ok.state().warm();
        if (last != null && !warm && untilNextTouch(last, start) > 0) {
            touchesInFlight.remove(instanceId, touch);
            touch.complete(last);
            return touch;
        }
        try {
            touchExecutor.execute(() -> {
                // A state lookup can overtake a touch that is still connecting.
                AtomicLong sent = new AtomicLong(start);
                TouchApiResponse response;
                try {
                    response = client.touch(instanceId, () -> sent.set(nanoTime.getAsLong()));
                } catch (RuntimeException | Error e) {
                    response = notSent(e);
                }
                end(instanceId, touch, sent.get(), response);
            });
        } catch (RuntimeException | Error e) {
            end(instanceId, touch, start, notSent(e));
        }
        return touch;
    }

    private static Failure notSent(Throwable e) {
        return Failure.of(Kind.UNREACHABLE, 0, e.toString());
    }

    private void end(String instanceId, PendingTouch touch, long start, TouchApiResponse response) {
        remember(instanceId, response, start);
        Touch ended = new Touch(start, nanoTime.getAsLong(), response);
        lastTouches.put(instanceId, ended);
        touchesInFlight.remove(instanceId, touch);
        touch.complete(ended);
    }

    /** Nanoseconds until the poll interval, or the operator's Retry-After if it is longer, is over. */
    private long untilNextTouch(Touch last, long now) {
        Duration poll = timing.pollInterval();
        Duration pause = last.response() instanceof Failure failure
                ? failure.retryAfter().filter(d -> d.compareTo(poll) > 0).orElse(poll) : poll;
        return last.end() + pause.toNanos() - now;
    }

    /** The newest definite answer decides. Without one since the touch was sent, a recently warm builder fails open. */
    private boolean canSend(String instanceId, Touch touch) {
        Entry known = entries.get(instanceId);
        boolean answered = known != null && known.seenAt() - touch.start() >= 0;
        boolean ready = answered && (known.state() == null || known.state().warm());
        if (!(touch.response() instanceof Failure failure) || answered && known.state() != null) {
            return ready;
        }
        boolean failOpen = !answered && failure.kind().transientFailure() && recentlyWarm(known);
        // Not transient: retrying can't help, and an exception would only be logged with a stack trace.
        boolean send = ready || failOpen || !failure.kind().transientFailure();
        logFailure(instanceId, failure, !send ? "it isn't known to be ready"
                : failOpen ? "it was warm, proceeding (fail-open)" : "builds are sent to it without waiting");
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
            // Don't pay a connect/read timeout in every health report.
            Long next = nextLookupAt.get(instanceId);
            if (next == null || now - next >= 0) {
                lookup(instanceId, now);
                entry = entries.get(instanceId);
            }
            return entry != null && now - entry.seenAt() < FAIL_OPEN_MAX_AGE.toNanos() ? entry.state() : null;
        }
    }

    private void lookup(String instanceId, long start) {
        AtomicLong sent = new AtomicLong(start);
        TouchApiResponse response = client.state(instanceId, () -> sent.set(nanoTime.getAsLong()));
        remember(instanceId, response, sent.get());
        if (response instanceof Failure failure) {
            if (failure.kind() == Kind.UNKNOWN_BUILDER) {
                logFailure(instanceId, failure, "the health report shows it as unreachable");
            } else {
                Duration ttl = timing.stateCacheTtl();
                Duration pause = failure.retryAfter().filter(d -> d.compareTo(ttl) > 0).orElse(ttl);
                nextLookupAt.put(instanceId, nanoTime.getAsLong() + pause.toNanos());
                logFailure(instanceId, failure, "the health report uses its last known phase, if it is recent");
            }
        }
    }

    private boolean recentlyWarm(Entry entry) {
        return entry != null && entry.state() != null && entry.state().warm()
                && nanoTime.getAsLong() - entry.seenAt() < FAIL_OPEN_MAX_AGE.toNanos();
    }

    /** Records a definite answer. The last request wins, not the last reply. */
    private void remember(String instanceId, TouchApiResponse response, long sent) {
        BuilderState state = response instanceof Ok ok ? ok.state() : null;
        if (state != null || ((Failure) response).kind() == Kind.UNKNOWN_BUILDER) {
            entries.merge(instanceId, new Entry(state, sent, nanoTime.getAsLong()),
                    (old, fresh) -> fresh.seenAt() - old.seenAt() < 0 ? old : fresh);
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
            // Never the token itself. A fresh token may be rejected until the operator re-reads it.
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
