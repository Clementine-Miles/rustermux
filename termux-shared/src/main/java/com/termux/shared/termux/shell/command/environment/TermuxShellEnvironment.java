package com.termux.shared.termux.shell.command.environment;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Process;

import androidx.annotation.Nullable;

import com.termux.shared.android.PackageUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionRequest;
import com.termux.shared.termux.TermuxBootstrap;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.am.TermuxAmSocketServer;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Shared launch preparation and the package bootstrap's shell environment. */
public final class TermuxShellEnvironment {
    private static final String LOG_TAG = "TermuxShellEnvironment";
    public static final List<String> LOGIN_SHELL_BINARIES = List.of("login", "bash", "zsh", "fish", "sh");
    private static final String APP_VARIABLE = "TERMUX_APP__";
    private static final List<String> INHERITED_VARIABLES = List.of(
        "ANDROID_ASSETS", "ANDROID_DATA", "ANDROID_ROOT", "ANDROID_STORAGE", "EXTERNAL_STORAGE",
        "ANDROID_RUNTIME_ROOT", "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT",
        "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "SYSTEMSERVERCLASSPATH");

    private TermuxShellEnvironment() {}

    public static final class Prepared {
        public final File directory;
        public final List<String> command;
        public final Map<String, String> environment;
        private final boolean login;

        Prepared(Path directory, List<String> command, Map<String, String> environment, boolean login) {
            this.directory = directory.toFile();
            this.command = List.copyOf(command);
            this.environment = Map.copyOf(environment);
            this.login = login;
        }

        public String[] terminalArguments() {
            String[] arguments = command.toArray(new String[0]);
            String name = new File(arguments[0]).getName();
            arguments[0] = login ? "-" + name : name;
            return arguments;
        }

        public String[] terminalEnvironment() {
            return new TreeMap<>(environment).entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .toArray(String[]::new);
        }
    }

    /** Inherited Android values supply defaults. Request overrides apply before the actual PWD. */
    public static Prepared prepare(Context context, ExecutionRequest request) throws IOException {
        boolean failsafe = request.mode == ExecutionRequest.Mode.FAILSAFE;
        Map<String, String> environment = buildEnvironment(context, failsafe);
        environment.putAll(request.environment);
        try {
            Path directory = resolveDirectory(request.workingDirectory);
            environment.put("PWD", directory.toString());
            validateEnvironment(environment);
            for (String argument : request.arguments) {
                if (!isProcessString(argument)) throw new IOException("An invalid command argument was supplied");
            }
            String executable = request.executable;
            boolean login = false;
            if (executable == null) {
                if (request.mode == ExecutionRequest.Mode.BACKGROUND) throw new IOException("No executable was specified");
                executable = failsafe ? "/system/bin/sh" : findLoginShell();
                login = !failsafe;
            }
            Path path = resolveExecutable(directory, executable, environment.get("PATH"));
            List<String> command = prepareArguments(path, request.arguments, TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH);
            return new Prepared(directory, command, environment, login);
        } catch (InvalidPathException invalid) {
            throw new IOException("The requested executable or working directory is invalid", invalid);
        }
    }

    static Path resolveDirectory(@Nullable String value) throws IOException {
        if (value != null && value.isEmpty()) throw new IOException("The working directory is empty");
        Path home = TermuxConstants.TERMUX_HOME_DIR.toPath();
        if (value == null) Files.createDirectories(home);
        Path directory = value == null ? home : home.resolve(value);
        if (!Files.isDirectory(directory)) throw new IOException("The requested working directory is unavailable: " + directory);
        return directory.toAbsolutePath();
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

    private static String findLoginShell() throws IOException {
        for (String name : LOGIN_SHELL_BINARIES) {
            Path shell = Path.of(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, name);
            if (Files.isRegularFile(shell) && Files.isExecutable(shell)) return shell.toString();
        }
        throw new IOException("No executable login shell was found in the package prefix");
    }

    /** Translate legacy /bin and /usr/bin shebangs without interpreting the user's arguments. */
    static List<String> prepareArguments(Path executable, List<String> arguments, String prefixBin) throws IOException {
        List<String> command = new ArrayList<>();
        byte[] header;
        try (InputStream input = Files.newInputStream(executable)) {
            header = input.readNBytes(256);
        } catch (AccessDeniedException failure) {
            // An execute-only binary may still be launched by the kernel.
            if (!Files.isExecutable(executable)) throw failure;
            header = null;
        }
        if (header == null) {
            command.add(executable.toString());
            command.addAll(arguments);
            return command;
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
                command.add(Path.of(prefixBin, new File(interpreter).getName()).toString());
                String option = directive.substring(split).trim();
                if (!option.isEmpty()) command.add(option);
            }
        } else if (!elf && isText(header)) {
            command.add(Path.of(prefixBin, "sh").toString());
        }
        command.add(executable.toString());
        command.addAll(arguments);
        return command;
    }

    private static boolean isText(byte[] header) {
        for (byte value : header) if (value == 0) return false;
        return true;
    }

    private static void validateEnvironment(Map<String, String> environment) throws IOException {
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            if (!entry.getKey().matches("[a-zA-Z_][a-zA-Z0-9_]*") || !isProcessString(entry.getValue()))
                throw new IOException("An invalid shell environment variable was supplied");
        }
    }

