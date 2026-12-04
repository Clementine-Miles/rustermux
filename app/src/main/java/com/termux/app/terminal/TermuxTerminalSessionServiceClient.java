package com.termux.app.terminal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.TermuxService;
import com.termux.shared.logger.Logger;
import com.termux.terminal.TerminalSession;

/** Persistent PTY client. UI callbacks are optional while the terminal service is running. */
public final class TermuxTerminalSessionServiceClient extends TermuxTerminalSessionClientBase {

    private final TermuxService service;
    @Nullable private TermuxTerminalSessionActivityClient observer;

    public TermuxTerminalSessionServiceClient(TermuxService service) {
        this.service = service;
    }

    public void setObserver(@Nullable TermuxTerminalSessionActivityClient observer) {
        TermuxTerminalSessionActivityClient previous = this.observer;
        this.observer = observer;
        if (previous != null && previous != observer) previous.revokeOsc52ClipboardRequest();
    }

    @Override
    public void onSessionFinished(@NonNull TerminalSession session) {
        if (observer != null) observer.revokeOsc52ClipboardRequest(session);
        service.onTerminalProcessFinished(session);
    }

    @Override
    public void onSessionTransportClosed(@NonNull TerminalSession session) {
        if (observer != null) observer.revokeOsc52ClipboardRequest(session);
        service.onTerminalTransportClosed(session);
    }

    @Override
    public Integer getTerminalCursorStyle() {
        return service.getCursorStyle();
    }

    @Override
    public void onTextChanged(@NonNull TerminalSession session) {
        if (observer != null) observer.onTextChanged(session);
    }

    @Override
    public void onTitleChanged(@NonNull TerminalSession session) {
        if (observer != null) observer.onTitleChanged(session);
    }

    @Override
    public boolean acceptsOsc52ClipboardRequest(TerminalSession session) {
        return observer != null && observer.acceptsOsc52ClipboardRequest(session);
    }

    @Override
    public void onOsc52ClipboardRequest(TerminalSession session, String text) {
        if (observer != null) observer.onOsc52ClipboardRequest(session, text);
    }

    @Override
    public void onCopyTextToClipboard(@NonNull TerminalSession session, String text) {
        if (observer != null) observer.onCopyTextToClipboard(session, text);
    }

    @Override
    public void onPasteTextFromClipboard(@Nullable TerminalSession session) {
        if (observer != null) observer.onPasteTextFromClipboard(session);
    }

    @Override
    public void onInputRejected(@NonNull TerminalSession session) {
        Logger.showToast(service, service.getString(R.string.terminal_input_queue_full), false);
    }

    @Override
    public void onBell(@NonNull TerminalSession session) {
        if (observer != null) observer.onBell(session);
    }

    @Override
    public void onColorsChanged(@NonNull TerminalSession session) {
        if (observer != null) observer.onColorsChanged(session);
    }

    @Override
    public void onTerminalCursorStateChange(boolean enabled) {
        if (observer != null) observer.onTerminalCursorStateChange(enabled);
    }
}
