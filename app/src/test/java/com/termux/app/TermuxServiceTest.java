package com.termux.app;

import android.app.Application;
import android.os.Looper;

import com.termux.app.terminal.SessionRegistry;
import com.termux.app.terminal.TermuxTerminalSessionServiceClient;
import com.termux.shared.termux.settings.config.TermuxConfig;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.termux.terminal.TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR;
import static com.termux.terminal.TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK;
import static com.termux.terminal.TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 34)
public class TermuxServiceTest {
    @Test
    public void cursorPolicyReloadUpdatesExistingSessionsWithoutAnActivity() throws Exception {
        TermuxConfig config = TermuxConfig.get(RuntimeEnvironment.getApplication());
        Files.write(config.file().toPath(), "version = 1\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(config.diagnostic(), config.reload());
        ServiceController<TermuxService> controller = Robolectric.buildService(TermuxService.class).create();
        try {
            TerminalEmulator first = registerSession(controller.get());
            TerminalEmulator second = registerSession(controller.get());
            byte[] underline = "\u001b[4 q".getBytes(StandardCharsets.UTF_8);
            first.append(underline, underline.length);

            reload(config, "[fonts]\nsize-px = 22\n");
            assertEquals(TERMINAL_CURSOR_STYLE_UNDERLINE, first.getCursorStyle());
            assertEquals(TERMINAL_CURSOR_STYLE_BLOCK, second.getCursorStyle());

            reload(config, "[terminal]\ncursor-style = 'bar'\n");
            assertEquals(TERMINAL_CURSOR_STYLE_BAR, first.getCursorStyle());
            assertEquals(TERMINAL_CURSOR_STYLE_BAR, second.getCursorStyle());
        } finally {
            controller.destroy();
        }
    }

    private static TerminalEmulator registerSession(TermuxService service) {
        SessionRegistry<TerminalSession> sessions = ReflectionHelpers.getField(service, "sessions");
        TermuxTerminalSessionServiceClient client = ReflectionHelpers.getField(service, "terminalClient");
        TerminalSession session = new TerminalSession(null, client);
        // Exercise the service-owned emulator without starting an Android PTY on the host.
        TerminalEmulator emulator = new TerminalEmulator(session, 80, 24, 8, 16, null, client);
        ReflectionHelpers.setField(session, "mEmulator", emulator);
        sessions.create(session.mHandle, null, session);
        return emulator;
    }

    private static void reload(TermuxConfig config, String settings) throws Exception {
        Files.write(config.file().toPath(), ("version = 1\n" + settings).getBytes(StandardCharsets.UTF_8));
        AtomicReference<TermuxConfig.Update> completed = new AtomicReference<>();
        config.reloadAsync(completed::set);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (completed.get() == null && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle();
            if (completed.get() == null) Thread.sleep(5);
        }
        assertTrue("Configuration reload did not complete", completed.get() != null);
        assertTrue(completed.get().diagnostic(), completed.get().succeeded());
    }
}
