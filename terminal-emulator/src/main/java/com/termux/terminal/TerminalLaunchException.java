package com.termux.terminal;

import android.system.ErrnoException;

/** A PTY startup failure with its failing operation and original POSIX errno. */
public final class TerminalLaunchException extends RuntimeException {

    private static final String[] OPERATIONS = {
        "start PTY", "open PTY", "unlock PTY", "locate PTY slave", "open startup pipe", "fork",
        "create child session", "open PTY slave", "duplicate PTY slave", "chdir", "execve",
        "read startup status", "set controlling terminal", "open /dev/null", "redirect process streams"
    };

    private final String operation;
    private final int errno;

    TerminalLaunchException(int operationCode, int errno) {
        this(OPERATIONS[operationCode], errno);
    }

    TerminalLaunchException(String operation, int errno) {
        this(operation, errno, new ErrnoException(operation, errno));
    }

    TerminalLaunchException(String operation, int errno, Throwable cause) {
        super(cause);
        this.operation = operation;
        this.errno = errno;
    }

    public String getOperation() {
        return operation;
    }

    public int getErrno() {
        return errno;
    }
}
