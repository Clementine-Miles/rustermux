package com.termux.app;

import com.termux.shared.shell.command.ExecutionRequest;
import com.termux.shared.shell.command.ExecutionRequest.Environment;
import com.termux.shared.shell.command.ExecutionRequest.Interaction;
import com.termux.shared.shell.command.ExecutionRequest.Privilege;
import com.termux.shared.shell.command.ExecutionRequest.Recovery;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Map;

/** FIFO shell requests, with bypass allowed only while Userland is waiting for Bootstrap. */
final class SessionLaunchRequests {
    enum Profile {
        USERLAND, ANDROID, FAILSAFE;

        ExecutionRequest request() {
            return new ExecutionRequest(Interaction.PTY, this == USERLAND ? Environment.USERLAND : Environment.ANDROID,
                Privilege.APPLICATION, this == FAILSAFE ? Recovery.FAILSAFE : Recovery.NORMAL, null, null, null, Map.of());
        }

        static Profile from(ExecutionRequest request) {
            if (request.requiresBootstrap()) return USERLAND;
            return request.recovery == Recovery.FAILSAFE ? FAILSAFE : ANDROID;
        }
    }

    private final ArrayDeque<ExecutionRequest> pending = new ArrayDeque<>();
    private boolean initial;

    SessionLaunchRequests(boolean initial, String[] saved) {
        this.initial = initial;
        if (saved != null) {
            for (String profile : saved) {
                try {
                    add(Profile.valueOf(profile));
                } catch (IllegalArgumentException ignored) {
                    // The saved profile may have been removed in a later version.
                }
            }
        }
    }

    boolean add(Profile profile) {
        if (pending.size() >= TermuxService.MAX_SESSIONS) return false;
        pending.addLast(profile.request());
        return true;
    }

    ExecutionRequest poll(boolean alreadyHasSessions, boolean bootstrapReady) {
        if (alreadyHasSessions) initial = false;
        Iterator<ExecutionRequest> requests = pending.iterator();
        while (requests.hasNext()) {
            ExecutionRequest request = requests.next();
            if (bootstrapReady || !request.requiresBootstrap()) {
                requests.remove();
                // Keep the ordinary startup request if an independent request bypassed it.
                if (bootstrapReady || pending.isEmpty()) initial = false;
                return request;
            }
        }
        if (bootstrapReady && initial) {
            initial = false;
            return Profile.USERLAND.request();
        }
        return null;
    }

    boolean needsBootstrap() {
        return initial || pending.stream().anyMatch(ExecutionRequest::requiresBootstrap);
    }

    void bootstrapFailed() {
        initial = false;
        pending.removeIf(ExecutionRequest::requiresBootstrap);
    }

    void clear() {
        pending.clear();
        initial = false;
    }

    boolean hasInitial() {
        return initial;
    }

    String[] savedRequests() {
        return pending.stream().map(Profile::from).map(Profile::name).toArray(String[]::new);
    }
}
