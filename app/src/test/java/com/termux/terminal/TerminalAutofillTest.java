package com.termux.terminal;

import android.app.Application;
import android.view.View;
import android.view.autofill.AutofillManager;
import android.view.autofill.AutofillValue;

import com.termux.view.TerminalView;
import com.termux.process.NativeProcess;
import com.termux.process.PtyProcess;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34, shadows = TerminalAutofillTest.EnabledAutofill.class)
public class TerminalAutofillTest {
    @Test
    public void switchingTerminalsCancelsCredentialDeliveryToBothSessions() {
        TerminalView view = new TerminalView(RuntimeEnvironment.getApplication(), null);
        TerminalSession first = sessionWithChild(1);
        TerminalSession second = sessionWithChild(2);

        view.attachSession(first);
        view.requestAutoFillPassword();
        assertEquals(View.AUTOFILL_TYPE_TEXT, view.getAutofillType());

        view.attachSession(second);
        view.autofill(AutofillValue.forText("old value"));
        assertEquals(View.AUTOFILL_TYPE_NONE, view.getAutofillType());

        byte[] result = new byte[64];
        assertEquals(0, readQueuedInput(first, result));
        assertEquals(0, readQueuedInput(second, result));

        view.requestAutoFillPassword();
        view.autofill(AutofillValue.forText("café"));
        int length = readQueuedInput(second, result);
        assertEquals("café", new String(result, 0, length, StandardCharsets.UTF_8));
        view.autofill(AutofillValue.forText("second delivery"));
        assertEquals(0, readQueuedInput(second, result));
    }

    private static TerminalSession sessionWithChild(int pid) {
        TerminalSession session = new TerminalSession(null, null);
        // The actual autofill target and input queue are used. This fixture substitutes a child
        // identity without invoking the Android PTY native library from Robolectric.
        PtyProcess process = new PtyProcess(new PtyProcess.Geometry(80, 24, 8, 16), ignored -> false,
            new PtyProcess.Listener() {
                @Override public void onStartup(Exception failure) {}
                @Override public void onOutputAvailable() {}
                @Override public void onTransportClosed() {}
                @Override public void onExit(NativeProcess.ExitStatus exit) {}
            }, () -> {});
        ReflectionHelpers.setField(process, "pid", pid);
        ReflectionHelpers.setField(process, "transport", PtyProcess.Transport.PTY_OPEN);
        ReflectionHelpers.setField(session, "mProcess", process);
        return session;
    }

    private static int readQueuedInput(TerminalSession session, byte[] result) {
        PtyProcess process = ReflectionHelpers.getField(session, "mProcess");
        Object queue = ReflectionHelpers.getField(process, "input");
        return ReflectionHelpers.callInstanceMethod(queue, "read",
            ReflectionHelpers.ClassParameter.from(byte[].class, result),
            ReflectionHelpers.ClassParameter.from(boolean.class, false));
    }

    @Implements(AutofillManager.class)
    public static class EnabledAutofill {
        @Implementation
        protected boolean isEnabled() {
            return true;
        }

        @Implementation
        protected void requestAutofill(View view) {}

        @Implementation
        protected void cancel() {}
    }
}
