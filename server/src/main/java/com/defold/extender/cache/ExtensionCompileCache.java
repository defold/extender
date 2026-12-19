package com.defold.extender.cache;

import com.defold.extender.ExtenderException;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import org.apache.commons.compress.archivers.ar.ArArchiveEntry;
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class ExtensionCompileCache {
    private static final Logger LOGGER = LoggerFactory.getLogger(ExtensionCompileCache.class);
    private static final String KEY_PATTERN = "[0-9a-f]{64}";
    private static final String META_PATTERN = KEY_PATTERN + " \\d{1,18}";
    // The "/" member of the GNU format is read as an empty name.
    private static final Set<String> SYMBOL_TABLES = Set.of("", "__.SYMDEF", "__.SYMDEF SORTED");

    private final Path directory;
    private final String toolchainId;
    private final long maxSizeBytes;
    private final long probeTimeoutMillis;
    private final Environment environment;
    private final Object storageLock = new Object();
    private final ConcurrentHashMap<String, BuildLock> builds = new ConcurrentHashMap<>();

    public ExtensionCompileCache(
            @Value("${extender.extension-cache.directory:}") String directory,
            @Value("${extender.extension-cache.toolchain-id:}") String toolchainId,
            @Value("${extender.extension-cache.max-size-bytes:5368709120}") long maxSizeBytes,
            @Value("${extender.extension-cache.probe-timeout-millis:1000}") long probeTimeoutMillis,
            Environment environment) {
        this.directory = directory.isBlank() ? null : Path.of(directory).toAbsolutePath().normalize().resolve("native-archives-v1");
        this.toolchainId = toolchainId;
        this.maxSizeBytes = maxSizeBytes;
        this.probeTimeoutMillis = probeTimeoutMillis;
        this.environment = environment;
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
        synchronized (storageLock) {
            try {
                String key = lookupKey;
                if (!Files.isRegularFile(artifact(family, key), LinkOption.NOFOLLOW_LINKS)) {
                    key = Files.readString(alias(family, lookupKey), StandardCharsets.US_ASCII);
                    if (!key.matches(KEY_PATTERN)) {
                        return OptionalLong.empty();
                    }
                }
                Path artifact = artifact(family, key);
                Meta meta = readMeta(family, key);
                if (!meta.checksum().equals(copy(artifact, output, meta.checksum()))) {
                    LOGGER.warn("Removing the damaged extension cache entry {}", artifact);
                    Files.deleteIfExists(artifact);
                    Files.deleteIfExists(meta(family, key));
                    return OptionalLong.empty();
                }
                try {
                    Files.setLastModifiedTime(artifact, FileTime.fromMillis(System.currentTimeMillis()));
                } catch (IOException | SecurityException e) {
                    LOGGER.warn("Could not update extension cache access time {}", artifact, e);
                }
                return OptionalLong.of(meta.compileMillis());
            } catch (NoSuchFileException e) {
                return OptionalLong.empty();
            } catch (IOException | SecurityException e) {
                LOGGER.warn("Could not restore extension cache {}, continuing with compilation", family, e);
                return OptionalLong.empty();
            }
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
                synchronized (storageLock) {
                    publishAlias(family, directKey, artifactKey);
                    trimAfterWrite(family);
                }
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
        synchronized (storageLock) {
            try {
                if (!Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS) || Files.size(output) > maxSizeBytes) {
                    return false;
                }
                String checksum = copy(output, artifact(family, artifactKey), null);
                publish(meta(family, artifactKey), checksum + " " + compileMillis);
                publishAlias(family, directKey, artifactKey);
                trimAfterWrite(family);
                return true;
            } catch (IOException | UncheckedIOException | SecurityException e) {
                LOGGER.warn("Could not store extension cache {}", family, e);
                return false;
            }
        }
    }

    private Meta readMeta(String family, String key) throws IOException {
        String content = Files.readString(meta(family, key), StandardCharsets.US_ASCII);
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
        }
    }

    private void trimAfterWrite(String family) {
        try {
            trim();
        } catch (IOException | UncheckedIOException | SecurityException e) {
            LOGGER.warn("Could not trim extension cache {}", family, e);
        }
    }

    // Only cold stores scan the namespace. Hits copy an archive and update its LRU timestamp.
    private void trim() throws IOException {
        List<Path> entries;
        try (Stream<Path> files = Files.walk(directory)) {
            entries = files.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> path.getFileName().toString().matches(KEY_PATTERN + "\\.(a|ref|meta)"))
                    .toList();
        }
        long size = 0;
        List<Path> archives = new ArrayList<>();
        for (Path entry : entries) {
            size += Files.size(entry);
            if (entry.getFileName().toString().endsWith(".a")) {
                archives.add(entry);
            }
        }
        archives.sort(Comparator.comparingLong(path -> path.toFile().lastModified()));
        for (Path archive : archives) {
            if (size <= maxSizeBytes) {
                break;
            }
            size -= Files.size(archive);
            Files.delete(archive);
            String key = archive.getFileName().toString().replace(".a", "");
            Path meta = archive.resolveSibling(key + ".meta");
            if (Files.exists(meta)) {
                size -= Files.size(meta);
                Files.delete(meta);
            }
            for (Path entry : entries) {
                if (entry.getParent().equals(archive.getParent()) && entry.getFileName().toString().endsWith(".ref")
                        && Files.exists(entry) && Files.readString(entry, StandardCharsets.US_ASCII).equals(key)) {
                    size -= Files.size(entry);
                    Files.delete(entry);
                }
            }
        }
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
