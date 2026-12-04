package com.termux.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.view.ContextMenu;
import android.view.ContextMenu.ContextMenuInfo;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import com.termux.R;
import com.termux.app.terminal.SessionRegistry.SessionInfo;
import com.termux.app.TermuxInstaller.BootstrapState;
import com.termux.shared.shell.command.ExecutionRequest;
import com.termux.shared.shell.command.ExecutionRequest.Environment;
import com.termux.shared.shell.command.ExecutionRequest.Privilege;
import com.termux.app.terminal.SessionTabs;
import com.termux.app.terminal.TermuxActivityRootView;
import com.termux.app.terminal.TermuxTerminalSessionActivityClient;
import com.termux.app.terminal.io.TermuxTerminalExtraKeys;
import com.termux.shared.diagnostics.DiagnosticActivity;
import com.termux.shared.activity.ActivityUtils;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.android.PermissionUtils;
import com.termux.shared.data.DataUtils;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY;
import com.termux.app.activities.SettingsActivity;
import com.termux.shared.termux.crash.TermuxCrashUtils;
import com.termux.shared.termux.settings.config.ConfigKeys;
import com.termux.shared.termux.settings.config.SessionShortcut;
import com.termux.shared.termux.settings.config.TermuxConfig;
import com.termux.app.terminal.io.FullScreenWorkAround;
import com.termux.app.ui.AppIcons;
import com.termux.app.ui.TerminalScreen;
import com.termux.app.terminal.TermuxTerminalViewClient;
import com.termux.shared.termux.extrakeys.ExtraKeysView;
import com.termux.shared.termux.interact.TextInputDialogUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.view.ViewUtils;
import com.termux.shared.view.UiColors;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * A terminal emulator activity.
 * <p/>
 * See
 * <ul>
 * <li>http://www.mongrel-phones.com.au/default/how_to_make_a_local_service_and_bind_to_it_in_android</li>
 * <li>https://code.google.com/p/android/issues/detail?id=6426</li>
 * </ul>
 * about memory leaks.
 */
public final class TermuxActivity extends Activity implements ServiceConnection {

    /**
     * The connection to the {@link TermuxService}. Requested in {@link #onCreate(Bundle)} with a call to
     * {@link #bindService(Intent, ServiceConnection, int)}, and obtained and stored in
     * {@link #onServiceConnected(ComponentName, IBinder)}.
     */
    TermuxService mTermuxService;

    /**
     * The {@link TerminalView} shown in  {@link TermuxActivity} that displays the terminal.
     */
    TerminalView mTerminalView;

    /**
     *  The {@link TerminalViewClient} interface implementation to allow for communication between
     *  {@link TerminalView} and {@link TermuxActivity}.
     */
    TermuxTerminalViewClient mTermuxTerminalViewClient;

    /**
     *  The {@link TerminalSessionClient} interface implementation to allow for communication between
     *  {@link TerminalSession} and {@link TermuxActivity}.
     */
    TermuxTerminalSessionActivityClient mTermuxTerminalSessionActivityClient;


    /**
     * The root view of the {@link TermuxActivity}.
     */
    TermuxActivityRootView mTermuxActivityRootView;

    private TerminalScreen mScreen;
    private UiColors mUiColors;

    /**
     * The space at the bottom of {@link @mTermuxActivityRootView} of the {@link TermuxActivity}.
     */
    View mTermuxActivityBottomSpaceView;

    /**
     * The terminal extra keys view.
     */
    ExtraKeysView mExtraKeysView;

    /**
     * The client for the {@link #mExtraKeysView}.
     */
    TermuxTerminalExtraKeys mTermuxTerminalExtraKeys;

    private SessionTabs mSessionTabs;
    private TextView mEmptySessionsMessage;
    private SessionLaunchRequests mSessionRequests;
    private final Runnable mBootstrapObserver = this::startRequestedSessions;
    private boolean mServiceBound;
    private boolean mPreviousProcessHadSessions;
    private boolean mSessionControl;
    private Boolean mTabBarOverride;
    private TermuxConfig mConfig;
    private TermuxConfig.Snapshot mAppliedConfig;
    private final Runnable mConfigObserver = this::applyConfiguration;
    private long mAppliedReloadGeneration;
    private FullScreenWorkAround mFullScreenWorkAround;
    private boolean mInsetListenerRegistered;
    private PopupMenu mSessionMenu;
    private final Set<Integer> mAcceptedControlKeys = new HashSet<>();
    private final EnumMap<SessionAction, SessionShortcut> mSessionShortcuts = new EnumMap<>(SessionAction.class);

    private enum SessionAction {
        TOGGLE(ConfigKeys.SHORTCUT_TOGGLE_CONTROL),
        CREATE(ConfigKeys.SHORTCUT_CREATE),
        PREVIOUS(ConfigKeys.SHORTCUT_PREVIOUS),
        NEXT(ConfigKeys.SHORTCUT_NEXT),
        RENAME(ConfigKeys.SHORTCUT_RENAME),
        TERMINATE(ConfigKeys.SHORTCUT_TERMINATE),
        CLOSE(ConfigKeys.SHORTCUT_CLOSE),
        MOVE_LEFT(ConfigKeys.SHORTCUT_MOVE_LEFT),
        MOVE_RIGHT(ConfigKeys.SHORTCUT_MOVE_RIGHT),
        TAB_BAR(ConfigKeys.SHORTCUT_TOGGLE_TAB_BAR);

        final ConfigKeys.Key<String> key;

        SessionAction(ConfigKeys.Key<String> key) {
            this.key = key;
        }
    }

    /**
     * The {@link TermuxActivity} broadcast receiver for various things like terminal style configuration changes.
     */
    private final BroadcastReceiver mTermuxActivityBroadcastReceiver = new TermuxActivityBroadcastReceiver();

