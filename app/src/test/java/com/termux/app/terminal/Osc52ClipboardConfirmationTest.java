package com.termux.app.terminal;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.DialogInterface;
import android.os.Looper;

import com.termux.terminal.TerminalSession;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowViewRootImpl;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34)
public class Osc52ClipboardConfirmationTest {
    private final TerminalSession first = new TerminalSession(100, null);
    private final TerminalSession second = new TerminalSession(100, null);
    private TerminalSession selected;
    private boolean enabled;
    private Activity activity;
    private Osc52ClipboardConfirmation confirmation;
    private ClipboardManager clipboard;

    @Before
    public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup().windowFocusChanged(true).get();
        confirmation = new Osc52ClipboardConfirmation(activity, session -> enabled && session == selected);
        clipboard = activity.getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText("original", "original"));
        selected = first;
    }

    @Test
    public void disabledOrUnselectedSessionDoesNotOpenConfirmation() {
        assertFalse(confirmation.accepts(first));
        confirmation.request(first, "never published");
        enabled = true;
        assertFalse(confirmation.accepts(second));
        confirmation.request(second, "never published");

        assertNull(ShadowAlertDialog.getLatestAlertDialog());
        assertEquals("original", clipboardText());
    }

    @Test
    public void confirmationIsOneShotAndUsesOnlyTheFirstPendingRequest() {
        enabled = true;
        AlertDialog dialog = request("café");
        assertFalse(confirmation.accepts(first));
        confirmation.request(first, "second request");

        assertEquals("original", clipboardText());
        clickAllow(dialog);

        assertEquals("café", clipboardText());
        assertTrue(clipboard.getPrimaryClipDescription().getExtras().getBoolean(ClipDescription.EXTRA_IS_SENSITIVE));
    }

    @Test
    public void staleConfirmationCannotWriteAfterSelectionChanges() {
        enabled = true;
        AlertDialog dialog = request("stale");
        selected = second;

        clickAllow(dialog);

        assertEquals("original", clipboardText());
        assertFalse(dialog.isShowing());
    }

    @Test
    public void focusLossAndExpiryRevokePendingRequests() {
        enabled = true;
        AlertDialog dialog = request("loses focus");
        focus(dialog, false);
        assertFalse(dialog.isShowing());

        dialog = request("expires");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15));
        assertFalse(dialog.isShowing());
        assertEquals("original", clipboardText());
    }

    private AlertDialog request(String text) {
        assertTrue(confirmation.accepts(first));
        confirmation.request(first, text);
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(dialog.isShowing());
        focus(dialog, true);
        return dialog;
    }

    private static void focus(AlertDialog dialog, boolean focused) {
        shadowOf(Looper.getMainLooper()).idle();
        Object root = ReflectionHelpers.callInstanceMethod(dialog.getWindow().getDecorView(), "getViewRootImpl");
        Shadow.<ShadowViewRootImpl>extract(root).callWindowFocusChanged(focused);
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void clickAllow(AlertDialog dialog) {
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        shadowOf(Looper.getMainLooper()).idle();
    }

    private String clipboardText() {
        return clipboard.getPrimaryClip().getItemAt(0).getText().toString();
    }
}
