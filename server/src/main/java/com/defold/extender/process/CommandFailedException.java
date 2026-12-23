package com.defold.extender.process;

import java.io.IOException;
import java.util.Set;

public class CommandFailedException extends IOException {
    // up to SIGTERM and, on Linux, SIGSTKFLT
    private static final int LAST_COMMON_SIGNAL = 16;
    // SIGXCPU, SIGXFSZ, SIGSYS
    private static final Set<Integer> OTHER_FATAL_SIGNALS = Set.of(24, 25, 31);

    private final int exitCode;

    public CommandFailedException(int exitCode, String output) {
        super(output);
        this.exitCode = exitCode;
    }

    public int getExitCode() {
        return exitCode;
    }

    // The tool ran and rejected its input. 126/127 mean the tool could not be started, 128 + n
    // that signal n killed it. The codes above of no signal that ends a process are the tool's:
    // link.exe exits with the number of its error, of which wine leaves the low 8 bits
    // (LNK1181 is 157). clang exits with 254 when the linker it started was killed.
    public boolean isToolError() {
        return exitCode >= 1 && exitCode <= 125
            || exitCode > 128 + LAST_COMMON_SIGNAL && exitCode < 254 && !OTHER_FATAL_SIGNALS.contains(exitCode - 128);
    }
}
