package com.defold.extender.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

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

    /** As much output for command 1 as the session holds, then its exit. */
    private static final String FULL_QUEUE_AND_EXIT_0_OF_1 = "for ((i = 0; i < 256; i++)); do printf '\\000\\000\\000\\006O\\000\\000\\000\\001a'; done\n"
            + "printf '\\000\\000\\000\\011X\\000\\000\\000\\001\\000\\000\\000\\000'\n";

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

    /** A session whose peer reads no request and, on SIGTERM, does what {@code onTerm} says. */
    private static SandboxSession deafPeer(Path dir, String onTerm) throws IOException {
        Path script = dir.resolve("deaf-peer.sh");
        Files.writeString(script, "#!/bin/bash\ntrap '" + onTerm + "' TERM\n" + READY + "while :; do /bin/sleep 0.2; done\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        return SandboxSession.open(List.of(script.toString()), dir.toFile(), Map.of());
    }

    /** More than a pipe holds, so the write of the request waits for the peer. */
    private static List<String> longCommandLine() {
        List<String> argv = new ArrayList<>(List.of("/bin/true"));
        for (int i = 0; i < 300; i++) {
            argv.add("x".repeat(1000));
        }
        return argv;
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
    public void commandWhoseOutputIsNotAllQueuedHasNotExited(@TempDir Path dir) throws Exception {
        try (SandboxSession session = peer(dir, FULL_QUEUE_AND_EXIT_0_OF_1)) {
            SandboxSession.Command unread = start(session, dir);
            Thread.sleep(3000);
            // still running for a command that needs another session, and no status without all the output
            assertEquals(1, session.activeCommands());
            assertFalse(unread.isDone());
            session.abort();
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThrows(IOException.class, unread::waitFor));
        }
    }

    @Test
    public void outputThatFilledTheQueueBeforeTheExitIsReadWhole(@TempDir Path dir) throws Exception {
        try (SandboxSession session = peer(dir, FULL_QUEUE_AND_EXIT_0_OF_1)) {
            SandboxSession.Command command = start(session, dir);
            Thread.sleep(3000);
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
                assertEquals(256, command.output().readAllBytes().length);
                assertEquals(0, command.waitFor());
            });
            assertEquals(0, session.activeCommands());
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

    @Test
    public void deadlineOfARequestNotTakenDoesNotHoldTheOtherTimeouts(@TempDir Path dir) throws Exception {
        // a launcher that takes its time to end, as one with many processes to kill does
        try (SandboxSession session = deafPeer(dir, "/bin/sleep 3; exit 0")) {
            Thread caller = new Thread(() -> {
                try {
                    session.start(longCommandLine(), dir.toFile(), Map.of(), NO_LIMITS, 500);
                } catch (IOException e) {
                    // timed out
                }
            });
            caller.start();
            Thread.sleep(1200);
            // every timeout of the server is a task of this one thread
            ProcessExecutor.WATCHDOG.submit(() -> {}).get(1, TimeUnit.SECONDS);
            caller.join(20_000);
            assertFalse(caller.isAlive());
        }
    }

    @Test
    public void peerDeafToSigtermIsKilledAtTheDeadline(@TempDir Path dir) throws Exception {
        try (SandboxSession session = deafPeer(dir, "")) {
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThrows(CommandTimeoutException.class,
                    () -> session.start(longCommandLine(), dir.toFile(), Map.of(), NO_LIMITS, 500)));
        }
    }
}
