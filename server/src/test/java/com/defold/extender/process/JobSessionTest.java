package com.defold.extender.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Compiles the Linux launcher and runs real commands through a job session. Needs a C compiler
 * and a kernel with Landlock and seccomp; skipped otherwise.
 */
@EnabledOnOs(OS.LINUX)
public class JobSessionTest {
    private static final Path SOURCE = Path.of("docker/sandbox/extender-sandbox.c").toAbsolutePath();
    private static Path launcher;

    @BeforeAll
    static void compileLauncher(@TempDir Path dir) throws Exception {
        assumeTrue(Files.isRegularFile(SOURCE), "launcher source not found at " + SOURCE);
        Path cc = List.of(Path.of("/usr/bin/cc"), Path.of("/usr/bin/gcc")).stream()
                .filter(Files::isExecutable).findFirst().orElse(null);
        assumeTrue(cc != null, "no C compiler");
        launcher = dir.resolve("extender-sandbox");
        Process compile = new ProcessBuilder(cc.toString(), "-O2", "-Wall", "-Wextra", "-o", launcher.toString(), SOURCE.toString())
                .redirectErrorStream(true).start();
        String out = new String(compile.getInputStream().readAllBytes());
        assertTrue(compile.waitFor(2, TimeUnit.MINUTES) && compile.exitValue() == 0, "cc failed: " + out);
        SandboxLauncherProbe.Result probe = SandboxLauncherProbe.run(launcher);
        assumeTrue(probe.enforceable(), "Landlock or seccomp unavailable: " + probe.description());
        assertTrue(probe.sessions(), probe.description());
    }

    private static ProcessExecutor executor(Path jobDir) throws IOException {
        SandboxConfiguration configuration = new SandboxConfiguration();
        configuration.setEnabled(true);
        configuration.setBackend(SandboxConfiguration.Backend.LANDLOCK);
        configuration.setLauncherPath(launcher.toString());
        configuration.setStrict(true);
        configuration.setJobSession(true);
        configuration.setReadOnlyPaths(List.of("/usr", "/lib", "/lib64", "/bin", "/sbin", "/proc", "/etc/ld.so.cache",
                "/etc/passwd"));
        configuration.setReadWritePaths(List.of("/dev/null", "/dev/zero"));
        ProcessExecutor pe = new ProcessExecutor(new ProcessSandbox(configuration, true, true));
        pe.setCwd(jobDir.toFile());
        pe.enableJobSessions();
        return pe;
    }

    private static List<String> sh(String script) {
        return List.of("/bin/sh", "-c", script);
    }

    private static boolean alive(Path pidFile) throws IOException {
        long pid = Long.parseLong(Files.readString(pidFile).strip());
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    @Test
    public void commandsRunConfinedWithTheirOwnEnvironment(@TempDir Path jobDir, @TempDir Path elsewhere) throws Exception {
        Path secret = Files.writeString(elsewhere.resolve("secret.txt"), "token");
        try (ProcessExecutor pe = executor(jobDir)) {
            pe.putEnv("GREETING", "hi");
            pe.execute(sh("echo $GREETING > out.txt && cat out.txt && echo HOME=$HOME && pwd"));
            assertTrue(pe.getOutput().contains("hi\n"), pe.getOutput());
            assertTrue(pe.getOutput().contains("HOME=" + jobDir.resolve("home")), pe.getOutput());
            assertTrue(pe.getOutput().contains(jobDir + "\n"), pe.getOutput());
            assertTrue(Files.exists(jobDir.resolve("out.txt")));

            IOException denied = assertThrows(IOException.class, () -> pe.execute(sh("cat " + secret)));
            assertTrue(denied.getMessage().contains("exit code 1"), denied.getMessage());
            assertTrue(denied.getMessage().contains("Permission denied"), denied.getMessage());
        }
    }

    @Test
    public void whatACommandLeavesRunningServesTheNextAndDiesWithTheSession(@TempDir Path jobDir) throws Exception {
        Path pidFile = jobDir.resolve("daemon.pid");
        ProcessExecutor pe = executor(jobDir);
        try {
            // the daemon keeps the command's stdout, as a wineserver does: the command is over
            // when its own process exits all the same
            pe.execute(sh("(setsid sh -c 'echo $$ > daemon.pid; exec sleep 300' &); "
                    + "while [ ! -s daemon.pid ]; do sleep 0.05; done"));
            assertTrue(alive(pidFile));
            // signalling it needs both to be in one Landlock domain (ABI 6+)
            pe.execute(sh("kill -0 $(cat daemon.pid) && echo reachable"));
            assertTrue(pe.getOutput().contains("reachable"), pe.getOutput());
        } finally {
            pe.close();
        }
        assertFalse(alive(pidFile));
    }

    @Test
    public void parallelCommandsKeepTheirOutputApart(@TempDir Path jobDir) throws Exception {
        try (ProcessExecutor pe = executor(jobDir)) {
            List<String> commands = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                commands.add("/bin/sh -c 'echo begin-" + i + "; sleep 0.1; echo end-" + i + " > f" + i + ".txt'");
            }
            ProcessExecutor.executeCommands(pe, commands);
            for (int i = 0; i < 64; i++) {
                assertTrue(pe.getOutput().contains("begin-" + i + "\n"), "output of command " + i);
                assertEquals("end-" + i + "\n", Files.readString(jobDir.resolve("f" + i + ".txt")));
            }
        }
    }

