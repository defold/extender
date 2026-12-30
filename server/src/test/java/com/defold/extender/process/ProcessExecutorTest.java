package com.defold.extender.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class ProcessExecutorTest {

    @Test
    public void testExecuteCommandsCallbackFiresOncePerCommand() throws Exception {
        ProcessExecutor processExecutor = new ProcessExecutor();
        List<String> commands = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            commands.add("echo file" + i);
        }
        AtomicInteger completed = new AtomicInteger();
        ProcessExecutor.executeCommands(processExecutor, commands, completed::incrementAndGet);
        assertEquals(16, completed.get());
    }

    @Test
    public void testExecuteCommandsWithoutCallback() throws Exception {
        ProcessExecutor processExecutor = new ProcessExecutor();
        List<String> commands = List.of("echo a", "echo b");
        // the 2-arg overload must still work unchanged
        ProcessExecutor.executeCommands(processExecutor, commands);
    }

    @Test
    public void testFailingCommandStillThrows() {
        ProcessExecutor processExecutor = new ProcessExecutor();
        List<String> commands = List.of("echo ok", "false");
        AtomicInteger completed = new AtomicInteger();
        assertThrows(IOException.class,
                () -> ProcessExecutor.executeCommands(processExecutor, commands, completed::incrementAndGet));
    }

    @Test
    public void toolErrorExitIsReportedAsToolError() {
        ProcessExecutor pe = new ProcessExecutor();
        CommandFailedException e = assertThrows(CommandFailedException.class,
                () -> pe.execute(List.of("sh", "-c", "echo broken; exit 1")));
        assertEquals(1, e.getExitCode());
        assertTrue(e.isToolError());
        assertTrue(e.getMessage().contains("broken"));
    }

    @Test
    public void killedProcessIsNotAToolError() {
        ProcessExecutor pe = new ProcessExecutor();
        CommandFailedException e = assertThrows(CommandFailedException.class,
                () -> pe.execute(List.of("sh", "-c", "kill -9 $$")));
        assertFalse(e.isToolError());
    }

    @Test
    public void missingCommandIsNotAToolError() {
        ProcessExecutor pe = new ProcessExecutor();
        CommandFailedException e = assertThrows(CommandFailedException.class,
                () -> pe.execute(List.of("sh", "-c", "no-such-command-extender")));
        assertEquals(127, e.getExitCode());
        assertFalse(e.isToolError());
    }

    @Test
    public void parallelToolErrorKeepsItsExitCode() {
        ProcessExecutor pe = new ProcessExecutor();
        CommandFailedException e = assertThrows(CommandFailedException.class,
                () -> ProcessExecutor.executeCommands(pe, List.of("echo ok", "false")));
        assertTrue(e.isToolError());
    }

    @Test
    public void failureMessageHoldsOnlyFailingCommandNotWholeLog() throws Exception {
        ProcessExecutor pe = new ProcessExecutor();
        String earlierOutput = "EARLIER-" + "a".repeat(200_000);
        pe.putLog(earlierOutput + "\n");
        pe.execute(List.of("echo", "previous-command-output"));

        IOException e = assertThrows(IOException.class,
                () -> pe.execute(List.of("sh", "-c", "echo compile-error-line; exit 3")));

        String message = e.getMessage();
        assertTrue(message.contains("exit code 3"), message);
        assertTrue(message.contains("sh -c"), message);
        assertTrue(message.contains("compile-error-line"), message);
        assertFalse(message.contains("EARLIER-"), message);
        assertFalse(message.contains("previous-command-output"), message);

        assertTrue(pe.getOutput().contains(earlierOutput));
        assertTrue(pe.getOutput().contains("previous-command-output"));
        assertTrue(pe.getOutput().contains("compile-error-line"));
    }

    @Test
    public void failureMessageIsBoundedForHugeCommandAndOutput() {
        ProcessExecutor pe = new ProcessExecutor();
        String hugeArg = "--lib=" + "b".repeat(100_000);
        IOException e = assertThrows(IOException.class,
                () -> pe.execute(List.of("sh", "-c", "head -c 3000000 /dev/zero | tr '\\0' 'c'; echo; echo LAST-LINE; exit 1", hugeArg)));

        String message = e.getMessage();
        assertTrue(message.length() < 64 * 1024, "message length " + message.length());
        assertTrue(message.contains("LAST-LINE"), "the tail of the command output must be kept");
        assertTrue(pe.getOutput().length() > 3_000_000, "the full log must still be kept");
    }

    @Test
    public void putEnvMapSkipsNullValues() {
        // XCConfigParser puts System.getenv("XCTOOLCHAIN_PATH") into the map it passes here,
        // which is null whenever that variable is not set. ProcessBuilder.environment()
        // does not accept null values, so they have to be dropped rather than propagated.
        ProcessExecutor pe = new ProcessExecutor();
        Map<String, String> env = new HashMap<>();
        env.put("ARCHS", "arm64");
        env.put("TOOLCHAIN_DIR", null);
        pe.putEnv(env);

        assertEquals("arm64", pe.getEnv().get("ARCHS"));
        assertFalse(pe.getEnv().containsKey("TOOLCHAIN_DIR"));
        assertTrue(pe.getOutput().contains("TOOLCHAIN_DIR"));
    }

    @Test
    public void putEnvMapKeepsAllValidValues() {
        ProcessExecutor pe = new ProcessExecutor();
        pe.putEnv(Map.of("CP_HOME_DIR", "/tmp/.cocoapods", "CONFIGURATION", "Release"));

        assertEquals(2, pe.getEnv().size());
        assertEquals("/tmp/.cocoapods", pe.getEnv().get("CP_HOME_DIR"));
        assertEquals("Release", pe.getEnv().get("CONFIGURATION"));
    }

    @Test
    public void testCommandTimeoutKillsProcess() {
        ProcessExecutor pe = new ProcessExecutor();
        pe.setCommandTimeout(1000);
        long start = System.currentTimeMillis();
        IOException e = assertThrows(IOException.class, () -> pe.execute("sleep 30"));
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
        assertEquals(e.getMessage().indexOf("timed out"), e.getMessage().lastIndexOf("timed out"), e.getMessage());
        assertTrue(elapsed < 15_000, "took " + elapsed + " ms");
    }

    @Test
    public void testCommandThatCannotStartIsALaunchFailure() {
        ProcessExecutor pe = new ProcessExecutor();
        assertThrows(ProcessLaunchException.class, () -> pe.execute("/nonexistent/tool --flag"));
        // a command that ran and failed is not
        IOException failed = assertThrows(IOException.class, () -> pe.execute("sh -c 'exit 3'"));
        assertFalse(failed instanceof ProcessLaunchException);
    }

    @Test
    public void testCommandWithinTimeoutSucceeds() throws Exception {
        ProcessExecutor pe = new ProcessExecutor();
        pe.setCommandTimeout(10_000);
        assertEquals(0, pe.execute("echo ok"));
        assertTrue(pe.getOutput().contains("ok"));
    }

    @Test
    public void testTimeoutIsOffWhenSandboxIsDisabled() {
        assertEquals(0, new ProcessExecutor().getCommandTimeout());
        assertEquals(SandboxPolicy.Network.NONE, new ProcessExecutor().getPolicy().network());
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    public void testSandboxedCommandRunsThroughLauncher(@TempDir Path dir) throws Exception {
        Path launcher = FakeSandboxLauncher.write(dir);
        Path jobDir = java.nio.file.Files.createDirectory(dir.resolve("job"));
        ProcessExecutor pe = new ProcessExecutor(new ProcessSandbox(FakeSandboxLauncher.configuration(launcher)));
        pe.setCwd(jobDir.toFile());

        assertEquals(0, pe.execute("echo hi"));

        assertTrue(pe.getOutput().contains("hi"), pe.getOutput());
        // the log shows the command as written, not the launcher line
        assertTrue(pe.getOutput().startsWith("echo hi\n"), pe.getOutput());
        List<String> argv = FakeSandboxLauncher.recordedArgv(dir);
        assertTrue(argv.contains("--net"), argv.toString());
        assertTrue(argv.contains("none"), argv.toString());
        assertTrue(argv.contains("--rw"), argv.toString());
        assertTrue(argv.contains(jobDir.toAbsolutePath().normalize().toString()), argv.toString());
        assertTrue(argv.contains("--strict"), argv.toString());
        assertEquals(List.of("--", "echo", "hi"), argv.subList(argv.indexOf("--"), argv.size()));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    public void testExecuteCommandsAcceptsPolicyOverride(@TempDir Path dir) throws Exception {
        Path launcher = FakeSandboxLauncher.write(dir);
        Path jobDir = java.nio.file.Files.createDirectory(dir.resolve("job"));
        ProcessExecutor pe = new ProcessExecutor(new ProcessSandbox(FakeSandboxLauncher.configuration(launcher)));
        pe.setCwd(jobDir.toFile());

        ProcessExecutor.executeCommands(pe, List.of("echo a"), null, SandboxPolicy.dependencyResolver(List.of()));

        List<String> argv = FakeSandboxLauncher.recordedArgv(dir);
        assertEquals("all", argv.get(argv.indexOf("--net") + 1), argv.toString());
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    public void testSandboxedEnvironmentIsRebuilt(@TempDir Path dir) throws Exception {
        Path launcher = FakeSandboxLauncher.write(dir);
        Path jobDir = java.nio.file.Files.createDirectory(dir.resolve("job"));
        ProcessExecutor pe = new ProcessExecutor(new ProcessSandbox(FakeSandboxLauncher.configuration(launcher)));
        pe.setCwd(jobDir.toFile());
        pe.putEnv("DYNAMO_HOME", "/sdk/from/overlay");

        pe.execute(List.of("sh", "-c", "echo HOME=$HOME DYNAMO_HOME=$DYNAMO_HOME"));

        String home = jobDir.toAbsolutePath().normalize().resolve("home").toString();
        assertTrue(pe.getOutput().contains("HOME=" + home), pe.getOutput());
        assertTrue(pe.getOutput().contains("DYNAMO_HOME=/sdk/from/overlay"), pe.getOutput());
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    public void testSandboxedExecutorFailsClosedWithoutCwd(@TempDir Path dir) throws Exception {
        Path launcher = FakeSandboxLauncher.write(dir);
        ProcessExecutor pe = new ProcessExecutor(new ProcessSandbox(FakeSandboxLauncher.configuration(launcher)));
        assertThrows(IOException.class, () -> pe.execute("echo hi"));
    }

    /**
     * With the sandbox disabled prepare() returns env == null ("inherit as before"), which used to
     * drop the policy's own variables on the floor. They are hardening that does not depend on the
     * sandbox - CocoaPods keeps git away from the keychain with them - so they must still arrive.
     */
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    public void testPolicyEnvReachesTheChildWithTheSandboxDisabled(@TempDir Path jobDir) throws Exception {
        ProcessExecutor pe = new ProcessExecutor(ProcessSandbox.disabled());
        pe.setCwd(jobDir.toFile());

        pe.execute(List.of("sh", "-c", "echo GIT_ASKPASS=$GIT_ASKPASS"),
                SandboxPolicy.toolchain().withEnv(Map.of("GIT_ASKPASS", "/usr/bin/true")));

        assertTrue(pe.getOutput().contains("GIT_ASKPASS=/usr/bin/true"), pe.getOutput());
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    public void testProcessUtilsPassesPolicyThrough(@TempDir Path dir) throws Exception {
        // ProcessUtils creates its own executor from ProcessSandbox.current(), which the tests
        // never install; the policy is still applied to the executor it builds.
        Path jobDir = java.nio.file.Files.createDirectory(dir.resolve("job"));
        String out = ProcessUtils.execCommand(List.of("echo", "utils"), jobDir.toFile(), Map.of(),
                SandboxPolicy.dependencyResolver(List.of()));
        assertTrue(out.contains("utils"), out);
    }

    @Test
    public void exitCodesOfSignalsAreNotToolErrors() {
        for (int code : new int[] {1, 96, 125, 145, 157}) {
            assertTrue(new CommandFailedException(code, "").isToolError(), "exit " + code);
        }
        for (int code : new int[] {-1, 126, 127, 128, 134, 137, 139, 143, 152, 153, 159, 254, 255}) {
            assertFalse(new CommandFailedException(code, "").isToolError(), "exit " + code);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void parallelServerFaultWinsOverToolError(boolean toolErrorFirst) {
        List<String> commands = toolErrorFirst
                ? List.of("false", "no-such-command-extender")
                : List.of("no-such-command-extender", "false");
        IOException e = assertThrows(IOException.class,
                () -> ProcessExecutor.executeCommands(new ProcessExecutor(), commands));
        assertFalse(e instanceof CommandFailedException failure && failure.isToolError(), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void parallelTimeoutWinsOverToolError(boolean toolErrorFirst) {
        ProcessExecutor pe = new ProcessExecutor();
        pe.setCommandTimeout(1000);
        List<String> commands = toolErrorFirst ? List.of("false", "sleep 30") : List.of("sleep 30", "false");
        assertThrows(CommandTimeoutException.class, () -> ProcessExecutor.executeCommands(pe, commands));
    }
}
