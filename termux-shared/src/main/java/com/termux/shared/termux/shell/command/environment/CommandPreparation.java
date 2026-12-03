package com.termux.shared.termux.shell.command.environment;

import androidx.annotation.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Portable path, argument and environment handling for process launches. */
public final class CommandPreparation {
    private static final Pattern ENVIRONMENT_NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");

    private CommandPreparation() {}

    public record Prepared(Path directory, List<String> command, Map<String, String> environment, boolean login) {
        public Prepared {
            command = List.copyOf(command);
            environment = Map.copyOf(environment);
        }

        public String[] terminalArguments() {
            String[] arguments = command.toArray(new String[0]);
            String name = Path.of(arguments[0]).getFileName().toString();
            arguments[0] = login ? "-" + name : name;
            return arguments;
        }

        public String[] terminalEnvironment() {
            return new TreeMap<>(environment).entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .toArray(String[]::new);
        }
    }

    static Path resolveDirectory(Path home, @Nullable String value, @Nullable Path recoveryDirectory) throws IOException {
        if (value != null && value.isEmpty() && recoveryDirectory == null) {
            throw new IOException("The working directory is empty");
        }
        if (value == null && recoveryDirectory == null) Files.createDirectories(home);
        Path directory = value == null ? home : home.resolve(value);
        if (Files.isDirectory(directory)) return directory.toAbsolutePath();
        if (recoveryDirectory != null && Files.isDirectory(recoveryDirectory)) return recoveryDirectory.toAbsolutePath();
        throw new IOException("The requested working directory is unavailable: " + directory);
    }

    static Path resolveExecutable(Path directory, String executable, @Nullable String path) throws IOException {
        if (executable.isEmpty()) throw new IOException("The executable is empty");
        if (executable.indexOf('/') >= 0) {
            Path candidate = directory.resolve(executable);
            if (Files.isRegularFile(candidate)) return candidate;
        } else if (path != null) {
            for (String element : path.split(":", -1)) {
                Path candidate = directory.resolve(element).resolve(executable);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate;
            }
        }
        throw new IOException("The requested executable is unavailable: " + executable);
    }

    /** Translate legacy /bin and /usr/bin shebangs without interpreting the user's arguments. */
    static List<String> prepareArguments(Path executable, List<String> arguments,
                                         @Nullable Path legacyInterpreterDirectory) throws IOException {
        List<String> command = new ArrayList<>();
        if (legacyInterpreterDirectory != null) {
            addTermuxInterpreter(command, executable, legacyInterpreterDirectory);
        }
        command.add(executable.toString());
        command.addAll(arguments);
        return command;
    }

    private static void addTermuxInterpreter(List<String> command, Path executable,
                                           Path interpreterDirectory) throws IOException {
        byte[] header;
        try (InputStream input = Files.newInputStream(executable)) {
            header = input.readNBytes(256);
        } catch (AccessDeniedException failure) {
            // An execute-only binary may still be launched by the kernel.
            if (!Files.isExecutable(executable)) throw failure;
            return;
        }
        boolean elf = header.length >= 4 && header[0] == 0x7f && header[1] == 'E' &&
            header[2] == 'L' && header[3] == 'F';
        boolean shebang = header.length >= 2 && header[0] == '#' && header[1] == '!';
        if (shebang) {
            int end = 2;
            while (end < header.length && header[end] != '\n' && header[end] != 0) end++;
            String directive = StandardCharsets.UTF_8.newDecoder()
                .decode(ByteBuffer.wrap(header, 2, end - 2)).toString().trim();
            int split = 0;
            while (split < directive.length() && directive.charAt(split) != ' ' &&
                    directive.charAt(split) != '\t') split++;
            String interpreter = directive.substring(0, split);
            if (interpreter.startsWith("/bin/") || interpreter.startsWith("/usr/bin/")) {
                command.add(interpreterDirectory.resolve(Path.of(interpreter).getFileName()).toString());
                String option = directive.substring(split).trim();
                if (!option.isEmpty()) command.add(option);
            }
        } else if (!elf && isText(header)) {
            command.add(interpreterDirectory.resolve("sh").toString());
        }
    }

    private static boolean isText(byte[] header) {
        for (byte value : header) if (value == 0) return false;
        return true;
    }

    static void validateInputs(List<String> arguments, Map<String, String> environment) throws IOException {
        for (String argument : arguments) {
            if (!isProcessString(argument)) throw new IOException("An invalid command argument was supplied");
        }
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            if (!ENVIRONMENT_NAME.matcher(entry.getKey()).matches() || !isProcessString(entry.getValue()))
                throw new IOException("An invalid shell environment variable was supplied");
        }
    }

    private static boolean isProcessString(String value) {
        return value.indexOf('\0') < 0 && StandardCharsets.UTF_8.newEncoder().canEncode(value);
    }

    static String dotenv(Map<String, String> values) {
        StringBuilder output = new StringBuilder();
        new TreeMap<>(values).forEach((name, value) -> {
            output.append("export ").append(name).append("=\"");
            for (int i = 0; i < value.length(); i++) {
                char character = value.charAt(i);
                if (character == '"' || character == '\\' || character == '$' || character == '`') output.append('\\');
                output.append(character);
            }
            output.append("\"\n");
        });
        return output.toString();
    }
}
