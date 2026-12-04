package com.termux.process;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Immutable, resolved inputs to execve. Arguments are ordered and exclude argv[0]. */
public record LaunchSpec(Interaction interaction, String executable, String argv0,
                         List<String> arguments, Map<String, String> environment, String directory) {

    public enum Interaction { PTY, PROCESS }

    private static final Pattern VARIABLE_NAME = Pattern.compile("[a-zA-Z_][a-zA-Z_0-9]*");

    public LaunchSpec {
        Objects.requireNonNull(interaction);
        validateText(executable, "executable");
        validateText(argv0, "argv[0]");
        validateText(directory, "working directory");
        if (!executable.startsWith("/") || !directory.startsWith("/")) {
            throw new IllegalArgumentException("Process executable and working directory must be absolute");
        }
        arguments = List.copyOf(arguments);
        for (String argument : arguments) validateText(argument, "argument");
        environment = Map.copyOf(environment);
        for (var variable : environment.entrySet()) {
            if (!VARIABLE_NAME.matcher(variable.getKey()).matches()) {
                throw new IllegalArgumentException("Invalid process environment variable name");
            }
            validateText(variable.getValue(), "environment variable");
        }
    }

    private static void validateText(String text, String field) {
        Objects.requireNonNull(text, field);
        if (text.indexOf(0) >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
            throw new IllegalArgumentException("Invalid process " + field);
        }
    }

    Encoded encode() {
        byte[][] argv = new byte[arguments.size() + 1][];
        argv[0] = bytes(argv0);
        for (int i = 0; i < arguments.size(); i++) argv[i + 1] = bytes(arguments.get(i));

        byte[][] envp = new byte[environment.size()][];
        int i = 0;
        for (var variable : new TreeMap<>(environment).entrySet()) {
            envp[i++] = bytes(variable.getKey() + "=" + variable.getValue());
        }
        return new Encoded(bytes(executable), bytes(directory), argv, envp);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    record Encoded(byte[] executable, byte[] directory, byte[][] argv, byte[][] envp) {}
}
