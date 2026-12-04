package com.termux.app;

import android.app.Application;
import android.app.UiModeManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

import com.termux.api.util.ResultReturner;
import com.termux.app.api.TermuxApiCommands;
import com.termux.app.api.file.FileReceiverActivity;
import com.termux.shared.errors.Error;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.crash.TermuxCrashUtils;
import com.termux.shared.termux.file.TermuxFileUtils;
import com.termux.shared.termux.settings.config.ConfigKeys;
import com.termux.shared.termux.settings.config.TermuxConfig;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;
import com.termux.shared.termux.shell.am.TermuxAmSocketServer;

public class TermuxApplication extends Application {

    private static final String LOG_TAG = "TermuxApplication";
    private boolean reloadRunning;
    private boolean reloadAgain;

    public void onCreate() {
        super.onCreate();

        Context context = getApplicationContext();

        // Set crash handler for the app
        TermuxCrashUtils.setDefaultCrashHandler(this);

        // Set log config for the app
        setLogConfig(context);

        Logger.logDebug("Starting Application");
        ResultReturner.setContext(context);

        configureReload(context);

        // Check and create termux files directory. If failed to access it like in case of secondary
        // user or external sd card installation, then don't run files directory related code
        Error error = TermuxFileUtils.isTermuxFilesDirectoryAccessible(this, true, true);
        boolean isTermuxFilesDirectoryAccessible = error == null;
        if (isTermuxFilesDirectoryAccessible) {
            Logger.logInfo(LOG_TAG, "Termux files directory is accessible");

            error = TermuxFileUtils.isAppsTermuxAppDirectoryAccessible(true, true);
            if (error != null) {
                Logger.logErrorExtended(LOG_TAG, "Create apps/termux-app directory failed\n" + error);
                return;
            }

            TermuxApiCommands.install(context);

            // Setup termux-am-socket server
            TermuxAmSocketServer.setupTermuxAmSocketServer(context);
        } else {
            Logger.logErrorExtended(LOG_TAG, "Termux files directory is not accessible\n" + error);
        }

        if (isTermuxFilesDirectoryAccessible) {
            TermuxShellEnvironment.writeEnvironmentToFile(this);
        }
    }

    private void configureReload(Context context) {
        TermuxConfig config = TermuxConfig.get(context);
        final TermuxConfig.Snapshot[] applied = { config.snapshot() };
        applyNightMode(applied[0].get(ConfigKeys.NIGHT_MODE));
        FileReceiverActivity.updateFileReceiverActivityComponentsState(context);
        config.addObserver(() -> {
            TermuxConfig.Snapshot current = config.snapshot();
            TermuxConfig.Snapshot previous = applied[0];
            applied[0] = current;
            Logger.setLogLevel(null, current.get(ConfigKeys.LOG_LEVEL));
            String nightMode = current.get(ConfigKeys.NIGHT_MODE);
            if (!previous.get(ConfigKeys.NIGHT_MODE).equals(nightMode)) applyNightMode(nightMode);
            if (!previous.get(ConfigKeys.FILE_SHARE_DISABLED).equals(current.get(ConfigKeys.FILE_SHARE_DISABLED))
                || !previous.get(ConfigKeys.FILE_VIEW_DISABLED).equals(current.get(ConfigKeys.FILE_VIEW_DISABLED))) {
                FileReceiverActivity.updateFileReceiverActivityComponentsState(context);
            }
        });
        context.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context ignored, Intent intent) {
                if (!"storage".equals(intent.getStringExtra(TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY.EXTRA_RELOAD_STYLE))) {
                    reloadConfiguration(context, config);
                }
            }
        }, new IntentFilter(TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY.ACTION_RELOAD_STYLE), Context.RECEIVER_NOT_EXPORTED);
    }

    private void applyNightMode(String nightMode) {
        int mode;
        if ("true".equals(nightMode)) mode = UiModeManager.MODE_NIGHT_YES;
        else if ("false".equals(nightMode)) mode = UiModeManager.MODE_NIGHT_NO;
        else mode = UiModeManager.MODE_NIGHT_AUTO;
        // AUTO clears the application override so the platform can follow system settings.
        getSystemService(UiModeManager.class).setApplicationNightMode(mode);
    }

    private void reloadConfiguration(Context context, TermuxConfig config) {
        if (reloadRunning) {
            reloadAgain = true;
            return;
        }
        reloadRunning = true;
        config.reloadAsync(update -> {
            reloadRunning = false;
            String diagnostic = update.diagnostic();
            if (diagnostic != null && config.isCurrent(update)) Logger.logErrorAndShowToast(context, LOG_TAG, diagnostic);
            if (reloadAgain) {
                reloadAgain = false;
                reloadConfiguration(context, config);
            }
        });
    }

    public static void setLogConfig(Context context) {
        Logger.setDefaultLogTag(TermuxConstants.TERMUX_APP_NAME);

        // Apply the configured log level without writing the configuration.
        Logger.setLogLevel(null, TermuxConfig.get(context).snapshot().get(ConfigKeys.LOG_LEVEL));
    }

}
