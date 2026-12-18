package com.defold.extender.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The server's side of a session against a script that writes frames in the launcher's place:
 * a build runs beside the supervisor and can make it say anything.
 */
@DisabledOnOs(OS.WINDOWS)
public class SandboxSessionTest {
    private static final SandboxSession.Limits NO_LIMITS = new SandboxSession.Limits(0, 0, 0, 0);
    private static final String READY = "printf '\\000\\000\\000\\011R\\000\\000\\000\\000\\000\\000\\000\\010'\n";
    private static final String EXIT_0_OF_2 = "printf '\\000\\000\\000\\011X\\000\\000\\000\\002\\000\\000\\000\\000'\n";
    /** More output for command 1 than the session holds for a reader that is not reading. */
    private static final String FLOOD_OF_1 = "for ((i = 0; i < 600; i++)); do printf '\\000\\000\\000\\006O\\000\\000\\000\\001a'; done\n";

    /** A session whose peer sends {@code frames} once the test has started its commands. */
    private static SandboxSession peer(Path dir, String frames) throws IOException {
        Path script = dir.resolve("peer.sh");
        Files.writeString(script, "#!/bin/bash\n" + READY + "/bin/sleep 1\n" + frames + "/bin/sleep 30\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        return SandboxSession.open(List.of(script.toString()), dir.toFile(), Map.of());
    }

    private static SandboxSession.Command start(SandboxSession session, Path dir) throws IOException {
        return session.start(List.of("/bin/true"), dir.toFile(), Map.of(), NO_LIMITS, 0);
    }

    @Test
    public void exitFrameOfTheWrongLengthFailsItsCommand(@TempDir Path dir) throws Exception {
        try (SandboxSession session = peer(dir, "printf '\\000\\000\\000\\010X\\000\\000\\000\\001\\000\\000\\000'\n")) {
            SandboxSession.Command command = start(session, dir);
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
                assertEquals(-1, command.output().read(new byte[16]));
                assertThrows(IOException.class, command::waitFor);
            });
        }
    }

    @Test
    public void commandNobodyReadsDoesNotHoldTheNextOnceAbandoned(@TempDir Path dir) throws Exception {
        try (SandboxSession session = peer(dir, FLOOD_OF_1 + EXIT_0_OF_2)) {
            SandboxSession.Command unread = start(session, dir);
            SandboxSession.Command next = start(session, dir);
            Thread.sleep(3000);
            unread.abandon();
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertEquals(0, next.waitFor()));
        }
    }

    @Test
    public void abortedSessionDoesNotWaitForACommandNobodyReads(@TempDir Path dir) throws Exception {
        try (SandboxSession session = peer(dir, FLOOD_OF_1 + EXIT_0_OF_2)) {
            start(session, dir);
            SandboxSession.Command next = start(session, dir);
            Thread.sleep(3000);
            session.abort();
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThrows(IOException.class, next::waitFor));
        }
    }
}
