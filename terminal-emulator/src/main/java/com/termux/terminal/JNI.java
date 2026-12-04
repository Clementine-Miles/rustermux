package com.termux.terminal;

/** Native ownership operations for PTY subprocesses. */
final class JNI {

    static {
        System.loadLibrary("termux");
    }

    /** Returns a nonblocking master descriptor and fills [pid, failing operation, errno]. */
    static native int spawn(byte[] command, byte[] cwd, byte[][] arguments, byte[][] environment,
                            int[] result, int rows, int columns, int cellWidth, int cellHeight);

    /** Same startup result with zero on success. Only the child PID transfers. */
    static native int spawnWithoutTerminal(byte[] command, byte[] cwd, byte[][] arguments, byte[][] environment, int[] result);

    /** Releases a master descriptor when Java adoption fails. */
    static native void closeMaster(int fd);

    static native void setPtyWindowSize(int fd, int rows, int cols, int cellWidth, int cellHeight);

    /** Waits without reaping so the process's PID cannot be reassigned until its owner clears it. */
    static native int observeExit(int processId);

    /** Reaps the child, returning an exit code, negated signal, or Integer.MIN_VALUE on failure. */
    static native int reap(int processId);
}
