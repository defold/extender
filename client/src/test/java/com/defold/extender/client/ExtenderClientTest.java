package com.defold.extender.client;

import org.apache.http.HttpEntity;
import org.apache.http.StatusLine;
import org.apache.http.client.ClientProtocolException;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.entity.EntityBuilder;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.entity.AbstractHttpEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.DefaultHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;


import org.apache.james.mime4j.dom.BinaryBody;
import org.apache.james.mime4j.dom.Body;
import org.apache.james.mime4j.dom.Entity;
import org.apache.james.mime4j.dom.Message;
import org.apache.james.mime4j.dom.Multipart;
import org.apache.james.mime4j.message.DefaultMessageBuilder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.sun.net.httpserver.HttpServer;

import org.apache.http.Header;
import org.apache.http.HttpResponse;
import org.apache.http.message.BasicHeader;
import org.apache.http.message.BasicStatusLine;
import org.apache.http.ProtocolVersion;

public class ExtenderClientTest extends Mockito {
    @TempDir
    Path tempDir;

    @BeforeAll
    public static void beforeClass() {
        File buildDir = new File("build");
        buildDir.mkdirs();
    }

    @AfterAll
    public static void cleanup() {
        File buildLog = new File("build.log");
        buildLog.delete();
    }

    @Test
    public void testClientHeaders() throws Exception {
        try {
            final String HDR_NAME_1 = "x-custom-defold-header1";
            final String HDR_VALUE_1 = "my custom header1";
            final String HDR_NAME_2 = "x-custom-defold-header2";
            final String HDR_VALUE_2 = "my custom header2";
            DefaultHttpClient httpClient = Mockito.mock(DefaultHttpClient.class);

            ExtenderClient extenderClient = new ExtenderClient(null, httpClient, "http://localhost");
            extenderClient.setHeader(HDR_NAME_1, HDR_VALUE_1);
            extenderClient.setHeader(HDR_NAME_2, HDR_VALUE_2);

            HttpUriRequest request = extenderClient.createGetRequest("http://localhost/health");
            assertEquals(HDR_VALUE_1, request.getFirstHeader(HDR_NAME_1).getValue());
            assertEquals(HDR_VALUE_2, request.getFirstHeader(HDR_NAME_2).getValue());
        }
        catch (Exception e) {
            System.out.println("ERROR LOG:");
            throw e;
        }
    }

    @Test()
    public void testClientHandleHTTPError() throws ClientProtocolException, IOException, ExtenderClientException, ClassNotFoundException, InstantiationException, IllegalAccessException, IllegalArgumentException, InvocationTargetException, NoSuchMethodException, SecurityException, NoSuchFieldException {
        DefaultHttpClient httpClient = Mockito.mock(DefaultHttpClient.class);
        CloseableHttpResponse httpResponse = Mockito.mock(CloseableHttpResponse.class);
        StatusLine statusLine = Mockito.mock(StatusLine.class);

        when(statusLine.getStatusCode()).thenReturn(401);
        when(httpResponse.getStatusLine()).thenReturn(statusLine);
        when(httpResponse.getEntity()).thenReturn(
            EntityBuilder.create()
            .setStream(new ByteArrayInputStream("Unauthorized".getBytes()))
            .build()
        );
        when(httpClient.execute(Mockito.any(HttpGet.class))).thenReturn(httpResponse);
        when(httpClient.execute(Mockito.any(HttpPost.class))).thenReturn(httpResponse);

        File cacheDir = new File("build");
        File targetDir = new File("output");
        File log = new File("build.log");

        File a = new File("build/a");
        File b = new File("build/b");
        File c = new File("build/c");
        FileExtenderResource aRes = new FileExtenderResource(a);
        FileExtenderResource bRes = new FileExtenderResource(b);
        FileExtenderResource cRes = new FileExtenderResource(c);

        a.deleteOnExit();
        b.deleteOnExit();
        c.deleteOnExit();

        TestUtils.writeToFile("build/a", "a");
        TestUtils.writeToFile("build/b", "b");
        TestUtils.writeToFile("build/c", "c");

        List<ExtenderResource> inputFiles = new ArrayList<>();
        inputFiles.add(aRes);
        inputFiles.add(bRes);
        inputFiles.add(cRes);

        Class<?> mockExtenderClientClass = Class.forName("com.defold.extender.client.ExtenderClient");
        ExtenderClient extenderClient = (ExtenderClient) mockExtenderClientClass.getDeclaredConstructor(String.class, File.class).newInstance("http://localhost", cacheDir);
        Field field = mockExtenderClientClass.getDeclaredField("httpClient");
        field.setAccessible(true);
        field.set(extenderClient, httpClient);

        assertThrows(ExtenderClientException.class, () -> {
            extenderClient.build("js-web", "aaaaaaaa", inputFiles, targetDir, log);
        });
        
    }

