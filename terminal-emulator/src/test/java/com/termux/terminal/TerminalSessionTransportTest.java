package com.termux.terminal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** A {@link TerminalSession} over a {@link TerminalTransport}; the test thread plays the main thread. */
public class TerminalSessionTransportTest {

    private static final int COLUMNS = 40;
    private static final int ROWS = 4;
    private static final int TIMEOUT_MS = 5000;

    private final FakeTransport transport = new FakeTransport();
    private final FakeMainThread mainThread = new FakeMainThread();
    private final RecordingClient client = new RecordingClient();
    private final TerminalSession session = new TerminalSession(transport, 100, client, mainThread);
    /** Set by {@link #startOnVirtualTime()}. */
    private TerminalSession timedSession;

    @After
    public void stopWriterThread() {
        session.finishIfRunning();
        if (timedSession != null) timedSession.finishIfRunning();
    }

    /** Starts a session whose clock only moves with {@link FakeMainThread#advance}, over the same fakes. */
    private TerminalSession startOnVirtualTime() {
        timedSession = new TerminalSession(transport, 100, client, mainThread,
            () -> mainThread.nowMs * 1_000_000L, TerminalSession.DEFAULT_DRAIN_BUDGET_NS);
        timedSession.updateSize(COLUMNS, ROWS);
        return timedSession;
    }

    @Test
    public void transportStartsOnce_withTheFirstSize() {
        assertTrue(session.isRunning());
        assertNull(session.getEmulator());
        assertTrue(transport.starts.isEmpty());

        session.updateSize(COLUMNS, ROWS);
        session.updateSize(COLUMNS + 1, ROWS);

        assertEquals(List.of("40x4"), transport.starts);
        assertTrue(session.isRunning());
        assertEquals(0, session.getPid());
        assertNull(session.getCwd());
    }

    @Test
    public void remoteOutput_reachesTheEmulator_andNotifiesTheClient() {
        session.updateSize(COLUMNS, ROWS);
        byte[] data = bytes("xxhello\u001b]0;web-01\u0007yy");
        transport.listener.onOutput(data, 2, data.length - 4);
        assertEquals("", screenText());

        mainThread.runMessages(session);

        assertEquals("hello", screenText());
        assertEquals("web-01", session.getTitle());
        assertEquals(1, client.textChanges);
    }

    @Test(timeout = 4 * TIMEOUT_MS)
    public void outputLargerThanTheQueue_arrivesWhole() throws Exception {
        session.updateSize(COLUMNS, ROWS);
        StringBuilder sent = new StringBuilder();
        for (int i = 0; i < 12000; i++) sent.append(i).append("\r\n");
        byte[] data = bytes(sent.toString());
        assertTrue(data.length > 3 * 16384);

        // One call, as an SSH channel would deliver a large packet; it blocks until drained.
        Thread io = new Thread(() -> transport.listener.onOutput(data, 0, data.length));
        io.start();
        while (io.isAlive()) {
            mainThread.runMessages(session);
            io.join(1);
        }
        mainThread.runMessages(session);

        assertTrue(screenText(), screenText().endsWith("11998\n11999"));
    }

    @Test
    public void userInput_reachesTheTransport_onlyOnceStarted() throws Exception {
        session.write("lost");
        session.updateSize(COLUMNS, ROWS);
        session.write("ls\r");
        assertEquals("ls\r", transport.awaitInput(3));
        session.writeCodePoint(true, 'ş');
        assertEquals("\u001bş", transport.awaitInput(3));
        session.write(new byte[0], 0, 0);
    }

    @Test
    public void terminalReplies_goBackThroughTheTransport() throws Exception {
        session.updateSize(COLUMNS, ROWS);
        transport.receive("\u001b[6n");
        mainThread.runMessages(session);
        assertEquals("\u001b[1;1R", transport.awaitInput(6));
    }

    @Test
    public void resizeBurst_reachesTheTransportOnce_whileTheGridFollowsAtOnce() {
        session.updateSize(COLUMNS, 40);
        for (int rows = 39; rows >= 20; rows--) session.updateSize(COLUMNS, rows);
        assertEquals(20, session.getEmulator().mRows);
        assertTrue(transport.resizes.isEmpty());

        mainThread.runDelayed();

        assertEquals(List.of("40x20"), transport.resizes);
    }

    @Test
    public void resizeBurstThatEndsWhereItStarted_asksForARedraw() {
        // The alternate screen keeps no rows that a smaller grid pushed out.
        session.updateSize(COLUMNS, 10);
        transport.receive("\u001b[?1049hline-1\r\nline-2\r\nline-3\r\nline-4\r\nline-5\r\nline-6");
        mainThread.runMessages(session);
        session.updateSize(COLUMNS, 6);
        session.updateSize(COLUMNS, 10);
        mainThread.runDelayed();

        assertTrue(transport.resizes.toString(), transport.resizes.isEmpty());
        assertEquals(List.of("40x10"), transport.refreshes);
    }

