package com.termux.shared.net.socket.local;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;

import com.termux.shared.logger.Logger;

/** The {@link PeerCred} of the {@link LocalClientSocket} containing info of client/peer. */
@Keep
public class PeerCred {

    public static final String LOG_TAG = "PeerCred";

    // Filled by SO_PEERCRED through JNI. Negative values identify missing credentials.
    public int pid = -1;
    public int uid = -1;
    public int gid = -1;

    /**
     * Get a log {@link String} for {@link PeerCred}.
     *
     * @param peerCred The {@link PeerCred} to get info of.
     * @return Returns the log {@link String}.
     */
    @NonNull
    public static String getPeerCredLogString(final PeerCred peerCred) {
        if (peerCred == null) return "null";
        return peerCred.getLogString();
    }

    /** Get a log {@link String} for the {@link PeerCred}. */
    @NonNull
    public String getLogString() {
        StringBuilder logString = new StringBuilder();

        logString.append("Peer Cred:");
        logString.append("\n").append(Logger.getSingleLineLogStringEntry("Process", getProcessString(), "-"));
        logString.append("\n").append(Logger.getSingleLineLogStringEntry("User", getUserString(), "-"));
        logString.append("\n").append(Logger.getSingleLineLogStringEntry("Group", getGroupString(), "-"));


        return logString.toString();
    }

    @NonNull
    public String getMinimalString() {
        return "process=" + getProcessString() + ", user=" + getUserString() + ", group=" + getGroupString();
    }

    @NonNull
    public String getProcessString() {
        return String.valueOf(pid);
    }

    @NonNull
    public String getUserString() {
        return String.valueOf(uid);
    }

    @NonNull
    public String getGroupString() {
        return String.valueOf(gid);
    }

}
