package com.defold.extender;

import com.defold.extender.manifest.ManifestCatalog;
import com.defold.extender.manifest.ManifestMerger;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/** Resolve only from the selected SDK. Uploaded manifests can request IDs, never supply their definitions. */
final class AppManifestResolver {
    private AppManifestResolver() {}

    @SuppressWarnings("unchecked")
    private static Map<String, Object> read(Path directory, String name) {
        try {
            var path = directory.resolve(SandboxedPath.validateName(name) + ".yml");
            var options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            try (var stream = Files.newInputStream(path)) {
                Object data = new Yaml(new SafeConstructor(options)).load(stream);
                if (data instanceof Map<?, ?> map) return (Map<String, Object>) map;
                throw new IllegalArgumentException("Expected a mapping in SDK file " + name + ".yml");
            }
        } catch (IOException | ExtenderException | YAMLException e) {
            throw new IllegalArgumentException("Cannot read SDK feature file " + name + ".yml", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static AppManifestPlatformConfig platformConfig(Map<String, Object> settings) {
        var platform = new AppManifestPlatformConfig();
        // The normal context merge checks concrete types against those produced by SnakeYAML.
        var context = (Map<String, Object>) settings.getOrDefault("context", Map.of());
        context.forEach((key, value) -> platform.context.put(key, value instanceof List<?> list ? new ArrayList<>(list) : value));
        return platform;
    }

    // Preserve the usual SDK -> variant -> extensions -> project merge and validation paths.
    static AppManifestConfiguration resolve(File sdk, Configuration config, AppManifestConfiguration app,
                                            String variant, String target) throws ExtenderException {
        var directory = sdk.toPath().resolve("extender/features");
        if (!ManifestMerger.VARIANTS.contains(variant)) {
            throw new ExtenderException("app.manifest:1: error: Unknown feature variant " + variant);
        }
        if (config.context == null || !(config.context.get("featureFiles") instanceof List<?>) || !Files.isDirectory(directory)) {
            throw new ExtenderException("app.manifest:1: error: This SDK has no app manifest feature definitions. Select an SDK with feature support.");
        }
        try {
            var sdkPlatforms = new HashMap<String, Object>();
            var overrides = new HashMap<String, Object>();
            for (String scope : ExtenderUtil.getPlatformAlternatives(target)) {
                var base = config.platforms.get(scope);
                if (base != null && base.context != null) sdkPlatforms.put(scope, Map.of("context", base.context));
                var raw = app.platforms.get(scope);
                if (raw != null && raw.context != null) overrides.put(scope, Map.of("context", raw.context));
            }
            var input = read(directory.resolve("variants"), variant);
            var resolver = ManifestCatalog.load(Map.of("context", config.context, "platforms", sdkPlatforms),
                    name -> read(directory, name), List.of(target), Map.of(variant, input), UnaryOperator.identity());
            var project = Map.<String, Object>of("featuresAdd", app.featuresAdd, "featuresRemove", app.featuresRemove,
                    "featureOverrides", app.featureOverrides, "platforms", overrides);
            var result = resolver.resolveBuild(project, variant, target, app.buildFeatures);
            var preset = new AppManifestConfiguration();
            preset.platforms.put(target, platformConfig(result.preset()));
            app.platforms = Map.of(target, platformConfig(result.project()));
            return preset;
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new ExtenderException(e, "app.manifest:1: error: " + e.getMessage());
        }
    }
}
