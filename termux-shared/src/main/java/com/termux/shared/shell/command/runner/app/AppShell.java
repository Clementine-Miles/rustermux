package com.termux.shared.shell.command.runner.app;

import android.content.Context;

import com.termux.shared.shell.command.ExecutionRequest;
import com.termux.shared.termux.shell.command.environment.CommandPreparation;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import com.termux.terminal.NativeProcess;
import java.io.IOException;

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
        int status;
        try {
            CommandPreparation.Prepared command = TermuxShellEnvironment.prepare(context, request);
            status = NativeProcess.run(command.executable(), command.directory().toString(), command.argv(),
                command.environmentVector());
        } catch (IOException | RuntimeException failure) {
            notifyExit(null, failure);
            return;
        } catch (LinkageError failure) {
            notifyExit(null, new IOException("Could not load the native process runner", failure));
            return;
        }
        notifyExit(status, null);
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
