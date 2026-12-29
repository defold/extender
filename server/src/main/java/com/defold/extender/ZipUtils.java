package com.defold.extender;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.ArrayList;
import java.util.Set;
import java.util.HashSet;

import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

// For reading and preserving attributes
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import com.defold.extender.process.JobFiles;

public class ZipUtils {
    private static int bufferSize = 128 * 1024;

    /** The archive holds an entry that would end up outside the target directory, or a symlink. */
    public static class UnsafeEntryException extends IOException {
        UnsafeEntryException(String message, Exception cause) {
            super(message, cause);
        }
    }

    public static void unzip(InputStream inputStream, Path targetDirectory) throws IOException {
        try (ZipArchiveInputStream zipInputStream = new ZipArchiveInputStream(inputStream)) {
            ZipArchiveEntry zipEntry = zipInputStream.getNextEntry();

            while (zipEntry != null) {
                if (zipEntry.isUnixSymlink()) {
                    throw new UnsafeEntryException("Zip entry is a symlink (rejected): " + zipEntry.getName(), null);
                }

                File entryTargetFile;
                try {
                    entryTargetFile = SandboxedPath.resolve(targetDirectory.toFile(), zipEntry.getName());
                } catch (BuildFailedException e) {
                    throw new UnsafeEntryException("Unsafe zip entry: " + e.getMessage(), e);
                } catch (ExtenderException e) {
                    throw new IOException("Failed to unpack zip entry: " + e.getMessage(), e);
                }

                if (zipEntry.isDirectory()) {
                    Files.createDirectories(entryTargetFile.toPath());
                } else {
                    File parentDir = entryTargetFile.getParentFile();
                    if (!parentDir.exists()) {
                        Files.createDirectories(parentDir.toPath());
                    }
                    extractFile(zipInputStream, entryTargetFile);

                    Set<PosixFilePermission> s = new HashSet<>();
                    s.add(PosixFilePermission.OTHERS_READ);
                    s.add(PosixFilePermission.GROUP_READ);
                    s.add(PosixFilePermission.OWNER_READ);

                    // Poor man's version of making sure the stuff in the bin folder is executable
                    if (entryTargetFile.getAbsolutePath().contains("/bin/")) {
                        s.add(PosixFilePermission.GROUP_EXECUTE);
                        s.add(PosixFilePermission.OWNER_EXECUTE);
                    }

                    Files.setPosixFilePermissions(entryTargetFile.toPath(), s);
                }

                zipEntry = zipInputStream.getNextEntry();
            }
        }
    }

    private static void getFilesFromFolder(File file, List<File> output) {
        if (file.isFile()) {
            output.add(file);
        }

        if (file.isDirectory()) {
            File[] listOfFiles = file.listFiles();
            for (File child: listOfFiles) {
                getFilesFromFolder(child, output);
            }
        }
    }

    /**
     * @param baseFolder entries are named relative to it and, when set, every file must resolve
     *                   inside it: build commands may have left links to files they cannot read
     */
    public static void zip(OutputStream outputStream, File baseFolder, List<File> filesToZip) throws IOException {
        try (ZipOutputStream zipOutputStream = new ZipOutputStream(outputStream)) {
            for (File file : filesToZip) {
                Path source = file.toPath();
                if (baseFolder != null) {
                    source = JobFiles.requireWithin(baseFolder.toPath(), source);
                    String relative = baseFolder.toURI().relativize(file.toURI()).getPath();
                    zipOutputStream.putNextEntry(new ZipEntry(relative));
                }
                else {
                    zipOutputStream.putNextEntry(new ZipEntry(file.getName()));
                }
                Files.copy(source, zipOutputStream);
                zipOutputStream.closeEntry();
            }

            zipOutputStream.finish();
        }
    }

    public static File zip(List<File> filesToZip, final File baseFolder, final String zipFilename) throws IOException {
        File zipFile = new File(zipFilename);

        List<File> allFiles = new ArrayList<>();

        for (File file : filesToZip) {
            getFilesFromFolder(file, allFiles);
        }

        // the result lands in the job directory itself, which builds cannot replace
        try (OutputStream fileOutputStream = JobFiles.newOutputStream(zipFile.getAbsoluteFile().getParentFile(), zipFile)) {
            ZipUtils.zip(fileOutputStream, baseFolder, allFiles);
        }

        return zipFile;
    }

    private static void extractFile(ZipArchiveInputStream zipIn, File file) throws IOException {
        try (BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(file))) {
            byte[] bytesIn = new byte[ZipUtils.bufferSize];
            int read = 0;
            while ((read = zipIn.read(bytesIn)) != -1) {
                bos.write(bytesIn, 0, read);
            }
        }
    }

    public static List<String> getEntries(String path) throws IOException {
        List<String> entries = new ArrayList<String>();
        try (ZipInputStream zipInputStream = new ZipInputStream(new FileInputStream(path))) {
            for (ZipEntry entry = zipInputStream.getNextEntry(); entry != null; entry = zipInputStream.getNextEntry()) {
                entries.add(entry.getName());
            }
        }
        return entries;
    }
}
