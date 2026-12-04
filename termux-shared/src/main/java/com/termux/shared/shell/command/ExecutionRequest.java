package com.termux.shared.shell.command;

import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable launch inputs. Process handles and results belong to the corresponding runner. */
public final class ExecutionRequest {
    public enum Interaction { PTY, PROCESS }
    public enum Environment { USERLAND, ANDROID, CUSTOM }
    public enum Privilege { APPLICATION, AUTHORIZED_PROVIDER }
    public enum Recovery { NORMAL, FAILSAFE }

    public final Interaction interaction;
    public final Environment profile;
    public final Privilege privilege;
    public final Recovery recovery;
    @Nullable public final String executable;
    @Nullable public final String workingDirectory;
    public final List<String> arguments;
    public final Map<String, String> environment;

    public ExecutionRequest(Interaction interaction, Environment profile, Privilege privilege,
                            Recovery recovery, @Nullable String executable, @Nullable String[] arguments,
                            @Nullable String workingDirectory, Map<String, String> environment) {
        this.interaction = Objects.requireNonNull(interaction);
        this.profile = Objects.requireNonNull(profile);
        this.privilege = Objects.requireNonNull(privilege);
        this.recovery = Objects.requireNonNull(recovery);
        this.executable = executable;
        this.workingDirectory = workingDirectory;
        this.arguments = arguments == null ? Collections.emptyList() : List.copyOf(Arrays.asList(arguments));
        this.environment = Map.copyOf(environment);
        if (recovery == Recovery.FAILSAFE || privilege == Privilege.AUTHORIZED_PROVIDER) {
            if (interaction != Interaction.PTY || profile != Environment.ANDROID || executable != null ||
                workingDirectory != null || !this.arguments.isEmpty() || !this.environment.isEmpty() ||
                (recovery == Recovery.FAILSAFE && privilege != Privilege.APPLICATION)) {
                throw new IllegalArgumentException("Restricted shell profiles require their built-in launch settings");
            }
        }
        if (profile == Environment.ANDROID && !this.environment.isEmpty())
            throw new IllegalArgumentException("The Android profile does not accept environment overrides");
        if (profile == Environment.CUSTOM && executable == null)
            throw new IllegalArgumentException("The custom environment requires an executable");
    }

    public boolean requiresBootstrap() {
        return profile == Environment.USERLAND;
    }
}