    @Test
    public void sizeOfTheGrid_orOneChange_asksForNoRedraw() {
        session.updateSize(COLUMNS, ROWS);
        session.updateSize(COLUMNS, ROWS);
        mainThread.runDelayed();
        session.updateSize(COLUMNS, 8);
        mainThread.runDelayed();

        assertEquals(List.of("40x8"), transport.resizes);
        assertTrue(transport.refreshes.toString(), transport.refreshes.isEmpty());
    }

    @Test
    public void pendingResize_isDroppedWhenTheSessionEnds() {
        session.updateSize(COLUMNS, ROWS);
        session.updateSize(COLUMNS, 20);
        transport.listener.onClosed(0, null);
        mainThread.runMessages(session);
        mainThread.runDelayed();
        assertTrue(transport.resizes.isEmpty());
    }

    @Test
    public void finishIfRunning_closesOnce_andEndsCleanly() {
        session.updateSize(COLUMNS, ROWS);
        session.finishIfRunning();
        session.finishIfRunning();
        // The transport's own report comes late, and as an error.
        transport.listener.onClosed(-1, "socket closed");
        mainThread.runMessages(session);
        session.finishIfRunning();
        mainThread.runMessages(session);

        assertEquals(1, transport.closes);
        assertEquals(1, client.finished);
        assertFalse(session.isRunning());
        assertEquals(0, session.getExitStatus());
        assertEquals("[Session ended]", screenText());
    }

    @Test
    public void finishBeforeStart_ends_andNeverConnects() {
        session.finishIfRunning();
        mainThread.runMessages(session);
        assertFalse(session.isRunning());
        assertEquals(1, client.finished);

        session.updateSize(COLUMNS, ROWS);

        assertNotNull(session.getEmulator());
        assertTrue(transport.starts.isEmpty());
    }

    @Test
    public void remoteExit_showsLastOutputThenTheCode_andReleasesTheTransport() {
        session.updateSize(COLUMNS, ROWS);
        transport.receive("bye");
        transport.listener.onClosed(3, null);
        transport.listener.onClosed(0, "again");
        assertTrue(session.isRunning());

        mainThread.runMessages(session);

        assertFalse(session.isRunning());
        assertEquals(3, session.getExitStatus());
        assertEquals("bye\n[Session ended (code 3)]", screenText());
        assertEquals(1, client.finished);
        assertEquals(1, transport.closes);
        // Late output and typing go nowhere, and don't block.
        transport.receive("late");
        session.write(new byte[100_000], 0, 100_000);
        mainThread.runMessages(session);
        assertEquals("bye\n[Session ended (code 3)]", screenText());
    }

    @Test
    public void droppedConnection_showsTheReason() {
        session.updateSize(COLUMNS, ROWS);
        transport.listener.onClosed(-1, "Connection reset");
        mainThread.runMessages(session);
        assertEquals(-1, session.getExitStatus());
        assertEquals("[Disconnected: Connection reset]", screenText());
    }

    @Test
    public void droppedConnection_sanitizesControlSequencesInReason() {
        session.updateSize(80, 6);
        String malicious = "\u001b]0;spoofed-title\u0007\u001b]52;c;cHduZWQ=\u0007\u001b[2J\u001b[HFake error\u009b2J\r\nnext\tline\u007f";
        transport.listener.onClosed(-1, malicious);
        mainThread.runMessages(session);

        assertNull("OSC 0 in disconnect reason must not set title", session.getTitle());
        assertTrue("OSC 52 in disconnect reason must not touch clipboard", client.clipboardCopies.isEmpty());
        assertTrue("OSC 52 in disconnect reason must not enter OSC parser", client.errors.isEmpty());
        String screen = screenText();
        assertTrue("CSI clear/cursor moves must not erase Disconnected prefix; got: " + screen,
            screen.startsWith("[Disconnected: "));
        assertFalse("C1 controls must be stripped", screen.contains("\u009b"));
        assertTrue("newlines/tabs should become spaces", screen.contains("Fake error2J  next line]"));
    }

    @Test
    public void droppedConnection_controlOnlyReasonOmitsColon_andBoundsLength() {
        session.updateSize(80, 10);
        transport.listener.onClosed(-1, "\u001b\u0007\r\n\t\u007f\u0080\u009f");
        mainThread.runMessages(session);
        assertEquals("[Disconnected]", screenText());

        FakeTransport t2 = new FakeTransport();
        FakeMainThread mt2 = new FakeMainThread();
        RecordingClient c2 = new RecordingClient();
        TerminalSession s2 = new TerminalSession(t2, 100, c2, mt2);
        try {
            s2.updateSize(80, 20);
            String huge = "A".repeat(1000);
            t2.listener.onClosed(-1, huge);
            mt2.runMessages(s2);
            String out = s2.getEmulator().getScreen().getTranscriptTextWithFullLinesJoined().trim();
            assertEquals("[Disconnected: " + "A".repeat(512) + "]", out);
        } finally {
            s2.finishIfRunning();
        }
    }

