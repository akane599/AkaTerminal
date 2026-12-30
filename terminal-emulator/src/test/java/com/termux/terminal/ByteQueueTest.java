package com.termux.terminal;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ByteQueueTest {

    @Test
    public void nonBlockingReadOnEmpty_returnsZero_andWriteThenReadRoundTrips() {
        ByteQueue queue = new ByteQueue(8);
        byte[] dst = new byte[8];
        assertEquals(0, queue.read(dst, false));

        byte[] payload = new byte[]{1, 2, 3, 4, 5};
        assertTrue(queue.write(payload, 0, payload.length));

        int n = queue.read(dst, false);
        assertEquals(5, n);
        assertArrayEquals(payload, copyOf(dst, n));
        assertEquals(0, queue.read(dst, false));
    }

    @Test
    public void write_validatesOffsetAndLength() {
        ByteQueue queue = new ByteQueue(8);
        byte[] buf = new byte[]{10, 20, 30, 40, 50};

        assertThrows(IllegalArgumentException.class, () -> queue.write(buf, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> queue.write(buf, 0, -1));
        assertThrows(IllegalArgumentException.class, () -> queue.write(buf, 3, 3));
        assertThrows(IllegalArgumentException.class, () -> queue.write(buf, 5, 1));

        // Non-zero offset slice writes only the requested range.
        assertTrue(queue.write(buf, 1, 3));
        byte[] out = new byte[8];
        int n = queue.read(out, false);
        assertEquals(3, n);
        assertArrayEquals(new byte[]{20, 30, 40}, copyOf(out, n));
    }

    @Test
    public void circularWrapAround_preservesExactBytesAcrossManyCycles() {
        ByteQueue queue = new ByteQueue(8);

        // Advance mHead to index 5 by writing and reading 5 bytes.
        assertTrue(queue.write(new byte[]{1, 2, 3, 4, 5}, 0, 5));
        byte[] initial = new byte[5];
        assertEquals(5, queue.read(initial, false));
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, initial);

        // Write 8 bytes (exact capacity) starting at mHead=5 -> wraps across [5..7] and [0..4].
        byte[] full = new byte[]{11, 12, 13, 14, 15, 16, 17, 18};
        assertTrue(queue.write(full, 0, full.length));

        // Read in smaller chunks across the wrap boundary.
        byte[] firstChunk = new byte[2];
        byte[] secondChunk = new byte[4];
        byte[] thirdChunk = new byte[5];
        assertEquals(2, queue.read(firstChunk, false));
        assertEquals(4, queue.read(secondChunk, false));
        assertEquals(2, queue.read(thirdChunk, false));
        assertArrayEquals(new byte[]{11, 12}, firstChunk);
        assertArrayEquals(new byte[]{13, 14, 15, 16}, secondChunk);
        assertArrayEquals(new byte[]{17, 18}, copyOf(thirdChunk, 2));

        // Repeat varied-size writes/reads to cover every head/tail wrap combination.
        int nextIn = 0;
        int nextOut = 0;
        for (int round = 0; round < 40; round++) {
            int writeLen = (round % 5) + 1; // 1..5
            byte[] in = new byte[writeLen];
            for (int i = 0; i < writeLen; i++) in[i] = (byte) (nextIn++ & 0xFF);
            assertTrue(queue.write(in, 0, writeLen));

            int readCap = (round % 3) + 2; // 2..4
            byte[] out = new byte[readCap];
            int got = queue.read(out, false);
            for (int i = 0; i < got; i++) {
                assertEquals("byte mismatch at " + nextOut, (byte) (nextOut++ & 0xFF), out[i]);
            }
            if (nextIn - nextOut >= 4) {
                byte[] drain = new byte[8];
                int drained = queue.read(drain, false);
                for (int i = 0; i < drained; i++) {
                    assertEquals("drained byte mismatch at " + nextOut, (byte) (nextOut++ & 0xFF), drain[i]);
                }
            }
        }
        byte[] tail = new byte[8];
        int rem = queue.read(tail, false);
        for (int i = 0; i < rem; i++) {
            assertEquals((byte) (nextOut++ & 0xFF), tail[i]);
        }
        assertEquals(nextIn, nextOut);
    }

    @Test(timeout = 10_000)
    public void concurrentProducerAndConsumer_transfersDataLargerThanCapacityWithoutLoss() throws Exception {
        final int totalBytes = 8192;
        final byte[] expected = new byte[totalBytes];
        for (int i = 0; i < totalBytes; i++) expected[i] = (byte) ((i * 31 + 7) & 0xFF);

        ByteQueue queue = new ByteQueue(16);
        AtomicReference<Throwable> producerError = new AtomicReference<>();
        AtomicBoolean writeResult = new AtomicBoolean(false);

        Thread producer = new Thread(() -> {
            try {
                // Single write much larger than queue capacity exercises blocking wait() and notify().
                writeResult.set(queue.write(expected, 0, expected.length));
            } catch (Throwable t) {
                producerError.set(t);
            }
        }, "bytequeue-producer");
        producer.start();

        ByteArrayOutputStream received = new ByteArrayOutputStream(totalBytes);
        byte[] chunk = new byte[13]; // Coprime to queue size 16 to shift wrap offsets continuously.
        while (received.size() < totalBytes) {
            int n = queue.read(chunk, true);
            assertTrue("unexpected EOF before all bytes received", n > 0);
            received.write(chunk, 0, n);
        }

        producer.join(5_000);
        assertFalse("producer thread should finish cleanly", producer.isAlive());
        assertNull(producerError.get());
        assertTrue(writeResult.get());
        assertArrayEquals(expected, received.toByteArray());
    }

    @Test(timeout = 10_000)
    public void close_wakesBlockedReaderAndReturnsMinusOne() throws Exception {
        ByteQueue queue = new ByteQueue(8);
        CountDownLatch readerStarted = new CountDownLatch(1);
        CountDownLatch readerFinished = new CountDownLatch(1);
        AtomicInteger readResult = new AtomicInteger(Integer.MIN_VALUE);

        Thread reader = new Thread(() -> {
            readerStarted.countDown();
            readResult.set(queue.read(new byte[8], true));
            readerFinished.countDown();
        }, "bytequeue-blocked-reader");
        reader.start();

        assertTrue(readerStarted.await(5, TimeUnit.SECONDS));
        awaitWaitingState(reader);

        queue.close();
        queue.close(); // Idempotent double close.
        assertTrue("blocked reader must wake on close()", readerFinished.await(5, TimeUnit.SECONDS));
        assertEquals(-1, readResult.get());

        // Subsequent non-blocking and blocking reads on a closed queue return -1.
        assertEquals(-1, queue.read(new byte[4], false));
        assertEquals(-1, queue.read(new byte[4], true));

        // Closing a queue with buffered unread bytes also causes read() to return -1.
        ByteQueue nonEmpty = new ByteQueue(8);
        assertTrue(nonEmpty.write(new byte[]{1, 2, 3}, 0, 3));
        nonEmpty.close();
        assertEquals(-1, nonEmpty.read(new byte[8], false));
    }

    @Test(timeout = 10_000)
    public void close_wakesBlockedWriterAndReturnsFalse() throws Exception {
        ByteQueue queue = new ByteQueue(4);
        assertTrue(queue.write(new byte[]{1, 2, 3, 4}, 0, 4));

        CountDownLatch writerStarted = new CountDownLatch(1);
        CountDownLatch writerFinished = new CountDownLatch(1);
        AtomicBoolean writeResult = new AtomicBoolean(true);

        Thread writer = new Thread(() -> {
            writerStarted.countDown();
            writeResult.set(queue.write(new byte[]{5, 6}, 0, 2));
            writerFinished.countDown();
        }, "bytequeue-blocked-writer");
        writer.start();

        assertTrue(writerStarted.await(5, TimeUnit.SECONDS));
        awaitWaitingState(writer);

        queue.close();
        assertTrue("blocked writer must wake on close()", writerFinished.await(5, TimeUnit.SECONDS));
        assertFalse("write interrupted by close() must return false", writeResult.get());

        // Writing to an already-closed queue immediately returns false.
        assertFalse(queue.write(new byte[]{7}, 0, 1));
    }

    @Test(timeout = 10_000)
    public void interruptDuringBlockedReadAndWrite_continuesWaitingUntilCompleted() throws Exception {
        // 1. Blocked reader interrupted before data arrives still reads the written bytes.
        ByteQueue readQueue = new ByteQueue(8);
        CountDownLatch readerStarted = new CountDownLatch(1);
        CountDownLatch readerDone = new CountDownLatch(1);
        byte[] readBuf = new byte[8];
        AtomicInteger readCount = new AtomicInteger(-99);

        Thread reader = new Thread(() -> {
            readerStarted.countDown();
            readCount.set(readQueue.read(readBuf, true));
            readerDone.countDown();
        }, "bytequeue-interrupt-reader");
        reader.start();

        assertTrue(readerStarted.await(5, TimeUnit.SECONDS));
        awaitWaitingState(reader);
        reader.interrupt();
        awaitWaitingState(reader);

        assertTrue(readQueue.write(new byte[]{42, 43}, 0, 2));
        assertTrue(readerDone.await(5, TimeUnit.SECONDS));
        assertEquals(2, readCount.get());
        assertArrayEquals(new byte[]{42, 43}, copyOf(readBuf, 2));

        // 2. Blocked writer interrupted while buffer is full still completes once space opens.
        ByteQueue writeQueue = new ByteQueue(4);
        assertTrue(writeQueue.write(new byte[]{1, 2, 3, 4}, 0, 4));
        CountDownLatch writerStarted = new CountDownLatch(1);
        CountDownLatch writerDone = new CountDownLatch(1);
        AtomicBoolean writerOk = new AtomicBoolean(false);

        Thread writer = new Thread(() -> {
            writerStarted.countDown();
            writerOk.set(writeQueue.write(new byte[]{5, 6}, 0, 2));
            writerDone.countDown();
        }, "bytequeue-interrupt-writer");
        writer.start();

        assertTrue(writerStarted.await(5, TimeUnit.SECONDS));
        awaitWaitingState(writer);
        writer.interrupt();
        awaitWaitingState(writer);

        byte[] drained = new byte[4];
        assertEquals(4, writeQueue.read(drained, false));
        assertTrue(writerDone.await(5, TimeUnit.SECONDS));
        assertTrue(writerOk.get());

        byte[] after = new byte[4];
        assertEquals(2, writeQueue.read(after, false));
        assertArrayEquals(new byte[]{5, 6}, copyOf(after, 2));
    }

    private static void awaitWaitingState(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.WAITING) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Thread did not reach WAITING state (current: " + thread.getState() + ")");
            }
            Thread.sleep(5);
        }
    }

    private static byte[] copyOf(byte[] src, int len) {
        byte[] out = new byte[len];
        System.arraycopy(src, 0, out, 0, len);
        return out;
    }
}
