package com.termux.shared.net.socket.local;

import androidx.annotation.NonNull;

import com.termux.shared.errors.Error;
import com.termux.shared.file.FileUtils;
import com.termux.shared.jni.models.JniResult;
import com.termux.shared.logger.Logger;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** The server socket for {@link LocalSocketManager}. */
public class LocalServerSocket implements Closeable {

    public static final String LOG_TAG = "LocalServerSocket";

    /** The {@link LocalSocketManager} instance for the local socket. */
    @NonNull protected final LocalSocketManager mLocalSocketManager;

    /** The {@link LocalSocketRunConfig} containing run config for the {@link LocalServerSocket}. */
    @NonNull protected final LocalSocketRunConfig mLocalSocketRunConfig;

    private static final int BACKLOG = 50;

    /** Published by start, invalidated by close, and physically closed by the listener. */
    private volatile int listeningDescriptor = -1;

    /**
     * The required permissions for server socket file parent directory.
     * Creation of a new socket will fail if the server starter app process does not have
     * write and search (execute) permission on the directory in which the socket is created.
     */
    public static final String SERVER_SOCKET_PARENT_DIRECTORY_PERMISSIONS = "rwx"; // Default: "rwx"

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
        if (isListening()) return null;
        Logger.logDebug(LOG_TAG, "start");