    private HttpResponse mockResponse(int statusCode, byte[] body, Header... headers) {
        CloseableHttpResponse response = Mockito.mock(CloseableHttpResponse.class);
        when(response.getStatusLine()).thenReturn(
                new BasicStatusLine(new ProtocolVersion("HTTP", 1, 1), statusCode, ""));
        when(response.getEntity()).thenReturn(
                body == null ? null : EntityBuilder.create().setStream(new ByteArrayInputStream(body)).build());
        for (Header header : headers) {
            when(response.getFirstHeader(header.getName())).thenReturn(header);
        }
        return response;
    }

    // mocks a full successful async build: /query 404, /build_async accepted,
    // /job_status done, /job_result zip bytes, /job_progress as given
    private DefaultHttpClient mockBuildHttpClient(int progressStatusCode, String progressSseBody) throws IOException {
        DefaultHttpClient httpClient = Mockito.mock(DefaultHttpClient.class);
        when(httpClient.execute(Mockito.any(HttpPost.class))).thenAnswer(invocation -> {
            HttpPost request = invocation.getArgument(0);
            if (request.getURI().toString().contains("/build_async")) {
                return mockResponse(200, "job123".getBytes(), new BasicHeader("X-TraceId", "trace123"));
            }
            return mockResponse(404, "no cache".getBytes()); // /query: caching unsupported
        });
        when(httpClient.execute(Mockito.any(HttpGet.class))).thenAnswer(invocation -> {
            HttpGet request = invocation.getArgument(0);
            String uri = request.getURI().toString();
            if (uri.contains("/job_progress")) {
                return mockResponse(progressStatusCode, progressSseBody.getBytes(StandardCharsets.UTF_8));
            }
            if (uri.contains("/job_status")) {
                return mockResponse(200, "1".getBytes());
            }
            if (uri.contains("/job_result")) {
                return mockResponse(200, "zipcontent".getBytes());
            }
            return mockResponse(404, new byte[0]);
        });
        return httpClient;
    }

    private static List<ExtenderResource> progressTestSources(File dir) throws IOException {
        File src = new File(dir, "source.cpp");
        Files.write(src.toPath(), "int main() {}".getBytes());
        src.deleteOnExit();
        List<ExtenderResource> sources = new ArrayList<>();
        sources.add(new FileExtenderResource(src));
        return sources;
    }

