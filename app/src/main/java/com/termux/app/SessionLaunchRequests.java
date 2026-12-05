package com.termux.app;

import com.termux.shared.shell.command.ExecutionRequest.Environment;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Objects;

/** Bounded ordinary shell requests owned by the Service on the main looper. */
final class SessionLaunchRequests {
    private final ArrayDeque<Environment> pending = new ArrayDeque<>();

    boolean add(Environment environment) {
        Objects.requireNonNull(environment);
        if (pending.size() >= TermuxService.MAX_SESSIONS) return false;
        pending.addLast(environment);
        return true;
    }

    Environment poll(boolean bootstrapReady) {
        Iterator<Environment> requests = pending.iterator();
        while (requests.hasNext()) {
            Environment environment = requests.next();
            if (bootstrapReady || environment == Environment.ANDROID) {
                requests.remove();
                return environment;
            }
        }
        return null;
    }

    int bootstrapFailed() {
        int before = pending.size();
        pending.removeIf(environment -> environment == Environment.USERLAND);
        return before - pending.size();
    }

    void clear() {
        pending.clear();
    }

    int size() {
        return pending.size();
    }
}
