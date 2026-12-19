package com.defold.extender.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.apache.http.client.HttpClient;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.RequestBuilder;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.DefaultHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

// every response must give its connection back, without waiting for the rest of the body
public class ExtenderClientConnectionTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private record Answer(int status, String contentType, String body, boolean stalled) {}

    @TempDir
    Path tempDir;

    private final Map<String, Answer> answers = new ConcurrentHashMap<>();
    private final ExecutorService serverThreads = Executors.newCachedThreadPool();
    private final PoolingHttpClientConnectionManager connections = new PoolingHttpClientConnectionManager();
    private HttpServer server;
    private CloseableHttpClient httpClient;
    private ExtenderClient extenderClient;
    private String oldSleepTimeout;

    @BeforeEach
    public void setUp() throws Exception {
        answerNormally();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(serverThreads);
        server.createContext("/", this::handle);
        server.start();

        oldSleepTimeout = System.setProperty("com.defold.extender.client.build-sleep-timeout", "10");
        httpClient = HttpClients.custom()
            .setConnectionManager(connections)
            .setDefaultRequestConfig(RequestConfig.custom().setExpectContinueEnabled(true).build())
            .build();
        File cacheDir = Files.createDirectory(tempDir.resolve("cache")).toFile();
        extenderClient = new ExtenderClient(new ExtenderClientCache(cacheDir), httpClient, url());
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (oldSleepTimeout == null) {
            System.clearProperty("com.defold.extender.client.build-sleep-timeout");
        } else {
            System.setProperty("com.defold.extender.client.build-sleep-timeout", oldSleepTimeout);
        }
        httpClient.close();
        server.stop(0);
        serverThreads.shutdownNow();
    }

    private String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    private void answerNormally() {
        answers.put("/query", new Answer(404, "text/plain", "no cache", false));
        answers.put("/build_async", new Answer(200, "text/plain", "job123", false));
        answers.put("/job_status", new Answer(200, "text/plain", "1", false));
        answers.put("/job_result", new Answer(200, "application/zip", "zipcontent", false));
    }

    private void handle(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        Answer answer = answers.get("/" + exchange.getRequestURI().getPath().split("/")[1]);
        byte[] body = answer.body.getBytes();
        exchange.getResponseHeaders().set("Content-Type", answer.contentType);
        exchange.getResponseHeaders().set("X-TraceId", "trace123");
        // a stalled answer never gets the end of its body, the exchange stays open until the server stops
        exchange.sendResponseHeaders(answer.status, answer.stalled ? body.length + 100 : body.length);
        exchange.getResponseBody().write(body);
        exchange.getResponseBody().flush();
        if (!answer.stalled) {
            exchange.close();
        }
    }

    private void build(File destination, File log) throws Exception {
        File source = tempDir.resolve("source.cpp").toFile();
        Files.writeString(source.toPath(), "int main() {}");
        extenderClient.build("x86_64-linux", "testsdk", new ArrayList<>(List.of(new FileExtenderResource(source))), destination, log);
    }

    private void assertBuildWorks() {
        answerNormally();
        File destination = tempDir.resolve("build.zip").toFile();
        assertTimeoutPreemptively(TIMEOUT, () -> build(destination, tempDir.resolve("build.log").toFile()),
            () -> "the next build got no connection: " + connections.getTotalStats());
        assertEquals("zipcontent", assertTimeoutPreemptively(TIMEOUT, () -> Files.readString(destination.toPath())));
        assertEquals(0, connections.getTotalStats().getLeased());
        assertTrue(connections.getTotalStats().getAvailable() > 0, "connections of complete responses must be reused");
    }

    // the destination is a directory, the log is in a missing one
    @ParameterizedTest
    @CsvSource({
        "1, /job_result,  200, application/zip,           java.io.FileNotFoundException",
        "2, /job_result,  200, text/plain,                java.io.FileNotFoundException",
        "1, /build_async, 500, text/plain,                java.io.FileNotFoundException",
        "1, /build_async, 501, text/plain; charset=bogus, java.nio.charset.UnsupportedCharsetException",
        "1, /build_async, 200, text/plain; charset=bogus, java.nio.charset.UnsupportedCharsetException",
        "1, /query,       200, text/plain; charset=bogus, java.nio.charset.UnsupportedCharsetException",
    })
    public void testFailedBuildReleasesConnection(String jobStatus, String path, int status, String contentType, Class<?> cause) {
        answers.put("/job_status", new Answer(200, "text/plain", jobStatus, false));
        for (boolean stalled : new boolean[] {false, true}) {
            answers.put(path, new Answer(status, contentType, "body", stalled));
            ExtenderClientException error = assertTimeoutPreemptively(TIMEOUT, () -> assertThrows(ExtenderClientException.class, () ->
                build(tempDir.toFile(), tempDir.resolve("missing/build.log").toFile())));
            assertInstanceOf(cause, error.getCause());
        }
        assertBuildWorks();
    }

    @ParameterizedTest
    @CsvSource({"1, /job_result, 200", "2, /job_result, 200", "1, /build_async, 500"})
    @DisabledOnOs(OS.WINDOWS)
    public void testFailedWriteDoesNotWaitForBody(String jobStatus, String path, int status) throws Exception {
        answers.put("/job_status", new Answer(200, "text/plain", jobStatus, false));
        // larger than the buffer of a pipe, so writing the body fails when the reader is gone
        answers.put(path, new Answer(status, "text/plain", "x".repeat(1 << 20), true));
        File pipe = tempDir.resolve("pipe").toFile();
        assertEquals(0, new ProcessBuilder("mkfifo", pipe.getPath()).start().waitFor());
        serverThreads.submit(() -> {
            try (FileInputStream reader = new FileInputStream(pipe)) {
                return reader.readNBytes(1000);
            }
        });
        ExtenderClientException error = assertTimeoutPreemptively(TIMEOUT, () -> assertThrows(ExtenderClientException.class, () ->
            build(pipe, pipe)));
        assertInstanceOf(IOException.class, error.getCause());
        assertBuildWorks();
    }

    @Test
    public void testUnsupportedQueryDoesNotWaitForBody() {
        answers.put("/query", new Answer(404, "text/plain", "body", true));
        assertTimeoutPreemptively(TIMEOUT, () -> build(tempDir.resolve("build.zip").toFile(), tempDir.resolve("build.log").toFile()));
        assertEquals(0, connections.getTotalStats().getLeased());
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 503})
    public void testHealthDoesNotWaitForBody(int status) {
        answers.put("/health", new Answer(status, "text/plain", "body", true));
        ExtenderClient healthClient = new ExtenderClient(null, httpClient, url() + "/health");
        assertEquals(status == 200, assertTimeoutPreemptively(TIMEOUT, healthClient::health));
        assertEquals(0, connections.getTotalStats().getLeased());
    }

    // a wrapping HttpClient may send a copy of the request, aborting the original does nothing then
    @Test
    public void testClientThatCopiesRequestsReleasesConnection() throws Exception {
        HttpClient copyingClient = Mockito.mock(HttpClient.class, invocation ->
            httpClient.execute(RequestBuilder.copy(invocation.getArgument(0)).build()));
        answers.put("/health", new Answer(200, "text/plain", "body", true));
        ExtenderClient healthClient = new ExtenderClient(null, copyingClient, url() + "/health");
        assertTrue(assertTimeoutPreemptively(TIMEOUT, healthClient::health));
        assertEquals(0, connections.getTotalStats().getLeased());

        extenderClient = new ExtenderClient(new ExtenderClientCache(tempDir.resolve("cache").toFile()), copyingClient, url());
        answers.put("/job_result", new Answer(200, "application/zip", "body", true));
        assertTimeoutPreemptively(TIMEOUT, () -> assertThrows(ExtenderClientException.class, () ->
            build(tempDir.toFile(), tempDir.resolve("build.log").toFile())));
        assertEquals(0, connections.getTotalStats().getLeased());
        assertBuildWorks();
    }

    // closing a response of this client reads the rest of the body, so the request has to be aborted
    @Test
    public void testDeprecatedClientDoesNotWaitForBody() throws Exception {
        File destination = tempDir.resolve("build.zip").toFile();
        File log = tempDir.resolve("build.log").toFile();
        try (DefaultHttpClient deprecatedClient = new DefaultHttpClient()) {
            extenderClient = new ExtenderClient(new ExtenderClientCache(tempDir.resolve("cache").toFile()), deprecatedClient, url());
            answers.put("/job_result", new Answer(200, "application/zip", "body", true));
            assertTimeoutPreemptively(TIMEOUT, () -> assertThrows(ExtenderClientException.class, () -> build(tempDir.toFile(), log)));
            answerNormally();
            assertTimeoutPreemptively(TIMEOUT, () -> build(destination, log));
        }
        assertEquals("zipcontent", Files.readString(destination.toPath()));
    }

    @Test
    public void testProgressStoppedBeforeRequestReleasesConnection() {
        answers.put("/job_progress", new Answer(200, "text/event-stream", ":ka\n\n", true));
        ExtenderProgressConsumer[] consumer = new ExtenderProgressConsumer[1];
        consumer[0] = new ExtenderProgressConsumer(httpClient, url(), "job123", progressUrl -> {
            consumer[0].stop();
            return new HttpGet(progressUrl);
        }, (stage, detail, percent, currentFile, totalFiles) -> {});
        assertTimeoutPreemptively(TIMEOUT, consumer[0]::run);
        assertEquals(0, connections.getTotalStats().getLeased());
    }
}