    /**
     * The last toast shown, used cancel current toast before showing new in {@link #showToast(String, boolean)}.
     */
    Toast mLastToast;

    /** Visibility controls rendering. Consent for privileged actions also requires a resumed Activity. */
    private boolean mIsVisible;
    private boolean mIsResumed;

    /**
     * If onResume() was called after onCreate().
     */
    private boolean mIsOnResumeAfterOnCreate = false;

    /**
     * If activity was restarted like due to call to {@link #recreate()} after receiving
     * {@link TERMUX_ACTIVITY#ACTION_RELOAD_STYLE}, system dark night mode was changed or activity
     * was killed by android.
     */
    private boolean mIsActivityRecreated = false;

    /**
     * The {@link TermuxActivity} is in an invalid state and must not be run.
     */
    private boolean mIsInvalidState;

    private int mNavBarHeight;

    private float mTerminalToolbarDefaultHeight;


    private static final int CONTEXT_MENU_SELECT_URL_ID = 0;
    private static final int CONTEXT_MENU_SHARE_TRANSCRIPT_ID = 1;
    private static final int CONTEXT_MENU_SHARE_SELECTED_TEXT = 10;
    private static final int CONTEXT_MENU_AUTOFILL_USERNAME = 11;
    private static final int CONTEXT_MENU_AUTOFILL_PASSWORD = 2;
    private static final int CONTEXT_MENU_DIAGNOSTICS_ID = 9;

    private static final int REQUEST_SETTINGS = 100;
    private static final int CONTEXT_MENU_COMPOSE_TEXT_ID = 12;
    private static final int CONTEXT_MENU_SHOW_CONTROLS_ID = 13;
    private static final String ARG_INITIAL_SESSION = "initial_session";
    private static final String ARG_SESSION_REQUESTS = "session_requests";
    private static final String ARG_PROCESS = "session_process";
    private static final String ARG_HAD_SESSIONS = "had_sessions";
    private static final String PROCESS_MARKER = UUID.randomUUID().toString();

    private static final String LOG_TAG = "TermuxActivity";

