package com.defold.extender.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class WinePrefixTest {
    @TempDir
    Path dir;
    private Path template;

    @BeforeEach
    void createTemplate() throws IOException {
        template = dir.resolve("image-prefix");
        Files.createDirectories(template.resolve("drive_c/windows/system32"));
        Files.createDirectories(template.resolve("drive_c/Program Files/Common Files"));
        Files.createDirectories(template.resolve("drive_c/users/extender/Temp"));
        Files.createDirectories(template.resolve("dosdevices"));
        Files.writeString(template.resolve("drive_c/windows/system32/kernel32.dll"), "MZ");
        Files.writeString(template.resolve("drive_c/users/extender/Temp/leftover.tmp"), "tmp");
        Files.writeString(template.resolve("system.reg"), "WINE REGISTRY Version 2");
        Files.writeString(template.resolve(".update-timestamp"), "1700000000");
        Files.createSymbolicLink(template.resolve("dosdevices/c:"), Path.of("../drive_c"));
        Files.createSymbolicLink(template.resolve("dosdevices/z:"), Path.of("/"));
    }

    @Test
    public void registryAndProfileAreCopiedAndTheRestOfDriveCIsLinked() throws IOException {
        Path prefix = dir.resolve("job/wineprefix");
        Files.createDirectories(prefix.getParent());
        WinePrefix.provision(template, prefix, false);

        Files.writeString(prefix.resolve("system.reg"), "changed by the job");
        assertEquals("WINE REGISTRY Version 2", Files.readString(template.resolve("system.reg")));
        assertEquals("1700000000", Files.readString(prefix.resolve(".update-timestamp")));

        assertEquals(Path.of("../drive_c"), Files.readSymbolicLink(prefix.resolve("dosdevices/c:")));
        assertEquals(Path.of("/"), Files.readSymbolicLink(prefix.resolve("dosdevices/z:")));

        assertTrue(Files.isDirectory(prefix.resolve("drive_c"), LinkOption.NOFOLLOW_LINKS));
        assertEquals(template.resolve("drive_c/windows").toAbsolutePath(),
                Files.readSymbolicLink(prefix.resolve("drive_c/windows")));
        assertTrue(Files.isSymbolicLink(prefix.resolve("drive_c/Program Files")));
        assertEquals("MZ", Files.readString(prefix.resolve("dosdevices/c:/windows/system32/kernel32.dll")));

        Path temp = prefix.resolve("drive_c/users/extender/Temp");
        assertTrue(Files.isDirectory(prefix.resolve("drive_c/users"), LinkOption.NOFOLLOW_LINKS));
        Files.writeString(temp.resolve("job.tmp"), "job");
        assertFalse(Files.exists(template.resolve("drive_c/users/extender/Temp/job.tmp")));
    }

    @Test
    public void copyModeLeavesNothingPointingAtTheImage() throws IOException {
        Path prefix = dir.resolve("wineprefix");
        WinePrefix.provision(template, prefix, true);

        assertTrue(Files.isDirectory(prefix.resolve("drive_c/windows"), LinkOption.NOFOLLOW_LINKS));
        Files.writeString(prefix.resolve("drive_c/windows/system32/kernel32.dll"), "patched");
        assertEquals("MZ", Files.readString(template.resolve("drive_c/windows/system32/kernel32.dll")));
        assertEquals(Path.of("../drive_c"), Files.readSymbolicLink(prefix.resolve("dosdevices/c:")));
    }

    @Test
    public void serverDirectoryIsRemovedWithoutFollowingLinks() throws IOException {
        Path parent = Files.createDirectories(dir.resolve("wine-2222"));
        Path server = Files.createDirectories(parent.resolve("server-10-abc"));
        Files.writeString(server.resolve("lock"), "");
        Path victim = Files.writeString(dir.resolve("victim.txt"), "keep");
        Files.createSymbolicLink(server.resolve("socket"), victim);

        WinePrefix.removeServerDirectory(parent, "server-10-abc");
        assertFalse(Files.exists(server, LinkOption.NOFOLLOW_LINKS));
        assertEquals("keep", Files.readString(victim));

        // another job swapped the directory for a link: its target is left alone
        Path elsewhere = Files.createDirectories(dir.resolve("elsewhere"));
        Files.writeString(elsewhere.resolve("data"), "keep");
        Files.createSymbolicLink(parent.resolve("server-10-def"), elsewhere);
        try {
            WinePrefix.removeServerDirectory(parent, "server-10-def");
        } catch (IOException e) {
            // refusing is as good as skipping
        }
        assertEquals("keep", Files.readString(elsewhere.resolve("data")));

        WinePrefix.removeServerDirectory(parent, "server-10-missing");
        WinePrefix.removeServerDirectory(dir.resolve("no-such-parent"), "server-10-abc");
    }

    @Test
    public void whateverABuildLeftAtThePrefixNameIsNotWrittenThrough() throws IOException {
        Path outside = Files.createDirectories(dir.resolve("outside"));
        Path prefix = dir.resolve("wineprefix");
        Files.createSymbolicLink(prefix, outside);

        assertThrows(FileAlreadyExistsException.class, () -> WinePrefix.provision(template, prefix, false));
        try (var entries = Files.list(outside)) {
            assertEquals(0, entries.count());
        }
    }
}
