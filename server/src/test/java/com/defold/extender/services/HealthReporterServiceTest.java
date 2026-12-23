package com.defold.extender.services;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.apache.commons.io.FileUtils;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.defold.extender.remote.RemoteInstanceConfig;
import com.defold.extender.remote.RemoteInstanceController;
import com.defold.extender.services.HealthReporterService.OperationalStatus;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import io.micrometer.tracing.propagation.Propagator;
import io.micrometer.tracing.test.simple.SimpleTracer;

public class HealthReporterServiceTest {
    private static final String OPERATIONAL_RESPONSE = JSONObject.toJSONString(Collections.singletonMap("status", OperationalStatus.Operational.toString()));
    private static final String UNREACHABLE_RESPONSE = JSONObject.toJSONString(Collections.singletonMap("status", OperationalStatus.Unreachable.toString()));

    private static Path tmpHTTPRoot;

    private static WireMockServer normalServer1;
    private static WireMockServer normalServer2;
    private static WireMockServer unreachableServer;
    private static WireMockServer timeoutServer;

    private static HealthReporterService service;

    @BeforeAll
    public static void beforeAll() throws IOException {
        tmpHTTPRoot = Files.createTempDirectory("health_check_http");
        Files.createDirectories(tmpHTTPRoot);

        normalServer1 = new WireMockServer(WireMockConfiguration.options()
            .port(9678)
            .withRootDirectory(tmpHTTPRoot.toString())
        );
        normalServer1.start();

        normalServer1.stubFor(get(urlEqualTo("/health_report"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody(OPERATIONAL_RESPONSE)
                        .withHeader("Content-Type", "application/json")));
        
        normalServer2 = new WireMockServer(WireMockConfiguration.options()
            .port(9679)
            .withRootDirectory(tmpHTTPRoot.toString())
        );
        normalServer2.start();

        normalServer2.stubFor(get(urlEqualTo("/health_report"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody(OPERATIONAL_RESPONSE)
                        .withHeader("Content-Type", "application/json")));

        unreachableServer = new WireMockServer(WireMockConfiguration.options()
            .port(9680)
            .withRootDirectory(tmpHTTPRoot.toString())
        );
        unreachableServer.start();

        unreachableServer.stubFor(get(urlEqualTo("/health_report"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody(UNREACHABLE_RESPONSE)
                        .withHeader("Content-Type", "application/json")));

        timeoutServer = new WireMockServer(WireMockConfiguration.options()
            .port(9681)
            .withRootDirectory(tmpHTTPRoot.toString())
        );
        timeoutServer.start();

        timeoutServer.stubFor(get(urlEqualTo("/health_report"))
                .willReturn(aResponse()
                        .withFixedDelay(15000)
                        .withStatus(200)
                        .withBody(OPERATIONAL_RESPONSE)
                        .withHeader("Content-Type", "application/json")));

        service = new HealthReporterService(Optional.empty(), new SimpleTracer(), Propagator.NOOP);
        service.connectionTimeout = 5000;
    }

    @AfterAll
    public static void afterAll() throws IOException {
        if (normalServer1 != null) {
            normalServer1.stop();
        }
        if (normalServer2 != null) {
            normalServer2.stop();
        }
        if (unreachableServer != null) {
            unreachableServer.stop();
        }
        if (timeoutServer != null) {
            timeoutServer.stop();
        }

        FileUtils.deleteDirectory(tmpHTTPRoot.toFile());
    }

    @Test
    public void testSingleNode() {
        String result = service.collectHealthReport(false, Map.of());
        assertEquals(result, OPERATIONAL_RESPONSE);
    }

    @Test
    public void testRemoteNodesNormal() throws ParseException {
        Map<String, RemoteInstanceConfig> conf = Map.of(
            "linux-latest", new RemoteInstanceConfig("http://localhost:9678", "linux-latest", true),
            "emsdk-406", new RemoteInstanceConfig("http://localhost:9679", "emsdk-406", true)
        );
        JSONObject expected = new JSONObject(Map.of(
            "linux", "Operational",
            "emsdk", "Operational"
        ));
        String response = service.collectHealthReport(true, conf);
        JSONParser jsonParser = new JSONParser();
        JSONObject result = (JSONObject)jsonParser.parse(response);
        assertEquals(expected, result);
    }

    @Test
    public void testRemoteNodesUnreachable() {
        Map<String, RemoteInstanceConfig> conf = Map.of(
            "android-latest", new RemoteInstanceConfig("http://localhost:9680", "android-latest", true)
        );
        Map<String, String> expected = Map.of(
            "android", "Unreachable"
        );
        String result = service.collectHealthReport(true, conf);
        assertEquals(JSONObject.toJSONString(expected), result);
    }

    @Test
    public void testRemoteNodesTimeout() {
        Map<String, RemoteInstanceConfig> conf = Map.of(
            "windows-latest", new RemoteInstanceConfig("http://localhost:9681", "windows-latest", true)
        );
        Map<String, Object> expected = Map.of(
            "windows", "Unreachable"
        );
        String result = service.collectHealthReport(true, conf);
        assertEquals(JSONObject.toJSONString(expected), result);
    }

    @Test
    public void testRemoteNodesNotFullyOperational() {
        Map<String, RemoteInstanceConfig> conf = Map.of(
            "android-ndk25", new RemoteInstanceConfig("http://localhost:9679", "android-ndk25", true),
            "android-latest", new RemoteInstanceConfig("http://localhost:9681", "android-latest", true)
        );
        Map<String, Object> expected = Map.of(
            "android", "NotFullyOperational"
        );
        String result = service.collectHealthReport(true, conf);
        assertEquals(JSONObject.toJSONString(expected), result);
    }

    @Test
    public void testHealthyNodeNotStarvedBySlowPeer() throws ParseException {
        // Regression: a slow builder (9681, fixed 15s delay) must not starve the
        // probe of a healthy builder (9678). Each probe runs on its own thread, so
        // the fast node reports Operational within the same pass in which the slow
        // node times out to Unreachable. On the previous shared-pool implementation
        // the healthy probe could be starved and mis-reported as Unreachable.
        Map<String, RemoteInstanceConfig> conf = Map.of(
            "linux-latest", new RemoteInstanceConfig("http://localhost:9678", "linux-latest", true),
            "windows-latest", new RemoteInstanceConfig("http://localhost:9681", "windows-latest", true)
        );
        JSONObject expected = new JSONObject(Map.of(
            "linux", "Operational",
            "windows", "Unreachable"
        ));
        JSONObject result = (JSONObject) new JSONParser().parse(service.collectHealthReport(true, conf));
        assertEquals(expected, result);
    }

    // Nothing listens here: if a controlled instance were probed over HTTP it would report Unreachable.
    private static final String NO_LISTENER_URL = "http://localhost:1";

    private static HealthReporterService serviceWith(RemoteInstanceController controller) {
        HealthReporterService controlled = new HealthReporterService(Optional.of(controller), new SimpleTracer(), Propagator.NOOP);
        controlled.connectionTimeout = 5000;
        return controlled;
    }

    private static RemoteInstanceController mockController() {
        RemoteInstanceController controller = mock(RemoteInstanceController.class);
        doCallRealMethod().when(controller).getInstanceState(anyString());
        return controller;
    }

    // The state can change between two questions, so a controller that knows it at once is asked once.
    @Test
    public void testControllerIsAskedForTheStateOnce() {
        RemoteInstanceController controller = mock(RemoteInstanceController.class);
        when(controller.isInstanceControlled("linux-latest")).thenReturn(true);
        when(controller.getInstanceState("linux-latest")).thenReturn(RemoteInstanceController.InstanceState.SUSPENDING);

        serviceWith(controller).collectHealthReport(true, Map.of(
            "linux-latest", new RemoteInstanceConfig(NO_LISTENER_URL, "linux-latest", false)));

        verify(controller).isInstanceControlled("linux-latest");
        verify(controller).getInstanceState("linux-latest");
        verifyNoMoreInteractions(controller);
    }

    // A controlled instance that is cold or on its way up is reported operational without probing:
    // the next build touches it awake.
    @ParameterizedTest
    @ValueSource(strings = {"suspended", "suspending", "starting"})
    public void testControlledInstanceNotRunningYetIsOperationalWithoutProbe(String state) {
        RemoteInstanceController controller = mockController();
        when(controller.isInstanceControlled("linux-latest")).thenReturn(true);
        when(controller.isInstanceSuspended("linux-latest")).thenReturn(state.equals("suspended"));
        when(controller.isInstanceSuspending("linux-latest")).thenReturn(state.equals("suspending"));
        when(controller.isInstanceStarting("linux-latest")).thenReturn(state.equals("starting"));
        Map<String, RemoteInstanceConfig> conf = Map.of(
            "linux-latest", new RemoteInstanceConfig(NO_LISTENER_URL, "linux-latest", false)
        );

        String result = serviceWith(controller).collectHealthReport(true, conf);

        assertEquals(JSONObject.toJSONString(Map.of("linux", "Operational")), result);
    }

    // Points at the healthy mock on purpose: a probe would turn this into Operational.
    @Test
    public void testControlledInstanceInUnknownStateIsUnreachableWithoutProbe() {
        RemoteInstanceController controller = mockController();
        when(controller.isInstanceControlled("linux-latest")).thenReturn(true);
        Map<String, RemoteInstanceConfig> conf = Map.of(
            "linux-latest", new RemoteInstanceConfig("http://localhost:9678", "linux-latest", false)
        );

        String result = serviceWith(controller).collectHealthReport(true, conf);

        assertEquals(JSONObject.toJSONString(Map.of("linux", "Unreachable")), result);
        verify(controller).isInstanceRunning("linux-latest");
    }

    @Test
    public void testControlledRunningInstanceIsProbed() {
        RemoteInstanceController controller = mockController();
        when(controller.isInstanceControlled("linux-latest")).thenReturn(true);
        when(controller.isInstanceRunning("linux-latest")).thenReturn(true);
        Map<String, RemoteInstanceConfig> conf = Map.of(
            "linux-latest", new RemoteInstanceConfig("http://localhost:9678", "linux-latest", false)
        );

        String result = serviceWith(controller).collectHealthReport(true, conf);

        assertEquals(JSONObject.toJSONString(Map.of("linux", "Operational")), result);
    }

    @Test
    public void testUncontrolledInstanceIsProbedWithoutConsultingController() {
        RemoteInstanceController controller = mockController();
        Map<String, RemoteInstanceConfig> conf = Map.of(
            "linux-latest", new RemoteInstanceConfig("http://localhost:9678", "linux-latest", true)
        );

        String result = serviceWith(controller).collectHealthReport(true, conf);

        assertEquals(JSONObject.toJSONString(Map.of("linux", "Operational")), result);
        verify(controller).isInstanceControlled("linux-latest");
        verifyNoMoreInteractions(controller);
    }

    // A controller may ask a remote API: one slow answer per instance must not add up over all of them.
    @Test
    public void testControllerIsAskedAboutInstancesInParallel() throws Exception {
        int count = 5;
        CountDownLatch allAsked = new CountDownLatch(count);
        RemoteInstanceController controller = mockController();
        when(controller.isInstanceControlled(anyString())).thenReturn(true);
        when(controller.isInstanceSuspended(anyString())).thenAnswer(invocation -> {
            allAsked.countDown();
            return allAsked.await(10, TimeUnit.SECONDS);
        });
        Map<String, RemoteInstanceConfig> conf = new HashMap<>();
        Map<String, String> expected = new HashMap<>();
        for (int i = 0; i < count; i++) {
            conf.put("p" + i + "-latest", new RemoteInstanceConfig(NO_LISTENER_URL, "b" + i, false));
            expected.put("p" + i, "Operational");
        }

        assertEquals(expected, new JSONParser().parse(serviceWith(controller).collectHealthReport(true, conf)));
    }

    // The connection timeout bounds the probe, not the controller's answer.
    @Test
    public void testSlowControllerAnswerIsNotCutOffByTheProbeTimeout() {
        RemoteInstanceController controller = mockController();
        when(controller.isInstanceControlled("linux-latest")).thenReturn(true);
        when(controller.isInstanceSuspended("linux-latest")).thenAnswer(invocation -> {
            Thread.sleep(500);
            return true;
        });
        HealthReporterService controlled = serviceWith(controller);
        controlled.connectionTimeout = 100;

        String result = controlled.collectHealthReport(true, Map.of(
            "linux-latest", new RemoteInstanceConfig(NO_LISTENER_URL, "linux-latest", false)));

        assertEquals(JSONObject.toJSONString(Map.of("linux", "Operational")), result);
    }
}
