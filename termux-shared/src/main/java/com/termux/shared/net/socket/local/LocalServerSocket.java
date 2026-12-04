package com.termux.shared.net.socket.local;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import androidx.annotation.NonNull;

import com.termux.shared.errors.Error;
import com.termux.shared.logger.Logger;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/** The server socket for {@link LocalSocketManager}. */
public class LocalServerSocket implements Closeable {

    public static final String LOG_TAG = "LocalServerSocket";

    /** The {@link LocalSocketManager} instance for the local socket. */
    @NonNull protected final LocalSocketManager mLocalSocketManager;

    /** The {@link LocalSocketRunConfig} containing run config for the {@link LocalServerSocket}. */
    @NonNull protected final LocalSocketRunConfig mLocalSocketRunConfig;

    private static final int BACKLOG = 8;
    // Serialize filesystem listener generations across manager instances within this process.
    private static final Set<String> OWNED_PATHS = new HashSet<>();

    // Access to ownership fields is under this monitor. The listener sees the admission gate.
    private volatile int listeningDescriptor = -1;
    private int ownedDescriptor = -1;
    private File ownedPath;
    private StructStat ownedEntry;

    /**
     * Create an new instance of {@link LocalServerSocket}.
     *
     * @param localSocketManager The {@link #mLocalSocketManager} value.
     */
    protected LocalServerSocket(@NonNull LocalSocketManager localSocketManager) {
        mLocalSocketManager = localSocketManager;
        mLocalSocketRunConfig = localSocketManager.getLocalSocketRunConfig();
    }

    /** Start server by creating server socket. */
    public synchronized Error start() {
        synchronized (OWNED_PATHS) {
            return startListener();
        }
    }

    private Error startListener() {
        if (isListening()) return null;
        Logger.logDebug(LOG_TAG, "start");

        String path = mLocalSocketRunConfig.getPath();
        if (path == null || path.isEmpty()) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_NULL_OR_EMPTY.getError(mLocalSocketRunConfig.getTitle());
        }
        if (ownedDescriptor >= 0) return startFailure(new IOException("Previous listener is stopping"));
        File filesystemPath = null;
        if (!mLocalSocketRunConfig.isAbstractNamespaceSocket()) {
            try {
                File requested = new File(path);
                File root = mLocalSocketManager.getContext().getFilesDir().getCanonicalFile();
                if (!requested.isAbsolute() || requested.getParentFile() == null)
                    throw new IOException("The socket requires an absolute app-private path");
                File parent = requested.getParentFile().getCanonicalFile();
                if (!parent.toPath().startsWith(root.toPath()))
                    throw new IOException("The socket must be inside the app files directory");
                filesystemPath = new File(parent, requested.getName());
                path = filesystemPath.toString();
                if (OWNED_PATHS.contains(path))
                    throw new IOException("Previous filesystem listener still owns the socket path");
                if (path.getBytes(StandardCharsets.UTF_8).length >= 108)
                    return LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_TOO_LONG.getError(mLocalSocketRunConfig.getTitle(), path);
                Files.createDirectories(parent.toPath());
                StructStat directory = Os.lstat(parent.toString());
                if (!OsConstants.S_ISDIR(directory.st_mode) || directory.st_uid != android.os.Process.myUid())
                    throw new IOException("The socket parent must be owned by the application");
                StructStat previous = socketEntry(path);
                if (previous != null) {
                    if (!LocalSocketManager.isStaleFilesystemSocket(path.getBytes(StandardCharsets.UTF_8)) ||
                        !sameEntry(previous, socketEntry(path))) {
                        throw new IOException("The existing socket cannot be safely replaced");
                    }
                    Files.delete(Path.of(path));
                }
            } catch (IOException | ErrnoException failure) {
                return startFailure(failure);
            }
        }