        String path = mLocalSocketRunConfig.getPath();
        if (path == null || path.isEmpty()) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_NULL_OR_EMPTY.getError(mLocalSocketRunConfig.getTitle());
        }
        if (!mLocalSocketRunConfig.isAbstractNamespaceSocket()) {
            path = FileUtils.getCanonicalPath(path, null);
        }

        // On Linux, sun_path is 108 bytes (UNIX_PATH_MAX) in size, so do an early check here to
        // prevent useless parent directory creation since createServerSocket() call will fail since
        // there is a native check as well.
        if (path.getBytes(StandardCharsets.UTF_8).length >= 108) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_TOO_LONG.getError(mLocalSocketRunConfig.getTitle(), path);
        }

        Error error;

        // If server socket is not in abstract namespace
        if (!mLocalSocketRunConfig.isAbstractNamespaceSocket()) {
            if (!path.startsWith("/"))
                return LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_NOT_ABSOLUTE.getError(mLocalSocketRunConfig.getTitle(), path);

            // Create the server socket file parent directory and set SERVER_SOCKET_PARENT_DIRECTORY_PERMISSIONS if missing
            String socketParentPath = new File(path).getParent();
            error = FileUtils.validateDirectoryFileExistenceAndPermissions(mLocalSocketRunConfig.getTitle() + " server socket file parent",
                socketParentPath,
                null, true,
                SERVER_SOCKET_PARENT_DIRECTORY_PERMISSIONS, true, true,
                false, false);
            if (error != null)
                return error;


            // Delete the server socket file to stop any existing servers and for bind() to succeed
            error = deleteServerSocketFile();
            if (error != null)
                return error;
        }

        // Create the server socket
        JniResult result = LocalSocketManager.createServerSocket(mLocalSocketRunConfig.getLogTitle() + " (server)",
            path.getBytes(StandardCharsets.UTF_8), BACKLOG);
        if (result == null || result.retval != 0) {
            return LocalSocketErrno.ERRNO_CREATE_SERVER_SOCKET_FAILED.getError(JniResult.asIOException("create server socket failed", result), mLocalSocketRunConfig.getTitle(), JniResult.getErrorString(result));
        }

        int fd = result.intData;
        if (fd < 0) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_FD_INVALID.getError(fd, mLocalSocketRunConfig.getTitle());
        }

        listeningDescriptor = fd;
        try {
            Thread listener = new Thread(() -> listen(fd), "activity-manager-socket");
            listener.setUncaughtExceptionHandler(mLocalSocketManager.getLocalSocketManagerClientThreadUEH());
            listener.start();
        } catch (RuntimeException failure) {
            releaseListener(fd);
            Error cleanup = deleteServerSocketFile();
            if (cleanup != null) Logger.logError(LOG_TAG, cleanup.getErrorLogString());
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
        Error cleanup = deleteServerSocketFile();
        return stopFailure == null ? cleanup : stopFailure;
    }

    @Override
    public synchronized void close() throws IOException {
        int fd = listeningDescriptor;
        if (fd < 0) return;
        listeningDescriptor = -1;
        JniResult result = LocalSocketManager.stopAccepting(mLocalSocketRunConfig.getLogTitle(), fd);
        if (result == null || result.retval != 0) throw JniResult.asIOException("stop accepting on socket", result);
    }

    private synchronized void releaseListener(int fd) {
        if (listeningDescriptor == fd) listeningDescriptor = -1;
        JniResult result = LocalSocketManager.closeSocket(mLocalSocketRunConfig.getLogTitle(), fd);
        if (result == null || result.retval != 0) {
            Logger.logError(LOG_TAG, JniResult.asIOException("close listening descriptor", result).getMessage());
        }
    }

    /**
     * Unlink a filesystem socket; listener shutdown is a separate operation.
     */
    private Error deleteServerSocketFile() {
        if (!mLocalSocketRunConfig.isAbstractNamespaceSocket())
            return FileUtils.deleteSocketFile(mLocalSocketRunConfig.getTitle() + " server socket file", mLocalSocketRunConfig.getPath(), true);
        else
            return null;
    }

    /** Listen and accept new {@link LocalClientSocket}. */
    private LocalClientSocket accept(int fd) {
        Logger.logVerbose(LOG_TAG, "accept");

        while (listeningDescriptor == fd) {
            JniResult result = LocalSocketManager.accept(mLocalSocketRunConfig.getLogTitle() + " (client)", fd);
            if (result == null || result.retval != 0) {
                if (listeningDescriptor == fd) {
                    mLocalSocketManager.onError(LocalSocketErrno.ERRNO_ACCEPT_CLIENT_SOCKET_FAILED.getError(
                        JniResult.asIOException("accept client socket failed", result),
                        mLocalSocketRunConfig.getTitle(), JniResult.getErrorString(result)));
                }
                return null;
            }

            int clientFD = result.intData;
            if (clientFD < 0) {
                mLocalSocketManager.onError(
                    LocalSocketErrno.ERRNO_CLIENT_SOCKET_FD_INVALID.getError(clientFD, mLocalSocketRunConfig.getTitle()));
                continue;
            }

            boolean transferred = false;
            try {
                if (listeningDescriptor != fd) return null;
                PeerCred peerCred = new PeerCred();
                result = LocalSocketManager.getPeerCred(mLocalSocketRunConfig.getLogTitle() + " (client)", clientFD, peerCred);
                if (result == null || result.retval != 0) {
                    mLocalSocketManager.onError(
                        LocalSocketErrno.ERRNO_GET_CLIENT_SOCKET_PEER_UID_FAILED.getError(JniResult.asIOException("get client socket peer uid failed", result), mLocalSocketRunConfig.getTitle(), JniResult.getErrorString(result)));
                    continue;
                }

                int peerUid = peerCred.uid;
                if (peerUid < 0) {
                    mLocalSocketManager.onError(
                        LocalSocketErrno.ERRNO_CLIENT_SOCKET_PEER_UID_INVALID.getError(peerUid, mLocalSocketRunConfig.getTitle()));
                    continue;
                }

                LocalClientSocket clientSocket = new LocalClientSocket(mLocalSocketManager, clientFD, peerCred);
                Logger.logVerbose(LOG_TAG, "Client socket accept for \"" + mLocalSocketRunConfig.getTitle() + "\" server\n" + clientSocket.getLogString());

                // Only allow connection if the peer has the same uid as server app's user id or root user id
                if (peerUid != mLocalSocketManager.getContext().getApplicationInfo().uid && peerUid != 0) {
                    mLocalSocketManager.onDisallowedClientConnected(clientSocket,
                        LocalSocketErrno.ERRNO_CLIENT_SOCKET_PEER_UID_DISALLOWED.getError(clientSocket.getPeerCred().getMinimalString(),
                            mLocalSocketManager.getLocalSocketRunConfig().getTitle()));
                    continue;
                }

                transferred = true;
                return clientSocket;
            } finally {
                if (!transferred) LocalClientSocket.closeClientSocket(mLocalSocketManager, clientFD);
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
                    Error error = client.configureTimeouts();
                    if (error == null) {
                        mLocalSocketManager.onClientAccepted(client);
                        transferred = true;
                    } else {
                        mLocalSocketManager.onError(client, error);
                    }
                } catch (RuntimeException failure) {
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
