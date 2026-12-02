package com.termux.shared.shell.command;

import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable launch inputs. Process handles and results belong to the corresponding runner. */
public final class ExecutionRequest {
    public enum Mode { TERMINAL, BACKGROUND, FAILSAFE }

    public final Mode mode;
    @Nullable public final String executable;
    @Nullable public final String workingDirectory;
    public final List<String> arguments;
    public final Map<String, String> environment;

    public ExecutionRequest(Mode mode, @Nullable String executable, @Nullable String[] arguments,
                            @Nullable String workingDirectory, Map<String, String> environment) {
        this.mode = Objects.requireNonNull(mode);
        this.executable = executable;
        this.workingDirectory = workingDirectory;
        this.arguments = arguments == null ? Collections.emptyList() : List.copyOf(Arrays.asList(arguments));
        this.environment = Map.copyOf(environment);
    }
}
