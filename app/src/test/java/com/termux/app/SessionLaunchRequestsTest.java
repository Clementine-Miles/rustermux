package com.termux.app;

import com.termux.shared.shell.command.ExecutionRequest.Environment;
import com.termux.shared.shell.command.ExecutionRequest.Privilege;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SessionLaunchRequestsTest {
    @Test
    public void regularLaunchCreatesAtMostOneSessionAndNeverDuplicatesOnABind() {
        SessionLaunchRequests launch = new SessionLaunchRequests(true, null);
        assertNull(launch.poll(false, false));
        assertTrue(launch.needsBootstrap());
        assertEquals(Environment.USERLAND, launch.poll(false, true).profile);
        assertNull(launch.poll(false, true));

        SessionLaunchRequests recreated = new SessionLaunchRequests(launch.hasInitial(), launch.savedRequests());
        assertNull(recreated.poll(false, true));
        assertNull(new SessionLaunchRequests(true, null).poll(true, true));
    }

    @Test
    public void nativeShellBypassesBlockedUserlandRequestsAndPreservesThemAcrossRecreation() {
        SessionLaunchRequests launch = new SessionLaunchRequests(false, null);
        launch.add(Environment.USERLAND);
        launch.add(Environment.ANDROID);
        launch.add(Environment.USERLAND);
        launch.add(Environment.ANDROID);
        assertEquals(Environment.ANDROID, launch.poll(false, false).profile);

        SessionLaunchRequests recreated = new SessionLaunchRequests(launch.hasInitial(), launch.savedRequests());
        assertEquals(Environment.ANDROID, recreated.poll(true, false).profile);
        assertNull(recreated.poll(true, false));
        assertEquals(Environment.USERLAND, recreated.poll(true, true).profile);
        assertEquals(Environment.USERLAND, recreated.poll(true, true).profile);
        assertNull(recreated.poll(true, true));
    }

    @Test
    public void bootstrapFailureAndCancellationDiscardOnlyTheirPendingRequests() {
        SessionLaunchRequests launch = new SessionLaunchRequests(true, null);
        launch.add(Environment.USERLAND);
        launch.add(Environment.ANDROID);
        launch.bootstrapFailed();
        assertFalse(launch.needsBootstrap());
        assertEquals(Environment.ANDROID, launch.poll(false, false).profile);
        launch.add(Environment.ANDROID);
        launch.clear();
        assertNull(launch.poll(false, true));
    }

    @Test
    public void savedRequestsDiscardRetiredProfilesAndNeverRestorePrivilege() {
        SessionLaunchRequests launch = new SessionLaunchRequests(false, new String[]{"FAILSAFE", "AUTHORIZED_PROVIDER", "ANDROID"});
        var restored = launch.poll(false, false);
        assertEquals(Environment.ANDROID, restored.profile);
        assertEquals(Privilege.APPLICATION, restored.privilege);
        assertNull(launch.poll(false, true));
    }
}
