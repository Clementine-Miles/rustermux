package com.termux.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.Resources;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.api.apis.SAFAPI;
import com.termux.api.util.ResultReturner;
import com.termux.app.terminal.SessionRegistry;
import com.termux.app.terminal.SessionRegistry.SessionInfo;
import com.termux.app.terminal.TermuxTerminalSessionActivityClient;
import com.termux.app.terminal.TermuxTerminalSessionServiceClient;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.net.uri.UriUtils;
import com.termux.shared.shell.command.runner.app.AppShell;
import com.termux.shared.termux.settings.config.ConfigKeys;
import com.termux.shared.termux.settings.config.TermuxConfig;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;
import com.termux.shared.termux.shell.TermuxShellUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.shared.logger.Logger;
import com.termux.shared.notification.NotificationUtils;
import com.termux.shared.android.PermissionUtils;
import com.termux.shared.shell.command.ExecutionRequest;
import com.termux.shared.shell.command.ExecutionRequest.Environment;
import com.termux.shared.shell.command.ExecutionRequest.Interaction;
import com.termux.shared.shell.command.ExecutionRequest.Privilege;
import com.termux.shared.termux.shell.command.environment.CommandPreparation;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.process.LaunchSpec;
import com.termux.process.ProcessLaunchException;
import com.termux.process.PtyProcess;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Owns interactive PTYs and internal background commands for the app.
 * The user interacts with the session through {@link TermuxActivity}, but this service may outlive
 * the activity when the user or the system disposes of the activity. In that case the user may
 * restart {@link TermuxActivity} later to yet again access the sessions.
 * <p/>
 * In order to keep both terminal sessions and spawned processes (who may outlive the terminal sessions) alive as long
 * as wanted by the user this service is a foreground service, {@link Service#startForeground(int, Notification)}.
 * <p/>
 * Optionally may hold a wake and a wifi lock, in which case that is shown in the notification - see
 * {@link #buildNotification()}.
 */
public final class TermuxService extends Service {

    /** This service is only bound from inside the same process and never uses IPC. */
    class LocalBinder extends Binder {
        public final TermuxService service = TermuxService.this;
    }

    private final IBinder mBinder = new LocalBinder();

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final SessionRegistry<TerminalSession> sessions = new SessionRegistry<>();
    private final List<AppShell> tasks = new ArrayList<>();
    private final TermuxTerminalSessionServiceClient terminalClient = new TermuxTerminalSessionServiceClient(this);
    private final Runnable configObserver = this::applyCursorStyle;

    public static final int MAX_SESSIONS = 8;
    private static final InteractiveProcessBudget INTERACTIVE_PROCESSES = new InteractiveProcessBudget(MAX_SESSIONS);
    private static final ThreadPoolExecutor TEMP_CLEANUP = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
        new SynchronousQueue<>(), work -> new Thread(work, "Userland temporary file cleanup"));
    private static final int INITIAL_COLUMNS = 80;
    private static final int INITIAL_ROWS = 24;

    private TermuxTerminalSessionActivityClient activityClient;
    private TermuxConfig config;
    private String appliedCursorStyle;
    private boolean activityBound;
    private boolean foreground;

    /** The wake lock and wifi lock are always acquired and released together. */
    private PowerManager.WakeLock mWakeLock;
    private WifiManager.WifiLock mWifiLock;

    /** If the user has executed the {@link TERMUX_SERVICE#ACTION_STOP_SERVICE} intent. */
    boolean mWantsToStop = false;

    private static final String ACTION_SAF_TRANSFER = "com.termux.app.SAF_TRANSFER";
    private int activeSafTransfers;

    public static void startSafTransfer(Context context, Intent source) {
        Intent transfer = new Intent(context, TermuxService.class).setAction(ACTION_SAF_TRANSFER)
            .putExtra("safmethod", source.getStringExtra("safmethod"))
            .putExtra("uri", source.getStringExtra("uri"));
        ResultReturner.copyIntentExtras(source, transfer);
        context.startForegroundService(transfer);
    }

    private static final String LOG_TAG = "TermuxService";

    @Override
    public void onCreate() {
        Logger.logVerbose(LOG_TAG, "onCreate");

        config = TermuxConfig.get(this);
        appliedCursorStyle = config.snapshot().get(ConfigKeys.CURSOR_STYLE);
        config.addObserver(configObserver);

        runStartForeground();
    }

    @SuppressLint("Wakelock")
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Logger.logDebug(LOG_TAG, "onStartCommand");

        // Run again in case service is already started and onCreate() is not called
        runStartForeground();

        String action = null;
        if (intent != null) {
            action = intent.getAction();
        }

        if (action != null) {
            switch (action) {
                case TERMUX_SERVICE.ACTION_STOP_SERVICE:
                    Logger.logDebug(LOG_TAG, "ACTION_STOP_SERVICE intent received");
                    actionStopService();
                    break;
                case TERMUX_SERVICE.ACTION_WAKE_LOCK:
                    Logger.logDebug(LOG_TAG, "ACTION_WAKE_LOCK intent received");
                    actionAcquireWakeLock();
                    break;
                case TERMUX_SERVICE.ACTION_WAKE_UNLOCK:
                    Logger.logDebug(LOG_TAG, "ACTION_WAKE_UNLOCK intent received");
                    actionReleaseWakeLock(true);
                    break;
                case ACTION_SAF_TRANSFER:
                    if (mWantsToStop) {
                        ResultReturner.returnTransferData(intent, out -> { throw new IOException("Terminal service is stopping"); }, () -> {});
                        break;
                    }
                    activeSafTransfers++;
                    SAFAPI.runTransfer(getApplicationContext(), intent, safWorkerCompletion());
                    updateNotification();
                    break;
                case TERMUX_SERVICE.ACTION_SERVICE_EXECUTE:
                    Logger.logDebug(LOG_TAG, "ACTION_SERVICE_EXECUTE intent received");
                    actionServiceExecute(intent);
                    break;
                default:
                    Logger.logError(LOG_TAG, "Invalid action: \"" + action + "\"");
                    break;
            }
        }

        // If this service really do get killed, there is no point restarting it automatically - let the user do on next
        // start of {@link Term):
        return Service.START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        Logger.logVerbose(LOG_TAG, "onDestroy");

        config.removeObserver(configObserver);
        scheduleTemporaryCleanup(config.snapshot().get(ConfigKeys.TMP_CLEANUP_DAYS));

        actionReleaseWakeLock(false);
        if (!mWantsToStop) {
            mWantsToStop = true;
            stopSessions();
        }


        detachActivity(activityClient);
        runStopForeground();
        super.onDestroy();
    }

    private static void scheduleTemporaryCleanup(int days) {
        if (days < 0 || !allProcessWorkIdle()) return;
        try {
            TEMP_CLEANUP.execute(() -> {
                if (allProcessWorkIdle() && hasInitializedPrefix())
                    TermuxShellUtils.cleanTemporaryFilesOnExit(days);
            });
        } catch (RejectedExecutionException alreadyCleaning) {
            Logger.logDebug(LOG_TAG, "Temporary file cleanup already scheduled");
        }
    }

    private static boolean allProcessWorkIdle() {
        return INTERACTIVE_PROCESSES.isIdle() && AppShell.activeCount() == 0 &&
            ResultReturner.activeTransfers() == 0;
    }

    private Runnable safWorkerCompletion() {
        WeakReference<TermuxService> owner = new WeakReference<>(this);
        Handler main = mHandler;
        return () -> main.post(() -> {
            TermuxService service = owner.get();
            if (service != null) {
                service.activeSafTransfers--;
                service.updateNotification();
            }
        });
    }

    @Override
    public IBinder onBind(Intent intent) {
        activityBound = true;
        return mBinder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        activityBound = false;
        detachActivity(activityClient);
        updateNotification();
        return false;
    }

    private void runStartForeground() {
        setupNotificationChannel();
        startForeground(TermuxConstants.TERMUX_APP_NOTIFICATION_ID, buildNotification());
        foreground = true;
    }

    private void runStopForeground() {
        if (!foreground) return;
        stopForeground(STOP_FOREGROUND_REMOVE);
        foreground = false;
    }

    /** Request to stop service. */
    private void requestStopService() {
        Logger.logDebug(LOG_TAG, "Requesting to stop service");
        runStopForeground();
        stopSelf();
    }

    /** Process action to stop service. */
    private void actionStopService() {
        mWantsToStop = true;
        stopSessions();
        if (activityClient != null) activityClient.onServiceStopping();
        detachActivity(activityClient);
        requestStopService();
    }

    /** End interactive sessions while letting detached background commands finish. */
    private void stopSessions() {
        for (SessionInfo session : sessions.snapshot()) {
            TerminalSession terminal = sessions.get(session.id);
            if (terminal == null) continue;
            TerminalSession.Termination outcome = terminal.terminate(true);
            terminal.detachProcessCallbacks();
            if (outcome == TerminalSession.Termination.PERMISSION_DENIED ||
                outcome == TerminalSession.Termination.UNAVAILABLE) {
                Logger.logWarn(LOG_TAG, "Terminal PTY is closing with child termination " + outcome);
            }
        }
        sessions.clear();
        for (AppShell task : tasks) task.detach();
        tasks.clear();
    }

    /** Process action to acquire Power and Wi-Fi WakeLocks. */
    @SuppressLint({"WakelockTimeout", "BatteryLife"})
    private void actionAcquireWakeLock() {
        if (mWakeLock != null) {
            Logger.logDebug(LOG_TAG, "Ignoring acquiring WakeLocks since they are already held");
            return;
        }

        Logger.logDebug(LOG_TAG, "Acquiring WakeLocks");

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TermuxConstants.TERMUX_APP_NAME.toLowerCase() + ":service-wakelock");
        mWakeLock.acquire();

        // http://tools.android.com/tech-docs/lint-in-studio-2-3#TOC-WifiManager-Leak
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        mWifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, TermuxConstants.TERMUX_APP_NAME.toLowerCase());
        mWifiLock.acquire();

        if (!PermissionUtils.checkIfBatteryOptimizationsDisabled(this)) {
            PermissionUtils.requestDisableBatteryOptimizations(this);
        }

        updateNotification();

        Logger.logDebug(LOG_TAG, "WakeLocks acquired successfully");

    }

    /** Process action to release Power and Wi-Fi WakeLocks. */
    private void actionReleaseWakeLock(boolean updateNotification) {
        if (mWakeLock == null && mWifiLock == null) {
            Logger.logDebug(LOG_TAG, "Ignoring releasing WakeLocks since none are already held");
            return;
        }

        Logger.logDebug(LOG_TAG, "Releasing WakeLocks");

        if (mWakeLock != null) {
            mWakeLock.release();
            mWakeLock = null;
        }

        if (mWifiLock != null) {
            mWifiLock.release();
            mWifiLock = null;
        }

        if (updateNotification)
            updateNotification();

        Logger.logDebug(LOG_TAG, "WakeLocks released successfully");
    }

    /** Start a command requested by an internal file, notification, or scheduling action. */
    private void actionServiceExecute(Intent intent) {
        if (!hasInitializedPrefix()) {
            Logger.logErrorAndShowToast(this, LOG_TAG, getString(R.string.command_requires_bootstrap));
            updateNotification();
            return;
        }
        boolean background = intent.getBooleanExtra(TERMUX_SERVICE.EXTRA_BACKGROUND, false);
        String directory = intent.getStringExtra(TERMUX_SERVICE.EXTRA_WORKDIR);
        ExecutionRequest request = new ExecutionRequest(background ? Interaction.PROCESS : Interaction.PTY,
            Environment.USERLAND, Privilege.APPLICATION,
            intent.getData() == null ? null : UriUtils.getUriFilePathWithFragment(intent.getData()),
            IntentUtils.getStringArrayExtraIfSet(intent, TERMUX_SERVICE.EXTRA_ARGUMENTS, null),
            directory == null && !background ? defaultWorkingDirectory() : directory, Map.of());

        if (background) startBackground(request);
        else if (!startTerminal(request, null, this::startTermuxActivity) && !mWantsToStop)
            Logger.showToast(this, getString(R.string.msg_max_terminals_reached), true);
    }

    private static boolean hasInitializedPrefix() {
        try {
            return BootstrapInstallation.inspect(TermuxConstants.TERMUX_PREFIX_DIR.toPath())
                == BootstrapInstallation.State.INITIALIZED;
        } catch (IOException failure) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Could not inspect the package environment", failure);
            return false;
        }
    }

    private void startBackground(ExecutionRequest request) {
        if (mWantsToStop) return;
        WeakReference<TermuxService> owner = new WeakReference<>(this);
        Handler main = mHandler;
        AppShell task = AppShell.launch(this, request, (shell, exitCode, startupFailure) -> main.post(() -> {
            TermuxService service = owner.get();
            if (service != null) service.onBackgroundFinished(shell, exitCode, startupFailure);
        }));
        if (task == null) {
            Logger.showToast(this, getString(R.string.background_process_limit), true);
        } else {
            tasks.add(task);
        }
        updateNotification();
    }

    private void onBackgroundFinished(AppShell shell, Integer exitCode, Exception startupFailure) {
        if (!tasks.remove(shell)) return;
        if (startupFailure != null) showLaunchFailure(startupFailure);
        else Logger.logDebug(LOG_TAG, "Background command exited with status " + exitCode);
        updateNotification();
    }

    boolean createSession(ExecutionRequest request) {
        if (request.interaction != Interaction.PTY || request.privilege != Privilege.APPLICATION)
            throw new IllegalArgumentException("The session queue accepts ordinary PTY requests");
        if (request.requiresBootstrap() && request.workingDirectory == null) {
            TerminalSession active = sessions.active(Environment.USERLAND);
            String directory = active == null ? null : active.getCwd();
            request = new ExecutionRequest(request.interaction, request.profile, request.privilege,
                request.executable, request.arguments.toArray(new String[0]),
                directory == null ? defaultWorkingDirectory() : directory, request.environment);
        }
        return startTerminal(request, null, null);
    }

    // Only the positive button of the currently visible Activity calls this method.
    boolean openAuthorizedRootSession(TermuxActivity activity, DialogInterface confirmation) {
        if (!activity.consumeRootConfirmation(this, confirmation) || mWantsToStop) return false;
        return startTerminal(new ExecutionRequest(Interaction.PTY, Environment.ANDROID,
            Privilege.AUTHORIZED_PROVIDER, null, null, null, Map.of()), null, null);
    }

    private String defaultWorkingDirectory() {
        return config.workingDirectory(config.snapshot().get(ConfigKeys.WORKING_DIRECTORY));
    }

    private boolean startTerminal(ExecutionRequest request, @Nullable String name, @Nullable Runnable onStarted) {
        if (mWantsToStop || sessions.size() >= MAX_SESSIONS) return false;
        Context app = getApplicationContext();
        InteractiveProcessBudget.Lease lease = INTERACTIVE_PROCESSES.tryAcquire();
        if (lease == null) return false;
        TerminalSession previous = getActiveTerminal();
        TerminalSession terminal = new TerminalSession(config.snapshot().get(ConfigKeys.TRANSCRIPT_ROWS), terminalClient);
        sessions.create(terminal.mHandle, name, terminal, request.privilege, request.profile);
        // Initialize the screen before attaching it. Resolution and process startup run off-main.
        terminal.initializeEmulatorAsync(INITIAL_COLUMNS, INITIAL_ROWS, 8, 16, () -> prepareTerminal(app, request), failure -> {
            if (sessions.get(terminal.mHandle) != terminal) return;
            if (failure == null) {
                sessions.started(terminal.mHandle);
                if (!mWantsToStop && onStarted != null) onStarted.run();
            } else {
                boolean wasActive = getActiveTerminal() == terminal;
                sessions.creationFailed(terminal.mHandle);
                if (wasActive && previous != null) sessions.select(previous.mHandle);
                if (!mWantsToStop && !(failure instanceof ProcessLaunchException launch &&
                    launch.getErrno() == android.system.OsConstants.ECANCELED)) showLaunchFailure(failure);
            }
            if (!mWantsToStop) {
                notifySessionsChanged();
                updateNotification();
            }
        }, lease::close);
        notifySessionsChanged();
        updateNotification();
        return true;
    }

    private static LaunchSpec prepareTerminal(Context app, ExecutionRequest request) throws IOException {
        if (request.privilege == Privilege.AUTHORIZED_PROVIDER) return RootShellProvider.prepare();
        CommandPreparation.Prepared launch = TermuxShellEnvironment.prepare(app, request);
        return launch.nativeLaunch(LaunchSpec.Interaction.PTY);
    }

    private void showLaunchFailure(Exception failure) {
        Logger.logWarn(LOG_TAG, "Could not start command: " + failure.getClass().getSimpleName());
        Logger.showToast(this, getString(R.string.error_starting_session) + " " + failure.getMessage(), true);
    }

    public void onTerminalTransportClosed(@NonNull TerminalSession terminal) {
        if (terminal.processSnapshot().child() == PtyProcess.Child.CHILD_REAP_PENDING &&
            sessions.disconnected(terminal.mHandle)) {
            notifySessionsChanged();
            updateNotification();
        }
    }

    public void onTerminalProcessFinished(@NonNull TerminalSession terminal) {
        if (sessions.exited(terminal.mHandle)) {
            if (mWantsToStop) sessions.close(terminal.mHandle);
            else {
                notifySessionsChanged();
                updateNotification();
            }
        }
    }

    @Nullable
    public TerminalSession getTerminal(String id) {
        return sessions.get(id);
    }

    @Nullable
    public TerminalSession getActiveTerminal() {
        return sessions.active();
    }

    @Nullable
    public String getSessionName(String id) {
        return sessions.name(id);
    }

    public List<SessionInfo> getSessions() {
        return sessions.snapshot();
    }

    public void selectSession(String id) {
        if (sessions.select(id)) notifySessionsChanged();
    }

    public void selectNeighbor(int direction) {
        if (sessions.selectNeighbor(direction)) notifySessionsChanged();
    }

    public void moveSession(String id, int direction) {
        if (sessions.move(id, direction)) notifySessionsChanged();
    }

    public void renameSession(String id, String name) {
        String normalized = name.trim();
        if (sessions.rename(id, normalized.isEmpty() ? null : normalized)) notifySessionsChanged();
    }

    public boolean terminateSession(String id) {
        TerminalSession terminal = getTerminal(id);
        if (terminal == null) return false;
        if (sessions.isStarting(id)) {
            TerminalSession.Termination outcome = terminal.terminate(true);
            if (outcome == TerminalSession.Termination.UNAVAILABLE) return false;
            sessions.creationFailed(id);
            terminal.detachProcessCallbacks();
            notifySessionsChanged();
            updateNotification();
            return true;
        }
        if (!sessions.terminating(id)) return false;
        boolean root = sessions.requestsRoot(id);
        TerminalSession.Termination outcome = terminal.terminate(root);
        if (!root && outcome == TerminalSession.Termination.PERMISSION_DENIED) terminal.closeProcessTransport();
        if (outcome == TerminalSession.Termination.PERMISSION_DENIED || root && outcome == TerminalSession.Termination.UNAVAILABLE) {
            Logger.showToast(this, getString(R.string.session_cleanup_pending), true);
        } else if (outcome != TerminalSession.Termination.ACCEPTED &&
            outcome != TerminalSession.Termination.ALREADY_EXITED &&
            outcome != TerminalSession.Termination.CLEANUP_PENDING) {
            sessions.terminationFailed(id);
            return false;
        }
        notifySessionsChanged();
        return true;
    }

    public boolean canTerminateSession(String id) {
        return sessions.canTerminate(id);
    }

    public boolean canCloseSession(String id) {
        return sessions.canClose(id);
    }

    public void closeSession(String id) {
        TerminalSession terminal = sessions.get(id);
        if (sessions.close(id)) {
            if (terminal != null) terminal.detachProcessCallbacks();
            notifySessionsChanged();
            updateNotification();
        }
    }

    private void notifySessionsChanged() {
        if (activityClient != null) activityClient.onSessionsChanged();
    }

    /** Open the terminal after an internal command when background launches are permitted. */
    private void startTermuxActivity() {
        if (PermissionUtils.validateDisplayOverOtherAppsPermission(this, true)) {
            TermuxActivity.startTermuxActivity(this);
        } else {
            Logger.showToast(this, getString(R.string.error_display_over_other_apps_permission_not_granted_to_start_terminal), true);
        }
    }





    public void attachActivity(TermuxTerminalSessionActivityClient client) {
        activityClient = client;
        terminalClient.setObserver(client);
        updateNotification();
    }

    public void detachActivity(TermuxTerminalSessionActivityClient client) {
        if (activityClient == client) {
            activityClient = null;
            terminalClient.setObserver(null);
        }
    }

    public Integer getCursorStyle() {
        switch (config.snapshot().get(ConfigKeys.CURSOR_STYLE)) {
            case "underline": return TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE;
            case "bar": return TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR;
            default: return TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK;
        }
    }

    private void applyCursorStyle() {
        String cursorStyle = config.snapshot().get(ConfigKeys.CURSOR_STYLE);
        if (cursorStyle.equals(appliedCursorStyle)) return;
        appliedCursorStyle = cursorStyle;
        for (SessionInfo info : sessions.snapshot()) {
            TerminalSession session = sessions.get(info.id);
            if (session != null && session.getEmulator() != null) session.getEmulator().setCursorStyle();
        }
        TerminalSession active = sessions.active();
        if (active != null) terminalClient.onTextChanged(active);
    }

    private Notification buildNotification() {
        Resources res = getResources();

        // Set pending intent to be launched when notification is clicked
        Intent notificationIntent = TermuxActivity.newInstance(this);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, notificationIntent, PendingIntent.FLAG_IMMUTABLE);


        // Set notification text
        int sessionCount = sessions.size();
        int taskCount = tasks.size() + activeSafTransfers;
        String notificationText = sessionCount + " session" + (sessionCount == 1 ? "" : "s");
        if (taskCount > 0) {
            notificationText += ", " + taskCount + " task" + (taskCount == 1 ? "" : "s");
        }

        final boolean wakeLockHeld = mWakeLock != null;
        if (wakeLockHeld) notificationText += " (wake lock held)";


        // Set notification priority
        // If holding a wake or wifi lock consider the notification of high priority since it's using power,
        // otherwise use a low priority
        int priority = (wakeLockHeld) ? Notification.PRIORITY_HIGH : Notification.PRIORITY_LOW;


        // Build the notification
        Notification.Builder builder =  NotificationUtils.geNotificationBuilder(this,
            TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_ID, priority,
            TermuxConstants.TERMUX_APP_NAME, notificationText, null,
            contentIntent, null, NotificationUtils.NOTIFICATION_MODE_SILENT);
        if (builder == null)  return null;

        // No need to show a timestamp:
        builder.setShowWhen(false);

        // Set notification icon
        builder.setSmallIcon(R.drawable.ic_service_notification);

        // Set background color for small notification icon
        builder.setColor(0xFF607D8B);

        // TermuxSessions are always ongoing
        builder.setOngoing(true);


        // Set Exit button action
        Intent exitIntent = new Intent(this, TermuxService.class).setAction(TERMUX_SERVICE.ACTION_STOP_SERVICE);
        builder.addAction(android.R.drawable.ic_delete, res.getString(R.string.notification_action_exit), PendingIntent.getService(this, 0, exitIntent, PendingIntent.FLAG_IMMUTABLE));


        // Set Wakelock button actions
        String newWakeAction = wakeLockHeld ? TERMUX_SERVICE.ACTION_WAKE_UNLOCK : TERMUX_SERVICE.ACTION_WAKE_LOCK;
        Intent toggleWakeLockIntent = new Intent(this, TermuxService.class).setAction(newWakeAction);
        String actionTitle = res.getString(wakeLockHeld ? R.string.notification_action_wake_unlock : R.string.notification_action_wake_lock);
        int actionIcon = wakeLockHeld ? android.R.drawable.ic_lock_idle_lock : android.R.drawable.ic_lock_lock;
        builder.addAction(actionIcon, actionTitle, PendingIntent.getService(this, 0, toggleWakeLockIntent, PendingIntent.FLAG_IMMUTABLE));


        return builder.build();
    }

    private void setupNotificationChannel() {
        NotificationUtils.setupNotificationChannel(this, TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_ID,
            TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
    }

    /** The empty UI can stay bound without a foreground notification. */
    private void updateNotification() {
        if (mWantsToStop) return;
        if (mWakeLock == null && sessions.size() == 0 && tasks.isEmpty() && activeSafTransfers == 0) {
            if (activityBound) runStopForeground();
            else requestStopService();
        } else if (!foreground) {
            runStartForeground();
        } else {
            getSystemService(NotificationManager.class).notify(TermuxConstants.TERMUX_APP_NOTIFICATION_ID, buildNotification());
        }
    }

    public boolean wantsToStop() {
        return mWantsToStop;
    }

}