    @Test
    public void testBuildWithProgressListener() throws Exception {
        String sse = "id:1\n"
                + "data:{\"jobId\":\"job123\",\"seq\":1,\"ts\":1,\"stage\":\"SDK\",\"detail\":\"Downloading\",\"percent\":1,\"terminal\":false}\n"
                + "\n"
                + ":ka\n"
                + "\n"
                + "id:2\n"
                + "data:{\"jobId\":\"job123\",\"seq\":2,\"ts\":2,\"stage\":\"COMPILING\",\"detail\":\"ext1\",\"percent\":55,\"extension\":\"ext1\",\"currentFile\":12,\"totalFiles\":34,\"terminal\":false}\n"
                + "\n"
                + "id:3\n"
                + "data:{\"jobId\":\"job123\",\"seq\":3,\"ts\":3,\"stage\":\"SUCCESS\",\"detail\":\"done\",\"percent\":100,\"terminal\":true}\n"
                + "\n";

        String oldSleepTimeout = System.setProperty("com.defold.extender.client.build-sleep-timeout", "10");
        try {
            File cacheDir = Files.createTempDirectory("progress-test-cache").toFile();
            cacheDir.deleteOnExit();
            File destination = new File(cacheDir, "build.zip");
            File log = new File(cacheDir, "build.log");

            ExtenderClient extenderClient = new ExtenderClient(new ExtenderClientCache(cacheDir),
                    mockBuildHttpClient(200, sse), "http://localhost");

            List<String> events = Collections.synchronizedList(new ArrayList<>());
            CountDownLatch terminalSeen = new CountDownLatch(1);
            ExtenderProgressListener listener = (stage, detail, percent, currentFile, totalFiles) -> {
                events.add(String.format("%s:%d:%d/%d", stage, percent, currentFile, totalFiles));
                if (ExtenderBuildStage.SUCCESS.equals(stage) || ExtenderBuildStage.ERROR.equals(stage)) {
                    terminalSeen.countDown();
                }
            };

            extenderClient.build("x86_64-linux", "testsdk1", progressTestSources(cacheDir), destination, log, listener);

            assertTrue(destination.exists());
            assertEquals("zipcontent", new String(Files.readAllBytes(destination.toPath())));
            assertTrue(terminalSeen.await(5, TimeUnit.SECONDS), "listener never saw the terminal event");
            assertTrue(events.contains("SDK:1:-1/-1"), "events: " + events);
            assertTrue(events.contains("COMPILING:55:12/34"), "events: " + events);
            assertTrue(events.contains("SUCCESS:100:-1/-1"), "events: " + events);
        } finally {
            restoreProperty("com.defold.extender.client.build-sleep-timeout", oldSleepTimeout);
        }
    }

    @Test
    public void testBuildSucceedsWhenServerHasNoProgressSupport() throws Exception {
        String oldSleepTimeout = System.setProperty("com.defold.extender.client.build-sleep-timeout", "10");
        try {
            File cacheDir = Files.createTempDirectory("progress-test-cache-404").toFile();
            cacheDir.deleteOnExit();
            File destination = new File(cacheDir, "build.zip");
            File log = new File(cacheDir, "build.log");

            // old server: /job_progress answers 404; the build must be unaffected
            ExtenderClient extenderClient = new ExtenderClient(new ExtenderClientCache(cacheDir),
                    mockBuildHttpClient(404, "not found"), "http://localhost");

            List<String> events = Collections.synchronizedList(new ArrayList<>());
            ExtenderProgressListener listener = (stage, detail, percent, currentFile, totalFiles) ->
                    events.add(stage);

            extenderClient.build("x86_64-linux", "testsdk2", progressTestSources(cacheDir), destination, log, listener);

            assertTrue(destination.exists());
            assertEquals("zipcontent", new String(Files.readAllBytes(destination.toPath())));
            assertTrue(events.isEmpty(), "no progress events expected from an old server, got: " + events);
        } finally {
            restoreProperty("com.defold.extender.client.build-sleep-timeout", oldSleepTimeout);
        }
    }

    // plays a build through a mocked server where the job endpoints answer as given
    private static class BuildRun {
        final List<HttpUriRequest> requests = new ArrayList<>();
        ExtenderClientException error;
        File destination;
        File log;
        boolean cached;

        List<String> paths() {
            return requests.stream().map(request -> request.getURI().getPath()).toList();
        }
    }

    private BuildRun runBuild(int statusCode, String statusBody, int resultCode, String resultBody) throws Exception {
        return runBuild(statusCode, statusBody, resultCode, resultBody, "build.log");
    }

