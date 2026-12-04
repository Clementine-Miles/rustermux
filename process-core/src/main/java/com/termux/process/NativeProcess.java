package com.termux.process;

import java.io.IOException;

/** Blocking background runner with sole ownership of the direct child until waitpid returns. */
public final class NativeProcess {
    private NativeProcess() {}

    /** Exit code, terminating signal, or wait error in three distinct fields. */
    public record ExitStatus(int code, int signal, int errno) {
        static ExitStatus fromNative(int status, int result) {
            if (result < 0) return new ExitStatus(0, 0, -result);
            return status < 0 ? new ExitStatus(0, -status, 0) : new ExitStatus(status, 0, 0);
        }
    }

    public static int run(LaunchSpec launch) throws IOException {
        if (launch.interaction() != LaunchSpec.Interaction.PROCESS) {
            throw new IllegalArgumentException("Background launch requires non-interactive process input");
        }
        var encoded = launch.encode();
        int[] created = new int[3];
        int[] status = new int[1];
        if (JNI.spawnWithoutTerminal(encoded.executable(), encoded.directory(), encoded.argv(), encoded.envp(), created) < 0) {
            throw new ProcessLaunchException(created[1], created[2]);
        }
        int result = JNI.reap(created[0], status);
        if (result < 0) throw new IOException("Could not reap the background child (errno " + (-result) + ")");
        return status[0] < 0 ? 128 - status[0] : status[0];
    }
}
