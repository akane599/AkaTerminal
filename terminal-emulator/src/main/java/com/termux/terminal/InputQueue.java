package com.termux.terminal;

/**
 * User input on its way to the transport. Unlike {@link ByteQueue} it grows instead of making the
 * producer wait: that is the main thread, and a stalled connection must not freeze it.
 */
final class InputQueue {

    private static final int INITIAL_CAPACITY = 4096;

    private final int mSoftLimit;
    private byte[] mBuffer = new byte[INITIAL_CAPACITY];
    private int mHead;
    private int mStoredBytes;
    private boolean mOpen = true;

    /** @param softLimit nothing more is taken once this many bytes wait; what passes it is taken whole */
    InputQueue(int softLimit) {
        mSoftLimit = softLimit;
    }

    /** Drops what is left and ends {@link #read}. */
    synchronized void close() {
        mOpen = false;
        mBuffer = new byte[0];
        mHead = 0;
        mStoredBytes = 0;
        notifyAll();
    }

    /**
     * Queues a copy of the data without ever waiting. All or nothing, so that an escape sequence is
     * never cut in half.
     *
     * @return false if the queue is full or closed
     */
    synchronized boolean offer(byte[] data, int offset, int length) {
        if (!mOpen || mStoredBytes >= mSoftLimit) return false;
        makeRoom(length);
        System.arraycopy(data, offset, mBuffer, mHead + mStoredBytes, length);
        mStoredBytes += length;
        notifyAll();
        return true;
    }

    /** Waits for input and returns how much was read, or -1 once closed. */
    synchronized int read(byte[] into) {
        while (mStoredBytes == 0 && mOpen) {
            try {
                wait();
            } catch (InterruptedException e) {
                // Ignore.
            }
        }
        if (!mOpen) return -1;

        int count = Math.min(into.length, mStoredBytes);
        System.arraycopy(mBuffer, mHead, into, 0, count);
        mHead += count;
        mStoredBytes -= count;
        if (mStoredBytes == 0) {
            mHead = 0;
            // A large paste is over: don't keep its memory.
            if (mBuffer.length > INITIAL_CAPACITY) mBuffer = new byte[INITIAL_CAPACITY];
        }
        return count;
    }

    private void makeRoom(int length) {
        int needed = Math.addExact(mStoredBytes, length);
        if (mHead + (long) needed <= mBuffer.length) return;
        // Doubled, or many small writes would copy everything each time.
        long capacity = Math.max(needed, Math.min(2L * mBuffer.length, 2L * mSoftLimit));
        byte[] target = needed <= mBuffer.length / 2 ? mBuffer : new byte[(int) capacity];
        System.arraycopy(mBuffer, mHead, target, 0, mStoredBytes);
        mBuffer = target;
        mHead = 0;
    }
}