    private BuildRun runBuild(int statusCode, String statusBody, int resultCode, String resultBody, String logName) throws Exception {
        BuildRun run = new BuildRun();
        DefaultHttpClient httpClient = Mockito.mock(DefaultHttpClient.class);
        when(httpClient.execute(Mockito.any(HttpUriRequest.class))).thenAnswer(invocation -> {
            HttpUriRequest request = invocation.getArgument(0);
            run.requests.add(request);
            String path = request.getURI().getPath();
            if (path.startsWith("/build_async")) {
                return mockResponse(200, "job123".getBytes(), new BasicHeader("X-TraceId", "trace123"));
            }
            if (path.equals("/job_status")) {
                HttpResponse response = mockResponse(statusCode, statusBody.getBytes(StandardCharsets.UTF_8));
                // a charset the JVM doesn't know must not hide the actual error
                ((AbstractHttpEntity) response.getEntity()).setContentType("text/html; charset=bogus");
                return response;
            }
            if (path.equals("/job_result")) {
                return mockResponse(resultCode, resultBody == null ? null : resultBody.getBytes());
            }
            return mockResponse(404, new byte[0]);
        });

        String oldSleepTimeout = System.setProperty("com.defold.extender.client.build-sleep-timeout", "10");
        try {
            File sourceDir = Files.createTempDirectory(tempDir, "source").toFile();
            File cacheDir = Files.createTempDirectory(tempDir, "cache").toFile();
            run.destination = new File(sourceDir, "build.zip");
            run.log = new File(sourceDir, logName);
            List<ExtenderResource> sources = progressTestSources(sourceDir);
            ExtenderClientCache cache = new ExtenderClientCache(cacheDir);
            if (run.log.getParentFile().exists()) {
                Files.writeString(run.log.toPath(), "log of a previous build");
            }

            ExtenderClient extenderClient = new ExtenderClient(cache, httpClient, "http://localhost");
            extenderClient.setHeader("X-Test", "1");
            extenderClient.setHeader("Accept", "text/plain");
            try {
                extenderClient.build("x86_64-linux", "testsdk", sources, run.destination, run.log);
            } catch (ExtenderClientException e) {
                run.error = e;
            }
            run.cached = cache.isCached("x86_64-linux", cache.calcKey("x86_64-linux", "testsdk", sources));
        } finally {
            restoreProperty("com.defold.extender.client.build-sleep-timeout", oldSleepTimeout);
        }
        return run;
    }

    private static void assertPollingError(BuildRun run, String... expectedParts) throws IOException {
        assertNotNull(run.error, "the build must fail");
        for (String part : expectedParts) {
            assertTrue(run.error.getMessage().contains(part), "'" + part + "' not in message: " + run.error.getMessage());
        }
        assertTrue(run.error.getMessage().contains("jobId - job123, traceId - trace123"), run.error.getMessage());
        assertEquals(run.error.getMessage(), Files.readString(run.log.toPath()));
        assertFalse(run.destination.exists(), "nothing must be written to the destination");
        assertFalse(run.cached, "a failed build must not be cached");
    }