        if (path.getBytes(StandardCharsets.UTF_8).length >= 108) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_TOO_LONG.getError(mLocalSocketRunConfig.getTitle(), path);
        }

        int fd = LocalSocketManager.createServerSocket(path.getBytes(StandardCharsets.UTF_8), BACKLOG);
        if (fd < 0) return startFailure(LocalSocketManager.socketError("bind or listen on local socket", fd));

        ownedDescriptor = fd;
        try {
            if (filesystemPath != null) {
                ownedPath = filesystemPath;
                OWNED_PATHS.add(path);
                ownedEntry = socketEntry(path);
                if (ownedEntry == null) throw new IOException("The bound socket path disappeared");
            }
            listeningDescriptor = fd;
            Thread listener = new Thread(() -> listen(fd), "activity-manager-socket");
            listener.setUncaughtExceptionHandler(mLocalSocketManager.getLocalSocketManagerClientThreadUEH());
            listener.start();
        } catch (IOException | ErrnoException | RuntimeException failure) {
            releaseListener(fd);
            return LocalSocketErrno.ERRNO_CLIENT_SOCKET_LISTENER_FAILED_WITH_EXCEPTION.getError(
                failure, mLocalSocketRunConfig.getTitle(), failure.getMessage());
        }
        return null;
    }

    boolean isListening() {
        return listeningDescriptor >= 0;
    }

    /** Stop listening and remove the owned filesystem entry. */
    public synchronized Error stop() {
        Error stopFailure = null;
        try {
            close();
        } catch (IOException failure) {
            stopFailure = LocalSocketErrno.ERRNO_CLOSE_SERVER_SOCKET_FAILED_WITH_EXCEPTION.getError(
                failure, mLocalSocketRunConfig.getTitle(), failure.getMessage());
        }
        return stopFailure;
    }

    @Override
    public synchronized void close() throws IOException {
        int fd = listeningDescriptor;
        if (fd < 0) return;
        listeningDescriptor = -1;
        int result = LocalSocketManager.shutdownSocket(fd);
        if (result < 0) throw LocalSocketManager.socketError("stop accepting on socket", result);
    }

    private synchronized void releaseListener(int fd) {
        synchronized (OWNED_PATHS) {
            listeningDescriptor = -1;
            int result = LocalSocketManager.closeSocket(fd);
            if (result < 0) Logger.logError(LOG_TAG, LocalSocketManager.socketError("close listening descriptor", result).getMessage());
            if (ownedPath != null) {
                String path = ownedPath.toString();
                try {
                    if (ownedEntry != null && sameEntry(ownedEntry, socketEntry(path))) Files.delete(Path.of(path));
                } catch (IOException | ErrnoException failure) {
                    Logger.logError(LOG_TAG, "Could not remove listener socket: " + failure.getMessage());
                } finally {
                    OWNED_PATHS.remove(path);
                }
            }
            ownedEntry = null;
            ownedPath = null;
            ownedDescriptor = -1;
        }
    }

    private Error startFailure(Exception failure) {
        return LocalSocketErrno.ERRNO_CREATE_SERVER_SOCKET_FAILED.getError(
            failure, mLocalSocketRunConfig.getTitle(), failure.getMessage());
    }

    private static StructStat socketEntry(String path) throws IOException, ErrnoException {
        try {
            StructStat existing = Os.lstat(path);
            if (!OsConstants.S_ISSOCK(existing.st_mode) || existing.st_uid != android.os.Process.myUid())
                throw new IOException("Socket path is occupied by an unexpected filesystem entry");
            return existing;
        } catch (ErrnoException failure) {
            if (failure.errno == OsConstants.ENOENT) return null;
            throw failure;
        }
    }

    private static boolean sameEntry(StructStat before, StructStat after) {
        return after != null && before.st_dev == after.st_dev && before.st_ino == after.st_ino;
    }

    /** Listen and accept new {@link LocalClientSocket}. */
    private LocalClientSocket accept(int fd) {
        Logger.logVerbose(LOG_TAG, "accept");

        while (listeningDescriptor == fd) {
            int clientFD = LocalSocketManager.accept(fd);
            if (clientFD < 0) {
                if (listeningDescriptor == fd) {
                    IOException failure = LocalSocketManager.socketError("accept client socket", clientFD);
                    mLocalSocketManager.onError(LocalSocketErrno.ERRNO_ACCEPT_CLIENT_SOCKET_FAILED.getError(
                        failure, mLocalSocketRunConfig.getTitle(), failure.getMessage()));
                }
                return null;
            }

            boolean transferred = false;
            try {
                if (listeningDescriptor != fd) return null;
                int[] credentials = new int[3];
                int result = LocalSocketManager.readPeerCredentials(clientFD, credentials);
                if (result < 0) {
                    IOException failure = LocalSocketManager.socketError("get client socket peer credentials", result);
                    mLocalSocketManager.onError(LocalSocketErrno.ERRNO_GET_CLIENT_SOCKET_PEER_UID_FAILED.getError(
                        failure, mLocalSocketRunConfig.getTitle(), failure.getMessage()));
                    continue;
                }
                PeerCred peerCred = new PeerCred(credentials[0], credentials[1], credentials[2]);

                int peerUid = peerCred.uid();
                if (peerUid < 0) {
                    mLocalSocketManager.onError(
                        LocalSocketErrno.ERRNO_CLIENT_SOCKET_PEER_UID_INVALID.getError(peerUid, mLocalSocketRunConfig.getTitle()));
                    continue;
                }

                LocalClientSocket clientSocket = new LocalClientSocket(clientFD, peerCred);
                Logger.logVerbose(LOG_TAG, "Client socket accept for \"" + mLocalSocketRunConfig.getTitle() + "\" server\n" + clientSocket.getLogString());

                // Keep compatibility with root-originated clients for the existing bridge
                // operations. The callback executes them under the app's own identity.
                if (peerUid != mLocalSocketManager.getContext().getApplicationInfo().uid && peerUid != 0) {
                    mLocalSocketManager.onDisallowedClientConnected(clientSocket,
                        LocalSocketErrno.ERRNO_CLIENT_SOCKET_PEER_UID_DISALLOWED.getError(clientSocket.getPeerCred().getMinimalString(),
                            mLocalSocketManager.getLocalSocketRunConfig().getTitle()));
                    continue;
                }

                transferred = true;
                return clientSocket;
            } finally {
                if (!transferred) LocalClientSocket.closeUnownedDescriptor(clientFD);
            }
        }
        return null;
    }

    private void listen(int fd) {
        try {
            while (listeningDescriptor == fd) {
                LocalClientSocket client = accept(fd);
                if (client == null) return;

                boolean transferred = false;
                try {
                    client.configureTimeouts();
                    synchronized (this) {
                        if (listeningDescriptor == fd) {
                            mLocalSocketManager.onClientAccepted(client);
                            transferred = true;
                        }
                    }
                } catch (IOException | RuntimeException failure) {
                    mLocalSocketManager.onError(client,
                        LocalSocketErrno.ERRNO_CLIENT_SOCKET_LISTENER_FAILED_WITH_EXCEPTION.getError(
                            failure, mLocalSocketRunConfig.getTitle(), failure.getMessage()));
                } finally {
                    if (!transferred) client.closeClientSocket();
                }
            }
        } finally {
            releaseListener(fd);
        }
    }
}
