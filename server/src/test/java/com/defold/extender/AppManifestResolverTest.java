package com.defold.extender;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AppManifestResolverTest {
    @TempDir Path job;

    private Extender load(String request) throws Exception {
        Path upload = Files.createDirectories(job.resolve("upload/_app"));
        Files.writeString(upload.resolve("app.manifest"), request);
        return new Extender.Builder()
                .setPlatform("arm64-linux")
                .setSdk(job.resolve("sdk").toFile())
                .setJobDirectory(job.toFile())
                .setUploadDirectory(job.resolve("upload").toFile())
                .setBuildDirectory(Files.createDirectories(job.resolve("build")).toFile())
                .setEnv(ExtenderTest.createEnv())
                .build();
    }

    private void sdk(boolean features) throws Exception {
        var root = Files.createDirectories(job.resolve("sdk/extender"));
        Files.createDirectories(root.resolve("variants"));
        Files.writeString(root.resolve("variants/debug.appmanifest"), """
                platforms: {common: {context: {libs: [legacy]}}}
                """);
        Files.writeString(root.resolve("build.yml"), """
                platforms:
                    arm64-linux:
                        context: {flags: [-O2], dynamicLibs: [pthread]}
                        allowedFlags: ['.*']
                """ + (features ? "context: {featureFiles: [device], features: [device]}\n" : "context: {}\n"));
        if (!features) return;
        Files.createDirectories(root.resolve("features/variants"));
        Files.writeString(root.resolve("features/variants/debug.yml"), """
                platforms: {common: {context: {defines: [DM_DEBUG]}}}
                """);
        Files.writeString(root.resolve("features/device.yml"), """
                formatVersion: 1
                features:
                    - id: device
                      platforms: {common: {libs: [device_sdk], linkFlags: [-g]}}
                    - id: alternate
                      platforms: {linux: {libs: [alternate_sdk], dynamicLibs: [dl]}}
                    - id: diagnostic
                      buildOnly: true
                      platforms: {common: {flags: [-O1]}}
                """);
    }

    @Test
    void resolvesFromSelectedSdkAndPreservesOverrideOrder() throws Exception {
        sdk(true);
        var extender = load("""
                context: {baseVariant: debug}
                featuresAdd: [alternate]
                featureOverrides: {arm64-linux: {debug: {featuresRemove: [device]}}}
                platforms: {linux: {context: {flags: [-Os], libs: [manual]}}}
                buildFeatures: [diagnostic]
                """);
        var project = extender.getMergedAppContext();
        assertEquals(List.of("alternate_sdk", "manual"), project.get("libs"));
        assertEquals(List.of("pthread", "dl"), project.get("dynamicLibs"));
        assertEquals(List.of("device_sdk"), project.get("excludeLibs"));
        assertEquals(List.of("-O2", "-Os", "-O1"), project.get("flags"));
        assertEquals(List.of("DM_DEBUG"), extender.getPlatformVariantContext().get("defines"));
        assertFalse(extender.getPlatformVariantContext().containsKey("linkFlags"));
    }

    @Test
    void rejectsUnknownSelection() throws Exception {
        sdk(true);
        var error = assertThrows(ExtenderException.class, () -> load("""
                context: {baseVariant: debug}
                featuresAdd: [does_not_exist]
                """));
        assertTrue(error.getOutput().contains("does_not_exist"), error.getOutput());
    }

    @Test
    void oldSdkStillAcceptsPlainManifest() throws Exception {
        sdk(false);
        var extender = load("""
                context: {baseVariant: debug}
                platforms: {linux: {context: {libs: [manual]}}}
                """);
        assertEquals(List.of("legacy"), extender.getPlatformVariantContext().get("libs"));
        assertEquals(List.of("legacy", "manual"), extender.getMergedAppContext().get("libs"));
    }

    @Test
    void oldSdkRejectsSelections() throws Exception {
        sdk(false);
        var error = assertThrows(ExtenderException.class, () -> load("""
                context: {baseVariant: debug}
                featuresRemove: [device]
                """));
        assertTrue(error.getOutput().contains("SDK has no app manifest feature definitions"), error.getOutput());
    }
}