    @Test
    public void testBuildSendsHeadersOnEveryRequest() throws Exception {
        BuildRun run = runBuild(200, "1", 200, "zipcontent");

        assertNull(run.error);
        assertEquals("zipcontent", Files.readString(run.destination.toPath()));
        assertEquals(List.of("/query", "/build_async/x86_64-linux/testsdk", "/job_status", "/job_result"), run.paths());
        for (HttpUriRequest request : run.requests) {
            assertNotNull(request.getFirstHeader("X-Test"), "no custom header on " + request.getURI());
            assertEquals("1", request.getFirstHeader("X-Test").getValue());
        }

        // the server can't answer the job requests as text/plain
        for (HttpUriRequest request : run.requests.subList(2, 4)) {
            assertEquals("*/*", request.getFirstHeader("Accept").getValue());
        }

        // set for the test task in build.gradle
        String user = System.getenv("DM_EXTENDER_USERNAME");
        String password = System.getenv("DM_EXTENDER_PASSWORD");
        assumeTrue(user != null && password != null);
        String authorization = "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        for (HttpUriRequest request : run.requests) {
            assertNotNull(request.getFirstHeader("Authorization"), "no authorization on " + request.getURI());
            assertEquals(authorization, request.getFirstHeader("Authorization").getValue());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {202, 403, 503})
    public void testJobStatusHttpError(int statusCode) throws Exception {
        BuildRun run = runBuild(statusCode, "<!doctype html>Error", 200, "zipcontent");
        assertPollingError(run, "job_status", String.valueOf(statusCode));
        assertFalse(run.paths().contains("/job_result"));
    }

    @ParameterizedTest
    @CsvSource({"403,200,job_status", "200,502,job_result"})
    public void testHttpErrorWithUnwritableLog(int statusCode, int resultCode, String endpoint) throws Exception {
        BuildRun run = runBuild(statusCode, "2", resultCode, "", "missing/build.log");
        assertNotNull(run.error, "the build must fail");
        assertTrue(run.error.getMessage().startsWith(endpoint + " request failed"), run.error.getMessage());
    }

    @Test
    public void testJobStatusMalformedBody() throws Exception {
        String page = "<!doctype html>100% Sign in f\u00fcr";
        // the emoji is where the body is cut
        String body = page + "x".repeat(255 - page.length()) + "\uD83D\uDE00" + "x".repeat(10000);
        BuildRun run = runBuild(200, body, 200, "zipcontent");
        assertPollingError(run, "job_status", "100% Sign in f\u00fcr");
        assertTrue(run.error.getMessage().length() < 1000, "the body must be truncated");
    }

    @ParameterizedTest
    @CsvSource({"1,502", "2,502", "1,302", "1,202"})
    public void testJobResultHttpError(String jobStatus, int resultCode) throws Exception {
        BuildRun run = runBuild(200, jobStatus, resultCode, "<!doctype html>Error");
        assertPollingError(run, "job_result", String.valueOf(resultCode));
    }

