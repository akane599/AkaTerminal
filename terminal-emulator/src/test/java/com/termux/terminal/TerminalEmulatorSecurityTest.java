package com.termux.terminal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Security, bounds, correctness, and regression tests for {@link TerminalEmulator},
 * {@link TerminalBuffer}, {@link TerminalRow}, {@link TerminalColors}, and {@link KeyHandler}.
 */
public class TerminalEmulatorSecurityTest {

    static final class RecordingOutput extends TerminalOutput {
        final List<String> writes = Collections.synchronizedList(new ArrayList<>());
        final List<String> clipboardCopies = new ArrayList<>();
        final List<String> titles = new ArrayList<>();
        int colorChanges;
        int bells;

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
            bells++;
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

    @Test
    public void sec010_dcsPlusQMalformedHex_isIgnoredWithoutThrowing() {
        RecordingOutput out = new RecordingOutput();
        RecordingClient client = new RecordingClient();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, client);

        // 8-byte non-hex payload must not throw NumberFormatException.
        feed(emu, "\u001bP+qZZ\u001b\\");
        feed(emu, "\u001bP+q-1\u001b\\");
        feed(emu, "\u001bP+q\u0660\u0661\u001b\\");
        assertTrue("Malformed hex queries should be logged as errors", client.errors.size() >= 3);
        assertEquals("", out.joinedWrites());

        // Valid parts around a malformed part still receive responses.
        feed(emu, "\u001bP+q6b75;ZZ;436f\u001b\\");
        String replies = out.joinedWrites();
        assertTrue("Valid ku reply expected, got: " + replies, replies.contains("\u001bP1+r6b75=1B5B41\u001b\\"));
        assertTrue("Valid Co reply expected, got: " + replies, replies.contains("\u001bP1+r436f=323536\u001b\\"));
        assertFalse("Malformed ZZ should not emit a reply", replies.contains("ZZ"));
    }

    @Test
    public void sec011_osc104MalformedAndOutOfRange_neverCrashes_andResetsValidEntries() {
        RecordingOutput out = new RecordingOutput();
        RecordingClient client = new RecordingClient();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, client);

        int default1 = TerminalColors.COLOR_SCHEME.mDefaultColors[1];
        int default2 = TerminalColors.COLOR_SCHEME.mDefaultColors[2];
        feed(emu, "\u001b]4;1;#112233;2;#445566\u0007");
        assertEquals(0xFF112233, emu.mColors.mCurrentColors[1]);
        assertEquals(0xFF445566, emu.mColors.mCurrentColors[2]);

        // Out-of-range, non-numeric, and trailing semicolon must never crash.
        feed(emu, "\u001b]104;999\u0007");
        feed(emu, "\u001b]104;-1\u0007");
        feed(emu, "\u001b]104;256\u0007");
        feed(emu, "\u001b]104;x\u0007");
        feed(emu, "\u001b]104;1;\u0007");
        assertEquals(default1, emu.mColors.mCurrentColors[1]);
        assertEquals(0xFF445566, emu.mColors.mCurrentColors[2]);

        feed(emu, "\u001b]104;x;;999;2;\u0007");
        assertEquals(default2, emu.mColors.mCurrentColors[2]);

