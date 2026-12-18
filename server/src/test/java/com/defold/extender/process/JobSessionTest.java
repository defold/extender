package com.defold.extender.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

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
        return executor(jobDir, configuration -> {});
    }

    private static ProcessExecutor executor(Path jobDir, Consumer<SandboxConfiguration> image) throws IOException {
        SandboxConfiguration configuration = new SandboxConfiguration();
        configuration.setEnabled(true);
        configuration.setBackend(SandboxConfiguration.Backend.LANDLOCK);
        configuration.setLauncherPath(launcher.toString());
        configuration.setStrict(true);
        configuration.setJobSession(true);
        configuration.setReadOnlyPaths(List.of("/usr", "/lib", "/lib64", "/bin", "/sbin", "/proc", "/etc/ld.so.cache",
                "/etc/passwd"));
        configuration.setReadWritePaths(List.of("/dev/null", "/dev/zero"));
        image.accept(configuration);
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
    public void grantedDirectoryMadeAgainBetweenCommandsIsGrantedAgain(@TempDir Path jobDir, @TempDir Path caches)
            throws Exception {
        Path cache = Files.createDirectory(caches.resolve("cache"));
        Files.writeString(cache.resolve("artifact"), "first");
        Path tools = Files.createDirectory(jobDir.resolve("tools"));
        try (ProcessExecutor pe = executor(jobDir)) {
            pe.setPolicy(SandboxPolicy.toolchain().withReadOnlyPaths(List.of(cache.toString()))
                    .withReadWriteExecPaths(List.of(tools.toString())));
            String makeTool = "printf '#!/bin/sh\\necho tool-ran\\n' > tools/tool && chmod +x tools/tool";
            pe.execute(sh(makeTool + " && ./tools/tool && cat " + cache.resolve("artifact")));
            assertTrue(pe.getOutput().endsWith("first"), pe.getOutput());

            // the rules of the session are for the directories that were there when it started
            pe.execute(sh("rm -rf tools && mkdir tools && " + makeTool));
            Files.delete(cache.resolve("artifact"));
            Files.delete(cache);
            Files.createDirectory(cache);
            Files.writeString(cache.resolve("artifact"), "second");
            pe.execute(sh("./tools/tool && cat " + cache.resolve("artifact")));
            assertTrue(pe.getOutput().contains("tool-ran"), pe.getOutput());
            assertTrue(pe.getOutput().endsWith("second"), pe.getOutput());
        }
    }

    @Test
    public void grantedDirectoryMadeAgainBesideARunningCommandFailsTheNext(@TempDir Path jobDir, @TempDir Path caches)
            throws Exception {
        Path cache = Files.createDirectory(caches.resolve("cache"));
        try (ProcessExecutor pe = executor(jobDir)) {
            pe.setPolicy(SandboxPolicy.toolchain().withReadOnlyPaths(List.of(cache.toString())));
            Thread running = new Thread(() -> {
                try {
                    pe.execute(sh("echo x > started; sleep 5"));
                } catch (Exception e) {
                    // ended with the session
                }
            });
            running.start();
            awaitFile(jobDir.resolve("started"));
            Files.delete(cache);
            Files.createDirectory(cache);
            IOException refused = assertThrows(IOException.class, () -> pe.execute(sh("true")));
            assertTrue(refused.getMessage().contains(cache.toString()), refused.getMessage());
            assertTrue(refused.getMessage().contains("still running"), refused.getMessage());
            running.join(20_000);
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

    /** An image whose sessions keep state in a directory of their own, made by {@code script}. */
    private static Consumer<SandboxConfiguration> imageWithSessionState(Path image, String script) throws IOException {
        Path hooks = Files.writeString(image.resolve("hooks.sh"), script);
        return configuration -> {
            configuration.setImageReadOnlyPaths(List.of(image.toString()));
            configuration.setJobSessionEnv(List.of("TOOL_STATE={session}/state"));
            configuration.setJobSessionSetup("/bin/sh " + hooks + " setup from-image");
            configuration.setJobSessionCleanup("/bin/sh " + hooks + " cleanup");
        };
    }

    @Test
    public void imageSetsUpEachKindOfSessionOnceAndCleansUpWhenTheJobIsOver(@TempDir Path jobDir, @TempDir Path image,
            @TempDir Path extra) throws Exception {
        String script = """
                case $1 in
                setup) mkdir "$TOOL_STATE" && echo "$2" > "$TOOL_STATE/made" ;;
                cleanup) echo "$TOOL_STATE" >> cleaned.txt ;;
                esac
                """;
        Path cleaned = jobDir.resolve("cleaned.txt");
        ProcessExecutor pe = executor(jobDir, imageWithSessionState(image, script));
        try {
            // what the job passes on does not replace the session's own value
            pe.putEnv("TOOL_STATE", extra.toString());
            pe.execute(sh("echo $TOOL_STATE; cat $TOOL_STATE/made"));
            assertTrue(pe.getOutput().endsWith(jobDir.resolve("session/state") + "\nfrom-image\n"), pe.getOutput());
            pe.execute(sh("cat $TOOL_STATE/made"));

            // a session opened again for wider grants keeps the state of the first
            pe.setPolicy(pe.getPolicy().withReadOnlyPaths(List.of(extra.toString())));
            pe.execute(sh("cat $TOOL_STATE/made"));
            assertFalse(Files.exists(jobDir.resolve("session-resolver")));

            pe.execute(sh("echo $TOOL_STATE; cat $TOOL_STATE/made"), SandboxPolicy.dependencyResolver(List.of()));
            assertTrue(pe.getOutput().endsWith(jobDir.resolve("session-resolver/state") + "\nfrom-image\n"), pe.getOutput());
            assertFalse(Files.exists(cleaned));
        } finally {
            pe.close();
        }
        String expected = jobDir.resolve("session/state") + "\n" + jobDir.resolve("session-resolver/state") + "\n";
        assertEquals(expected, Files.readString(cleaned));
        pe.close();
        assertEquals(expected, Files.readString(cleaned));
    }

    @Test
    public void failedSetupFailsTheCommandAndLeavesNothingToCleanUp(@TempDir Path jobDir, @TempDir Path image)
            throws Exception {
        String script = """
                case $1 in
                setup) echo no template >&2; exit 3 ;;
                cleanup) echo "$TOOL_STATE" >> cleaned.txt ;;
                esac
                """;
        try (ProcessExecutor pe = executor(jobDir, imageWithSessionState(image, script))) {
            IOException e = assertThrows(IOException.class, () -> pe.execute(sh("echo ran > ran.txt")));
            assertTrue(e.getMessage().contains("exit code 3") && e.getMessage().contains("no template"), e.getMessage());
            // a command that waited for the same session reports the setup, not its leftovers
            IOException next = assertThrows(IOException.class, () -> pe.execute(sh("echo ran > ran.txt")));
            assertTrue(next.getMessage().contains("no template"), next.getMessage());
        }
        assertFalse(Files.exists(jobDir.resolve("ran.txt")));
        assertFalse(Files.exists(jobDir.resolve("cleaned.txt")));
    }

    @Test
    public void setupIsHeldToTheCommandTimeout(@TempDir Path jobDir, @TempDir Path image) throws Exception {
        try (ProcessExecutor pe = executor(jobDir, imageWithSessionState(image, "sleep 300\n"))) {
            pe.setCommandTimeout(500);
            long start = System.nanoTime();
            IOException e = assertThrows(IOException.class, () -> pe.execute(sh("echo ran > ran.txt")));
            assertTrue(e.getMessage().contains("timed out after 500 ms"), e.getMessage());
            assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 60);
        }
        assertFalse(Files.exists(jobDir.resolve("ran.txt")));
    }

    private static final String DAEMON = "(setsid sh -c 'echo $$ > daemon.pid; exec sleep 300' &); "
            + "while [ ! -s daemon.pid ]; do sleep 0.05; done";

    private static void awaitFile(Path file) throws Exception {
        for (int i = 0; i < 200 && !(Files.exists(file) && Files.size(file) > 0); i++) {
            Thread.sleep(50);
        }
        assertTrue(Files.exists(file), file + " was not written");
    }

    @Test
    public void requestAStoppedSupervisorDoesNotTakeIsTimedOut(@TempDir Path jobDir) throws Exception {
        try (ProcessExecutor pe = executor(jobDir)) {
            pe.setCommandTimeout(2000);
            pe.execute(sh("(sleep 1; kill -STOP $PPID) >/dev/null 2>&1 &"));
            Thread.sleep(2000);
            // more than a pipe holds, so the write of the request waits for the supervisor
            List<String> args = new ArrayList<>(List.of("/bin/true"));
            for (int i = 0; i < 300; i++) {
                args.add("x".repeat(1000));
            }
            assertTimeoutPreemptively(Duration.ofSeconds(30),
                    () -> assertThrows(CommandTimeoutException.class, () -> pe.execute(args)));
        }
    }

    @Test
    public void setupInASessionDeafToSigtermIsTimedOut(@TempDir Path jobDir, @TempDir Path image) throws Exception {
        // says it is ready, then neither reads a request nor ends when told to
        Path deaf = image.resolve("deaf-launcher.sh");
        Files.writeString(deaf, "#!/bin/bash\ntrap '' TERM\n"
                + "printf '\\000\\000\\000\\011R\\000\\000\\000\\000\\000\\000\\000\\010'\n"
                + "while :; do /bin/sleep 0.2; done\n");
        Files.setPosixFilePermissions(deaf, PosixFilePermissions.fromString("rwxr-xr-x"));
        try (ProcessExecutor pe = executor(jobDir, configuration -> {
            configuration.setLauncherPath(deaf.toString());
            configuration.setJobSessionSetup("/bin/true");
        })) {
            pe.setCommandTimeout(1000);
            IOException e = assertTimeoutPreemptively(Duration.ofSeconds(30),
                    () -> assertThrows(IOException.class, () -> pe.execute(sh("true"))));
            assertTrue(e.getMessage().contains("timed out after 1000 ms"), e.getMessage());
        }
    }

    @Test
    public void commandWhoseCallerLeftDoesNotHoldTheOthers(@TempDir Path jobDir) throws Exception {
        try (ProcessExecutor pe = executor(jobDir)) {
            pe.setCommandTimeout(20_000);
            Thread noisy = new Thread(() -> {
                try {
                    pe.execute(sh("while :; do head -c 65536 /dev/zero | tr '\\0' a; sleep 0.005; done"));
                } catch (Exception e) {
                    // interrupted below
                }
            });
            noisy.start();
            Thread.sleep(700);
            AtomicReference<Object> result = new AtomicReference<>();
            Thread quiet = new Thread(() -> {
                try {
                    result.set(pe.execute(sh("sleep 3; echo done > quiet.txt")));
                } catch (Exception e) {
                    result.set(e);
                }
            });
            quiet.start();
            Thread.sleep(300);
            noisy.interrupt();
            noisy.join(10_000);
            assertFalse(noisy.isAlive());
            quiet.join(15_000);
            assertEquals(0, result.get());
        }
    }

    @Test
    public void closeByAnInterruptedCallerLeavesNothingRunningAndCleansUp(@TempDir Path jobDir, @TempDir Path image)
            throws Exception {
        String script = """
                case $1 in
                setup) mkdir "$TOOL_STATE" ;;
                cleanup) sleep 1; echo "$TOOL_STATE" >> cleaned.txt ;;
                esac
                """;
        Path pidFile = jobDir.resolve("daemon.pid");
        ProcessExecutor pe = executor(jobDir, imageWithSessionState(image, script));
        pe.execute(sh("true"), SandboxPolicy.dependencyResolver(List.of()));
        Thread build = new Thread(() -> {
            try {
                pe.execute(sh(DAEMON + "; sleep 300"));
            } catch (Exception e) {
                // interrupted below
            } finally {
                pe.close();
            }
        });
        build.start();
        awaitFile(pidFile);
        assertTrue(alive(pidFile));
        build.interrupt();
        build.join(60_000);
        assertFalse(build.isAlive());
        assertFalse(alive(pidFile));
        assertEquals(jobDir.resolve("session/state") + "\n" + jobDir.resolve("session-resolver/state") + "\n",
                Files.readString(jobDir.resolve("cleaned.txt")));
    }

    @Test
    public void commandThatArrivesWhileTheJobIsClosedIsRefused(@TempDir Path jobDir, @TempDir Path image) throws Exception {
        String script = """
                case $1 in
                setup) echo run >> setups.txt; sleep 2; mkdir "$TOOL_STATE" ;;
                esac
                """;
        ProcessExecutor pe = executor(jobDir, imageWithSessionState(image, script));
        Thread first = new Thread(() -> {
            try {
                pe.execute(sh("echo first"));
            } catch (Exception e) {
                // its session may be closed under it
            }
        });
        AtomicReference<Object> late = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try {
                late.set(pe.execute(sh(DAEMON)));
            } catch (Exception e) {
                late.set(e);
            }
        });
        first.start();
        Thread.sleep(500);
        // close() arrives while the setup holds the session, the command after it
        Thread closer = new Thread(pe::close);
        closer.start();
        Thread.sleep(300);
        waiter.start();
        closer.join(60_000);
        first.join(60_000);
        waiter.join(60_000);
        assertFalse(closer.isAlive() || first.isAlive() || waiter.isAlive());
        assertTrue(late.get() instanceof IOException, String.valueOf(late.get()));
        assertFalse(Files.exists(jobDir.resolve("daemon.pid")));
        assertEquals("run\n", Files.readString(jobDir.resolve("setups.txt")));
    }

    @Test
    public void sessionDirectoryLeftAsALinkIsRefused(@TempDir Path jobDir, @TempDir Path image, @TempDir Path cache)
            throws Exception {
        String script = """
                case $1 in
                setup) mkdir "$TOOL_STATE" ;;
                esac
                """;
        try (ProcessExecutor pe = executor(jobDir, imageWithSessionState(image, script))) {
            // a toolchain command has no grant on the resolvers' cache, the resolver session has
            pe.execute(sh("ln -s " + cache + " session-resolver"));
            IOException e = assertThrows(IOException.class,
                    () -> pe.execute(sh("true"), SandboxPolicy.dependencyResolver(List.of(cache.toString()))));
            assertTrue(e.getMessage().contains("is not a directory"), e.getMessage());
        }
        assertFalse(Files.exists(cache.resolve("state")));
    }
}
