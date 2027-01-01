package com.termux.terminal;

import android.os.Handler;
import android.os.Looper;
import android.os.Message;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * A terminal session: a {@link TerminalTransport} (an SSH channel, a Mosh connection) coupled to a
 * terminal interface.
 * <p>
 * Nothing is started by the constructor. When the size is made known by a call to
 * {@link #updateSize(int, int, int, int)} terminal emulation begins and the transport is started with that
 * size. All terminal emulation and callback methods are performed on the main thread.
 * <p>
 * The session may be closed by using the {@link #finishIfRunning()} method.
 * <p>
 * NOTE: The terminal session may outlive the EmulatorView, so be careful with callbacks!
 */
public final class TerminalSession extends TerminalOutput {

    private static final String LOG_TAG = "TerminalSession";

    static final int MSG_NEW_INPUT = 1;
    static final int MSG_PROCESS_EXITED = 4;

    private static final int QUEUE_SIZE = 16384;
    private static final int CHUNK_SIZE = 4096;
    /** Bytes fed to {@link TerminalEmulator#append} between main-thread budget checks. */
    static final int DRAIN_SLICE_BYTES = 1024;
    /** Per-message main-thread time budget before yielding to the looper (8 ms). */
    static final long DEFAULT_DRAIN_BUDGET_NS = 8_000_000L;
    /** Safety deadline for DECSET 2026 synchronized output so an unclosed block never freezes UI. */
    static final long SYNC_OUTPUT_TIMEOUT_MS = 100L;
    /** Finished frames that follow each other faster than a display shows them are not all painted. */
    private static final long MIN_FRAME_INTERVAL_NS = 16_000_000L;
    private static final byte[] SYNC_OUTPUT_START = "\u001b[?2026h".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SYNC_OUTPUT_END = "\u001b[?2026l".getBytes(StandardCharsets.US_ASCII);
    /** With this much input waiting the connection is stalled, and more typing is dropped. */
    private static final int INPUT_LIMIT = 2 * 1024 * 1024;

    public final String mHandle = UUID.randomUUID().toString();

    TerminalEmulator mEmulator;

    /**
     * A queue written to from the transport's I/O thread when remote output arrives, and read by
     * main thread to process by terminal emulator.
     */
    final ByteQueue mProcessToTerminalIOQueue = new ByteQueue(QUEUE_SIZE);
    /**
     * A queue written to from the main thread due to user interaction, and read by the writer
     * thread which forwards to {@link TerminalTransport#write}. Writing to it never blocks.
     */
    final InputQueue mTerminalToProcessIOQueue = new InputQueue(INPUT_LIMIT);
    /** Held by the I/O thread delivering output (see {@link #queueOutput}). */
    private final Object mOutputLock = new Object();
    /** Buffer to write translate code points into utf8 before writing to mTerminalToProcessIOQueue */
    private final byte[] mUtf8InputBuffer = new byte[5];
    /** Main thread only. As large as the queue, so one message always empties it. */
    private final byte[] mReceiveBuffer = new byte[QUEUE_SIZE];
    /** Main thread only. Current unread range within {@link #mReceiveBuffer}. */
    private int mReceiveOffset;
    private int mReceiveLength;

    /** Callback which gets notified when a session finishes or changes title. */
    TerminalSessionClient mClient;

    private final TerminalTransport mTransport;
    private final Integer mTranscriptRows;
    private final MainThread mMainThreadHandler;
    private final LongSupplier mNanoTime;
    private final long mDrainBudgetNs;

    /** Whether the transport was started (it is not until the size is known). */
    private volatile boolean mStarted;

    /** True until the end of the session was processed on the main thread, also before the start. */
    private volatile boolean mRunning = true;

    /** Set by whoever ends the session first; later ends are ignored. */
    private final AtomicBoolean mEnded = new AtomicBoolean();

    /** True while a MSG_NEW_INPUT waits in the looper: one is enough, as it empties the queue. */
    private final AtomicBoolean mDrainScheduled = new AtomicBoolean();

    private final AtomicBoolean mTransportClosed = new AtomicBoolean();

    /** Only valid once {@link #mRunning} is false. */
    private volatile int mExitStatus;

    /** Set by the application for user identification of session, not by terminal. */
    public String mSessionName;

    /** Applies settled window sizes to the transport; null until it starts. */
    private PtySizeCoalescer mPtySize;

    /** Main thread only. Tracks deferred repaints while DECSET 2026 synchronized output is active. */
    private boolean mPendingSyncUpdate;
    /** Written on the main thread only. */
    private volatile int mUserInputCount;

    private boolean mSyncFlushScheduled;
    private final Runnable mSyncFlush = this::flushSynchronizedUpdate;
    /** Main thread only. When the client was last told to repaint. */
    private long mLastScreenUpdateNs;

    public TerminalSession(TerminalTransport transport, Integer transcriptRows, TerminalSessionClient client) {
        this(transport, transcriptRows, client, null, System::nanoTime, DEFAULT_DRAIN_BUDGET_NS);
    }

    /** For tests: {@code mainThread} stands in for the main looper (null uses the looper). */
    TerminalSession(TerminalTransport transport, Integer transcriptRows, TerminalSessionClient client, MainThread mainThread) {
        this(transport, transcriptRows, client, mainThread, System::nanoTime, DEFAULT_DRAIN_BUDGET_NS);
    }

    /** For tests: overrides the clock and per-message main-thread drain budget. */
    TerminalSession(TerminalTransport transport, Integer transcriptRows, TerminalSessionClient client,
                    MainThread mainThread, LongSupplier nanoTime, long drainBudgetNs) {
        this.mTransport = transport;
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
        this.mMainThreadHandler = mainThread != null ? mainThread : new MainThreadHandler();
        this.mNanoTime = nanoTime != null ? nanoTime : System::nanoTime;
        this.mDrainBudgetNs = drainBudgetNs;
        this.mLastScreenUpdateNs = this.mNanoTime.getAsLong() - MIN_FRAME_INTERVAL_NS;
    }

    /**
     * @param client The {@link TerminalSessionClient} interface implementation to allow
     *               for communication between {@link TerminalSession} and its client.
     */
    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mClient = client;

        if (mEmulator != null)
            mEmulator.updateTerminalSessionClient(client);
    }

    /** Inform the transport of the new size and reflow or initialize the emulator. */
    public void updateSize(int columns, int rows) {
        if (mEmulator == null) {
            initializeEmulator(columns, rows, 0, 0);
        } else {
            // The remote pty follows once the size settles (PtySizeCoalescer); the grid follows now.
            if (mPtySize != null && (columns != mEmulator.mColumns || rows != mEmulator.mRows)) mPtySize.request(columns, rows);
            mEmulator.resize(columns, rows);
        }
    }

    /** Inform the transport of the new size and reflow or initialize the emulator. */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) {
            initializeEmulator(columns, rows, cellWidthPixels, cellHeightPixels);
        } else {
            // The remote pty follows once the size settles (PtySizeCoalescer); the grid follows now.
            if (mPtySize != null && (columns != mEmulator.mColumns || rows != mEmulator.mRows)) mPtySize.request(columns, rows);
            mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        }
    }

    /** The terminal title as set through escape sequences or null if none set. */
    public String getTitle() {
        return (mEmulator == null) ? null : mEmulator.getTitle();
    }

    /**
     * Set the terminal emulator's window size and start terminal emulation.
     *
     * @param columns The number of columns in the terminal window.
     * @param rows    The number of rows in the terminal window.
     */
    public void initializeEmulator(int columns, int rows) {
        initializeEmulator(columns, rows, 0, 0);
    }

    /**
     * Set the terminal emulator's window size and start terminal emulation.
     *
     * @param columns          The number of columns in the terminal window.
     * @param rows             The number of rows in the terminal window.
     * @param cellWidthPixels  The width of a single terminal cell in pixels.
     * @param cellHeightPixels The height of a single terminal cell in pixels.
     */
    public void initializeEmulator(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        mEmulator = new TerminalEmulator(this, columns, rows, cellWidthPixels, cellHeightPixels, mTranscriptRows, mClient);

        // Closed before it was ever shown: there is nothing to connect.
        if (mStarted || mEnded.get()) return;
        mStarted = true;

        mPtySize = new PtySizeCoalescer(mMainThreadHandler, new PtySizeCoalescer.Sink() {
            @Override
            public void apply(int cols, int newRows) {
                if (isRunning()) mTransport.resize(cols, newRows);
            }

            @Override
            public void restored(int cols, int newRows) {
                if (isRunning()) mTransport.refreshSize(cols, newRows);
            }
        }, PtySizeCoalescer.DELAY_MS, columns, rows);

        new Thread(this::forwardInput, "TermSessionOutputWriter[" + mHandle + "]").start();

        mTransport.start(columns, rows, new TerminalTransport.Listener() {
            @Override
            public void onOutput(byte[] data, int offset, int length) {
                queueOutput(data, offset, length);
            }

            @Override
            public void onFrameOutput(byte[] data, int offset, int length) {
                queueFrameOutput(data, offset, length);
            }

            @Override
            public void onClosed(int exitCode, String reason) {
                end(exitCode, reason);
            }
        });
    }

    /**
     * Queues remote output for the main thread. In chunks, each followed by {@link #scheduleDrain}: one
     * buffer larger than the queue would otherwise block here with the main thread never told to drain it.
     */
    private void queueOutput(byte[] data, int offset, int length) {
        // One producer at a time: ByteQueue wakes a single waiter, and output must not interleave.
        synchronized (mOutputLock) {
            queueChunksLocked(data, offset, length);
        }
    }

    /**
     * Brackets a complete remote screen frame (e.g. a Mosh diff) with DECSET 2026 synchronized
     * output inside {@link #mOutputLock} so multi-chunk repaints never flash blank or tear.
     */
    private void queueFrameOutput(byte[] data, int offset, int length) {
        if (length <= 0) return;
        synchronized (mOutputLock) {
            if (mEnded.get()) return;
            if (!queueChunksLocked(SYNC_OUTPUT_START, 0, SYNC_OUTPUT_START.length)) return;
            if (!queueChunksLocked(data, offset, length)) return;
            queueChunksLocked(SYNC_OUTPUT_END, 0, SYNC_OUTPUT_END.length);
        }
    }

    private boolean queueChunksLocked(byte[] data, int offset, int length) {
        while (length > 0 && !mEnded.get()) {
            int chunk = Math.min(length, CHUNK_SIZE);
            if (!mProcessToTerminalIOQueue.write(data, offset, chunk)) return false;
            scheduleDrain();
            offset += chunk;
            length -= chunk;
        }
        return !mEnded.get();
    }

    /** From any thread, after the output was queued. */
    private void scheduleDrain() {
        if (mDrainScheduled.compareAndSet(false, true)) mMainThreadHandler.send(MSG_NEW_INPUT, 0, null);
    }

    /** The writer thread: forwards user input until the session ends or the connection is lost. */
    private void forwardInput() {
        final byte[] buffer = new byte[CHUNK_SIZE];
        try {
            while (true) {
                int bytesToWrite = mTerminalToProcessIOQueue.read(buffer);
                if (bytesToWrite == -1) return;
                mTransport.write(buffer, 0, bytesToWrite);
            }
        } catch (IOException e) {
            // Nobody reads the queue any more: close it, or typing would go on filling it.
            mTerminalToProcessIOQueue.close();
            end(-1, e.getMessage());
        }
    }

    /** Ends the session once, from any thread; the main thread does the rest. */
    private void end(int exitCode, String reason) {
        if (mEnded.compareAndSet(false, true)) {
            mMainThreadHandler.send(MSG_PROCESS_EXITED, exitCode, reason);
        }
    }

    /**
     * Write data to the transport. Never blocks, from any thread: if the connection has stalled for so
     * long that the queue is full, the data is dropped as a whole.
     */
    @Override
    public void write(byte[] data, int offset, int count) {
        if (!mStarted || !mRunning || count <= 0) return;
        if (!mTerminalToProcessIOQueue.offer(data, offset, count) && !mEnded.get()) {
            Logger.logWarn(mClient, LOG_TAG, "The connection is stalled: dropped " + count + " bytes of input");
        }
    }

    /** AkaTerminal: typing, a tap or a scroll goes to the program. On the main thread, before it is written. */
    public void noteUserInput() {
        mUserInputCount++;
    }

    /** Changes with every input of the user. A paste that had to wait can tell by it that it would come too late. */
    public int getUserInputCount() {
        return mUserInputCount;
    }

    /** Write the Unicode code point to the terminal encoded in UTF-8. */
    public void writeCodePoint(boolean prependEscape, int codePoint) {
        if (codePoint > 1114111 || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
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
        mLastScreenUpdateNs = mNanoTime.getAsLong();
        mClient.onTextChanged(this);
    }

    /** Reset state for terminal emulator state. */
    public void reset() {
        cancelPendingSyncFlush();
        mEmulator.reset();
        notifyScreenUpdate();
    }

    /**
     * Ends an open synchronized-output block, repaints locally, and asks the transport
     * to trigger a remote redraw at the current grid dimensions (useful after tmux/TUI desync).
     */
    public void forceRefresh() {
        cancelPendingSyncFlush();
        if (mEmulator == null) return;
        mEmulator.endSynchronizedOutput();
        if (isRunning()) {
            mTransport.refreshSize(mEmulator.mColumns, mEmulator.mRows);
            if (mPtySize != null) mPtySize.markApplied(mEmulator.mColumns, mEmulator.mRows);
        }
        notifyScreenUpdate();
    }

    private void cancelPendingSyncFlush() {
        mPendingSyncUpdate = false;
        if (mSyncFlushScheduled) {
            mSyncFlushScheduled = false;
            mMainThreadHandler.cancel(mSyncFlush);
        }
    }

    private void flushSynchronizedUpdate() {
        mSyncFlushScheduled = false;
        if (!mRunning || !mPendingSyncUpdate) return;
        mPendingSyncUpdate = false;
        // Otherwise a block that is never closed would hold back all later output as well.
        mEmulator.endSynchronizedOutput();
        notifyScreenUpdate();
    }

    /**
     * Finish this terminal session by closing its transport. Also ends a session that was never
     * started, and one whose transport doesn't report its own end.
     */
    public void finishIfRunning() {
        if (!mRunning) return;
        // First, so that a write cut short by the close doesn't make this look like an error.
        end(0, null);
        closeQueues();
        closeTransport();
    }

    private void closeQueues() {
        mTerminalToProcessIOQueue.close();
        mProcessToTerminalIOQueue.close();
    }

    private void closeTransport() {
        if (mTransportClosed.compareAndSet(false, true)) mTransport.close();
    }

    /** Cleanup resources when the session ends. */
    void cleanupResources(int exitStatus) {
        mExitStatus = exitStatus;
        mRunning = false;
        mReceiveOffset = 0;
        mReceiveLength = 0;

        if (mPtySize != null) mPtySize.cancel();
        cancelPendingSyncFlush();

        // Stops the writer thread and releases an I/O thread blocked on output.
        closeQueues();
        closeTransport();
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        mClient.onTitleChanged(this);
    }

    public boolean isRunning() {
        return mRunning;
    }

    /** Only valid if not {@link #isRunning()}. */
    public int getExitStatus() {
        return mExitStatus;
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

    /** Always 0: the shell is a process on the remote host. */
    public int getPid() {
        return 0;
    }

    /** Always null: the remote shell's working directory is not known here. */
    public String getCwd() {
        return null;
    }

    /** Runs on the main thread for every message sent through {@link #mMainThreadHandler}. */
    void handleMessage(int what, int exitCode, String reason) {
        if (!mRunning) return;
        if (what == MSG_PROCESS_EXITED) {
            boolean morePending = drainOutput(true);
            if (morePending) {
                mMainThreadHandler.send(MSG_PROCESS_EXITED, exitCode, reason);
                return;
            }
            cleanupResources(exitCode);
            if (mEmulator != null) {
                mEmulator.abortPendingEscapeForStatusMessage();
                byte[] message = exitMessage(exitCode, reason).getBytes(StandardCharsets.UTF_8);
                mEmulator.append(message, message.length);
                notifyScreenUpdate();
            }
            mClient.onSessionFinished(this);
        } else {
            // First, so that output queued during the drain announces itself.
            mDrainScheduled.set(false);
            if (drainOutput(false)) scheduleDrain();
        }
    }

    /** Whether what was read from the queue but not yet processed ends another synchronized block. */
    private boolean isSyncBlockEndUnread() {
        for (int i = mReceiveOffset; i <= mReceiveLength - SYNC_OUTPUT_END.length; i++) {
            int matched = 0;
            while (matched < SYNC_OUTPUT_END.length && mReceiveBuffer[i + matched] == SYNC_OUTPUT_END[matched]) matched++;
            if (matched == SYNC_OUTPUT_END.length) return true;
        }
        return false;
    }

    /**
     * Drains queued remote output into the emulator within {@link #mDrainBudgetNs}.
     *
     * @param drainUntilQueueEmpty when true (exit path), keeps reading from the queue until empty
     *                             or the time budget is exceeded.
     * @return true if unread output remains, or may remain, and the caller must yield and re-post.
     */
    private boolean drainOutput(boolean drainUntilQueueEmpty) {
        final long startNs = mNanoTime.getAsLong();
        boolean appendedAny = false;
        boolean budgetExceeded = false;
        // Finishing what an earlier turn left does not look at the queue, so it takes one more turn.
        final boolean hadLeftover = !drainUntilQueueEmpty && mReceiveOffset < mReceiveLength;

        do {
            if (mReceiveOffset >= mReceiveLength) {
                int bytesRead = mProcessToTerminalIOQueue.read(mReceiveBuffer, false);
                if (bytesRead <= 0) {
                    mReceiveOffset = 0;
                    mReceiveLength = 0;
                    break;
                }
                mReceiveOffset = 0;
                mReceiveLength = bytesRead;
            }

            if (mEmulator == null) {
                mReceiveOffset = 0;
                mReceiveLength = 0;
                break;
            }

            while (mReceiveOffset < mReceiveLength) {
                int slice = Math.min(DRAIN_SLICE_BYTES, mReceiveLength - mReceiveOffset);
                int completedBlocks = mEmulator.getSyncBlocksCompleted();
                mReceiveOffset += mEmulator.appendUntilSyncBlockEnd(mReceiveBuffer, mReceiveOffset, slice);
                appendedAny = true;
                if (mEmulator.getSyncBlocksCompleted() != completedBlocks) {
                    // The pending flush was for this block; one that follows gets a deadline of its own.
                    cancelPendingSyncFlush();
                    // Yield, so that the finished frame is painted before the next one draws over it. Soon after a
                    // repaint only if no other frame that is finished as well follows.
                    if (!drainUntilQueueEmpty && (mNanoTime.getAsLong() - mLastScreenUpdateNs >= MIN_FRAME_INTERVAL_NS
                        || !isSyncBlockEndUnread())) break;
                }
                if (mDrainBudgetNs > 0 && (mNanoTime.getAsLong() - startNs) >= mDrainBudgetNs) {
                    budgetExceeded = true;
                    break;
                }
            }
        } while (drainUntilQueueEmpty && !budgetExceeded);

        if (appendedAny) {
            if (!drainUntilQueueEmpty && mEmulator != null && mEmulator.isSynchronizedOutputActive()) {
                mPendingSyncUpdate = true;
                if (!mSyncFlushScheduled) {
                    mSyncFlushScheduled = true;
                    mMainThreadHandler.postDelayed(mSyncFlush, SYNC_OUTPUT_TIMEOUT_MS);
                }
            } else {
                cancelPendingSyncFlush();
                notifyScreenUpdate();
            }
        }
        if (hadLeftover || mReceiveOffset < mReceiveLength) return true;
        return drainUntilQueueEmpty && budgetExceeded;
    }

    private static final int MAX_EXIT_REASON_LENGTH = 512;

    private static String exitMessage(int exitCode, String reason) {
        String description = exitCode < 0 ? "Disconnected" : "Session ended";
        if (exitCode > 0) description += " (code " + exitCode + ")";
        String sanitized = sanitizeReason(reason);
        if (!sanitized.isEmpty()) description += ": " + sanitized;
        return "\r\n[" + description + "]";
    }

    private static String sanitizeReason(String reason) {
        if (reason == null || reason.isEmpty()) return "";
        StringBuilder out = new StringBuilder(Math.min(reason.length(), MAX_EXIT_REASON_LENGTH));
        for (int i = 0; i < reason.length() && out.length() < MAX_EXIT_REASON_LENGTH; i++) {
            char c = reason.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t') {
                out.append(' ');
            } else if (c >= 0x20 && c != 0x7F && (c < 0x80 || c > 0x9F)) {
                if (Character.isHighSurrogate(c) && out.length() + 1 >= MAX_EXIT_REASON_LENGTH) break;
                out.append(c);
            }
        }
        return out.toString().trim();
    }

    /** The main thread, behind a seam so that JVM tests can run its messages by hand. */
    interface MainThread extends PtySizeCoalescer.Scheduler {
        /** Has {@link #handleMessage} called on the main thread, in the order of the sends. */
        void send(int what, int exitCode, String reason);
    }

    private final class MainThreadHandler implements MainThread, Handler.Callback {

        private final Handler mHandler = new Handler(Looper.getMainLooper(), this);

        @Override
        public void send(int what, int exitCode, String reason) {
            mHandler.sendMessage(mHandler.obtainMessage(what, exitCode, 0, reason));
        }

        @Override
        public void postDelayed(Runnable task, long delayMs) {
            mHandler.postDelayed(task, delayMs);
        }

        @Override
        public void cancel(Runnable task) {
            mHandler.removeCallbacks(task);
        }

        @Override
        public boolean handleMessage(Message msg) {
            TerminalSession.this.handleMessage(msg.what, msg.arg1, (String) msg.obj);
            return true;
        }
    }

}