    @Test
    public void failureCarriesTheCommandsOwnOutputAndExitCode(@TempDir Path jobDir) throws Exception {
        try (ProcessExecutor pe = executor(jobDir)) {
            IOException failure = assertThrows(IOException.class, () -> pe.execute(sh("echo broken >&2; exit 3")));
            assertTrue(failure.getMessage().contains("exit code 3"), failure.getMessage());
            assertTrue(failure.getMessage().contains("broken"), failure.getMessage());
            ProcessLaunchException missing = assertThrows(ProcessLaunchException.class, () -> pe.execute(List.of()));
            assertTrue(missing.getMessage().contains("empty command"), missing.getMessage());
            IOException noSuchTool = assertThrows(IOException.class, () -> pe.execute(List.of("no-such-tool")));
            assertTrue(noSuchTool.getMessage().contains("exit code 127"), noSuchTool.getMessage());
        }
    }

    @Test
    public void largeOutputArrivesWhole(@TempDir Path jobDir) throws Exception {
        try (ProcessExecutor pe = executor(jobDir)) {
            pe.execute(sh("head -c 3000000 /dev/zero | tr '\\0' a; echo; echo done"));
            assertTrue(pe.getOutput().length() > 3_000_000, "got " + pe.getOutput().length());
            assertTrue(pe.getOutput().endsWith("\ndone\n"));
        }
    }

    @Test
    public void timedOutCommandIsKilledAndTheSessionGoesOn(@TempDir Path jobDir) throws Exception {
        try (ProcessExecutor pe = executor(jobDir)) {
            pe.setCommandTimeout(500);
            long start = System.nanoTime();
            assertThrows(CommandTimeoutException.class, () -> pe.execute(sh("sleep 60")));
            assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 30);
            pe.setCommandTimeout(60_000);
            pe.execute(sh("echo still-here"));
            assertTrue(pe.getOutput().contains("still-here"), pe.getOutput());
        }
    }

    @Test
    public void widenedPolicyStartsAFreshSession(@TempDir Path jobDir, @TempDir Path extra) throws Exception {
        Files.writeString(extra.resolve("lib.txt"), "library");
        Path pidFile = jobDir.resolve("daemon.pid");
        try (ProcessExecutor pe = executor(jobDir)) {
            pe.execute(sh("(setsid sh -c 'echo $$ > daemon.pid; exec sleep 300' &); "
                    + "while [ ! -s daemon.pid ]; do sleep 0.05; done"));
            assertThrows(IOException.class, () -> pe.execute(sh("cat " + extra.resolve("lib.txt"))));
            assertTrue(alive(pidFile));

            pe.setPolicy(pe.getPolicy().withReadOnlyPaths(List.of(extra.toString())));
            pe.execute(sh("cat " + extra.resolve("lib.txt")));
            assertTrue(pe.getOutput().endsWith("library"), pe.getOutput());
            // the grants of a sandbox cannot grow, so the first session had to end
            assertFalse(alive(pidFile));
        }
    }

    @Test
    public void sessionKilledByTheBuildFailsTheCommandAndIsReplaced(@TempDir Path jobDir) throws Exception {
        try (ProcessExecutor pe = executor(jobDir)) {
            IOException failure = assertThrows(IOException.class, () -> pe.execute(sh("kill -9 $PPID; sleep 30")));
            assertTrue(failure.getMessage().contains("Sandbox session ended"), failure.getMessage());
            pe.execute(sh("echo recovered"));
            assertTrue(pe.getOutput().contains("recovered"), pe.getOutput());
        }
    }

    @Test
    public void supervisorStoppedByTheBuildDoesNotHoldTheTimeout(@TempDir Path jobDir) throws Exception {
        try (ProcessExecutor pe = executor(jobDir)) {
            pe.setCommandTimeout(500);
            long start = System.nanoTime();
            // a stopped supervisor reads neither the kill request nor the end of its input
            assertThrows(CommandTimeoutException.class, () -> pe.execute(sh("kill -STOP $PPID; sleep 60")));
            assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 30);
            pe.setCommandTimeout(60_000);
            pe.execute(sh("echo recovered"));
            assertTrue(pe.getOutput().contains("recovered"), pe.getOutput());
        }
    }

    @Test
    public void resolversShareASessionOfTheirOwn(@TempDir Path jobDir) throws Exception {
        SandboxPolicy resolver = SandboxPolicy.dependencyResolver(List.of());
        String daemon = "(setsid sh -c 'echo $$ > %s; exec sleep 300' &); while [ ! -s %s ]; do sleep 0.05; done";
        ProcessExecutor pe = executor(jobDir);
        try {
            pe.execute(sh(String.format(daemon, "resolver.pid", "resolver.pid")), resolver);
            pe.execute(sh("kill -0 $(cat resolver.pid) && echo resolver-reachable"), resolver);
            assertTrue(pe.getOutput().contains("resolver-reachable"), pe.getOutput());

            pe.execute(sh(String.format(daemon, "toolchain.pid", "toolchain.pid")));
            assertTrue(alive(jobDir.resolve("resolver.pid")));
            assertTrue(alive(jobDir.resolve("toolchain.pid")));
        } finally {
            pe.close();
        }
        assertFalse(alive(jobDir.resolve("resolver.pid")));
        assertFalse(alive(jobDir.resolve("toolchain.pid")));
    }
}
