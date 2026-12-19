package com.defold.extender.services;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.defold.extender.ExtenderBuildState;
import com.defold.extender.ExtenderException;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.BaseUnits;

@Service
public class GradleService {
    private static final Logger LOGGER = LoggerFactory.getLogger(GradleService.class);

    private final GradleServiceInterface gradleService;
    private volatile long cacheSize;

    public GradleService(GradleServiceInterface service,
                        MeterRegistry registry) {
        gradleService = service;
        Gauge.builder("extender.job.gradle.cacheSize", this, GradleService::getCacheSize).baseUnit(BaseUnits.BYTES).register(registry);
    }

    public List<GradleArtifact> resolveDependencies(ExtenderBuildState buildState, Map<String, Object> env, List<File> outputFiles)
        throws IOException, ExtenderException {
        return gradleService.resolveDependencies(buildState, env, outputFiles);
    }

    public File getGradleHome() {
        return gradleService.getGradleHome();
    }

    public long getCacheSize() {
        return cacheSize;
    }

    // Measuring walks the whole Gradle home, which is too slow to do on every metrics scrape
    @Scheduled(fixedDelayString="${extender.gradle.cache-size-update-interval:300000}")
    public void updateCacheSize() {
        try {
            cacheSize = gradleService.getCacheSize();
        } catch (IOException | UncheckedIOException exc) {
            // a running build can delete files during the walk
            LOGGER.warn("Failed to measure the Gradle cache size, keeping the previous value", exc);
        }
    }
}