    private static boolean isProcessString(String value) {
        return value.indexOf('\0') < 0 && StandardCharsets.UTF_8.newEncoder().canEncode(value);
    }

    private static Map<String, String> buildEnvironment(Context context, boolean failsafe) {
        Map<String, String> result = new TreeMap<>();
        for (String name : INHERITED_VARIABLES) {
            String value = System.getenv(name);
            if (value != null) result.put(name, value);
        }
        ApplicationInfo app = context.getApplicationInfo();
        PackageInfo info = PackageUtils.getPackageInfoForPackage(context, context.getPackageName());
        if (info != null) {
            if (info.versionName != null) {
                result.put("TERMUX_VERSION", info.versionName);
                result.put(APP_VARIABLE + "VERSION_NAME", info.versionName);
            }
            result.put(APP_VARIABLE + "VERSION_CODE", Long.toString(info.getLongVersionCode()));
        }

        String userId = String.valueOf(PackageUtils.getUserIdForPackage(context));
        String uid = Integer.toString(Process.myUid());
        result.put(APP_VARIABLE + "PACKAGE_NAME", context.getPackageName());
        result.put(APP_VARIABLE + "PID", Integer.toString(Process.myPid()));
        result.put(APP_VARIABLE + "UID", uid);
        result.put(APP_VARIABLE + "TARGET_SDK", Integer.toString(app.targetSdkVersion));
        result.put(APP_VARIABLE + "IS_DEBUGGABLE_BUILD", Boolean.toString((app.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0));
        result.put(APP_VARIABLE + "APK_PATH", app.sourceDir);
        result.put(APP_VARIABLE + "FILES_DIR", context.getFilesDir().getAbsolutePath());
        result.put(APP_VARIABLE + "PACKAGE_MANAGER", TermuxBootstrap.PACKAGE_MANAGER);
        result.put(APP_VARIABLE + "PACKAGE_VARIANT", TermuxBootstrap.PACKAGE_VARIANT);
        result.put(APP_VARIABLE + "AM_SOCKET_SERVER_ENABLED", Boolean.toString(TermuxAmSocketServer.isRunning()));
        result.put(APP_VARIABLE + "USER_ID", userId);
        result.put("TERMUX__USER_ID", userId);
        result.put("TERMUX__UID", uid);
        result.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
        result.put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
        result.put("PATH", failsafe ? System.getenv("PATH") : TermuxConstants.TERMUX_APP.API_COMMANDS_DIR_PATH +
            "/bin:" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH);
        if (result.get("PATH") == null) result.put("PATH", "/system/bin");
        result.put("TMPDIR", failsafe ? "/data/local/tmp" : TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
        result.put("LANG", "en_US.UTF-8");
        result.put("TERM", "xterm-256color");
        result.put("COLORTERM", "truecolor");
        return result;
    }

    public static synchronized void writeEnvironmentToFile(Context context) {
        Path destination = Path.of(TermuxConstants.TERMUX_ENV_FILE_PATH);
        if (!Files.isDirectory(destination.getParent())) return;
        try {
            Path temporary = Files.createTempFile(destination.getParent(), ".termux-env-", ".tmp");
            try {
                Files.write(temporary, dotenv(buildEnvironment(context, false)).getBytes(StandardCharsets.UTF_8));
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException failure) {
            Logger.logError(LOG_TAG, "Could not publish the shell environment: " + failure.getMessage());
        }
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
