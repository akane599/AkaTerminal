package com.termux.terminal;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Security, bounds, correctness, and regression tests for {@link TerminalEmulator},
 * {@link TerminalBuffer}, {@link TerminalRow}, {@link TerminalColors}, and {@link KeyHandler}.
 */
public class TerminalEmulatorSecurityTest {

    static final class RecordingOutput extends TerminalOutput {
        final List<String> writes = new ArrayList<>();
        final List<String> clipboardCopies = new ArrayList<>();
        final List<String> titles = new ArrayList<>();
        int colorChanges;

        @Override
        public void write(byte[] data, int offset, int count) {
            writes.add(new String(data, offset, count, StandardCharsets.UTF_8));
        }

        @Override
        public void titleChanged(String oldTitle, String newTitle) {
            titles.add(newTitle);
        }

        @Override
        public void onCopyTextToClipboard(String text) {
            clipboardCopies.add(text);
        }

        @Override
        public void onPasteTextFromClipboard() {
        }

        @Override
        public void onBell() {
        }

        @Override
        public void onColorsChanged() {
            colorChanges++;
        }

        String joinedWrites() {
            StringBuilder sb = new StringBuilder();
            for (String s : writes) sb.append(s);
            return sb.toString();
        }
    }

    static final class RecordingClient implements TerminalSessionClient {
        final List<String> errors = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();

        @Override
        public void onTextChanged(TerminalSession changedSession) {
        }

        @Override
        public void onTitleChanged(TerminalSession changedSession) {
        }

        @Override
        public void onSessionFinished(TerminalSession finishedSession) {
        }

        @Override
        public void onCopyTextToClipboard(TerminalSession session, String text) {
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
            warnings.add(message);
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

    static void feed(TerminalEmulator emu, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        emu.append(bytes, bytes.length);
    }

    @Test(timeout = 5000)
    public void sec009_csiOverflowAndUnboundedLoops_areBoundedAndNeverCrash() {
        RecordingOutput out = new RecordingOutput();
        RecordingClient client = new RecordingClient();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, client);

        // Signed 32-bit cursor addition overflow via CSI C and CSI B.
        feed(emu, "A\u001b[2147483647CA");
        assertTrue(emu.getCursorCol() >= 0 && emu.getCursorCol() < 80);

        feed(emu, "\n\u001b[2147483647BA");
        assertTrue(emu.getCursorRow() >= 0 && emu.getCursorRow() < 24);

        // DECCRA and DECERA overflow with DECOM + DECSTBM.
        feed(emu, "\u001b[3;24r\u001b[?6h\u001b[2147483647;1;1;1;1;1;1;1$v");
        feed(emu, "\u001b[3;24r\u001b[?6h\u001b[2147483647;1;5;5$z");

        // Reset margins/origin and test bounded CSI S (SU) and CSI b (REP).
        feed(emu, "\u001b[?6l\u001b[r");
        emu.clearScrollCounter();
        feed(emu, "\u001b[50000S");
        assertTrue("CSI S should be clamped to scroll region height, got " + emu.getScrollCounter(),
            emu.getScrollCounter() <= 24);

        emu.clearScrollCounter();
        feed(emu, "A\u001b[50000b");
        assertTrue("CSI b should be clamped to at most one screen, got scrolls=" + emu.getScrollCounter(),
            emu.getScrollCounter() <= 24);

        // Huge 32-bit max arguments must also finish immediately without hanging.
        emu.clearScrollCounter();
        feed(emu, "\u001b[2147483647S");
        assertTrue(emu.getScrollCounter() <= 24);

        emu.clearScrollCounter();
        feed(emu, "B\u001b[2147483647b");
        assertTrue(emu.getScrollCounter() <= 24);

        // OSC command number overflow (2^32 + 52) must not wrap to 52 (OSC 52).
        feed(emu, "\u001b]4294967348;c;cHduZWQ=\u0007");
        assertTrue(out.clipboardCopies.isEmpty());
        assertTrue(client.errors.isEmpty());
    }
}
