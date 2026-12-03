package com.termux.shared.termux.shell.command.environment;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Process;

import com.termux.shared.android.PackageUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionRequest;
import com.termux.shared.termux.TermuxBootstrap;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.am.TermuxAmSocketServer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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

    /** Request overrides apply before the actual PWD. Recovery does not require the package prefix. */
    public static CommandPreparation.Prepared prepare(Context context, ExecutionRequest request) throws IOException {
        boolean recovery = request.mode == ExecutionRequest.Mode.FAILSAFE;
        Map<String, String> environment = buildEnvironment(context, recovery);
        environment.putAll(request.environment);
        try {
            Path home = TermuxConstants.TERMUX_HOME_DIR.toPath();
            Path recoveryDirectory = recovery ? context.getFilesDir().toPath() : null;
            Path directory = CommandPreparation.resolveDirectory(home, request.workingDirectory, recoveryDirectory);
            environment.put("PWD", directory.toString());
            CommandPreparation.validateInputs(request.arguments, environment);

            String executable = request.executable;
            boolean login = executable == null && request.mode == ExecutionRequest.Mode.TERMINAL;
            if (executable == null) {
                executable = switch (request.mode) {
                    case TERMINAL -> findLoginShell();
                    case FAILSAFE -> "/system/bin/sh";
                    case BACKGROUND -> throw new IOException("No executable was specified");
                };
            }
            Path path = CommandPreparation.resolveExecutable(directory, executable, environment.get("PATH"));
            Path legacyInterpreters = recovery ? null : Path.of(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH);
            List<String> command = CommandPreparation.prepareArguments(path, request.arguments, legacyInterpreters);
            return new CommandPreparation.Prepared(directory, command, environment, login);
        } catch (InvalidPathException invalid) {
            throw new IOException("The requested executable or working directory is invalid", invalid);
        }
    }

    private static String findLoginShell() throws IOException {
        for (String name : LOGIN_SHELL_BINARIES) {
            Path shell = Path.of(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, name);
            if (Files.isRegularFile(shell) && Files.isExecutable(shell)) return shell.toString();
        }
        throw new IOException("No executable login shell was found in the package prefix");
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
                Files.write(temporary, CommandPreparation.dotenv(buildEnvironment(context, false)).getBytes(StandardCharsets.UTF_8));
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException failure) {
            Logger.logError(LOG_TAG, "Could not publish the shell environment: " + failure.getMessage());
        }
    }
}
