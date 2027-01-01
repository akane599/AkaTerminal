package com.termux.terminal;

import java.util.Arrays;

/**
 * A row in a terminal, composed of a fixed number of cells.
 * <p>
 * The text in the row is stored in a char[] array, {@link #mText}, for quick access during rendering.
 */
public final class TerminalRow {

    private static final float SPARE_CAPACITY_FACTOR = 1.5f;
    /**
     * Max combining characters that can exist in a column, separate from the base character
     * itself (termux-app v0.118.3 / #3839). Any additional combining characters are ignored.
     */
    private static final int MAX_COMBINING_CHARACTERS_PER_COLUMN = 15;
    /** Maximum UTF-16 code units stored in a single cell (base char plus combining marks). */
    private static final int MAX_CHARS_PER_CELL = 32;

    /** The number of columns in this terminal row. */
    private final int mColumns;
    /** The text filling this terminal row. */
    public char[] mText;
    /** The number of java char:s used in {@link #mText}. */
    private int mSpaceUsed;
    /** If this row has been line wrapped due to text output at the end of line. */
    boolean mLineWrap;
    /**
     * With {@link #mLineWrap}: the last cell holds one space only because the wide character after it did not fit
     * there, so it is no part of the line's text.
     */
    boolean mLineWrapPadding;
    /** The style bits of each cell in the row. See {@link TextStyle}. */
    final long[] mStyle;
    /** If this row might contain chars with width != 1, used for deactivating fast path */
    boolean mHasNonOneWidthOrSurrogateChars;
    /**
     * Column-to-{@link #mText} start index map, lazily allocated and maintained whenever
     * {@link #mHasNonOneWidthOrSurrogateChars} is true. For a wide (width-2) character starting
     * at column {@code c}, {@code mColumnStart[c] == mColumnStart[c + 1]}.
     */
    private int[] mColumnStart;

    /** Construct a blank row (containing only whitespace, ' ') with a specified style. */
    public TerminalRow(int columns, long style) {
        mColumns = columns;
        mText = new char[(int) (SPARE_CAPACITY_FACTOR * columns)];
        mStyle = new long[columns];
        clear(style);
    }

    private void enableSlowPath() {
        if (mColumnStart == null) {
            mColumnStart = new int[mColumns];
        }
        for (int i = 0; i < mColumns; i++) {
            mColumnStart[i] = i;
        }
        mHasNonOneWidthOrSurrogateChars = true;
    }

    private void ensureCapacityAndShift(int fromIndex, int delta) {
        if (delta == 0) return;
        int tailLen = mSpaceUsed - fromIndex;
        int newSpaceUsed = mSpaceUsed + delta;
        if (delta > 0 && newSpaceUsed > mText.length) {
            char[] newText = new char[Math.max(mText.length * 2, newSpaceUsed)];
            System.arraycopy(mText, 0, newText, 0, fromIndex);
            if (tailLen > 0) {
                System.arraycopy(mText, fromIndex, newText, fromIndex + delta, tailLen);
            }
            mText = newText;
        } else if (tailLen > 0) {
            System.arraycopy(mText, fromIndex, mText, fromIndex + delta, tailLen);
        }
        mSpaceUsed = newSpaceUsed;
    }

    private void shiftColumnStarts(int fromColumn, int delta) {
        if (delta == 0) return;
        final int[] colStarts = mColumnStart;
        for (int i = fromColumn; i < mColumns; i++) {
            colStarts[i] += delta;
        }
    }

