package com.defold.extender.remote;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.longThat;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import org.apache.http.HttpEntity;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.defold.extender.BuilderConstants;
import com.defold.extender.ExtenderConst;
import com.defold.extender.ExtenderException;
import com.defold.extender.log.Markers;
import com.defold.extender.metrics.MetricsWriter;
import com.defold.extender.progress.BuildProgressService;
import com.defold.extender.progress.ProgressReporter;
import com.defold.extender.services.DataCacheService;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.stubbing.Scenario;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.propagation.Propagator;
import io.micrometer.tracing.test.simple.SimpleTracer;

// The methods below start a WireMock server each and assert on wall-clock deadlines. Running
// them concurrently (junit-platform.properties sets parallel.mode.default=concurrent) puts as
// many Jetty startups as there are cores on top of each other, which on a loaded CI runner
// delays the first response past the socket timeout and fails the test with a spurious
// "Failed to communicate with Extender service".
@Execution(ExecutionMode.SAME_THREAD)
public class RemoteEngineBuilderTest {

    private static final long BUILD_SLEEP_TIMEOUT = 100;
    private static final long BUILD_RESULT_WAIT_TIMEOUT = 10_000;
    // Generous enough that a busy CI runner is never mistaken for a network fault: a
    // SocketTimeoutException is not retried by the client and marks the build as failed.
    private static final int SOCKET_TIMEOUT = 30_000;
    // Only for the test that has to give up on a deliberately stalled response.
    private static final int SHORT_SOCKET_TIMEOUT = 2_000;

    @TempDir
    Path tmpDir;

    private WireMockServer builderMock;
    private ExecutorService executor;
    private Executor buildExecutor;
    private Path resultLocation;
    private SimpleMeterRegistry meterRegistry;
    private final List<RemoteEngineBuilder> builders = new ArrayList<>();

