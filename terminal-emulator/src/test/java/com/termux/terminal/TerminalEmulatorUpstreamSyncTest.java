package com.termux.terminal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Properties;

/**
 * Verifies upstream termux-app v0.118.0 -> v0.118.3 fixes and features synced into
 * {@code :terminal-emulator} alongside AkaSSH's local compatibility overloads and patches.
 */
public class TerminalEmulatorUpstreamSyncTest {

    @Test
    public void apcSequences_areConsumedSilentlyIncludingNonPrintableBytes() {
        TerminalEmulatorSecurityTest.RecordingOutput out = new TerminalEmulatorSecurityTest.RecordingOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 20, 4, 10, 20, 100, null);

        TerminalEmulatorSecurityTest.feed(emu, "\u001b_Gi=31,s=1,v=1,a=q,t=d,f=24;AAAA\u001b\\");
        assertEquals("", emu.getScreen().getTranscriptText());

        TerminalEmulatorSecurityTest.feed(emu, "hello \u001b_some\u0013\u001b_\\apc#end\u001b\\ world");
        assertEquals("hello  world", emu.getScreen().getTranscriptText());
    }

    @Test
    public void unsupportedIntermediateBytesAndPmSos_printNothing() {
        String[] sequences = {"\u001b[0%m", "\u001b[#{", "\u001b[>1 q", "\u001b%G", "\u001b F", "\u001b*B", "\u001b$(B",
            "\u001b^hello\u001b\\", "\u001bXhello\u001b\\"};
        for (String sequence : sequences) {
            TerminalEmulator emu = new TerminalEmulator(new TerminalEmulatorSecurityTest.RecordingOutput(), 20, 4, 100, null);
            TerminalEmulatorSecurityTest.feed(emu, "a" + sequence + "b");
            assertEquals(sequence, "ab", emu.getScreen().getTranscriptText());
        }

        // vim's startup probe expects the cursor where it was.
        TerminalEmulatorSecurityTest.RecordingOutput out = new TerminalEmulatorSecurityTest.RecordingOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 20, 4, 100, null);
        TerminalEmulatorSecurityTest.feed(emu, "\u001bPzz\u001b\\\u001b[0%m\u001b[6n");
        assertEquals("\u001b[1;1R", out.joinedWrites());
    }

    @Test
    public void csiPixelSizeReporting_tracksCellDimensionsAcrossResizeAndSessionUpdateSize() {
        TerminalEmulatorSecurityTest.RecordingOutput out = new TerminalEmulatorSecurityTest.RecordingOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 10, 5, 13, 15, 100, null);

        TerminalEmulatorSecurityTest.feed(emu, "\u001b[14t\u001b[16t");
        assertEquals("\u001b[4;75;130t\u001b[6;15;13t", out.joinedWrites());

        // 2-arg resize preserves existing cell pixel dimensions.
        out.writes.clear();
        emu.resize(20, 8);
        TerminalEmulatorSecurityTest.feed(emu, "\u001b[14t\u001b[16t");
        assertEquals("\u001b[4;120;260t\u001b[6;15;13t", out.joinedWrites());

        // 4-arg resize updates cell pixel dimensions even if cols/rows are unchanged.
        out.writes.clear();
        emu.resize(20, 8, 9, 18);
        TerminalEmulatorSecurityTest.feed(emu, "\u001b[14t\u001b[16t");
        assertEquals("\u001b[4;144;180t\u001b[6;18;9t", out.joinedWrites());
    }

    @Test
    public void sgrColonSubParams_underlineVariantsAndUnderlineColor() {
        TerminalEmulator emu = new TerminalEmulator(
            new TerminalEmulatorSecurityTest.RecordingOutput(), 20, 4, 100, null
        );

        // Kitty underline variants 4:1..4:5 enable underline; 4:0 disables underline.
        for (int variant = 1; variant <= 5; variant++) {
            TerminalEmulatorSecurityTest.feed(emu, "\u001b[0;1;4:" + variant + "m");
            assertEquals(
                TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE,
                emu.mEffect
            );
            TerminalEmulatorSecurityTest.feed(emu, "\u001b[4:0m");
            assertEquals(TextStyle.CHARACTER_ATTRIBUTE_BOLD, emu.mEffect);
        }

        // Colon-separated 24-bit colors and SGR 58/59 underline color.
        TerminalEmulatorSecurityTest.feed(emu, "\u001b[0;38:2:255:127:;58:2:10:20:30m");
        assertEquals(0xFFFF7F00, emu.mForeColor);
        assertEquals(0xFF0A141E, emu.mUnderlineColor);

        TerminalEmulatorSecurityTest.feed(emu, "\u001b[58:5:42m");
        assertEquals(42, emu.mUnderlineColor);

        TerminalEmulatorSecurityTest.feed(emu, "\u001b[59m");
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, emu.mUnderlineColor);

        // Leading/extra sub-parameters are skipped cleanly.
        TerminalEmulatorSecurityTest.feed(emu, "\u001b[0;38:2:1:2:3:48:2:4:5:6m");
        assertEquals(0xFF010203, emu.mForeColor);
        assertEquals(TextStyle.COLOR_INDEX_BACKGROUND, emu.mBackColor);
    }

    @Test
    public void sgr_isoColonFormWithColourSpace() {
        for (String colour : new String[]{"2::10:20:30", "2:0:10:20:30", "2:10:20:30"}) {
            TerminalEmulator emu = new TerminalEmulator(
                new TerminalEmulatorSecurityTest.RecordingOutput(), 20, 4, 100, null
            );
            TerminalEmulatorSecurityTest.feed(emu, "\u001b[38:" + colour + ";48:" + colour + ";58:" + colour + ";1m");
            assertEquals(colour, 0xFF0A141E, emu.mForeColor);
            assertEquals(colour, 0xFF0A141E, emu.mBackColor);
            assertEquals(colour, 0xFF0A141E, emu.mUnderlineColor);
            assertEquals(colour, TextStyle.CHARACTER_ATTRIBUTE_BOLD, emu.mEffect);
        }

        // The semicolon form has no such slot: a fifth parameter is an attribute of its own.
        TerminalEmulator emu = new TerminalEmulator(
            new TerminalEmulatorSecurityTest.RecordingOutput(), 20, 4, 100, null
        );
        TerminalEmulatorSecurityTest.feed(emu, "\u001b[38;2;10;20;30;1m");
        assertEquals(0xFF0A141E, emu.mForeColor);
        assertEquals(TextStyle.CHARACTER_ATTRIBUTE_BOLD, emu.mEffect);
    }

    @Test
    public void horizontalMargins_respectedByReverseIndexScrollDownAndScrollStyle() {
        TerminalEmulator emu = new TerminalEmulator(
            new TerminalEmulatorSecurityTest.RecordingOutput(), 6, 3, 100, null
        );
        TerminalEmulatorSecurityTest.feed(emu, "123456\r\nabcdef\r\nABCDEF");

        // Enable DECLRMM and set left=2, right=5 (1-based) -> columns [1..4].
        TerminalEmulatorSecurityTest.feed(emu, "\u001b[?69h\u001b[2;5s");
        // Reverse index at top margin scrolls only columns [1..4] down.
        TerminalEmulatorSecurityTest.feed(emu, "\u001b[1;2H\u001bM");
        assertEquals("1    6\na2345f\nAbcdeF", emu.getScreen().getTranscriptText());

        // CSI T (SD) also respects horizontal margins.
        TerminalEmulatorSecurityTest.feed(emu, "\u001b[1T");
        assertEquals("1    6\na    f\nA2345F", emu.getScreen().getTranscriptText());

        // Scroll up inside horizontal margins clears bottom margin row with current background color.
        TerminalEmulatorSecurityTest.feed(emu, "\u001b[41m\u001b[1S");
        assertEquals(1, TextStyle.decodeBackColor(emu.getScreen().getStyleAt(2, 1)));
        assertEquals(TextStyle.COLOR_INDEX_BACKGROUND, TextStyle.decodeBackColor(emu.getScreen().getStyleAt(2, 0)));
    }

    /** 12x3 with DECLRMM on and the margins at columns 3 to 8 (1-based): the cursor can be left of, inside or right of them. */
    private static TerminalEmulator marginScreen(boolean leftRightMarginMode) {
        TerminalEmulator emu = new TerminalEmulator(new TerminalEmulatorSecurityTest.RecordingOutput(), 12, 3, 100, null);
        TerminalEmulatorSecurityTest.feed(emu, "abcdefghijkl\r\nABCDEFGHIJKL\r\n0123456789xy");
        if (leftRightMarginMode) TerminalEmulatorSecurityTest.feed(emu, "\u001b[?69h\u001b[3;8s");
        return emu;
    }

    private static String afterAt(boolean leftRightMarginMode, int column, String sequence) {
        TerminalEmulator emu = marginScreen(leftRightMarginMode);
        TerminalEmulatorSecurityTest.feed(emu, "\u001b[2;" + column + "H" + sequence);
        return emu.getScreen().getTranscriptTextWithoutJoinedLines();
    }

    private static int columnAfter(boolean leftRightMarginMode, int column, String sequence) {
        TerminalEmulator emu = marginScreen(leftRightMarginMode);
        TerminalEmulatorSecurityTest.feed(emu, "\u001b[2;" + column + "H" + sequence);
        return emu.getCursorCol();
    }

    @Test
    public void horizontalMargins_limitLineAndCharacterEditing() {
        String unchanged = "abcdefghijkl\nABCDEFGHIJKL\n0123456789xy";
        assertEquals("abcdefghijkl\nAB234567IJKL\n01      89xy", afterAt(true, 5, "\u001b[M"));
        assertEquals("abcdefghijkl\nAB      IJKL\n01CDEFGH89xy", afterAt(true, 5, "\u001b[L"));
        assertEquals("abcdefghijkl\nABCD  EFIJKL\n0123456789xy", afterAt(true, 5, "\u001b[2@"));
        assertEquals("abcdefghijkl\nABCDGH  IJKL\n0123456789xy", afterAt(true, 5, "\u001b[2P"));
        for (int outside : new int[]{1, 10}) {
            for (String sequence : new String[]{"\u001b[M", "\u001b[L", "\u001b[2@", "\u001b[2P"}) {
                assertEquals(outside + sequence, unchanged, afterAt(true, outside, sequence));
            }
        }

        // Without DECLRMM the same operations span the whole width.
        assertEquals("abcdefghijkl\n0123456789xy", afterAt(false, 5, "\u001b[M").trim());
        assertEquals("abcdefghijkl\n\nABCDEFGHIJKL", afterAt(false, 5, "\u001b[L"));
        assertEquals("abcdefghijkl\nABCD  EFGHIJ\n0123456789xy", afterAt(false, 5, "\u001b[2@"));
        assertEquals("abcdefghijkl\nABCDGHIJKL\n0123456789xy", afterAt(false, 5, "\u001b[2P"));
    }

    @Test
    public void horizontalMargins_limitCursorMovesAndPrintingThatStartInside() {
        // {start column (1-based), expected column (0-based)} for the left of, inside and right of the margins.
        String[] sequences = {"\t", "\u001b[I", "\u001b[20C", "\u001b[20D", "\r"};
        int[][] expected = {
            {7, 7, 11}, // HT
            {7, 7, 11}, // CHT
            {7, 7, 11}, // CUF
            {0, 2, 2}, // CUB
            {0, 2, 2}, // CR
        };
        int[] starts = {2, 5, 10};
        for (int i = 0; i < sequences.length; i++) {
            for (int j = 0; j < starts.length; j++) {
                assertEquals(i + "/" + starts[j], expected[i][j], columnAfter(true, starts[j], sequences[i]));
            }
        }
        assertEquals(10, columnAfter(true, 10, "\u001b[C"));

        // Printing right of the margins goes on to the edge of the screen.
        assertEquals("abcdefghijkl\nABCDEFGHIxyz\n0123456789xy", afterAt(true, 10, "xyz"));
        assertEquals(11, columnAfter(true, 10, "xyz"));
        // Inside and left of them it wraps at the right margin to the left margin.
        assertEquals("abcdefghijkl\nABCDEFtuIJKL\n01v3456789xy", afterAt(true, 7, "tuv"));
        assertEquals("abcdefghijkl\nrstuvwxyIJKL\n01z3456789xy", afterAt(true, 1, "rstuvwxyz"));

        // Without DECLRMM: whole width, and a full line wraps onto the next one.
        int[][] fullWidth = {{8, 8, 11}, {8, 8, 11}, {11, 11, 11}, {0, 0, 0}, {0, 0, 0}};
        for (int i = 0; i < sequences.length; i++) {
            for (int j = 0; j < starts.length; j++) {
                assertEquals(i + "/" + starts[j], fullWidth[i][j], columnAfter(false, starts[j], sequences[i]));
            }
        }
        TerminalEmulator emu = marginScreen(false);
        TerminalEmulatorSecurityTest.feed(emu, "\u001b[2;10Hxyz!");
        assertEquals("abcdefghijkl\nABCDEFGHIxyz!123456789xy", emu.getScreen().getTranscriptText());
        assertTrue(emu.getScreen().getLineWrap(1));
        assertEquals(1, emu.getCursorCol());
    }

    @Test
    public void terminalBuffer_getSelectedTextRespectsJoinBackLines_andRejectsNegativeCoords() {
        TerminalEmulator emu = new TerminalEmulator(
            new TerminalEmulatorSecurityTest.RecordingOutput(), 4, 3, 100, null
        );
        TerminalEmulatorSecurityTest.feed(emu, "abcdefgh");
        assertEquals("abcdefgh", emu.getScreen().getSelectedText(0, 0, 3, 1, true));
        assertEquals("abcd\nefgh", emu.getScreen().getSelectedText(0, 0, 3, 1, false));

        boolean threw = false;
        try {
            emu.getScreen().setChar(-1, 0, 'x', TextStyle.NORMAL);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        assertTrue("Expected IllegalArgumentException for negative column", threw);
    }

    @Test
    public void terminalColorsAndScheme_perceivedBrightnessAndAutoCursorContrast() {
        assertEquals(0, TerminalColors.getPerceivedBrightnessOfColor(0xFF000000));
        assertEquals(255, TerminalColors.getPerceivedBrightnessOfColor(0xFFFFFFFF));

        TerminalColorScheme scheme = new TerminalColorScheme();
        // Default AkaSSH cursor (Akane-iro) is preserved on construction.
        assertEquals(0xFFD2383F, scheme.mDefaultColors[TextStyle.COLOR_INDEX_CURSOR]);

        // Bright background without explicit cursor selects black cursor.
        Properties light = new Properties();
        light.setProperty("background", "#ffffff");
        scheme.updateWith(light);
        assertEquals(0xFF000000, scheme.mDefaultColors[TextStyle.COLOR_INDEX_CURSOR]);

        // Dark (non-zero brightness) background without explicit cursor selects white cursor.
        Properties dark = new Properties();
        dark.setProperty("background", "#101010");
        scheme.updateWith(dark);
        assertEquals(0xFFFFFFFF, scheme.mDefaultColors[TextStyle.COLOR_INDEX_CURSOR]);

        // Explicit cursor property is respected.
        Properties explicit = new Properties();
        explicit.setProperty("background", "#ffffff");
        explicit.setProperty("cursor", "#d2383f");
        scheme.updateWith(explicit);
        assertEquals(0xFFD2383F, scheme.mDefaultColors[TextStyle.COLOR_INDEX_CURSOR]);
    }

    @Test
    public void wcWidthUnicode15AndTerminalRow15CombiningCap() {
        // Unicode 15.0.0 wide character (U+1F7F0 Heavy Equals Sign) & combining count helper.
        assertEquals(2, WcWidth.width(0x1F7F0));
        assertEquals(2, WcWidth.zeroWidthCharsCount("a\u0301\u0302".toCharArray(), 0, 3));
        // Lone trailing high surrogate must not throw.
        assertEquals(0, WcWidth.zeroWidthCharsCount(new char[]{'a', '\uD83D'}, 0, 2));

        TerminalRow row = new TerminalRow(4, TextStyle.NORMAL);
        row.setChar(0, 'a', TextStyle.NORMAL);
        for (int i = 0; i < 25; i++) {
            row.setChar(0, 0x0301, TextStyle.NORMAL);
        }
        // Base 'a' + 15 combining marks + 3 trailing spaces = 19 chars.
        assertEquals(19, row.getSpaceUsed());
    }

    @Test
    public void logger_handlesNullClientWithoutThrowing() {
        Logger.logError(null, "Test", "error");
        Logger.logWarn(null, "Test", "warn");
        Logger.logInfo(null, "Test", "info");
        Logger.logDebug(null, "Test", "debug");
        Logger.logVerbose(null, "Test", "verbose");
        Logger.logStackTraceWithMessage(null, "Test", "msg", new RuntimeException("boom"));
    }
}
