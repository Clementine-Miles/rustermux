package com.termux.app.terminal;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.view.Window;
import android.view.WindowManager;

import com.termux.R;
import com.termux.shared.logger.Logger;
import com.termux.terminal.TerminalSession;

import java.util.function.Predicate;

/** Main-thread ownership of one bounded terminal clipboard confirmation. */
final class Osc52ClipboardConfirmation {
    private static final long CONFIRMATION_TIMEOUT_MILLIS = 15_000;

    private final Activity activity;
    private final Predicate<TerminalSession> eligible;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable expire = this::revoke;
    private Request pending;

    private static final class Request {
        final TerminalSession session;
        final AlertDialog dialog;
        final long deadline = SystemClock.uptimeMillis() + CONFIRMATION_TIMEOUT_MILLIS;
        String text;

        Request(TerminalSession session, AlertDialog dialog, String text) {
            this.session = session;
            this.dialog = dialog;
            this.text = text;
        }
    }

    Osc52ClipboardConfirmation(Activity activity, Predicate<TerminalSession> eligible) {
        this.activity = activity;
        this.eligible = eligible;
    }

    boolean accepts(TerminalSession session) {
        return Looper.myLooper() == Looper.getMainLooper() && pending == null
            && activity.hasWindowFocus() && eligible.test(session);
    }

    void request(TerminalSession session, String text) {
        if (!accepts(session)) return;
        AlertDialog dialog = new AlertDialog.Builder(activity)
            .setTitle(R.string.osc52_confirm_title)
            .setMessage(R.string.osc52_confirm_message)
            .setPositiveButton(R.string.osc52_confirm_once, (surface, action) -> confirm((AlertDialog) surface))
            .setNegativeButton(android.R.string.cancel, null)
            .create();
        Request request = new Request(session, dialog, text);
        pending = request;
        dialog.setOnDismissListener(surface -> {
            if (pending == request) revoke();
        });
        try {
            dialog.show();
        } catch (WindowManager.BadTokenException unavailable) {
            revoke();
            return;
        }
        Window window = dialog.getWindow();
        if (window == null) {
            revoke();
            return;
        }
        window.getDecorView().getViewTreeObserver().addOnWindowFocusChangeListener(focused -> {
            if (!focused && pending == request) revoke();
        });
        main.postAtTime(expire, request.deadline);
    }

    private void confirm(AlertDialog dialog) {
        Request request = pending;
        if (request == null || request.dialog != dialog) return;
        Window window = dialog.getWindow();
        try {
            if (!dialog.isShowing() || window == null || !window.getDecorView().hasWindowFocus()
                || SystemClock.uptimeMillis() >= request.deadline || !eligible.test(request.session)) return;
            ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
            if (clipboard == null) return;
            ClipData clip = ClipData.newPlainText(activity.getText(R.string.osc52_confirm_title), request.text);
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
            clipboard.setPrimaryClip(clip);
        } catch (SecurityException denied) {
            Logger.logWarn("Osc52ClipboardConfirmation", "Android refused a terminal clipboard write");
        } finally {
            revoke();
        }
    }

    void revokeFor(TerminalSession session) {
        if (pending != null && pending.session == session) revoke();
    }

    void revokeIfIneligible() {
        if (pending != null && !eligible.test(pending.session)) revoke();
    }

    void revoke() {
        Request request = pending;
        pending = null;
        main.removeCallbacks(expire);
        if (request == null) return;
        request.text = null;
        request.dialog.dismiss();
    }
}
