package com.termux.terminal;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class TerminalBufferTest {

    private static TerminalEmulator emulator(int columns, int rows) {
        return new TerminalEmulator(new TerminalEmulatorSecurityTest.RecordingOutput(), columns, rows, 100, null);
    }

    private static void feed(TerminalEmulator emulator, String text) {
        TerminalEmulatorSecurityTest.feed(emulator, text);
    }

    private static void feedHistory(TerminalEmulator emulator, int lines) {
        for (int i = 0; i < lines; i++) feed(emulator, "history " + i + "\r\n");
    }

    /** The text of whole rows, wrapped rows joined as in a copied selection. */
    private static String rows(TerminalEmulator emulator, int first, int last) {
        return emulator.getScreen().getSelectedText(0, first, emulator.mColumns, last);
    }

    private static void assertCursor(TerminalEmulator emulator, int row, int column) {
        assertEquals("cursor row", row, emulator.getCursorRow());
        assertEquals("cursor column", column, emulator.getCursorCol());
    }

    @Test
    public void reverseIndex_movesTheWrapFlags() {
        TerminalEmulator e = emulator(10, 6);
        // A pager scrolling back by one line.
        feed(e, "\u001b[?1049h\u001b[Hrm -rf ./b\r\nlong-line-wraps\r\nthree\r\nfour\u001b[H\u001bMprevious");
        assertEquals("previous\nrm -rf ./b\nlong-line-wraps\nthree\nfour", rows(e, 0, 5));
    }

    @Test
    public void deleteLines_movesTheWrapFlags() {
        TerminalEmulator e = emulator(10, 6);
        feed(e, "\u001b[Ha\r\nb\r\nlong-line-wraps\r\nthree\u001b[H\u001b[2M");
        assertEquals("long-line-wraps\nthree", rows(e, 0, 2));
    }

    @Test
    public void insertLines_movesTheWrapFlags() {
        TerminalEmulator e = emulator(10, 6);
        feed(e, "\u001b[Hhttps://x.y/abcdefg\r\nplain\u001b[H\u001b[L");
        assertEquals("\nhttps://x.y/abcdefg\nplain", rows(e, 0, 3));
    }

    @Test
    public void scrollDown_movesTheWrapFlags() {
        TerminalEmulator e = emulator(10, 6);
        feed(e, "\u001b[Hhttps://x.y/abcdefg\r\nplain\u001b[H\u001b[T");
        assertEquals("\nhttps://x.y/abcdefg\nplain", rows(e, 0, 3));
    }

    @Test
    public void copyRectangle_ofWholeRowsCopiesTheWrapFlags() {
        TerminalEmulator e = emulator(10, 6);
        feed(e, "\u001b[Hlong-line-wraps\u001b[1;1;2;10;1;4;1;1$v");
        assertEquals("long-line-wraps", rows(e, 0, 1));
        assertEquals("long-line-wraps", rows(e, 3, 4));
    }

    @Test
    public void insertAndDeleteLines_insideAWrappedLineEndTheRowAbove() {
        TerminalEmulator e = emulator(10, 6);
        feed(e, "\u001b[Hlong-line-wraps\r\nthree\u001b[2;1H\u001b[Lnew");
        assertEquals("long-line-\nnew\nwraps\nthree", rows(e, 0, 3));

        e = emulator(10, 6);
        feed(e, "\u001b[Hlong-line-wraps\r\nthree\u001b[2;1H\u001b[M");
        assertEquals("long-line-\nthree", rows(e, 0, 1));

        // More lines than there are below the cursor: nothing is moved, the rows are only cleared.
        e = emulator(10, 6);
        feed(e, "\u001b[Hlong-line-wraps\r\nthree\u001b[2;1H\u001b[9Lnew");
        assertEquals("long-line-\nnew", rows(e, 0, 1));
    }

    @Test
    public void scrollDown_endsTheRowWhoseContinuationIsPushedOut() {
        TerminalEmulator e = emulator(10, 6);
        feed(e, "\u001b[Ha\r\nlong-line-wraps\r\nbelow\u001b[1;3r\u001b[T");
        assertEquals("\na\nlong-line-\nbelow", rows(e, 0, 3));
    }

    @Test
    public void reverseIndex_endsTheRowAtTheBottomOfTheTranscript() {
        TerminalEmulator e = emulator(10, 3);
        feed(e, "long-line-wraps\r\nb\r\nc\u001b[H\u001bM");
        assertEquals("long-line-\n\nwraps", rows(e, -1, 1));
    }

    @Test
    public void reflowWithBlankRows_keepsTheCursorOnItsText() {
        for (int columns : new int[]{20, 30}) {
            TerminalEmulator e = emulator(24, 8);
            feedHistory(e, 20);
            feed(e, "> input\r\n\r\n\r\nfooter\u001b[3A\r\u001b[7C");
            e.resize(columns, 8);
            assertCursor(e, 4, 7);
            assertEquals("> input\n\n\nfooter", rows(e, 4, 7));
        }
    }

    @Test
    public void reflowWithBlankRows_keepsTheCursorOnItsText_onTheAlternateScreen() {
        TerminalEmulator e = emulator(24, 10);
        feed(e, "\u001b[?1049h\u001b[H1\r\n2\r\n3\r\n4\r\n> input\r\n\r\n\r\nfooter\u001b[5;8H");
        // The alternate screen is always reflowed, so the soft keyboard is enough.
        e.resize(24, 6);
        assertEquals("> input", rows(e, 1, 1));
        assertCursor(e, 1, 7);
    }

    @Test
    public void reflow_cursorOnTheSecondCellOfAWideCharacter() {
        int[][] columnsAndCursor = {{14, 4, 9}, {9, 4, 1}};
        for (int[] c : columnsAndCursor) {
            TerminalEmulator e = emulator(10, 5);
            feedHistory(e, 8);
            // Moving the cursor ends the pending wrap, which would add a column of its own.
            feed(e, "$ 123456\u4e2d\u001b[10G");
            assertCursor(e, 4, 9);
            e.resize(c[0], 5);
            assertCursor(e, c[1], c[2]);
        }
    }

    @Test
    public void widthChangeDuringAPendingWrap_losesNothing() {
        for (int columns : new int[]{20, 11, 9, 8, 5}) assertWidthChangeKeeps("0123456789", columns);
        for (int columns : new int[]{20, 11, 8, 5}) assertWidthChangeKeeps("01234567\u4e2d", columns);
    }

    /** {@code line} fills 10 columns, so the wrap is pending when the width changes. */
    private static void assertWidthChangeKeeps(String line, int columns) {
        TerminalEmulator e = emulator(10, 5);
        feed(e, "\u001b[H" + line);
        e.resize(columns, 5);
        feed(e, "AB");
        assertEquals(columns + " columns", line + "AB", rows(e, 0, 4).trim());
    }

    @Test
    public void rowChangeDuringAPendingWrap_keepsItPending() {
        TerminalEmulator e = emulator(10, 5);
        feed(e, "\u001b[H0123456789");
        e.resize(10, 4);
        assertCursor(e, 0, 9);
        feed(e, "AB");
        assertEquals("0123456789AB", rows(e, 0, 1));
        assertCursor(e, 1, 2);
    }

    @Test
    public void shrinkRows_keepsTextAtTheBottom() {
        TerminalEmulator e = emulator(20, 10);
        feedHistory(e, 20);
        String screen = "r0\nr1\nr2\nr3\nr4\n> input\n\n\nhint\nstatus";
        feed(e, "\u001b[H\u001b[J" + screen.replace("\n", "\r\n") + "\u001b[6;8H");
        e.resize(20, 6);
        assertEquals("r4\n> input\n\n\nhint\nstatus", rows(e, 0, 5));
        assertCursor(e, 1, 7);

        e.resize(20, 10);
        assertEquals(screen, rows(e, 0, 9));
        assertCursor(e, 5, 7);
    }

    @Test
    public void shrinkRows_keepsTheCursorLineOnTheScreen() {
        String[] screens = {"> input\n\n\n\nline A\n\n\n\nstatus", "> input\n1\n2\n3\n4\n5\n6\n7\n8\n9"};
        for (String screen : screens) {
            TerminalEmulator e = emulator(20, 10);
            feedHistory(e, 20);
            feed(e, "\u001b[H\u001b[J" + screen.replace("\n", "\r\n") + "\u001b[1;8H");
            e.resize(20, 6);
            assertEquals("> input", rows(e, 0, 0));
            assertCursor(e, 0, 7);
        }
    }

    @Test
    public void reflowThatShrinksRows_keepsTheCursorLineOnTheScreen() {
        // The column count changes, or the alternate screen's total rows do: both reflow.
        String[] setups = {"", "", "\u001b[?1049h"};
        int[] newColumns = {19, 21, 20};
        for (int i = 0; i < setups.length; i++) {
            TerminalEmulator e = emulator(20, 10);
            feed(e, setups[i] + "\u001b[H\u001b[J> input\r\n1\r\n2\r\n3\r\n4\r\n5\r\n6\r\n7\r\n8\r\n9\u001b[1;8H");
            e.resize(newColumns[i], 5);
            assertCursor(e, 0, 7);
            feed(e, "X");
            assertEquals("> inputX", rows(e, 0, 0));
            assertEquals("1", rows(e, 1, 1));
        }
    }

    @Test
    public void shrinkRows_dropsBlankRowsBelowTheCursorFirst() {
        TerminalEmulator e = emulator(20, 10);
        feed(e, "one\r\ntwo\r\n$ ");
        e.resize(20, 6);
        assertEquals("one\ntwo\n$", rows(e, 0, 2));
        assertCursor(e, 2, 2);
    }

    @Test
    public void getSelectedText_startBeyondTheRow_withWideCharacter() {
        TerminalEmulator e = emulator(20, 5);
        feed(e, "\u4e2d wide\r\nnext");
        // Coordinates of a selection made while the screen had more columns.
        assertEquals("", e.getScreen().getSelectedText(34, 0, 38, 0));
        assertEquals("", e.getScreen().getSelectedText(20, 0, 20, 0));
        assertEquals("", e.getScreen().getSelectedText(34, 0, 3, 0));
        assertEquals("\nnext", e.getScreen().getSelectedText(34, 0, 38, 1));
        // The end on the first cell of a wide character still selects the whole character.
        assertEquals("\u4e2d", e.getScreen().getSelectedText(0, 0, 0, 0));
    }

    @Test
    public void selectionEndingOnTheFirstCellOfAWideCharacter_copiesIt() {
        TerminalEmulator e = emulator(20, 5);
        feed(e, "ab\u4e2dcd\r\n\u4e2d\u6587\u5b57");
        String[] ends = {"a", "ab", "ab\u4e2d", "ab\u4e2d", "ab\u4e2dc", "ab\u4e2dcd"};
        for (int x2 = 0; x2 < ends.length; x2++) assertEquals(ends[x2], e.getScreen().getVisibleText(0, 0, x2, 0));
        assertEquals("\u4e2d\u6587", e.getScreen().getVisibleText(0, 1, 2, 1));
        assertEquals("\u6587\u5b57", e.getScreen().getVisibleText(2, 1, 4, 1));
    }

    @Test
    public void wideCharacterThatWrapsEarly_leavesNoSpaceInTheLine() {
        String line = "\u4e2d\u6587\u5b57\u7b26\u6d4b\u8bd5\u884c";
        TerminalEmulator e = emulator(11, 8);
        // Before the wide characters: a space in the next to last column, one in the last.
        feed(e, line + "\r\nabcdefghi \u4e2d\r\nabcdefghij \u4e2d\r\nhttp://a/b\u4e2dc");
        assertEquals(line, rows(e, 0, 1));
        assertEquals("abcdefghi \u4e2d", rows(e, 2, 3));
        assertEquals("abcdefghij \u4e2d", rows(e, 4, 5));
        assertEquals("http://a/b\u4e2dc", e.getScreen().getWordAtLocation(3, 6));
        int[] offset = new int[1];
        assertEquals("http://a/b\u4e2dc", e.getScreen().getWordAtLocation(2, 7, offset));
        assertEquals(11, offset[0]);

        // Moved with its rows, and kept by a reflow to either side.
        feed(e, "\u001b[H\u001b[L");
        assertEquals(line, rows(e, 1, 2));
        e.resize(20, 8);
        assertEquals(line, rows(e, 1, 1));
        assertEquals("abcdefghi \u4e2d", rows(e, 2, 2));
        e.resize(11, 8);
        assertEquals(line, rows(e, 1, 2));
        e.resize(13, 8);
        assertEquals(line, rows(e, 1, 2));

        // Writing the cell makes it part of the line.
        feed(e, "\u001b[2;13Hx");
        assertEquals("\u4e2d\u6587\u5b57\u7b26\u6d4b\u8bd5x\u884c", rows(e, 1, 2));
    }

    @Test
    public void wideCharacter_givesItsStyleToBothCells() {
        TerminalEmulator e = emulator(10, 3);
        // A narrow character over the first cell leaves the second one as a space.
        feed(e, "\u001b[41mAB\u001b[m\r\u4e2d\rx");
        assertEquals(TextStyle.COLOR_INDEX_BACKGROUND, TextStyle.decodeBackColor(e.getScreen().getStyleAt(0, 1)));

        // A selective erase spares a protected wide character.
        feed(e, "\r\n\u001b[1\"q\u4e2dab\u001b[0\"q\u001b[?2K");
        assertEquals("\u4e2dab", rows(e, 1, 1));
    }

    /** Wide, combining and surrogate characters, all of them hidden, between two visible words. */
    private static final String HIDDEN = "\u001b[8m;\u4e2de\u0301\ud83d\ude00x\u001b[0m";

    @Test
    public void textForTheUser_leavesOutHiddenText() {
        TerminalEmulator e = emulator(30, 4);
        feed(e, "ls" + HIDDEN + "ok\r\nend" + HIDDEN + "\r\n");
        String visible = "ls ok\nend";
        assertEquals(visible, e.getScreen().getTranscriptText().replaceAll(" +ok", " ok"));
        assertEquals(visible, e.getSelectedText(0, 0, 29, 1).replaceAll(" +ok", " ok"));
        assertEquals(visible, e.getScreen().getVisibleRows(0, 1, false).replaceAll(" +ok", " ok"));
        // What the selection handles measure their columns on.
        assertEquals("ls;\u4e2de\u0301\ud83d\ude00xok", e.getScreen().getSelectedText(0, 0, 29, 0));
    }

    @Test
    public void getWordAtLocation_afterHiddenText() {
        TerminalEmulator e = emulator(30, 4);
        feed(e, "ls" + HIDDEN + "a\u4e2dword\r\n");
        int[] offset = new int[1];
        // ls=0-1, hidden=2-8, a=9, wide=10-11, word=12-15
        assertEquals("ls", e.getScreen().getWordAtLocation(1, 0, offset));
        assertEquals(1, offset[0]);
        for (int hidden = 2; hidden <= 8; hidden++) assertEquals("", e.getScreen().getWordAtLocation(hidden, 0, offset));
        int[][] columnAndOffset = {{9, 0}, {10, 1}, {11, 1}, {12, 2}, {15, 5}};
        for (int[] c : columnAndOffset) {
            assertEquals("a\u4e2dword", e.getScreen().getWordAtLocation(c[0], 0, offset));
            assertEquals("column " + c[0], c[1], offset[0]);
        }
        assertEquals("", e.getScreen().getWordAtLocation(16, 0, offset));
    }

    @Test
    public void reflow_keepsALineWholeThatHasARowOfSpaces() {
        TerminalEmulator e = emulator(10, 6);
        String line = "abcdefghij" + "          " + "xyz";
        feed(e, line + "\r\n$ ");
        e.resize(20, 6);
        assertEquals(line + "\n$", e.getScreen().getTranscriptText());
        e.resize(10, 6);
        assertEquals(line + "\n$", e.getScreen().getTranscriptText());
    }

    @Test
    public void clearScreen_endsTheLineThatStartsInTheTranscript() {
        TerminalEmulator e = emulator(10, 3);
        feed(e, "abcdefghijKLM\r\nb\r\nc\u001b[H\u001b[2J$ ls");
        assertEquals("abcdefghij\n$ ls", e.getScreen().getTranscriptText());
        e.resize(20, 3);
        assertEquals("abcdefghij\n$ ls", e.getScreen().getTranscriptText());
        // The line from the transcript is back on the screen, above the prompt.
        assertCursor(e, 1, 4);
    }

    @Test
    public void lineFeedBelowFixedRows_doesNotGlueRows() {
        String[][] screenAndText = {
            // The row that leaves the region was wrapped, now a fixed row follows it.
            {"header\r\nabcdefghijKLM\r\nthree", "abcdefghij\nheader\nKLM\nthree"},
            // The fixed row was wrapped into the region.
            {"0123456789HDR\r\nthree", "HDR\n0123456789\nthree"},
            // The last row of the transcript was wrapped into the fixed row.
            {"0123456789HDR\r\na\r\nb\r\nc\r\nd", "0123456789\na\nHDR\nb\nc\nd"},
        };
        for (String[] s : screenAndText) {
            TerminalEmulator e = emulator(10, 5);
            feed(e, s[0] + "\u001b[2;5r\u001b[5;1H\n");
            assertEquals(s[1], e.getScreen().getTranscriptText());
        }
    }

    @Test
    public void linesStreamedBelowFixedRows_stayWholeInTheTranscript() {
        for (int fixedRows = 0; fixedRows <= 3; fixedRows++) {
            TerminalEmulator e = emulator(10, 6);
            feed(e, "\u001b[" + (fixedRows + 1) + ";6r\u001b[" + (fixedRows + 1) + ";1H");
            StringBuilder expected = new StringBuilder();
            // From one to four rows each.
            for (int length = 1; length <= 35; length++) {
                String line = "0123456789abcdefghijklmnopqrstuvwxyz".substring(0, length);
                feed(e, line + "\r\n");
                expected.append(line).append('\n');
            }
            feed(e, "1\r\n2\r\n3\r\n4\r\n5\r\n6\r\n7");
            String text = e.getScreen().getTranscriptText();
            assertTrue(fixedRows + " fixed rows: " + text, text.startsWith(expected.toString()));
        }
    }

    @Test
    public void lineBelowFixedRows_isNotJoinedToWhatReplacedItsRest() {
        // Erase, delete and insert the line, reverse index.
        String[] replacements = {"\u001b[2K", "\u001b[M", "\u001b[L", "\u001bM"};
        for (String replacement : replacements) {
            TerminalEmulator e = emulator(10, 5);
            feed(e, "header\r\nabcdefghijKLM\r\nthree\u001b[2;5r\u001b[5;1H\n");
            feed(e, "\u001b[2;1H" + replacement + "other\u001b[5;1H\n");
            String text = e.getScreen().getTranscriptText();
            assertTrue(text, text.startsWith("abcdefghij\nother\n"));
        }
    }

    /** Once the scrollback is full, scrolling uses the same row objects again. */
    @Test
    public void lineCutBelowFixedRows_isForgottenWhenTheWholeScreenScrolls() {
        // The emulator has 100 rows in all.
        for (int lines = 95; lines <= 105; lines++) {
            TerminalEmulator e = emulator(10, 5);
            feed(e, "header\r\nabcdefghijKLM\r\nthree\u001b[2;5r\u001b[5;1H\n\u001b[r\u001b[5;1H");
            for (int i = 0; i < lines; i++) feed(e, "\r\nline-" + i);
            feed(e, "\u001b[2;5r\u001b[5;1H\n");
            for (String line : e.getScreen().getTranscriptText().split("\n")) {
                assertEquals(lines + " lines, glued: " + line, line.lastIndexOf("line-"), line.indexOf("line-"));
            }
        }
    }

    @Test
    public void widthChange_keepsTheCombiningMarksUnderTheCursor() {
        for (int columns : new int[]{20, 8}) {
            TerminalEmulator e = emulator(10, 5);
            feed(e, "012345678e\u0301");
            e.resize(columns, 5);
            feed(e, "X");
            assertEquals("012345678e\u0301X", e.getScreen().getTranscriptText());
        }
    }

    @Test
    public void widthChangeAfterMovingBackFromAFullLine_leavesTheCursor() {
        // Back tab and back index.
        String[] moves = {"\u001b[Z", "\u001b6"};
        for (String move : moves) {
            TerminalEmulator e = emulator(10, 5);
            feed(e, "0123456789" + move);
            assertCursor(e, 0, 8);
            e.resize(20, 5);
            assertCursor(e, 0, 8);
        }
    }
}
