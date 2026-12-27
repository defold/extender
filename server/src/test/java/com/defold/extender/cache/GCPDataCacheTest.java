package com.defold.extender.cache;

import com.google.cloud.NoCredentials;
import com.google.cloud.storage.StorageOptions;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Random;

public class GCPDataCacheTest {

    private static final String KEY = "abcdef";
    private static final String METADATA =
            "{\"kind\":\"storage#object\",\"bucket\":\"bucket\",\"name\":\"" + KEY + "\",\"generation\":\"1\"}";

    private final byte[] content = new byte[5 * 1024 * 1024];
    private int metadataStatus = 200;
    private int contentStatus = 200;
    private boolean replacedAfterMetadata = false;
    private HttpServer server;
    private DataCache cache;

    @BeforeEach
    public void setUp() throws IOException {
        new Random(1).nextBytes(content);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
        cache = new GCPDataCache(
                StorageOptions.newBuilder()
                        .setHost("http://localhost:" + server.getAddress().getPort())
                        .setProjectId("project")
                        .setCredentials(NoCredentials.getInstance())
                        .build()
                        .getService(),
                "bucket", "");
    }

    @AfterEach
    public void tearDown() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String query = String.valueOf(exchange.getRequestURI().getQuery());
        boolean isContent = query.contains("alt=media");
        int status = isContent ? contentStatus : metadataStatus;
        if (replacedAfterMetadata && query.contains("generation=1")) {
            status = 404;
        }
        byte[] body = status != 200 ? new byte[0] : isContent ? content : METADATA.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", isContent ? "application/octet-stream" : "application/json");
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private void assertObjectIsRead() throws IOException {
        try (InputStream inputStream = cache.get(KEY)) {
            assertNotNull(inputStream);
            assertArrayEquals(content, inputStream.readAllBytes());
        }
    }

    @Test
    public void shouldGetCachedObject() throws IOException {
        assertObjectIsRead();
    }

    @Test
    public void shouldFailToGetMissingObject() throws IOException {
        metadataStatus = 404;
        contentStatus = 404;
        assertNull(cache.get(KEY));
    }

    @Test
    public void shouldFailToGetObjectDeletedBeforeItsContentIsRead() throws IOException {
        contentStatus = 404;
        assertNull(cache.get(KEY));
    }

    @Test
    public void shouldGetObjectReplacedBeforeItsContentIsRead() throws IOException {
        replacedAfterMetadata = true;
        assertObjectIsRead();
    }

    @Test
    public void shouldNotReportOtherStorageErrorsAsMissingObject() {
        contentStatus = 403;
        assertThrows(IOException.class, () -> cache.get(KEY));
    }
}