    @Override
    public void onCreate(Bundle savedInstanceState) {
        Logger.logDebug(LOG_TAG, "onCreate");
        mIsOnResumeAfterOnCreate = true;

        mIsActivityRecreated = savedInstanceState != null;
        if (savedInstanceState == null) {
            Environment shortcut = shortcutEnvironment(getIntent());
            mSessionRequests = new SessionLaunchRequests(shortcut == null, null);
            if (shortcut != null) queueSession(shortcut);
        } else {
            mSessionRequests = new SessionLaunchRequests(savedInstanceState.getBoolean(ARG_INITIAL_SESSION),
                savedInstanceState.getStringArray(ARG_SESSION_REQUESTS));
            String previousProcess = savedInstanceState.getString(ARG_PROCESS);
            mPreviousProcessHadSessions = previousProcess != null && !PROCESS_MARKER.equals(previousProcess)
                && savedInstanceState.getBoolean(ARG_HAD_SESSIONS);
        }

        mConfig = TermuxConfig.get(this);
        TermuxConfig.Update config = mConfig.state();
        mAppliedConfig = config.snapshot();
        mAppliedReloadGeneration = config.reloadGeneration();
        loadSessionShortcuts(configuration());

        super.onCreate(savedInstanceState);

        mScreen = new TerminalScreen(this);
        setContentView(mScreen.root);
        refreshControlAppearance();

        setMargins();

        mTermuxActivityRootView = mScreen.root;
        mTermuxActivityRootView.setActivity(this);
        mTermuxActivityBottomSpaceView = mScreen.bottomInset;

        View content = findViewById(android.R.id.content);
        content.setOnApplyWindowInsetsListener((v, insets) -> {
            mNavBarHeight = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
            return insets;
        });

        setTermuxTerminalViewAndClients();

        setExtraKeys();
        setTerminalControls();
        applyWindowConfiguration();

        registerForContextMenu(mTerminalView);

        try {
            // Start the {@link TermuxService} and make it run regardless of who is bound to it
            Intent serviceIntent = new Intent(this, TermuxService.class);
            startService(serviceIntent);

            // Attempt to bind to the service, this will call the {@link #onServiceConnected(ComponentName, IBinder)}
            // callback if it succeeds.
            mServiceBound = bindService(serviceIntent, this, Context.BIND_AUTO_CREATE);
            if (!mServiceBound)
                throw new RuntimeException("bindService() failed");
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG,"TermuxActivity failed to start TermuxService", e);
            Logger.showToast(this,
                getString(e.getMessage() != null && e.getMessage().contains("app is in background") ?
                    R.string.error_termux_service_start_failed_bg : R.string.error_termux_service_start_failed_general),
                true);
            mIsInvalidState = true;
            return;
        }

    }

    @Override
    public void onStart() {
        super.onStart();

        Logger.logDebug(LOG_TAG, "onStart");

        if (mIsInvalidState) return;

        mIsVisible = true;
        mConfig.addObserver(mConfigObserver);
        TermuxInstaller.addBootstrapObserver(mBootstrapObserver);
        applyConfiguration();

        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.onStart();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onStart();
        updateKeyboardInsetsListener();

        registerTermuxActivityBroadcastReceiver();
        startRequestedSessions();
    }

    @Override
    public void onResume() {
        super.onResume();

        Logger.logVerbose(LOG_TAG, "onResume");

        if (mIsInvalidState) return;

        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.onResume();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onResume();

        // Show a notification if the previous run left a crash log.
        TermuxCrashUtils.notifyLastCrash(this);

        mIsOnResumeAfterOnCreate = false;
        mIsResumed = true;
    }

    @Override
    protected void onPause() {
        mIsResumed = false;
        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.revokeOsc52ClipboardRequest();
        if (mRootConfirmation != null) {
            mRootConfirmation.dismiss();
            mRootConfirmation = null;
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();

        Logger.logDebug(LOG_TAG, "onStop");

        if (mIsInvalidState) return;

        mIsVisible = false;
        mConfig.removeObserver(mConfigObserver);
        TermuxInstaller.removeBootstrapObserver(mBootstrapObserver);

        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.onStop();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onStop();

        updateKeyboardInsetsListener();

        unregisterTermuxActivityBroadcastReceiver();
        if (mSessionMenu != null) mSessionMenu.dismiss();
        mAcceptedControlKeys.clear();
        setSessionControl(false);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();

        Logger.logDebug(LOG_TAG, "onDestroy");

        if (mFullScreenWorkAround != null) mFullScreenWorkAround.remove();
        if (mIsInvalidState) return;

        if (mTermuxService != null) {
            mTermuxService.detachActivity(mTermuxTerminalSessionActivityClient);
            mTermuxService = null;
        }
        if (mServiceBound) {
            unbindService(this);
            mServiceBound = false;
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean(ARG_INITIAL_SESSION, mSessionRequests.hasInitial());
        state.putStringArray(ARG_SESSION_REQUESTS, mSessionRequests.savedRequests());
        state.putString(ARG_PROCESS, PROCESS_MARKER);
        state.putBoolean(ARG_HAD_SESSIONS, mTermuxService != null && mTermuxService.getActiveTerminal() != null);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        Environment shortcut = shortcutEnvironment(intent);
        if (shortcut != null) requestNewSession(shortcut);
    }

    @Nullable
    private static Environment shortcutEnvironment(@Nullable Intent intent) {
        if (intent == null) return null;
        String action = intent.getAction();
        if (TERMUX_ACTIVITY.ACTION_OPEN_NATIVE_SHELL.equals(action)) return Environment.ANDROID;
        return Intent.ACTION_RUN.equals(action) ? Environment.USERLAND : null;
    }

    @Override
    public void onServiceConnected(ComponentName componentName, IBinder service) {
        mTermuxService = ((TermuxService.LocalBinder) service).service;
        mTermuxTerminalSessionActivityClient.onServiceConnected();
        mTermuxService.attachActivity(mTermuxTerminalSessionActivityClient);
        mTermuxTerminalSessionActivityClient.onSessionsChanged();
        startRequestedSessions();
    }

    private void requestNewSession(Environment environment) {
        queueSession(environment);
        startRequestedSessions();
    }

    private void queueSession(Environment environment) {
        BootstrapState bootstrap = TermuxInstaller.bootstrapState();
        if (bootstrap == BootstrapState.FAILED) mSessionRequests.bootstrapFailed();
        if (!mSessionRequests.add(environment)) {
            showSessionLimit();
        } else if (environment == Environment.USERLAND && bootstrap == BootstrapState.FAILED) {
            TermuxInstaller.startBootstrap(this);
        }
    }

    private void showSessionLimit() {
        if (isFinishing() || isDestroyed()) return;
        Logger.showToast(this, getString(R.string.msg_max_terminals_reached), true);
    }

    private void startRequestedSessions() {
        if (mTermuxService == null || !mIsVisible || isFinishing() || isDestroyed()) return;
        BootstrapState bootstrap = TermuxInstaller.bootstrapState();
        if (bootstrap == BootstrapState.FAILED) mSessionRequests.bootstrapFailed();
        ExecutionRequest request;
        while ((request = mSessionRequests.poll(mTermuxService.getActiveTerminal() != null, bootstrap == BootstrapState.READY)) != null) {
            if (mTermuxService.getSessions().size() >= TermuxService.MAX_SESSIONS) {
                mSessionRequests.clear();
                showSessionLimit();
                return;
            }
            if (!mTermuxService.createSession(request)) {
                if (!mTermuxService.wantsToStop()) showSessionLimit();
                return;
            }
            if (mTermuxService.getActiveTerminal() != null) mTerminalView.requestFocus();
        }
        if (mSessionRequests.needsBootstrap() && bootstrap == BootstrapState.UNAVAILABLE) {
            TermuxInstaller.startBootstrap(this);
        }
    }

    private AlertDialog mRootConfirmation;

    private void confirmRootShell() {
        if (!mIsResumed || mTermuxService == null || mRootConfirmation != null) return;
        TermuxService authorizedService = mTermuxService;
        AlertDialog confirmation = new AlertDialog.Builder(this).setTitle(R.string.action_new_root_session)
            .setMessage(R.string.confirm_root_session)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.action_new_root_session, (dialog, which) -> {
                if (isCurrentRootConfirmation(authorizedService, dialog) &&
                    !authorizedService.openAuthorizedRootSession(this, dialog) && !authorizedService.wantsToStop())
                    showSessionLimit();
            }).create();
        mRootConfirmation = confirmation;
        confirmation.setOnDismissListener(dialog -> {
            if (mRootConfirmation == dialog) mRootConfirmation = null;
        });
        confirmation.show();
    }

    private boolean isCurrentRootConfirmation(TermuxService service, DialogInterface confirmation) {
        return isResumedForTerminalActions() && mTermuxService == service && mRootConfirmation != null &&
            mRootConfirmation == confirmation && mRootConfirmation.isShowing();
    }

    boolean consumeRootConfirmation(TermuxService service, DialogInterface confirmation) {
        if (!isCurrentRootConfirmation(service, confirmation)) return false;
        mRootConfirmation = null;
        return true;
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        Logger.logDebug(LOG_TAG, "onServiceDisconnected");

        mTermuxService = null;
        mTermuxTerminalSessionActivityClient.onSessionsChanged();
    }






    public TermuxConfig.Snapshot configuration() {
        return mAppliedConfig;
    }

    private void setMargins() {
        TermuxConfig.Snapshot config = configuration();
        int horizontal = config.get(ConfigKeys.MARGIN_HORIZONTAL);
        int vertical = config.get(ConfigKeys.MARGIN_VERTICAL);
        ViewUtils.setLayoutMarginsInDp(mScreen.terminalContainer, horizontal, vertical, horizontal, vertical);
    }

    private void applyWindowConfiguration() {
        TermuxConfig.Snapshot config = configuration();
        int flag = WindowManager.LayoutParams.FLAG_FULLSCREEN;
        boolean fullscreen = config.get(ConfigKeys.FULL_SCREEN);
        getWindow().setFlags(fullscreen ? flag : 0, flag);
        boolean workaround = fullscreen && config.get(ConfigKeys.FULL_SCREEN_WORKAROUND);
        if (workaround && mFullScreenWorkAround == null) {
            mFullScreenWorkAround = FullScreenWorkAround.apply(this);
        } else if (!workaround && mFullScreenWorkAround != null) {
            mFullScreenWorkAround.remove();
            mFullScreenWorkAround = null;
        }
        updateKeyboardInsetsListener();
        mTermuxActivityRootView.requestApplyInsets();
    }

    private void updateKeyboardInsetsListener() {
        boolean enabled = mIsVisible && mFullScreenWorkAround == null
            && configuration().get(ConfigKeys.KEYBOARD_MARGIN);
        if (enabled == mInsetListenerRegistered) return;
        if (enabled) {
            mTermuxActivityRootView.getViewTreeObserver().addOnGlobalLayoutListener(mTermuxActivityRootView);
        } else {
            mTermuxActivityRootView.getViewTreeObserver().removeOnGlobalLayoutListener(mTermuxActivityRootView);
            mTermuxActivityRootView.resetKeyboardMargin();
        }
        mInsetListenerRegistered = enabled;
    }

    private void setTermuxTerminalViewAndClients() {
        // Set termux terminal view and session clients
        mTermuxTerminalSessionActivityClient = new TermuxTerminalSessionActivityClient(this);
        mTermuxTerminalViewClient = new TermuxTerminalViewClient(this, mTermuxTerminalSessionActivityClient);

        // Set termux terminal view
        mTerminalView = mScreen.terminal;
        mTerminalView.setTerminalViewClient(mTermuxTerminalViewClient);

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onCreate();
    }

    private void setExtraKeys() {
        mExtraKeysView = mScreen.extraKeys;
        mTerminalToolbarDefaultHeight = mExtraKeysView.getLayoutParams().height;
        mTermuxTerminalExtraKeys = new TermuxTerminalExtraKeys(this, mTerminalView,
            mTermuxTerminalViewClient, mTermuxTerminalSessionActivityClient);
        mExtraKeysView.setExtraKeysViewClient(mTermuxTerminalExtraKeys);
        reloadExtraKeys();
        updateExtraKeysVisibility();
    }

    private void reloadExtraKeys() {
        mTermuxTerminalExtraKeys.reloadExtraKeys();
        mExtraKeysView.setButtonTextAllCaps(configuration().get(ConfigKeys.EXTRA_KEYS_ALL_CAPS));
        mExtraKeysView.reload(mTermuxTerminalExtraKeys.getExtraKeysInfo());
        int rows = mTermuxTerminalExtraKeys.getExtraKeysInfo() == null ? 0 :
            mTermuxTerminalExtraKeys.getExtraKeysInfo().getMatrix().length;
        ViewGroup.LayoutParams layoutParams = mExtraKeysView.getLayoutParams();
        layoutParams.height = Math.round(mTerminalToolbarDefaultHeight * rows * configuration().get(ConfigKeys.EXTRA_KEYS_HEIGHT).floatValue());
        mExtraKeysView.setLayoutParams(layoutParams);
    }

    private void updateExtraKeysVisibility() {
        mExtraKeysView.setVisibility(configuration().get(ConfigKeys.SHOW_EXTRA_KEYS) && mTerminalView.getVisibility() == View.VISIBLE ? View.VISIBLE : View.GONE);
    }

    public void toggleExtraKeys() {
        boolean current = configuration().get(ConfigKeys.SHOW_EXTRA_KEYS);
        mConfig.setAsync(ConfigKeys.SHOW_EXTRA_KEYS, current, !current, update -> {
            if (!update.succeeded() && !isDestroyed() && mConfig.isCurrent(update)) reportConfigError(update.diagnostic());
        });
    }

    private void refreshControlAppearance() {
        mUiColors = UiColors.resolve(this, configuration());
        mScreen.setColors(mUiColors);
        if (mEmptySessionsMessage != null) mEmptySessionsMessage.setTextColor(mUiColors.foreground);
        AppIcons.apply(mScreen.keyboardButton, AppIcons.Icon.KEYBOARD, getText(R.string.action_toggle_soft_keyboard));
        AppIcons.apply(mScreen.settingsButton, AppIcons.Icon.SETTINGS, getText(R.string.action_open_settings));
    }

    private void setTerminalControls() {
        mSessionTabs = new SessionTabs(this, () -> requestNewSession(Environment.USERLAND),
            () -> setSessionControl(!mSessionControl), view -> {
                showSessionMenu();
                return true;
            }, id -> {
                if (mTermuxService != null) mTermuxService.selectSession(id);
                mTerminalView.requestFocus();
            }, this::showSessionActions);
        mScreen.setSessionTabs(mSessionTabs);

        mEmptySessionsMessage = new TextView(this);
        mEmptySessionsMessage.setText(R.string.no_terminal_sessions);
        mEmptySessionsMessage.setTextColor(mUiColors.foreground);
        mEmptySessionsMessage.setGravity(Gravity.CENTER);
        mScreen.terminalContainer.addView(mEmptySessionsMessage, 0,
            new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        termuxSessionListNotifyUpdated();

        Button keyboard = mScreen.keyboardButton;
        keyboard.setOnClickListener(view -> mTermuxTerminalViewClient.onToggleSoftKeyboardRequest());

        Button settings = mScreen.settingsButton;
        settings.setOnClickListener(view -> startActivityForResult(new Intent(this, SettingsActivity.class), REQUEST_SETTINGS));
        mTerminalView.requestFocus();
    }

    public void showSessionMenu() {
        if (mSessionTabs == null || mSessionMenu != null) return;
        if (!showsSessionTabs()) setSessionControl(true);
        PopupMenu menu = new PopupMenu(this, mSessionTabs.modeAnchor());
        mSessionMenu = menu;
        menu.setOnDismissListener(popup -> mSessionMenu = null);
        addSessionMenuItem(menu, R.string.action_new_session, () -> requestNewSession(Environment.USERLAND));
        addSessionMenuItem(menu, R.string.action_new_native_session, () -> requestNewSession(Environment.ANDROID));
        addSessionMenuItem(menu, R.string.action_new_root_session, this::confirmRootShell);
        if (mSessionRequests.needsBootstrap())
            addSessionMenuItem(menu, R.string.action_cancel_pending_sessions, mSessionRequests::clear);
        addSessionMenuItem(menu, showsSessionTabs() ? R.string.action_hide_session_tabs : R.string.action_show_session_tabs,
            this::toggleSessionTabs);

        if (mTermuxService != null) {
            for (SessionInfo info : mTermuxService.getSessions()) {
                String name = info.name == null ? getString(R.string.unnamed_session, info.number) : info.name;
                menu.getMenu().add(labelSession(info, name)).setOnMenuItemClickListener(item -> {
                    if (mTermuxService != null && mTermuxService.getTerminal(info.id) != null) {
                        mTermuxService.selectSession(info.id);
                        if (info.active) showSessionActions(info.id);
                    }
                    return true;
                });
            }
        }
        menu.show();
    }

    private void showSessionActions(String id) {
        TerminalSession terminal = mTermuxService == null ? null : mTermuxService.getTerminal(id);
        if (terminal == null) return;
        boolean canTerminate = mTermuxService.canTerminateSession(id);
        boolean canClose = mTermuxService.canCloseSession(id);
        CharSequence[] actions = {getText(R.string.title_rename_session), getText(R.string.action_move_session_left),
            getText(R.string.action_move_session_right), getText(R.string.action_reset_terminal)};
        if (canTerminate || canClose) {
            actions = Arrays.copyOf(actions, actions.length + 1);
            actions[actions.length - 1] = getText(canTerminate ? R.string.action_terminate_session : R.string.action_close_session);
        }
        new AlertDialog.Builder(this).setTitle(R.string.action_manage_session).setItems(actions, (dialog, index) -> {
            if (mTermuxService == null || mTermuxService.getTerminal(id) == null) return;
            switch (index) {
                case 0: mTermuxTerminalSessionActivityClient.renameSession(terminal); break;
                case 1: mTermuxService.moveSession(id, -1); break;
                case 2: mTermuxService.moveSession(id, 1); break;
                case 3: onResetTerminalSession(terminal); break;
                case 4:
                    if (mTermuxService.canTerminateSession(id)) showKillSessionDialog(terminal);
                    else if (mTermuxService.canCloseSession(id)) mTermuxService.closeSession(id);
                    break;
            }
        }).show();
    }

    private String labelSession(SessionInfo info, String name) {
        return info.privilege == Privilege.AUTHORIZED_PROVIDER
            ? getString(R.string.root_session_unverified_label, name) : name;
    }

    private void addSessionMenuItem(PopupMenu menu, int title, Runnable action) {
        menu.getMenu().add(title).setOnMenuItemClickListener(item -> {
            action.run();
            return true;
        });
    }

    private boolean showsSessionTabs() {
        return mTabBarOverride == null ? configuration().get(ConfigKeys.SHOW_TAB_BAR) : mTabBarOverride;
    }

    private void toggleSessionTabs() {
        mTabBarOverride = !showsSessionTabs();
        termuxSessionListNotifyUpdated();
    }

    private void loadSessionShortcuts(TermuxConfig.Snapshot config) {
        mSessionShortcuts.clear();
        for (SessionAction action : SessionAction.values()) {
            SessionShortcut shortcut = SessionShortcut.parse(config.get(action.key));
            if (shortcut != null) mSessionShortcuts.put(action, shortcut);
        }
    }

    private void setSessionControl(boolean enabled) {
        if (mSessionControl == enabled) return;
        mSessionControl = enabled;
        termuxSessionListNotifyUpdated();
        if (enabled) showToast(getString(R.string.session_control_help), false);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        if (event.getAction() == KeyEvent.ACTION_UP && mAcceptedControlKeys.remove(key)) return true;
        if (event.getAction() == KeyEvent.ACTION_DOWN && handleSessionControlKey(event)) {
            mAcceptedControlKeys.add(key);
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    public boolean handleSessionControlKey(KeyEvent event) {
        if (mIsInvalidState || !mIsVisible || KeyEvent.isModifierKey(event.getKeyCode()) || event.isSystem()
            && event.getKeyCode() != KeyEvent.KEYCODE_BACK) return false;
        SessionShortcut activation = mSessionShortcuts.get(SessionAction.TOGGLE);
        if (activation != null && activation.matches(event)) {
            if (event.getRepeatCount() == 0) setSessionControl(!mSessionControl);
            return true;
        }
        if (!mSessionControl) return false;

        int key = event.getKeyCode();
        if (key == KeyEvent.KEYCODE_ESCAPE || key == KeyEvent.KEYCODE_BACK) {
            setSessionControl(false);
            return true;
        }
        if (event.getRepeatCount() > 0) return true;
        for (SessionAction action : SessionAction.values()) {
            SessionShortcut shortcut = mSessionShortcuts.get(action);
            if (action != SessionAction.TOGGLE && shortcut != null && shortcut.matches(event)) {
                runSessionAction(action);
                break;
            }
        }
        return true;
    }

    public boolean handleSessionControlCodePoint(int codePoint, boolean control) {
        if (!mSessionControl) return false;
        if (codePoint == 27) {
            setSessionControl(false);
            return true;
        }
        for (SessionAction action : SessionAction.values()) {
            SessionShortcut shortcut = mSessionShortcuts.get(action);
            if (action != SessionAction.TOGGLE && shortcut != null && shortcut.matches(codePoint, control)) {
                runSessionAction(action);
                break;
            }
        }
        return true;
    }

    private void runSessionAction(SessionAction action) {
        if (action == SessionAction.TAB_BAR) {
            toggleSessionTabs();
            return;
        }
        TermuxService service = mTermuxService;
        if (service == null) return;
        TerminalSession active = service.getActiveTerminal();
        switch (action) {
            case CREATE: requestNewSession(Environment.USERLAND); break;
            case PREVIOUS: service.selectNeighbor(-1); break;
            case NEXT: service.selectNeighbor(1); break;
            case RENAME: mTermuxTerminalSessionActivityClient.renameSession(active); break;
            case TERMINATE: if (active != null && service.canTerminateSession(active.mHandle)) showKillSessionDialog(active); break;
            case CLOSE: if (active != null) service.closeSession(active.mHandle); break;
            case MOVE_LEFT: if (active != null) service.moveSession(active.mHandle, -1); break;
            case MOVE_RIGHT: if (active != null) service.moveSession(active.mHandle, 1); break;
            default: break;
        }
    }

    @SuppressLint("MissingSuperCall")
    @Override
    public void onBackPressed() {
        if (mSessionControl) setSessionControl(false);
        else finishActivityIfNotFinishing();
    }

    public void finishActivityIfNotFinishing() {
        // prevent duplicate calls to finish() if called from multiple places
        if (!TermuxActivity.this.isFinishing()) {
            finish();
        }
    }

    /** Show a toast and dismiss the last one if still visible. */
    public void showToast(String text, boolean longDuration) {
        if (text == null || text.isEmpty()) return;
        if (mLastToast != null) mLastToast.cancel();
        mLastToast = Toast.makeText(TermuxActivity.this, text, longDuration ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT);
        mLastToast.setGravity(Gravity.TOP, 0, 0);
        mLastToast.show();
    }



    @Override
    public void onCreateContextMenu(ContextMenu menu, View v, ContextMenuInfo menuInfo) {
        TerminalSession currentSession = getCurrentSession();
        if (currentSession == null) return;

        if (!showsSessionTabs()) {
            menu.add(Menu.NONE, CONTEXT_MENU_SHOW_CONTROLS_ID, Menu.NONE, R.string.action_show_session_tabs);
        }

        boolean autoFillEnabled = mTerminalView.isAutoFillEnabled();

        menu.add(Menu.NONE, CONTEXT_MENU_SELECT_URL_ID, Menu.NONE, R.string.action_select_url);
        menu.add(Menu.NONE, CONTEXT_MENU_SHARE_TRANSCRIPT_ID, Menu.NONE, R.string.action_share_transcript);
        if (!DataUtils.isNullOrEmpty(mTerminalView.getStoredSelectedText()))
            menu.add(Menu.NONE, CONTEXT_MENU_SHARE_SELECTED_TEXT, Menu.NONE, R.string.action_share_selected_text);
        if (autoFillEnabled)
            menu.add(Menu.NONE, CONTEXT_MENU_AUTOFILL_USERNAME, Menu.NONE, R.string.action_autofill_username);
        if (autoFillEnabled)
            menu.add(Menu.NONE, CONTEXT_MENU_AUTOFILL_PASSWORD, Menu.NONE, R.string.action_autofill_password);
        if (currentSession.isRunning()) {
            menu.add(Menu.NONE, CONTEXT_MENU_COMPOSE_TEXT_ID, Menu.NONE, R.string.action_compose_text);
        }
        menu.add(Menu.NONE, CONTEXT_MENU_DIAGNOSTICS_ID, Menu.NONE, R.string.action_diagnostics);
    }

    /** Hook system menu to show context menu instead. */
    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        mTerminalView.showContextMenu();
        return false;
    }

    @Override
    public boolean onContextItemSelected(MenuItem item) {
        TerminalSession session = getCurrentSession();

        switch (item.getItemId()) {
            case CONTEXT_MENU_SHOW_CONTROLS_ID:
                toggleSessionTabs();
                return true;
            case CONTEXT_MENU_SELECT_URL_ID:
                mTermuxTerminalViewClient.showUrlSelection();
                return true;
            case CONTEXT_MENU_SHARE_TRANSCRIPT_ID:
                mTermuxTerminalViewClient.shareSessionTranscript();
                return true;
            case CONTEXT_MENU_SHARE_SELECTED_TEXT:
                mTermuxTerminalViewClient.shareSelectedText();
                return true;
            case CONTEXT_MENU_AUTOFILL_USERNAME:
                mTerminalView.requestAutoFillUsername();
                return true;
            case CONTEXT_MENU_AUTOFILL_PASSWORD:
                mTerminalView.requestAutoFillPassword();
                return true;
            case CONTEXT_MENU_COMPOSE_TEXT_ID:
                if (session != null && session.isRunning()) {
                    TextInputDialogUtils.textInput(this, R.string.action_compose_text, null,
                        R.string.action_send_text, text -> {
                            if (session.isRunning()) session.write(text.isEmpty() ? "\r" : text);
                        }, -1, null, android.R.string.cancel, null, null);
                }
                return true;
            case CONTEXT_MENU_DIAGNOSTICS_ID:
                DiagnosticActivity.open(this);
                return true;
            default:
                return super.onContextItemSelected(item);
        }
    }

    @Override
    public void onContextMenuClosed(Menu menu) {
        super.onContextMenuClosed(menu);
        // onContextMenuClosed() is triggered twice if back button is pressed to dismiss instead of tap for some reason
        mTerminalView.onContextMenuClosed(menu);
    }

    private void showKillSessionDialog(TerminalSession session) {
        if (session == null) return;

        final AlertDialog.Builder b = new AlertDialog.Builder(this);
        b.setIcon(android.R.drawable.ic_dialog_alert);
        b.setMessage(R.string.title_confirm_kill_process);
        b.setPositiveButton(android.R.string.yes, (dialog, id) -> {
            dialog.dismiss();
            if (mTermuxService != null && !mTermuxService.terminateSession(session.mHandle)) {
                showToast(getString(R.string.error_terminating_session), true);
            }
        });
        b.setNegativeButton(android.R.string.no, null);
        b.show();
    }

    private void onResetTerminalSession(TerminalSession session) {
        if (session != null) {
            session.reset();
            showToast(getResources().getString(R.string.msg_terminal_reset), true);

            if (mTermuxTerminalSessionActivityClient != null)
                mTermuxTerminalSessionActivityClient.onResetTerminalSession();
        }
    }

    /** Request the available storage access mode before creating the shell's storage symlinks. */
    public void requestStoragePermission(boolean isPermissionCallback) {
        new Thread() {
            @Override
            public void run() {
                // Do not ask for permission again
                int requestCode = isPermissionCallback ? -1 : PermissionUtils.REQUEST_GRANT_STORAGE_PERMISSION;

                // If permission is granted, then also setup storage symlinks.
                if(PermissionUtils.checkAndRequestLegacyOrManageExternalStoragePermission(
                    TermuxActivity.this, requestCode, !isPermissionCallback)) {
                    if (isPermissionCallback)
                        Logger.logInfoAndShowToast(TermuxActivity.this, LOG_TAG,
                            getString(com.termux.shared.R.string.msg_storage_permission_granted_on_request));

                    TermuxInstaller.setupStorageSymlinks(TermuxActivity.this);
                } else {
                    if (isPermissionCallback)
                        Logger.logInfoAndShowToast(TermuxActivity.this, LOG_TAG,
                            getString(com.termux.shared.R.string.msg_storage_permission_not_granted_on_request));
                }
            }
        }.start();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        Logger.logVerbose(LOG_TAG, "onActivityResult: requestCode: " + requestCode + ", resultCode: "  + resultCode + ", data: "  + IntentUtils.getIntentString(data));
        if (requestCode == PermissionUtils.REQUEST_GRANT_STORAGE_PERMISSION) {
            requestStoragePermission(true);
        }
        if (requestCode == REQUEST_SETTINGS && resultCode == RESULT_OK && !mIsInvalidState) {
            mTabBarOverride = null;
            applyConfiguration();
            termuxSessionListNotifyUpdated();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        Logger.logVerbose(LOG_TAG, "onRequestPermissionsResult: requestCode: " + requestCode + ", permissions: "  + Arrays.toString(permissions) + ", grantResults: "  + Arrays.toString(grantResults));
        if (requestCode == PermissionUtils.REQUEST_GRANT_STORAGE_PERMISSION) {
            requestStoragePermission(true);
        }
    }



    public int getNavBarHeight() {
        return mNavBarHeight;
    }

    public TermuxActivityRootView getTermuxActivityRootView() {
        return mTermuxActivityRootView;
    }

    public View getTermuxActivityBottomSpaceView() {
        return mTermuxActivityBottomSpaceView;
    }

    public ExtraKeysView getExtraKeysView() {
        return mExtraKeysView;
    }

    public void termuxSessionListNotifyUpdated() {
        if (mSessionTabs == null || mEmptySessionsMessage == null) return;
        List<SessionInfo> sessions = mTermuxService == null ? Collections.emptyList() : mTermuxService.getSessions();
        boolean empty = sessions.isEmpty();
        boolean rootActive = sessions.stream().anyMatch(info ->
            info.active && info.privilege == Privilege.AUTHORIZED_PROVIDER);
        boolean controlsVisible = showsSessionTabs() || mSessionControl || empty || rootActive;
        mScreen.setControlsVisible(controlsVisible);
        mSessionTabs.render(sessions, controlsVisible, mSessionControl, mUiColors);
        if (!empty) mPreviousProcessHadSessions = false;
        mEmptySessionsMessage.setText(mPreviousProcessHadSessions ? R.string.sessions_lost_with_process : R.string.no_terminal_sessions);
        mEmptySessionsMessage.setVisibility(empty ? View.VISIBLE : View.GONE);
        mTerminalView.setVisibility(empty ? View.GONE : View.VISIBLE);
        updateExtraKeysVisibility();
    }

    public boolean isResumedForTerminalActions() {
        return mIsResumed && mIsVisible && !isFinishing() && !isDestroyed();
    }

    public boolean isVisible() {
        return mIsVisible;
    }

    public boolean isOnResumeAfterOnCreate() {
        return mIsOnResumeAfterOnCreate;
    }

    public boolean isActivityRecreated() {
        return mIsActivityRecreated;
    }



    public TermuxService getTermuxService() {
        return mTermuxService;
    }

    public TerminalView getTerminalView() {
        return mTerminalView;
    }

    public TermuxTerminalViewClient getTermuxTerminalViewClient() {
        return mTermuxTerminalViewClient;
    }

    public TermuxTerminalSessionActivityClient getTermuxTerminalSessionClient() {
        return mTermuxTerminalSessionActivityClient;
    }

    @Nullable
    public TerminalSession getCurrentSession() {
        if (mTerminalView != null)
            return mTerminalView.getCurrentSession();
        else
            return null;
    }





    private void registerTermuxActivityBroadcastReceiver() {
        IntentFilter intentFilter = new IntentFilter();
        // Shell commands termux-reload-settings and termux-setup-storage use this action.
        intentFilter.addAction(TERMUX_ACTIVITY.ACTION_RELOAD_STYLE);
        intentFilter.addAction(TERMUX_ACTIVITY.ACTION_REQUEST_PERMISSIONS);

        registerReceiver(mTermuxActivityBroadcastReceiver, intentFilter, Context.RECEIVER_NOT_EXPORTED);
    }

    private void unregisterTermuxActivityBroadcastReceiver() {
        unregisterReceiver(mTermuxActivityBroadcastReceiver);
    }

    private void fixTermuxActivityBroadcastReceiverIntent(Intent intent) {
        // The packaged termux-setup-storage command sends the reload action with this extra.
        String extraReloadStyle = intent.getStringExtra(TERMUX_ACTIVITY.EXTRA_RELOAD_STYLE);
        if ("storage".equals(extraReloadStyle)) {
            intent.removeExtra(TERMUX_ACTIVITY.EXTRA_RELOAD_STYLE);
            intent.setAction(TERMUX_ACTIVITY.ACTION_REQUEST_PERMISSIONS);
        }
    }

    class TermuxActivityBroadcastReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;

            if (mIsVisible) {
                fixTermuxActivityBroadcastReceiverIntent(intent);

                switch (intent.getAction()) {
                    case TERMUX_ACTIVITY.ACTION_REQUEST_PERMISSIONS:
                        Logger.logDebug(LOG_TAG, "Received intent to request storage permissions");
                        requestStoragePermission(false);
                        return;
                    default:
                }
            }
        }
    }

    private void applyConfiguration() {
        TermuxConfig.Update update = mConfig.state();
        TermuxConfig.Snapshot config = update.snapshot();
        TermuxConfig.Snapshot previous = mAppliedConfig;
        long reloadGeneration = update.reloadGeneration();
        boolean reloadAssets = reloadGeneration != mAppliedReloadGeneration;
        if (config == previous && !reloadAssets) return;
        mAppliedConfig = config;
        if (changed(previous, config, ConfigKeys.OSC52_CLIPBOARD))
            mTermuxTerminalSessionActivityClient.onClipboardPolicyChanged();
        mAppliedReloadGeneration = reloadGeneration;
        if (reloadAssets || changed(previous, config, ConfigKeys.SHOW_TAB_BAR)) {
            mTabBarOverride = null;
        }
        if (reloadAssets) {
            mTermuxTerminalViewClient.cancelFontPreview();
        }

        if (changed(previous, config, ConfigKeys.UI_BACKGROUND, ConfigKeys.UI_FOREGROUND,
            ConfigKeys.UI_ACCENT, ConfigKeys.ICON_KEYBOARD, ConfigKeys.ICON_SETTINGS,
            ConfigKeys.ICON_NEW_SESSION, ConfigKeys.ICON_SESSION_MODE)) refreshControlAppearance();
        if (changed(previous, config, ConfigKeys.EXTRA_KEYS, ConfigKeys.EXTRA_KEYS_STYLE,
            ConfigKeys.EXTRA_KEYS_HEIGHT, ConfigKeys.EXTRA_KEYS_ALL_CAPS)) reloadExtraKeys();
        if (changed(previous, config, ConfigKeys.SHOW_EXTRA_KEYS)) updateExtraKeysVisibility();
        if (changed(previous, config, ConfigKeys.MARGIN_HORIZONTAL, ConfigKeys.MARGIN_VERTICAL)) setMargins();
        if (changed(previous, config, ConfigKeys.FULL_SCREEN, ConfigKeys.FULL_SCREEN_WORKAROUND,
            ConfigKeys.KEYBOARD_MARGIN)) applyWindowConfiguration();
        if (reloadAssets || changed(previous, config, ConfigKeys.FONT, ConfigKeys.FONT_PATH,
            ConfigKeys.PALETTE, ConfigKeys.TERMINAL_BACKGROUND, ConfigKeys.TERMINAL_FOREGROUND,
            ConfigKeys.TERMINAL_CURSOR, ConfigKeys.TERMINAL_SELECTION,
            ConfigKeys.ANSI_COLORS)) mTermuxTerminalSessionActivityClient.onReloadActivityStyling();
        if (reloadAssets || changed(previous, config, ConfigKeys.FONT_SIZE, ConfigKeys.CURSOR_BLINK,
            ConfigKeys.KEY_LOGGING, ConfigKeys.KEEP_SCREEN_ON, ConfigKeys.SOFT_KEYBOARD,
            ConfigKeys.SOFT_KEYBOARD_WITHOUT_HARDWARE, ConfigKeys.CHAR_BASED_INPUT,
            ConfigKeys.HIDE_SOFT_KEYBOARD_ON_START)) mTermuxTerminalViewClient.onReloadActivityStyling();
        if (changed(previous, config, ConfigKeys.CHAR_BASED_INPUT)) {
            getSystemService(android.view.inputmethod.InputMethodManager.class).restartInput(mTerminalView);
        }

        if (config != previous) loadSessionShortcuts(config);
        termuxSessionListNotifyUpdated();
    }

    private static boolean changed(TermuxConfig.Snapshot previous, TermuxConfig.Snapshot current,
                                   ConfigKeys.Key<?>... keys) {
        for (ConfigKeys.Key<?> key : keys) {
            if (!previous.get(key).equals(current.get(key))) return true;
        }
        return false;
    }

    public void reportConfigError(String diagnostic) {
        if (diagnostic != null) {
            Logger.logError(LOG_TAG, diagnostic);
            showToast(diagnostic, true);
        }
    }

    public static void startTermuxActivity(@NonNull final Context context) {
        ActivityUtils.startActivity(context, newInstance(context));
    }

    public static Intent newInstance(@NonNull final Context context) {
        Intent intent = new Intent(context, TermuxActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

}
