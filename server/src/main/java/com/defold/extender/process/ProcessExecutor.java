package com.defold.extender.process;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.defold.extender.ExtenderException;
import com.defold.extender.log.LogTruncator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class ProcessExecutor implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProcessExecutor.class);
    private static final long FORCE_KILL_DELAY_SECONDS = 5;
    private static final long SESSION_CLEANUP_TIMEOUT_SECONDS = 30;
    static final ScheduledThreadPoolExecutor WATCHDOG = newWatchdog();

    /**
     * A cancelled watchdog holds its {@link Process} until its original deadline unless the
     * queue drops it, and there is one per subprocess; {@code Executors.newSingle...} returns a
     * wrapper that hides {@code setRemoveOnCancelPolicy}, so the pool is built directly.
     */
    private static ScheduledThreadPoolExecutor newWatchdog() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "process-watchdog");
            t.setDaemon(true);
            return t;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    static final int MAX_FAILURE_COMMAND_LENGTH = 4 * 1024;
    static final int MAX_FAILURE_OUTPUT_LENGTH = 16 * 1024;

    private final StringBuffer output = new StringBuffer();
    private final Map<String, String> env = new HashMap<>();
    private final ProcessSandbox sandbox;
    private volatile SandboxPolicy policy = SandboxPolicy.toolchain();
    /** Set by {@link #setCommandTimeout}; null = the sandbox's limit for the command's policy. */
    private volatile Long commandTimeoutMillis;
    private File cwd = null;
    private boolean jobSessions = false;
    /** Set by {@link #close()}: a command that arrives later must not open a session nobody ends. */
    private volatile boolean closed = false;
    /** The open session of each kind of command; [0] toolchain, [1] dependency resolvers. */
    private final SessionSlot[] sessionSlots = {new SessionSlot(), new SessionSlot()};

    private static final class SessionSlot {
        SandboxSession session;
        ProcessSandbox.SessionLaunch started;
        /** The image's setup command has run in a session of this kind; once per job. */
        boolean setUp;
        /** Why it failed: the commands that waited for it fail the same way. */
        String setupFailure;
    }
    private boolean DM_DEBUG_COMMANDS = System.getenv("DM_DEBUG_COMMANDS") != null;
    private static AtomicInteger commandCounter = new AtomicInteger(0);

    public ProcessExecutor() {
        this(ProcessSandbox.current());
    }

    public ProcessExecutor(ProcessSandbox sandbox) {
        this.sandbox = sandbox;
    }

    public int execute(String command) throws IOException, InterruptedException {
        return execute(command, null);
    }

    public int execute(String command, SandboxPolicy policy) throws IOException, InterruptedException {
        // To avoid an issue where an extra space was interpreted as an argument
        List<String> args = CommandLineTokenizer.parse(command);
        return execute(args, policy);
    }

    public int execute(List<String> args) throws IOException, InterruptedException {
        return execute(args, null);
    }

    /**
     * Runs one command. The log always shows the command as written; when the sandbox is
     * enabled the process actually started is the launcher wrapping it.
     *
     * @param policy per-call override, or null for this executor's default policy
     */
    public int execute(List<String> args, SandboxPolicy policy) throws IOException, InterruptedException {
        putLog(String.join(" ", args) + "\n");

        int commandId = commandCounter.incrementAndGet();
        long startTime = System.currentTimeMillis();
        SandboxPolicy effectivePolicy = policy != null ? policy : this.policy;
        Long override = this.commandTimeoutMillis;
        long timeout = override != null ? override : sandbox.commandTimeoutMillis(effectivePolicy);
        RunningCommand running = jobSessions
                ? startInSession(args, effectivePolicy, commandId, timeout)
                : startProcess(args, effectivePolicy, commandId);

        AtomicBoolean timedOut = new AtomicBoolean(false);
        ScheduledFuture<?> watchdog = null;
        if (timeout > 0) {
            watchdog = WATCHDOG.schedule(() -> {
                timedOut.set(true);
                running.terminate();
            }, timeout, TimeUnit.MILLISECONDS);
        }

        // the shared output may be appended to concurrently, so this command's output is kept separately
        StringBuilder commandOutput = new StringBuilder();
        long discardedOutputLength = 0;
        int exitValue;
        boolean finished = false;
        try {
            byte[] buf = new byte[16 * 1024];
            InputStream is = running.output();

            int n;
            do {
                n = is.read(buf);
                if (n > 0) {
                    String chunk = new String(buf, 0, n);
                    putLog(chunk);
                    commandOutput.append(chunk);
                    if (commandOutput.length() > 2 * MAX_FAILURE_OUTPUT_LENGTH) {
                        int excess = commandOutput.length() - MAX_FAILURE_OUTPUT_LENGTH;
                        commandOutput.delete(0, excess);
                        discardedOutputLength += excess;
                    }
                }
            }
            while (n > 0);

            try {
                exitValue = running.waitFor();
            } catch (IOException e) {
                if (!timedOut.get()) {
                    throw e;
                }
                // the session had to be ended to stop the command
                exitValue = -1;
            }
            finished = true;
        } finally {
            if (watchdog != null) {
                watchdog.cancel(false);
            }
            if (!finished) {
                running.abandon();
            }
        }

        if (DM_DEBUG_COMMANDS) {
            StringBuffer debugBuffer = new StringBuffer();
            debugBuffer.append(String.format("CMD %d: %s\n", commandId, String.join(" ", args)));
            debugBuffer.append(String.format("\tExit code: %d", exitValue));
            long duration = System.currentTimeMillis() - startTime;
            String unit = "ms";
            double divisor = 1.0;
            if (duration > 750)
            {
                unit = "s";
                divisor = 1000.0;
            }
            double t = duration / divisor;
            debugBuffer.append(String.format("\tCommand took %f %s", t, unit));
            System.out.println(debugBuffer.toString());
        }

        // Only a command that actually failed can have been the one the watchdog killed: one
        // that finished 0 in the same instant the deadline expired succeeded, and reporting it
        // as a timeout would fail the whole job over a race.
        if (timedOut.get() && exitValue != 0) {
            String header = String.format("Command timed out after %d ms: %s\n", timeout,
                LogTruncator.truncate(String.join(" ", args), MAX_FAILURE_COMMAND_LENGTH));
            putLog(header);
            throw new CommandTimeoutException(boundedMessage(header, commandOutput, discardedOutputLength));
        }

        // note: a negative exit value means the process was terminated by a signal,
        // which is a failure just like a positive exit code
        if (exitValue != 0) {
            throw new CommandFailedException(exitValue, failureMessage(args, exitValue, commandOutput, discardedOutputLength));
        }

        return exitValue;
    }

    /** A started command, whether it is a process of its own or one a job session runs. */
    private interface RunningCommand {
        /** stdout and stderr, merged. */
        InputStream output();

        int waitFor() throws IOException, InterruptedException;

        /** Stops a command that overran its timeout. */
        void terminate();

        /** Its caller stopped reading the output before the end. */
        default void abandon() {
        }
    }

    private RunningCommand startProcess(List<String> args, SandboxPolicy effectivePolicy, int commandId) throws IOException {
        ProcessSandbox.Launch launch;
        try {
            launch = sandbox.prepare(args, cwd, env, effectivePolicy);
        } catch (IOException e) {
            throw new ProcessLaunchException("Cannot start " + String.join(" ", args) + ": " + e.getMessage(), e);
        }

        ProcessBuilder pb = new ProcessBuilder(launch.argv());
        if (cwd != null) {
            pb.directory(cwd);
        }
        pb.redirectErrorStream(true);

        Map<String, String> pbEnv = pb.environment();
        if (launch.env() != null) {
            pbEnv.clear();
            pbEnv.putAll(launch.env());
        } else {
            // env == null means "inherit as before", i.e. the sandbox is disabled. The policy's
            // own variables are hardening that does not depend on it (a pod's git must not reach
            // the keychain either way), so they are applied here too - prepare() merges them
            // into the scrubbed environment on the other branch.
            pbEnv.putAll(this.env);
            pbEnv.putAll(effectivePolicy.env());
        }

        debugCommand(commandId, args, launch.env() != null ? launch.argv() : null);
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            throw new ProcessLaunchException("Cannot start " + String.join(" ", args) + ": " + e.getMessage(), e);
        }
        return new RunningCommand() {
            @Override
            public InputStream output() {
                return p.getInputStream();
            }

            @Override
            public int waitFor() throws InterruptedException {
                return p.waitFor();
            }

            @Override
            public void terminate() {
                ProcessExecutor.terminate(p);
            }
        };
    }

    /**
     * Starts the command in the job session of its kind, opening one first when there is none
     * or when the command's sandbox grants differ from those the open one was started with (a
     * policy widened between two build steps).
     */
    private RunningCommand startInSession(List<String> args, SandboxPolicy effectivePolicy, int commandId, long timeout)
            throws IOException {
        SandboxSession.Command command;
        SandboxSession owner;
        try {
            ProcessSandbox.SessionLaunch launch = sandbox.prepareSession(args, cwd, env, effectivePolicy);
            SessionSlot slot = sessionSlots[effectivePolicy.isResolver() ? 1 : 0];
            synchronized (slot) {
                if (closed) {
                    throw new IOException("the job's sandbox sessions are closed");
                }
                String difference = slot.session == null ? null : launch.differsFrom(slot.started);
                if (slot.session != null && !(slot.session.isAlive() && difference == null)) {
                    if (slot.session.isAlive() && slot.session.activeCommands() > 0) {
                        throw new IOException(difference + ", and commands are still running in it");
                    }
                    if (difference != null) {
                        LOGGER.info("Sandbox session of {} is replaced: {}", cwd, difference);
                    }
                    slot.session.close();
                    slot.session = null;
                }
                if (slot.session == null) {
                    if (slot.setupFailure != null) {
                        throw new IOException(slot.setupFailure);
                    }
                    SandboxSession opened = SandboxSession.open(launch.sessionArgv(), cwd, launch.env());
                    if (!slot.setUp) {
                        try {
                            setUpSession(opened, launch, timeout);
                        } catch (IOException e) {
                            opened.close();
                            slot.setupFailure = e.getMessage();
                            throw e;
                        } catch (RuntimeException | Error e) {
                            opened.close();
                            throw e;
                        }
                        slot.setUp = true;
                    }
                    slot.session = opened;
                    slot.started = launch;
                }
                owner = slot.session;
            }
            debugCommand(commandId, args, launch.sessionArgv());
            command = owner.start(args, cwd, launch.env(), launch.limits(), timeout);
        } catch (CommandTimeoutException e) {
            String header = String.format("Command timed out after %d ms: %s\n", timeout,
                LogTruncator.truncate(String.join(" ", args), MAX_FAILURE_COMMAND_LENGTH));
            putLog(header);
            throw new CommandTimeoutException(header + e.getMessage());
        } catch (IOException e) {
            throw new ProcessLaunchException("Cannot start " + String.join(" ", args) + ": " + e.getMessage(), e);
        }
        return new RunningCommand() {
            @Override
            public InputStream output() {
                return command.output();
            }

            @Override
            public int waitFor() throws IOException, InterruptedException {
                return command.waitFor();
            }

            @Override
            public void abandon() {
                command.abandon();
            }

            @Override
            public void terminate() {
                command.kill();
                // the request reaches the command's process group only, and only when the
                // supervisor still answers; if the command is not over soon, the session goes
                WATCHDOG.schedule(() -> {
                    if (!command.isDone()) {
                        owner.abortThenForce();
                    }
                }, FORCE_KILL_DELAY_SECONDS, TimeUnit.SECONDS);
            }
        };
    }

    /**
     * Runs the image's setup command in a session just opened, as a command of the job: same
     * environment, limits and timeout. The commands waiting for the session wait for it too.
     */
    private void setUpSession(SandboxSession session, ProcessSandbox.SessionLaunch launch, long timeout) throws IOException {
        List<String> setup = sandbox.sessionSetup();
        if (setup.isEmpty()) {
            return;
        }
        String description = "the setup of the job's sandbox session (" + String.join(" ", setup) + ")";
        SandboxSession.Command command;
        try {
            command = session.start(setup, cwd, launch.env(), launch.limits(), timeout);
        } catch (CommandTimeoutException e) {
            throw new IOException(description + " timed out after " + timeout + " ms", e);
        }
        AtomicBoolean timedOut = new AtomicBoolean(false);
        ScheduledFuture<?> watchdog = timeout <= 0 ? null : WATCHDOG.schedule(() -> {
            timedOut.set(true);
            session.abortThenForce();
        }, timeout, TimeUnit.MILLISECONDS);
        StringBuilder commandOutput = new StringBuilder();
        int exitValue;
        try {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = command.output().read(buf)) > 0) {
                if (commandOutput.length() < MAX_FAILURE_OUTPUT_LENGTH) {
                    commandOutput.append(new String(buf, 0, n));
                }
            }
            exitValue = command.waitFor();
        } catch (IOException e) {
            if (timedOut.get()) {
                throw new IOException(description + " timed out after " + timeout + " ms", e);
            }
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted during " + description, e);
        } finally {
            if (watchdog != null) {
                watchdog.cancel(false);
            }
        }
        if (exitValue != 0) {
            throw new IOException(description + " failed with exit code " + exitValue + "\n" + commandOutput);
        }
    }

    /**
     * Runs the image's cleanup command for each kind of session the job has set up. The
     * sessions are over, so nothing of the job runs beside it.
     */
    private void cleanUpSessions() {
        // an interrupted caller still cleans up, and the cleanup is still ended when it hangs
        boolean interrupted = Thread.interrupted();
        for (int kind = 0; kind < sessionSlots.length; kind++) {
            SessionSlot slot = sessionSlots[kind];
            synchronized (slot) {
                if (!slot.setUp) {
                    continue;
                }
                slot.setUp = false;
            }
            try {
                ProcessSandbox.Launch launch = sandbox.prepareSessionCleanup(cwd, env, kind == 1);
                if (launch == null) {
                    break;
                }
                ProcessBuilder pb = new ProcessBuilder(launch.argv());
                pb.directory(cwd);
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                pb.environment().clear();
                pb.environment().putAll(launch.env());
                Process p = pb.start();
                p.getOutputStream().close();
                interrupted |= SandboxSession.uninterruptibly(SESSION_CLEANUP_TIMEOUT_SECONDS,
                        nanos -> p.waitFor(nanos, TimeUnit.NANOSECONDS));
                if (p.isAlive()) {
                    terminate(p);
                    LOGGER.warn("Sandbox session cleanup of {} did not finish in {} s", cwd, SESSION_CLEANUP_TIMEOUT_SECONDS);
                } else if (p.exitValue() != 0) {
                    LOGGER.warn("Sandbox session cleanup of {} failed with exit code {}", cwd, p.exitValue());
                }
            } catch (IOException | RuntimeException e) {
                LOGGER.warn("Sandbox session cleanup of {} failed: {}", cwd, e.toString());
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void debugCommand(int commandId, List<String> args, List<String> sandboxed) {
        if (!DM_DEBUG_COMMANDS) {
            return;
        }
        StringBuffer debugBuffer = new StringBuffer();
        debugBuffer.append(String.format("CMD %d: %s\n", commandId, String.join(" ", args)));
        if (sandboxed != null) {
            debugBuffer.append(String.format("\tSandboxed: %s\n", String.join(" ", sandboxed)));
        }
        debugBuffer.append(String.format("\tWorking dir: %s\n", this.cwd == null ? "(null)" : this.cwd.toString()));
        debugBuffer.append("\tEnvironment:\n");
        for (Map.Entry<String, String> envEntry : this.env.entrySet()) {
            debugBuffer.append(String.format("\t%s=%s\n", envEntry.getKey(), envEntry.getValue()));
        }
        System.out.println(debugBuffer.toString());
    }

    /**
     * Runs this executor's commands in sandbox sessions that last for the whole job, where the
     * sandbox configuration asks for that. To be called once, after {@link #setCwd} and before
     * the job's first command; {@link #close()} must then be called when the job is over.
     */
    public void enableJobSessions() {
        jobSessions = sandbox.usesJobSessions();
    }

    /** Ends the job's sessions, and with them every process its commands left running. */
    @Override
    public void close() {
        if (!jobSessions) {
            return;
        }
        closed = true;
        for (SessionSlot slot : sessionSlots) {
            synchronized (slot) {
                if (slot.session != null) {
                    slot.session.close();
                    slot.session = null;
                }
            }
        }
        cleanUpSessions();
    }

    /**
     * Stops a command that overran its timeout. With the launcher, SIGTERM makes it kill its
     * whole process tree; without it (macOS, tests) the descendants are signalled directly so
     * nothing keeps the stdout pipe, and therefore the read loop, open.
     */
    private static void terminate(Process p) {
        List<ProcessHandle> descendants = p.descendants().toList();
        p.destroy();
        descendants.forEach(ProcessHandle::destroy);
        WATCHDOG.schedule(() -> {
            descendants.forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }, FORCE_KILL_DELAY_SECONDS, TimeUnit.SECONDS);
    }

    private static String failureMessage(List<String> args, int exitValue, StringBuilder commandOutput, long discardedOutputLength) {
        String command = LogTruncator.truncate(String.join(" ", args), MAX_FAILURE_COMMAND_LENGTH);
        return boundedMessage(String.format("Command failed with exit code %d: %s\n", exitValue, command),
            commandOutput, discardedOutputLength);
    }

    private static String boundedMessage(String header, StringBuilder commandOutput, long discardedOutputLength) {
        long truncated = discardedOutputLength + Math.max(0, commandOutput.length() - MAX_FAILURE_OUTPUT_LENGTH);
        String tail = commandOutput.substring(Math.max(0, commandOutput.length() - MAX_FAILURE_OUTPUT_LENGTH));
        StringBuilder message = new StringBuilder();
        message.append(header);
        if (truncated > 0) {
            message.append(String.format("(%d chars of output truncated)\n", truncated));
        }
        message.append(tail);
        return message.toString();
    }

    public String getOutput() {
        return output.toString();
    }

    /** Writes the output to {@code file}, whose directory must resolve inside {@code jobDir}. */
    public void writeLog(File jobDir, File file) throws IOException {
        JobFiles.write(jobDir.toPath(), file.toPath(), getOutput().getBytes());
    }

    public void putEnv(String key, String value) {
        if (key == null || value == null) {
            putLog(String.format("ERROR: ProcessExecutor: avoided adding variable '%s': '%s' to the environment\n", key, value));
            return;
        }
        env.put(key, value);
    }

    public void putEnv(Map<String, String> inputEnv) {
        for (Map.Entry<String, String> entry : inputEnv.entrySet()) {
            putEnv(entry.getKey(), entry.getValue());
        }
    }

    public Map<String, String> getEnv() {
        return env;
    }

    public void setCwd(File cwd) {
        this.cwd = cwd;
    }

    public File getCwd() {
        return cwd;
    }

    /** Default policy for commands run through this executor; toolchain (no network) unless changed. */
    public void setPolicy(SandboxPolicy policy) {
        this.policy = Objects.requireNonNull(policy);
    }

    public SandboxPolicy getPolicy() {
        return policy;
    }

    /** Wall-clock limit per command in milliseconds, for every policy; 0 disables it. */
    public void setCommandTimeout(long millis) {
        this.commandTimeoutMillis = millis;
    }

    /** The limit a command run under this executor's default policy gets. */
    public long getCommandTimeout() {
        Long override = this.commandTimeoutMillis;
        return override != null ? override : sandbox.commandTimeoutMillis(policy);
    }

    public ProcessSandbox getSandbox() {
        return sandbox;
    }

    public void putLog(String msg) {
        // OOM can happen when running tests with org.gradle.logging.level=debug
        try {
            output.append(msg);
        }
        catch (OutOfMemoryError e) {
            int l = output.length();
            output.delete(0, l / 2);
            output.insert(0, "(truncated)\n");
            output.append(msg);
        }
    }

    public static void executeCommands(ProcessExecutor processExecutor, List<String> commands) throws IOException, InterruptedException, ExtenderException {
        executeCommands(processExecutor, commands, null, null);
    }

    // onCommandComplete is invoked concurrently from the pool threads, once per successful command
    public static void executeCommands(ProcessExecutor processExecutor, List<String> commands, Runnable onCommandComplete) throws IOException, InterruptedException, ExtenderException {
        executeCommands(processExecutor, commands, onCommandComplete, null);
    }

    /**
     * @param policy per-call sandbox policy for every command, or null for the executor's default
     */
    public static void executeCommands(ProcessExecutor processExecutor, List<String> commands, Runnable onCommandComplete, SandboxPolicy policy) throws IOException, InterruptedException, ExtenderException {
        ExecutorService executor = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors());
        List<Callable<Void>> callables = new ArrayList<>();
        for (String command : commands) {
            callables.add(() -> {
                processExecutor.execute(command, policy);
                if (onCommandComplete != null) {
                    onCommandComplete.run();
                }
                return null;
            });
        }
        List<Future<Void>> futures = executor.invokeAll(callables);
        try {
            ExecutionException failure = null;
            for (Future<Void> future : futures) {
                try {
                    future.get();
                } catch (ExecutionException e) {
                    // a server fault must not hide behind the error of another command's tool
                    if (failure == null || isToolError(failure) && !isToolError(e)) {
                        failure = e;
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException) {
                throw (IOException)e.getCause();
            } else if (e.getCause() instanceof InterruptedException) {
                throw (InterruptedException)e.getCause();
            } else {
                StringWriter sw = new StringWriter();
                PrintWriter pw = new PrintWriter(sw);
                e.printStackTrace(pw);
                throw new ExtenderException(sw.toString());
            }
        } finally {
            executor.shutdown();
        }
    }

    private static boolean isToolError(ExecutionException e) {
        return e.getCause() instanceof CommandFailedException failure && failure.isToolError();
    }
}
