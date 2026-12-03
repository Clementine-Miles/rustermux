package com.termux.shared.net.socket.local;

import com.termux.shared.errors.Error;
import com.termux.shared.jni.models.JniResult;
import com.termux.shared.logger.Logger;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** An accepted Activity Manager socket owns one request and one reply. */
public final class LocalClientSocket implements Closeable {
    private static final String LOG_TAG = "LocalClientSocket";
    private static final int TIMEOUT_MILLIS = 10_000;
    // Android Binder does not support transactions larger than its 1 MiB process buffer.
    private static final int MAX_REQUEST_BYTES = 1024 * 1024;

    private final String title;
    private final String logTitle;
    private final PeerCred peerCred;
    private int descriptor;

    LocalClientSocket(LocalSocketManager manager, int descriptor, PeerCred peerCred) {
        LocalSocketRunConfig config = manager.getLocalSocketRunConfig();
        title = config.getTitle();
        logTitle = config.getLogTitle() + " (client)";
        this.descriptor = descriptor;
        this.peerCred = peerCred;
    }

    public PeerCred getPeerCred() {
        return peerCred;
    }

    synchronized Error configureTimeouts() {
        JniResult read = LocalSocketManager.setSocketReadTimeout(logTitle, descriptor, TIMEOUT_MILLIS);
        if (read == null || read.retval != 0) {
            return LocalSocketErrno.ERRNO_SET_CLIENT_SOCKET_READ_TIMEOUT_FAILED.getError(
                JniResult.asIOException("set client socket read timeout failed", read), title,
                TIMEOUT_MILLIS, JniResult.getErrorString(read));
        }
        JniResult write = LocalSocketManager.setSocketSendTimeout(logTitle, descriptor, TIMEOUT_MILLIS);
        if (write == null || write.retval != 0) {
            return LocalSocketErrno.ERRNO_SET_CLIENT_SOCKET_SEND_TIMEOUT_FAILED.getError(
                JniResult.asIOException("set client socket send timeout failed", write), title,
                TIMEOUT_MILLIS, JniResult.getErrorString(write));
        }
        return null;
    }

    /** Read to the legacy NUL terminator or EOF without waiting for a full native buffer. */
    public synchronized String readRequest() throws IOException {
        ensureOpen();
        return readRequest(chunk -> {
            JniResult result = LocalSocketManager.read(logTitle, descriptor, chunk);
            if (result == null || result.retval != 0) throw JniResult.asIOException("read socket request", result);
            return result.intData;
        });
    }

    @FunctionalInterface
    interface ChunkReader {
        /** Returns the number of bytes read on success or zero at EOF. */
        int read(byte[] chunk) throws IOException;
    }

    static String readRequest(ChunkReader reader) throws IOException {
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int count;
        while ((count = reader.read(chunk)) != 0) {
            if (count < 0 || count > chunk.length) throw new IOException("Invalid socket read length");
            int end = 0;
            while (end < count && chunk[end] != 0) end++;
            if (end > MAX_REQUEST_BYTES - request.size()) throw new IOException("Activity Manager request exceeds 1 MiB");
            request.write(chunk, 0, end);
            if (end < count) break;
        }
        return request.toString(StandardCharsets.UTF_8);
    }

    public synchronized void writeReply(String reply) throws IOException {
        ensureOpen();
        JniResult result = LocalSocketManager.send(logTitle, descriptor, reply.getBytes(StandardCharsets.UTF_8));
        if (result == null || result.retval != 0) throw JniResult.asIOException("write socket reply", result);
    }

    public void closeClientSocket() {
        try {
            close();
        } catch (IOException e) {
            Logger.logError(LOG_TAG, e.getMessage());
        }
    }

    static void closeClientSocket(LocalSocketManager manager, int descriptor) {
        new LocalClientSocket(manager, descriptor, new PeerCred()).closeClientSocket();
    }

    @Override
    public synchronized void close() throws IOException {
        if (descriptor < 0) return;
        int closing = descriptor;
        // Linux consumes the descriptor even when close reports most failures.
        descriptor = -1;
        JniResult result = LocalSocketManager.closeSocket(logTitle, closing);
        if (result == null || result.retval != 0) throw JniResult.asIOException("close client socket", result);
    }

    private void ensureOpen() throws IOException {
        if (descriptor < 0) throw new IOException("Client socket is closed");
    }

    public synchronized String getLogString() {
        return "Client socket FD " + descriptor + "\n" + peerCred.getLogString();
    }
}
