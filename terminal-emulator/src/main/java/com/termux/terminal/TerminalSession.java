package com.termux.terminal;

import android.annotation.SuppressLint;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * A terminal session, consisting of a process coupled to a terminal interface.
 * <p>
 * The owning service starts the subprocess asynchronously before its I/O workers begin. The session owns the master
 * descriptor and child identity. The Android view can detach and reattach to the same session.
 * All terminal emulation and callback methods will be performed on the main thread.
 * <p>
 * The child process may be exited forcefully by using the {@link #finishIfRunning()} method.
 * <p>
 * NOTE: The terminal session may outlive the EmulatorView, so be careful with callbacks!
 */
public final class TerminalSession extends TerminalOutput {

    private static final int MSG_NEW_INPUT = 1;
    private static final int MSG_PROCESS_EXITED = 4;
    // A descendant can hold the slave open. After this grace period we render the accepted
    // output queue and discard bytes still unread from the PTY, rather than waiting for EOF.
    private static final long EXIT_DRAIN_MILLIS = 500;
    private static final int PTY_POLL_MILLIS = 100;
    private static final int MAX_PENDING_INPUT_BYTES = 1024 * 1024;
    private static final int OUTPUT_QUEUE_BYTES = 64 * 1024;
    private static final int IO_BUFFER_BYTES = 4096;
    private static final int UNKNOWN_EXIT_STATUS = Integer.MIN_VALUE;

    public final String mHandle = UUID.randomUUID().toString();

    TerminalEmulator mEmulator;

    /**
     * A queue written to from a separate thread when the process outputs, and read by main thread to process by
     * terminal emulator.
     */
    private final ByteQueue mProcessToTerminalIOQueue = new ByteQueue(OUTPUT_QUEUE_BYTES);
    private final AtomicBoolean mOutputPending = new AtomicBoolean();
    /**
     * A queue written to from the main thread due to user interaction, and read by another thread which forwards by
     * writing to the {@link #mPty}.
     */
    private final ByteQueue mTerminalToProcessIOQueue = new ByteQueue(MAX_PENDING_INPUT_BYTES);
    /** Buffer to write translate code points into utf8 before writing to mTerminalToProcessIOQueue */
    private final byte[] mUtf8InputBuffer = new byte[5];

    /** Callback which gets notified when a session finishes or changes title. */
    private final TerminalSessionClient mClient;

    /** The pid of the shell process. 0 if not started and -1 if finished running. */
    private volatile int mShellPid;

    /** The exit status of the shell process. Only valid once {@link #mShellPid} is -1. */
    private int mShellExitStatus;
    private boolean mStartupPending;
    private boolean mTerminationRequested;
    private volatile boolean mStopPty;

    /** Owns the master descriptor until both native I/O workers stop. */
    private ParcelFileDescriptor mPty;
    private int mPtyWorkers;

    final Handler mMainThreadHandler = new MainThreadHandler();

    private final Integer mTranscriptRows;


    private static final String LOG_TAG = "TerminalSession";

    public TerminalSession(Integer transcriptRows, TerminalSessionClient client) {
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
    }

    @FunctionalInterface
    public interface LaunchPreparation {
        PtyLaunch prepare() throws IOException;
    }

    /** Process parameters owned by the PTY startup worker. Arguments include argv[0]. */
    public static final class PtyLaunch {
        private final String executable;
        private final String directory;
        private final String[] arguments;
        private final String[] environment;

        public PtyLaunch(String executable, String directory, String[] arguments, String[] environment) {
            this.executable = executable;
            this.directory = directory;
            this.arguments = arguments.clone();
            this.environment = environment.clone();
        }
    }

    /** Inform the attached PTY of the new size and reflow the emulator. */
    public synchronized void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) return;
        mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        if (mPty != null && !mStopPty && mShellPid > 0)
            JNI.setPtyWindowSize(mPty.getFd(), rows, columns, cellWidthPixels, cellHeightPixels);
    }

    /** The terminal title as set through escape sequences or null if none set. */
    public String getTitle() {
        return (mEmulator == null) ? null : mEmulator.getTitle();
    }

    /**
     * Initialize the screen on the main thread and launch its PTY on a worker. Completion is
     * posted on the main thread. A null error means the child was installed as the session owner.
     */
    public synchronized void initializeEmulatorAsync(int columns, int rows, int cellWidthPixels,
                                                      int cellHeightPixels, LaunchPreparation preparation,
                                                      Consumer<Exception> completion) {
        if (mEmulator != null) throw new IllegalStateException("Terminal session already started");
        mEmulator = new TerminalEmulator(this, columns, rows, cellWidthPixels, cellHeightPixels,
            mTranscriptRows, mClient);
        mStartupPending = true;

        Thread startup = new Thread(() -> {
            if (startupCanceled(completion)) return;
            PtyLaunch launch;
            try {
                launch = preparation.prepare();
            } catch (IOException | RuntimeException failure) {
                reportStartupFailure(completion, failure);
                return;
            }
            if (startupCanceled(completion)) return;
            CountDownLatch readerFinished = new CountDownLatch(1);
            CountDownLatch ioFinished = new CountDownLatch(2);
            int[] result = new int[3];
            int master;
            try {
                master = JNI.spawn(encodeProcessString(launch.executable), encodeProcessString(launch.directory),
                    encodeProcessStrings(launch.arguments), encodeProcessStrings(launch.environment), result,
                    rows, columns, cellWidthPixels, cellHeightPixels);
            } catch (IllegalArgumentException e) {
                reportStartupFailure(completion, new TerminalLaunchException("encode process arguments", OsConstants.EINVAL, e));
                return;
            } catch (RuntimeException | LinkageError failure) {
                reportStartupFailure(completion, new IOException("Could not invoke PTY startup", failure));
                return;
            }
            if (master < 0) {
                reportStartupFailure(completion, new TerminalLaunchException(result[1], result[2]));
                return;
            }
            adoptAndWait(master, result[0], readerFinished, ioFinished, completion);
        }, "Terminal startup");
        try {
            startup.start();
        } catch (RuntimeException failure) {
            reportStartupFailure(completion, failure);
        }
    }

    private synchronized boolean startupCanceled(Consumer<Exception> completion) {
        if (!mTerminationRequested) return false;
        reportStartupFailure(completion, canceledStartup());
        return true;
    }

    private void reportStartupFailure(Consumer<Exception> completion, Exception failure) {
        synchronized (this) {
            mStartupPending = false;
        }
        mMainThreadHandler.post(() -> completion.accept(failure));
    }

    private static TerminalLaunchException canceledStartup() {
        return new TerminalLaunchException("start PTY", OsConstants.ECANCELED);
    }

    /** The startup thread continues as the sole waiter, including after partial initialization. */
    private void adoptAndWait(int master, int shellPid, CountDownLatch readerFinished,
                              CountDownLatch ioFinished, Consumer<Exception> completion) {
        boolean adopted = false;
        boolean readerStarted = false;
        boolean writerStarted = false;
        boolean published = false;
        try {
            FileDescriptor pty;
            synchronized (this) {
                mShellPid = shellPid;
                mPty = ParcelFileDescriptor.adoptFd(master);
                adopted = true;
                if (mTerminationRequested) {
                    reportStartupFailure(completion, canceledStartup());
                    return;
                }
                JNI.setPtyWindowSize(master, mEmulator.mRows, mEmulator.mColumns,
                    mEmulator.getCellWidthPixels(), mEmulator.getCellHeightPixels());
                pty = mPty.getFileDescriptor();
                mPtyWorkers = 2;
            }
            new Thread(() -> {
                try {
                    readPty(pty);
                } finally {
                    ptyWorkerFinished();
                    readerFinished.countDown();
                    ioFinished.countDown();
                }
            }, "Terminal reader " + shellPid).start();
            readerStarted = true;
            new Thread(() -> {
                try {
                    writePty(pty);
                } finally {
                    mTerminalToProcessIOQueue.close();
                    ptyWorkerFinished();
                    ioFinished.countDown();
                }
            }, "Terminal writer " + shellPid).start();
            writerStarted = true;
            synchronized (this) {
                mStartupPending = false;
                if (!mTerminationRequested) published = mMainThreadHandler.post(() -> {
                    boolean canceled;
                    synchronized (this) {
                        canceled = mTerminationRequested;
                    }
                    completion.accept(canceled ? canceledStartup() : null);
                });
                else reportStartupFailure(completion, canceledStartup());
            }
        } catch (RuntimeException failure) {
            reportStartupFailure(completion, failure);
        } finally {
            if (!adopted) JNI.closeMaster(master);
            if (!readerStarted) {
                ptyWorkerFinished();
                readerFinished.countDown();
                ioFinished.countDown();
            }
            if (!writerStarted) {
                ptyWorkerFinished();
                ioFinished.countDown();
            }
            if (!published) {
                synchronized (this) {
                    signalChild();
                    stopPty();
                }
            }
            waitForExit(shellPid, readerFinished, ioFinished, published);
        }
    }

    private synchronized void ptyWorkerFinished() {
        if (mPtyWorkers > 0 && --mPtyWorkers == 0 && mStopPty) cleanupResources();
    }

    private synchronized void stopPty() {
        mStopPty = true;
        mTerminalToProcessIOQueue.close();
        mProcessToTerminalIOQueue.close();
        if (mPtyWorkers == 0) cleanupResources();
    }

    static byte[] encodeProcessString(String text) {
        if (text == null || text.indexOf(0) >= 0 ||
            !StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
            throw new IllegalArgumentException("Process path, argument or environment value cannot be encoded");
        }
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static byte[][] encodeProcessStrings(String[] values) {
        byte[][] encoded = new byte[values.length][];
        for (int i = 0; i < values.length; ++i) encoded[i] = encodeProcessString(values[i]);
        return encoded;
    }

    private static StructPollfd[] pollDescriptor(FileDescriptor pty, int events) {
        StructPollfd descriptor = new StructPollfd();
        descriptor.fd = pty;
        descriptor.events = (short) events;
        return new StructPollfd[]{descriptor};
    }

    private void readPty(FileDescriptor pty) {
        byte[] buffer = new byte[IO_BUFFER_BYTES];
        StructPollfd[] descriptors = pollDescriptor(pty, OsConstants.POLLIN);
        while (!mStopPty) {
            try {
                if (Os.poll(descriptors, PTY_POLL_MILLIS) == 0) continue;
                int read = Os.read(pty, buffer, 0, buffer.length);
                if (read == 0 || !mProcessToTerminalIOQueue.write(buffer, 0, read)) return;
                if (mOutputPending.compareAndSet(false, true) && !mMainThreadHandler.sendEmptyMessage(MSG_NEW_INPUT)) {
                    terminate(true);
                    return;
                }
            } catch (ErrnoException e) {
                if (e.errno == OsConstants.EINTR || e.errno == OsConstants.EAGAIN) continue;
                if (e.errno != OsConstants.EIO) Logger.logWarn(mClient, LOG_TAG, "PTY read: " + e.getMessage());
                return;
            } catch (InterruptedIOException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void writePty(FileDescriptor pty) {
        byte[] buffer = new byte[IO_BUFFER_BYTES];
        StructPollfd[] descriptors = pollDescriptor(pty, OsConstants.POLLOUT);
        while (mShellPid > 0 && !mStopPty) {
            int count = mTerminalToProcessIOQueue.read(buffer, true);
            if (count < 0) return;
            for (int offset = 0; offset < count && mShellPid > 0 && !mStopPty;) {
                try {
                    if (Os.poll(descriptors, PTY_POLL_MILLIS) != 0) {
                        int written = Os.write(pty, buffer, offset, count - offset);
                        if (written == 0) return;
                        offset += written;
                    }
                } catch (ErrnoException e) {
                    if (e.errno == OsConstants.EINTR || e.errno == OsConstants.EAGAIN) continue;
                    if (e.errno != OsConstants.EIO) Logger.logWarn(mClient, LOG_TAG, "PTY write: " + e.getMessage());
                    return;
                } catch (InterruptedIOException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void waitForExit(int pid, CountDownLatch readerFinished, CountDownLatch ioFinished, boolean published) {
        int waitError = JNI.observeExit(pid);
        int exitCode;
        synchronized (this) {
            // waitid(WNOWAIT) retains the child's PID until we reap under the signal lock.
            exitCode = waitError == 0 ? JNI.reap(pid) : UNKNOWN_EXIT_STATUS;
            mShellExitStatus = exitCode;
            mShellPid = -1;
        }
        if (waitError != 0) Logger.logWarn(mClient, LOG_TAG, "waitid: errno " + waitError);
        mTerminalToProcessIOQueue.close();

        boolean interrupted = false;
        try {
            readerFinished.await(EXIT_DRAIN_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
        }
        stopPty();
        // Each worker uses nonblocking I/O and bounded poll. Keep the descriptor valid until both
        // are finished, so a reused descriptor cannot receive a late resize, read or write.
        while (true) {
            try {
                ioFinished.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        cleanupResources();
        if (published)
            mMainThreadHandler.sendMessage(mMainThreadHandler.obtainMessage(MSG_PROCESS_EXITED, exitCode));
        if (interrupted) Thread.currentThread().interrupt();
    }

    /** Queue interactive input without blocking the Android main thread. */
    @Override
    public void write(byte[] data, int offset, int count) {
        if (mShellPid > 0 && !mTerminalToProcessIOQueue.tryWrite(data, offset, count) && mShellPid > 0) {
            mClient.onInputRejected(this);
        }
    }

    /** Write the Unicode code point to the terminal encoded in UTF-8. */
    public void writeCodePoint(boolean prependEscape, int codePoint) {
        if (codePoint < 0 || codePoint > Character.MAX_CODE_POINT || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            // 1114111 (= 2**16 + 1024**2 - 1) is the highest code point, [0xD800,0xDFFF] is the surrogate range.
            throw new IllegalArgumentException("Invalid code point: " + codePoint);
        }

        int bufferPosition = 0;
        if (prependEscape) mUtf8InputBuffer[bufferPosition++] = 27;

        if (codePoint <= /* 7 bits */0b1111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) codePoint;
        } else if (codePoint <= /* 11 bits */0b11111111111) {
            /* 110xxxxx leading byte with leading 5 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11000000 | (codePoint >> 6));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= /* 16 bits */0b1111111111111111) {
            /* 1110xxxx leading byte with leading 4 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11100000 | (codePoint >> 12));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else { /* We have checked codePoint <= 1114111 above, so we have max 21 bits = 0b111111111111111111111 */
            /* 11110xxx leading byte with leading 3 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11110000 | (codePoint >> 18));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 12) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        write(mUtf8InputBuffer, 0, bufferPosition);
    }

    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    /** Notify the {@link #mClient} that the screen has changed. */
    protected void notifyScreenUpdate() {
        mClient.onTextChanged(this);
    }

    /** Reset state for terminal emulator state. */
    public void reset() {
        if (mEmulator != null) {
            mEmulator.reset();
            notifyScreenUpdate();
        }
    }

    public enum Termination { ACCEPTED, ALREADY_EXITED, PERMISSION_DENIED, UNAVAILABLE, CLEANUP_PENDING }

    /** Cancel startup or signal only the owned, unreaped immediate child. */
    public synchronized Termination terminate(boolean releasePty) {
        if (mTerminationRequested) {
            if (releasePty) stopPty();
            return Termination.CLEANUP_PENDING;
        }
        if (mStartupPending) {
            mTerminationRequested = true;
            return Termination.ACCEPTED;
        }
        if (mShellPid == -1) return Termination.ALREADY_EXITED;
        if (mShellPid == 0) return Termination.UNAVAILABLE;
        Termination result = signalChild();
        if (releasePty) {
            // The last I/O worker closes the master, causing the terminal's normal hangup.
            // A privileged provider or its descendants may survive that hangup.
            stopPty();
        }
        return result;
    }

    /** Existing callers can use a boolean acknowledgement. */
    public boolean finishIfRunning() {
        return terminate(false) == Termination.ACCEPTED;
    }

    private Termination signalChild() {
        try {
            Os.kill(mShellPid, OsConstants.SIGKILL);
            mTerminationRequested = true;
            return Termination.ACCEPTED;
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ESRCH) return Termination.ALREADY_EXITED;
            Logger.logWarn(mClient, LOG_TAG, "Failed sending SIGKILL: " + e.getMessage());
            return e.errno == OsConstants.EPERM ? Termination.PERMISSION_DENIED : Termination.UNAVAILABLE;
        }
    }

    /** Cleanup resources when the process exits. */
    private synchronized void cleanupResources() {
        if (mPty == null) return;
        try {
            mPty.close();
        } catch (IOException e) {
            Logger.logWarn(mClient, LOG_TAG, "Failed to close PTY: " + e.getMessage());
        } finally {
            mPty = null;
        }
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        mClient.onTitleChanged(this);
    }

    public synchronized boolean isRunning() {
        return mShellPid > 0;
    }

    /** Only valid if not {@link #isRunning()}. */
    public synchronized int getExitStatus() {
        return mShellExitStatus;
    }

    @Override
    public void onCopyTextToClipboard(String text) {
        mClient.onCopyTextToClipboard(this, text);
    }

    @Override
    public void onPasteTextFromClipboard() {
        mClient.onPasteTextFromClipboard(this);
    }

    @Override
    public void onBell() {
        mClient.onBell(this);
    }

    @Override
    public void onColorsChanged() {
        mClient.onColorsChanged(this);
    }

    public int getPid() {
        return mShellPid;
    }

    /** Returns the shell's working directory or null if it was unavailable. */
    public synchronized String getCwd() {
        if (mShellPid < 1) return null;
        try {
            return Os.readlink("/proc/" + mShellPid + "/cwd");
        } catch (ErrnoException e) {
            return null;
        }
    }

    @SuppressLint("HandlerLeak")
    class MainThreadHandler extends Handler {

        private final byte[] mReceiveBuffer = new byte[OUTPUT_QUEUE_BYTES];

        MainThreadHandler() {
            super(Looper.getMainLooper());
        }

        @Override
        public void handleMessage(Message msg) {
            boolean exiting = msg.what == MSG_PROCESS_EXITED;
            mOutputPending.set(false);
            int bytesRead = exiting ? mProcessToTerminalIOQueue.closeAndRead(mReceiveBuffer) :
                mProcessToTerminalIOQueue.read(mReceiveBuffer, false);
            if (bytesRead > 0) {
                mEmulator.append(mReceiveBuffer, bytesRead);
                notifyScreenUpdate();
            }

            if (exiting) {
                int exitCode = (Integer) msg.obj;
                mEmulator.finishInput();

                String exitDescription = "\r\n[Process completed";
                if (exitCode == UNKNOWN_EXIT_STATUS) {
                    exitDescription += " (status unavailable)";
                } else if (exitCode > 0) {
                    // Non-zero process exit.
                    exitDescription += " (code " + exitCode + ")";
                } else if (exitCode < 0) {
                    // Negated signal.
                    exitDescription += " (signal " + (-exitCode) + ")";
                }
                exitDescription += "]";

                byte[] bytesToWrite = exitDescription.getBytes(StandardCharsets.UTF_8);
                mEmulator.append(bytesToWrite, bytesToWrite.length);
                notifyScreenUpdate();

                mClient.onSessionFinished(TerminalSession.this);
            }
        }

    }

}