    @BeforeEach
    public void setUp() throws Exception {
        builderMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        builderMock.start();
        meterRegistry = new SimpleMeterRegistry();
        executor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable);
            thread.setDaemon(true);
            return thread;
        });
        buildExecutor = executor;
        resultLocation = Files.createDirectories(tmpDir.resolve("results"));
    }

    @AfterEach
    public void tearDown() {
        executor.shutdownNow();
        // Each client owns connection eviction threads, which would otherwise leak for the
        // remainder of the suite. Closing is cleanup only, so it never fails a test.
        for (RemoteEngineBuilder builder : builders) {
            try {
                builder.httpClient.close();
            } catch (IOException e) {
                // ignore
            }
        }
        builders.clear();
        builderMock.stop();
    }

    private int poolSize = 35;
    // progress reporting off: most of these tests cover the plain remote build flow
    private BuildProgressService progressService = new BuildProgressService(false, 1000, 16, 4, 1000);

    private RemoteEngineBuilder createBuilder(int resultDownloadRetries) {
        return createBuilder(resultDownloadRetries, BUILD_RESULT_WAIT_TIMEOUT);
    }

    private RemoteEngineBuilder createBuilder(int resultDownloadRetries, long buildResultWaitTimeout) {
        return createBuilder(Optional.empty(), resultDownloadRetries, buildResultWaitTimeout);
    }

    private RemoteEngineBuilder createBuilder(Optional<RemoteInstanceController> instanceService,
                                              int resultDownloadRetries, long buildResultWaitTimeout) {
        return createBuilder(instanceService, resultDownloadRetries, buildResultWaitTimeout, SOCKET_TIMEOUT);
    }

    private RemoteEngineBuilder createBuilder(Optional<RemoteInstanceController> instanceService,
                                              int resultDownloadRetries, long buildResultWaitTimeout,
                                              int socketTimeout) {
        RemoteEngineBuilder builder = new RemoteEngineBuilder(
            instanceService,
            progressService,
            buildExecutor,
            poolSize,
            resultLocation.toString(),
            BUILD_SLEEP_TIMEOUT,
            buildResultWaitTimeout,
            socketTimeout,
            socketTimeout,
            socketTimeout,
            35,
            resultDownloadRetries,
            100,
            meterRegistry,
            new SimpleTracer(),
            Propagator.NOOP);
        builders.add(builder);
        return builder;
    }

    private static RemoteInstanceController readyInstances() throws Exception {
        RemoteInstanceController controller = mock(RemoteInstanceController.class);
        when(controller.tryTouchInstance(anyString())).thenReturn(true);
        return controller;
    }

    private void stubResult() {
        builderMock.stubFor(get(urlPathEqualTo("/job_result"))
                .willReturn(aResponse().withStatus(200).withBody(new byte[] {0x50, 0x4b, 0x03, 0x04})));
    }

    private boolean resultAppears(Path resultDir) throws InterruptedException {
        return waitFor(() -> resultDir.resolve(BuilderConstants.BUILD_RESULT_FILENAME).toFile().exists(), 15_000);
    }

    private double reconnectCount(String operation) {
        return meterRegistry.counter("extender.service.remoteBuilder.reconnect",
            "host", "localhost:" + builderMock.port(), "operation", operation).count();
    }

    private RemoteInstanceConfig mockInstanceConfig() {
        return new RemoteInstanceConfig(String.format("http://localhost:%d", builderMock.port()), "osx-latest", true);
    }

    private Path submitBuild(RemoteEngineBuilder builder, String jobName) throws Exception {
        Path projectDirectory = Files.createDirectories(tmpDir.resolve(jobName).resolve("upload"));
        Files.writeString(projectDirectory.resolve("main.cpp"), "int main() { return 0; }");
        File jobDirectory = Files.createDirectories(tmpDir.resolve(jobName).resolve("job_" + jobName)).toFile();
        executor.submit(() -> {
            builder.buildAsync(mockInstanceConfig(), projectDirectory.toFile(), "arm64-ios", "testsdk",
                jobDirectory, new MetricsWriter(new SimpleMeterRegistry()));
            return null;
        });
        return resultLocation.resolve(jobDirectory.getName());
    }

    private Path runBuild(RemoteEngineBuilder builder, String jobName) throws Exception {
        Path projectDirectory = Files.createDirectories(tmpDir.resolve(jobName).resolve("upload"));
        Files.writeString(projectDirectory.resolve("main.cpp"), "int main() { return 0; }");
        File jobDirectory = Files.createDirectories(tmpDir.resolve(jobName).resolve("job_" + jobName)).toFile();
        builder.buildAsync(mockInstanceConfig(), projectDirectory.toFile(), "arm64-ios", "testsdk",
            jobDirectory, new MetricsWriter(new SimpleMeterRegistry()));
        return resultLocation.resolve(jobDirectory.getName());
    }

    private int receivedBuildRequests() {
        return builderMock.findAll(postRequestedFor(urlPathMatching("/build_async/.*"))).size();
    }

    private boolean waitFor(Supplier<Boolean> condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (!condition.get()) {
            if (System.currentTimeMillis() > deadline) {
                return false;
            }
            Thread.sleep(100);
        }
        return true;
    }

    private void stubSuccessfulJobPipeline(String jobId) {
        builderMock.stubFor(post(urlPathMatching("/build_async/.*"))
                .willReturn(aResponse().withStatus(200).withBody(jobId)));
        builderMock.stubFor(get(urlPathEqualTo("/job_status"))
                .willReturn(aResponse().withStatus(200)
                        .withBody(String.valueOf(BuilderConstants.JobStatus.SUCCESS.ordinal()))));
    }

    // Repro for https://github.com/defold/extender/issues/957: builds whose job_result
    // download stalls must not block other builds to the same builder.
    @Test
    @Timeout(60)
    public void stalledResultDownloadMustNotBlockOtherBuilds() throws Exception {
        stubSuccessfulJobPipeline("stalled-job");
        builderMock.stubFor(get(urlPathEqualTo("/job_result"))
                .willReturn(aResponse().withStatus(200).withFixedDelay(30_000).withBody(new byte[] {0x42})));

        // The short socket timeout is what lets the stuck downloads give up on the 30s delayed
        // response inside this test's deadline.
        RemoteEngineBuilder builder = createBuilder(Optional.empty(), 1, BUILD_RESULT_WAIT_TIMEOUT,
            SHORT_SOCKET_TIMEOUT);

        // Occupy the connection pool with builds stuck downloading their result
        Path stalledResult1 = submitBuild(builder, "stalled1");
        Path stalledResult2 = submitBuild(builder, "stalled2");
        assertTrue(waitFor(() -> receivedBuildRequests() == 2, 5_000));
        // Both builds are polling towards the stalled /job_result; give them time to get stuck there
        Thread.sleep(3 * BUILD_SLEEP_TIMEOUT + 1_000);

        submitBuild(builder, "probe");
        boolean probeDispatched = waitFor(() -> receivedBuildRequests() == 3, 5_000);
        assertTrue(probeDispatched,
            "Frozen router: the probe build's POST /build_async never reached the remote builder "
            + "while other builds were stuck downloading /job_result (defold/extender#957)");

        // The stalled builds must fail gracefully instead of hanging forever
        assertTrue(waitFor(() -> stalledResult1.resolve(BuilderConstants.BUILD_ERROR_FILENAME).toFile().exists()
                && stalledResult2.resolve(BuilderConstants.BUILD_ERROR_FILENAME).toFile().exists(), 15_000),
            "Stalled builds did not get marked with an error result");
    }

    // A result download interrupted mid-body is retried while the result is still on the builder
    @Test
    @Timeout(60)
    public void interruptedResultDownloadIsRetried() throws Exception {
        stubSuccessfulJobPipeline("flaky-job");
        final byte[] resultZip = new byte[] {0x50, 0x4b, 0x03, 0x04, 0x42};
        builderMock.stubFor(get(urlPathEqualTo("/job_result")).inScenario("flaky download")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withFault(Fault.MALFORMED_RESPONSE_CHUNK))
                .willSetStateTo("recovered"));
        builderMock.stubFor(get(urlPathEqualTo("/job_result")).inScenario("flaky download")
                .whenScenarioStateIs("recovered")
                .willReturn(aResponse().withStatus(200).withBody(resultZip)));

        Path resultDir = submitBuild(createBuilder(3), "flaky");

        Path buildResult = resultDir.resolve(BuilderConstants.BUILD_RESULT_FILENAME);
        assertTrue(waitFor(() -> buildResult.toFile().exists(), 15_000),
            "Build result was not downloaded although the builder had it ready for a retry");
        assertArrayEquals(resultZip, Files.readAllBytes(buildResult));
        assertEquals(2, builderMock.findAll(getRequestedFor(urlPathEqualTo("/job_result"))).size());
        assertEquals(1.0, reconnectCount("job_result"),
            "The retried result download must be counted as a reconnect to the builder");
    }

    // A connection dropped before the response arrives (e.g. closed by a NAT or the builder
    // restarting) is retried by the HTTP client on a fresh connection and shows up in metrics
    @Test
    @Timeout(60)
    public void droppedStatusConnectionIsRetriedAndCounted() throws Exception {
        builderMock.stubFor(post(urlPathMatching("/build_async/.*"))
                .willReturn(aResponse().withStatus(200).withBody("reconnect-job")));
        builderMock.stubFor(get(urlPathEqualTo("/job_status")).inScenario("dropped connection")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE))
                .willSetStateTo("recovered"));
        builderMock.stubFor(get(urlPathEqualTo("/job_status")).inScenario("dropped connection")
                .whenScenarioStateIs("recovered")
                .willReturn(aResponse().withStatus(200)
                        .withBody(String.valueOf(BuilderConstants.JobStatus.SUCCESS.ordinal()))));
        final byte[] resultZip = new byte[] {0x50, 0x4b, 0x03, 0x04, 0x42};
        builderMock.stubFor(get(urlPathEqualTo("/job_result"))
                .willReturn(aResponse().withStatus(200).withBody(resultZip)));

        Path resultDir = submitBuild(createBuilder(1), "reconnect");

        Path buildResult = resultDir.resolve(BuilderConstants.BUILD_RESULT_FILENAME);
        assertTrue(waitFor(() -> buildResult.toFile().exists(), 15_000),
            "Build did not recover from a dropped status poll connection");
        assertEquals(2, builderMock.findAll(getRequestedFor(urlPathEqualTo("/job_status"))).size());
        assertEquals(1.0, reconnectCount("job_status"),
            "The client-level retry of the status poll must be counted as a reconnect");
        assertEquals(0.0, reconnectCount("job_result"));
    }

    @Test
    @Timeout(60)
    public void rejectedBuildIsMarkedAsError() throws Exception {
        builderMock.stubFor(post(urlPathMatching("/build_async/.*"))
                .willReturn(aResponse().withStatus(500).withBody("no space left on device")));

        Path resultDir = submitBuild(createBuilder(1), "rejected");

        Path errorResult = resultDir.resolve(BuilderConstants.BUILD_ERROR_FILENAME);
        assertTrue(waitFor(() -> errorResult.toFile().exists(), 15_000));
        assertEquals("no space left on device", Files.readString(errorResult));
    }

    private List<ILoggingEvent> rejectedBuildLogEvents(int builderStatus, String jobName) throws Exception {
        builderMock.stubFor(post(urlPathMatching("/build_async/.*"))
                .willReturn(aResponse().withStatus(builderStatus).withBody("rejected")));
        Logger logger = (Logger) LoggerFactory.getLogger(RemoteEngineBuilder.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            Path errorResult = submitBuild(createBuilder(1), jobName).resolve(BuilderConstants.BUILD_ERROR_FILENAME);
            assertTrue(waitFor(() -> errorResult.toFile().exists(), 15_000));
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream().filter(e -> e.getMarkerList() != null && !e.getMarkerList().isEmpty()).toList();
    }

    @ParameterizedTest
    @ValueSource(ints = {413, 422})
    @Timeout(60)
    public void buildRejectedByBuilderAsUserFailureIsABuildError(int status) throws Exception {
        List<ILoggingEvent> events = rejectedBuildLogEvents(status, "user-failure-" + status);

        assertEquals(1, events.size());
        assertEquals(Level.INFO, events.get(0).getLevel());
        assertTrue(events.get(0).getMarkerList().contains(Markers.BUILD_ERROR));
    }

    @Test
    @Timeout(60)
    public void buildRejectedByBuilderWithServerErrorIsAServerError() throws Exception {
        List<ILoggingEvent> events = rejectedBuildLogEvents(500, "server-failure");

        assertEquals(1, events.size());
        assertEquals(Level.ERROR, events.get(0).getLevel());
        assertTrue(events.get(0).getMarkerList().contains(Markers.SERVER_ERROR));
    }

    // ---------------------------------------------------------------------------------------------
    // Regression coverage for the fixes #974 did not include (defold/extender remote-builder tests).
    // ---------------------------------------------------------------------------------------------

    // A finished job whose /job_result returns an HTTP error must be reported as an error, never
    // served as a build.zip. Before the fix the 5xx body was copied straight into build.zip and the
    // client downloaded a "successful" archive that was not a zip.
    @Test
    @Timeout(60)
    public void jobResultHttpErrorIsMarkedAsErrorNotACorruptBuildZip() throws Exception {
        stubSuccessfulJobPipeline("result-5xx-job");
        builderMock.stubFor(get(urlPathEqualTo("/job_result"))
                .willReturn(aResponse().withStatus(500).withBody("<html>internal server error</html>")));

        Path resultDir = submitBuild(createBuilder(1), "result5xx");

        assertTrue(errorFileAppears(resultDir), "Expected error.txt for a job_result HTTP 500");
        String error = readError(resultDir);
        assertTrue(error.contains("500") && error.contains("job_result"),
            "error.txt should name the HTTP status and the failing request, was: " + error);
        assertFalse(resultDir.resolve(BuilderConstants.BUILD_RESULT_FILENAME).toFile().exists(),
            "A non-200 job_result must never be written as build.zip");
        assertFalse(resultDir.resolve(BuilderConstants.BUILD_RESULT_FILENAME + ".tmp").toFile().exists(),
            "The temporary result file must not be left behind");
        // A definitive HTTP error is not a transient network fault, so it is not retried.
        assertEquals(1, builderMock.findAll(getRequestedFor(urlPathEqualTo("/job_result"))).size());
    }

    // A non-200 from /job_status must be reported truthfully, and the result must not be fetched.
    // Before the fix, Integer.valueOf(body) threw NumberFormatException and the catch-all wrote the
    // misleading "Failed to communicate with Extender service.".
    @Test
    @Timeout(60)
    public void jobStatusHttpErrorIsMarkedAsErrorAndSkipsResult() throws Exception {
        builderMock.stubFor(post(urlPathMatching("/build_async/.*"))
                .willReturn(aResponse().withStatus(200).withBody("status-5xx-job")));
        builderMock.stubFor(get(urlPathEqualTo("/job_status"))
                .willReturn(aResponse().withStatus(503).withBody("Service Unavailable")));

        Path resultDir = submitBuild(createBuilder(1), "status5xx");

        assertTrue(errorFileAppears(resultDir));
        String error = readError(resultDir);
        assertTrue(error.contains("503") && error.contains("job_status"),
            "error.txt should report the job_status HTTP failure truthfully, was: " + error);
        assertFalse(error.contains("Failed to communicate"),
            "An HTTP error from the builder is not a communication failure");
        assertFalse(resultDir.resolve(BuilderConstants.BUILD_RESULT_FILENAME).toFile().exists());
        assertTrue(builderMock.findAll(getRequestedFor(urlPathEqualTo("/job_result"))).isEmpty(),
            "The result must not be fetched when the status could not be read");
    }

    // A 200 /job_status with a non-numeric body is a builder fault, reported as such rather than as
    // a communication failure.
    @Test
    @Timeout(60)
    public void malformedJobStatusBodyIsReportedNotTreatedAsCommunicationFailure() throws Exception {
        builderMock.stubFor(post(urlPathMatching("/build_async/.*"))
                .willReturn(aResponse().withStatus(200).withBody("malformed-job")));
        builderMock.stubFor(get(urlPathEqualTo("/job_status"))
                .willReturn(aResponse().withStatus(200).withBody("not-a-number")));

        Path resultDir = submitBuild(createBuilder(1), "malformed");

        assertTrue(errorFileAppears(resultDir));
        String error = readError(resultDir);
        assertTrue(error.contains("malformed") && error.contains("not-a-number"),
            "A non-numeric job_status must be reported as malformed, was: " + error);
        assertFalse(error.contains("Failed to communicate"),
            "A malformed status body is a builder fault, not a communication failure");
        assertFalse(resultDir.resolve(BuilderConstants.BUILD_RESULT_FILENAME).toFile().exists());
    }

    // A runaway malformed body (e.g. an HTML error page) is truncated before it is echoed into
    // error.txt, so it can never bloat the file the client downloads.
    @Test
    @Timeout(60)
    public void overlongMalformedJobStatusBodyIsTruncatedInErrorFile() throws Exception {
        String longBody = "garbage-" + "y".repeat(400);
        builderMock.stubFor(post(urlPathMatching("/build_async/.*"))
                .willReturn(aResponse().withStatus(200).withBody("truncate-job")));
        builderMock.stubFor(get(urlPathEqualTo("/job_status"))
                .willReturn(aResponse().withStatus(200).withBody(longBody)));

        Path resultDir = submitBuild(createBuilder(1), "truncate");

        assertTrue(errorFileAppears(resultDir));
        String error = readError(resultDir);
        assertTrue(error.contains("malformed"), "An unparseable status body must be reported as malformed");
        assertTrue(error.contains("..."), "An overlong malformed body must be truncated with an ellipsis");
        assertFalse(error.contains(longBody), "The full runaway body must not be echoed into error.txt");
    }

    // The job never reached a terminal status: write the timeout diagnostic and do NOT fetch the
    // result (its empty body used to truncate the diagnostic to zero bytes).
    @Test
    @Timeout(60)
    public void buildTimesOutWritesTimeoutDiagnosticWithoutFetchingResult() throws Exception {
        builderMock.stubFor(post(urlPathMatching("/build_async/.*"))
                .willReturn(aResponse().withStatus(200).withBody("timeout-job")));
        builderMock.stubFor(get(urlPathEqualTo("/job_status"))
                .willReturn(aResponse().withStatus(200)
                        .withBody(String.valueOf(BuilderConstants.JobStatus.NOT_FOUND.ordinal()))));

        // Short wait timeout so the poll loop gives up quickly (sleep 100ms, wait 300ms).
        Path resultDir = submitBuild(createBuilder(1, 300), "timeout");

        assertTrue(errorFileAppears(resultDir));
        String error = readError(resultDir);
        assertTrue(error.contains("cannot be defined") && error.contains("timeout-job"),
            "Timeout diagnostic should name the job, was: " + error);
        assertFalse(error.isEmpty(), "The timeout diagnostic must not be truncated to an empty file");
        assertFalse(resultDir.resolve(BuilderConstants.BUILD_RESULT_FILENAME).toFile().exists());
        assertTrue(builderMock.findAll(getRequestedFor(urlPathEqualTo("/job_result"))).isEmpty(),
            "The result must never be fetched for a job that timed out");
    }

    // A terminal ERROR status delivers the builder's compiler output into error.txt.
    @Test
    @Timeout(60)
    public void errorStatusWritesCompilerOutputToErrorFile() throws Exception {
        builderMock.stubFor(post(urlPathMatching("/build_async/.*"))
                .willReturn(aResponse().withStatus(200).withBody("error-status-job")));
        builderMock.stubFor(get(urlPathEqualTo("/job_status"))
                .willReturn(aResponse().withStatus(200)
                        .withBody(String.valueOf(BuilderConstants.JobStatus.ERROR.ordinal()))));
        builderMock.stubFor(get(urlPathEqualTo("/job_result"))
                .willReturn(aResponse().withStatus(200).withBody("main.cpp:12: error: expected ';'")));

        Path resultDir = submitBuild(createBuilder(1), "error-status");

        assertTrue(errorFileAppears(resultDir));
        assertEquals("main.cpp:12: error: expected ';'", readError(resultDir));
        assertFalse(resultDir.resolve(BuilderConstants.BUILD_RESULT_FILENAME).toFile().exists());
    }

    // error.txt makes /job_status report ERROR and /job_result serve it, so it must not be visible
    // before its content is written. The compiler output arrives slowly here: the file used to be
    // created empty when the download started, and a reader that saw it got a partial diagnostic.
    @Test
    @Timeout(60)
    public void errorFileIsNotVisibleBeforeItsContentIsComplete() throws Exception {
        String compilerOutput = "main.cpp:12: error: expected ';'";
        builderMock.stubFor(post(urlPathMatching("/build_async/.*"))
                .willReturn(aResponse().withStatus(200).withBody("slow-error-job")));
        builderMock.stubFor(get(urlPathEqualTo("/job_status"))
                .willReturn(aResponse().withStatus(200)
                        .withBody(String.valueOf(BuilderConstants.JobStatus.ERROR.ordinal()))));
        builderMock.stubFor(get(urlPathEqualTo("/job_result"))
                .willReturn(aResponse().withStatus(200).withBody(compilerOutput)
                        .withChunkedDribbleDelay(4, 1_500)));

        Path resultDir = submitBuild(createBuilder(1), "slow-error");

        assertTrue(errorFileAppears(resultDir));
        assertEquals(compilerOutput, readError(resultDir));
    }

    // Keeping a suspendable instance awake is best-effort: a failing touchInstance or keepInstanceAlive
    // is swallowed so it never fails an otherwise successful build.
    @Test
    @Timeout(60)
    public void touchInstanceFailureDoesNotAbortTheBuild() throws Exception {
        stubSuccessfulJobPipeline("touch-fail-job");
        builderMock.stubFor(get(urlPathEqualTo("/job_result"))
                .willReturn(aResponse().withStatus(200).withBody(new byte[] {0x50, 0x4b, 0x03, 0x04})));

        RemoteInstanceController instanceService = readyInstances();
        doThrow(new TimeoutException("touch timed out")).when(instanceService).touchInstance(anyString());
        doThrow(new TimeoutException("touch timed out")).when(instanceService).keepInstanceAlive(anyString());
        RemoteEngineBuilder builder = createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT);

        Path resultDir = submitBuild(builder, "touchfail");

        Path buildResult = resultDir.resolve(BuilderConstants.BUILD_RESULT_FILENAME);
        assertTrue(waitFor(() -> buildResult.toFile().exists(), 15_000),
            "A failing touchInstance must be swallowed, not abort the build");
        verify(instanceService, atLeastOnce()).touchInstance(anyString());
        verify(instanceService, atLeastOnce()).keepInstanceAlive(anyString());
    }

    // touchInstance may block until the instance is awake, so it runs once, before the upload: a wait
    // after that would hold back a result the builder already has.
    @Test
    @Timeout(60)
    public void instanceIsAwaitedOnlyBeforeTheUpload() throws Exception {
        stubSuccessfulJobPipeline("awake-job");
        builderMock.stubFor(get(urlPathEqualTo("/job_result"))
                .willReturn(aResponse().withStatus(200).withBody(new byte[] {0x50, 0x4b, 0x03, 0x04})));

        // The result directory expires extender.job-result.lifetime after its creation, so it must
        // not exist while the instance is still waking up.
        Path expectedResultDir = resultLocation.resolve("job_awake");
        AtomicBoolean createdTooEarly = new AtomicBoolean();
        RemoteInstanceController instanceService = readyInstances();
        doAnswer(invocation -> {
            createdTooEarly.set(Files.exists(expectedResultDir));
            return null;
        }).when(instanceService).touchInstance(anyString());

        Path resultDir = submitBuild(createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT), "awake");

        assertEquals(expectedResultDir, resultDir);
        Path buildResult = resultDir.resolve(BuilderConstants.BUILD_RESULT_FILENAME);
        assertTrue(waitFor(() -> buildResult.toFile().exists(), 15_000));
        assertFalse(createdTooEarly.get());
        verify(instanceService).touchInstance("osx-latest");
        verify(instanceService, atLeast(2)).keepInstanceAlive("osx-latest"); // job_status, job_result
    }

    // A suspended instance takes minutes to wake up; its builds must not take the build threads meanwhile.
    @Test
    @Timeout(60)
    public void buildWaitingForItsInstanceDoesNotOccupyABuildThread() throws Exception {
        stubSuccessfulJobPipeline("other-job");
        builderMock.stubFor(get(urlPathEqualTo("/job_result"))
                .willReturn(aResponse().withStatus(200).withBody(new byte[] {0x50, 0x4b, 0x03, 0x04})));
        CountDownLatch awake = new CountDownLatch(1);
        RemoteInstanceController instanceService = readyInstances();
        doAnswer(invocation -> {
            awake.await();
            return null;
        }).doNothing().when(instanceService).touchInstance(anyString());

        try (ExecutorService singleThread = Executors.newSingleThreadExecutor()) {
            buildExecutor = singleThread;
            RemoteEngineBuilder builder = createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT);
            Path waiting = submitBuild(builder, "waiting");
            verify(instanceService, timeout(5_000)).touchInstance(anyString());

            Path other = submitBuild(builder, "other");
            assertTrue(waitFor(() -> other.resolve(BuilderConstants.BUILD_RESULT_FILENAME).toFile().exists(), 15_000));
            assertFalse(waiting.toFile().exists());

            awake.countDown();
            assertTrue(waitFor(() -> waiting.resolve(BuilderConstants.BUILD_RESULT_FILENAME).toFile().exists(), 15_000));
        }
    }

    @Test
    @Timeout(60)
    public void instanceIsKeptAliveWhileTheBuildWaitsForAThread() throws Exception {
        stubSuccessfulJobPipeline("queued-job");
        builderMock.stubFor(get(urlPathEqualTo("/job_result"))
                .willReturn(aResponse().withStatus(200).withBody(new byte[] {0x50, 0x4b, 0x03, 0x04})));
        RemoteInstanceController instanceService = readyInstances();
        CountDownLatch threadIsFree = new CountDownLatch(1);
        try (ExecutorService singleThread = Executors.newSingleThreadExecutor()) {
            singleThread.submit(() -> {
                threadIsFree.await();
                return null;
            });
            buildExecutor = singleThread;
            RemoteEngineBuilder builder = createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT);
            builder.queuedKeepAlivePeriod = 50;
            Path queued = submitBuild(builder, "queued");
            verify(instanceService, timeout(5_000).atLeast(2)).keepInstanceAlive("osx-latest");
            assertEquals(0, receivedBuildRequests());

            threadIsFree.countDown();
            assertTrue(waitFor(() -> queued.resolve(BuilderConstants.BUILD_RESULT_FILENAME).toFile().exists(), 15_000));
        }
    }

    // The instance was ready, but restarted while the build waited for a thread.
    @Test
    @Timeout(60)
    public void buildGivesItsThreadBackIfTheInstanceIsNotReadyAnymore() throws Exception {
        stubSuccessfulJobPipeline("restarted-job");
        stubResult();
        CountDownLatch awakeAgain = new CountDownLatch(1);
        RemoteInstanceController instanceService = mock(RemoteInstanceController.class);
        when(instanceService.tryTouchInstance(anyString())).thenReturn(false, true);
        doNothing().doAnswer(invocation -> {
            awakeAgain.await();
            return null;
        }).when(instanceService).touchInstance(anyString());

        try (ExecutorService singleThread = Executors.newSingleThreadExecutor()) {
            buildExecutor = singleThread;
            Path resultDir = submitBuild(createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT), "restarted");
            verify(instanceService, timeout(5_000).times(2)).touchInstance("osx-latest");
            assertEquals("ran", singleThread.submit(() -> "ran").get(5, TimeUnit.SECONDS));
            assertEquals(0, receivedBuildRequests());

            awakeAgain.countDown();
            assertTrue(resultAppears(resultDir));
            assertEquals(1, receivedBuildRequests());
        }
    }

    @Test
    @Timeout(60)
    public void buildIsSentEvenIfTheInstanceKeepsRestarting() throws Exception {
        stubSuccessfulJobPipeline("flapping-job");
        stubResult();
        RemoteInstanceController instanceService = mock(RemoteInstanceController.class); // tryTouchInstance: false
        assertTrue(resultAppears(submitBuild(createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT), "flapping")));
        assertEquals(1, receivedBuildRequests());
        verify(instanceService, times(3)).touchInstance("osx-latest");
    }

    // On shutdown the build threads refuse new tasks first, while accepted builds still wait for their instance.
    @Test
    @Timeout(60)
    public void acceptedBuildFinishesWhenBuildThreadsTakeNoNewTasks() throws Exception {
        stubSuccessfulJobPipeline("late-job");
        stubResult();
        buildExecutor = task -> { throw new RejectedExecutionException("shut down"); };
        assertTrue(resultAppears(submitBuild(createBuilder(1), "late")));
    }

    @Test
    @Timeout(60)
    public void rejectedBuildsKeepToThePoolSize() throws Exception {
        stubSuccessfulJobPipeline("limited");
        stubResult();
        buildExecutor = task -> { throw new RejectedExecutionException("shut down"); };
        poolSize = 2;
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        RemoteInstanceController instanceService = mock(RemoteInstanceController.class);
        when(instanceService.tryTouchInstance(anyString())).thenAnswer(invocation -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            Thread.sleep(300);
            running.decrementAndGet();
            return true;
        });
        RemoteEngineBuilder builder = createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT);
        try (ExecutorService waitThreads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Path>> builds = new ArrayList<>();
            for (int i = 0; i < 5; ++i) {
                String jobName = "limited-" + i;
                builds.add(waitThreads.submit(() -> runBuild(builder, jobName)));
            }
            for (Future<Path> build : builds) {
                assertTrue(Files.exists(build.get().resolve(BuilderConstants.BUILD_RESULT_FILENAME)));
            }
        }
        assertEquals(2, most.get());
    }

    @Test
    @Timeout(60)
    public void interruptedBuildWaitingForItsTurnEndsWithAnErrorFile() throws Exception {
        buildExecutor = task -> { throw new RejectedExecutionException("shut down"); };
        poolSize = 0;
        RemoteInstanceController instanceService = readyInstances();
        RemoteEngineBuilder builder = createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT);
        Thread waitThread = Thread.ofVirtual().start(() -> {
            try {
                runBuild(builder, "no-turn");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        verify(instanceService, timeout(5_000)).touchInstance(anyString());
        waitThread.interrupt();
        Path resultDir = resultLocation.resolve("job_no-turn");
        assertTrue(errorFileAppears(resultDir));
        assertTrue(readError(resultDir).contains("shutting down"));
        assertEquals(0, receivedBuildRequests());
    }

    @Test
    @Timeout(60)
    public void interruptedWaitEndsWithAnErrorFile() throws Exception {
        RemoteInstanceController instanceService = mock(RemoteInstanceController.class);
        doThrow(new InterruptedException()).when(instanceService).touchInstance(anyString());
        Path resultDir = submitBuild(createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT), "interrupted");
        assertTrue(errorFileAppears(resultDir));
        assertTrue(readError(resultDir).contains("shutting down"));
        assertEquals(0, receivedBuildRequests());
    }

    // The wait thread learns about the shutdown only from an interrupt, whatever it is doing at the moment.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(60)
    public void interruptedKeepAliveOrRecheckEndsTheWait(boolean queued) throws Exception {
        RemoteInstanceController instanceService = readyInstances();
        if (queued) {
            doThrow(new InterruptedException()).when(instanceService).keepInstanceAlive(anyString());
            buildExecutor = task -> {};
        } else {
            when(instanceService.tryTouchInstance(anyString())).thenThrow(new InterruptedException());
            buildExecutor = task -> { throw new RejectedExecutionException("shut down"); };
        }
        RemoteEngineBuilder builder = createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT);
        builder.queuedKeepAlivePeriod = 50;
        assertTrue(errorFileAppears(submitBuild(builder, "interrupted-" + queued)));
        assertEquals(0, receivedBuildRequests());
    }

    @Test
    @Timeout(60)
    public void buildFailureIsReportedAfterTheWaitWasInterrupted() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch waitEnded = new CountDownLatch(1);
        File jobDirectory = Files.createDirectories(tmpDir.resolve("job_late_failure")).toFile();
        try (ExecutorService singleThread = Executors.newSingleThreadExecutor()) {
            buildExecutor = singleThread;
            RemoteInstanceConfig config = mock(RemoteInstanceConfig.class);
            when(config.getInstanceId()).thenReturn("osx-latest");
            when(config.getUrl()).thenAnswer(invocation -> {
                started.countDown();
                waitEnded.await();
                return "http://localhost:1";
            });
            RemoteEngineBuilder builder = createBuilder(1);
            Thread wait = Thread.ofVirtual().start(() -> builder.buildAsync(config, tmpDir.resolve("missing").toFile(),
                "arm64-ios", "testsdk", jobDirectory, new MetricsWriter(new SimpleMeterRegistry())));
            started.await();
            wait.interrupt();
            wait.join();
            waitEnded.countDown();
        }
        assertTrue(readError(resultLocation.resolve("job_late_failure")).contains("Failed to build remotely."));
        assertFalse(jobDirectory.exists());
    }

    @Test
    @Timeout(60)
    public void errorOnTheWaitThreadEndsWithAnErrorFile() throws Exception {
        buildExecutor = task -> { throw new OutOfMemoryError("unable to create native thread"); };
        Path resultDir = submitBuild(createBuilder(1), "no-thread");
        assertTrue(errorFileAppears(resultDir));
        assertTrue(readError(resultDir).contains("unable to create native thread"));
    }

    @Test
    @Timeout(60)
    public void errorDuringTheBuildIsReportedLikeAnException() throws Exception {
        stubSuccessfulJobPipeline("error-in-build");
        RemoteInstanceController instanceService = readyInstances();
        doThrow(new OutOfMemoryError("unable to create native thread")).when(instanceService).keepInstanceAlive(anyString());
        Path resultDir = submitBuild(createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT), "error-in-build");
        assertTrue(errorFileAppears(resultDir));
        assertTrue(readError(resultDir).contains("Failed to communicate with Extender service."));
    }

    // The cleanup deletes result directories older than extender.job-result.lifetime, also the one of a long build.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(60)
    public void outcomeIsWrittenAfterTheResultDirectoryExpired(boolean successful) throws Exception {
        stubSuccessfulJobPipeline("expired");
        stubResult();
        if (!successful) {
            builderMock.stubFor(get(urlPathEqualTo("/job_status")).willReturn(aResponse().withStatus(500)));
        }
        String jobName = "expired-" + successful;
        Path resultDir = resultLocation.resolve("job_" + jobName);
        RemoteInstanceController instanceService = readyInstances();
        doAnswer(invocation -> {
            Files.deleteIfExists(resultDir);
            return null;
        }).when(instanceService).keepInstanceAlive(anyString());
        submitBuild(createBuilder(Optional.of(instanceService), 0, BUILD_RESULT_WAIT_TIMEOUT), jobName);
        if (successful) {
            assertTrue(resultAppears(resultDir));
        } else {
            assertTrue(errorFileAppears(resultDir));
            assertTrue(readError(resultDir).contains("HTTP 500 for job_status"));
        }
    }

    @Test
    @Timeout(60)
    public void terminalEventWaitsForTheSecondAttemptToWriteTheErrorFile() throws Exception {
        stubSuccessfulJobPipeline("late-error");
        builderMock.stubFor(get(urlPathEqualTo("/job_status")).willReturn(aResponse().withStatus(500)));
        Path resultDir = resultLocation.resolve("job_late-error");
        Path blocker = Files.createDirectories(resultDir.resolve(BuilderConstants.BUILD_ERROR_FILENAME + ".tmp"));
        MetricsWriter metricsWriter = mock(MetricsWriter.class);
        doAnswer(invocation -> Files.deleteIfExists(blocker)).when(metricsWriter).measureRemoteEngineBuild(anyLong(), anyString());
        List<Boolean> errorFileAtTerminal = new CopyOnWriteArrayList<>();
        ProgressReporter reporter = mock(ProgressReporter.class);
        doAnswer(invocation -> errorFileAtTerminal.add(Files.exists(resultDir.resolve(BuilderConstants.BUILD_ERROR_FILENAME))))
                .when(reporter).terminal(anyBoolean(), anyString());
        progressService = mock(BuildProgressService.class);
        when(progressService.reporterFor(anyString())).thenReturn(reporter);
        Path projectDirectory = Files.createDirectories(tmpDir.resolve("late-error").resolve("upload"));
        Files.writeString(projectDirectory.resolve("main.cpp"), "int main() { return 0; }");
        File jobDirectory = Files.createDirectories(tmpDir.resolve("late-error").resolve("job_late-error")).toFile();
        createBuilder(0).buildAsync(mockInstanceConfig(), projectDirectory.toFile(), "arm64-ios", "testsdk", jobDirectory, metricsWriter);
        assertEquals(List.of(true), errorFileAtTerminal);
    }

    @Test
    @Timeout(60)
    public void instanceIsTouchedAgainBeforeTheBuildAfterAFailedWait() throws Exception {
        stubSuccessfulJobPipeline("failed-wait");
        stubResult();
        RemoteInstanceController instanceService = mock(RemoteInstanceController.class); // tryTouchInstance: false
        doThrow(new TimeoutException("no capacity")).when(instanceService).touchInstance(anyString());
        assertTrue(resultAppears(submitBuild(createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT), "failed-wait")));
        verify(instanceService).touchInstance(anyString());
        verify(instanceService).tryTouchInstance(anyString());
    }

    @Test
    @Timeout(60)
    public void waitThreadGetsItsNameBackAfterARejectedBuild() throws Exception {
        stubSuccessfulJobPipeline("wait-name");
        stubResult();
        buildExecutor = task -> { throw new RejectedExecutionException("shut down"); };
        List<String> names = new CopyOnWriteArrayList<>();
        RemoteInstanceController instanceService = mock(RemoteInstanceController.class);
        doAnswer(invocation -> names.add(Thread.currentThread().getName())).when(instanceService).touchInstance(anyString());
        when(instanceService.tryTouchInstance(anyString())).thenReturn(false, true);
        assertTrue(resultAppears(submitBuild(createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT), "wait-name")));
        assertEquals(List.of("remote-build-wait-job_wait-name", "remote-build-wait-job_wait-name"), names);
    }

    @Test
    @Timeout(60)
    public void secondCheckRunsUnderTheNameOfItsJob() throws Exception {
        stubSuccessfulJobPipeline("thread-name");
        stubResult();
        List<String> names = new CopyOnWriteArrayList<>();
        RemoteInstanceController instanceService = mock(RemoteInstanceController.class);
        when(instanceService.tryTouchInstance(anyString())).thenAnswer(invocation -> names.add(Thread.currentThread().getName()));
        assertTrue(resultAppears(submitBuild(createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT), "thread-name")));
        assertEquals(List.of("async-build-job_thread-name"), names);
    }

    @Test
    @Timeout(60)
    public void failureAfterTheResultKeepsTheResult() throws Exception {
        stubSuccessfulJobPipeline("late-failure");
        stubResult();
        Path projectDirectory = Files.createDirectories(tmpDir.resolve("late_failure"));
        File jobDirectory = Files.createDirectories(tmpDir.resolve("job_result_first")).toFile();
        MetricsWriter metricsWriter = mock(MetricsWriter.class);
        doThrow(new IllegalArgumentException("meter rejected")).when(metricsWriter).measureRemoteEngineBuild(anyLong(), anyString());
        createBuilder(1).buildAsync(mockInstanceConfig(), projectDirectory.toFile(), "arm64-ios", "testsdk", jobDirectory, metricsWriter);
        Path resultDir = resultLocation.resolve("job_result_first");
        assertTrue(resultDir.resolve(BuilderConstants.BUILD_RESULT_FILENAME).toFile().exists());
        assertFalse(resultDir.resolve(BuilderConstants.BUILD_ERROR_FILENAME).toFile().exists());
        assertFalse(jobDirectory.exists());
    }

    @Test
    @Timeout(60)
    public void timeOfTheSecondCheckCountsAsWakeTime() throws Exception {
        stubSuccessfulJobPipeline("slow-check");
        stubResult();
        RemoteInstanceController instanceService = mock(RemoteInstanceController.class);
        when(instanceService.tryTouchInstance(anyString())).thenAnswer(invocation -> {
            Thread.sleep(2_000);
            return true;
        });
        Path projectDirectory = Files.createDirectories(tmpDir.resolve("slow_check"));
        File jobDirectory = Files.createDirectories(tmpDir.resolve("job_slow_check")).toFile();
        MetricsWriter metricsWriter = mock(MetricsWriter.class);
        createBuilder(Optional.of(instanceService), 1, BUILD_RESULT_WAIT_TIMEOUT).buildAsync(mockInstanceConfig(),
            projectDirectory.toFile(), "arm64-ios", "testsdk", jobDirectory, metricsWriter);
        verify(metricsWriter).measureRemoteEngineBuild(longThat(time -> time >= 2_000), anyString());
    }

    @Test
    @Timeout(60)
    public void failureBeforeTheUploadEndsWithAnErrorFile() throws Exception {
        File jobDirectory = Files.createDirectories(tmpDir.resolve("job_nosource")).toFile();
        createBuilder(1).buildAsync(mockInstanceConfig(), tmpDir.resolve("missing").toFile(), "arm64-ios", "testsdk",
            jobDirectory, new MetricsWriter(new SimpleMeterRegistry()));
        assertTrue(readError(resultLocation.resolve("job_nosource")).contains("Failed to build remotely."));
        assertFalse(jobDirectory.exists());
    }

    // buildHttpEntity is exercised on the happy path of every build; #974 left it untested. These
    // also guard the try-with-resources that closes the Files.walk directory stream.
    @Test
    public void buildHttpEntityArchivesRegularFilesWithRelativePaths() throws Exception {
        Path project = Files.createDirectories(tmpDir.resolve("entity-happy").resolve("upload"));
        Files.writeString(project.resolve("a.txt"), "alpha");
        Files.createDirectories(project.resolve("sub").resolve("deep"));
        Files.writeString(project.resolve("sub").resolve("b.txt"), "bravo");
        Files.writeString(project.resolve("sub").resolve("deep").resolve("c.txt"), "charlie");

        File archive = tmpDir.resolve("entity-happy-archive.zip").toFile();
        HttpEntity entity = createBuilder(1).buildHttpEntity(project.toFile(), archive);

        assertNotNull(entity);
        assertEquals(Set.of("a.txt", "sub/b.txt", "sub/deep/c.txt"), zipEntryNames(archive));
        assertArrayEquals("bravo".getBytes(StandardCharsets.UTF_8), zipEntryBytes(archive, "sub/b.txt"));
    }

    @Test
    public void buildHttpEntityExcludesMagicFilesAtAnyDepth() throws Exception {
        Path project = Files.createDirectories(tmpDir.resolve("entity-magic").resolve("upload"));
        Files.writeString(project.resolve("keep.txt"), "keep");
        Files.writeString(project.resolve(ExtenderConst.SOURCE_CODE_ARCHIVE_MAGIC_NAME), "x");
        Files.writeString(project.resolve(DataCacheService.FILE_CACHE_INFO_FILE), "x");
        Path sub = Files.createDirectories(project.resolve("sub"));
        Files.writeString(sub.resolve(ExtenderConst.SOURCE_CODE_ARCHIVE_MAGIC_NAME), "x");
        Files.writeString(sub.resolve(DataCacheService.FILE_CACHE_INFO_FILE), "x");

        File archive = tmpDir.resolve("entity-magic-archive.zip").toFile();
        createBuilder(1).buildHttpEntity(project.toFile(), archive);

        assertEquals(Set.of("keep.txt"), zipEntryNames(archive));
    }

    @Test
    public void buildHttpEntitySkipsUnreadableFileButKeepsOthers() throws Exception {
        Path project = Files.createDirectories(tmpDir.resolve("entity-unreadable").resolve("upload"));
        Files.writeString(project.resolve("readable.txt"), "ok");
        File blocked = Files.writeString(project.resolve("blocked.txt"), "secret").toFile();
        assumeTrue(blocked.setReadable(false, false) && !blocked.canRead(),
            "Filesystem ignores the read-permission bit (e.g. running as root); skipping");

        File archive = tmpDir.resolve("entity-unreadable-archive.zip").toFile();
        createBuilder(1).buildHttpEntity(project.toFile(), archive);

        // The unreadable file is swallowed with a LOGGER.warn and the build proceeds without it.
        assertEquals(Set.of("readable.txt"), zipEntryNames(archive));
    }

    @Test
    public void buildHttpEntityOnMissingProjectDirectoryThrowsExtenderException() {
        File missing = tmpDir.resolve("does-not-exist").toFile();
        File archive = tmpDir.resolve("missing-archive.zip").toFile();

        // Files.walk on a missing directory fails; buildHttpEntity wraps it so buildAsync can
        // surface it as a RemoteBuildException instead of leaking a raw IOException.
        assertThrows(ExtenderException.class,
            () -> createBuilder(1).buildHttpEntity(missing, archive));
    }

    private boolean errorFileAppears(Path resultDir) throws InterruptedException {
        return waitFor(() -> resultDir.resolve(BuilderConstants.BUILD_ERROR_FILENAME).toFile().exists(), 15_000);
    }

    private static String readError(Path resultDir) throws Exception {
        return Files.readString(resultDir.resolve(BuilderConstants.BUILD_ERROR_FILENAME));
    }

    private static Set<String> zipEntryNames(File archive) throws Exception {
        Set<String> names = new HashSet<>();
        try (ZipFile zf = new ZipFile(archive)) {
            zf.stream().forEach(entry -> names.add(entry.getName().replace('\\', '/')));
        }
        return names;
    }

    private static byte[] zipEntryBytes(File archive, String name) throws Exception {
        try (ZipFile zf = new ZipFile(archive)) {
            ZipEntry entry = zf.getEntry(name);
            assertNotNull(entry, "archive is missing entry " + name);
            try (InputStream in = zf.getInputStream(entry)) {
                return in.readAllBytes();
            }
        }
    }
}
