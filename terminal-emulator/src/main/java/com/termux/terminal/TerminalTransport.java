package com.termux.terminal;

import java.io.IOException;

/**
 * Byte-stream transport backing a {@link TerminalSession} (e.g. SSH channel or Mosh SSP).
 * <p>
 * {@link #start}, {@link #resize} and {@link #close} are called on the main thread, so they must
 * hand network I/O to a thread of their own and return at once. {@link #write} is called on the
 * session's writer thread and may block.
 */
public interface TerminalTransport {
    interface Listener {
        /**
         * Called from any background I/O thread when remote output arrives. Blocks while the
         * terminal is behind (that is the back-pressure), so never call it on the main thread.
         * The data is copied before this returns.
         */
        void onOutput(byte[] data, int offset, int length);

        /**
         * Delivers a complete atomic screen frame (e.g. a Mosh diff) so the session can bracket
         * it with synchronized output (DECSET 2026) and avoid mid-frame tearing or clear flashes.
         * Defaults to {@link #onOutput} for listeners that inspect raw transport bytes.
         */
        default void onFrameOutput(byte[] data, int offset, int length) {
            onOutput(data, offset, length);
        }

        /**
         * Called once when the remote session terminates (0 = clean, >0 = exit code, <0 = error/drop).
         * Call it after the last {@link #onOutput} has returned: output after it is dropped.
         */
        void onClosed(int exitCode, String reason);
    }

    /** Start the transport once initial terminal dimensions are known. */
    void start(int columns, int rows, Listener listener);

    /**
     * Write user input bytes from the session writer thread. Input can arrive before the
     * connection is up: block (or buffer) until it is. An IOException means the connection is
     * lost and ends the session.
     */
    void write(byte[] data, int offset, int length) throws IOException;

    /** Notify remote endpoint of a settled terminal size change. */
    void resize(int columns, int rows);

    /**
     * Request a remote full-screen redraw at the current size (e.g. a zero-reflow SIGWINCH nudge
     * on SSH). Transports without an explicit redraw mechanism may ignore this.
     */
    default void refreshSize(int columns, int rows) {}

    /** Disconnect and release resources (must be idempotent). */
    void close();
}
