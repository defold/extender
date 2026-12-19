package com.defold.extender.process;

import java.io.File;
import java.io.FileFilter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

import org.apache.commons.io.FileUtils;

import com.defold.extender.ExtenderException;
import com.defold.extender.SandboxedPath;

/**
 * File access the server makes in a job directory. Build commands run sandboxed but can write
 * anywhere in the job directory, including links to files the sandbox denies them; the server
 * runs unconfined, so it must neither write through such a link nor read or ship what one
 * points at. Every method takes the job directory first: the operation happens inside it.
 */
public final class JobFiles {

    private JobFiles() {}

    /**
     * Opens {@code file} for writing as a new file. Whatever is at that name (a link, or a hard
     * link to a file elsewhere) is removed first rather than written through, and the directory
     * it is created in must resolve inside {@code jobDir}: any directory below it may have been
     * swapped for a link.
     */
    public static OutputStream newOutputStream(Path jobDir, Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            requireWithin(jobDir, parent);
        }
        Files.deleteIfExists(file);
        return Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
    }

    public static OutputStream newOutputStream(File jobDir, File file) throws IOException {
        return newOutputStream(jobDir.toPath(), file.toPath());
    }

    public static void write(Path jobDir, Path file, byte[] data) throws IOException {
        try (OutputStream os = newOutputStream(jobDir, file)) {
            os.write(data);
        }
    }

    public static void write(File jobDir, File file, byte[] data) throws IOException {
        write(jobDir.toPath(), file.toPath(), data);
    }

    public static void writeString(File jobDir, File file, String content, Charset charset) throws IOException {
        write(jobDir.toPath(), file.toPath(), content.getBytes(charset));
    }

    /**
     * Removes whatever is at the name {@code file}, a link rather than what it points at. The
     * directory it is in must resolve inside {@code jobDir}.
     */
    public static void deleteIfExists(File jobDir, File file) throws IOException {
        requireWithin(jobDir.toPath(), file.toPath().toAbsolutePath().getParent());
        Files.deleteIfExists(file.toPath());
    }

    /** The real path of {@code path}, which must lie inside the real path of {@code jobDir}. */
    public static Path requireWithin(Path jobDir, Path path) throws IOException {
        Path real = path.toRealPath();
        Path realJobDir = jobDir.toRealPath();
        if (!real.startsWith(realJobDir)) {
            throw new IOException(String.format("%s resolves to %s, outside %s", path, real, realJobDir));
        }
        return real;
    }

    public static File requireWithin(File jobDir, File file) throws IOException {
        return requireWithin(jobDir.toPath(), file.toPath()).toFile();
    }

    /**
     * Checks that {@code target}, which may not exist yet, is not reached through a link out of
     * {@code jobDir}: the directories on the way to it were writable by the build.
     */
    private static void requireTargetWithin(File jobDir, File target) throws IOException {
        try {
            SandboxedPath.assertWithin(jobDir, target);
        } catch (ExtenderException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    /**
     * Creates {@code dir} and any missing parents, refusing if any of them - existing or about to
     * be created - is reached through a link out of {@code jobDir}. Plain {@link File#mkdirs()}
     * creates the missing tail of the path through whatever its existing ancestors resolve to,
     * including a link one of them was swapped for.
     */
    public static void createDirectories(File jobDir, File dir) throws IOException {
        requireTargetWithin(jobDir, dir);
        Files.createDirectories(dir.toPath());
    }

    /**
     * Copies a file whose real path must lie inside {@code jobDir}; links inside it are fine
     * (frameworks carry {@code Versions/Current}), links out of it are refused. So are links out
     * of it on the way to {@code target}.
     */
    public static void copyFile(File jobDir, File source, File target) throws IOException {
        copyFile(jobDir, jobDir, source, target);
    }

    /**
     * As {@link #copyFile(File, File, File)}, for a source that lives in {@code sourceRoot}
     * rather than in the job: the source must resolve inside {@code sourceRoot}, the destination
     * inside {@code jobDir}.
     */
    public static void copyFile(File jobDir, File sourceRoot, File source, File target) throws IOException {
        Path real = requireWithin(sourceRoot.toPath(), source.toPath());
        if (!Files.isRegularFile(real)) {
            throw new IOException(source + " is not a regular file");
        }
        requireTargetWithin(jobDir, target);
        Files.createDirectories(target.toPath().toAbsolutePath().getParent());
        Files.copy(real, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    public static void copyFileToDirectory(File jobDir, File source, File directory) throws IOException {
        copyFile(jobDir, source, new File(directory, source.getName()));
    }

    public static void copyFileToDirectory(File jobDir, File sourceRoot, File source, File directory) throws IOException {
        copyFile(jobDir, sourceRoot, source, new File(directory, source.getName()));
    }

    /** {@link FileUtils#copyDirectory(File, File, FileFilter)} refusing every entry that resolves outside {@code jobDir}. */
    public static void copyDirectory(File jobDir, File source, File target, FileFilter filter) throws IOException {
        copyDirectory(jobDir, jobDir, source, target, filter);
    }

    /**
     * As {@link #copyDirectory(File, File, File, FileFilter)}, for a source that lives in
     * {@code sourceRoot} rather than in the job: source entries must resolve inside
     * {@code sourceRoot}, destination entries inside {@code jobDir}.
     */
    public static void copyDirectory(File jobDir, File sourceRoot, File source, File target, FileFilter filter) throws IOException {
        requireWithin(sourceRoot, source);
        requireTargetWithin(jobDir, target);
        Path sourcePath = source.toPath().toAbsolutePath();
        Path targetPath = target.toPath().toAbsolutePath();
        FileFilter confined = pathname -> {
            try {
                requireWithin(sourceRoot, pathname);
                requireTargetWithin(jobDir, targetPath.resolve(sourcePath.relativize(pathname.toPath().toAbsolutePath())).toFile());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return filter == null || filter.accept(pathname);
        };
        try {
            FileUtils.copyDirectory(source, target, confined);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    public static void copyDirectoryToDirectory(File jobDir, File source, File directory) throws IOException {
        copyDirectory(jobDir, source, new File(directory, source.getName()), null);
    }
}
