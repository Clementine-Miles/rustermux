package com.termux.shared.shell.command.runner.app;

import android.content.Context;

import com.termux.shared.shell.command.ExecutionRequest;
import com.termux.shared.termux.shell.command.environment.CommandPreparation;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import java.io.File;
import java.io.IOException;
import java.util.Map;

/** Owns an independent background command and returns its outcome once. */
public final class AppShell {
    private volatile Listener listener;

    private AppShell(Listener listener) {
        this.listener = listener;
    }

    public static AppShell launch(Context context, ExecutionRequest request, Listener listener) {
        if (request.interaction != ExecutionRequest.Interaction.PROCESS ||
            request.privilege != ExecutionRequest.Privilege.APPLICATION) {
            throw new IllegalArgumentException("Background execution requires an ordinary process request");
        }
        AppShell shell = new AppShell(listener);
        Context appContext = context.getApplicationContext();
        new Thread(() -> shell.execute(appContext, request), "background-command").start();
        return shell;
    }

    private void execute(Context context, ExecutionRequest request) {
        Process process;
        try {
            CommandPreparation.Prepared command = TermuxShellEnvironment.prepare(context, request);

            // Internal background actions have no stdin or output consumer.
            File nullDevice = new File("/dev/null");
            ProcessBuilder builder = new ProcessBuilder(command.command())
                .directory(command.directory().toFile())
                .redirectInput(nullDevice)
                .redirectOutput(nullDevice)
                .redirectError(nullDevice);
            Map<String, String> environment = builder.environment();
            environment.clear();
            environment.putAll(command.environment());
            process = builder.start();
        } catch (IOException | RuntimeException failure) {
            notifyExit(null, failure);
            return;
        }

        boolean interrupted = false;
        try {
            int exitCode;
            while (true) {
                try {
                    exitCode = process.waitFor();
                    break;
                } catch (InterruptedException exception) {
                    interrupted = true;
                }
            }
            notifyExit(exitCode, null);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void notifyExit(Integer exitCode, Exception startupFailure) {
        Listener finished = listener;
        listener = null;
        if (finished != null) finished.onExit(this, exitCode, startupFailure);
    }

    /** The detached process may finish without keeping a stopped service alive. */
    public void detach() {
        listener = null;
    }

    public interface Listener {
        /** Exactly one of the exit code and the startup exception is available. */
        void onExit(AppShell shell, Integer exitCode, Exception startupFailure);
    }
}
