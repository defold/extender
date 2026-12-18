package com.defold.extender.process;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One {@code extender-sandbox --session} process: a supervisor inside the sandbox of a job
 * that starts the job's commands on request, so they and whatever they leave running for each
 * other share one Landlock domain. Requests and results travel as frames over the launcher's
 * stdin and stdout; the format is described in {@code extender-sandbox.c}.
 *
 * The supervisor runs beside the build it supervises, so what it sends is checked like any
 * other input from a build: a frame that does not make sense ends the session.
 */
final class SandboxSession implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(SandboxSession.class);

    static final int MAX_REQUEST_LENGTH = 8 * 1024 * 1024;
    private static final int MAX_FRAME_LENGTH = 1024 * 1024;
    private static final int MAX_DIAGNOSTICS_LENGTH = 16 * 1024;
    private static final int OUTPUT_QUEUE_CHUNKS = 256;
    private static final long READY_TIMEOUT_SECONDS = 60;
    private static final long CLOSE_TIMEOUT_SECONDS = 30;
    private static final long FORCE_KILL_DELAY_SECONDS = 5;
    private static final long OUTPUT_POLL_MILLIS = 100;
    private static final byte[] END_OF_OUTPUT = new byte[0];

    /** RLIMIT values for one command; 0 = unlimited. */
    record Limits(long cpuSeconds, long maxProcesses, long maxFileSizeBytes, long maxOpenFiles) {}

    private final Process process;
    private final OutputStream requests;
    private final Map<Integer, Command> commands = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger();
    private final CompletableFuture<Void> ready = new CompletableFuture<>();
    private final StringBuffer diagnostics = new StringBuffer();
    private final Thread frameReader;
    private final Thread diagnosticsReader;
    private volatile boolean ended = false;
    private volatile boolean aborted = false;

    private SandboxSession(Process process) {
        this.process = process;
        this.requests = process.getOutputStream();
        this.frameReader = daemon("sandbox-session-frames", this::readFrames);
        this.diagnosticsReader = daemon("sandbox-session-stderr", this::readDiagnostics);
    }

    /**
     * @param launcherArgv the launcher with {@code --session} and the job's grants
     * @param env          the launcher's own environment; commands get theirs with each request
     */
    static SandboxSession open(List<String> launcherArgv, File cwd, Map<String, String> env) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(launcherArgv);
        pb.directory(cwd);
        pb.environment().clear();
        pb.environment().putAll(env);
        SandboxSession session = new SandboxSession(pb.start());
        session.frameReader.start();
        session.diagnosticsReader.start();
        try {
            session.ready.get(READY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            session.close();
            throw new IOException("Sandbox session did not start: " + session.describeEnd(), e);
        } catch (InterruptedException e) {
            session.close();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while starting the sandbox session", e);
        }
        return session;
    }

    /** A command started in the session. */
    final class Command {
        private final int id;
        private final LinkedBlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>(OUTPUT_QUEUE_CHUNKS);
        private final CompletableFuture<Integer> exit = new CompletableFuture<>();
        private volatile boolean abandoned = false;
        private final InputStream output = new InputStream() {
            private byte[] current = null;
            private int position = 0;
            private boolean finished = false;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                if (length == 0) {
                    return 0;
                }
                while (current == null || position == current.length) {
                    if (finished) {
                        return -1;
                    }
                    try {
                        current = chunks.take();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted while reading command output", e);
                    }
                    position = 0;
                    if (current == END_OF_OUTPUT) {
                        finished = true;
                        return -1;
                    }
                }
                int n = Math.min(length, current.length - position);
                System.arraycopy(current, position, buffer, offset, n);
                position += n;
                return n;
            }
        };

        private Command(int id) {
            this.id = id;
        }

        /** stdout and stderr of the command, ending when the command exits. */
        InputStream output() {
            return output;
        }

        /** The exit code, or 128 + signal. Fails when the session ended before the command did. */
        int waitFor() throws IOException, InterruptedException {
            try {
                return exit.get();
            } catch (ExecutionException e) {
                throw new IOException(e.getCause().getMessage(), e.getCause());
            }
        }

        boolean isDone() {
            return exit.isDone();
        }

        /**
         * Asks the supervisor to kill the command's process group; what the command started in
         * a session of its own stays. Only a request: a supervisor the build has stopped never
         * reads it, and the write can block, so it is sent from a thread of its own.
         */
        void kill() {
            daemon("sandbox-session-kill", () -> {
                try {
                    send('K', id, new byte[0]);
                } catch (IOException e) {
                    LOGGER.debug("Sandbox session: kill request for command {} not sent: {}", id, e.toString());
                }
            }).start();
        }

        /**
         * To be called when nobody will read {@link #output()} to its end: what is queued and
         * what still comes is dropped, so the one frame reader is not held for the commands
         * running beside this one.
         */
        void abandon() {
            abandoned = true;
            end();
        }

        /**
         * Waits for the command's reader, which holds every other command of the session
         * back, so not for one that left and not once the session is being ended.
         */
        private void deliver(byte[] chunk) throws InterruptedException, IOException {
            while (!abandoned && !chunks.offer(chunk, OUTPUT_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                if (aborted) {
                    throw new IOException("ended while the output of command " + id + " was not read");
                }
            }
        }

        private void finish(int status) throws InterruptedException, IOException {
            exit.complete(status);
            try {
                deliver(END_OF_OUTPUT);
            } catch (InterruptedException | IOException e) {
                // it is out of the session's map already, so nothing else ends its output
                end();
                throw e;
            }
        }

        /** The session is over: nothing more will come, and the frame reader must not wait. */
        private void fail(Throwable failure) {
            exit.completeExceptionally(failure);
            end();
        }

        private void end() {
            while (!chunks.offer(END_OF_OUTPUT)) {
                chunks.poll();
            }
        }
    }

    /**
     * @param timeoutMillis how long the supervisor may take to accept the request, 0 for no
     *                      limit; one the build has stopped never reads it, and the session
     *                      is ended then
     */
    Command start(List<String> argv, File cwd, Map<String, String> env, Limits limits, long timeoutMillis)
            throws IOException {
        if (argv.isEmpty()) {
            throw new IOException("Cannot start an empty command");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream payload = new DataOutputStream(bytes);
        payload.writeLong(limits.cpuSeconds());
        payload.writeLong(limits.maxProcesses());
        payload.writeLong(limits.maxFileSizeBytes());
        payload.writeLong(limits.maxOpenFiles());
        writeString(payload, cwd.getAbsolutePath());
        payload.writeInt(argv.size());
        for (String arg : argv) {
            writeString(payload, arg);
        }
        payload.writeInt(env.size());
        for (Map.Entry<String, String> entry : env.entrySet()) {
            writeString(payload, entry.getKey() + "=" + entry.getValue());
        }
        byte[] request = bytes.toByteArray();
        if (request.length > MAX_REQUEST_LENGTH - 5) {
            throw new IOException("Command line and environment of " + request.length
                    + " bytes are too long for a sandbox session");
        }

        Command command = new Command(nextId.incrementAndGet());
        commands.put(command.id, command);
        if (ended) {
            commands.remove(command.id);
            throw new IOException("Sandbox session ended: " + describeEnd());
        }
        AtomicBoolean timedOut = new AtomicBoolean(false);
        ScheduledFuture<?> deadline = timeoutMillis <= 0 ? null : ProcessExecutor.WATCHDOG.schedule(() -> {
            timedOut.set(true);
            abortThenForce();
        }, timeoutMillis, TimeUnit.MILLISECONDS);
        try {
            send('S', command.id, request);
        } catch (IOException e) {
            commands.remove(command.id);
            if (timedOut.get()) {
                throw new CommandTimeoutException("The job's sandbox session did not take the command in "
                        + timeoutMillis + " ms");
            }
            throw new IOException("Sandbox session ended: " + describeEnd(), e);
        } finally {
            if (deadline != null) {
                deadline.cancel(false);
            }
        }
        return command;
    }

    boolean isAlive() {
        return !ended;
    }

    /** Commands started and not finished yet. */
    int activeCommands() {
        return commands.size();
    }

    /**
     * Ends the session without waiting for it; running commands fail. A signal, not a request
     * on the pipe: the launcher acts on it whatever state the build left the supervisor in.
     * Only a signal: Process.destroy() also closes the request stream, and that waits for a
     * writer the supervisor does not read from.
     */
    void abort() {
        aborted = true;
        process.toHandle().destroy();
    }

    /** For a launcher that did not act on {@link #abort()}; its processes may be left running. */
    void abortForcibly() {
        if (process.isAlive()) {
            LOGGER.warn("Sandbox session launcher {} ignored SIGTERM; its processes may be left running", process.pid());
            process.toHandle().destroyForcibly();
        }
    }

    /** What a timeout does: {@link #abort()}, and {@link #abortForcibly()} if that was not enough. */
    void abortThenForce() {
        abort();
        ProcessExecutor.WATCHDOG.schedule(this::abortForcibly, FORCE_KILL_DELAY_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Ends the session: the launcher kills every process the job's commands started. Returns
     * when it has, so the job directory can be deleted afterwards.
     */
    @Override
    public void close() {
        abort();
        // an interrupted caller waits all the same: a launcher killed in the middle of its
        // teardown leaves the job's processes behind
        boolean interrupted = Thread.interrupted();
        interrupted |= uninterruptibly(CLOSE_TIMEOUT_SECONDS, nanos -> process.waitFor(nanos, TimeUnit.NANOSECONDS));
        if (process.isAlive()) {
            abortForcibly();
            interrupted |= uninterruptibly(CLOSE_TIMEOUT_SECONDS, nanos -> process.waitFor(nanos, TimeUnit.NANOSECONDS));
        }
        interrupted |= uninterruptibly(5, nanos -> TimeUnit.NANOSECONDS.timedJoin(frameReader, nanos));
        if (frameReader.isAlive()) {
            frameReader.interrupt();
            interrupted |= uninterruptibly(5, nanos -> TimeUnit.NANOSECONDS.timedJoin(frameReader, nanos));
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (process.isAlive()) {
            // closing would wait for a writer the launcher does not read from
            LOGGER.warn("Sandbox session launcher {} is still running; its request stream is left open", process.pid());
            return;
        }
        try {
            requests.close();
        } catch (IOException e) {
            // the launcher is gone
        }
    }

    interface TimedWait {
        void await(long nanos) throws InterruptedException;
    }

    /** Waits the whole time through interrupts; true when there was one, for the caller to restore. */
    static boolean uninterruptibly(long seconds, TimedWait wait) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        boolean interrupted = false;
        for (;;) {
            long left = end - System.nanoTime();
            if (left <= 0) {
                return interrupted;
            }
            try {
                wait.await(left);
                return interrupted;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
    }

    private synchronized void send(char type, int id, byte[] payload) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 9);
        DataOutputStream out = new DataOutputStream(frame);
        out.writeInt(payload.length + 5);
        out.writeByte(type);
        out.writeInt(id);
        out.write(payload);
        requests.write(frame.toByteArray());
        requests.flush();
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        if (value.indexOf('\0') >= 0) {
            throw new IOException("Command line or environment contains a NUL character");
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length + 1);
        out.write(bytes);
        out.writeByte(0);
    }

    private void readFrames() {
        Throwable failure = null;
        try (DataInputStream in = new DataInputStream(process.getInputStream())) {
            for (;;) {
                int length;
                try {
                    length = in.readInt();
                } catch (EOFException e) {
                    break;
                }
                if (length < 5 || length > MAX_FRAME_LENGTH) {
                    throw new IOException("frame of invalid length " + length);
                }
                int type = in.readUnsignedByte();
                int id = in.readInt();
                byte[] payload = new byte[length - 5];
                in.readFully(payload);
                switch (type) {
                    case 'R' -> ready.complete(null);
                    case 'O' -> {
                        Command command = commands.get(id);
                        if (command == null) {
                            throw new IOException("output for unknown command " + id);
                        }
                        if (payload.length > 0) {
                            command.deliver(payload);
                        }
                    }
                    case 'X' -> {
                        // a command taken out of the map here is told nothing more by the end of the session
                        Command command = payload.length == 4 ? commands.remove(id) : null;
                        if (command == null) {
                            throw new IOException("malformed exit frame for command " + id);
                        }
                        int status = ((payload[0] & 0xff) << 24) | ((payload[1] & 0xff) << 16)
                                | ((payload[2] & 0xff) << 8) | (payload[3] & 0xff);
                        command.finish(status);
                    }
                    default -> throw new IOException("unknown frame type " + type);
                }
            }
        } catch (IOException | RuntimeException e) {
            failure = e;
            if (!aborted) {
                // an aborted launcher may end in the middle of a frame
                LOGGER.warn("Sandbox session: {}", e.toString());
            }
        } catch (InterruptedException e) {
            failure = e;
        } finally {
            ended = true;
            if (failure != null) {
                // nothing the supervisor says can be trusted any more
                abort();
            }
            try {
                diagnosticsReader.join(TimeUnit.SECONDS.toMillis(5));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            IOException end = new IOException("Sandbox session ended before the command finished: " + describeEnd(),
                    failure);
            ready.completeExceptionally(end);
            for (Integer id : List.copyOf(commands.keySet())) {
                Command command = commands.remove(id);
                if (command != null) {
                    command.fail(end);
                }
            }
        }
    }

    private void readDiagnostics() {
        try (InputStream err = process.getErrorStream()) {
            byte[] buffer = new byte[4096];
            int n;
            while ((n = err.read(buffer)) > 0) {
                if (diagnostics.length() < MAX_DIAGNOSTICS_LENGTH) {
                    diagnostics.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
                }
            }
        } catch (IOException e) {
            // the launcher is gone
        }
    }

    private String describeEnd() {
        String text = diagnostics.toString().strip();
        String exit = process.isAlive() ? "launcher still running" : "launcher exit code " + process.exitValue();
        return text.isEmpty() ? exit : exit + ": " + text;
    }

    private static Thread daemon(String name, Runnable body) {
        Thread thread = new Thread(body, name);
        thread.setDaemon(true);
        return thread;
    }
}
