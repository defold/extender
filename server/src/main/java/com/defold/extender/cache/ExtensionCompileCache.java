package com.defold.extender.cache;

import com.defold.extender.ExtenderException;
import com.defold.extender.cache.NotCacheableException.Reason;
import com.defold.extender.metrics.MetricsWriter;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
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
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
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
import org.apache.commons.io.IOUtils;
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
    private static final int KEY_LENGTH = 64;
    // An entry is the archive, how long it took to build and the SHA-256 of both, in one file,
    // so that no reader can find one without the others.
    private static final String COMPILE_MILLIS_FORMAT = "%019d";
    private static final int COMPILE_MILLIS_LENGTH = 19;
    private static final String ENTRY_PATTERN = KEY_PATTERN + "\\.(?:a|ref)|publish-.*\\.tmp";
    private static final long DISK_BLOCK = 4096;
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
            @Value("${extender.extension-cache.probe-timeout-millis:0}") long probeTimeoutMillis,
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

    /**
     * @param compileMillis how long the archive took to build, in this job or in the one that stored it
     * @param reason        why the archive was not stored; null for the other outcomes
     */
    public record Result(Outcome outcome, long compileMillis, Reason reason) {
        public boolean restored() {
            return outcome == Outcome.DIRECT_HIT || outcome == Outcome.EFFECTIVE_HIT;
        }
    }

    /** Returns how long the restored archive took to build, or nothing on a miss. */
    public OptionalLong restore(String family, String lookupKey, Path output) {
        if (!enabled() || lookupKey == null) {
            return OptionalLong.empty();
        }
        OptionalLong restored = restoreEntry(artifact(family, lookupKey), output);
        if (restored.isPresent()) {
            return restored;
        }
        Path alias = alias(family, lookupKey);
        try (InputStream input = Files.newInputStream(alias, LinkOption.NOFOLLOW_LINKS)) {
            String key = new String(input.readNBytes(KEY_LENGTH + 1), StandardCharsets.US_ASCII);
            if (key.matches(KEY_PATTERN)) {
                restored = restoreEntry(artifact(family, key), output);
            }
        } catch (NoSuchFileException e) {
            return OptionalLong.empty();
        } catch (IOException | SecurityException e) {
            LOGGER.warn("Could not read the extension cache alias {}", alias, e);
            countError("restore");
        }
        if (restored.isPresent()) {
            markUsed(alias);
        }
        return restored;
    }

    private OptionalLong restoreEntry(Path entry, Path output) {
        try {
            Object file = fileKey(entry);
            try (FileChannel channel = FileChannel.open(entry, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                markUsed(entry);
                OptionalLong compileMillis = copyVerified(channel, output);
                if (compileMillis.isEmpty()) {
                    removeDamaged(entry, file);
                }
                return compileMillis;
            }
        } catch (NoSuchFileException e) {
            return OptionalLong.empty();
        } catch (IOException | SecurityException e) {
            LOGGER.warn("Could not restore extension cache {}, continuing with compilation", entry, e);
            countError("restore");
            return OptionalLong.empty();
        }
    }

    // Entries are replaced and removed under one lock, so that nothing removes an entry it has not looked at.
    private synchronized void publish(Path temporary, Path target) throws IOException {
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private synchronized void removeDamaged(Path entry, Object file) throws IOException {
        if (Objects.equals(file, fileKey(entry))) {
            LOGGER.warn("Removing the damaged extension cache entry {}", entry);
            countError("checksum");
            Files.deleteIfExists(entry);
        }
    }

    private synchronized boolean removeUnused(Entry entry) throws IOException {
        if (Files.getLastModifiedTime(entry.path(), LinkOption.NOFOLLOW_LINKS).toMillis() != entry.lastUsed()) {
            return false;
        }
        Files.delete(entry.path());
        return true;
    }

    private static Object fileKey(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
    }

    /** Leaves the output alone and returns nothing unless the entry has the checksum stored with it. */
    private static OptionalLong copyVerified(FileChannel entry, Path output) throws IOException {
        long size = entry.size() - COMPILE_MILLIS_LENGTH - KEY_LENGTH;
        if (size < 0) {
            return OptionalLong.empty();
        }
        Files.createDirectories(output.toAbsolutePath().getParent());
        Path temporary = temporary(output);
        try {
            MessageDigest digest = digest();
            InputStream input = new DigestInputStream(Channels.newInputStream(entry), digest);
            try (OutputStream target = Files.newOutputStream(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                IOUtils.copyLarge(input, target, 0, size);
            }
            String compileMillis = new String(input.readNBytes(COMPILE_MILLIS_LENGTH), StandardCharsets.US_ASCII);
            String checksum = HexFormat.of().formatHex(digest.digest());
            if (!checksum.equals(new String(input.readNBytes(KEY_LENGTH), StandardCharsets.US_ASCII))) {
                return OptionalLong.empty();
            }
            Files.move(temporary, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return OptionalLong.of(Long.parseLong(compileMillis));
        } finally {
            deleteTemporary(temporary);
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
            Reason reason = build.run();
            return new Result(Outcome.NOT_STORED, millisSince(start), reason);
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
            if (buildLock.built) {
                // The archive is in the cache by now. If the first job failed or could not share it,
                // the others compile side by side.
                buildLock.lock.unlock();
                locked = false;
            } else {
                buildLock.built = true;
            }
            return restoreOrBuild(family, directKey, artifactKey, output, build);
        } finally {
            if (locked) {
                buildLock.lock.unlock();
            }
            builds.computeIfPresent(lockKey, (key, current) -> --current.users == 0 ? null : current);
        }
    }

    private Result restoreOrBuild(String family, String directKey, String artifactKey, Path output, BuildAction build)
            throws IOException, InterruptedException, ExtenderException {
        OptionalLong restored = restore(family, directKey, output);
        if (restored.isPresent()) {
            return new Result(Outcome.DIRECT_HIT, restored.getAsLong(), null);
        }
        if (!artifactKey.equals(directKey)) {
            restored = restore(family, artifactKey, output);
            if (restored.isPresent()) {
                publishAlias(family, directKey, artifactKey);
                return new Result(Outcome.EFFECTIVE_HIT, restored.getAsLong(), null);
            }
        }
        long start = System.nanoTime();
        Reason reason = build.run();
        long compileMillis = millisSince(start);
        if (reason == null) {
            reason = store(family, directKey, artifactKey, output, compileMillis);
        }
        return new Result(reason == null ? Outcome.STORED : Outcome.NOT_STORED, compileMillis, reason);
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
        /** Builds the requested output and returns why later jobs can't share it, or null if they can. */
        Reason run() throws IOException, InterruptedException, ExtenderException;
    }

    private static final class BuildLock {
        private final ReentrantLock lock = new ReentrantLock();
        private int users;
        private boolean built;
    }

    /** Returns why the archive was not stored, or null. */
    private Reason store(String family, String directKey, String artifactKey, Path output, long compileMillis) {
        try {
            if (Files.size(output) > maxSizeBytes) {
                return Reason.TOO_LARGE;
            }
            Path target = artifact(family, artifactKey);
            Files.createDirectories(target.getParent());
            Path temporary = temporary(target);
            try {
                MessageDigest digest = digest();
                try (InputStream input = Files.newInputStream(output, LinkOption.NOFOLLOW_LINKS);
                        OutputStream entry = new DigestOutputStream(Files.newOutputStream(temporary,
                                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), digest)) {
                    input.transferTo(entry);
                    entry.write(String.format(Locale.ROOT, COMPILE_MILLIS_FORMAT, compileMillis).getBytes(StandardCharsets.US_ASCII));
                    entry.write(HexFormat.of().formatHex(digest.digest()).getBytes(StandardCharsets.US_ASCII));
                }
                publish(temporary, target);
            } finally {
                deleteTemporary(temporary);
            }
            publishAlias(family, directKey, artifactKey);
            return null;
        } catch (IOException | SecurityException e) {
            LOGGER.warn("Could not store extension cache {}", family, e);
            countError("store");
            return Reason.STORE_FAILED;
        }
    }

    private void publishAlias(String family, String directKey, String artifactKey) {
        if (directKey.equals(artifactKey)) {
            return;
        }
        Path alias = alias(family, directKey);
        Path temporary = temporary(alias);
        try {
            Files.writeString(temporary, artifactKey, StandardCharsets.US_ASCII, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            publish(temporary, alias);
        } catch (IOException | SecurityException e) {
            LOGGER.warn("Could not publish extension cache alias {}", family, e);
            countError("store");
        } finally {
            deleteTemporary(temporary);
        }
    }

    private record Entry(Path path, long size, long lastUsed) {}

    /**
     * Removes what no job used for the configured time, then the least recently used entries
     * until the cache fits its size. Jobs read and store entries meanwhile.
     */
    @Scheduled(fixedDelayString = "${extender.extension-cache.cleanup-interval:300000}")
    public void cleanup() {
        if (!enabled()) {
            return;
        }
        if (!Files.isDirectory(directory)) {
            size = 0;
            return;
        }
        long now = System.currentTimeMillis();
        long unusedSince = now - ttlMillis;
        List<Entry> entries = new ArrayList<>();
        List<Path> unusedFamilies = new ArrayList<>();
        List<Exception> failures = new ArrayList<>();
        try {
            Files.walkFileTree(directory.toRealPath(), new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) {
                    if (path.getFileName().toString().matches(KEY_PATTERN) && attributes.lastModifiedTime().toMillis() < unusedSince) {
                        unusedFamilies.add(path);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                    if (path.getFileName().toString().matches(ENTRY_PATTERN)) {
                        // An alias is 64 bytes long and takes a block of the disk.
                        long size = Math.ceilDiv(attributes.size(), DISK_BLOCK) * DISK_BLOCK;
                        entries.add(new Entry(path, size, attributes.lastModifiedTime().toMillis()));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path path, IOException e) {
                    if (!(e instanceof NoSuchFileException)) {
                        failures.add(e);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path path, IOException e) {
                    if (e != null) {
                        failures.add(e);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | SecurityException e) {
            failures.add(e);
        }
        size = removeUnused(entries, unusedSince, now - TEMPORARY_TTL_MILLIS, failures);
        for (Path family : unusedFamilies) {
            try {
                Files.deleteIfExists(family);
            } catch (DirectoryNotEmptyException e) {
                LOGGER.debug("The extension cache family {} is in use", family);
            } catch (IOException | SecurityException e) {
                failures.add(e);
            }
        }
        if (!failures.isEmpty()) {
            LOGGER.warn("Could not clean {} paths of the extension cache, the first one:", failures.size(), failures.getFirst());
            countError("cleanup");
        }
    }

    private void countError(String operation) {
        MetricsWriter.metricsCounterIncrement(registry, "extender.service.extensionCache.error", "operation", operation);
    }

    /** Returns the size of what is left. */
    private long removeUnused(List<Entry> entries, long unusedSince, long abandonedSince, List<Exception> failures) {
        long left = entries.stream().mapToLong(Entry::size).sum();
        entries.sort(Comparator.comparingLong(Entry::lastUsed));
        for (Entry entry : entries) {
            boolean temporary = entry.path().getFileName().toString().endsWith(".tmp");
            boolean expired = entry.lastUsed() < (temporary ? abandonedSince : unusedSince);
            if (!expired && (temporary || left <= maxSizeBytes)) {
                continue;
            }
            try {
                // A job may have used it since it was listed.
                if (removeUnused(entry)) {
                    left -= entry.size();
                }
            } catch (NoSuchFileException e) {
                left -= entry.size();
            } catch (IOException | SecurityException e) {
                failures.add(e);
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

    private static String checkedKey(String key) {
        if (key == null || !key.matches(KEY_PATTERN)) {
            throw new IllegalArgumentException("Extension cache keys must be SHA-256 hex strings");
        }
        return key;
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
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
