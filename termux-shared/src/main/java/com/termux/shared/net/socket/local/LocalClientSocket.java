package com.termux.shared.net.socket.local;

import com.termux.shared.logger.Logger;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** An accepted Activity Manager socket owns one request and one reply. */
public final class LocalClientSocket implements Closeable {
    private static final String LOG_TAG = "LocalClientSocket";
    static final int TIMEOUT_MILLIS = 10_000;
    // Android Binder does not support transactions larger than its 1 MiB process buffer.
    private static final int MAX_REQUEST_BYTES = 1024 * 1024;

    private final PeerCred peerCred;
    private final Object descriptorLock = new Object();
    private int descriptor;
    private volatile boolean expired;

    LocalClientSocket(int descriptor, PeerCred peerCred) {
        this.descriptor = descriptor;
        this.peerCred = peerCred;
    }

    public PeerCred getPeerCred() {
        return peerCred;
    }

    synchronized void configureTimeouts() throws IOException {
        int result = LocalSocketManager.setTimeouts(descriptor, TIMEOUT_MILLIS);
        if (result < 0) throw LocalSocketManager.socketError("set client socket timeouts", result);
    }

    /** Read to the legacy NUL terminator or EOF without waiting for a full native buffer. */
    public synchronized String readRequest() throws IOException {
        ensureOpen();
        return readRequest(chunk -> {
            int read = LocalSocketManager.read(descriptor, chunk);
            if (expired) throw new IOException("Activity Manager request deadline exceeded");
            if (read < 0) throw LocalSocketManager.socketError("read socket request", read);
            return read;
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
        // The first NUL ends the request. Any trailing bytes are ignored, as with legacy clients.
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(request.toByteArray())).toString();
    }

    public synchronized void writeReply(String reply) throws IOException {
        ensureOpen();
        int result = LocalSocketManager.send(descriptor, reply.getBytes(StandardCharsets.UTF_8));
        if (result < 0) throw LocalSocketManager.socketError("write socket reply", result);
    }

    /** Wake active I/O at the wall-clock deadline. Only the worker closes the descriptor. */
    void expire() {
        synchronized (descriptorLock) {
            expired = true;
            if (descriptor >= 0) LocalSocketManager.shutdownSocket(descriptor);
        }
    }

    public boolean isExpired() {
        return expired;
    }

    public void closeClientSocket() {
        try {
            close();
        } catch (IOException e) {
            Logger.logError(LOG_TAG, e.getMessage());
        }
    }

    static void closeUnownedDescriptor(int descriptor) {
        int result = LocalSocketManager.closeSocket(descriptor);
        if (result < 0) Logger.logError(LOG_TAG, LocalSocketManager.socketError("close rejected socket", result).getMessage());
    }

    @Override
    public synchronized void close() throws IOException {
        synchronized (descriptorLock) {
            if (descriptor < 0) return;
            int closing = descriptor;
            // Linux consumes the descriptor even when close reports most failures.
            descriptor = -1;
            int result = LocalSocketManager.closeSocket(closing);
            if (result < 0) throw LocalSocketManager.socketError("close client socket", result);
        }
    }

    private void ensureOpen() throws IOException {
        if (descriptor < 0 || expired) throw new IOException("Client socket is closed or expired");
    }

    public synchronized String getLogString() {
        return "Client socket FD " + descriptor + "\n" + peerCred.getLogString();
    }
}
