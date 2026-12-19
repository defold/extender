package com.defold.extender.services;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class GradleServiceTest {
    private GradleServiceInterface delegate;
    private GradleService service;
    private Gauge gauge;

    @BeforeEach
    public void setUp() {
        delegate = mock(GradleServiceInterface.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        service = new GradleService(delegate, registry);
        gauge = registry.get("extender.job.gradle.cacheSize").gauge();
    }

    // Verifies that reading the metric never measures the cache, only the scheduled update does.
    @Test
    public void testReadingMetricDoesNotMeasureCache() throws Exception {
        when(delegate.getCacheSize()).thenReturn(42L);

        assertEquals(0, gauge.value());
        verify(delegate, never()).getCacheSize();

        service.updateCacheSize();
        assertEquals(42, gauge.value());
        assertEquals(42, gauge.value());
        verify(delegate, times(1)).getCacheSize();
    }

    // Verifies that a failed measurement keeps the last known size.
    @Test
    public void testFailedUpdateKeepsPreviousSize() throws Exception {
        when(delegate.getCacheSize())
                .thenReturn(42L)
                .thenThrow(new IOException("failed"))
                .thenReturn(41L);

        service.updateCacheSize();
        service.updateCacheSize();
        assertEquals(42, gauge.value());
        service.updateCacheSize();
        assertEquals(41, gauge.value());
    }

    // Verifies that the cache is measured repeatedly at the configured interval.
    @Test
    public void testCacheIsMeasuredOnSchedule() throws Exception {
        when(delegate.getCacheSize()).thenReturn(42L);

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            TestPropertyValues.of("extender.gradle.cache-size-update-interval=10").applyTo(context);
            context.registerBean(GradleService.class, () -> service);
            context.register(SchedulingConfig.class);
            context.refresh();

            verify(delegate, timeout(10000).atLeast(3)).getCacheSize();
            assertEquals(42, gauge.value());
        }
    }

    @Configuration
    @EnableScheduling
    static class SchedulingConfig {
    }
}
