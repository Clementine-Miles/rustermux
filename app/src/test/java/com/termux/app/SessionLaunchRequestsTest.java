package com.termux.app;

import com.termux.app.SessionLaunchRequests.Profile;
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
        assertEquals(Profile.USERLAND, Profile.from(launch.poll(false, true)));
        assertNull(launch.poll(false, true));

        SessionLaunchRequests recreated = new SessionLaunchRequests(launch.hasInitial(), launch.savedRequests());
        assertNull(recreated.poll(false, true));
        assertNull(new SessionLaunchRequests(true, null).poll(true, true));
    }

    @Test
    public void bootstrapIndependentRequestsBypassBlockedUserlandInOrder() {
        SessionLaunchRequests launch = new SessionLaunchRequests(false, null);
        launch.add(Profile.USERLAND);
        launch.add(Profile.ANDROID);
        launch.add(Profile.USERLAND);
        launch.add(Profile.FAILSAFE);
        assertEquals(Profile.ANDROID, Profile.from(launch.poll(false, false)));

        SessionLaunchRequests recreated = new SessionLaunchRequests(launch.hasInitial(), launch.savedRequests());
        assertEquals(Profile.FAILSAFE, Profile.from(recreated.poll(true, false)));
        assertNull(recreated.poll(true, false));
        assertEquals(Profile.USERLAND, Profile.from(recreated.poll(true, true)));
        assertEquals(Profile.USERLAND, Profile.from(recreated.poll(true, true)));
        assertNull(recreated.poll(true, true));
    }

    @Test
    public void bootstrapFailureAndCancellationDiscardOnlyTheirPendingRequests() {
        SessionLaunchRequests launch = new SessionLaunchRequests(true, null);
        launch.add(Profile.USERLAND);
        launch.add(Profile.ANDROID);
        launch.bootstrapFailed();
        assertFalse(launch.needsBootstrap());
        assertEquals(Profile.ANDROID, Profile.from(launch.poll(false, false)));
        launch.add(Profile.FAILSAFE);
        launch.clear();
        assertNull(launch.poll(false, true));
    }
}
