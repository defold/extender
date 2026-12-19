package com.defold.extender.remote.operator;

import static com.defold.extender.remote.operator.StubOperator.error;
import static com.defold.extender.remote.operator.StubOperator.ready;
import static com.defold.extender.remote.operator.StubOperator.state;
import static com.defold.extender.remote.operator.StubOperator.waking;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import com.defold.extender.remote.RemoteInstanceController.InstanceState;
import com.defold.extender.remote.operator.StubOperator.Seen;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class OperatorInstanceControllerTest {

    private static final String TOKEN = "e2e-token-0123456789abcdef"; // gitleaks:allow (test fixture)
    private static final String BUILDER = "linux-latest";
    private static final OperatorInstanceController.Timing TIMING = new OperatorInstanceController.Timing(
            Duration.ofMinutes(5), Duration.ofSeconds(2), Duration.ofSeconds(10));

    @TempDir
    Path dir;
    private StubOperator operator;
    private TokenProvider tokens;
    private final List<TouchApiClient> clients = new ArrayList<>();

    /** Fake monotonic time; the controller's "sleep" just moves it forward and is recorded. */
    private long now = 1_000_000_000L;
    private final List<Duration> sleeps = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        operator = new StubOperator();
        tokens = new TokenProvider(Files.writeString(dir.resolve("token"), TOKEN));
    }

    @AfterEach
    void tearDown() throws IOException {
        operator.close();
        for (TouchApiClient c : clients) {
            c.close();
        }
    }

    private OperatorInstanceController controller(URI base, OperatorInstanceController.Timing timing) {
        return controller(base, timing, Duration.ofSeconds(2));
    }

    private OperatorInstanceController controller(URI base, OperatorInstanceController.Timing timing,
            Duration readTimeout) {
        TouchApiClient client = new TouchApiClient(base, tokens, Duration.ofMillis(500), readTimeout);
        clients.add(client);
        return new OperatorInstanceController(client, Set.of(BUILDER, "android"), timing, () -> now, d -> {
            sleeps.add(d);
            now += d.toNanos();
        });
    }

    private OperatorInstanceController controller() {
        return controller(operator.uri(), TIMING);
    }

    private void advance(Duration d) {
        now += d.toNanos();
    }

    private static URI closedPort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return URI.create("http://127.0.0.1:" + s.getLocalPort());
        }
    }

    // --- touch ---

    @Test
    void readyReturnsAfterOneTouchWithBearerToken() throws Exception {
        operator.onTouch(ready());
        controller().touchInstance(BUILDER);
        assertThat(operator.seen()).containsExactly(new Seen("POST", "/v1/builders/linux-latest/touch", "Bearer " + TOKEN));
        assertThat(sleeps).isEmpty();
    }

    @Test
    void wakingKeepsTouchingUntilReady() throws Exception {
        // Touch, not GET state: touches are the heartbeat that keeps the scaler from idling a slow wake away.
        operator.onTouch(waking(), waking(), ready());
        controller().touchInstance(BUILDER);
        assertThat(operator.seen()).extracting(Seen::method).containsExactly("POST", "POST", "POST");
        assertThat(sleeps).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(2));
    }

    @Test
    void wakingTimesOutWithTimeoutException() {
        operator.onTouch(waking());
        OperatorInstanceController c = controller();
        assertThatThrownBy(() -> c.touchInstance(BUILDER))
                .isInstanceOf(TimeoutException.class)
                .hasMessageContaining("builder 'linux-latest' not ready after 300s")
                .hasMessageContaining("last phase WAKING")
                .hasMessageNotContaining(TOKEN);
        // Last sleep is clipped to the deadline, never past it.
        assertThat(sleeps.stream().reduce(Duration.ZERO, Duration::plus)).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void perBuilderWaitTimeoutOverridesTheDefault() {
        operator.onTouch(waking());
        OperatorInstanceController.Timing timing = new OperatorInstanceController.Timing(
                Duration.ofMinutes(5), Duration.ofSeconds(2), Duration.ofSeconds(10), Map.of(BUILDER, Duration.ofMinutes(25)));
        OperatorInstanceController c = controller(operator.uri(), timing);
        assertThatThrownBy(() -> c.touchInstance(BUILDER))
                .isInstanceOf(TimeoutException.class)
                .hasMessageContaining("not ready after 1500s");
        sleeps.clear();
        assertThatThrownBy(() -> c.touchInstance("android"))   // no override: the default 5m
                .hasMessageContaining("not ready after 300s");
    }

    @Test
    void anyNonWarmPhaseKeepsTouching() throws Exception {
        // The server answers touches with Ready/Waking only, but don't rely on it.
        operator.onTouch(state("Cold", false), state("Draining", false), ready());
        controller().touchInstance(BUILDER);
        assertThat(operator.count("POST")).isEqualTo(3);
        assertThat(operator.count("GET")).isZero();
    }

    @Test
    void alwaysOnStateIsWarm() throws Exception {
        operator.onTouch(state("Cold", true));
        controller().touchInstance(BUILDER);
        assertThat(operator.count("POST")).isEqualTo(1);
    }

    @Test
    void uncontrolledInstancesAreNotTouched() throws Exception {
        OperatorInstanceController c = controller();
        assertThat(c.isInstanceControlled("mac-external")).isFalse();
        c.touchInstance("mac-external");
        c.touchInstance(null);
        // HealthReporterService asks about every platform, including ones without an instanceId.
        assertThat(c.isInstanceControlled(null)).isFalse();
        assertThat(c.isInstanceRunning(null)).isFalse();
        assertThat(c.isInstanceRunning("mac-external")).isFalse();
        assertThat(operator.seen()).isEmpty();
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"404, unknown_builder", "400, invalid_name", "405, method_not_allowed", "413, body_too_large"})
    void rejectionsReturnWithoutWaitingOrThrowing(int status, String code) throws Exception {
        // Upstream would log a stack trace per touch and proceed anyway; we log (rate-limited) and return.
        operator.onTouch(error(status, code));
        OperatorInstanceController c = controller();
        c.touchInstance(BUILDER);
        advance(TIMING.pollInterval());
        c.touchInstance(BUILDER);
        assertThat(operator.count("POST")).isEqualTo(2);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void malformedBodiesAreRejections() throws Exception {
        operator.onTouch(new StubOperator.Reply(200, "{\"phase\":\"Sideways\"}", Map.of()));
        OperatorInstanceController c = controller();
        c.touchInstance(BUILDER);
        advance(TIMING.pollInterval());
        operator.onTouch(new StubOperator.Reply(200, "not json", Map.of()));
        c.touchInstance(BUILDER);
        assertThat(sleeps).isEmpty();
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"503, not_leader", "503, store_timeout", "500, internal", "520, unexpected response"})
    void transientServerErrorsAreRetriedForColdBuilders(int status, String code) throws Exception {
        operator.onTouch(error(status, code), error(status, code), ready());
        controller().touchInstance(BUILDER);
        assertThat(operator.count("POST")).isEqualTo(3);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(2));
    }

    @Test
    void rejectionWithAnOversizedBodyIsStillARejection() throws Exception {
        operator.onTouch(new StubOperator.Reply(404, "x".repeat(2 * TouchApiClient.MAX_BODY_BYTES), Map.of()));
        controller().touchInstance(BUILDER);
        assertThat(operator.count("POST")).isEqualTo(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void rateLimitHonorsRetryAfter() throws Exception {
        operator.onTouch(error(429, "rate_limited", Map.of("Retry-After", "7")), ready());
        controller().touchInstance(BUILDER);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(1));
        assertThat(operator.count("POST")).isEqualTo(2);
    }

    @Test
    void retryAfterIsCappedAndNeverShortensThePollInterval() throws Exception {
        operator.onTouch(error(429, "rate_limited", Map.of("Retry-After", "3600")),
                error(503, "not_leader", Map.of("Retry-After", "0")),
                error(503, "not_leader", Map.of("Retry-After", "Wed, 21 Oct 2026 07:28:00 GMT")), ready());
        controller().touchInstance(BUILDER);
        assertThat(sleeps.stream().reduce(Duration.ZERO, Duration::plus)).isEqualTo(TouchApiClient.MAX_RETRY_AFTER.plusSeconds(4));
        assertThat(operator.count("POST")).isEqualTo(4);
    }

    @Test
    void sleepNeverPassesTheDeadline() {
        OperatorInstanceController.Timing tight = new OperatorInstanceController.Timing(
                Duration.ofSeconds(5), Duration.ofSeconds(2), Duration.ofSeconds(10));
        operator.onTouch(error(429, "rate_limited", Map.of("Retry-After", "30")));
        OperatorInstanceController c = controller(operator.uri(), tight);
        assertThatThrownBy(() -> c.touchInstance(BUILDER))
                .isInstanceOf(TimeoutException.class)
                .hasMessageContaining("operator: 429 rate_limited");
        assertThat(sleeps).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(1));
    }

    @Test
    void interruptPropagates() {
        operator.onTouch(waking());
        TouchApiClient client = new TouchApiClient(operator.uri(), tokens);
        clients.add(client);
        OperatorInstanceController c = new OperatorInstanceController(client, Set.of(BUILDER), TIMING, () -> now, d -> {
            throw new InterruptedException("stop");
        });
        assertThatThrownBy(() -> c.touchInstance(BUILDER)).isInstanceOf(InterruptedException.class);
    }

    // --- keep alive ---

    @Test
    void keepAliveSendsOneTouchAndNeverWaits() throws Exception {
        OperatorInstanceController c = controller();
        for (StubOperator.Reply reply : List.of(ready(), waking(), error(503, "not_leader"), error(401, "unauthorized"),
                error(429, "rate_limited", Map.of("Retry-After", "7")), error(404, "unknown_builder"))) {
            operator.onTouch(reply);
            c.keepInstanceAlive(BUILDER);
            c.keepInstanceAlive(BUILDER); // too soon for the next one
            advance(Duration.ofSeconds(7));
        }
        c.keepInstanceAlive("mac-external");
        assertThat(operator.seen()).hasSize(6).allMatch(s -> s.path().equals("/v1/builders/linux-latest/touch"));
        assertThat(sleeps).isEmpty();
    }

    @Test
    void keepAliveDoesNotWaitForAnUnreachableOperator() throws Exception {
        OperatorInstanceController c = controller(closedPort(), TIMING);
        c.keepInstanceAlive(BUILDER);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void keepAliveAnswerCountsAsWarmKnowledge() throws Exception {
        operator.onTouch(ready());
        OperatorInstanceController c = controller();
        c.keepInstanceAlive(BUILDER);
        operator.onTouch(error(503, "not_leader"));
        c.touchInstance(BUILDER); // fail-open
        assertThat(sleeps).isEmpty();
    }

    @Test
    void keepAliveRunsInTheBackgroundOneAtATime() {
        operator.onTouch(ready());
        TouchApiClient client = new TouchApiClient(operator.uri(), tokens);
        clients.add(client);
        List<Runnable> background = new ArrayList<>();
        OperatorInstanceController c = new OperatorInstanceController(client, Set.of(BUILDER), TIMING, () -> now,
                sleeps::add, background::add);
        c.keepInstanceAlive(BUILDER);
        c.keepInstanceAlive(BUILDER);
        assertThat(operator.seen()).isEmpty();
        assertThat(background).hasSize(1);
        background.remove(0).run();
        assertThat(operator.count("POST")).isEqualTo(1);
        advance(TIMING.pollInterval());
        c.keepInstanceAlive(BUILDER);
        assertThat(background).hasSize(1);
    }

    // --- one attempt ---

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"200, Ready, true", "202, Waking, false", "200, Cold, false", "503, not_leader, false",
            "404, unknown_builder, true"})
    void tryTouchAsksOnceAndTellsWhetherABuildCanBeSent(int status, String answer, boolean canBeSent) throws Exception {
        operator.onTouch(status < 300 ? new StubOperator.Reply(status, "{\"phase\":\"" + answer + "\"}", Map.of())
                : error(status, answer));
        assertThat(controller().tryTouchInstance(BUILDER)).isEqualTo(canBeSent);
        assertThat(operator.count("POST")).isEqualTo(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void tryTouchFailsOpenForARecentlyWarmBuilder() throws Exception {
        operator.onTouch(ready(), error(503, "not_leader"));
        OperatorInstanceController c = controller();
        assertThat(c.tryTouchInstance(BUILDER)).isTrue();
        assertThat(c.tryTouchInstance(BUILDER)).isTrue();
        assertThat(c.tryTouchInstance("mac-external")).isTrue();
        assertThat(operator.count("POST")).isEqualTo(2);
    }

    // --- late answers: the request sent last wins ---

    private static TouchApiResponse answer(String phase) {
        return phase.equals("404") ? TouchApiResponse.Failure.of(TouchApiResponse.Kind.UNKNOWN_BUILDER, 404, "unknown_builder")
                : new TouchApiResponse.Ok(new BuilderState(Phase.valueOf(phase), false));
    }

    /** A touch answered with {@code touch}, after a state lookup that was sent later. */
    private OperatorInstanceController lookupDuringTouch(String touch, String lookup) {
        TouchApiClient client = mock(TouchApiClient.class);
        OperatorInstanceController c = new OperatorInstanceController(client, Set.of(BUILDER), TIMING, () -> now, sleeps::add);
        when(client.state(eq(BUILDER), any())).thenReturn(answer(lookup));
        when(client.touch(eq(BUILDER), any())).thenAnswer(invocation -> {
            now++;
            c.getInstanceState(BUILDER);
            return answer(touch);
        });
        return c;
    }

    @ParameterizedTest
    @CsvSource({"READY, WAKING, false", "404, WAKING, false", "WAKING, READY, true", "READY, 404, true"})
    void lateTouchAnswerDoesNotOverrideANewerLookup(String touch, String lookup, boolean canBeSent) throws Exception {
        assertThat(lookupDuringTouch(touch, lookup).tryTouchInstance(BUILDER)).isEqualTo(canBeSent);
    }

    @Test
    void lateReadyDoesNotBringBackAnUnknownBuilder() throws Exception {
        OperatorInstanceController c = lookupDuringTouch("READY", "404");
        c.tryTouchInstance(BUILDER);
        assertThat(c.getInstanceState(BUILDER)).isEqualTo(InstanceState.UNKNOWN);
    }

    @Test
    void lateLookupAnswerDoesNotEraseANewerReady() {
        TouchApiClient client = mock(TouchApiClient.class);
        OperatorInstanceController c = new OperatorInstanceController(client, Set.of(BUILDER), TIMING, () -> now, sleeps::add);
        when(client.touch(eq(BUILDER), any())).thenReturn(answer("READY"));
        when(client.state(eq(BUILDER), any())).thenAnswer(invocation -> {
            now++;
            c.keepInstanceAlive(BUILDER);
            return answer("404");
        });
        assertThat(c.getInstanceState(BUILDER)).isEqualTo(InstanceState.RUNNING);
    }

    @Test
    void unknownBuilderAnswerToATouchEndsFailOpen() throws Exception {
        operator.onTouch(ready(), error(404, "unknown_builder"), error(503, "not_leader"));
        OperatorInstanceController c = controller();
        c.touchInstance(BUILDER);
        advance(Duration.ofSeconds(30));
        c.touchInstance(BUILDER);
        advance(Duration.ofSeconds(30));
        assertThat(c.tryTouchInstance(BUILDER)).isFalse();
    }

    // --- log texts ---

    @ParameterizedTest
    @CsvSource({"404, unknown_builder, has no builder", "400, bad_request, Unexpected answer", "503, not_leader, answer for builder"})
    void failuresAreLoggedByKind(int status, String code, String text) throws Exception {
        String builder = "log-" + status;
        operator.onTouch(error(status, code));
        TouchApiClient client = new TouchApiClient(operator.uri(), tokens);
        clients.add(client);
        Logger logger = (Logger) LoggerFactory.getLogger(OperatorInstanceController.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            new OperatorInstanceController(client, Set.of(builder), TIMING).tryTouchInstance(builder);
        } finally {
            logger.detachAppender(logs);
        }
        assertThat(List.copyOf(logs.list)).extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(message -> message.contains(builder)).singleElement().asString().contains(text);
    }

    // --- shared polling ---

    @ParameterizedTest(name = "answer after {0}ms")
    @ValueSource(ints = {0, 500})
    void buildsWaitingForOneBuilderSharePolling(int latency) throws Exception {
        operator.onTouch(waking()).hang(Duration.ofMillis(latency));
        TouchApiClient client = new TouchApiClient(operator.uri(), tokens);
        clients.add(client);
        OperatorInstanceController c = new OperatorInstanceController(client, Set.of(BUILDER),
                new OperatorInstanceController.Timing(Duration.ofSeconds(3), Duration.ofMillis(200), Duration.ofSeconds(10)));
        int builds = 20;
        try (ExecutorService waiting = Executors.newFixedThreadPool(builds)) {
            waiting.invokeAll(Collections.nCopies(builds, () -> {
                c.touchInstance(BUILDER);
                return null;
            }));
        }
        // at most one request each to start with, then one per 200ms + latency for all of them together
        assertThat(operator.count("POST")).isBetween(3L, builds + 2 * 3_000L / (200 + latency));
    }

    @Test
    void hungOperatorGetsOneTouchPerBuilder() throws Exception {
        operator.onTouch(ready()).hang(Duration.ofSeconds(1));
        TouchApiClient client = new TouchApiClient(operator.uri(), tokens);
        clients.add(client);
        OperatorInstanceController c = new OperatorInstanceController(client, Set.of(BUILDER), TIMING);
        try (ExecutorService builds = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Boolean>> sent = builds.invokeAll(Collections.nCopies(150, () -> {
                c.keepInstanceAlive(BUILDER);
                return c.tryTouchInstance(BUILDER);
            }));
            for (Future<Boolean> build : sent) {
                assertThat(build.get()).isTrue();
            }
        }
        assertThat(operator.count("POST")).isLessThanOrEqualTo(2);
    }

    @Test
    void retryAfterHoldsBackEveryCallerOfTheBuilder() throws Exception {
        operator.onTouch(error(429, "rate_limited", Map.of("Retry-After", "7")), ready());
        OperatorInstanceController c = controller();
        assertThat(c.tryTouchInstance(BUILDER)).isFalse();
        advance(Duration.ofSeconds(6));
        c.keepInstanceAlive(BUILDER);
        assertThat(c.tryTouchInstance(BUILDER)).isFalse();
        assertThat(operator.count("POST")).isEqualTo(1);
        c.touchInstance(BUILDER);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(1));
        assertThat(operator.count("POST")).isEqualTo(2);
    }

    @Test
    void newerReadyEndsALongRetryAfter() throws Exception {
        operator.onTouch(error(429, "rate_limited", Map.of("Retry-After", "30"))).onState(state("Ready", false));
        TouchApiClient client = new TouchApiClient(operator.uri(), tokens);
        clients.add(client);
        OperatorInstanceController[] c = new OperatorInstanceController[1];
        c[0] = new OperatorInstanceController(client, Set.of(BUILDER), TIMING, () -> now, d -> {
            sleeps.add(d);
            now += d.toNanos();
            c[0].getInstanceState(BUILDER); // the health report
        });
        c[0].touchInstance(BUILDER);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(2));
        assertThat(operator.count("POST")).isEqualTo(1);
    }

    // Every byte restarts the read timeout, so a trickled answer needs a limit for the whole request.
    @Test
    void trickledAnswerIsCutOff() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.startVirtualThread(() -> {
                try (Socket socket = server.accept()) {
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nX-Slow: ".getBytes(StandardCharsets.US_ASCII));
                    while (true) {
                        socket.getOutputStream().write('x');
                        Thread.sleep(50);
                    }
                } catch (IOException | InterruptedException e) {
                    // the client is gone
                }
            });
            TouchApiClient client = new TouchApiClient(URI.create("http://127.0.0.1:" + server.getLocalPort()), tokens,
                    Duration.ofMillis(500), Duration.ofMillis(500));
            clients.add(client);
            TouchApiResponse answer = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> client.touch(BUILDER, () -> { }));
            assertThat(((TouchApiResponse.Failure) answer).kind()).isEqualTo(TouchApiResponse.Kind.UNREACHABLE);
        }
    }

    @Test
    void touchThatCannotStartIsRetried() throws Exception {
        operator.onTouch(ready());
        TouchApiClient client = new TouchApiClient(operator.uri(), tokens);
        clients.add(client);
        List<Runnable> started = new ArrayList<>();
        OperatorInstanceController c = new OperatorInstanceController(client, Set.of(BUILDER), TIMING, () -> now, d -> {
            sleeps.add(d);
            now += d.toNanos();
        }, task -> {
            started.add(task);
            if (started.size() == 1) {
                throw new OutOfMemoryError("unable to create native thread");
            }
            task.run();
        });
        c.touchInstance(BUILDER);
        assertThat(sleeps).containsExactly(TIMING.pollInterval());
        assertThat(operator.count("POST")).isEqualTo(1);
    }

    @Test
    void interruptedBuildDoesNotEndTheTouchOfOthers() throws Exception {
        operator.onTouch(ready()).hang(Duration.ofSeconds(1));
        TouchApiClient client = new TouchApiClient(operator.uri(), tokens);
        clients.add(client);
        OperatorInstanceController c = new OperatorInstanceController(client, Set.of(BUILDER), TIMING);
        try (ExecutorService builds = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> first = builds.submit(() -> {
                c.touchInstance(BUILDER);
                return null;
            });
            while (operator.count("POST") == 0) {
                Thread.sleep(10);
            }
            Future<Boolean> second = builds.submit(() -> c.tryTouchInstance(BUILDER));
            Thread.sleep(200);
            first.cancel(true);
            assertThat(second.get()).isTrue();
        }
        assertThat(operator.count("POST")).isEqualTo(1);
    }

    @Test
    void newerReadyReleasesABuildWhoseTouchHangs() throws Exception {
        CountDownLatch released = new CountDownLatch(1);
        TouchApiClient client = mock(TouchApiClient.class);
        when(client.touch(eq(BUILDER), any())).thenAnswer(invocation -> {
            released.await();
            return answer("WAKING");
        });
        when(client.state(eq(BUILDER), any())).thenReturn(answer("READY"));
        OperatorInstanceController c = new OperatorInstanceController(client, Set.of(BUILDER),
                new OperatorInstanceController.Timing(Duration.ofSeconds(20), Duration.ofMillis(100), Duration.ofSeconds(10)));
        try (ExecutorService builds = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> build = builds.submit(() -> {
                c.touchInstance(BUILDER);
                return null;
            });
            try {
                Thread.sleep(300);
                assertThat(build.isDone()).isFalse();
                c.getInstanceState(BUILDER);
                build.get(5, TimeUnit.SECONDS);
            } finally {
                released.countDown(); // before close(), which waits for the build
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void buildThatJoinsAHungTouchSeesTheNewerReady(boolean wait) throws Exception {
        CountDownLatch released = new CountDownLatch(1);
        TouchApiClient client = mock(TouchApiClient.class);
        when(client.touch(eq(BUILDER), any())).thenAnswer(invocation -> {
            released.await();
            return answer("WAKING");
        });
        when(client.state(eq(BUILDER), any())).thenReturn(answer("READY"));
        OperatorInstanceController c = new OperatorInstanceController(client, Set.of(BUILDER),
                new OperatorInstanceController.Timing(Duration.ofSeconds(20), Duration.ofMillis(100), Duration.ofSeconds(10)));
        c.keepInstanceAlive(BUILDER);
        c.getInstanceState(BUILDER);
        try (ExecutorService builds = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                Future<Boolean> build = builds.submit(() -> {
                    if (wait) {
                        c.touchInstance(BUILDER);
                        return true;
                    }
                    return c.tryTouchInstance(BUILDER);
                });
                assertThat(build.get(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                released.countDown(); // before close(), which waits for the build
            }
        }
    }

    @Test
    void readySeenBetweenTwoTouchesReleasesTheBuildBeforeTheNextOneEnds() throws Exception {
        CountDownLatch released = new CountDownLatch(1);
        TouchApiClient client = mock(TouchApiClient.class);
        when(client.touch(eq(BUILDER), any())).thenReturn(answer("WAKING")).thenAnswer(invocation -> {
            released.await();
            return answer("WAKING");
        });
        when(client.state(eq(BUILDER), any())).thenReturn(answer("READY"));
        AtomicReference<OperatorInstanceController> c = new AtomicReference<>();
        c.set(new OperatorInstanceController(client, Set.of(BUILDER),
                new OperatorInstanceController.Timing(Duration.ofMinutes(1), Duration.ofSeconds(20), Duration.ofNanos(1)),
                () -> now, d -> {
                    now += d.toNanos();
                    c.get().getInstanceState(BUILDER);
                }, Thread::startVirtualThread));
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> c.get().touchInstance(BUILDER));
        } finally {
            released.countDown();
        }
    }

    private OperatorInstanceController controllerWithSynchronousTouches(TouchApiClient client) {
        return new OperatorInstanceController(client, Set.of(BUILDER), TIMING, () -> now, d -> now += d.toNanos(), Runnable::run);
    }

    @Test
    void touchIsNewerThanALookupThatOvertookItsConnect() throws Exception {
        TouchApiClient client = mock(TouchApiClient.class);
        OperatorInstanceController c = controllerWithSynchronousTouches(client);
        when(client.state(eq(BUILDER), any())).thenReturn(answer("READY"));
        when(client.touch(eq(BUILDER), any())).thenAnswer(invocation -> {
            advance(Duration.ofSeconds(1));
            c.getInstanceState(BUILDER);
            advance(Duration.ofSeconds(1));
            invocation.<Runnable>getArgument(1).run();
            return answer("WAKING");
        });
        assertThat(c.tryTouchInstance(BUILDER)).isFalse();
    }

    @Test
    void lookupIsNewerThanATouchThatOvertookItsConnect() throws Exception {
        TouchApiClient client = mock(TouchApiClient.class);
        OperatorInstanceController c = controllerWithSynchronousTouches(client);
        when(client.touch(eq(BUILDER), any())).thenReturn(answer("WAKING"));
        when(client.state(eq(BUILDER), any())).thenAnswer(invocation -> {
            advance(Duration.ofSeconds(1));
            c.keepInstanceAlive(BUILDER);
            advance(Duration.ofSeconds(1));
            invocation.<Runnable>getArgument(1).run();
            return answer("READY");
        });
        assertThat(c.getInstanceState(BUILDER)).isEqualTo(InstanceState.RUNNING);
    }

    @Test
    void clientReportsTheSendingOnlyOfRequestsWithAConnection() throws Exception {
        operator.onTouch(ready());
        AtomicInteger sent = new AtomicInteger();
        TouchApiClient client = new TouchApiClient(operator.uri(), tokens);
        clients.add(client);
        client.touch(BUILDER, sent::incrementAndGet);
        assertThat(sent).hasValue(1);
        URI closed;
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closed = URI.create("http://127.0.0.1:" + server.getLocalPort());
        }
        TouchApiClient refused = new TouchApiClient(closed, tokens);
        clients.add(refused);
        refused.touch(BUILDER, sent::incrementAndGet);
        assertThat(sent).hasValue(1);
    }

    @Test
    void touchIsDatedWhenItIsSent() throws Exception {
        operator.onTouch(waking()).onState(ready());
        TouchApiClient client = new TouchApiClient(operator.uri(), tokens);
        clients.add(client);
        List<Runnable> started = new ArrayList<>();
        OperatorInstanceController c = new OperatorInstanceController(client, Set.of(BUILDER), TIMING, () -> now,
                d -> now += d.toNanos(), started::add);
        c.keepInstanceAlive(BUILDER);
        advance(Duration.ofMillis(1));
        c.getInstanceState(BUILDER);
        advance(Duration.ofMillis(1));
        started.getFirst().run();
        assertThat(c.tryTouchInstance(BUILDER)).isFalse();
    }

    @Test
    void stateLookupHonorsItsRetryAfter() {
        operator.onState(error(429, "rate_limited", Map.of("Retry-After", "30")));
        OperatorInstanceController c = controller();
        c.getInstanceState(BUILDER);
        advance(Duration.ofSeconds(29));
        c.getInstanceState(BUILDER);
        assertThat(operator.count("GET")).isEqualTo(1);
        advance(Duration.ofSeconds(1));
        c.getInstanceState(BUILDER);
        assertThat(operator.count("GET")).isEqualTo(2);
    }

    @Test
    void failOpenEndsDuringALongRetryAfter() throws Exception {
        operator.onTouch(ready(), error(429, "rate_limited", Map.of("Retry-After", "60")));
        OperatorInstanceController c = controller();
        c.touchInstance(BUILDER);
        advance(OperatorInstanceController.FAIL_OPEN_MAX_AGE.minusSeconds(1));
        assertThat(c.tryTouchInstance(BUILDER)).isTrue();
        advance(Duration.ofSeconds(1));
        assertThat(c.tryTouchInstance(BUILDER)).isFalse();
    }

    // --- fail-open ---

    @Test
    void operatorDownRecentlyWarmBuilderProceeds() throws Exception {
        operator.onTouch(ready());
        OperatorInstanceController c = controller();
        c.touchInstance(BUILDER); // seen Ready now
        operator.close();
        advance(OperatorInstanceController.FAIL_OPEN_MAX_AGE.minusSeconds(1));
        c.touchInstance(BUILDER);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void staleWarmKnowledgeDoesNotFailOpen() throws Exception {
        // Ready long ago may have idled to zero since: wait like a cold builder (e.g. through a leader failover).
        operator.onTouch(ready());
        OperatorInstanceController c = controller();
        c.touchInstance(BUILDER);
        advance(OperatorInstanceController.FAIL_OPEN_MAX_AGE);
        operator.onTouch(error(503, "not_leader"), error(503, "not_leader"), waking(), ready());
        c.touchInstance(BUILDER);
        assertThat(sleeps).hasSize(3);
    }

    @ParameterizedTest
    @CsvSource({"READY, true", "WAKING, false"})
    void shortWaitTimeoutFailsOpenWhileTheTouchHangs(String phase, boolean proceeds) throws Exception {
        CountDownLatch released = new CountDownLatch(1);
        TouchApiClient client = mock(TouchApiClient.class);
        when(client.state(eq(BUILDER), any())).thenReturn(answer(phase));
        when(client.touch(eq(BUILDER), any())).thenAnswer(invocation -> {
            released.await();
            return answer(phase);
        });
        OperatorInstanceController c = new OperatorInstanceController(client, Set.of(BUILDER),
                new OperatorInstanceController.Timing(Duration.ofMillis(300), Duration.ofMillis(100), Duration.ofSeconds(10)));
        c.getInstanceState(BUILDER);
        try {
            if (proceeds) {
                c.touchInstance(BUILDER);
            } else {
                assertThatThrownBy(() -> c.touchInstance(BUILDER)).isInstanceOf(TimeoutException.class);
            }
        } finally {
            released.countDown();
        }
    }

    @Test
    void notWarmAnswerCancelsFailOpen() throws Exception {
        // Ready moments ago, but the builder restarts: once the operator says Waking, a later 503
        // must not send the build to a builder we know is not ready.
        operator.onTouch(ready());
        OperatorInstanceController c = controller();
        c.touchInstance(BUILDER);
        operator.onTouch(waking(), error(503, "not_leader"), ready());
        c.touchInstance(BUILDER);
        assertThat(operator.count("POST")).isEqualTo(4);
        assertThat(sleeps).hasSize(2);
    }

    @Test
    void operatorDownColdBuilderTimesOut() throws IOException {
        OperatorInstanceController c = controller(closedPort(), TIMING);
        assertThatThrownBy(() -> c.touchInstance(BUILDER))
                .isInstanceOf(TimeoutException.class)
                .hasMessageContaining("operator: HttpHostConnectException")
                .hasMessageNotContaining(TOKEN);
    }

    @Test
    void alwaysOnFromStateIsWarm() throws Exception {
        operator.onState(state("Cold", true));
        OperatorInstanceController c = controller();
        assertThat(c.isInstanceRunning(BUILDER)).isTrue();
        operator.onTouch(error(503, "not_leader"));
        c.touchInstance(BUILDER);
        assertThat(operator.count("POST")).isEqualTo(1);
    }

    @Test
    void unauthorizedIsTreatedAsUnreachable() throws Exception {
        operator.onTouch(error(401, "unauthorized", Map.of("WWW-Authenticate", "Bearer")), ready());
        OperatorInstanceController c = controller();
        c.touchInstance(BUILDER); // cold: waits and retries (token may be mid-rotation)
        assertThat(operator.count("POST")).isEqualTo(2);
        assertThat(sleeps).hasSize(1);

        operator.onTouch(error(401, "unauthorized"));
        c.touchInstance(BUILDER); // now warm: fail-open, no wait
        assertThat(sleeps).hasSize(1);
    }

    // --- state / health report ---

    @ParameterizedTest(name = "{0} alwaysOn={1}")
    @CsvSource({
            "Ready, false, true, false, false, false",
            "Cold, false, false, true, false, false",
            "Waking, false, false, false, false, true",
            "Draining, false, false, false, true, false",
            "Cold, true, true, false, false, false"})
    void phaseMapping(String phase, boolean alwaysOn, boolean running, boolean suspended, boolean suspending,
            boolean starting) {
        operator.onState(state(phase, alwaysOn));
        OperatorInstanceController c = controller();
        assertThat(c.isInstanceRunning(BUILDER)).isEqualTo(running);
        assertThat(c.isInstanceSuspended(BUILDER)).isEqualTo(suspended);
        assertThat(c.isInstanceSuspending(BUILDER)).isEqualTo(suspending);
        assertThat(c.isInstanceStarting(BUILDER)).isEqualTo(starting);
    }

    @Test
    void stateIsCachedForTtl() {
        operator.onState(state("Cold", false));
        OperatorInstanceController c = controller();
        c.isInstanceSuspended(BUILDER);
        c.isInstanceSuspending(BUILDER);
        c.isInstanceStarting(BUILDER);
        c.isInstanceRunning(BUILDER);
        assertThat(operator.count("GET")).isEqualTo(1); // the health report asks up to 4 questions per builder
        advance(Duration.ofSeconds(10));
        c.isInstanceRunning(BUILDER);
        assertThat(operator.count("GET")).isEqualTo(2);
    }

    @Test
    void failuresAreCachedTooSoTheHealthReportCantStall() {
        operator.onState(error(503, "store_timeout"));
        OperatorInstanceController c = controller();
        assertThat(c.isInstanceSuspended(BUILDER)).isFalse();
        assertThat(c.isInstanceSuspending(BUILDER)).isFalse();
        assertThat(c.isInstanceStarting(BUILDER)).isFalse();
        assertThat(c.isInstanceRunning(BUILDER)).isFalse();
        assertThat(operator.count("GET")).isEqualTo(1);
        advance(Duration.ofSeconds(10));
        c.isInstanceRunning(BUILDER);
        assertThat(operator.count("GET")).isEqualTo(2);
    }

    @Test
    void failedLookupOfOneBuilderDoesNotHideAnother() {
        operator.hang(Duration.ofSeconds(5));
        OperatorInstanceController c = controller(operator.uri(), TIMING, Duration.ofMillis(200));
        assertThat(c.isInstanceRunning(BUILDER)).isFalse();
        operator.hang(null).onState(state("Cold", false));
        assertThat(c.isInstanceSuspended("android")).isTrue();
        assertThat(c.isInstanceSuspended(BUILDER)).isFalse(); // its own failure is cached
        assertThat(operator.count("GET")).isEqualTo(2);
    }

    @Test
    void failedTouchesDoNotPostponeStateLookups() throws Exception {
        operator.onTouch(error(503, "store_timeout")).onState(state("Waking", false));
        OperatorInstanceController c = controller();
        c.keepInstanceAlive(BUILDER);
        assertThat(c.isInstanceStarting(BUILDER)).isTrue();

        operator.hang(Duration.ofSeconds(5));
        OperatorInstanceController slow = controller(operator.uri(), TIMING, Duration.ofMillis(200));
        slow.keepInstanceAlive(BUILDER); // no answer at all
        operator.hang(null);
        assertThat(slow.isInstanceStarting("android")).isTrue();
    }

    @Test
    void failedLookupIsCachedFromItsEnd() throws Exception {
        // A lookup may take longer than state-cache-ttl; counted from its start it would never be cached.
        operator.hang(Duration.ofSeconds(5));
        TouchApiClient client = new TouchApiClient(operator.uri(), tokens, Duration.ofMillis(500), Duration.ofMillis(1200));
        clients.add(client);
        OperatorInstanceController c = new OperatorInstanceController(client, Set.of(BUILDER, "android"),
                new OperatorInstanceController.Timing(Duration.ofMinutes(5), Duration.ofSeconds(2), Duration.ofSeconds(1)));
        assertThat(c.isInstanceSuspended(BUILDER)).isFalse();
        assertThat(c.isInstanceRunning(BUILDER)).isFalse();
        assertThat(operator.count("GET")).isEqualTo(1);
    }

    @Test
    void concurrentReportsShareOneLookup() throws Exception {
        operator.onState(state("Cold", false)).hang(Duration.ofMillis(200));
        OperatorInstanceController c = controller();
        try (ExecutorService reports = Executors.newFixedThreadPool(5)) {
            List<Future<Boolean>> answers = reports.invokeAll(Collections.nCopies(5, () -> c.isInstanceSuspended(BUILDER)));
            for (Future<Boolean> answer : answers) {
                assertThat(answer.get()).isTrue();
            }
        }
        assertThat(operator.count("GET")).isEqualTo(1);
    }

    @Test
    void unknownBuilderAnswerReplacesTheOldPhase() {
        operator.onState(state("Cold", false), error(404, "unknown_builder"));
        OperatorInstanceController c = controller();
        assertThat(c.isInstanceSuspended(BUILDER)).isTrue();
        advance(TIMING.stateCacheTtl());
        assertThat(c.isInstanceSuspended(BUILDER)).isFalse();
    }

    @Test
    void touchResponseRefreshesTheCache() throws Exception {
        operator.onTouch(ready());
        OperatorInstanceController c = controller();
        c.touchInstance(BUILDER);
        assertThat(c.isInstanceRunning(BUILDER)).isTrue();
        assertThat(operator.count("GET")).isZero();
    }

    @Test
    void stateFailureFallsBackToRecentKnowledgeOnly() {
        operator.onState(state("Cold", false), error(503, "not_leader"));
        OperatorInstanceController c = controller();
        assertThat(c.isInstanceSuspended(BUILDER)).isTrue();
        advance(Duration.ofSeconds(11));
        assertThat(c.isInstanceSuspended(BUILDER)).isTrue(); // stale but recent: still known
        advance(OperatorInstanceController.FAIL_OPEN_MAX_AGE);
        assertThat(c.isInstanceSuspended(BUILDER)).isFalse(); // too old: unknown
        assertThat(c.isInstanceRunning("android")).isFalse(); // never known
    }

    @Test
    void closedClientIsUnreachableNotAnException() throws IOException {
        OperatorInstanceController c = controller();
        clients.get(0).close();
        assertThat(c.isInstanceRunning(BUILDER)).isFalse();
    }

    @Test
    void repeatedFailuresAreLoggedOncePerInterval() {
        OperatorInstanceController c = controller();
        assertThat(c.shouldLog("k")).isTrue();
        assertThat(c.shouldLog("k")).isFalse();
        assertThat(c.shouldLog("other")).isTrue();
        advance(OperatorInstanceController.LOG_INTERVAL);
        assertThat(c.shouldLog("k")).isTrue();
    }

    // --- transport safety ---

    @Test
    void redirectsAreNotFollowed() throws Exception {
        try (StubOperator elsewhere = new StubOperator()) {
            elsewhere.onTouch(ready());
            operator.onTouch(new StubOperator.Reply(307, "", Map.of("Location", elsewhere.uri() + "/v1/builders/linux-latest/touch")));
            controller().touchInstance(BUILDER); // a rejection: returns without waiting
            assertThat(elsewhere.seen()).isEmpty(); // the token never left for another host
            assertThat(sleeps).isEmpty();
        }
    }

    @Test
    void unknownErrorBodyIsNotEchoed() {
        operator.onTouch(new StubOperator.Reply(503, "{\"error\":\"<script>" + TOKEN + "\"}", Map.of()));
        OperatorInstanceController.Timing tight = new OperatorInstanceController.Timing(
                Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(10));
        OperatorInstanceController c = controller(operator.uri(), tight);
        assertThatThrownBy(() -> c.touchInstance(BUILDER))
                .hasMessageContaining("503 unexpected response")
                .hasMessageNotContaining(TOKEN);
    }

    @Test
    void oversizedBodyIsNotBuffered() {
        operator.onTouch(new StubOperator.Reply(200, "{\"phase\":\"Ready\",\"pad\":\"" + "x".repeat(TouchApiClient.MAX_BODY_BYTES) + "\"}", Map.of()));
        OperatorInstanceController.Timing tight = new OperatorInstanceController.Timing(
                Duration.ofSeconds(3), Duration.ofSeconds(2), Duration.ofSeconds(10));
        OperatorInstanceController c = controller(operator.uri(), tight);
        assertThatThrownBy(() -> c.touchInstance(BUILDER)).isInstanceOf(TimeoutException.class)
                .hasMessageContaining("larger than " + TouchApiClient.MAX_BODY_BYTES);
    }

    @Test
    void invalidInstanceIdsAreRejectedUpFront() {
        TouchApiClient client = new TouchApiClient(operator.uri(), tokens);
        clients.add(client);
        assertThatThrownBy(() -> new OperatorInstanceController(client, Set.of("../admin"), TIMING))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a DNS-1123 label");
        assertThatThrownBy(() -> client.touch("Bad_Name", () -> { })).isInstanceOf(IllegalArgumentException.class);
        assertThat(client.toString()).doesNotContain(TOKEN);
        assertThat(new OperatorInstanceController(client, Set.of(BUILDER), TIMING).toString()).doesNotContain(TOKEN);
    }
}
