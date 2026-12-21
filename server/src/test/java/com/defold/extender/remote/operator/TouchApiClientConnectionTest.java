package com.defold.extender.remote.operator;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.defold.extender.remote.operator.TouchApiResponse.Failure;
import com.defold.extender.remote.operator.TouchApiResponse.Kind;
import com.defold.extender.remote.operator.TouchApiResponse.Ok;

/**
 * Operator replicas behind one Service address: the Service picks a replica per connection, so the first
 * connection here reaches a replica that answers with an error and every later one reaches the leader.
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TouchApiClientConnectionTest {

    @TempDir
    Path dir;

    private final AtomicInteger connections = new AtomicInteger();
    private volatile String firstStatus;
    private ServerSocket service;
    private TouchApiClient client;

    @BeforeEach
    void start() throws IOException {
        service = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.startVirtualThread(() -> {
            while (!service.isClosed()) {
                try {
                    Socket socket = service.accept();
                    boolean first = connections.incrementAndGet() == 1;
                    Thread.startVirtualThread(() -> serve(socket, first ? firstStatus : "200 OK"));
                } catch (IOException e) {
                    return;
                }
            }
        });
        client = new TouchApiClient(URI.create("http://127.0.0.1:" + service.getLocalPort()),
                new TokenProvider(Files.writeString(dir.resolve("token"), "abc")));
    }

    @AfterEach
    void stop() throws IOException {
        client.close();
        service.close();
    }

    @ParameterizedTest(name = "{0} to a {1}")
    @CsvSource({"500 Internal Server Error, touch", "502 Bad Gateway, touch", "503 Service Unavailable, touch",
            "503 Service Unavailable, state"})
    void serverErrorSendsTheNextRequestOverANewConnection(String status, String request) {
        firstStatus = status;

        assertThat(send(request)).isInstanceOfSatisfying(Failure.class, f -> assertThat(f.kind()).isEqualTo(Kind.RETRYABLE));
        assertThat(send(request)).as("the next request reaches the leader").isInstanceOf(Ok.class);
        assertThat(connections).hasValue(2);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"200 OK", "404 Not Found", "429 Too Many Requests"})
    void otherAnswersKeepTheirConnection(String status) {
        firstStatus = status;

        send("touch");
        send("touch");
        assertThat(connections).hasValue(1);
    }

    @Test
    void coldBuildReachesTheLeaderAtTheNextPoll() throws Exception {
        firstStatus = "503 Service Unavailable";
        OperatorInstanceController controller = new OperatorInstanceController(client, Set.of("linux"),
                new OperatorInstanceController.Timing(Duration.ofSeconds(20), Duration.ofMillis(200), Duration.ofSeconds(10)));

        long start = System.nanoTime();
        controller.touchInstance("linux");

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }

    private TouchApiResponse send(String request) {
        return request.equals("touch") ? client.touch("linux", () -> {}) : client.state("linux", () -> {});
    }

    private static void serve(Socket socket, String status) {
        try (socket; BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))) {
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                if (!line.isEmpty()) {
                    continue;
                }
                String body = status.startsWith("200") ? "{\"phase\":\"Ready\"}" : "{\"error\":\"not_leader\"}";
                socket.getOutputStream().write(("HTTP/1.1 " + status + "\r\nContent-Type: application/json\r\nContent-Length: "
                        + body.length() + "\r\n\r\n" + body).getBytes(StandardCharsets.US_ASCII));
            }
        } catch (IOException e) {
            // the client closed the connection
        }
    }
}
