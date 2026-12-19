package com.defold.extender.cache;

import com.defold.extender.ExtenderException;
import com.defold.extender.metrics.MetricsWriter;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.BaseUnits;

import org.apache.commons.compress.archivers.ar.ArArchiveEntry;
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ExtensionCompileCache {
    private static final Logger LOGGER = LoggerFactory.getLogger(ExtensionCompileCache.class);
    private static final String KEY_PATTERN = "[0-9a-f]{64}";
    private static final String META_PATTERN = KEY_PATTERN + " \\d{1,18}";
    private static final String ENTRY_PATTERN = KEY_PATTERN + "\\.(?:a|meta|ref)|publish-.*\\.tmp";
    private static final long TEMPORARY_TTL_MILLIS = TimeUnit.HOURS.toMillis(1);
    // The "/" member of the GNU format is read as an empty name.
    private static final Set<String> SYMBOL_TABLES = Set.of("", "__.SYMDEF", "__.SYMDEF SORTED");

    private final Path directory;
    private final String toolchainId;
    private final long maxSizeBytes;
    private final long ttlMillis;
    private final long probeTimeoutMillis;
    private final Environment environment;
    private final MeterRegistry registry;
    private final ConcurrentHashMap<String, BuildLock> builds = new ConcurrentHashMap<>();

    private volatile long size;

    public ExtensionCompileCache(
            MeterRegistry registry,
            @Value("${extender.extension-cache.directory:}") String directory,
            @Value("${extender.extension-cache.toolchain-id:}") String toolchainId,
            @Value("${extender.extension-cache.max-size-bytes:5368709120}") long maxSizeBytes,
            @Value("${extender.extension-cache.ttl-hours:168}") long ttlHours,
            @Value("${extender.extension-cache.probe-timeout-millis:1000}") long probeTimeoutMillis,
            Environment environment) {
        this.directory = directory.isBlank() ? null : Path.of(directory).toAbsolutePath().normalize().resolve("native-archives-v1");
        this.toolchainId = toolchainId;
        this.maxSizeBytes = maxSizeBytes;
        this.ttlMillis = TimeUnit.HOURS.toMillis(ttlHours);
        this.probeTimeoutMillis = probeTimeoutMillis;
        this.environment = environment;
        this.registry = registry;
        Gauge.builder("extender.service.extensionCache.size", this, cache -> cache.size).baseUnit(BaseUnits.BYTES).register(registry);
    }

    public boolean enabledForPlatform(String platform) {
        return enabled() && environment.getProperty("extender.extension-cache.platforms." + platform, Boolean.class, false);
    }

    private boolean enabled() {
        return directory != null && !toolchainId.isBlank() && maxSizeBytes > 0;
    }

    public String toolchainId() {
        return toolchainId;
    }

    public long probeTimeoutMillis() {
        return probeTimeoutMillis;
    }

    public enum Outcome { DIRECT_HIT, EFFECTIVE_HIT, STORED, NOT_STORED }

    /** {@code compileMillis} is how long the archive took to build, in this job or in the one that stored it. */
    public record Result(Outcome outcome, long compileMillis) {
        public boolean restored() {
            return outcome == Outcome.DIRECT_HIT || outcome == Outcome.EFFECTIVE_HIT;
        }
    }

    private record Meta(String checksum, long compileMillis) {}

    /** Returns how long the restored archive took to build, or nothing on a miss. */
    public OptionalLong restore(String family, String lookupKey, Path output) {
        if (!enabled() || lookupKey == null) {
            return OptionalLong.empty();
        }
        try {
            Path alias = alias(family, lookupKey);
            String key = lookupKey;
            if (!Files.isRegularFile(artifact(family, key), LinkOption.NOFOLLOW_LINKS)) {
                key = Files.readString(alias, StandardCharsets.US_ASCII);
                if (!key.matches(KEY_PATTERN)) {
                    return OptionalLong.empty();
                }
            }
            Path artifact = artifact(family, key);
            Path meta = meta(family, key);
            Meta expected = readMeta(meta);
            if (!expected.checksum().equals(copy(artifact, output, expected.checksum()))) {
                LOGGER.warn("Removing the damaged extension cache entry {}", artifact);
                countError("checksum");
                Files.deleteIfExists(artifact);
                Files.deleteIfExists(meta);
                return OptionalLong.empty();
            }
            markUsed(artifact);
            markUsed(meta);
            if (!key.equals(lookupKey)) {
                markUsed(alias);
            }
            return OptionalLong.of(expected.compileMillis());
        } catch (NoSuchFileException e) {
            return OptionalLong.empty();
        } catch (IOException | SecurityException e) {
            LOGGER.warn("Could not restore extension cache {}, continuing with compilation", family, e);
            countError("restore");
            return OptionalLong.empty();
        }
    }

    private static void markUsed(Path entry) {
        try {
            Files.setLastModifiedTime(entry, FileTime.fromMillis(System.currentTimeMillis()));
        } catch (NoSuchFileException e) {
            LOGGER.debug("The cleanup removed the extension cache entry {} while it was restored", entry);
        } catch (IOException | SecurityException e) {
            LOGGER.warn("Could not update extension cache access time {}", entry, e);
        }
    }

    public Result buildOrRestore(String family, String directKey, String effectiveKey, Path output, BuildAction build)
            throws IOException, InterruptedException, ExtenderException {
        if (!enabled() || directKey == null) {
            long start = System.nanoTime();
            build.run();
            return new Result(Outcome.NOT_STORED, millisSince(start));
        }
        String artifactKey = effectiveKey == null ? directKey : effectiveKey;
        String lockKey = familyDirectory(family).resolve(checkedKey(artifactKey)).toString();
        BuildLock buildLock = builds.compute(lockKey, (key, current) -> {
            BuildLock selected = current == null ? new BuildLock() : current;
            selected.users++;
            return selected;
        });
        boolean locked = false;
        try {
            buildLock.lock.lockInterruptibly();
            locked = true;
            OptionalLong restored = restore(family, directKey, output);
            if (restored.isPresent()) {
                return new Result(Outcome.DIRECT_HIT, restored.getAsLong());
            }
            restored = restore(family, effectiveKey, output);
            if (restored.isPresent()) {
                publishAlias(family, directKey, artifactKey);
                return new Result(Outcome.EFFECTIVE_HIT, restored.getAsLong());
            }
            long start = System.nanoTime();
            boolean shareable = build.run();
            long compileMillis = millisSince(start);
            boolean stored = shareable && store(family, directKey, artifactKey, output, compileMillis);
            return new Result(stored ? Outcome.STORED : Outcome.NOT_STORED, compileMillis);
        } finally {
            if (locked) {
                buildLock.lock.unlock();
            }
            builds.computeIfPresent(lockKey, (key, current) -> --current.users == 0 ? null : current);
        }
    }

    private static long millisSince(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    /** Whether {@code archive} is a self-contained archive of exactly {@code objects}, in their order. */
    public static boolean holdsExactly(Path archive, List<String> objects) {
        List<String> members = new ArrayList<>();
        try (ArArchiveInputStream input = new ArArchiveInputStream(new BufferedInputStream(
                Files.newInputStream(archive, LinkOption.NOFOLLOW_LINKS)))) {
            ArArchiveEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                // The BSD format pads long names with zeros.
                members.add(entry.getName().replaceFirst("\0+$", ""));
            }
        } catch (IOException | IllegalArgumentException e) {
            LOGGER.debug("Could not read the members of {}", archive, e);
            return false;
        }
        if (!members.isEmpty() && SYMBOL_TABLES.contains(members.getFirst())) {
            members.removeFirst();
        }
        return members.equals(objects.stream().map(object -> Path.of(object).getFileName().toString()).toList());
    }

    @FunctionalInterface
    public interface BuildAction {
        /** Build the requested output and report whether it can be shared with later jobs. */
        boolean run() throws IOException, InterruptedException, ExtenderException;
    }

    private static final class BuildLock {
        private final ReentrantLock lock = new ReentrantLock();
        private int users;
    }

    private boolean store(String family, String directKey, String artifactKey, Path output, long compileMillis) {
        try {
            if (!Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS) || Files.size(output) > maxSizeBytes) {
                return false;
            }
            String checksum = copy(output, artifact(family, artifactKey), null);
            publish(meta(family, artifactKey), checksum + " " + compileMillis);
            publishAlias(family, directKey, artifactKey);
            return true;
        } catch (IOException | SecurityException e) {
            LOGGER.warn("Could not store extension cache {}", family, e);
            countError("store");
            return false;
        }
    }

    private static Meta readMeta(Path meta) throws IOException {
        String content = Files.readString(meta, StandardCharsets.US_ASCII);
        if (!content.matches(META_PATTERN)) {
            return new Meta("", 0);
        }
        return new Meta(content.substring(0, 64), Long.parseLong(content.substring(65)));
    }

    private void publishAlias(String family, String directKey, String artifactKey) {
        if (directKey.equals(artifactKey)) {
            return;
        }
        try {
            publish(alias(family, directKey), artifactKey);
        } catch (IOException | SecurityException e) {
            LOGGER.warn("Could not publish extension cache alias {}", family, e);
            countError("store");
        }
    }

    private record Entry(Path path, long size, long lastUsed) {}

    /**
     * Removes what no job used for the configured time, then the least recently used entries
     * until the cache fits its size. Jobs read and store entries meanwhile.
     */
    @Scheduled(fixedDelayString = "${extender.extension-cache.cleanup-interval:300000}")
    public void cleanup() {
        if (!enabled() || !Files.isDirectory(directory)) {
            return;
        }
        long now = System.currentTimeMillis();
        long unusedSince = now - ttlMillis;
        List<Entry> entries = new ArrayList<>();
        List<Path> unusedFamilies = new ArrayList<>();
        try {
            Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) {
                    if (!path.equals(directory) && attributes.lastModifiedTime().toMillis() < unusedSince) {
                        unusedFamilies.add(path);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                    if (path.getFileName().toString().matches(ENTRY_PATTERN)) {
                        entries.add(new Entry(path, attributes.size(), attributes.lastModifiedTime().toMillis()));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path path, IOException e) throws IOException {
                    if (e instanceof NoSuchFileException) {
                        return FileVisitResult.CONTINUE;
                    }
                    throw e;
                }
            });
            size = removeUnused(entries, unusedSince, now - TEMPORARY_TTL_MILLIS);
            for (Path family : unusedFamilies) {
                try {
                    Files.deleteIfExists(family);
                } catch (DirectoryNotEmptyException e) {
                    LOGGER.debug("The extension cache family {} is in use", family);
                }
            }
        } catch (IOException | SecurityException e) {
            LOGGER.warn("Could not clean the extension cache", e);
            countError("cleanup");
        }
    }

    private void countError(String operation) {
        MetricsWriter.metricsCounterIncrement(registry, "extender.service.extensionCache.error", "operation", operation);
    }

    /** Returns the size of what is left. */
    private long removeUnused(List<Entry> entries, long unusedSince, long abandonedSince) throws IOException {
        Map<Path, Long> sizes = new HashMap<>();
        entries.forEach(entry -> sizes.put(entry.path(), entry.size()));
        long left = entries.stream().mapToLong(Entry::size).sum();
        entries.sort(Comparator.comparingLong(Entry::lastUsed));
        for (Entry entry : entries) {
            String name = entry.path().getFileName().toString();
            boolean temporary = name.endsWith(".tmp");
            if (entry.lastUsed() >= (temporary ? abandonedSince : unusedSince) && (temporary || left <= maxSizeBytes)) {
                continue;
            }
            List<Path> removed = new ArrayList<>(List.of(entry.path()));
            if (name.endsWith(".a")) {
                removed.add(entry.path().resolveSibling(name.replace(".a", ".meta")));
            } else if (name.endsWith(".meta")) {
                removed.add(entry.path().resolveSibling(name.replace(".meta", ".a")));
            }
            for (Path path : removed) {
                Files.deleteIfExists(path);
                Long freed = sizes.remove(path);
                left -= freed == null ? 0 : freed;
            }
        }
        return left;
    }

    private Path familyDirectory(String family) {
        return directory.resolve(checkedKey(family));
    }

    private Path artifact(String family, String key) {
        return familyDirectory(family).resolve(checkedKey(key) + ".a");
    }

    private Path alias(String family, String key) {
        return familyDirectory(family).resolve(checkedKey(key) + ".ref");
    }

    private Path meta(String family, String key) {
        return familyDirectory(family).resolve(checkedKey(key) + ".meta");
    }

    private static String checkedKey(String key) {
        if (key == null || !key.matches(KEY_PATTERN)) {
            throw new IllegalArgumentException("Extension cache keys must be SHA-256 hex strings");
        }
        return key;
    }

    /**
     * Copies {@code source} and returns the SHA-256 of what was read. With an {@code expected} checksum
     * the target is left alone unless the content has it.
     */
    private static String copy(Path source, Path target, String expected) throws IOException {
        Files.createDirectories(target.toAbsolutePath().getParent());
        Path temporary = temporary(target);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = new DigestInputStream(Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS), digest);
                    OutputStream output = Files.newOutputStream(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                input.transferTo(output);
            }
            String checksum = HexFormat.of().formatHex(digest.digest());
            if (expected == null || expected.equals(checksum)) {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            return checksum;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        } finally {
            deleteTemporary(temporary);
        }
    }

    private static void publish(Path target, String content) throws IOException {
        Files.createDirectories(target.getParent());
        Path temporary = temporary(target);
        try {
            Files.writeString(temporary, content, StandardCharsets.US_ASCII, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            deleteTemporary(temporary);
        }
    }

    private static Path temporary(Path target) {
        return target.resolveSibling("publish-" + UUID.randomUUID() + ".tmp");
    }

    private static void deleteTemporary(Path temporary) {
        try {
            Files.deleteIfExists(temporary);
        } catch (IOException | SecurityException e) {
            LOGGER.warn("Could not clean extension cache temporary file {}", temporary, e);
        }
    }
}
