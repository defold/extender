package com.defold.extender.cache;

import com.defold.extender.ExtenderException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ExtensionCompileCacheTest {
    private static final String FAMILY = "1".repeat(64);
    private static final String DIRECT = "2".repeat(64);
    private static final String EFFECTIVE = "3".repeat(64);

    @TempDir
    Path temporary;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    public void requiresAnExplicitSwitchForEachPlatform() {
        MockEnvironment environment = new MockEnvironment();
        ExtensionCompileCache cache = new ExtensionCompileCache(registry, temporary.toString(), "toolchain", 1024, 168, 1000, environment);
        assertFalse(cache.enabledForPlatform("arm64-android"));
        assertFalse(cache.enabledForPlatform("wasm-web"));
        assertFalse(cache.enabledForPlatform("wasm_pthread-web"));

        environment.setProperty("extender.extension-cache.platforms.wasm-web", "true");
        assertTrue(cache.enabledForPlatform("wasm-web"));
        assertFalse(cache.enabledForPlatform("arm64-android"));
        assertFalse(cache.enabledForPlatform("wasm_pthread-web"));

        environment.setProperty("extender.extension-cache.platforms.wasm-web", "false");
        environment.setProperty("extender.extension-cache.platforms.wasm_pthread-web", "true");
        assertFalse(cache.enabledForPlatform("wasm-web"));
        assertTrue(cache.enabledForPlatform("wasm_pthread-web"));
    }

    @Test
    public void restoresAnArchiveAcrossJobsAndServiceRecreation() throws Exception {
        ExtensionCompileCache cache = cache(1024);
        Path first = temporary.resolve("job-a/libExtension.a");
        Files.createDirectories(first.getParent());
        assertFalse(cache.buildOrRestore(FAMILY, DIRECT, null, first,
                () -> writeArchive(first, "compiled archive")).restored());

        ExtensionCompileCache restarted = cache(1024);
        Path second = temporary.resolve("job-b/libExtension_123.a");
        assertTrue(restarted.buildOrRestore(FAMILY, DIRECT, null, second,
                () -> { throw new AssertionError("The second project must reuse the archive"); }).restored());
        assertArrayEquals(Files.readAllBytes(first), Files.readAllBytes(second));
    }

    @Test
    public void remembersAnotherEnvironmentWithTheSameEffectiveInput() throws Exception {
        ExtensionCompileCache cache = cache(1024);
        Path first = temporary.resolve("first.a");
        cache.buildOrRestore(FAMILY, DIRECT, EFFECTIVE, first, () -> writeArchive(first, "archive"));
        String anotherDirect = "4".repeat(64);
        Path second = temporary.resolve("second.a");
        assertTrue(cache.buildOrRestore(FAMILY, anotherDirect, EFFECTIVE, second,
                () -> { throw new AssertionError("The preprocessed fingerprint already has an archive"); }).restored());
        assertTrue(cache(1024).restore(FAMILY, anotherDirect, temporary.resolve("third.a")).isPresent());
    }

    @Test
    public void concurrentJobsShareOneSuccessfulCompilation() throws Exception {
        ExtensionCompileCache cache = cache(1024);
        AtomicInteger compilations = new AtomicInteger();
        CountDownLatch compiling = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Path first = temporary.resolve("first.a");
            Future<ExtensionCompileCache.Result> firstJob = executor.submit(() -> cache.buildOrRestore(FAMILY, DIRECT, EFFECTIVE, first, () -> {
                compilations.incrementAndGet();
                compiling.countDown();
                assertTrue(finish.await(5, TimeUnit.SECONDS));
                return writeArchive(first, "archive");
            }));
            assertTrue(compiling.await(5, TimeUnit.SECONDS));
            Path second = temporary.resolve("second.a");
            Future<ExtensionCompileCache.Result> secondJob = executor.submit(() -> cache.buildOrRestore(FAMILY, DIRECT, EFFECTIVE, second,
                    () -> { compilations.incrementAndGet(); return writeArchive(second, "unexpected archive"); }));
            finish.countDown();
            assertFalse(firstJob.get(5, TimeUnit.SECONDS).restored());
            assertTrue(secondJob.get(5, TimeUnit.SECONDS).restored());
            assertEquals(1, compilations.get());
        } finally {
            finish.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    public void failedCompilationCanBeRetried() throws Exception {
        ExtensionCompileCache cache = cache(1024);
        Path output = temporary.resolve("retry.a");
        assertThrows(ExtenderException.class, () -> cache.buildOrRestore(FAMILY, DIRECT, null, output,
                () -> { throw new ExtenderException("compiler error"); }));
        assertFalse(cache.restore(FAMILY, DIRECT, output).isPresent());
        assertFalse(cache.buildOrRestore(FAMILY, DIRECT, null, output, () -> writeArchive(output, "archive")).restored());
        assertTrue(cache.restore(FAMILY, DIRECT, temporary.resolve("restored.a")).isPresent());
    }

    @Test
    public void evictsTheLeastRecentlyUsedArchive() throws Exception {
        ExtensionCompileCache cache = cache(100);
        Path first = temporary.resolve("first.a");
        cache.buildOrRestore(FAMILY, DIRECT, null, first, () -> writeArchive(first, "12345678"));
        Path cachedFirst = temporary.resolve("cache/native-archives-v1").resolve(FAMILY).resolve(DIRECT + ".a");
        Files.setLastModifiedTime(cachedFirst, FileTime.fromMillis(1));
        Path second = temporary.resolve("second.a");
        cache.buildOrRestore(FAMILY, EFFECTIVE, null, second, () -> writeArchive(second, "abcdefgh"));
        cache.cleanup();
        try (Stream<Path> files = Files.list(cachedFirst.getParent())) {
            assertEquals(files.mapToLong(file -> file.toFile().length()).sum(),
                    registry.get("extender.service.extensionCache.size").gauge().value());
        }
        assertFalse(cache.restore(FAMILY, DIRECT, temporary.resolve("old.a")).isPresent());
        assertTrue(cache.restore(FAMILY, EFFECTIVE, temporary.resolve("new.a")).isPresent());
    }

    @Test
    public void cleanupRemovesWhatNoJobUsedForAWeek() throws Exception {
        ExtensionCompileCache cache = cache(1 << 20);
        Path entries = temporary.resolve("cache/native-archives-v1").resolve(FAMILY);
        Path output = temporary.resolve("output.a");
        String unusedDirect = "4".repeat(64);
        cache.buildOrRestore(FAMILY, DIRECT, EFFECTIVE, output, () -> writeArchive(output, "archive"));
        cache.buildOrRestore(FAMILY, unusedDirect, EFFECTIVE, output, () -> { throw new AssertionError(); });
        Path unusedFamily = Files.createDirectories(entries.resolveSibling("5".repeat(64)));
        Path abandoned = Files.writeString(entries.resolve("publish-1.tmp"), "part");
        Path current = Files.writeString(entries.resolve("publish-2.tmp"), "part");
        Path foreign = Files.writeString(entries.resolve("notes.txt"), "kept");
        FileTime lastWeek = FileTime.from(Instant.now().minus(Duration.ofHours(169)));
        try (Stream<Path> files = Files.list(entries)) {
            for (Path file : files.filter(file -> !file.equals(current)).toList()) {
                Files.setLastModifiedTime(file, lastWeek);
            }
        }
        Files.setLastModifiedTime(unusedFamily, lastWeek);
        assertTrue(cache.restore(FAMILY, DIRECT, output).isPresent());

        cache.cleanup();

        assertTrue(cache.restore(FAMILY, DIRECT, output).isPresent());
        assertTrue(Files.exists(current));
        assertTrue(Files.exists(foreign));
        assertFalse(Files.exists(entries.resolve(unusedDirect + ".ref")));
        assertFalse(Files.exists(abandoned));
        assertFalse(Files.exists(unusedFamily));
    }

    @Test
    public void jobsReadAndStoreDuringCleanup() throws Exception {
        ExtensionCompileCache cache = cache(2000);
        AtomicBoolean finished = new AtomicBoolean();
        ExecutorService executor = Executors.newFixedThreadPool(5);
        try {
            Future<?> cleanup = executor.submit(() -> {
                while (!finished.get()) {
                    cache.cleanup();
                }
            });
            List<Future<?>> jobs = new ArrayList<>();
            for (int thread = 0; thread < 4; thread++) {
                Path output = temporary.resolve("job-" + thread + ".a");
                int offset = thread;
                jobs.add(executor.submit(() -> {
                    for (int i = 0; i < 500; i++) {
                        String content = "archive " + (i + offset) % 40;
                        String key = String.format("%064x", (i + offset) % 40);
                        ExtensionCompileCache.Result result = cache.buildOrRestore(FAMILY, key, null, output,
                                () -> writeArchive(output, content));
                        assertNotEquals(ExtensionCompileCache.Outcome.NOT_STORED, result.outcome());
                        assertEquals(content, Files.readString(output));
                    }
                    return null;
                }));
            }
            for (Future<?> job : jobs) {
                job.get(60, TimeUnit.SECONDS);
            }
            finished.set(true);
            cleanup.get(10, TimeUnit.SECONDS);
        } finally {
            finished.set(true);
            executor.shutdownNow();
        }
        cache.cleanup();
        try (Stream<Path> files = Files.walk(temporary.resolve("cache"))) {
            assertTrue(files.filter(Files::isRegularFile).mapToLong(file -> file.toFile().length()).sum() <= 2000);
        }
    }

    @Test
    public void disabledAndOversizedCachesStillProduceTheRequestedArchive() throws Exception {
        MockEnvironment environment = new MockEnvironment().withProperty("extender.extension-cache.platforms.arm64-android", "true");
        ExtensionCompileCache disabled = new ExtensionCompileCache(registry, "", "toolchain", 1024, 168, 1000, environment);
        assertFalse(disabled.enabledForPlatform("arm64-android"));
        Path output = temporary.resolve("disabled.a");
        assertFalse(disabled.buildOrRestore(FAMILY, DIRECT, null, output, () -> writeArchive(output, "archive")).restored());
        assertEquals("archive", Files.readString(output));
        ExtensionCompileCache small = cache(1);
        assertFalse(small.buildOrRestore(FAMILY, DIRECT, null, output, () -> writeArchive(output, "archive")).restored());
        assertFalse(small.restore(FAMILY, DIRECT, temporary.resolve("oversized-hit.a")).isPresent());
    }

    @Test
    public void untrackedDependenciesKeepTheBuildButSkipPublication() throws Exception {
        ExtensionCompileCache cache = cache(1024);
        Path output = temporary.resolve("local-only.a");
        assertFalse(cache.buildOrRestore(FAMILY, DIRECT, null, output, () -> {
            Files.writeString(output, "archive");
            return false;
        }).restored());
        assertEquals("archive", Files.readString(output));
        assertFalse(cache.restore(FAMILY, DIRECT, temporary.resolve("stale.a")).isPresent());
    }

    @Test
    public void aHitReportsHowLongTheArchiveTookToBuild() throws Exception {
        Path output = temporary.resolve("slow.a");
        ExtensionCompileCache.Result built = cache(1024).buildOrRestore(FAMILY, DIRECT, EFFECTIVE, output, () -> {
            Thread.sleep(20);
            return writeArchive(output, "archive");
        });
        assertEquals(ExtensionCompileCache.Outcome.STORED, built.outcome());
        assertTrue(built.compileMillis() >= 20, built.toString());
        Path restored = temporary.resolve("restored.a");
        assertEquals(new ExtensionCompileCache.Result(ExtensionCompileCache.Outcome.DIRECT_HIT, built.compileMillis()),
                cache(1024).buildOrRestore(FAMILY, DIRECT, EFFECTIVE, restored, () -> { throw new AssertionError(); }));
        assertEquals(new ExtensionCompileCache.Result(ExtensionCompileCache.Outcome.EFFECTIVE_HIT, built.compileMillis()),
                cache(1024).buildOrRestore(FAMILY, "4".repeat(64), EFFECTIVE, restored, () -> { throw new AssertionError(); }));
    }

    @ParameterizedTest
    @CsvSource({".a, ''", ".a, damaged", ".meta, ''", ".meta, damaged"})
    public void aDamagedEntryIsRemovedAndBuiltAgain(String suffix, String content) throws Exception {
        ExtensionCompileCache cache = cache(1024);
        Path output = temporary.resolve("first.a");
        cache.buildOrRestore(FAMILY, DIRECT, null, output, () -> writeArchive(output, "archive"));
        Path entries = temporary.resolve("cache/native-archives-v1").resolve(FAMILY);
        Files.writeString(entries.resolve(DIRECT + suffix), content);

        Path second = temporary.resolve("second.a");
        assertFalse(cache.restore(FAMILY, DIRECT, second).isPresent());
        assertFalse(Files.exists(second));
        assertEquals(1, registry.get("extender.service.extensionCache.error").tag("operation", "checksum").counter().count());
        try (Stream<Path> files = Files.list(entries)) {
            assertEquals(List.of(), files.toList());
        }
        assertEquals(ExtensionCompileCache.Outcome.STORED,
                cache.buildOrRestore(FAMILY, DIRECT, null, second, () -> writeArchive(second, "archive")).outcome());
        assertTrue(cache.restore(FAMILY, DIRECT, temporary.resolve("third.a")).isPresent());
    }

    private static boolean writeArchive(Path output, String contents) throws IOException {
        Files.writeString(output, contents);
        return true;
    }

    private ExtensionCompileCache cache(long size) {
        return new ExtensionCompileCache(registry, temporary.resolve("cache").toString(), "android-ndk25", size, 168, 1000,
                new MockEnvironment());
    }
}
