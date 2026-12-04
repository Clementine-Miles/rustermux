package com.termux.shared.net.socket.local;

/** Peer identity captured at accept using SO_PEERCRED. */
public record PeerCred(int pid, int uid, int gid) {
    public String getMinimalString() {
        return "process=" + pid + ", user=" + uid + ", group=" + gid;
    }

    public String getLogString() {
        return "Peer credentials: " + getMinimalString();
    }
}
