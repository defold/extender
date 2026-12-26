package com.defold.extender.cache;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

public class LocalDiskDataCache implements DataCache {

    private final File baseDirectory;

    public LocalDiskDataCache(final Path baseDirectory) {
        this.baseDirectory = baseDirectory.toFile();
    }

    public LocalDiskDataCache(final String baseDirectory) throws IOException {
        this.baseDirectory = StringUtils.isNotBlank(baseDirectory)
                ? new File(pruneLastSlashInDirectory(baseDirectory))
                : createTemporaryDirectory();
    }

    @Override
    public InputStream get(final String key) {
        final String path = getDestinationPath(key);
        try {
            return new FileInputStream(path);
        } catch(FileNotFoundException e) {
            return null;
        }
    }

    @Override
    public boolean exists(String key) {
        return Files.exists(Paths.get(getDestinationPath(key)));
    }

    @Override
    public void touch(String key) {
        // Cache object expiry not implemented for local cache
    }

    @Override
    public void put(final String key, final File file) throws IOException {
        final Path destination = createDestinationPath(key).toPath();

        // Other builds may be reading the object, so it's never replaced in place
        final Path temporary = Files.createTempFile(destination.getParent(), key, ".tmp");
        try {
            Files.copy(file.toPath(), temporary, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private String pruneLastSlashInDirectory(final String directory) {
        return Strings.CS.removeEnd(directory, "/");
    }

    private File createTemporaryDirectory() throws IOException {
        File temporaryDirectory = Files.createTempDirectory("upload").toFile();
        temporaryDirectory.deleteOnExit();
        return temporaryDirectory;
    }

    private String getDestinationPath(final String key) {
        final String subDirectory = key.substring(0,2);
        return String.format("%s/%s/%s", baseDirectory, subDirectory, key);
    }

    private File createDestinationPath(final String key) throws IOException {
        final File destination = new File(getDestinationPath(key));
        createParentDirectory(destination);
        return destination;
    }

    private void createParentDirectory(File destination) throws IOException {
        Files.createDirectories(destination.getParentFile().toPath());
    }
}