    @Test(timeout = 4 * TIMEOUT_MS)
    public void failedWrite_endsTheSession_andTypingNeverBlocks() throws Exception {
        transport.writeError = new IOException("Broken pipe");
        session.updateSize(COLUMNS, ROWS);
        session.write("a");
        // Far more than the queue holds, with nobody reading it.
        session.write(new byte[100_000], 0, 100_000);
        assertTrue(mainThread.awaitMessage());
        mainThread.runMessages(session);

        assertFalse(session.isRunning());
        assertEquals("[Disconnected: Broken pipe]", screenText());
    }

    @Test(timeout = 4 * TIMEOUT_MS)
    public void closingWhileAWriteIsBlocked_isStillACleanEnd() throws Exception {
        transport.blockWritesUntilClosed = true;
        session.updateSize(COLUMNS, ROWS);
        session.write("a");
        assertTrue(transport.writing.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        session.finishIfRunning();
        mainThread.runMessages(session);
        assertEquals(0, session.getExitStatus());
        assertEquals("[Session ended]", screenText());
    }

    @Test(timeout = 4 * TIMEOUT_MS)
    public void writing_neverBlocks_whileTheTransportIsStalled() throws Exception {
        transport.stallWrites = new CountDownLatch(1);
        session.updateSize(COLUMNS, ROWS);
        session.write("a");
        assertTrue(transport.writing.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));

        // This is the main thread: any wait for the transport would run into the timeout.
        byte[] paste = new byte[300_000];
        for (int i = 0; i < paste.length; i++) paste[i] = (byte) i;
        session.write(paste, 0, paste.length);
        session.write("b");
        transport.stallWrites.countDown();

        assertEquals('a', (int) transport.input.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        for (int i = 0; i < paste.length; i++) {
            assertEquals(paste[i], (byte) transport.input.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        }
        assertEquals("b", transport.awaitInput(1));
    }

    @Test(timeout = 4 * TIMEOUT_MS)
    public void inputBeyondTheLimit_isDropped_andNeverBlocks() throws Exception {
        transport.blockWritesUntilClosed = true;
        session.updateSize(COLUMNS, ROWS);
        session.write("a");
        assertTrue(transport.writing.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        for (int i = 0; i < 10; i++) session.write(new byte[1024 * 1024], 0, 1024 * 1024);
        assertEquals(8, client.warnings);
        assertTrue(session.isRunning());
    }

    @Test
    public void inputQueue_takesWritesWhole_untilTheSoftLimit() {
        InputQueue queue = new InputQueue(10);
        assertTrue(queue.offer(bytes("xx12345678"), 2, 8));
        assertTrue("passes the limit, but whole", queue.offer(bytes("abcdef"), 0, 6));
        assertFalse(queue.offer(bytes("g"), 0, 1));

        byte[] read = new byte[9];
        assertEquals(9, queue.read(read));
        assertEquals("12345678a", new String(read, StandardCharsets.UTF_8));
        assertTrue(queue.offer(bytes("g"), 0, 1));
        assertEquals(6, queue.read(read));
        assertEquals("bcdefg", new String(read, 0, 6, StandardCharsets.UTF_8));

        queue.offer(bytes("late"), 0, 4);
        queue.close();
        assertEquals(-1, queue.read(read));
        assertFalse(queue.offer(bytes("h"), 0, 1));
    }

    @Test
    public void inputQueue_keepsTheOrder_whileItGrowsAndShrinks() {
        InputQueue queue = new InputQueue(1024 * 1024);
        byte next = 0;
        byte expected = 0;
        byte[] read = new byte[3000];
        for (int round = 0; round < 40; round++) {
            byte[] data = new byte[round < 20 ? 5000 : 100];
            for (int i = 0; i < data.length; i++) data[i] = next++;
            assertTrue(queue.offer(data, 0, data.length));
            int count = queue.read(read);
            for (int i = 0; i < count; i++) assertEquals(expected++, read[i]);
        }
    }

    @Test
    public void updateSizeWithCellPixels_initializesAndResizesCellDimensions() throws Exception {
        session.updateSize(COLUMNS, ROWS, 11, 22);
        transport.receive("\u001b[16t");
        mainThread.runMessages(session);
        assertEquals("\u001b[6;22;11t", transport.awaitInput(10));

        session.updateSize(COLUMNS, ROWS, 12, 24);
        transport.receive("\u001b[16t");
        mainThread.runMessages(session);
        assertEquals("\u001b[6;24;12t", transport.awaitInput(10));
    }

    @Test
    public void bracketedPaste_isOneWrite() throws Exception {
        session.updateSize(COLUMNS, ROWS);
        transport.receive("\u001b[?2004h");
        mainThread.runMessages(session);
        session.getEmulator().paste("a\nb");
        assertEquals("\u001b[200~a\rb\u001b[201~", transport.awaitInput(15));
        assertEquals(1, transport.writes);
    }

    @Test
    public void drainOutput_yieldsWhenTimeBudgetExceeded_andResumesWithoutDataLoss() {
        FakeTransport t = new FakeTransport();
        FakeMainThread mt = new FakeMainThread();
        RecordingClient c = new RecordingClient();
        // Fake clock advances 5 ms per query against an 8 ms budget -> yields every 2 slices (2 KiB).
        long[] fakeClockNs = new long[]{0L};
        TerminalSession budgeted = new TerminalSession(
            t, 200, c, mt,
            () -> fakeClockNs[0] += 5_000_000L,
            TerminalSession.DEFAULT_DRAIN_BUDGET_NS
        );
        try {
            budgeted.updateSize(80, 20);
            // Place a 4-byte UTF-8 emoji straddling the 1024-byte DRAIN_SLICE_BYTES boundary.
            String prefix = "A".repeat(TerminalSession.DRAIN_SLICE_BYTES - 2);
            String emoji = "\uD83D\uDE00";
            String middle = "B".repeat(TerminalSession.DRAIN_SLICE_BYTES * 3);
            String tail = "\r\nEND-OK";
            t.receive(prefix + emoji + middle + tail);

            // Process only ONE queued message: must yield after 2 KiB and re-post MSG_NEW_INPUT.
            assertTrue("First message must exist", mt.runOneMessage(budgeted));
            assertFalse("First message should yield before reaching tail",
                budgeted.getEmulator().getScreen().getTranscriptText().contains("END-OK"));
            assertTrue("Budgeted drain must re-post continuation message", mt.pendingCount() > 0);
            assertEquals(1, c.textChanges);

            // Draining remaining continuation messages delivers all bytes intact including split emoji.
            mt.runMessages(budgeted);
            String joined = budgeted.getEmulator().getScreen().getTranscriptTextWithFullLinesJoined();
            assertTrue("Split UTF-8 emoji must survive slice boundary", joined.contains("AA" + emoji + "BB"));
            assertTrue("Tail must arrive after yielding", joined.endsWith("END-OK"));
            assertTrue("Multiple turns should notify client", c.textChanges >= 2);

            // Exit path with buffered data exceeding budget also yields before finishing once.
            t.receive("\r\n" + "Z".repeat(TerminalSession.DRAIN_SLICE_BYTES * 3) + "\r\nLAST");
            t.listener.onClosed(0, null);
            assertTrue(mt.runOneMessage(budgeted));
            assertTrue("Session should remain running while exit drain yields", budgeted.isRunning());
            mt.runMessages(budgeted);
            assertFalse(budgeted.isRunning());
            assertEquals(1, c.finished);
            String finalText = budgeted.getEmulator().getScreen().getTranscriptText();
            assertTrue(finalText.contains("LAST\n[Session ended]"));
        } finally {
            budgeted.finishIfRunning();
        }
    }

    @Test
    public void bug009_exitBanner_rendersCleanlyAfterIncompleteEscapeUtf8OrLineDrawing() {
        // 1. Unclosed OSC must not swallow the disconnect banner or update the title.
        TerminalSession oscSession = runExitAfterBytes(
            bytes("\u001b]0;unclosed"), -1, "Connection reset"
        );
        assertNull("Unclosed OSC must not commit title", oscSession.getTitle());
        assertEquals("[Disconnected: Connection reset]",
            oscSession.getEmulator().getScreen().getTranscriptText().trim());

        // 2. Unclosed APC must not swallow the session-ended banner.
        TerminalSession apcSession = runExitAfterBytes(
            bytes("ok\u001b_payload"), 0, null
        );
        assertEquals("ok\n[Session ended]",
            apcSession.getEmulator().getScreen().getTranscriptText().trim());

        // 3. Unclosed DCS must not swallow the session-ended banner.
        TerminalSession dcsSession = runExitAfterBytes(
            bytes("ok\u001bP+q"), 0, null
        );
        assertEquals("ok\n[Session ended]",
            dcsSession.getEmulator().getScreen().getTranscriptText().trim());

        // 4. Trailing lone ESC must not turn "[Session ended]" or "[Disconnected..." into CSI S / CSI D.
        TerminalSession escEndSession = runExitAfterBytes(
            bytes("hello\u001b"), 0, null
        );
        assertEquals("hello\n[Session ended]",
            escEndSession.getEmulator().getScreen().getTranscriptText().trim());

        TerminalSession escDropSession = runExitAfterBytes(
            bytes("hello\u001b"), -1, "Reset"
        );
        assertEquals("hello\n[Disconnected: Reset]",
            escDropSession.getEmulator().getScreen().getTranscriptText().trim());

        // 5. Active DEC Special Graphics (G0 or shifted-out G1) must not garble the banner.
        TerminalSession ldgG0Session = runExitAfterBytes(
            bytes("\u001b(0"), 0, null
        );
        assertEquals("[Session ended]",
            ldgG0Session.getEmulator().getScreen().getTranscriptText().trim());

        TerminalSession ldgG1Session = runExitAfterBytes(
            bytes("\u001b)0\u000e"), 0, null
        );
        assertEquals("[Session ended]",
            ldgG1Session.getEmulator().getScreen().getTranscriptText().trim());

        // 6. Truncated multi-byte UTF-8 sequence must not emit a stray U+FFFD before the banner.
        TerminalSession utf8Session = runExitAfterBytes(
            new byte[]{'h', 'i', (byte) 0xC2}, 0, null
        );
        assertEquals("hi\n[Session ended]",
            utf8Session.getEmulator().getScreen().getTranscriptText().trim());
    }

    private static TerminalSession runExitAfterBytes(byte[] output, int exitCode, String reason) {
        FakeTransport t = new FakeTransport();
        FakeMainThread mt = new FakeMainThread();
        RecordingClient c = new RecordingClient();
        TerminalSession s = new TerminalSession(t, 100, c, mt);
        s.updateSize(80, 6);
        t.listener.onOutput(output, 0, output.length);
        t.listener.onClosed(exitCode, reason);
        mt.runMessages(s);
        return s;
    }

    @Test
    public void dec2026SynchronizedOutput_defersMidFrameRepaintsAndFlushesOnEndOrTimeout() throws Exception {
        session.updateSize(COLUMNS, ROWS);
        // DECRQM query for DEC 2026 while reset -> reports mode 2 (reset), not 0 (unrecognized).
        transport.receive("\u001b[?2026$p");
        mainThread.runMessages(session);
        assertEquals("\u001b[?2026;2$y", transport.awaitInput(11));
        assertTrue(client.errors.isEmpty());
        client.textChanges = 0;

        // Begin synchronized output and stream two chunks before closing it.
        transport.receive("\u001b[?2026hframe-part-1 ");
        mainThread.runMessages(session);
        assertTrue(session.getEmulator().isSynchronizedOutputActive());
        assertEquals("Mid-frame repaint must be deferred while 2026h is active", 0, client.textChanges);

        transport.receive("frame-part-2");
        mainThread.runMessages(session);
        assertEquals("Still inside 2026h: no intermediate repaint", 0, client.textChanges);

        // Close synchronized output: immediately paints ONE atomic frame.
        transport.receive("\u001b[?2026l");
        mainThread.runMessages(session);
        assertFalse(session.getEmulator().isSynchronizedOutputActive());
        assertEquals(1, client.textChanges);
        assertEquals("frame-part-1 frame-part-2", screenText());

        // Unclosed 2026h flushes on the safety timeout so UI never freezes.
        client.textChanges = 0;
        transport.receive("\u001b[?2026h\r\nhung-frame");
        mainThread.runMessages(session);
        assertEquals(0, client.textChanges);
        mainThread.advance(99);
        assertEquals(0, client.textChanges);
        mainThread.advance(1);
        assertEquals("Output may stay hidden for 100 ms, not longer", 1, client.textChanges);
        assertTrue(screenText().contains("hung-frame"));
    }

    @Test
    public void unclosedBlock_endsAtTheTimeout() throws Exception {
        session.updateSize(COLUMNS, ROWS);
        transport.receive("\u001b[?2026hdying-frame ");
        mainThread.runMessages(session);
        mainThread.advance(100);
        assertEquals(1, client.textChanges);
        assertFalse(session.getEmulator().isSynchronizedOutputActive());

        for (int i = 1; i <= 5; i++) {
            transport.receive("k");
            mainThread.runMessages(session);
            assertEquals("Echo " + i + " must be painted at once", 1 + i, client.textChanges);
        }
        transport.receive("\u001b[?2026$p");
        mainThread.runMessages(session);
        assertEquals("\u001b[?2026;2$y", transport.awaitInput(11));

        // The end marker still arrives when the program was only slow; the next block works as usual.
        client.textChanges = 0;
        transport.receive("\u001b[?2026l");
        mainThread.runMessages(session);
        assertEquals(1, client.textChanges);
        transport.receive("\u001b[?2026hnext");
        mainThread.runMessages(session);
        assertEquals(1, client.textChanges);
    }

    @Test
    public void refreshEndsAnOpenBlock() {
        session.updateSize(COLUMNS, ROWS);
        transport.receive("\u001b[?2026hstuck ");
        mainThread.runMessages(session);

        session.forceRefresh();

        assertEquals(1, client.textChanges);
        assertFalse(session.getEmulator().isSynchronizedOutputActive());
        transport.receive("k");
        mainThread.runMessages(session);
        assertEquals("Echo after a refresh must be painted at once", 2, client.textChanges);
    }

    @Test
    public void finishedFrameIsPainted_whenTheNextOneStartsInTheSameDrain() {
        TerminalSession timed = startOnVirtualTime();
        transport.receive("\u001b[?2026h\u001b[HAAAA\u001b[?2026l\u001b[?2026h\u001b[HBB");

        assertTrue(mainThread.runOneMessage(timed));
        assertEquals("The finished frame must be painted", 1, client.textChanges);
        assertEquals("AAAA", screenText(timed));
        assertTrue("The rest must follow in a later message", mainThread.pendingCount() > 0);

        mainThread.runMessages(timed);
        assertTrue(timed.getEmulator().isSynchronizedOutputActive());
        assertEquals("The open frame must stay hidden", 1, client.textChanges);
        mainThread.advance(100);
        assertEquals(2, client.textChanges);
    }

    @Test
    public void lastFinishedFrameIsPainted_alsoSoonAfterARepaint() {
        TerminalSession timed = startOnVirtualTime();
        transport.receive("\u001b[?2026h\u001b[HAAAA\u001b[?2026l");
        mainThread.runMessages(timed);
        assertEquals(1, client.textChanges);
        mainThread.advance(5);

        // The second frame is replaced by the third at once, nothing finished replaces the third.
        transport.receive("\u001b[?2026h\u001b[HBBBB\u001b[?2026l\u001b[?2026h\u001b[HCCCC\u001b[?2026l\u001b[?2026h\u001b[HDD");
        assertTrue(mainThread.runOneMessage(timed));

        assertEquals(2, client.textChanges);
        assertEquals("CCCC", screenText(timed));
        mainThread.runMessages(timed);
        assertEquals("The open frame must stay hidden", 2, client.textChanges);
    }

    @Test
    public void everySynchronizedBlockHasItsOwnDeadline() {
        TerminalSession timed = startOnVirtualTime();
        transport.receive("\u001b[?2026h\u001b[HAAAA");
        mainThread.runMessages(timed);
        mainThread.advance(60);

        transport.receive("\u001b[?2026l\u001b[?2026h\u001b[HBB");
        mainThread.runMessages(timed);
        assertEquals(1, client.textChanges);

        mainThread.advance(99);
        assertEquals("The first block's timer must not cut the second one", 1, client.textChanges);
        mainThread.advance(1);
        assertEquals(2, client.textChanges);

        // A remote reset ends a block as well.
        mainThread.advance(20);
        transport.receive("\u001b[?2026hCC\u001bc\u001b[?2026hDD");
        assertTrue(mainThread.runOneMessage(timed));
        assertEquals(3, client.textChanges);
        assertEquals("", screenText(timed));
    }

    @Test
    public void manyTinyFrames_yieldAtMostOncePerDisplayFrame() {
        TerminalSession timed = startOnVirtualTime();
        StringBuilder frames = new StringBuilder();
        for (int i = 0; i < 200; i++) frames.append("\u001b[?2026h\u001b[H").append(1000 + i).append("\u001b[?2026l");
        transport.receive(frames.toString());

        int messages = 0;
        while (mainThread.runOneMessage(timed)) messages++;

        assertEquals("1199", screenText(timed));
        assertTrue("Every yield can cost a display frame, got " + messages, messages <= 6);
        assertEquals(2, client.textChanges);
    }

    @Test
    public void onFrameOutput_bracketsLargeMoshFrameSoMultiChunkRepaintPaintsOnce() {
        session.updateSize(COLUMNS, ROWS);
        client.textChanges = 0;

        // Larger than CHUNK_SIZE (4096) so queueFrameOutput splits across multiple queue writes.
        StringBuilder bigFrame = new StringBuilder("\u001b[2J\u001b[H");
        for (int i = 0; i < 600; i++) bigFrame.append("0123456789");
        bigFrame.append("\r\nEND");
        byte[] frameBytes = bytes(bigFrame.toString());
        transport.listener.onFrameOutput(frameBytes, 0, frameBytes.length);

        mainThread.runMessages(session);

        assertFalse(session.getEmulator().isSynchronizedOutputActive());
        assertEquals("Large multi-chunk frame must notify the view once after 2026l", 1, client.textChanges);
        assertTrue(screenText().endsWith("END"));
    }

    @Test
    public void forceRefresh_notifiesTransportAndFlushesPendingSyncFrame() {
        session.updateSize(COLUMNS, ROWS);
        client.textChanges = 0;
        transport.receive("\u001b[?2026hpending");
        mainThread.runMessages(session);
        assertEquals(0, client.textChanges);

        session.forceRefresh();

        assertEquals(List.of("40x4"), transport.refreshes);
        assertEquals(1, client.textChanges);
    }

    @Test
    public void refreshDuringPendingResize_remoteEndsAtTheGridSize() {
        session.updateSize(COLUMNS, ROWS);
        session.updateSize(COLUMNS, 8);
        session.forceRefresh();
        session.updateSize(COLUMNS, ROWS);
        mainThread.advance(PtySizeCoalescer.DELAY_MS);

        assertEquals(ROWS, session.getEmulator().mRows);
        assertEquals(List.of("40x8"), transport.refreshes);
        assertEquals("The remote was last told 40x8", List.of("40x4"), transport.resizes);
    }

    @Test
    public void refreshDuringPendingResize_sendsTheSizeOnce() {
        session.updateSize(COLUMNS, ROWS);
        session.updateSize(COLUMNS, 8);
        session.forceRefresh();
        mainThread.advance(PtySizeCoalescer.DELAY_MS);

        assertEquals(List.of("40x8"), transport.refreshes);
        assertTrue(transport.resizes.toString(), transport.resizes.isEmpty());
    }

    @Test(timeout = 60_000)
    public void saturatedOutput_keepsOneDrainMessage() throws Exception {
        session.updateSize(COLUMNS, ROWS);
        byte[] lines = bytes("y\r\n".repeat(2730));
        Thread io = new Thread(() -> {
            for (int i = 0; i < 100; i++) transport.listener.onOutput(lines, 0, lines.length);
            transport.receive("THE-END");
        });
        io.start();

        int mostWaiting = 0;
        while (true) {
            // Let the producer go on until it blocks on the full queue again.
            while (io.getState() != Thread.State.WAITING && io.isAlive()) Thread.onSpinWait();
            boolean done = !io.isAlive();
            mostWaiting = Math.max(mostWaiting, mainThread.pendingCount());
            if (!mainThread.runOneMessage(session) && done) break;
        }

        assertEquals("Messages of the rest of the app wait behind these", 1, mostWaiting);
        assertTrue(screenText().endsWith("THE-END"));
    }

    @Test
    public void outputArrivingDuringADrain_isDrawn() {
        // The clock is read in the middle of a drain, after the queue was emptied.
        int[] clockReads = {0};
        boolean[] armed = {false};
        timedSession = new TerminalSession(transport, 100, client, mainThread, () -> {
            if (armed[0] && ++clockReads[0] == 2) transport.receive("late");
            return 0L;
        }, TerminalSession.DEFAULT_DRAIN_BUDGET_NS);
        timedSession.updateSize(COLUMNS, ROWS);
        transport.receive("early ");
        armed[0] = true;

        mainThread.runMessages(timedSession);

        assertEquals("early late", screenText(timedSession));
        assertEquals(2, client.textChanges);
    }

    @Test
    public void outputQueuedBehindAnUnfinishedDrain_isDrawn() {
        long[] clockNs = {0L};
        timedSession = new TerminalSession(transport, 100, client, mainThread,
            () -> clockNs[0] += 5_000_000L, TerminalSession.DEFAULT_DRAIN_BUDGET_NS);
        timedSession.updateSize(COLUMNS, ROWS);
        transport.receive("A".repeat(TerminalSession.DRAIN_SLICE_BYTES * 3));
        assertTrue(mainThread.runOneMessage(timedSession));
        transport.receive("late");

        mainThread.runMessages(timedSession);

        assertTrue(screenText(timedSession).endsWith("late"));
    }

    @Test
    public void dec1003AnyEventMouseTracking_activatesAndIsMutuallyExclusiveWith1000And1002() throws Exception {
        session.updateSize(COLUMNS, ROWS);
        assertFalse(session.getEmulator().isMouseTrackingActive());

        transport.receive("\u001b[?1003h\u001b[?1006h");
        mainThread.runMessages(session);
        assertTrue(session.getEmulator().isMouseTrackingActive());

        transport.receive("\u001b[?1003$p");
        mainThread.runMessages(session);
        assertEquals("\u001b[?1003;1$y", transport.awaitInput(11));

        // Resetting 1003 disables mouse tracking when no other mode is set.
        transport.receive("\u001b[?1003l");
        mainThread.runMessages(session);
        assertFalse(session.getEmulator().isMouseTrackingActive());

        // Switching 1002 -> 1003 -> 1003l must not leave 1002 active.
        transport.receive("\u001b[?1002h\u001b[?1003h\u001b[?1003l");
        mainThread.runMessages(session);
        assertFalse(session.getEmulator().isMouseTrackingActive());
    }

    private String screenText() {
        return screenText(session);
    }

    private static String screenText(TerminalSession session) {
        return session.getEmulator().getScreen().getTranscriptText().trim();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static final class FakeTransport implements TerminalTransport {
        final List<String> starts = new ArrayList<>();
        final List<String> resizes = new ArrayList<>();
        final List<String> refreshes = new ArrayList<>();
        final BlockingQueue<Byte> input = new LinkedBlockingQueue<>();
        final CountDownLatch writing = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        volatile IOException writeError;
        volatile boolean blockWritesUntilClosed;
        /** Holds writes up until it opens. */
        volatile CountDownLatch stallWrites;
        volatile int writes;
        Listener listener;
        int closes;

        @Override
        public void start(int columns, int rows, Listener listener) {
            starts.add(columns + "x" + rows);
            this.listener = listener;
        }

        @Override
        public void write(byte[] data, int offset, int length) throws IOException {
            writing.countDown();
            if (writeError != null) throw writeError;
            if (blockWritesUntilClosed) {
                try {
                    closed.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IOException("Socket closed");
            }
            if (stallWrites != null) {
                try {
                    stallWrites.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            writes++;
            for (int i = 0; i < length; i++) input.add(data[offset + i]);
        }

        @Override
        public void resize(int columns, int rows) {
            resizes.add(columns + "x" + rows);
        }

        @Override
        public void refreshSize(int columns, int rows) {
            refreshes.add(columns + "x" + rows);
        }

        @Override
        public void close() {
            closes++;
            closed.countDown();
        }

        void receive(String text) {
            byte[] data = bytes(text);
            listener.onOutput(data, 0, data.length);
        }

        String awaitInput(int count) throws InterruptedException {
            byte[] read = new byte[count];
            for (int i = 0; i < count; i++) {
                Byte next = input.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS);
                assertNotNull("only " + i + " of " + count + " bytes were written", next);
                read[i] = next;
            }
            return new String(read, StandardCharsets.UTF_8);
        }
    }

    /** Collects what the session sends to the main thread; the test runs it. */
    private static final class FakeMainThread implements TerminalSession.MainThread {
        private record Sent(int what, int exitCode, String reason) {
        }

        private record Delayed(Runnable task, long dueMs) {
        }

        private final BlockingQueue<Sent> messages = new LinkedBlockingQueue<>();
        private final List<Delayed> delayed = new ArrayList<>();
        long nowMs;

        @Override
        public void send(int what, int exitCode, String reason) {
            messages.add(new Sent(what, exitCode, reason));
        }

        @Override
        public void postDelayed(Runnable task, long delayMs) {
            delayed.add(new Delayed(task, nowMs + delayMs));
        }

        @Override
        public void cancel(Runnable task) {
            delayed.removeIf(entry -> entry.task == task);
        }

        void runMessages(TerminalSession session) {
            Sent next;
            while ((next = messages.poll()) != null) session.handleMessage(next.what, next.exitCode, next.reason);
        }

        boolean runOneMessage(TerminalSession session) {
            Sent next = messages.poll();
            if (next == null) return false;
            session.handleMessage(next.what, next.exitCode, next.reason);
            return true;
        }

        int pendingCount() {
            return messages.size();
        }

        void runDelayed() {
            List<Delayed> due = new ArrayList<>(delayed);
            delayed.clear();
            due.forEach(entry -> entry.task.run());
        }

        /** Moves the clock on and runs what is due by then. */
        void advance(long ms) {
            nowMs += ms;
            List<Delayed> due = new ArrayList<>(delayed);
            due.removeIf(entry -> entry.dueMs > nowMs);
            delayed.removeAll(due);
            due.forEach(entry -> entry.task.run());
        }

        boolean awaitMessage() throws InterruptedException {
            Sent next = messages.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            return next != null && messages.add(next);
        }
    }

    private static final class RecordingClient implements TerminalSessionClient {
        int textChanges;
        int finished;
        int warnings;
        final List<String> clipboardCopies = new ArrayList<>();
        final List<String> errors = new ArrayList<>();

        @Override
        public void onTextChanged(TerminalSession changedSession) {
            textChanges++;
        }

        @Override
        public void onTitleChanged(TerminalSession changedSession) {
        }

        @Override
        public void onSessionFinished(TerminalSession finishedSession) {
            finished++;
        }

        @Override
        public void onCopyTextToClipboard(TerminalSession session, String text) {
            clipboardCopies.add(text);
        }

        @Override
        public void onPasteTextFromClipboard(TerminalSession session) {
        }

        @Override
        public void onBell(TerminalSession session) {
        }

        @Override
        public void onColorsChanged(TerminalSession session) {
        }

        @Override
        public void onTerminalCursorStateChange(boolean state) {
        }

        @Override
        public Integer getTerminalCursorStyle() {
            return null;
        }

        @Override
        public void logError(String tag, String message) {
            errors.add(message);
        }

        @Override
        public void logWarn(String tag, String message) {
            warnings++;
        }

        @Override
        public void logInfo(String tag, String message) {
        }

        @Override
        public void logDebug(String tag, String message) {
        }

        @Override
        public void logVerbose(String tag, String message) {
        }

        @Override
        public void logStackTraceWithMessage(String tag, String message, Exception e) {
        }

        @Override
        public void logStackTrace(String tag, Exception e) {
        }
    }
}
