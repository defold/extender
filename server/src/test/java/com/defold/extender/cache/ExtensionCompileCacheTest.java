package com.defold.extender.cache;

import com.defold.extender.ExtenderException;
import com.defold.extender.cache.NotCacheableException.Reason;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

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
        ExtensionCompileCache cache = cache(4096);
        Path first = temporary.resolve("first.a");
        cache.buildOrRestore(FAMILY, DIRECT, null, first, () -> writeArchive(first, "12345678"));
        Path cachedFirst = temporary.resolve("cache/native-archives-v1").resolve(FAMILY).resolve(DIRECT + ".a");
        Files.setLastModifiedTime(cachedFirst, FileTime.fromMillis(1));
        Path second = temporary.resolve("second.a");
        cache.buildOrRestore(FAMILY, EFFECTIVE, null, second, () -> writeArchive(second, "abcdefgh"));
        cache.cleanup();
        try (Stream<Path> files = Files.list(cachedFirst.getParent())) {
            assertEquals(files.count() * 4096,
                    registry.get("extender.service.extensionCache.size").gauge().value());
        }
        assertFalse(cache.restore(FAMILY, DIRECT, temporary.resolve("old.a")).isPresent());
        assertTrue(cache.restore(FAMILY, EFFECTIVE, temporary.resolve("new.a")).isPresent());

        FileUtils.deleteDirectory(temporary.resolve("cache/native-archives-v1").toFile());
        cache.cleanup();
        assertEquals(0, registry.get("extender.service.extensionCache.size").gauge().value());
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
        ExtensionCompileCache cache = cache(10 * 4096);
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
                        // Archives built for the same key differ between jobs.
                        String content = "archive " + (i + offset) % 40 + " ";
                        String key = String.format("%064x", (i + offset) % 40);
                        ExtensionCompileCache.Result result = cache.buildOrRestore(FAMILY, key, null, output,
                                () -> writeArchive(output, content + UUID.randomUUID()));
                        assertNotEquals(ExtensionCompileCache.Outcome.NOT_STORED, result.outcome());
                        assertTrue(Files.readString(output).startsWith(content));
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
            assertTrue(files.filter(Files::isRegularFile).count() <= 10);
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
            return Reason.UNCOVERED_HEADER;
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
        assertEquals(new ExtensionCompileCache.Result(ExtensionCompileCache.Outcome.DIRECT_HIT, built.compileMillis(), null),
                cache(1024).buildOrRestore(FAMILY, DIRECT, EFFECTIVE, restored, () -> { throw new AssertionError(); }));
        assertEquals(new ExtensionCompileCache.Result(ExtensionCompileCache.Outcome.EFFECTIVE_HIT, built.compileMillis(), null),
                cache(1024).buildOrRestore(FAMILY, "4".repeat(64), EFFECTIVE, restored, () -> { throw new AssertionError(); }));
    }

    @ParameterizedTest
    @CsvSource({"0, 0", "10, 0", "89, 0", "90, 0", "90, 7", "90, 25", "90, 26", "90, 89"})
    public void aDamagedEntryIsRemovedAndBuiltAgain(int length, int damaged) throws Exception {
        ExtensionCompileCache cache = cache(1024);
        Path output = temporary.resolve("first.a");
        cache.buildOrRestore(FAMILY, DIRECT, null, output, () -> writeArchive(output, "archive"));
        Path entries = temporary.resolve("cache/native-archives-v1").resolve(FAMILY);
        byte[] content = Files.readAllBytes(entries.resolve(DIRECT + ".a"));
        assertEquals(90, content.length);
        content[damaged] = (byte) (content[damaged] == '9' ? '0' : '9');
        Files.write(entries.resolve(DIRECT + ".a"), Arrays.copyOf(content, length));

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

    @Test
    public void aDamagedDirectEntryDoesNotHideTheAlias() throws Exception {
        ExtensionCompileCache cache = cache(1024);
        Path output = temporary.resolve("first.a");
        cache.buildOrRestore(FAMILY, DIRECT, EFFECTIVE, output, () -> writeArchive(output, "archive"));
        Files.writeString(temporary.resolve("cache/native-archives-v1").resolve(FAMILY).resolve(DIRECT + ".a"), "damaged");
        Files.delete(output);
        assertTrue(cache.restore(FAMILY, DIRECT, output).isPresent());
        assertEquals("archive", Files.readString(output));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void jobsDoNotTakeTurnsWhenThereIsNothingToShare(boolean compiles) throws Exception {
        ExtensionCompileCache cache = cache(1024);
        AtomicBoolean first = new AtomicBoolean(true);
        CountDownLatch others = new CountDownLatch(3);
        List<Thread> threads = new CopyOnWriteArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(4, task -> {
            threads.add(new Thread(task));
            return threads.getLast();
        });
        try {
            List<Future<?>> jobs = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Path output = temporary.resolve("job-" + i + ".a");
                jobs.add(executor.submit(() -> cache.buildOrRestore(FAMILY, DIRECT, null, output, () -> {
                    if (first.getAndSet(false)) {
                        while (threads.stream().filter(thread -> thread.getState() == Thread.State.WAITING).count() < 3) {
                            Thread.sleep(1);
                        }
                    } else {
                        others.countDown();
                        assertTrue(others.await(10, TimeUnit.SECONDS), "the other jobs compile one after another");
                    }
                    if (!compiles) {
                        throw new ExtenderException("compiler error");
                    }
                    return Reason.UNCOVERED_HEADER;
                })));
            }
            for (Future<?> job : jobs) {
                try {
                    job.get(20, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    assertEquals("compiler error", e.getCause().getMessage());
                }
            }
        } finally {
            executor.shutdownNow();
        }
        Path output = temporary.resolve("later.a");
        assertNull(cache.buildOrRestore(FAMILY, DIRECT, null, output, () -> writeArchive(output, "archive")).reason());
        assertTrue(cache.restore(FAMILY, DIRECT, output).isPresent());
    }

    @Test
    public void cleanupGoesOnAfterWhatItCannotRemove() throws Exception {
        ExtensionCompileCache cache = cache(1 << 20);
        Path output = temporary.resolve("output.a");
        Path entries = temporary.resolve("cache/native-archives-v1");
        String foreign = "0".repeat(64);
        for (String family : List.of(foreign, FAMILY)) {
            cache.buildOrRestore(family, DIRECT, null, output, () -> writeArchive(output, "archive"));
            Files.setLastModifiedTime(entries.resolve(family).resolve(DIRECT + ".a"),
                    FileTime.fromMillis(family.equals(foreign) ? 1 : 1000));
        }
        Path other = Files.createDirectories(entries.resolve("lost+found"));
        Files.setLastModifiedTime(other, FileTime.fromMillis(1));
        Files.setPosixFilePermissions(entries.resolve(foreign), PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeFalse(Files.isWritable(entries.resolve(foreign)), "root can write everywhere");
            cache.cleanup();
        } finally {
            Files.setPosixFilePermissions(entries.resolve(foreign), PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        assertFalse(Files.exists(entries.resolve(FAMILY).resolve(DIRECT + ".a")));
        assertTrue(Files.exists(other));
        assertEquals(1, registry.get("extender.service.extensionCache.error").tag("operation", "cleanup").counter().count());
        assertEquals(4096, registry.get("extender.service.extensionCache.size").gauge().value());
    }

    @Test
    public void cleanupFollowsALinkToItsOwnDirectory() throws Exception {
        ExtensionCompileCache cache = cache(1 << 20);
        Path output = temporary.resolve("output.a");
        Path entries = temporary.resolve("cache/native-archives-v1");
        Files.createDirectories(temporary.resolve("volume"));
        Files.createDirectories(entries.getParent());
        Files.createSymbolicLink(entries, temporary.resolve("volume"));
        cache.buildOrRestore(FAMILY, DIRECT, null, output, () -> writeArchive(output, "archive"));
        Files.setLastModifiedTime(entries.resolve(FAMILY).resolve(DIRECT + ".a"), FileTime.fromMillis(1000));
        cache.cleanup();
        assertFalse(Files.exists(entries.resolve(FAMILY).resolve(DIRECT + ".a")));
    }

    private static Reason writeArchive(Path output, String contents) throws IOException {
        Files.writeString(output, contents);
        return null;
    }

    private ExtensionCompileCache cache(long size) {
        return new ExtensionCompileCache(registry, temporary.resolve("cache").toString(), "android-ndk25", size, 168, 1000,
                new MockEnvironment());
    }
}