    /** NOTE: The sourceX2 is exclusive. */
    public void copyInterval(TerminalRow line, int sourceX1, int sourceX2, int destinationX) {
        final int width = sourceX2 - sourceX1;
        if (width <= 0) return;
        if (destinationX + width == mColumns) mLineWrapPadding = false;

        if (!mHasNonOneWidthOrSurrogateChars && !line.mHasNonOneWidthOrSurrogateChars) {
            if (this == line && sourceX1 == destinationX) return;
            System.arraycopy(line.mText, sourceX1, mText, destinationX, width);
            System.arraycopy(line.mStyle, sourceX1, mStyle, destinationX, width);
            return;
        }

        final boolean leadingSpace = (sourceX1 > 0 && line.wideDisplayCharacterStartingAt(sourceX1 - 1));
        final boolean trailingSpace = (sourceX2 < mColumns && line.wideDisplayCharacterStartingAt(sourceX2 - 1));

        if (this == line && sourceX1 == destinationX && !leadingSpace && !trailingSpace) {
            return;
        }

        final int srcStartCol = leadingSpace ? sourceX1 + 1 : sourceX1;
        final int srcEndCol = trailingSpace ? sourceX2 - 1 : sourceX2;
        final int srcCharStart = line.findStartOfColumn(srcStartCol);
        final int srcCharEnd = line.findStartOfColumn(srcEndCol);
        final int srcCharLen = srcCharEnd - srcCharStart;
        final int leadingOffset = leadingSpace ? 1 : 0;
        final int insertCharLen = leadingOffset + srcCharLen + (trailingSpace ? 1 : 0);

        char[] copiedChars = null;
        long[] copiedStyles = null;
        int[] copiedRelColStarts = null;
        if (this == line) {
            copiedChars = new char[insertCharLen];
            if (leadingSpace) copiedChars[0] = ' ';
            if (srcCharLen > 0) System.arraycopy(line.mText, srcCharStart, copiedChars, leadingOffset, srcCharLen);
            if (trailingSpace) copiedChars[leadingOffset + srcCharLen] = ' ';
            copiedStyles = Arrays.copyOfRange(line.mStyle, sourceX1, sourceX2);
            copiedRelColStarts = new int[width];
            if (leadingSpace) copiedRelColStarts[0] = 0;
            final int[] lineColStarts = line.mColumnStart;
            for (int c = srcStartCol; c < srcEndCol; c++) {
                copiedRelColStarts[c - sourceX1] = leadingOffset + (lineColStarts[c] - srcCharStart);
            }
            if (trailingSpace) copiedRelColStarts[width - 1] = leadingOffset + srcCharLen;
        }

        if (!mHasNonOneWidthOrSurrogateChars) {
            enableSlowPath();
        }

        final int destX1 = destinationX;
        final int destX2 = destinationX + width;
        if (destX1 > 0 && wideDisplayCharacterStartingAt(destX1 - 1)) {
            long boundaryStyle = (this == line) ? copiedStyles[0] : line.mStyle[sourceX1];
            setChar(destX1 - 1, ' ', boundaryStyle);
        }
        if (destX2 < mColumns && wideDisplayCharacterStartingAt(destX2 - 1)) {
            setChar(destX2 - 1, ' ', mStyle[destX2 - 1]);
        }

        final int destCharStart = mColumnStart[destX1];
        final int destCharEnd = (destX2 < mColumns) ? mColumnStart[destX2] : mSpaceUsed;
        final int delta = insertCharLen - (destCharEnd - destCharStart);
        ensureCapacityAndShift(destCharEnd, delta);

        if (this == line) {
            System.arraycopy(copiedChars, 0, mText, destCharStart, insertCharLen);
            System.arraycopy(copiedStyles, 0, mStyle, destX1, width);
            for (int k = 0; k < width; k++) {
                mColumnStart[destX1 + k] = destCharStart + copiedRelColStarts[k];
            }
        } else {
            int pos = destCharStart;
            if (leadingSpace) mText[pos++] = ' ';
            if (srcCharLen > 0) {
                System.arraycopy(line.mText, srcCharStart, mText, pos, srcCharLen);
                pos += srcCharLen;
            }
            if (trailingSpace) mText[pos] = ' ';
            System.arraycopy(line.mStyle, sourceX1, mStyle, destX1, width);

            if (leadingSpace) mColumnStart[destX1] = destCharStart;
            final int baseOffset = destCharStart + leadingOffset - srcCharStart;
            if (line.mHasNonOneWidthOrSurrogateChars) {
                final int[] lineColStarts = line.mColumnStart;
                for (int c = srcStartCol; c < srcEndCol; c++) {
                    mColumnStart[destX1 + (c - sourceX1)] = baseOffset + lineColStarts[c];
                }
            } else {
                for (int c = srcStartCol; c < srcEndCol; c++) {
                    mColumnStart[destX1 + (c - sourceX1)] = baseOffset + c;
                }
            }
            if (trailingSpace) mColumnStart[destX2 - 1] = destCharStart + leadingOffset + srcCharLen;
        }

        shiftColumnStarts(destX2, delta);
    }

    public int getSpaceUsed() {
        return mSpaceUsed;
    }

    /** Note that the column may end of second half of wide character. */
    public int findStartOfColumn(int column) {
        if (column == mColumns) return mSpaceUsed;
        if (!mHasNonOneWidthOrSurrogateChars) return column;
        return mColumnStart[column];
    }

    private boolean wideDisplayCharacterStartingAt(int column) {
        if (!mHasNonOneWidthOrSurrogateChars) return false;
        return column >= 0 && column + 1 < mColumns && mColumnStart[column] == mColumnStart[column + 1];
    }

    public void clear(long style) {
        Arrays.fill(mText, ' ');
        Arrays.fill(mStyle, style);
        mSpaceUsed = mColumns;
        mHasNonOneWidthOrSurrogateChars = false;
        mLineWrap = false;
        mLineWrapPadding = false;
    }