    @ParameterizedTest
    @NullAndEmptySource
    public void testEmptyJobResult(String resultBody) throws Exception {
        BuildRun run = runBuild(200, "1", 200, resultBody);
        assertNotNull(run.error, "the build must fail");
        assertEquals("job_result request returned an empty body: jobId - job123, traceId - trace123", run.error.getMessage());
        assertEquals(run.error.getMessage(), Files.readString(run.log.toPath()));
        assertFalse(run.cached, "a failed build must not be cached");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testEmptyJobResultIsNotCached(boolean chunked) throws Exception {
        List<String> results = Collections.synchronizedList(new ArrayList<>(List.of("", "zipcontent")));
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("X-TraceId", "trace123");
            String body = path.equals("/job_result") ? results.remove(0) : path.startsWith("/build_async") ? "job123" : "1";
            // 0 is a chunked response, -1 is "Content-Length: 0"
            long length = chunked ? 0 : body.isEmpty() ? -1 : body.length();
            exchange.sendResponseHeaders(path.equals("/query") ? 404 : 200, length);
            if (!body.isEmpty()) {
                exchange.getResponseBody().write(body.getBytes());
            }
            exchange.close();
        });
        server.start();
        String oldSleepTimeout = System.setProperty("com.defold.extender.client.build-sleep-timeout", "10");
        try {
            String url = "http://localhost:" + server.getAddress().getPort();
            File cacheDir = Files.createDirectory(tempDir.resolve("cache")).toFile();
            Path destination = tempDir.resolve("build.zip");
            Path log = tempDir.resolve("build.log");
            List<ExtenderResource> sources = progressTestSources(tempDir.toFile());

            ExtenderClientException error = assertThrows(ExtenderClientException.class, () ->
                new ExtenderClient(url, cacheDir).build("x86_64-linux", "testsdk", sources, destination.toFile(), log.toFile()));
            assertTrue(error.getMessage().contains("empty body: jobId - job123, traceId - trace123"), error.getMessage());
            assertEquals(error.getMessage(), Files.readString(log));

            new ExtenderClient(url, cacheDir).build("x86_64-linux", "testsdk", sources, destination.toFile(), log.toFile());
            assertEquals("zipcontent", Files.readString(destination));
        } finally {
            server.stop(0);
            restoreProperty("com.defold.extender.client.build-sleep-timeout", oldSleepTimeout);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/job_status", "/job_result"})
    public void testJobRequestsDoNotFollowRedirects(String redirectedPath) throws Exception {
        List<String> paths = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            paths.add(path);
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("X-TraceId", "trace123");
            exchange.getResponseHeaders().set("Location", "/login");
            byte[] body = (path.startsWith("/build_async") ? "job123" : "1").getBytes();
            exchange.sendResponseHeaders(path.equals(redirectedPath) ? 302 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String oldSleepTimeout = System.setProperty("com.defold.extender.client.build-sleep-timeout", "10");
        try {
            File cacheDir = Files.createDirectory(tempDir.resolve("cache")).toFile();
            File destination = tempDir.resolve("build.zip").toFile();
            ExtenderClient extenderClient = new ExtenderClient("http://localhost:" + server.getAddress().getPort(), cacheDir) {
                @Override
                String queryCache(List<ExtenderResource> sourceResources) {
                    return null;
                }
            };
            ExtenderClientException error = assertThrows(ExtenderClientException.class, () ->
                extenderClient.build("x86_64-linux", "testsdk", progressTestSources(tempDir.toFile()), destination, tempDir.resolve("build.log").toFile()));
            assertTrue(error.getMessage().contains("302"), error.getMessage());
            assertFalse(destination.exists());
            assertFalse(paths.contains("/login"), "requests: " + paths);
        } finally {
            server.stop(0);
            restoreProperty("com.defold.extender.client.build-sleep-timeout", oldSleepTimeout);
        }
    }

    @Test
    public void testJobRequestsKeepClientConfig() throws Exception {
        CloseableHttpClient httpClient = HttpClients.custom()
            .setDefaultRequestConfig(RequestConfig.custom().setSocketTimeout(1234).build())
            .build();
        HttpGet request = new ExtenderClient(null, httpClient, "http://localhost").createJobRequest("job_status", "job123");
        assertEquals(1234, request.getConfig().getSocketTimeout());
        assertFalse(request.getConfig().isRedirectsEnabled());
    }

    @Test
    public void testJobErrorDoesNotWaitForBody() throws Exception {
        CountDownLatch finished = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(403, 100);
            exchange.getResponseBody().write("partial".getBytes());
            exchange.getResponseBody().flush();
            try {
                finished.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try (CloseableHttpClient httpClient = HttpClients.createDefault()) {
            ExtenderClient extenderClient = new ExtenderClient(null, httpClient, "http://localhost:" + server.getAddress().getPort());
            HttpGet request = extenderClient.createJobRequest("job_status", "job123");
            HttpResponse response = httpClient.execute(request);
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThrows(ExtenderClientException.class, () ->
                extenderClient.checkJobResponse(request, response, "job_status", "job123", "trace123", tempDir.resolve("build.log").toFile())));
        } finally {
            finished.countDown();
            server.stop(0);
        }
    }

    private static void restoreProperty(String name, String oldValue) {
        if (oldValue == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, oldValue);
        }
    }

    private static Stream<Arguments> uploadData() {
        return Stream.of(
            Arguments.of("{\"files\":[{\"cached\":true,\"path\":\"build/a\"},{\"cached\":true,\"path\":\"build/b\"},{\"cached\":false,\"path\":\"build/c\"}]}", List.of("build/c")),
            Arguments.of("{\"files\":[]}", List.of("build/a", "build/b", "build/c")),
            Arguments.of(null, List.of("build/a", "build/b", "build/c"))
        );
    }
    @ParameterizedTest
    @MethodSource("uploadData")
    public void testUploadStructure(String cacheResponse, List<String> expectedFilenames) throws Exception {
        try {
            ExtenderClient extenderClient = Mockito.mock(ExtenderClient.class);
            when(extenderClient.queryCache(anyList())).thenReturn(cacheResponse);
            when(extenderClient.createBuildRequestPayload(anyList())).thenCallRealMethod();

            File a = new File("build/a");
            File b = new File("build/b");
            File c = new File("build/c");
            File e = new File("build/.DS_Store");
            FileExtenderResource aRes = new FileExtenderResource(a);
            FileExtenderResource bRes = new FileExtenderResource(b);
            FileExtenderResource cRes = new FileExtenderResource(c);
            FileExtenderResource eRes = new FileExtenderResource(e);

            a.deleteOnExit();
            b.deleteOnExit();
            c.deleteOnExit();
            e.deleteOnExit();

            TestUtils.writeToFile("build/a", "a");
            TestUtils.writeToFile("build/b", "b");
            TestUtils.writeToFile("build/c", "c");
            TestUtils.writeToFile("build/e", "e");

            List<ExtenderResource> inputFiles = new ArrayList<>();
            inputFiles.add(aRes);
            inputFiles.add(bRes);
            inputFiles.add(cRes);
            inputFiles.add(eRes);

            HttpEntity entity = extenderClient.createBuildRequestPayload(inputFiles);
            assertNotNull(entity);
            
            DefaultMessageBuilder builder = new DefaultMessageBuilder();
            builder.setContentDecoding(true);

            String headers = "Content-Type: " + entity.getContentType().getValue() + "\r\n\r\n";

            byte[] byteHeader = headers.getBytes();
            byte[] byteBody = EntityUtils.toByteArray(entity);
            byte[] res = new byte[byteHeader.length + byteBody.length];
            for (int i = 0; i < byteHeader.length; ++i) {
                res[i] = byteHeader[i];
            }
            for (int i = byteHeader.length; i < byteHeader.length + byteBody.length; ++i) {
                res[i] = byteBody[i - byteHeader.length];
            }
            Message message = builder.parseMessage(new ByteArrayInputStream(res));
            Body body = message.getBody();

            assertTrue(body instanceof Multipart);
            Multipart multipart = (Multipart) body;
            List<Entity> parts = multipart.getBodyParts();

            Entity sourceCodeArchiveEntity = null;

            for (Entity part : parts) {
                if (part.getFilename().equals(ExtenderClient.SOURCE_CODE_ARCHIVE_MAGIC_NAME)) {
                    sourceCodeArchiveEntity = part;
                    break;
                }
            }
            assertNotNull(sourceCodeArchiveEntity);
            assertTrue(sourceCodeArchiveEntity.getBody() instanceof BinaryBody);
            BinaryBody archiveBody = (BinaryBody)sourceCodeArchiveEntity.getBody();
            try (ZipInputStream zis = new ZipInputStream(archiveBody.getInputStream())) {
                ZipEntry zipEntry = zis.getNextEntry();
                List<String> zipEntriesFilenames = new ArrayList<>();
                while (zipEntry != null) {
                    zipEntriesFilenames.add(zipEntry.getName());
                    zipEntry = zis.getNextEntry();
                }
                assertTrue(
                    expectedFilenames.size() == zipEntriesFilenames.size() &&
                    expectedFilenames.containsAll(zipEntriesFilenames) &&
                    zipEntriesFilenames.containsAll(expectedFilenames)
                );
            }
        }
        catch (Exception e) {
            System.out.println("ERROR LOG:");
            throw e;
        }
    }
}
