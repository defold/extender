package com.defold.extender;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class AppManifestConfiguration {
    public List<?> featuresAdd = List.of();
    public List<?> featuresRemove = List.of();
    public Map<String, Object> featureOverrides = Map.of();
    public List<?> buildFeatures = List.of();

    boolean hasFeatures() throws ExtenderException {
        if (featuresAdd == null || featuresRemove == null || featureOverrides == null || buildFeatures == null) {
            throw new ExtenderException("app.manifest:1: error: Feature lists and overrides cannot be null.");
        }
        return !featuresAdd.isEmpty() || !featuresRemove.isEmpty() || !featureOverrides.isEmpty() || !buildFeatures.isEmpty();
    }

    public Map<String, AppManifestPlatformConfig> platforms = new HashMap<>();
    public Map<String, Object> context = new HashMap<>();
}