    // https://github.com/steven676/Android-Terminal-Emulator/commit/9a47042620bec87617f0b4f5d50568535668fe26
    public void setChar(int columnToSet, int codePoint, long style) {
        if (columnToSet < 0 || columnToSet >= mStyle.length)
            throw new IllegalArgumentException("TerminalRow.setChar(): columnToSet=" + columnToSet + ", codePoint=" + codePoint + ", style=" + style);

        final int newCodePointDisplayWidth = WcWidth.width(codePoint);
        if (newCodePointDisplayWidth == 2 && columnToSet == mColumns - 1) {
            throw new IllegalArgumentException("Cannot put wide character in last column");
        }

        mStyle[columnToSet] = style;
        if (newCodePointDisplayWidth == 2) mStyle[columnToSet + 1] = style;
        if (columnToSet >= mColumns - Math.max(1, newCodePointDisplayWidth)) mLineWrapPadding = false;

        // Fast path when we don't have any chars with width != 1
        if (!mHasNonOneWidthOrSurrogateChars) {
            if (codePoint >= Character.MIN_SUPPLEMENTARY_CODE_POINT || newCodePointDisplayWidth != 1) {
                enableSlowPath();
            } else {
                mText[columnToSet] = (char) codePoint;
                return;
            }
        }

        final boolean newIsCombining = newCodePointDisplayWidth <= 0;
        final boolean wasExtraColForWideChar = (columnToSet > 0) && wideDisplayCharacterStartingAt(columnToSet - 1);

        if (newIsCombining) {
            // When standing at second half of wide character and inserting combining:
            if (wasExtraColForWideChar) columnToSet--;
        } else {
            // Check if we are overwriting the second half of a wide character starting at the previous column:
            if (wasExtraColForWideChar) setChar(columnToSet - 1, ' ', style);
            // Check if we are overwriting the first half of a wide character starting at the next column:
            boolean overwritingWideCharInNextColumn = newCodePointDisplayWidth == 2 && wideDisplayCharacterStartingAt(columnToSet + 1);
            if (overwritingWideCharInNextColumn) setChar(columnToSet + 1, ' ', style);
        }

        final int oldCodePointDisplayWidth = wideDisplayCharacterStartingAt(columnToSet) ? 2 : 1;
        final int oldStartOfColumnIndex = mColumnStart[columnToSet];
        final int charCount = Character.charCount(codePoint);

        if (newIsCombining) {
            final int oldNextCol = columnToSet + oldCodePointDisplayWidth;
            final int oldEndOfColumnIndex = (oldNextCol < mColumns) ? mColumnStart[oldNextCol] : mSpaceUsed;
            final int oldCharactersUsedForColumn = oldEndOfColumnIndex - oldStartOfColumnIndex;
            // If MAX_COMBINING_CHARACTERS_PER_COLUMN already exist in column, ignore additional combining characters.
            int combiningCharsCount = WcWidth.zeroWidthCharsCount(mText, oldStartOfColumnIndex, oldEndOfColumnIndex);
            if (combiningCharsCount >= MAX_COMBINING_CHARACTERS_PER_COLUMN) return;
            if (oldCharactersUsedForColumn + charCount > MAX_CHARS_PER_CELL) return;

            ensureCapacityAndShift(oldEndOfColumnIndex, charCount);
            //noinspection ResultOfMethodCallIgnored
            Character.toChars(codePoint, mText, oldEndOfColumnIndex);
            shiftColumnStarts(oldNextCol, charCount);
            return;
        }

        final int spanCols = Math.max(oldCodePointDisplayWidth, newCodePointDisplayWidth);
        final int spanNextCol = columnToSet + spanCols;
        final int oldSpanEnd = (spanNextCol < mColumns) ? mColumnStart[spanNextCol] : mSpaceUsed;
        final boolean appendTrailingSpace = (oldCodePointDisplayWidth == 2 && newCodePointDisplayWidth == 1);
        final int newSpanLen = charCount + (appendTrailingSpace ? 1 : 0);
        final int delta = newSpanLen - (oldSpanEnd - oldStartOfColumnIndex);

        ensureCapacityAndShift(oldSpanEnd, delta);
        //noinspection ResultOfMethodCallIgnored
        Character.toChars(codePoint, mText, oldStartOfColumnIndex);
        if (appendTrailingSpace) {
            mText[oldStartOfColumnIndex + charCount] = ' ';
            mColumnStart[columnToSet + 1] = oldStartOfColumnIndex + charCount;
        } else if (newCodePointDisplayWidth == 2) {
            mColumnStart[columnToSet + 1] = oldStartOfColumnIndex;
        }
        shiftColumnStarts(spanNextCol, delta);
    }

    /** If the row wraps and its last cell is padding, see {@link #mLineWrapPadding}. */
    boolean endsInWrapPadding() {
        return mLineWrap && mLineWrapPadding;
    }

    boolean isBlank() {
        for (int charIndex = 0, charLen = getSpaceUsed(); charIndex < charLen; charIndex++)
            if (mText[charIndex] != ' ') return false;
        return true;
    }

    public final long getStyle(int column) {
        return mStyle[column];
    }

}
