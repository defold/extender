package com.defold.extender.services;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.NoSuchFileException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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

    // Verifies that a failed measurement, e.g. files deleted during the walk, keeps the last known size.
    @Test
    public void testFailedUpdateKeepsPreviousSize() throws Exception {
        when(delegate.getCacheSize())
                .thenReturn(42L)
                .thenThrow(new UncheckedIOException(new NoSuchFileException("deleted")))
                .thenThrow(new IOException("failed"))
                .thenReturn(43L);

        service.updateCacheSize();
        service.updateCacheSize();
        assertEquals(42, gauge.value());
        service.updateCacheSize();
        assertEquals(42, gauge.value());
        service.updateCacheSize();
        assertEquals(43, gauge.value());
    }
}
