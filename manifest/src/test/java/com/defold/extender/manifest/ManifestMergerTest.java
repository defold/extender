// Copyright 2020-2026 The Defold Foundation
// Copyright 2014-2020 King
// Copyright 2009-2014 Ragnar Svensson, Christian Murray
// Licensed under the Defold License version 1.0 (the "License"); you may not use
// this file except in compliance with the License.
//
// You may obtain a copy of the License, together with FAQs at
// https://www.defold.com/license
//
// Unless required by applicable law or agreed to in writing, software distributed
// under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
// CONDITIONS OF ANY KIND, either express or implied. See the License for the
// specific language governing permissions and limitations under the License.

package com.defold.extender.manifest;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

class ManifestMergerTest {
    private static final String TARGET = "arm64-linux";

    private static ManifestMerger resolver() {
        var sdk = Map.<String, Object>of("context", Map.of(
                "featureFiles", List.of("device"), "features", List.of("device", "script_device")));
        var device = Map.of("id", "device", "platforms", Map.of("common", Map.of("libs", List.of("driver"))));
        var script = Map.of("id", "script_device", "dependsOn", List.of("device"),
                "platforms", Map.of("common", Map.of("flags", List.of("-g"), "symbols", List.of("ScriptDevice"))),
                "rules", List.of(Map.of("when", Map.of("diagnostics", false),
                        "platforms", Map.of("linux", Map.of("linkFlags", List.of("-s"))))));
        var diagnostics = Map.of("id", "diagnostics", "buildOnly", true,
                "platforms", Map.of("common", Map.of("flags", List.of("-O0"))));
        return ManifestCatalog.load(sdk, name -> Map.of("formatVersion", 1, "features", List.of(device, script, diagnostics)),
                List.of(TARGET), Map.of(), UnaryOperator.identity());
    }

    @Test
    void sdkVariantRejectsBuildOnlyDefaults() {
        var sdk = Map.<String, Object>of("context", Map.of("featureFiles", List.of("device")));
        var variant = Map.<String, Object>of("featuresAdd", List.of("diagnostics"));
        var error = assertThrows(IllegalArgumentException.class, () -> ManifestCatalog.load(sdk,
                name -> Map.of("formatVersion", 1, "features", List.of(Map.of("id", "diagnostics", "buildOnly", true))),
                List.of(TARGET), Map.of("debug", variant), UnaryOperator.identity()));
        assertTrue(error.getMessage().contains("Invalid SDK feature 'diagnostics'"));
    }

    @Test
    void disablingDependencyAlsoRemovesPresetArguments() {
        var resolver = resolver();
        var original = resolver.resolveBuild(Map.of(), "debug", TARGET, List.of());
        var preset = (Map<?, ?>) original.preset().get("context");
        assertEquals(List.of("-g"), preset.get("flags"));
        assertEquals(List.of("-s"), preset.get("linkFlags"));

        var disabled = resolver.resolveBuild(Map.of("featuresRemove", List.of("device")), "debug", TARGET, List.of());
        var remaining = (Map<?, ?>) disabled.preset().get("context");
        assertFalse(remaining.containsKey("flags"));
        assertFalse(remaining.containsKey("linkFlags"));
        assertEquals(List.of("ScriptDevice"), ((Map<?, ?>) disabled.project().get("context")).get("excludeSymbols"));
        assertEquals(original, resolver.resolveBuild(Map.of(), "debug", TARGET, List.of()));
    }

    @Test
    void buildOptionsAffectRulesAndFollowHandWrittenArguments() {
        var raw = Map.of("context", Map.of("flags", List.of("-O2", "-g", "-g")));
        var manifest = Map.<String, Object>of("platforms", Map.of("linux", raw));
        var build = resolver().resolveBuild(manifest, "debug", TARGET, List.of("diagnostics"));
        assertFalse(((Map<?, ?>) build.preset().get("context")).containsKey("linkFlags"));
        assertEquals(List.of("-O2", "-g", "-g", "-O0"), ((Map<?, ?>) build.project().get("context")).get("flags"));
    }

    @Test
    void scopeAndVariantChooseOnlyTheCurrentJob() {
        var manifest = Map.<String, Object>of("featuresRemove", List.of("device"), "featureOverrides", Map.of(
                "linux", Map.of("all", Map.of("featuresAdd", List.of("device"))),
                TARGET, Map.of("release", Map.of("featuresRemove", List.of("device"))),
                "other", Map.of("all", Map.of("featuresAdd", List.of("other_sdk_feature")))));
        var resolver = resolver();
        assertTrue(resolver.resolveBuild(manifest, "debug", TARGET, List.of()).project().isEmpty());
        var project = resolver.resolveBuild(manifest, "release", TARGET, List.of()).project();
        assertEquals(List.of("driver"), ((Map<?, ?>) project.get("context")).get("excludeLibs"));
    }
}
