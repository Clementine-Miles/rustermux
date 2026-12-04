package com.termux.shared.net.socket.local;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.errors.Error;
import android.system.ErrnoException;

import java.io.IOException;
import com.termux.shared.logger.Logger;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Manager for an AF_UNIX/SOCK_STREAM local server.
 *
 * Usage:
 * 1. Implement the {@link ILocalSocketManager} that will receive call backs from the server including
 *    when client connects via {@link ILocalSocketManager#onClientAccepted(LocalSocketManager, LocalClientSocket)}.
 *    Optionally extend the {@link LocalSocketManagerClientBase} class that provides base implementation.
 * 2. Create a {@link LocalSocketRunConfig} instance with the run config of the server.
 * 3. Create a {@link LocalSocketManager} instance and call {@link #start()}.
 * 4. Stop server if needed with a call to {@link #stop()}.
 */
public class LocalSocketManager {

    public static final String LOG_TAG = "LocalSocketManager";

    private static final ThreadPoolExecutor CLIENTS = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
        new SynchronousQueue<>(), task -> new Thread(task, "activity-manager-client"));
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1,
        task -> new Thread(task, "activity-manager-deadlines"));

    static {
        DEADLINES.setRemoveOnCancelPolicy(true);
    }

    /** The native JNI local socket library. */
    protected static String LOCAL_SOCKET_LIBRARY = "local-socket";

    /** Whether {@link #LOCAL_SOCKET_LIBRARY} has been loaded or not. */
    protected static boolean localSocketLibraryLoaded;

    /** The {@link Context} that may needed for various operations. */
    @NonNull protected final Context mContext;

    /** The {@link LocalSocketRunConfig} containing run config for the {@link LocalSocketManager}. */
    @NonNull protected final LocalSocketRunConfig mLocalSocketRunConfig;

    /** The {@link LocalServerSocket} for the {@link LocalSocketManager}. */
    @NonNull protected final LocalServerSocket mServerSocket;

    /** The {@link ILocalSocketManager} client for the {@link LocalSocketManager}. */
    @NonNull protected final ILocalSocketManager mLocalSocketManagerClient;

    /** The {@link Thread.UncaughtExceptionHandler} used for client thread started by {@link LocalSocketManager}. */
    @NonNull protected final Thread.UncaughtExceptionHandler mLocalSocketManagerClientThreadUEH;

    /**
     * Create an new instance of {@link LocalSocketManager}.
     *
     * @param context The {@link #mContext} value.
     * @param localSocketRunConfig The {@link #mLocalSocketRunConfig} value.
     */
    public LocalSocketManager(@NonNull Context context, @NonNull LocalSocketRunConfig localSocketRunConfig) {
        mContext = context.getApplicationContext();
        mLocalSocketRunConfig = localSocketRunConfig;
        mServerSocket = new LocalServerSocket(this);
        mLocalSocketManagerClient = mLocalSocketRunConfig.getLocalSocketManagerClient();
        mLocalSocketManagerClientThreadUEH = getLocalSocketManagerClientThreadUEHOrDefault();
    }

    /**
     * Create the {@link LocalServerSocket} and start listening for new {@link LocalClientSocket}.
     */
    public synchronized Error start() {
        Logger.logDebugExtended(LOG_TAG, "start\n" + mLocalSocketRunConfig);

        if (!localSocketLibraryLoaded) {
            try {
                Logger.logDebug(LOG_TAG, "Loading \"" + LOCAL_SOCKET_LIBRARY + "\" library");
                System.loadLibrary(LOCAL_SOCKET_LIBRARY);
                localSocketLibraryLoaded = true;
            } catch (UnsatisfiedLinkError | SecurityException t) {
                Error error = LocalSocketErrno.ERRNO_START_LOCAL_SOCKET_LIB_LOAD_FAILED_WITH_EXCEPTION.getError(t, LOCAL_SOCKET_LIBRARY,  t.getMessage());
                Logger.logErrorExtended(LOG_TAG, error.getErrorLogString());
                return error;
            }
        }

        return mServerSocket.start();
    }

    /**
     * Stop the {@link LocalServerSocket} and stop listening for new {@link LocalClientSocket}.
     */
    public synchronized Error stop() {
        if (isRunning()) {
            Logger.logDebugExtended(LOG_TAG, "stop\n" + mLocalSocketRunConfig);
            return mServerSocket.stop();
        }
        return null;
    }




    static IOException socketError(String operation, int result) {
        ErrnoException failure = new ErrnoException(operation, -result);
        return new IOException(failure.getMessage(), failure);
    }

    /** Wrapper for {@link #onError(LocalClientSocket, Error)} for {@code null} {@link LocalClientSocket}. */
    public void onError(@NonNull Error error) {
        onError(null, error);
    }

    /** Reports socket failures. The bridge's callback only logs. */
    public void onError(@Nullable LocalClientSocket clientSocket, @NonNull Error error) {
        mLocalSocketManagerClient.onError(this, clientSocket, error);
    }

    /** Reports a rejected peer before the listener closes its socket. */
    public void onDisallowedClientConnected(@NonNull LocalClientSocket clientSocket, @NonNull Error error) {
        mLocalSocketManagerClient.onDisallowedClientConnected(this, clientSocket, error);
    }

    /** Admit at most four clients with no user-space backlog. */
    public void onClientAccepted(@NonNull LocalClientSocket clientSocket) {
        try {
            CLIENTS.execute(() -> {
                ScheduledFuture<?> expiry = null;
                try {
                    expiry = DEADLINES.schedule(clientSocket::expire, LocalClientSocket.TIMEOUT_MILLIS,
                        TimeUnit.MILLISECONDS);
                    mLocalSocketManagerClient.onClientAccepted(this, clientSocket);
                } catch (RuntimeException failure) {
                    mLocalSocketManagerClientThreadUEH.uncaughtException(Thread.currentThread(), failure);
                } finally {
                    if (expiry != null) expiry.cancel(false);
                    clientSocket.closeClientSocket();
                }
            });
        } catch (RejectedExecutionException busy) {
            clientSocket.closeClientSocket();
        }
    }

    /** Get {@link #mContext}. */
    public Context getContext() {
        return mContext;
    }

    /** Get {@link #mLocalSocketRunConfig}. */
    public LocalSocketRunConfig getLocalSocketRunConfig() {
        return mLocalSocketRunConfig;
    }

    /** Get {@link #mLocalSocketManagerClient}. */
    public ILocalSocketManager getLocalSocketManagerClient() {
        return mLocalSocketManagerClient;
    }

    /** Get {@link #mServerSocket}. */
    public LocalServerSocket getServerSocket() {
        return mServerSocket;
    }

    /** Get {@link #mLocalSocketManagerClientThreadUEH}. */
    public Thread.UncaughtExceptionHandler getLocalSocketManagerClientThreadUEH() {
        return mLocalSocketManagerClientThreadUEH;
    }

    /**
     * Get {@link Thread.UncaughtExceptionHandler} returned by call to
     * {@link ILocalSocketManager#getLocalSocketManagerClientThreadUEH(LocalSocketManager)}
     * or the default handler that just logs the exception.
     */
    protected Thread.UncaughtExceptionHandler getLocalSocketManagerClientThreadUEHOrDefault() {
        Thread.UncaughtExceptionHandler uncaughtExceptionHandler =
            mLocalSocketManagerClient.getLocalSocketManagerClientThreadUEH(this);
        if (uncaughtExceptionHandler == null)
            uncaughtExceptionHandler = (t, e) ->
                Logger.logStackTraceWithMessage(LOG_TAG, "Uncaught exception for " + t + " in " + mLocalSocketRunConfig.getTitle() + " server", e);
        return uncaughtExceptionHandler;
    }

    public boolean isRunning() {
        return mServerSocket.isListening();
    }



    /** Get an error log {@link String} for the {@link LocalSocketManager}. */
    public static String getErrorLogString(@NonNull Error error,
                                           @NonNull LocalSocketRunConfig localSocketRunConfig,
                                           @Nullable LocalClientSocket clientSocket) {
        StringBuilder logString = new StringBuilder();

        logString.append(localSocketRunConfig.getTitle()).append(" Socket Server Error:\n");
        logString.append(error.getErrorLogString());
        logString.append("\n\n\n");

        logString.append(localSocketRunConfig.getLogString());

        if (clientSocket != null) {
            logString.append("\n\n\n");
            logString.append(clientSocket.getLogString());
        }

        return logString.toString();
    }

    /** True only when a nonblocking connect to an existing pathname was refused. */
    static native boolean isStaleFilesystemSocket(byte[] path);

    // Nonnegative results are owned descriptors, byte counts or zero. Negative results are -errno.
    static native int createServerSocket(byte[] path, int backlog);
    static native int closeSocket(int fd);
    static native int accept(int fd);
    static native int read(int fd, byte[] data);
    static native int send(int fd, byte[] data);
    static native int shutdownSocket(int fd);
    static native int setTimeouts(int fd, int milliseconds);
    static native int readPeerCredentials(int fd, int[] credentials);
}
