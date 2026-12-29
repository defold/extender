package com.defold.extender.services;

import com.defold.extender.BuildFailedException;
import com.defold.extender.ExtenderException;
import com.defold.extender.services.data.DefoldSdk;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.io.FileUtils;
import org.json.simple.parser.ParseException;
import org.json.simple.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.head;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;

public class DefoldSDKServiceTest {
    private static final String PLATFORM = "x86_64-linux";

    private static DefoldSdkServiceConfiguration configuration;
    private static DefoldSdkServiceConfiguration zeroCacheConfiguration;
    private static DefoldSdkServiceConfiguration otherLocationConfiguration;

    private static WireMockServer mockServer;
    private static int serverPort = 8090;
    private static Path tmpHTTPRoot;

    @BeforeAll
    public static void beforeAll() throws IOException {
        tmpHTTPRoot = Files.createTempDirectory("defoldsdk_http");
        Path sdkLocation = Files.createTempDirectory("defoldsdk");
        Path sdkOtherLocation = Files.createTempDirectory("defoldsdk_test");

        DefoldSDKServiceTest.configuration = DefoldSdkServiceConfiguration.builder()
            .location(sdkLocation)
            .sdkUrls(Map.of(DefoldSdkServiceConfiguration.DEFAULT_URL_KEY, List.of("https://d.defold.com/archive/stable/%s/engine/defoldsdk.zip", "https://d.defold.com/archive/%s/engine/defoldsdk.zip")))
            .mappingsUrls(Map.of(DefoldSdkServiceConfiguration.DEFAULT_URL_KEY, List.of("https://d.defold.com/archive/stable/%s/engine/platform.sdks.json", "https://d.defold.com/archive/%s/engine/platform.sdks.json")))
            .cacheSize(3)
            .mappingsCacheSize(3)
            .cacheClearOnExit(true)
            .enableSdkVerification(false)
            .maxVerificationRetryCount(3)
            .maxRedirectCount(5)
            .build();

        DefoldSDKServiceTest.zeroCacheConfiguration = new DefoldSdkServiceConfiguration(DefoldSDKServiceTest.configuration.toBuilder());
        zeroCacheConfiguration.setCacheSize(0);

        Files.createDirectories(DefoldSDKServiceTest.configuration.getLocation());

        DefoldSDKServiceTest.otherLocationConfiguration = new DefoldSdkServiceConfiguration(DefoldSDKServiceTest.zeroCacheConfiguration.toBuilder());
        DefoldSDKServiceTest.otherLocationConfiguration.setLocation(sdkOtherLocation);
        Files.createDirectories(DefoldSDKServiceTest.otherLocationConfiguration.getLocation());

        // prepare content for serving
        Files.createDirectories(tmpHTTPRoot);
        FileUtils.copyDirectory(new File("test-data/checksum_sdk/"), new File(tmpHTTPRoot.toFile(), "__files"), File::isFile);

        // Configure WireMock to respond with the contents of a local file
        DefoldSDKServiceTest.mockServer = new WireMockServer(WireMockConfiguration.options()
            .port(serverPort)
            .withRootDirectory(tmpHTTPRoot.toString())
        );
        DefoldSDKServiceTest.mockServer.start();
        WireMock.configureFor("localhost", serverPort);

        stubFor(head(urlEqualTo("/test_sdk.zip"))
                .willReturn(aResponse()
                        .withStatus(200)));
        stubFor(get(urlEqualTo("/test_sdk.zip"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBodyFile("test_sdk.zip")
                        .withHeader("Content-Type", "application/zip")));
        stubFor(get(urlEqualTo("/test_sdk.sha256"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBodyFile("test_sdk.sha256")
                        .withHeader("Content-Type", "text/plain")));
        // stub for invalid checksums
        stubFor(head(urlEqualTo("/test_sdk_invalid.zip"))
                .willReturn(aResponse()
                        .withStatus(200)));
        stubFor(get(urlEqualTo("/test_sdk_invalid.zip"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBodyFile("test_sdk.zip")
                        .withHeader("Content-Type", "application/zip")));
        stubFor(get(urlEqualTo("/test_sdk_invalid.sha256"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBodyFile("test_sdk_invalid.sha256")
                        .withHeader("Content-Type", "text/plain")));
        // stub for missing checksum file - zip exists but .sha256 is not found
        stubFor(head(urlEqualTo("/test_sdk_no_checksum.zip"))
                .willReturn(aResponse()
                        .withStatus(200)));
        stubFor(get(urlEqualTo("/test_sdk_no_checksum.zip"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBodyFile("test_sdk.zip")
                        .withHeader("Content-Type", "application/zip")));
        stubFor(get(urlEqualTo("/test_sdk_no_checksum.sha256"))
                .willReturn(aResponse()
                        .withStatus(404)));

        stubFor(head(urlEqualTo("/test_sdk_unavailable.zip"))
                .willReturn(aResponse()
                        .withStatus(503)));

        stubFor(get(urlEqualTo("/mappings_unavailable.json"))
                .willReturn(aResponse()
                        .withStatus(503)));

        stubFor(get(urlEqualTo("/platform_sdk_mapping.json"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"source\": \"other\"}")
                        .withHeader("Content-Type", "application/json")));
        stubFor(get(urlEqualTo("/ps4/platform_sdk_mapping.json"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"source\": \"ps4\"}")
                        .withHeader("Content-Type", "application/json")));

        // first call should fail; second - should be successful
        stubFor(get(urlEqualTo("/unstable_sdk_mapping.json"))
                .inScenario("request_chain")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse()
                        .withStatus(404))
                .willSetStateTo("not_found"));
        stubFor(get(urlEqualTo("/unstable_sdk_mapping.json"))
                .inScenario("request_chain")
                .whenScenarioStateIs("not_found")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{}")
                ));
    }

    @AfterAll
    public static void afterAll() throws IOException {
        FileUtils.deleteDirectory(DefoldSDKServiceTest.configuration.getLocation().toFile());
        FileUtils.deleteDirectory(DefoldSDKServiceTest.otherLocationConfiguration.getLocation().toFile());

        if (DefoldSDKServiceTest.mockServer != null) {
            DefoldSDKServiceTest.mockServer.stop();
        }
        FileUtils.deleteDirectory(tmpHTTPRoot.toFile());
    }

    @Test
    @Disabled("SDK too large to download on every test round.")
    public void t() throws IOException, ExtenderException {
        DefoldSdkService defoldSdkService = new DefoldSdkService(DefoldSDKServiceTest.configuration, new SimpleMeterRegistry());
        DefoldSdk sdk = defoldSdkService.getSdk("f7778a8f59ef2a8dda5d445f471368e8bd1cb1ac", PLATFORM);
        System.out.println(sdk.toFile().getCanonicalFile());
    }

    @Test
    @Disabled("SDK too large to download on every test round.")
    public void onlyStoreTheNewest() throws IOException, ExtenderException {
        DefoldSdkService defoldSdkService = new DefoldSdkService(DefoldSDKServiceTest.configuration, new SimpleMeterRegistry());

        String[] sdksToDownload = {
                "fe2b689302e79b7cf8c0bc7d934f23587b268c8a",
                "8f3e864464062e1b35c207521dc65dfd77899cdf",
                "e41438cca6cc1550d4a0131b8fc3858c2a4097f1",
                "7107bc8781535e83cbb30734b32d6b32a3039cd0",
                "f7778a8f59ef2a8dda5d445f471368e8bd1cb1ac"};

        // Download all SDK:s
        for (String sdkHash : sdksToDownload) {
            defoldSdkService.getSdk(sdkHash, PLATFORM);
        }

        List<String> collect = null;
        try (Stream<Path> entries = Files.list(DefoldSDKServiceTest.configuration.getLocation())) {
            collect = entries.map(path -> path.toFile().getName()).collect(Collectors.toList());
        }

        assertEquals(DefoldSDKServiceTest.configuration.getCacheSize(), collect.size());
        assertTrue(collect.contains("e41438cca6cc1550d4a0131b8fc3858c2a4097f1"));
        assertTrue(collect.contains("7107bc8781535e83cbb30734b32d6b32a3039cd0"));
        assertTrue(collect.contains("f7778a8f59ef2a8dda5d445f471368e8bd1cb1ac"));
    }

    @Test
    public void testGetSDK() throws IOException, ExtenderException {
        DefoldSdkService defoldSdkService = new DefoldSdkService(DefoldSDKServiceTest.configuration, new SimpleMeterRegistry());

        File dir = new File(DefoldSDKServiceTest.configuration.getLocation().toFile(), "notexist");
        assertFalse(Files.exists(dir.toPath()));

        assertThrows(ExtenderException.class, () -> defoldSdkService.getSdk("notexist", PLATFORM));
    }

    @Test
    public void testGetSDKRefCount() throws IOException, ExtenderException, InterruptedException {
        final String testSdk = "11d2cd3a9be17b2fc5a2cb5cea59bbfb4af1ca96";
        final int expectedRefCount = 3;
        List<DefoldSdk> sdks = new ArrayList<>();
        DefoldSdkService defoldSdkService = new DefoldSdkService(DefoldSDKServiceTest.zeroCacheConfiguration, new SimpleMeterRegistry());

        // check when several threads request one sdk and that sdk need to be downloaded
        ExecutorService service = Executors.newFixedThreadPool(10);
        CountDownLatch latch = new CountDownLatch(expectedRefCount);
        for (int i = 0; i < expectedRefCount; ++i) {
            service.submit(() -> {
                try {
                    sdks.add(defoldSdkService.getSdk(testSdk, PLATFORM));
                } catch (ExtenderException e) {
                    e.printStackTrace();
                }
                latch.countDown();
            });
        }
        latch.await();
        assertEquals(expectedRefCount, defoldSdkService.getSdkRefCount(testSdk));

        // check acquisition with several thread already downloaded sdk
        CountDownLatch latch2 = new CountDownLatch(expectedRefCount);
        for (int i = 0; i < expectedRefCount; ++i) {
            service.submit(() -> {
                try {
                    sdks.add(defoldSdkService.getSdk(testSdk, PLATFORM));
                } catch (ExtenderException e) {
                    e.printStackTrace();
                }
                latch2.countDown();
            });
        }
        latch2.await();
        assertEquals(expectedRefCount * 2, defoldSdkService.getSdkRefCount(testSdk));
        // check acquisition in sequence
        for (int i = 0; i < expectedRefCount; ++i) {
            sdks.add(defoldSdkService.getSdk(testSdk, PLATFORM));
        }
        assertEquals(expectedRefCount * 3, defoldSdkService.getSdkRefCount(testSdk));
        for (int i = 0; i < expectedRefCount * 3; ++i) {
            sdks.get(i).close();
        }
        assertEquals(0, defoldSdkService.getSdkRefCount(testSdk));

        try (DefoldSdk sdk = defoldSdkService.getSdk(testSdk, PLATFORM)) {
            throw new Exception("Something happened");
        } catch (Exception exc) {}

        assertEquals(0, defoldSdkService.getSdkRefCount(testSdk));
        try (DefoldSdk sdk = defoldSdkService.getSdk(testSdk, PLATFORM)) {
            System.out.println("Normal return from scoped resource");
        }

        assertEquals(0, defoldSdkService.getSdkRefCount(testSdk));

        defoldSdkService.evictCache();
        assertFalse(new File(DefoldSDKServiceTest.configuration.getLocation().toFile(), testSdk).exists());
    }

    @Test
    public void testSdkCorrectPath() throws IOException, ExtenderException {
        final String testSdk = "11d2cd3a9be17b2fc5a2cb5cea59bbfb4af1ca96";
        DefoldSdkService defoldSdkService = new DefoldSdkService(DefoldSDKServiceTest.otherLocationConfiguration, new SimpleMeterRegistry());
        try (DefoldSdk sdk = defoldSdkService.getSdk(testSdk, PLATFORM)) {
            assertTrue(new File(String.format("%s/extender/build.yml", sdk.toFile().getAbsolutePath())).exists());
        }

        defoldSdkService.evictCache();
        assertFalse(new File(DefoldSDKServiceTest.otherLocationConfiguration.getLocation().toFile(), testSdk).exists());
    }

    @Test
    public void testMappingsCacheSize() throws IOException, ExtenderException, ParseException {
        String[] mappingsToDownload = {
            "691478c02875b80e76da65d2f5756394e7a906b1",
            "e4aaff11f49c941fde1dd93883cf69c6b8abebe4",
            "3251ca82359cf238a1074e383281e3126547d50b",
            "edfdbe31830c1f8aa4d96644569ae87a8ea32672",
            "d01194cf0fb576b516a1dca6af6f643e9e590051"};

        DefoldSdkService defoldSdkService = new DefoldSdkService(DefoldSDKServiceTest.zeroCacheConfiguration, new SimpleMeterRegistry());
        for (String hash : mappingsToDownload) {
            defoldSdkService.getPlatformSdkMappings(hash, PLATFORM);
        }
        assertEquals(DefoldSDKServiceTest.zeroCacheConfiguration.getMappingsCacheSize(), defoldSdkService.mappingsCache.size());
        String expectedHashes[] = {
            "3251ca82359cf238a1074e383281e3126547d50b",
            "edfdbe31830c1f8aa4d96644569ae87a8ea32672",
            "d01194cf0fb576b516a1dca6af6f643e9e590051"
        };
        for (String hash : expectedHashes) {
            assertTrue(defoldSdkService.mappingsCache.containsKey(hash));
        }
    }

    @Test
    public void testNonExistMappings() throws IOException {
        DefoldSdkService defoldSdkService = new DefoldSdkService(DefoldSDKServiceTest.zeroCacheConfiguration, new SimpleMeterRegistry());
        assertThrows(ExtenderException.class, () -> defoldSdkService.getPlatformSdkMappings("non-exist", PLATFORM));
    }

    @Test
    public void testConcurrentMappingsDownloading() throws IOException, InterruptedException {
        String[] mappingsToDownload = {
            "691478c02875b80e76da65d2f5756394e7a906b1",
            "691478c02875b80e76da65d2f5756394e7a906b1",
            "691478c02875b80e76da65d2f5756394e7a906b1",
            "691478c02875b80e76da65d2f5756394e7a906b1",
            "e4aaff11f49c941fde1dd93883cf69c6b8abebe4",
            "3251ca82359cf238a1074e383281e3126547d50b",
            "691478c02875b80e76da65d2f5756394e7a906b1",
            "edfdbe31830c1f8aa4d96644569ae87a8ea32672",
            "d01194cf0fb576b516a1dca6af6f643e9e590051"};
        DefoldSdkService defoldSdkService = new DefoldSdkService(DefoldSDKServiceTest.zeroCacheConfiguration, new SimpleMeterRegistry());
        ExecutorService service = Executors.newFixedThreadPool(10);
        CountDownLatch latch = new CountDownLatch(mappingsToDownload.length);
        for (final String hash : mappingsToDownload) {
            service.submit(() -> {
                try {
                    defoldSdkService.getPlatformSdkMappings(hash, PLATFORM);
                } catch (ExtenderException|IOException|ParseException e) {
                    e.printStackTrace();
                }
                latch.countDown();
            });
        }
        latch.await();
        assertEquals(DefoldSDKServiceTest.zeroCacheConfiguration.getMappingsCacheSize(), defoldSdkService.mappingsCache.size());
        for (Map.Entry<String, JSONObject> entry : defoldSdkService.mappingsCache.entrySet()) {
            assertNotNull(entry.getValue());
        }
    }

    @Test
    public void testChecksumVerification() throws IOException {
        Path tmpLocation = Files.createTempDirectory("defoldsdk_checksum_test");
        try {
            DefoldSdkServiceConfiguration conf = DefoldSdkServiceConfiguration.builder()
                .location(tmpLocation)
                .cacheSize(1)
                .sdkUrls(Map.of(DefoldSdkServiceConfiguration.DEFAULT_URL_KEY, List.of("http://localhost:" + String.valueOf(serverPort) + "/%s.zip")))
                .enableSdkVerification(true)
                .maxVerificationRetryCount(3)
                .build();
            DefoldSdkService sdkService = new DefoldSdkService(conf, new SimpleMeterRegistry());
            assertDoesNotThrow(() -> sdkService.getSdk("test_sdk", PLATFORM));
        } finally {
            FileUtils.deleteDirectory(tmpLocation.toFile());
        }
    }

    @Test
    public void testInvalidVerification() throws IOException {
        Path tmpLocation = Files.createTempDirectory("defoldsdk_invalid_test");
        try {
            DefoldSdkServiceConfiguration disabledVerificationConf = DefoldSdkServiceConfiguration.builder()
                .location(tmpLocation)
                .cacheSize(0)
                .sdkUrls(Map.of(DefoldSdkServiceConfiguration.DEFAULT_URL_KEY, List.of("http://localhost:" + String.valueOf(serverPort) + "/%s.zip")))
                .enableSdkVerification(false)
                .maxVerificationRetryCount(3)
                .build();
            DefoldSdkService sdkService = new DefoldSdkService(disabledVerificationConf, new SimpleMeterRegistry());
            assertDoesNotThrow(() -> sdkService.getSdk("test_sdk_invalid", PLATFORM));

            DefoldSdkServiceConfiguration enabledVerificationConf = DefoldSdkServiceConfiguration.builder()
                .location(tmpLocation)
                .cacheSize(0)
                .sdkUrls(Map.of(DefoldSdkServiceConfiguration.DEFAULT_URL_KEY, List.of("http://localhost:" + String.valueOf(serverPort) + "/%s.zip")))
                .enableSdkVerification(true)
                .maxVerificationRetryCount(3)
                .build();
            DefoldSdkService sdkService1 = new DefoldSdkService(enabledVerificationConf, new SimpleMeterRegistry());
            // no exception because sdk folder already exists
            assertDoesNotThrow(() -> sdkService.getSdk("test_sdk_invalid", PLATFORM));
            // force remove cache
            sdkService1.evictCache();

            ExtenderException exc = assertThrows(ExtenderException.class, () -> sdkService1.getSdk("test_sdk_invalid", PLATFORM));
            assertTrue(exc.getMessage().contains("Sdk verification failed"));
        } finally {
            FileUtils.deleteDirectory(tmpLocation.toFile());
        }
    }

    private static ExtenderException getSdkFailure(String urlPattern, String hash) throws IOException {
        Path tmpLocation = Files.createTempDirectory("defoldsdk_missing_test");
        try {
            DefoldSdkServiceConfiguration conf = DefoldSdkServiceConfiguration.builder()
                .location(tmpLocation)
                .cacheSize(0)
                .sdkUrls(Map.of(DefoldSdkServiceConfiguration.DEFAULT_URL_KEY, List.of(urlPattern)))
                .enableSdkVerification(false)
                .maxVerificationRetryCount(3)
                .build();
            DefoldSdkService sdkService = new DefoldSdkService(conf, new SimpleMeterRegistry());
            return assertThrows(ExtenderException.class, () -> sdkService.getSdk(hash, PLATFORM));
        } finally {
            FileUtils.deleteDirectory(tmpLocation.toFile());
        }
    }

    @Test
    public void unknownSdkIsABuildFailure() throws IOException {
        ExtenderException exc = getSdkFailure("http://localhost:" + serverPort + "/%s.zip", "test_sdk_unknown");
        assertInstanceOf(BuildFailedException.class, exc);
    }

    @Test
    public void unavailableSdkServerIsNotABuildFailure() throws IOException {
        ExtenderException exc = getSdkFailure("http://localhost:" + serverPort + "/%s.zip", "test_sdk_unavailable");
        assertFalse(exc instanceof BuildFailedException);
    }

    @Test
    public void unreachableSdkServerIsNotABuildFailure() throws IOException {
        ExtenderException exc = getSdkFailure("http://localhost:1/%s.zip", "test_sdk");
        assertFalse(exc instanceof BuildFailedException);
    }

    private static ExtenderException getMappingsFailure(String hash) throws IOException {
        DefoldSdkServiceConfiguration conf = DefoldSdkServiceConfiguration.builder()
            .location(DefoldSDKServiceTest.configuration.getLocation())
            .cacheSize(0)
            .mappingsUrls(Map.of(DefoldSdkServiceConfiguration.DEFAULT_URL_KEY, List.of("http://localhost:" + serverPort + "/%s.json")))
            .build();
        DefoldSdkService sdkService = new DefoldSdkService(conf, new SimpleMeterRegistry());
        return assertThrows(ExtenderException.class, () -> sdkService.getPlatformSdkMappings(hash, PLATFORM));
    }

    @Test
    public void onlyMissingMappingsAreABuildFailure() throws IOException {
        assertInstanceOf(BuildFailedException.class, getMappingsFailure("mappings_unknown"));
        assertFalse(getMappingsFailure("mappings_unavailable") instanceof BuildFailedException);
    }

    @Test
    public void testMissingChecksumVerification() throws IOException {
        Path tmpLocation = Files.createTempDirectory("defoldsdk_nochecksum_test");
        try {
            DefoldSdkServiceConfiguration conf = DefoldSdkServiceConfiguration.builder()
                .location(tmpLocation)
                .cacheSize(0)
                .sdkUrls(Map.of(DefoldSdkServiceConfiguration.DEFAULT_URL_KEY, List.of("http://localhost:" + String.valueOf(serverPort) + "/%s.zip")))
                .enableSdkVerification(true)
                .maxVerificationRetryCount(3)
                .build();
            DefoldSdkService sdkService = new DefoldSdkService(conf, new SimpleMeterRegistry());

            ExtenderException exc = assertThrows(ExtenderException.class, () -> sdkService.getSdk("test_sdk_no_checksum", PLATFORM));
            assertTrue(exc.getMessage().contains("Sdk verification failed"));
        } finally {
            FileUtils.deleteDirectory(tmpLocation.toFile());
        }
    }

    @Test
    public void testUnstableAccessSdkMappings() throws IOException {
        DefoldSdkServiceConfiguration conf = DefoldSdkServiceConfiguration.builder()
            .location(DefoldSDKServiceTest.configuration.getLocation())
            .cacheSize(0)
            .mappingsUrls(Map.of(DefoldSdkServiceConfiguration.DEFAULT_URL_KEY, List.of("http://localhost:" + String.valueOf(serverPort) + "/%s.json")))
            .enableSdkVerification(false)
            .maxVerificationRetryCount(1)
            .build();
        DefoldSdkService sdkService = new DefoldSdkService(conf, new SimpleMeterRegistry());
        assertThrows(ExtenderException.class, () -> sdkService.getPlatformSdkMappings("unstable_sdk_mapping", PLATFORM));

        assertDoesNotThrow(() -> sdkService.getPlatformSdkMappings("unstable_sdk_mapping", PLATFORM));
    }

    @Test
    public void testPlatformSpecificUrls() throws Exception {
        Path tmpLocation = Files.createTempDirectory("defoldsdk_platform_test");
        try {
            String base = "http://localhost:" + String.valueOf(serverPort);
            DefoldSdkServiceConfiguration conf = DefoldSdkServiceConfiguration.builder()
                .location(tmpLocation)
                .cacheSize(5)
                .sdkUrls(Map.of(
                    DefoldSdkServiceConfiguration.DEFAULT_URL_KEY, List.of(base + "/%s.zip"),
                    "x86_64-ps4", List.of(base + "/%s.zip")))
                .mappingsUrls(Map.of(
                    DefoldSdkServiceConfiguration.DEFAULT_URL_KEY, List.of(base + "/%s.json"),
                    "x86_64-ps4", List.of(base + "/missing/%s.json", base + "/ps4/%s.json")))
                .enableSdkVerification(false)
                .maxVerificationRetryCount(1)
                .build();
            DefoldSdkService sdkService = new DefoldSdkService(conf, new SimpleMeterRegistry());

            assertEquals("other", sdkService.getPlatformSdkMappings("platform_sdk_mapping", PLATFORM).get("source"));
            assertEquals("ps4", sdkService.getPlatformSdkMappings("platform_sdk_mapping", "x86_64-ps4").get("source"));
            assertThrows(ExtenderException.class, () -> sdkService.getPlatformSdkMappings("platform_sdk_mapping_x86_64-ps4", PLATFORM));

            try (DefoldSdk sdk = sdkService.getSdk("test_sdk", PLATFORM)) {
                assertTrue(sdk.toFile().toPath().startsWith(tmpLocation.resolve("test_sdk")));
            }
            try (DefoldSdk sdk = sdkService.getSdk("test_sdk", "x86_64-ps4")) {
                assertTrue(sdk.toFile().toPath().startsWith(tmpLocation.resolve("test_sdk+x86_64-ps4")));
            }
        } finally {
            FileUtils.deleteDirectory(tmpLocation.toFile());
        }
    }

    @Test
    public void testUrlsBinding() {
        MapConfigurationPropertySource source = new MapConfigurationPropertySource(Map.of(
            "extender.sdk.sdk-urls.other", "https://a/%s.zip, https://b/%s.zip",
            "extender.sdk.sdk-urls[x86_64-ps4]", "https://ps4/%s.zip"));
        DefoldSdkServiceConfiguration conf = new Binder(source).bind("extender.sdk", DefoldSdkServiceConfiguration.class).get();
        assertEquals(List.of("https://a/%s.zip", "https://b/%s.zip"), conf.getSdkUrls(PLATFORM));
        assertEquals(List.of("https://ps4/%s.zip"), conf.getSdkUrls("x86_64-ps4"));
    }
}
