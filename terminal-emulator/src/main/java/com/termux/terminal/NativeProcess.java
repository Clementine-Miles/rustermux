package com.termux.terminal;

import java.io.IOException;

/** Owns a non-interactive child until it is reaped. All three streams go to /dev/null. */
public final class NativeProcess {
    private NativeProcess() {}

    public static int run(String executable, String directory, String[] arguments, String[] environment) throws IOException {
        int[] result = new int[3];
        if (JNI.spawnWithoutTerminal(TerminalSession.encodeProcessString(executable),
            TerminalSession.encodeProcessString(directory), TerminalSession.encodeProcessStrings(arguments),
            TerminalSession.encodeProcessStrings(environment), result) < 0) {
            throw new TerminalLaunchException(result[1], result[2]);
        }
        int status = JNI.reap(result[0]);
        if (status == Integer.MIN_VALUE) throw new IOException("Could not reap the background child");
        return status < 0 ? 128 - status : status;
    }
}