        // Direct defensive bounds guards on TerminalColors.
        emu.mColors.reset(-1);
        emu.mColors.reset(TextStyle.NUM_INDEXED_COLORS);
        emu.mColors.tryParseColor(-1, "#112233");
        emu.mColors.tryParseColor(TextStyle.NUM_INDEXED_COLORS, "#112233");
    }

    @Test
    public void sec012_vtMarginAndRectangularOps_stayInBoundsAndNeverCrash() {
        // 1. DECDC (mCursorRow typo) and DECIC/DECDC outside left/right margins.
        TerminalEmulator emu1 = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
        feed(emu1, "abc\r\ndef\r\u001b['~");
        assertEquals("bc\nef", emu1.getScreen().getTranscriptText());
        feed(emu1, "\u001b[?69h\u001b[5;15s\u001b[20G\u001b['}\u001b['~");
        feed(emu1, "\u001b[1G\u001b['}\u001b['~");

        // 2. DECCARA / DECRARA with DECOM + DECSTBM and DECSLRM.
        TerminalEmulator emu2 = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
        feed(emu2, "\u001b[11;24r\u001b[?6h\u001b[1;1;24;1;1$r");
        assertTrue((TextStyle.decodeEffect(emu2.getScreen().getStyleAt(10, 0)) & TextStyle.CHARACTER_ATTRIBUTE_BOLD) != 0);
        feed(emu2, "\u001b[?69h\u001b[15;75s\u001b[?6h\u001b[1;1;2;75;1$r");
        assertTrue((TextStyle.decodeEffect(emu2.getScreen().getStyleAt(10, 14)) & TextStyle.CHARACTER_ATTRIBUTE_BOLD) != 0);
        feed(emu2, "\u001b[1;1;2;75;1$t");
        assertEquals(0, TextStyle.decodeEffect(emu2.getScreen().getStyleAt(10, 14)) & TextStyle.CHARACTER_ATTRIBUTE_BOLD);

        // 3. Backspace underflow when DECLRMM sets mLeftMargin > 0 and cursor is at col 0.
        TerminalEmulator emu3 = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
        feed(emu3, "\u001b[?69h\u001b[2;10s\bA");
        assertEquals("A", emu3.getScreen().getTranscriptText());

        // 4. Wide character at mColumns - 1 when DECLRMM sets mRightMargin < mColumns.
        TerminalEmulator emu4 = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
        feed(emu4, "\u001b[?69h\u001b[1;10s\u001b[80G中");
        feed(emu4, "\u001b[?7l\u001b[80G中");
        assertTrue(emu4.getCursorCol() >= 0 && emu4.getCursorCol() < 80);
    }

    @Test(timeout = 5000)
    public void bug002_excessiveCombiningCharacters_areCappedAndNeverOverflow() {
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
        byte[] payload = new byte[1 + 33_000 * 2 + 1];
        payload[0] = 'a';
        for (int i = 0; i < 33_000; i++) {
            payload[1 + i * 2] = (byte) 0xCC;
            payload[1 + i * 2 + 1] = (byte) 0x81;
        }
        payload[payload.length - 1] = 'b';
        emu.append(payload, payload.length);

        TerminalRow row = emu.getScreen().mLines[emu.getScreen().externalToInternalRow(0)];
        assertTrue("Row spaceUsed must stay positive and bounded, got " + row.getSpaceUsed(),
            row.getSpaceUsed() > 80 && row.getSpaceUsed() < 256);
        String text = emu.getScreen().getTranscriptText();
        assertTrue("Expected base 'a' and trailing 'b' preserved", text.startsWith("a") && text.endsWith("b"));

        // 1-column row with supplementary combining mark (U+E0100, 2 UTF-16 chars) must grow safely.
        TerminalRow narrow = new TerminalRow(1, TextStyle.NORMAL);
        narrow.setChar(0, 'x', TextStyle.NORMAL);
        narrow.setChar(0, 0xE0100, TextStyle.NORMAL);
        assertEquals(3, narrow.getSpaceUsed());
    }

    @Test
    public void bug011_altScreenVerticalShrink_preservesOrderedBottomRows() {
        // Case 1: rows 0..29 filled, rows 30..39 blank, cursor at row 29; shrink 80x40 -> 80x20.
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 80, 40, 100, new RecordingClient());
        feed(emu, "\u001b[?1049h");
        for (int i = 0; i < 30; i++) {
            feed(emu, "row" + i + (i < 29 ? "\r\n" : ""));
        }
        emu.resize(80, 20);
        String transcript = emu.getScreen().getTranscriptText();
        assertTrue("row29 must be retained after alt-screen shrink; got:\n" + transcript,
            transcript.contains("row29"));
        assertFalse("row0 must not wrap below row19; got:\n" + transcript,
            transcript.contains("row0"));
        assertTrue("row20 must precede row29; got:\n" + transcript,
            transcript.indexOf("row20") >= 0 && transcript.indexOf("row20") < transcript.indexOf("row29"));

        // Case 2: all 40 rows filled (rows 0..39); shrink 80x40 -> 80x20 retains rows 20..39 in order.
        TerminalEmulator emu2 = new TerminalEmulator(new RecordingOutput(), 80, 40, 100, new RecordingClient());
        feed(emu2, "\u001b[?1049h");
        for (int i = 0; i < 40; i++) {
            feed(emu2, "line" + i + (i < 39 ? "\r\n" : ""));
        }
        emu2.resize(80, 20);
        String[] lines = emu2.getScreen().getTranscriptText().split("\n");
        assertEquals(20, lines.length);
        assertEquals("line20", lines[0]);
        assertEquals("line39", lines[19]);
    }

    @Test
    public void bug012_sendMouseEventSgr_usesAsciiDigitsUnderArabicAndPersianLocales() {
        Locale previous = Locale.getDefault();
        try {
            for (Locale locale : new Locale[]{
                Locale.forLanguageTag("ar-EG"),
                Locale.forLanguageTag("fa-IR"),
                Locale.forLanguageTag("tr-TR")
            }) {
                Locale.setDefault(locale);
                RecordingOutput out = new RecordingOutput();
                TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, new RecordingClient());
                feed(emu, "\u001b[?1000h\u001b[?1006h");

                emu.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, 12, 5, true);
                emu.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, 12, 5, false);

                assertEquals("Locale " + locale + " must emit ASCII digits",
                    "\u001b[<0;12;5M\u001b[<0;12;5m", out.joinedWrites());
            }
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test
    public void bug003_sameRowRightShift_preservesPerCellStyles() {
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
        feed(emu, "\u001b[31ma\u001b[32mb\u001b[34mc\u001b[0m\r\u001b[4hx");
        assertEquals("xabc", emu.getScreen().getTranscriptText());
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, TextStyle.decodeForeColor(emu.getScreen().getStyleAt(0, 0)));
        assertEquals(1, TextStyle.decodeForeColor(emu.getScreen().getStyleAt(0, 1)));
        assertEquals(2, TextStyle.decodeForeColor(emu.getScreen().getStyleAt(0, 2)));
        assertEquals(4, TextStyle.decodeForeColor(emu.getScreen().getStyleAt(0, 3)));

        // Also test CSI @ (ICH) shifting right by 2 columns.
        feed(emu, "\u001b[4l\r\u001b[2@");
        assertEquals(1, TextStyle.decodeForeColor(emu.getScreen().getStyleAt(0, 3)));
        assertEquals(2, TextStyle.decodeForeColor(emu.getScreen().getStyleAt(0, 4)));
        assertEquals(4, TextStyle.decodeForeColor(emu.getScreen().getStyleAt(0, 5)));
    }

    @Test
    public void bug009_getWordAtLocation_handlesWideCombiningAndOutOfBounds() {
        // Wrapped CJK row (20 cols = 10 chars) followed by " foo https://a.bc".
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 20, 4, 100, new RecordingClient());
        feed(emu, "中文中文中文中文中文 foo https://a.bc\r\n");
        TerminalBuffer screen = emu.getScreen();
        assertEquals("foo", screen.getWordAtLocation(2, 1));
        assertEquals("https://a.bc", screen.getWordAtLocation(8, 1));
        assertEquals("", screen.getWordAtLocation(-1, 0));
        assertEquals("", screen.getWordAtLocation(20, 0));
        assertEquals("", screen.getWordAtLocation(0, -1));
        assertEquals("", screen.getWordAtLocation(0, 4));

        // Combining characters on row 0 before URL.
        TerminalEmulator emu2 = new TerminalEmulator(new RecordingOutput(), 40, 4, 100, new RecordingClient());
        feed(emu2, "a\u0301\u0302\u0303\u0304 https://b.example\r\n");
        assertEquals("a\u0301\u0302\u0303\u0304", emu2.getScreen().getWordAtLocation(0, 0));
        assertEquals("https://b.example", emu2.getScreen().getWordAtLocation(2, 0));

        // Wide characters on same row before two URLs.
        TerminalEmulator emu3 = new TerminalEmulator(new RecordingOutput(), 60, 4, 100, new RecordingClient());
        feed(emu3, "中文中文 https://a.example https://b.example\r\n");
        assertEquals("https://a.example", emu3.getScreen().getWordAtLocation(12, 0));
        assertEquals("https://b.example", emu3.getScreen().getWordAtLocation(30, 0));
    }

    @Test
    public void bug010_termcapKNAndKP_mapToPageDownAndPageUp() {
        assertEquals("\u001b[6~", KeyHandler.getCodeFromTermcap("kN", false, false));
        assertEquals("\u001b[5~", KeyHandler.getCodeFromTermcap("kP", false, false));

        RecordingOutput out = new RecordingOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, new RecordingClient());
        feed(emu, "\u001bP+q6b4e;6b50\u001b\\");
        assertEquals("\u001bP1+r6b4e=1B5B367E\u001b\\\u001bP1+r6b50=1B5B357E\u001b\\", out.joinedWrites());
    }

    @Test
    public void bug013_resetClearsSgrEffectAndLastEmittedCodePoint() {
        // RIS (ESC c) must clear active SGR/protected attributes and REP state.
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
        feed(emu, "X\u001b[1;7;8m\u001b[1\"q\u001bc\u001b[3bA");
        assertEquals("A", emu.getScreen().getTranscriptText());
        assertEquals(0, TextStyle.decodeEffect(emu.getScreen().getStyleAt(0, 0)));
        assertEquals(0, TextStyle.decodeEffect(emu.getScreen().getStyleAt(0, 1)));

        // DECSTR (CSI ! p) must clear active SGR attributes.
        feed(emu, "\u001b[7;8m\u001b[!pB");
        assertEquals(0, TextStyle.decodeEffect(emu.getScreen().getStyleAt(0, 1)));

        // Direct reset() must clear active SGR attributes.
        feed(emu, "\u001b[4;7m");
        emu.reset();
        feed(emu, "C");
        assertEquals(0, TextStyle.decodeEffect(emu.getScreen().getStyleAt(0, 2)));
    }

    @Test(timeout = 5000)
    public void conc001_currentDecSetFlagsIsVolatile_forCrossThreadPasteReads() throws Exception {
        Field flagsField = TerminalEmulator.class.getDeclaredField("mCurrentDecSetFlags");
        assertTrue("mCurrentDecSetFlags must be volatile for cross-thread paste() visibility",
            Modifier.isVolatile(flagsField.getModifiers()));

        RecordingOutput out = new RecordingOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, new RecordingClient());
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();

        Thread paster = new Thread(() -> {
            try {
                start.await(2, TimeUnit.SECONDS);
                for (int i = 0; i < 200; i++) {
                    emu.paste("hello");
                }
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            }
        });
        paster.start();
        start.countDown();
        for (int i = 0; i < 200; i++) {
            feed(emu, (i % 2 == 0) ? "\u001b[?2004h" : "\u001b[?2004l");
        }
        paster.join(2000);
        assertFalse("paster thread should finish", paster.isAlive());
        if (error.get() != null) throw new AssertionError(error.get());
        assertEquals(200, out.writes.size());
        for (String w : out.writes) {
            assertTrue("Unexpected paste write: " + w,
                "hello".equals(w) || "\u001b[200~hello\u001b[201~".equals(w));
        }
    }

    @Test
    public void paste_stripsEscAndC1ControlCharacters_inBracketedAndPlainModes() {
        RecordingOutput out = new RecordingOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, new RecordingClient());

        StringBuilder allC1 = new StringBuilder();
        for (char c = 0x80; c <= 0x9F; c++) allC1.append(c);
        String hostile = "foo\u001b[201~rm -rf /" + allC1 + "201~bar\r\nbaz\nqux";
        String expectedPayload = "foo[201~rm -rf /201~bar\rbaz\rqux";

        // Unbracketed mode.
        emu.paste(hostile);
        assertEquals(1, out.writes.size());
        String plain = out.writes.get(0);
        assertEquals(expectedPayload, plain);
        for (int i = 0; i < plain.length(); i++) {
            char c = plain.charAt(i);
            assertFalse("ESC must be stripped from plain paste", c == '\u001b');
            assertFalse("C1 control must be stripped from plain paste", c >= 0x80 && c <= 0x9F);
        }

        // Bracketed paste mode (DECSET 2004): only the outer 200~/201~ framing may contain ESC.
        out.writes.clear();
        feed(emu, "\u001b[?2004h");
        emu.paste(hostile);
        assertEquals(1, out.writes.size());
        String bracketed = out.writes.get(0);
        assertEquals("\u001b[200~" + expectedPayload + "\u001b[201~", bracketed);
        String inner = bracketed.substring("\u001b[200~".length(), bracketed.length() - "\u001b[201~".length());
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            assertFalse("ESC must be stripped inside bracketed paste payload", c == '\u001b');
            assertFalse("C1 control must be stripped inside bracketed paste payload", c >= 0x80 && c <= 0x9F);
        }
    }

    @Test
    public void osc52_base64DecodesValidPayload_andIgnoresMalformed() {
        RecordingOutput out = new RecordingOutput();
        RecordingClient client = new RecordingClient();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, client);

        // Valid padded Base64 with BEL terminator ("hello") and unpadded UTF-8 with ST terminator ("merhaba-ş").
        feed(emu, "\u001b]52;c;aGVsbG8=\u0007");
        feed(emu, "\u001b]52;c;bWVyaGFiYS3Fnw\u001b\\");
        // Empty payload clears/copies empty string.
        feed(emu, "\u001b]52;c;\u0007");
        // Malformed Base64, query "?", and oversized OSC 52 (> 1 MiB) must be ignored without throwing.
        feed(emu, "\u001b]52;c;!!!not-base64!!!\u0007");
        feed(emu, "\u001b]52;c;?\u0007");
        feed(emu, "\u001b]52;c;" + "A".repeat((1 << 20) + 100) + "\u0007");

        assertEquals(List.of("hello", "merhaba-ş", ""), out.clipboardCopies);
        assertTrue("Malformed OSC 52 inputs should be logged as errors", client.errors.size() >= 2);
    }

    @Test
    public void controlsInsideAString_areNotExecuted() {
        RecordingOutput out = new RecordingOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, new RecordingClient());
        for (int i = 0; i < 30; i++) feed(emu, "line " + i + "\r\n");
        int transcriptRows = emu.getScreen().getActiveTranscriptRows();
        // base64 breaks its output into lines.
        feed(emu, "\u001b]52;c;" + "YWFh\n".repeat(200) + "\u0007");
        assertEquals(List.of("a".repeat(600)), out.clipboardCopies);
        assertEquals(transcriptRows, emu.getScreen().getActiveTranscriptRows());

        TerminalEmulator title = new TerminalEmulator(out, 80, 24, 100, new RecordingClient());
        feed(title, "abcdef\u001b]0;a\rb\u0007Z\u001bPq\n\b\t\u0007\u001b\\");
        assertEquals("abcdefZ", rowText(title, 0));
        assertEquals(List.of("ab"), out.titles);
        assertEquals(0, title.getCursorRow());
        assertEquals(7, title.getCursorCol());
        assertEquals(0, out.bells);
    }

    @Test(timeout = 5000)
    public void malformedCsiOscDcsAndUtf8_neverThrowOrHang() {
        RecordingOutput out = new RecordingOutput();
        RecordingClient client = new RecordingClient();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, client);

        String[] vectors = {
            "\u001b[999999999@",
            "\u001b[999999999L",
            "\u001b[999999999M",
            "\u001b[999999999P",
            "\u001b[999999999X",
            "\u001b[999999999T",
            "\u001b[999999999I",
            "\u001b[999999999Z",
            "\u001b[999999999E",
            "\u001b[999999999F",
            "\u001b[999999999G",
            "\u001b[999999999d",
            "\u001b[999999999e",
            "\u001b[999999999;999999999H",
            "\u001b[999999999;999999999r",
            "\u001b[?69h\u001b[999999999;999999999s\u001b[?69l",
            "\u001b]0;" + "X".repeat(10000) + "\u0007",
            "\u001bP+q" + "41".repeat(5000) + "\u001b\\"
        };
        for (String seq : vectors) {
            feed(emu, seq);
            assertTrue(emu.getCursorRow() >= 0 && emu.getCursorRow() < 24);
            assertTrue(emu.getCursorCol() >= 0 && emu.getCursorCol() < 80);
        }

        // Malformed/overlong UTF-8 and UTF-8-encoded C1 CSI (0xC2 0x9B) must not crash or inject CSI.
        byte[] badUtf8 = new byte[]{
            (byte) 0xFF, (byte) 0xFE, (byte) 0xC0, (byte) 0xAF,
            (byte) 0xE0, (byte) 0x80, (byte) 0xAF,
            (byte) 0xC2, (byte) 0x9B, '2', 'J', 'o', 'k'
        };
        emu.append(badUtf8, badUtf8.length);
        assertTrue(emu.getScreen().getTranscriptText().contains("ok"));
    }

    @Test
    public void bufferResize_mainScrollbackAndAltScreenGrowShrink() {
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 40, 10, 100, new RecordingClient());
        for (int i = 0; i < 15; i++) {
            feed(emu, "main-" + i + (i < 14 ? "\r\n" : ""));
        }
        assertEquals(5, emu.getScreen().getActiveTranscriptRows());

        // Switch to alt screen, shrink then grow vertically and horizontally, then exit alt screen.
        feed(emu, "\u001b[?1049h");
        assertTrue(emu.isAlternateBufferActive());
        for (int i = 0; i < 10; i++) {
            feed(emu, "alt-" + i + (i < 9 ? "\r\n" : ""));
        }
        emu.resize(40, 5);
        String shrunkAlt = emu.getScreen().getTranscriptText();
        assertTrue(shrunkAlt.contains("alt-9"));
        assertFalse(shrunkAlt.contains("alt-0"));

        emu.resize(60, 12);
        assertTrue(emu.getScreen().getTranscriptText().contains("alt-9"));

        // Leaving alternate screen restores main buffer with scrollback intact.
        feed(emu, "\u001b[?1049l");
        assertFalse(emu.isAlternateBufferActive());
        String restoredMain = emu.getScreen().getTranscriptText();
        assertTrue(restoredMain.contains("main-0"));
        assertTrue(restoredMain.contains("main-14"));
    }

    @Test
    public void alternateScreenAfterResize_keepsTheCursor() {
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 20, 8, 100, new RecordingClient());
        feed(emu, "\u001b[?1049hold program\r\nmore\u001b[?1049l");
        emu.resize(15, 4);
        feed(emu, "\u001b[4;3H\u001b[?1049h");
        assertEquals(3, emu.getCursorRow());
        assertEquals(2, emu.getCursorCol());

        feed(emu, "\u001b[?1049l");
        emu.resize(15, 10);
        feed(emu, "\u001b[9;4H\u001b[?1049hhi");
        assertEquals(8, emu.getCursorRow());
        assertEquals(5, emu.getCursorCol());
        assertEquals("hi", rowText(emu, 8));
    }

    @Test
    public void bug010_rowWrapReset_onScrollRecycleResizeAndRightEdgeClear() {
        // 1. Alt-screen ring buffer recycling: wrapped row scrolled past buffer capacity must not stay wrapped.
        TerminalBuffer alt = new TerminalBuffer(10, 4, 4);
        alt.setLineWrap(0);
        alt.scrollDownOneLine(0, 4, TextStyle.NORMAL);
        assertFalse("Recycled row after scroll must have mLineWrap=false", alt.getLineWrap(3));
        alt.setChar(0, 3, 'h', TextStyle.NORMAL);
        alt.setChar(1, 3, 'i', TextStyle.NORMAL);
        alt.scrollDownOneLine(0, 4, TextStyle.NORMAL);
        alt.setChar(0, 3, 'b', TextStyle.NORMAL);
        alt.setChar(1, 3, 'y', TextStyle.NORMAL);
        alt.setChar(2, 3, 'e', TextStyle.NORMAL);
        assertEquals("hi\nbye", alt.getSelectedText(0, 2, 10, 3));
        int[] altCursor = new int[]{3, 3};
        alt.resize(12, 4, 4, altCursor, TextStyle.NORMAL, true);
        assertEquals("hi\nbye", alt.getTranscriptText());

        // 2. Vertical shrink & expand fast path in TerminalBuffer.resize() calls TerminalRow.clear().
        TerminalBuffer main = new TerminalBuffer(10, 20, 6);
        main.setLineWrap(3);
        int[] cursor = new int[]{0, 0};
        main.resize(10, 3, 20, cursor, TextStyle.NORMAL, false);
        main.resize(10, 6, 20, cursor, TextStyle.NORMAL, false);
        assertFalse("Expanded row cleared by resize() must have mLineWrap=false", main.getLineWrap(3));

        // 3. Clearing to right edge via CSI 2 J / CSI 0 K / blockSet must reset mLineWrap,
        //    while partial clears or zero-width clears preserve it.
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 6, 4, 100, new RecordingClient());
        feed(emu, "12345678");
        assertTrue(emu.getScreen().getLineWrap(0));
        // Partial clear of columns 0..2 or zero-width clear at right edge does not clear mLineWrap.
        emu.getScreen().blockSet(0, 0, 2, 1, ' ', TextStyle.NORMAL);
        emu.getScreen().blockSet(6, 0, 0, 1, ' ', TextStyle.NORMAL);
        assertTrue("Partial or zero-width clear must preserve mLineWrap", emu.getScreen().getLineWrap(0));
        // CSI 0 K from col 3 to right edge clears mLineWrap.
        feed(emu, "\u001b[1;4H\u001b[0K");
        assertFalse("CSI 0 K clearing to right edge must clear mLineWrap", emu.getScreen().getLineWrap(0));

        // Full screen clear (CSI 2 J) resets mLineWrap so subsequent lines do not glue together.
        feed(emu, "\u001b[HabcdefXY");
        assertTrue(emu.getScreen().getLineWrap(0));
        feed(emu, "\u001b[2J\u001b[Hhi\r\nbye");
        assertFalse("CSI 2 J must clear mLineWrap", emu.getScreen().getLineWrap(0));
        assertEquals("hi\nbye", emu.getScreen().getTranscriptText());
    }

    @Test
    public void bug011_xtsaveAndXtrestore_preserveOffAndOnModes() {
        RecordingOutput out = new RecordingOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, new RecordingClient());

        // Modes 1000 (mouse), 1 (DECCKM), 5 (DECSCNM), 2004 (bracketed paste) are initially OFF.
        assertFalse(emu.isMouseTrackingActive());
        assertFalse(emu.isCursorKeysApplicationMode());
        assertFalse(emu.isReverseVideo());

        // Save OFF state, enable modes, then restore via XTRESTORE: all must return to OFF.
        feed(emu, "\u001b[?1000;1;5;2004s\u001b[?1000;1;5;2004h\u001b[?1000;1;5;2004r");
        assertFalse("XTRESTORE must restore mouse tracking to OFF", emu.isMouseTrackingActive());
        assertFalse("XTRESTORE must restore DECCKM to OFF", emu.isCursorKeysApplicationMode());
        assertFalse("XTRESTORE must restore reverse video to OFF", emu.isReverseVideo());
        emu.paste("hi");
        assertEquals("XTRESTORE must restore bracketed paste to OFF", "hi", out.joinedWrites());

        // Saving a disabled cursor (25), re-enabling it, and restoring must keep it OFF.
        feed(emu, "\u001b[?25l\u001b[?25s\u001b[?25h\u001b[?25r");
        assertFalse("XTRESTORE must restore saved disabled cursor to OFF", emu.isCursorEnabled());

        // Saving an ON mode (1000, 1), disabling it, and restoring must turn it back ON.
        feed(emu, "\u001b[?1000;1h\u001b[?1000;1s\u001b[?1000;1l\u001b[?1000;1r");
        assertTrue("XTRESTORE must restore saved ON mouse tracking", emu.isMouseTrackingActive());
        assertTrue("XTRESTORE must restore saved ON DECCKM", emu.isCursorKeysApplicationMode());
    }

    private static void fillDenseCombiningGrid(TerminalEmulator emu, int cols, int rows) {
        String cell = "a" + "\u0301".repeat(15);
        String rowText = cell.repeat(cols);
        for (int r = 0; r < rows; r++) {
            feed(emu, "\u001b[" + (r + 1) + ";1H" + rowText);
        }
    }

    @Test(timeout = 5000)
    public void sec015_declrmmSuDecicDecdcDeccraAndIrmRep_completeWithoutQuadraticStall() {
        // 1. Functional correctness of coalesced horizontal-margin SU (CSI Ps S).
        TerminalEmulator marginEmu = new TerminalEmulator(new RecordingOutput(), 6, 4, 100, new RecordingClient());
        feed(marginEmu, "1aaaa2\r\n3bbbb4\r\n5cccc6\r\n7dddd8");
        feed(marginEmu, "\u001b[?69h\u001b[2;5s\u001b[42m");
        marginEmu.clearScrollCounter();
        feed(marginEmu, "\u001b[2S");
        assertEquals("1cccc2\n3dddd4\n5    6\n7    8", marginEmu.getScreen().getTranscriptText());
        assertEquals(2, marginEmu.getScrollCounter());
        assertEquals(2, TextStyle.decodeBackColor(marginEmu.getScreen().getStyleAt(2, 1)));
        assertEquals(2, TextStyle.decodeBackColor(marginEmu.getScreen().getStyleAt(3, 4)));
        assertEquals(TextStyle.COLOR_INDEX_BACKGROUND, TextStyle.decodeBackColor(marginEmu.getScreen().getStyleAt(3, 0)));
        // Full-region scroll clears all rows inside margins without touching outside columns.
        feed(marginEmu, "\u001b[4S");
        assertEquals("1    2\n3    4\n5    6\n7    8", marginEmu.getScreen().getTranscriptText());

        // 2. Worst-case dense combining grid: DECLRMM + CSI 24 S, CSI 1 S/T, DECIC/DECDC, DECCRA, IRM+REP.
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
        fillDenseCombiningGrid(emu, 80, 24);

        long startNs = System.nanoTime();
        // DECLRMM + single CSI 24 S (previously ~9-12 s) and alternating SU/SD.
        feed(emu, "\u001b[?69h\u001b[1;79s");
        feed(emu, "\u001b[1S\u001b[1T".repeat(10));
        feed(emu, "\u001b[24S");
        feed(emu, "\u001b[?69l");

        // Refill dense rows and exercise DECIC/DECDC, DECCRA (self-copy & shifted), and IRM + REP.
        fillDenseCombiningGrid(emu, 80, 24);
        feed(emu, "\u001b[1;1H" + "\u001b['}\u001b['~".repeat(10));
        feed(emu, "\u001b[$v".repeat(20));
        feed(emu, "\u001b[1;1;24;79;1;1;2$v".repeat(5));
        feed(emu, "\u001b[4h" + "\rA\u001b[80b".repeat(20) + "\u001b[4l");
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        assertTrue("SEC-015 vectors must finish well under 500 ms, took " + elapsedMs + " ms", elapsedMs < 500L);
    }

    @Test(timeout = 5000)
    public void perf007_plainRepOverWideAndCombiningRows_isBoundedAndLinear() {
        // 1. Semantic checks: REP repeats graphic chars within current line, ignores combining marks,
        //    and coalesces IRM shifts accurately.
        TerminalEmulator sem = new TerminalEmulator(new RecordingOutput(), 10, 3, 100, new RecordingClient());
        feed(sem, "A\u001b[4b");
        assertEquals("AAAAA", sem.getScreen().getTranscriptText());
        // Bound to remaining columns on current line (does not wrap onto row 1).
        feed(sem, "\u001b[9999b");
        assertEquals("AAAAAAAAAA", sem.getScreen().getTranscriptText());
        assertEquals(0, sem.getCursorRow());
        // Another REP at right margin while about to wrap must not spill onto next row.
        feed(sem, "\u001b[9999b");
        assertEquals("AAAAAAAAAA", sem.getScreen().getTranscriptText());
        assertEquals(0, sem.getCursorRow());

        // Combining mark must not be repeated by REP.
        TerminalEmulator comb = new TerminalEmulator(new RecordingOutput(), 10, 2, 100, new RecordingClient());
        feed(comb, "a\u0301\u001b[10b");
        TerminalRow combRow = comb.getScreen().mLines[comb.getScreen().externalToInternalRow(0)];
        assertEquals("REP must ignore zero-width combining marks", 11, combRow.getSpaceUsed());

        // IRM + REP must shift existing text right accurately (including styles).
        TerminalEmulator irm = new TerminalEmulator(new RecordingOutput(), 8, 2, 100, new RecordingClient());
        feed(irm, "\u001b[31m123456\u001b[0m\r\u001b[2G\u001b[4hX\u001b[2b\u001b[4l");
        assertEquals("1XXX2345", irm.getScreen().getTranscriptText());
        assertEquals(1, TextStyle.decodeForeColor(irm.getScreen().getStyleAt(0, 4)));

        // 2. Worst-case PERF-007 vectors: emoji REP and combining REP on 140x40 (previously 4-46+ s).
        TerminalEmulator wide = new TerminalEmulator(new RecordingOutput(), 140, 40, 100, new RecordingClient());
        long startNs = System.nanoTime();
        feed(wide, "\uD83D\uDE00" + "\u001b[9999b".repeat(200));
        // Adversarial variant resetting to column 0 before each REP across ~16 KiB.
        feed(wide, ("\r\uD83D\uDE00\u001b[9999b").repeat(1200));
        // Combining-mark REP flood.
        TerminalEmulator dense = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
        feed(dense, "a\u0301" + "\u001b[9999b".repeat(500));
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        assertTrue("PERF-007 REP vectors must finish well under 500 ms, took " + elapsedMs + " ms", elapsedMs < 500L);
    }

    @Test
    public void sec015_terminalRowCopyIntervalAndSetChar_preserveWideCombiningOverlapAndInvariants() {
        // 1. Double-wide-split same-row overlap: ['中'(0..1), '文'(2..3)] copying [0, 2) -> col 1.
        TerminalRow row = new TerminalRow(4, TextStyle.NORMAL);
        long sRed = TextStyle.encode(1, TextStyle.COLOR_INDEX_BACKGROUND, 0);
        long sBlue = TextStyle.encode(4, TextStyle.COLOR_INDEX_BACKGROUND, 0);
        row.setChar(0, '中', sRed);
        row.setChar(2, '文', sBlue);
        row.copyInterval(row, 0, 2, 1);
        assertRowInvariants(row, 4);
        assertEquals(" 中 ", new String(row.mText, 0, row.getSpaceUsed()));
        assertEquals(sRed, row.getStyle(1));

        // 2. Source wide char split at sourceX1 (second half -> ' ') and sourceX2 (first half -> ' ').
        TerminalRow src = new TerminalRow(4, TextStyle.NORMAL);
        src.setChar(0, '中', sRed);
        src.setChar(0, 0x0301, sRed);
        src.setChar(2, '文', sBlue);
        TerminalRow dst = new TerminalRow(4, TextStyle.NORMAL);
        dst.setChar(0, 'x', TextStyle.NORMAL);
        dst.setChar(1, 'y', TextStyle.NORMAL);
        dst.setChar(2, 'z', TextStyle.NORMAL);
        dst.setChar(3, 'w', TextStyle.NORMAL);
        dst.copyInterval(src, 1, 3, 1);
        assertRowInvariants(dst, 4);
        assertEquals("x  w", new String(dst.mText, 0, dst.getSpaceUsed()));

        // 3. Same-row right shift splitting trailing wide char into last column and preserving combining marks.
        TerminalRow shift = new TerminalRow(5, TextStyle.NORMAL);
        shift.setChar(0, 'a', sRed);
        shift.setChar(0, 0x0301, sRed);
        shift.setChar(1, 0x1F600, sBlue); // surrogate wide emoji at cols 1..2
        shift.setChar(3, '中', sRed);     // wide char at cols 3..4
        shift.copyInterval(shift, 0, 4, 1);
        assertRowInvariants(shift, 5);
        // Col 0 unchanged ('a'+'\u0301'), col 1 = 'a'+'\u0301', cols 2..3 = emoji, col 4 = ' ' (split '中').
        assertEquals("a\u0301a\u0301\uD83D\uDE00 ", new String(shift.mText, 0, shift.getSpaceUsed()));

        // 4. Wide char overwriting adjacent cell that has combining marks drops old combining marks.
        TerminalRow overwrite = new TerminalRow(4, TextStyle.NORMAL);
        overwrite.setChar(0, 'a', TextStyle.NORMAL);
        overwrite.setChar(1, 'b', TextStyle.NORMAL);
        overwrite.setChar(1, 0x0301, TextStyle.NORMAL);
        overwrite.setChar(2, 'c', TextStyle.NORMAL);
        overwrite.setChar(0, '中', sRed);
        assertRowInvariants(overwrite, 4);
        assertEquals("中c ", new String(overwrite.mText, 0, overwrite.getSpaceUsed()));

        // 5. Deterministic randomized stress over fast/slow rows, wide/surrogate/combining chars, and copyInterval.
        java.util.Random rng = new java.util.Random(42L);
        int cols = 12;
        TerminalRow[] rows = new TerminalRow[]{
            new TerminalRow(cols, TextStyle.NORMAL),
            new TerminalRow(cols, TextStyle.NORMAL)
        };
        int[] alphabet = new int[]{'a', 'b', ' ', '中', '文', 0x1F600, 0x0301, 0xE0100};
        for (int step = 0; step < 500; step++) {
            TerminalRow target = rows[rng.nextInt(2)];
            int op = rng.nextInt(10);
            if (op < 6) {
                int c = rng.nextInt(cols);
                int cp = alphabet[rng.nextInt(alphabet.length)];
                if (WcWidth.width(cp) == 2 && c == cols - 1) c = cols - 2;
                target.setChar(c, cp, TextStyle.encode(step % 8, TextStyle.COLOR_INDEX_BACKGROUND, 0));
            } else if (op < 9) {
                TerminalRow source = rows[rng.nextInt(2)];
                int x1 = rng.nextInt(cols);
                int x2 = x1 + rng.nextInt(cols - x1 + 1);
                int dest = rng.nextInt(cols - (x2 - x1) + 1);
                target.copyInterval(source, x1, x2, dest);
            } else {
                target.clear(TextStyle.NORMAL);
            }
            assertRowInvariants(target, cols);
        }
    }

    /** Verifies TerminalRow column offsets match a linear scan from index 0 and total width equals cols. */
    private static void assertRowInvariants(TerminalRow row, int cols) {
        int spaceUsed = row.getSpaceUsed();
        assertTrue("spaceUsed must be positive and <= mText.length", spaceUsed >= 0 && spaceUsed <= row.mText.length);
        assertEquals(spaceUsed, row.findStartOfColumn(cols));
        int currentCol = 0;
        int idx = 0;
        while (idx < spaceUsed) {
            int cellStart = idx;
            int cp = Character.codePointAt(row.mText, idx);
            int w = WcWidth.width(cp);
            assertTrue("Cell base char must have positive width at idx=" + idx, w == 1 || w == 2);
            idx += Character.charCount(cp);
            while (idx < spaceUsed) {
                int nextCp = Character.codePointAt(row.mText, idx);
                if (WcWidth.width(nextCp) > 0) break;
                idx += Character.charCount(nextCp);
            }
            assertEquals("findStartOfColumn mismatch at col " + currentCol, cellStart, row.findStartOfColumn(currentCol));
            if (w == 2) {
                assertEquals("findStartOfColumn mismatch at second half of wide col " + (currentCol + 1),
                    cellStart, row.findStartOfColumn(currentCol + 1));
            }
            currentCol += w;
        }
        assertEquals("Total column display width must equal mColumns", cols, currentCol);
    }

    @Test
    public void bug008_wideCharOverwritingAdjacentCombiningCell_dropsCombiningMarksAndPreservesRowInvariants() {
        // 1. E2E TerminalEmulator stream: wide char at col 0 overwriting col 1 with combining mark
        //    must drop col 1's combining mark instead of grafting it onto the new wide char.
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 6, 2, 100, new RecordingClient());
        feed(emu, "ab\u0301c\r中");
        TerminalRow row0 = emu.getScreen().mLines[emu.getScreen().externalToInternalRow(0)];
        assertRowInvariants(row0, 6);
        assertEquals("中c", emu.getScreen().getTranscriptText());
        assertEquals("中c   ", new String(row0.mText, 0, row0.getSpaceUsed()));

        // 2. Exhausting the 15-combining-mark budget on col 1 then overwriting with a wide char at col 0
        //    must leave a fresh combining-mark budget so a subsequent U+0302 attaches to '中'.
        TerminalEmulator budgetEmu = new TerminalEmulator(new RecordingOutput(), 6, 2, 100, new RecordingClient());
        feed(budgetEmu, "ab" + "\u0301".repeat(15) + "c\r中\u0302");
        TerminalRow budgetRow = budgetEmu.getScreen().mLines[budgetEmu.getScreen().externalToInternalRow(0)];
        assertRowInvariants(budgetRow, 6);
        assertEquals("中\u0302c", budgetEmu.getScreen().getTranscriptText());
        assertEquals("中\u0302c   ", new String(budgetRow.mText, 0, budgetRow.getSpaceUsed()));

        // 3. Supplementary width-1 base + supplementary variation selector (U+E0100) + BMP combining mark
        //    at col 1 overwritten by supplementary wide emoji (U+1F600) at col 0 (< mColumns - 2)
        //    and at col == mColumns - 2, preserving mColumnStart and mSpaceUsed invariants.
        TerminalRow row = new TerminalRow(5, TextStyle.NORMAL);
        row.setChar(0, 'a', TextStyle.NORMAL);
        row.setChar(0, 0x0300, TextStyle.NORMAL);
        row.setChar(1, 0x1D400, TextStyle.NORMAL);
        row.setChar(1, 0xE0100, TextStyle.NORMAL);
        row.setChar(1, 0x0301, TextStyle.NORMAL);
        row.setChar(2, 'c', TextStyle.NORMAL);
        row.setChar(4, 'z', TextStyle.NORMAL);
        row.setChar(4, 0xE0100, TextStyle.NORMAL);
        assertRowInvariants(row, 5);

        row.setChar(0, 0x1F600, TextStyle.NORMAL);
        assertRowInvariants(row, 5);
        assertEquals("\uD83D\uDE00c z\uDB40\uDD00", new String(row.mText, 0, row.getSpaceUsed()));

        // Overwrite at columnToSet == mColumns - 2 (col 3) dropping col 4's supplementary combining mark.
        row.setChar(3, '中', TextStyle.NORMAL);
        assertRowInvariants(row, 5);
        assertEquals("\uD83D\uDE00c中", new String(row.mText, 0, row.getSpaceUsed()));
        assertEquals(4, row.getSpaceUsed());

        // Overwrite adjacent wide char with combining marks at col 1..2 from col 0.
        TerminalRow wideAdj = new TerminalRow(5, TextStyle.NORMAL);
        wideAdj.setChar(0, 'a', TextStyle.NORMAL);
        wideAdj.setChar(1, '漢', TextStyle.NORMAL);
        wideAdj.setChar(1, 0x0301, TextStyle.NORMAL);
        wideAdj.setChar(1, 0xE0100, TextStyle.NORMAL);
        wideAdj.setChar(3, 'c', TextStyle.NORMAL);
        wideAdj.setChar(0, '中', TextStyle.NORMAL);
        assertRowInvariants(wideAdj, 5);
        assertEquals("中 c ", new String(wideAdj.mText, 0, wideAdj.getSpaceUsed()));
    }

    @Test
    public void bug012_decsed_erasesLinearScreenRangesAndPreservesProtectedCells() {
        // DECSED 0 (CSI ? 0 J): erase from cursor to end of display, preserving protected cells.
        TerminalEmulator emu0 = new TerminalEmulator(new RecordingOutput(), 10, 4, 100, new RecordingClient());
        feed(emu0, "0123456789\r\nabcdefghij\r\nA\u001b[1\"qB\u001b[0\"qCDEFGHIJ\r\n9876543210");
        feed(emu0, "\u001b[2;6H\u001b[?0J");
        assertEquals("0123456789", emu0.getScreen().getSelectedText(0, 0, 9, 0));
        assertEquals("abcde", emu0.getScreen().getSelectedText(0, 1, 9, 1));
        assertEquals(" B", emu0.getScreen().getSelectedText(0, 2, 9, 2));
        assertEquals("", emu0.getScreen().getSelectedText(0, 3, 9, 3));

        // DECSED 1 (CSI ? 1 J): erase from start of display through cursor, preserving protected cells.
        TerminalEmulator emu1 = new TerminalEmulator(new RecordingOutput(), 10, 4, 100, new RecordingClient());
        feed(emu1, "01234567\u001b[1\"q8\u001b[0\"q9\r\nabcdefghij\r\nABCDEFGHIJ\r\n9876543210");
        feed(emu1, "\u001b[3;5H\u001b[?1J");
        assertEquals("        8", emu1.getScreen().getSelectedText(0, 0, 9, 0));
        assertEquals("", emu1.getScreen().getSelectedText(0, 1, 9, 1));
        assertEquals("     FGHIJ", emu1.getScreen().getSelectedText(0, 2, 9, 2));
        assertEquals("9876543210", emu1.getScreen().getSelectedText(0, 3, 9, 3));

        // DECSEL (CSI ? 0 K / CSI ? 1 K) must continue erasing only the cursor row.
        TerminalEmulator lineEmu = new TerminalEmulator(new RecordingOutput(), 6, 3, 100, new RecordingClient());
        feed(lineEmu, "111111\r\n222222\r\n333333");
        feed(lineEmu, "\u001b[2;4H\u001b[?0K");
        assertEquals("111111\n222\n333333", lineEmu.getScreen().getTranscriptText());
        feed(lineEmu, "\u001b[2;2H\u001b[?1K");
        assertEquals("111111\n  2\n333333", lineEmu.getScreen().getTranscriptText());
    }

    @Test
    public void bug013_originMode_cnlCplVprHpa_doNotDoubleAddMargins() {
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
        // Vertical scroll region rows 6..20 (0-based [5, 20)) and enable DECOM.
        feed(emu, "\u001b[6;20r\u001b[?6h");
        assertEquals(5, emu.getCursorRow());
        assertEquals(0, emu.getCursorCol());

        // HPA (CSI n `) must not shift cursor row by mTopMargin.
        feed(emu, "\u001b[1`");
        assertEquals(5, emu.getCursorRow());
        assertEquals(0, emu.getCursorCol());
        feed(emu, "\u001b[4`");
        assertEquals(5, emu.getCursorRow());
        assertEquals(3, emu.getCursorCol());

        // CNL (CSI n E) and CPL (CSI n F) must move relative to current row without adding mTopMargin.
        feed(emu, "\u001b[1E");
        assertEquals(6, emu.getCursorRow());
        assertEquals(0, emu.getCursorCol());
        feed(emu, "\u001b[1F");
        assertEquals(5, emu.getCursorRow());
        assertEquals(0, emu.getCursorCol());

        // Enable DECLRMM with left/right margins 6..40 (0-based [5, 40)); cursor homes to (5, 5).
        feed(emu, "\u001b[?69h\u001b[6;40s");
        assertEquals(5, emu.getCursorRow());
        assertEquals(5, emu.getCursorCol());

        // VPR (CSI n e) must keep column at 5 and move row by +1 to 6.
        feed(emu, "\u001b[1e");
        assertEquals(6, emu.getCursorRow());
        assertEquals(5, emu.getCursorCol());

        // HPA under DECLRMM + DECOM moves relative to left margin without altering row.
        feed(emu, "\u001b[3`");
        assertEquals(6, emu.getCursorRow());
        assertEquals(7, emu.getCursorCol());

        // CNL / CPL under DECLRMM + DECOM reset column to left margin and stay clamped inside margins.
        feed(emu, "\u001b[2E");
        assertEquals(8, emu.getCursorRow());
        assertEquals(5, emu.getCursorCol());
        feed(emu, "\u001b[1F");
        assertEquals(7, emu.getCursorRow());
        assertEquals(5, emu.getCursorCol());

        feed(emu, "\u001b[99E");
        assertEquals(19, emu.getCursorRow());
        assertEquals(5, emu.getCursorCol());
        feed(emu, "\u001b[99F");
        assertEquals(5, emu.getCursorRow());
        assertEquals(5, emu.getCursorCol());
        feed(emu, "\u001b[99e");
        assertEquals(19, emu.getCursorRow());
        assertEquals(5, emu.getCursorCol());

        // Disabling DECOM restores absolute behavior.
        feed(emu, "\u001b[?6l\u001b[3;5H");
        assertEquals(2, emu.getCursorRow());
        assertEquals(4, emu.getCursorCol());
        feed(emu, "\u001b[1e");
        assertEquals(3, emu.getCursorRow());
        assertEquals(4, emu.getCursorCol());
        feed(emu, "\u001b[2`");
        assertEquals(3, emu.getCursorRow());
        assertEquals(1, emu.getCursorCol());
        feed(emu, "\u001b[1E");
        assertEquals(4, emu.getCursorRow());
        assertEquals(0, emu.getCursorCol());
        feed(emu, "\u001b[2F");
        assertEquals(2, emu.getCursorRow());
        assertEquals(0, emu.getCursorCol());
    }

    @Test
    public void bug014_truncatedUtf8InEscapes_andOverlongBoundarySequences() {
        // 1. Truncated UTF-8 inside CSI must abort CSI and not leak U+FFFD to the screen.
        TerminalEmulator csiEmu = new TerminalEmulator(new RecordingOutput(), 40, 4, 100, new RecordingClient());
        byte[] truncCsi = new byte[]{0x1b, '[', '3', '1', (byte) 0xC2, 'm', 'X'};
        csiEmu.append(truncCsi, truncCsi.length);
        assertEquals("mX", csiEmu.getScreen().getTranscriptText());
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND,
            TextStyle.decodeForeColor(csiEmu.getScreen().getStyleAt(0, 1)));

        // 2. Truncated UTF-8 inside OSC 52 must stay inside OSC (no screen leak, invalid Base64 ignored).
        RecordingOutput osc52Out = new RecordingOutput();
        TerminalEmulator osc52Emu = new TerminalEmulator(osc52Out, 40, 4, 100, new RecordingClient());
        byte[] truncOsc52 = new byte[]{
            0x1b, ']', '5', '2', ';', 'c', ';', 'a', 'G', 'V', 's', (byte) 0xC2, 'b', 'G', '8', '=', 0x07
        };
        osc52Emu.append(truncOsc52, truncOsc52.length);
        assertEquals("", osc52Emu.getScreen().getTranscriptText());
        assertTrue("Truncated UTF-8 inside OSC 52 Base64 must not decode cleanly",
            osc52Out.clipboardCopies.isEmpty());

        // 3. Truncated UTF-8 inside OSC 0 title enters title as U+FFFD without leaking to screen.
        TerminalEmulator osc0Emu = new TerminalEmulator(new RecordingOutput(), 40, 4, 100, new RecordingClient());
        byte[] truncOsc0 = new byte[]{0x1b, ']', '0', ';', 'h', 'i', (byte) 0xC2, '!', 0x07};
        osc0Emu.append(truncOsc0, truncOsc0.length);
        assertEquals("", osc0Emu.getScreen().getTranscriptText());
        assertEquals("hi\uFFFD!", osc0Emu.getTitle());

        // 4. Truncated UTF-8 inside APC is swallowed without leaking U+FFFD to screen.
        TerminalEmulator apcEmu = new TerminalEmulator(new RecordingOutput(), 40, 4, 100, new RecordingClient());
        byte[] truncApc = new byte[]{0x1b, '_', (byte) 0xC2, 'x', 0x1b, '\\', 'A'};
        apcEmu.append(truncApc, truncApc.length);
        assertEquals("A", apcEmu.getScreen().getTranscriptText());

        // 5. Overlong 3-byte U+07FF (0xE0 0x9F 0xBF) and 4-byte U+FFFF (0xF0 0x8F 0xBF 0xBF) must become U+FFFD,
        //    while valid boundary sequences U+07FF, U+0800, and U+10000 decode normally.
        TerminalEmulator utf8Emu = new TerminalEmulator(new RecordingOutput(), 40, 4, 100, new RecordingClient());
        byte[] overlongAndValid = new byte[]{
            (byte) 0xE0, (byte) 0x9F, (byte) 0xBF,             // overlong U+07FF -> U+FFFD
            (byte) 0xF0, (byte) 0x8F, (byte) 0xBF, (byte) 0xBF, // overlong U+FFFF -> U+FFFD
            (byte) 0xDF, (byte) 0xBF,                          // valid 2-byte U+07FF
            (byte) 0xE0, (byte) 0xA0, (byte) 0x80,             // valid 3-byte U+0800
            (byte) 0xF0, (byte) 0x90, (byte) 0x80, (byte) 0x80  // valid 4-byte U+10000
        };
        utf8Emu.append(overlongAndValid, overlongAndValid.length);
        assertEquals("\uFFFD\uFFFD\u07FF\u0800\uD800\uDC00", utf8Emu.getScreen().getTranscriptText());
    }

    @Test
    public void bug015_osc10ChainedQueriesAndSkippedSlots_replyWithCorrectCodesAndParseAllColors() {
        RecordingOutput out = new RecordingOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, new RecordingClient());

        // 1. Chained OSC 10;?;?;? must reply with OSC 10, 11, and 12 (not three OSC 10 replies).
        feed(emu, "\u001b]10;?;?;?\u0007");
        assertEquals(3, out.writes.size());
        assertTrue("First reply must be OSC 10, got " + out.writes.get(0),
            out.writes.get(0).startsWith("\u001b]10;rgb:"));
        assertTrue("Second reply must be OSC 11, got " + out.writes.get(1),
            out.writes.get(1).startsWith("\u001b]11;rgb:"));
        assertTrue("Third reply must be OSC 12, got " + out.writes.get(2),
            out.writes.get(2).startsWith("\u001b]12;rgb:"));

        // 2. Chained OSC 11;?;? with ST terminator replies with OSC 11 and 12.
        out.writes.clear();
        feed(emu, "\u001b]11;?;?\u001b\\");
        assertEquals(2, out.writes.size());
        assertTrue(out.writes.get(0).startsWith("\u001b]11;rgb:") && out.writes.get(0).endsWith("\u001b\\"));
        assertTrue(out.writes.get(1).startsWith("\u001b]12;rgb:") && out.writes.get(1).endsWith("\u001b\\"));

        // 3. Consecutive empty slots OSC 10;;;#112233 skip fg & bg and update cursor color.
        int origFg = emu.mColors.mCurrentColors[TextStyle.COLOR_INDEX_FOREGROUND];
        int origBg = emu.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND];
        feed(emu, "\u001b]10;;;#112233\u0007");
        assertEquals(origFg, emu.mColors.mCurrentColors[TextStyle.COLOR_INDEX_FOREGROUND]);
        assertEquals(origBg, emu.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]);
        assertEquals(0xFF112233, emu.mColors.mCurrentColors[TextStyle.COLOR_INDEX_CURSOR]);

        // 4. Middle empty slot OSC 10;#223344;;#556677 updates fg & cursor while preserving bg.
        feed(emu, "\u001b]10;#223344;;#556677\u0007");
        assertEquals(0xFF223344, emu.mColors.mCurrentColors[TextStyle.COLOR_INDEX_FOREGROUND]);
        assertEquals(origBg, emu.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]);
        assertEquals(0xFF556677, emu.mColors.mCurrentColors[TextStyle.COLOR_INDEX_CURSOR]);

        // 5. Skipped slots ending in a query OSC 10;;;? replies with OSC 12 for cursor color.
        out.writes.clear();
        feed(emu, "\u001b]10;;;?\u0007");
        assertEquals(List.of("\u001b]12;rgb:5555/6666/7777\u0007"), out.writes);
    }

    @Test
    public void bug016_apcWithConsecutiveEscBeforeSt_terminatesCleanly() {
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 40, 4, 100, new RecordingClient());
        feed(emu, "before\u001b_payload\u001b\u001b\\after");
        feed(emu, "\r\n1\u001b_x\u001b\u001b\u001b\\2");
        feed(emu, "\r\n3\u001b_a\u001bb\\c\u001b\\4");
        assertEquals("beforeafter\n12\n34", emu.getScreen().getTranscriptText());
    }

    @Test
    public void bug017_csiOver32Params_discardsExcessWithoutCorruptingParam32OrSubParams() {
        // 1. 33 semicolon-separated SGR params: param 32 is 3 (italic), param 33 is 1 (discarded).
        //    Must not merge into 31 (red foreground).
        TerminalEmulator sgrEmu = new TerminalEmulator(new RecordingOutput(), 40, 4, 100, new RecordingClient());
        feed(sgrEmu, "\u001b[" + "0;".repeat(31) + "3;1mX");
        long styleX = sgrEmu.getScreen().getStyleAt(0, 0);
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, TextStyle.decodeForeColor(styleX));
        assertEquals(TextStyle.CHARACTER_ATTRIBUTE_ITALIC, TextStyle.decodeEffect(styleX));

        // 2. Colon sub-parameter overflow on 33rd slot must neither merge into mArgs[31] nor wrap
        //    bit shift (1 << 32 == 1) onto bit 0 and suppress mArgs[0].
        TerminalEmulator colonEmu = new TerminalEmulator(new RecordingOutput(), 40, 4, 100, new RecordingClient());
        feed(colonEmu, "\u001b[1;" + "23;".repeat(30) + "3:1mY");
        long styleY = colonEmu.getScreen().getStyleAt(0, 0);
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, TextStyle.decodeForeColor(styleY));
        assertEquals(TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_ITALIC,
            TextStyle.decodeEffect(styleY));

        // 3. DECSET with >32 params: param 32 is 1 (DECCKM), param 33 is 000 (discarded, not merged to 1000).
        TerminalEmulator decsetEmu = new TerminalEmulator(new RecordingOutput(), 40, 4, 100, new RecordingClient());
        feed(decsetEmu, "\u001b[?" + "0;".repeat(31) + "1;000h");
        assertTrue("32nd DECSET param (1 = DECCKM) must be applied", decsetEmu.isCursorKeysApplicationMode());
        assertFalse("Excess 33rd DECSET param must not merge into 1000 (mouse tracking)",
            decsetEmu.isMouseTrackingActive());
    }

    @Test
    public void dec1003_reportsDrags_and1000DoesNot() {
        RecordingOutput out = new RecordingOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, new RecordingClient());

        feed(emu, "\u001b[?1003h\u001b[?1006h");
        emu.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, 3, 4, true);
        assertEquals("\u001b[<32;3;4M", out.joinedWrites());

        out.writes.clear();
        feed(emu, "\u001b[?1000h");
        emu.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, 3, 4, true);
        assertEquals("", out.joinedWrites());
    }

    private static String rowText(TerminalEmulator emu, int row) {
        return emu.getScreen().getSelectedText(0, row, emu.mColumns, row).trim();
    }

    private static void assertNothingPrinted(String message, TerminalEmulator emu) {
        assertEquals(message, "prompt$", emu.getScreen().getTranscriptText().trim());
        assertEquals(message, 0, emu.getCursorRow());
        assertEquals(message, 8, emu.getCursorCol());
    }

    @Test
    public void longOsc52_isCopiedAndPrintsNothing() {
        for (String end : new String[]{"\u0007", "\u001b\\"}) {
            for (int base64Length : new int[]{8_000, 12_000, 1 << 20}) {
                RecordingOutput out = new RecordingOutput();
                TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, new RecordingClient());
                feed(emu, "prompt$ \u001b]52;c;" + "YWFh".repeat(base64Length / 4) + end);

                assertNothingPrinted(base64Length + " characters", emu);
                assertEquals(1, out.clipboardCopies.size());
                assertEquals("a".repeat(base64Length / 4 * 3), out.clipboardCopies.get(0));
            }
        }
    }

    @Test
    public void overlongOsc_isDroppedWholeAndPrintsNothing() {
        for (String end : new String[]{"\u0007", "\u001b\\"}) {
            RecordingOutput out = new RecordingOutput();
            TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, new RecordingClient());
            feed(emu, "prompt$ \u001b]52;c;" + "YWFh".repeat((1 << 18) + 100) + end);
            feed(emu, "\u001b]0;" + "t".repeat(9000) + end);
            assertNothingPrinted("After overlong strings", emu);
            assertTrue(out.clipboardCopies.isEmpty());
            assertTrue(out.titles.isEmpty());

            feed(emu, "\u001b]0;short" + end + "\u001b]52;c;aGVsbG8=" + end);
            assertEquals("The next string must work again", List.of("short"), out.titles);
            assertEquals(List.of("hello"), out.clipboardCopies);
        }
    }

    @Test
    public void overlongDcs_printsNothing() {
        RecordingOutput out = new RecordingOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, new RecordingClient());
        // A backslash is ordinary Sixel data, so on its own it must not end the discarded string.
        feed(emu, "prompt$ \u001bPq" + "A".repeat(9000) + "\\" + "A".repeat(3000) + "\u001b\\");
        assertNothingPrinted("After an overlong DCS", emu);

        feed(emu, "\u001bP+q6b75\u001b\\");
        assertEquals("The next string must work again", "\u001bP1+r6b75=1B5B41\u001b\\", out.joinedWrites());
    }

    @Test
    public void dcs_endsOnlyAtStringTerminator() {
        RecordingOutput out = new RecordingOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 80, 24, 100, new RecordingClient());
        // A backslash is Sixel data and BEL does not end a DCS; the terminator may arrive in a later read.
        feed(emu, "\u001bPqA\\A\u0007B\u001b");
        feed(emu, "\\Z");
        assertEquals("Z", rowText(emu, 0));

        // tmux passthrough doubles the ESC of the sequence it wraps.
        feed(emu, "\u001bPtmux;\u001b\u001b]0;t\u0007\u001b\\Y");
        assertEquals("ZY", rowText(emu, 0));

        // Any other byte after ESC drops the string and is read as the sequence it starts.
        feed(emu, "\u001bPqjunk\u001b[1mX");
        assertEquals("ZYX", rowText(emu, 0));

        feed(emu, "\u001bP+q6b75\u001b\\");
        assertEquals("\u001bP1+r6b75=1B5B41\u001b\\", out.joinedWrites());
    }

    @Test
    public void unterminatedString_endsOnRis() {
        for (String start : new String[]{"\u001bPq12", "\u001b]0;title"}) {
            TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
            feed(emu, start + "\u001bc\u001b]104\u0007hello\r\n$ ls");
            assertEquals(start, "hello", rowText(emu, 0));
            assertEquals(start, "$ ls", rowText(emu, 1));
        }
    }

    @Test
    public void overlongUnterminatedString_recovers() {
        for (String start : new String[]{"\u001bPq", "\u001b]0;", "\u001b]52;c;"}) {
            TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
            feed(emu, start + "A".repeat(2_000_000) + "\u001bcvisible");
            assertEquals("visible", rowText(emu, 0));
        }
    }

    @Test
    public void apc_endsOnCanSubAndRis() {
        for (String recover : new String[]{"\u0018", "\u001a", "\u001b\u0018", "\u001b\u001a", "\u001bc", "\u001b\u001bc", "\u001b\\"}) {
            TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
            feed(emu, "\u001b_junk" + recover + "visible");
            assertEquals("visible", rowText(emu, 0));
        }
    }

    @Test
    public void ris_leavesTheAlternateScreen() {
        for (boolean resizeInBetween : new boolean[]{false, true}) {
            TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
            for (int i = 0; i < 40; i++) feed(emu, "main " + i + "\r\n");
            feed(emu, "\u001b[?1049hTUI killed");
            if (resizeInBetween) emu.resize(60, 12);
            feed(emu, "\u001bc");

            assertFalse(emu.isAlternateBufferActive());
            assertEquals("", emu.getScreen().getTranscriptText().trim());
            assertEquals(0, emu.getCursorRow());
            assertEquals(0, emu.getCursorCol());

            for (int i = 0; i < 60; i++) feed(emu, "after " + i + "\r\n");
            assertEquals(60 + 1 - emu.mRows, emu.getScreen().getActiveTranscriptRows());
            assertTrue(emu.getScreen().getTranscriptText().startsWith("after 0\nafter 1\n"));
        }
    }

    @Test
    public void decstr_keepsTheBuffer() {
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 80, 24, 100, new RecordingClient());
        feed(emu, "\u001b[?1049hTUI\u001b[!p");
        assertTrue(emu.isAlternateBufferActive());
        assertEquals("TUI", rowText(emu, 0));
    }

    private static TerminalEmulator sixLines() {
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 10, 6, 100, new RecordingClient());
        feed(emu, "L0\r\nL1\r\nL2\r\nL3\r\nL4\r\nL5");
        return emu;
    }

    private static String rows(TerminalEmulator emu) {
        StringBuilder all = new StringBuilder();
        for (int row = 0; row < emu.mRows; row++) all.append(rowText(emu, row)).append('/');
        return all.toString();
    }

    @Test
    public void autowrapBelowTheRegion_doesNotScroll() {
        // On the last row there is nowhere to go: the text goes on at the start of the same row.
        TerminalEmulator last = sixLines();
        feed(last, "\u001b[1;5r\u001b[6;1Habcdefghijkl");
        assertEquals("L0/L1/L2/L3/L4/klcdefghij/", rows(last));
        assertEquals(0, last.getScreen().getActiveTranscriptRows());

        // Above the last row it moves down.
        TerminalEmulator between = sixLines();
        feed(between, "\u001b[1;3r\u001b[4;1Habcdefghijkl");
        assertEquals("L0/L1/L2/abcdefghij/kl/L5/", rows(between));

        // In the last row of the region it still scrolls the region only.
        TerminalEmulator inside = sixLines();
        feed(inside, "\u001b[1;3r\u001b[3;1Habcdefghijkl");
        assertEquals("L1/abcdefghij/kl/L3/L4/L5/", rows(inside));
    }

    @Test
    public void reverseIndexAboveTheRegion_doesNotScroll() {
        TerminalEmulator emu = sixLines();
        feed(emu, "\u001b[4;6r\u001b[3;1H\u001bM");
        assertEquals("L0/L1/L2/L3/L4/L5/", rows(emu));
        assertEquals(1, emu.getCursorRow());

        feed(emu, "\u001bM\u001bM\u001bM");
        assertEquals("L0/L1/L2/L3/L4/L5/", rows(emu));
        assertEquals(0, emu.getCursorRow());

        feed(emu, "\u001b[4;1H\u001bM");
        assertEquals("L0/L1/L2//L3/L4/", rows(emu));
        assertEquals(3, emu.getCursorRow());
    }

    @Test
    public void controlCharacters_areNotStoredInCells() {
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 20, 3, 100, new RecordingClient());
        // The line-drawing set shows CR and NL as symbols; DEL prints nothing, and neither does a cancelled sequence.
        feed(emu, "ls\u001b(0dh\u001b(B rest\r\nab\u007fc\r\nx\u001b[\u0018y");
        assertEquals("ls\u240d\u2424 rest", rowText(emu, 0));
        assertEquals("abc", rowText(emu, 1));
        assertEquals("xy", rowText(emu, 2));
    }

    @Test
    public void originMode_appliesToReportsAndVpa() {
        RecordingOutput out = new RecordingOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 20, 8, 100, new RecordingClient());
        feed(emu, "\u001b[3;5r\u001b[?6h\u001b[6n\u001b[?6n");
        assertEquals("\u001b[1;1R\u001b[?1;1;1R", out.joinedWrites());
        feed(emu, "\u001b[2d");
        assertEquals(3, emu.getCursorRow());

        feed(emu, "\u001b[?6l");
        assertEquals(0, emu.getCursorRow());
        assertEquals(0, emu.getCursorCol());
        feed(emu, "\u001b[2d");
        assertEquals(1, emu.getCursorRow());

        out.writes.clear();
        feed(emu, "\u001b[?69h\u001b[4;10s\u001b[?6h\u001b[2;3H\u001b[6n");
        assertEquals("\u001b[2;3R", out.joinedWrites());
    }

    @Test
    public void reverseIndexAndInsertLine_dropAPendingWrap() {
        TerminalEmulator ri = new TerminalEmulator(new RecordingOutput(), 20, 4, 100, new RecordingClient());
        feed(ri, "\u001b[2H" + "a".repeat(20) + "\u001bMX");
        assertEquals("X", rowText(ri, 0));
        assertEquals(0, ri.getCursorRow());
        assertEquals(19, ri.getCursorCol());
        assertEquals("a".repeat(20), rowText(ri, 1));

        TerminalEmulator il = new TerminalEmulator(new RecordingOutput(), 20, 4, 100, new RecordingClient());
        feed(il, "\u001b[2H" + "a".repeat(20) + "\u001b[LX");
        assertEquals("X", rowText(il, 1));
        assertEquals("a".repeat(20), rowText(il, 2));
    }

    @Test
    public void unassignedCodePoint_keepsItsWidth() {
        // Reserved for ideographs, so wide, but no Unicode version assigns it (like a new emoji on an old phone).
        int codePoint = 0x2FFFD;
        assertEquals(Character.UNASSIGNED, Character.getType(codePoint));
        assertEquals(2, WcWidth.width(codePoint));
        TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 20, 3, 100, new RecordingClient());
        String text = new String(Character.toChars(codePoint)) + "|";
        feed(emu, text);
        assertEquals(3, emu.getCursorCol());
        assertEquals(text, rowText(emu, 0));
    }

    @Test
    public void codePointAboveTheMaximum_isReplaced() {
        byte[][] invalid = {
            {(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80}, // U+110000
            {(byte) 0xF7, (byte) 0xBF, (byte) 0xBF, (byte) 0xBF}, // U+1FFFFF
            {(byte) 0xED, (byte) 0xA0, (byte) 0x80}, // U+D800
            {(byte) 0xED, (byte) 0xBF, (byte) 0xBF}, // U+DFFF
        };
        for (byte[] bytes : invalid) {
            TerminalEmulator emu = new TerminalEmulator(new RecordingOutput(), 20, 3, 100, new RecordingClient());
            emu.append(bytes, bytes.length);
            assertEquals("\uFFFD", rowText(emu, 0));
            assertEquals(1, emu.getCursorCol());
        }
    }
}
