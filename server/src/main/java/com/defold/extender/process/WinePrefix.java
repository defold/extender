package com.defold.extender.process;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * A job's own wine prefix, made from the one the image was built with. Wine runs one wineserver
 * per prefix and that server opens files for its clients, so jobs sharing a prefix would share
 * a server confined to whichever job started it.
 *
 * The registry and the user profile are copied, since wine writes both; the rest of
 * {@code drive_c} (the Windows directory, a few hundred megabytes of DLLs) is linked to the
 * image's prefix, which the job can only read.
 */
final class WinePrefix {
    /**
     * Names of the prefixes in the job directory. Toolchain commands and dependency resolvers
     * run in sessions of their own, so each kind has its prefix, and with it its wineserver.
     */
    static final String TOOLCHAIN = "wineprefix";
    static final String RESOLVER = "wineprefix-resolver";

    static String directory(SandboxPolicy policy) {
        return policy.isResolver() ? RESOLVER : TOOLCHAIN;
    }
    private static final String DRIVE_C = "drive_c";
    private static final String USERS = "users";

    private WinePrefix() {}

    /**
     * @param target must not exist: it is created here, so nothing a build left at that name is
     *               written through
     * @param copy   copy all of {@code drive_c} instead of linking it
     */
    static void provision(Path template, Path target, boolean copy) throws IOException {
        Files.createDirectory(target);
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(template)) {
            for (Path entry : entries) {
                Path copied = target.resolve(entry.getFileName().toString());
                if (!copy && entry.getFileName().toString().equals(DRIVE_C)
                        && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    linkDriveC(entry, copied);
                } else {
                    copyTree(entry, copied);
                }
            }
        }
    }

    private static void linkDriveC(Path source, Path target) throws IOException {
        Files.createDirectory(target);
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(source)) {
            for (Path entry : entries) {
                Path linked = target.resolve(entry.getFileName().toString());
                if (entry.getFileName().toString().equals(USERS)) {
                    copyTree(entry, linked);
                } else {
                    Files.createSymbolicLink(linked, entry.toAbsolutePath());
                }
            }
        }
    }

    /**
     * Removes the directory the prefix's wineserver kept its socket and lock in,
     * {@code /tmp/.wine-<uid>/server-<dev>-<inode of the prefix>}: the server is killed with the
     * job's session, so it never removes them itself, and there is one per job. Every job can
     * write in {@code /tmp/.wine-<uid>}, so nothing here follows a link.
     */
    static void removeServerDirectory(Path prefix) throws IOException {
        if (!Files.isDirectory(prefix, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Path parent = Path.of("/tmp/.wine-" + Files.getAttribute(prefix, "unix:uid", LinkOption.NOFOLLOW_LINKS));
        String name = String.format("server-%x-%x", (Long) Files.getAttribute(prefix, "unix:dev", LinkOption.NOFOLLOW_LINKS),
                (Long) Files.getAttribute(prefix, "unix:ino", LinkOption.NOFOLLOW_LINKS));
        removeServerDirectory(parent, name);
    }

    static void removeServerDirectory(Path parent, String name) throws IOException {
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(parent)) {
            if (!(entries instanceof SecureDirectoryStream<Path> secure)) {
                return;
            }
            Path relative = Path.of(name);
            try (SecureDirectoryStream<Path> server = secure.newDirectoryStream(relative, LinkOption.NOFOLLOW_LINKS)) {
                for (Path entry : server) {
                    server.deleteFile(entry.getFileName());
                }
            } catch (NoSuchFileException | NotDirectoryException e) {
                return;
            }
            secure.deleteDirectory(relative);
        }
    }

    /** Copies files and directories and recreates links as they are (dosdevices/z: is one to /). */
    private static void copyTree(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectory(target.resolve(source.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path copied = target.resolve(source.relativize(file).toString());
                if (attrs.isSymbolicLink()) {
                    Files.createSymbolicLink(copied, Files.readSymbolicLink(file));
                } else if (attrs.isRegularFile()) {
                    Files.copy(file, copied, LinkOption.NOFOLLOW_LINKS);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
