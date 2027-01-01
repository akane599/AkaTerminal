package com.termux.terminal;

import java.util.Arrays;

/**
 * A circular buffer of {@link TerminalRow}:s which keeps notes about what is visible on a logical screen and the scroll
 * history.
 * <p>
 * See {@link #externalToInternalRow(int)} for how to map from logical screen rows to array indices.
 */
public final class TerminalBuffer {

    TerminalRow[] mLines;
    /** The length of {@link #mLines}. */
    int mTotalRows;
    /** The number of rows and columns visible on the screen. */
    int mScreenRows, mColumns;
    /** The number of rows kept in history. */
    private int mActiveTranscriptRows = 0;
    /** The index in the circular buffer where the visible screen starts. */
    private int mScreenFirstRow = 0;
    /** A wrapped row that went to the transcript from below fixed rows, and the row on the screen with its rest. */
    private TerminalRow mCutRow, mCutRowRest;

    /**
     * Create a transcript screen.
     *
     * @param columns    the width of the screen in characters.
     * @param totalRows  the height of the entire text area, in rows of text.
     * @param screenRows the height of just the screen, not including the transcript that holds lines that have scrolled off
     *                   the top of the screen.
     */
    public TerminalBuffer(int columns, int totalRows, int screenRows) {
        mColumns = columns;
        mTotalRows = totalRows;
        mScreenRows = screenRows;
        mLines = new TerminalRow[totalRows];

        blockSet(0, 0, columns, screenRows, ' ', TextStyle.NORMAL);
    }

    public String getTranscriptText() {
        return getVisibleRows(-getActiveTranscriptRows(), mScreenRows, false).trim();
    }

    public String getTranscriptTextWithoutJoinedLines() {
        return getSelectedText(0, -getActiveTranscriptRows(), mColumns, mScreenRows, false).trim();
    }

    public String getTranscriptTextWithFullLinesJoined() {
        return getVisibleRows(-getActiveTranscriptRows(), mScreenRows, true).trim();
    }

    /**
     * AkaTerminal: the text of a selection for the user: what is copied, shared or read aloud. The characters of
     * hidden cells (SGR 8), which the renderer doesn't draw, are spaces in it.
     */
    public String getVisibleText(int selX1, int selY1, int selX2, int selY2) {
        return getText(selX1, selY1, selX2, selY2, true, false, true);
    }

    /**
     * AkaTerminal: as {@link #getVisibleText}, for whole rows. Soft-wrapped rows are always joined.
     *
     * @param joinFullLines also joins rows that merely reach the right edge: a guess that finds URLs which the program
     *                      broke itself, but that glues boxes, tables and commands together in copied text.
     */
    public String getVisibleRows(int firstRow, int lastRow, boolean joinFullLines) {
        return getText(0, firstRow, mColumns, lastRow, true, joinFullLines, true);
    }

    /** Also has the text of hidden cells, so that its columns can be counted. Not for the user's eyes or clipboard. */
    public String getSelectedText(int selX1, int selY1, int selX2, int selY2) {
        return getSelectedText(selX1, selY1, selX2, selY2, true);
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2, boolean joinBackLines) {
        return getSelectedText(selX1, selY1, selX2, selY2, joinBackLines, false);
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2, boolean joinBackLines, boolean joinFullLines) {
        return getText(selX1, selY1, selX2, selY2, joinBackLines, joinFullLines, false);
    }

    /** The row's chars, each char of a hidden cell replaced by a space, so that indices stay the same. */
    private static char[] visibleChars(TerminalRow row) {
        final char[] text = row.mText;
        char[] visible = text;
        final int used = row.getSpaceUsed();
        int column = 0;
        boolean hidden = false;
        for (int i = 0; i < used; ) {
            final int codePoint = Character.codePointAt(text, i);
            final int end = i + Character.charCount(codePoint);
            final int width = WcWidth.width(codePoint);
            // A zero-width character belongs to the cell before it.
            if (width > 0) {
                hidden = (TextStyle.decodeEffect(row.getStyle(column)) & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) != 0;
                column += width;
            }
            if (hidden) {
                if (visible == text) visible = text.clone();
                Arrays.fill(visible, i, end, ' ');
            }
            i = end;
        }
        return visible;
    }

    private String getText(int selX1, int selY1, int selX2, int selY2, boolean joinBackLines, boolean joinFullLines,
                           boolean onlyVisible) {
        final StringBuilder builder = new StringBuilder();
        final int columns = mColumns;

        if (selY1 < -getActiveTranscriptRows()) selY1 = -getActiveTranscriptRows();
        if (selY2 >= mScreenRows) selY2 = mScreenRows - 1;
        if (selX1 > columns) selX1 = columns;

        for (int row = selY1; row <= selY2; row++) {
            int x1 = (row == selY1) ? selX1 : 0;
            int x2;
            if (row == selY2) {
                x2 = selX2 + 1;
                if (x2 > columns) x2 = columns;
            } else {
                x2 = columns;
            }
            TerminalRow lineObject = mLines[externalToInternalRow(row)];
            int x1Index = lineObject.findStartOfColumn(x1);
            int x2Index = (x2 < mColumns) ? lineObject.findStartOfColumn(x2) : lineObject.getSpaceUsed();
            // Not for the padding cell alone, which reads as the space it shows.
            if (x2 == columns && x1 < columns - 1 && lineObject.endsInWrapPadding()) x2Index--;
            if (x2Index == x1Index && x2 < columns) {
                // Selected the start of a wide character.
                x2Index = lineObject.findStartOfColumn(x2 + 1);
            } else if (x2 < columns && x2 > x1 && lineObject.findStartOfColumn(x2 - 1) == x2Index) {
                // Ends on the start of a wide character, after other ones.
                x2Index = lineObject.findStartOfColumn(x2 + 1);
            }
            char[] line = onlyVisible ? visibleChars(lineObject) : lineObject.mText;
            int lastPrintingCharIndex = -1;
            int i;
            boolean rowLineWrap = getLineWrap(row);
            if (rowLineWrap && x2 == columns) {
                // If the line was wrapped, we shouldn't lose trailing space:
                lastPrintingCharIndex = x2Index - 1;
            } else {
                for (i = x1Index; i < x2Index; ++i) {
                    char c = line[i];
                    if (c != ' ') lastPrintingCharIndex = i;
                }
            }
            int len = lastPrintingCharIndex - x1Index + 1;
            if (lastPrintingCharIndex != -1 && len > 0)
                builder.append(line, x1Index, len);
            boolean lineFillsWidth = lastPrintingCharIndex == x2Index - 1;
            if ((!joinBackLines || !rowLineWrap) && (!joinFullLines || !lineFillsWidth)
                && row < selY2 && row < mScreenRows - 1) builder.append('\n');
        }
        return builder.toString();
    }

    public String getWordAtLocation(int x, int y) {
        return getWordAtLocation(x, y, new int[1]);
    }

    /**
     * AkaTerminal: hidden cells (SGR 8) count as spaces.
     *
     * @param offsetInWord its first element becomes the index of the cell's first char in the returned word.
     */
    public String getWordAtLocation(int x, int y, int[] offsetInWord) {
        if (x < 0 || x >= mColumns || y < -getActiveTranscriptRows() || y >= mScreenRows) {
            return "";
        }
        // Set y1 and y2 to the lines where the wrapped line starts and ends.
        // I.e. if a line that is wrapped to 3 lines starts at line 4, and this
        // is called with y=5, then y1 would be set to 4 and y2 would be set to 6.
        // AkaTerminal: y is relative to the scroll (TerminalView.getColumnAndRow(event, true)), so
        // it is negative in the transcript. Walk up to the transcript's first row, not screen
        // row 0 (upstream), or a wrapped line that starts in the transcript yields only its tail;
        // walk down to the screen's last row (upstream reached mScreenRows, one past it, which
        // only worked because getText clamps). Each step looks only at the break between
        // two neighbouring rows (whether row r ends the line depends on row r alone): upstream
        // rebuilt the whole span on every step, which is quadratic once the walk can cross the
        // whole transcript, and a tap runs on the main thread.
        int y1 = y;
        int y2 = y;
        while (y1 > -getActiveTranscriptRows() && !getVisibleRows(y1 - 1, y1, true).contains("\n")) {
            y1--;
        }
        while (y2 < mScreenRows - 1 && !getVisibleRows(y2, y2 + 1, true).contains("\n")) {
            y2++;
        }

        // Get the text for the whole wrapped line
        String text = getVisibleRows(y1, y2, true);
        // Compute the Java char index of (x, y) in text, accounting for wide and combining chars.
        int textOffset = 0;
        for (int row = y1; row < y; row++) {
            TerminalRow lineObject = mLines[externalToInternalRow(row)];
            if (lineObject != null) textOffset += lineObject.getSpaceUsed() - (lineObject.endsInWrapPadding() ? 1 : 0);
        }
        TerminalRow targetLine = mLines[externalToInternalRow(y)];
        if (targetLine == null) {
            return "";
        }
        textOffset += targetLine.findStartOfColumn(x);

        if (textOffset < 0 || textOffset >= text.length()) {
          // The click was to the right of the last word on the line, so
          // there's no word to return
          return "";
        }

        // Set x1 and x2 to the indices of the last space before x and the
        // first space after x in text respectively
        int x1 = text.lastIndexOf(' ', textOffset);
        int x2 = text.indexOf(' ', textOffset);
        if (x2 == -1) {
            x2 = text.length();
        }

        if (x1 == x2) {
          // The click was on a space, so there's no word to return
          return "";
        }
        offsetInWord[0] = textOffset - (x1 + 1);
        return text.substring(x1 + 1, x2);
    }

    public int getActiveTranscriptRows() {
        return mActiveTranscriptRows;
    }

    public int getActiveRows() {
        return mActiveTranscriptRows + mScreenRows;
    }

    /**
     * Convert a row value from the public external coordinate system to our internal private coordinate system.
     *
     * <pre>
     * - External coordinate system: -mActiveTranscriptRows to mScreenRows-1, with the screen being 0..mScreenRows-1.
     * - Internal coordinate system: the mScreenRows lines starting at mScreenFirstRow comprise the screen, while the
     *   mActiveTranscriptRows lines ending at mScreenFirstRow-1 form the transcript (as a circular buffer).
     *
     * External ↔ Internal:
     *
     * [ ...                            ]     [ ...                                     ]
     * [ -mActiveTranscriptRows         ]     [ mScreenFirstRow - mActiveTranscriptRows ]
     * [ ...                            ]     [ ...                                     ]
     * [ 0 (visible screen starts here) ]  ↔  [ mScreenFirstRow                         ]
     * [ ...                            ]     [ ...                                     ]
     * [ mScreenRows-1                  ]     [ mScreenFirstRow + mScreenRows-1         ]
     * </pre>
     *
     * @param externalRow a row in the external coordinate system.
     * @return The row corresponding to the input argument in the private coordinate system.
     */
    public int externalToInternalRow(int externalRow) {
        if (externalRow < -mActiveTranscriptRows || externalRow > mScreenRows)
            throw new IllegalArgumentException("extRow=" + externalRow + ", mScreenRows=" + mScreenRows + ", mActiveTranscriptRows=" + mActiveTranscriptRows);
        final int internalRow = mScreenFirstRow + externalRow;
        return (internalRow < 0) ? (mTotalRows + internalRow) : (internalRow % mTotalRows);
    }

    public void setLineWrap(int row) {
        setLineWrap(row, false);
    }

    /**
     * @param beforeWideCharacter the line goes on with a wide character that did not fit in the last cell, which, if it
     *                            is a space, is then no part of the line.
     */
    public void setLineWrap(int row, boolean beforeWideCharacter) {
        TerminalRow line = mLines[externalToInternalRow(row)];
        line.mLineWrap = true;
        int lastCell = line.findStartOfColumn(mColumns - 1);
        line.mLineWrapPadding = beforeWideCharacter && line.getSpaceUsed() == lastCell + 1 && line.mText[lastCell] == ' ';
    }

    public boolean getLineWrap(int row) {
        return mLines[externalToInternalRow(row)].mLineWrap;
    }

    public void clearLineWrap(int row) {
        mLines[externalToInternalRow(row)].mLineWrap = false;
    }

    /**
     * Resize the screen which this transcript backs. Currently, this only works if the number of columns does not
     * change or the rows expand (that is, it only works when shrinking the number of rows).
     *
     * @param newColumns The number of columns the screen should have.
     * @param newRows    The number of rows the screen should have.
     * @param cursor     An int[2] containing the (column, row) cursor location.
     */
    public void resize(int newColumns, int newRows, int newTotalRows, int[] cursor, long currentStyle, boolean altScreen) {
        // newRows > mTotalRows should not normally happen since mTotalRows is TRANSCRIPT_ROWS (10000):
        if (newColumns == mColumns && newRows <= mTotalRows && newTotalRows == mTotalRows) {
            // Fast resize where just the rows changed.
            int shiftDownOfTopRow = mScreenRows - newRows;
            if (shiftDownOfTopRow > 0 && shiftDownOfTopRow < mScreenRows) {
                // Shrinking. Check if we can skip blank rows at bottom below cursor.
                for (int i = mScreenRows - 1; i > 0; i--) {
                    if (cursor[1] >= i) break;
                    int r = externalToInternalRow(i);
                    if (mLines[r] == null || mLines[r].isBlank()) {
                        if (--shiftDownOfTopRow == 0) break;
                    } else {
                        break;
                    }
                }
                // Rather cut off rows at the bottom than scroll the cursor off the screen.
                shiftDownOfTopRow = Math.min(shiftDownOfTopRow, cursor[1]);
            } else if (shiftDownOfTopRow < 0) {
                // Negative shift down = expanding. Only move screen up if there is transcript to show:
                int actualShift = Math.max(shiftDownOfTopRow, -mActiveTranscriptRows);
                if (shiftDownOfTopRow != actualShift) {
                    // The new lines revealed by the resizing are not all from the transcript. Blank the below ones.
                    for (int i = 0; i < actualShift - shiftDownOfTopRow; i++)
                        allocateFullLineIfNecessary((mScreenFirstRow + mScreenRows + i) % mTotalRows).clear(currentStyle);
                    shiftDownOfTopRow = actualShift;
                }
            }
            mScreenFirstRow += shiftDownOfTopRow;
            mScreenFirstRow = (mScreenFirstRow < 0) ? (mScreenFirstRow + mTotalRows) : (mScreenFirstRow % mTotalRows);
            mTotalRows = newTotalRows;
            mActiveTranscriptRows = altScreen ? 0 : Math.max(0, mActiveTranscriptRows + shiftDownOfTopRow);
            cursor[1] -= shiftDownOfTopRow;
            mScreenRows = newRows;
        } else {
            // Copy away old state and update new:
            TerminalRow[] oldLines = mLines;
            mLines = new TerminalRow[newTotalRows];
            for (int i = 0; i < newTotalRows; i++)
                mLines[i] = new TerminalRow(newColumns, currentStyle);

            final int oldActiveTranscriptRows = mActiveTranscriptRows;
            final int oldScreenFirstRow = mScreenFirstRow;
            final int oldScreenRows = mScreenRows;
            final int oldTotalRows = mTotalRows;
            final int oldColumns = mColumns;
            mTotalRows = newTotalRows;
            mScreenRows = newRows;
            mActiveTranscriptRows = mScreenFirstRow = 0;
            mColumns = newColumns;

            int newCursorRow = -1;
            int newCursorColumn = -1;
            int oldCursorRow = cursor[1];
            int oldCursorColumn = cursor[0];
            boolean newCursorPlaced = false;

            int currentOutputExternalRow = 0;
            int currentOutputExternalColumn = 0;

            // Loop over every character in the initial state.
            // Blank lines should be skipped only if at end of transcript (just as is done in the "fast" resize), so we
            // keep track how many blank lines we have skipped if we later on find a non-blank line.
            int skippedBlankLines = 0;
            // Rather cut off rows at the bottom than scroll the cursor off the screen, as the fast path does.
            reflow:
            for (int externalOldRow = -oldActiveTranscriptRows; externalOldRow < oldScreenRows; externalOldRow++) {
                // Do what externalToInternalRow() does but for the old state:
                int internalOldRow = oldScreenFirstRow + externalOldRow;
                internalOldRow = (internalOldRow < 0) ? (oldTotalRows + internalOldRow) : (internalOldRow % oldTotalRows);

                TerminalRow oldLine = oldLines[internalOldRow];
                boolean cursorAtThisRow = externalOldRow == oldCursorRow;
                // The cursor may only be on a non-null line, which we should not skip:
                // Nor a row of spaces in the middle of a wrapped line, which skipping would break in two.
                if (oldLine == null || (!(!newCursorPlaced && cursorAtThisRow)) && oldLine.isBlank() && !oldLine.mLineWrap) {
                    skippedBlankLines++;
                    continue;
                } else if (skippedBlankLines > 0) {
                    // After skipping some blank lines we encounter a non-blank line. Insert the skipped blank lines.
                    for (int i = 0; i < skippedBlankLines; i++) {
                        if (currentOutputExternalRow == mScreenRows - 1) {
                            if (newCursorRow == 0) break reflow;
                            if (newCursorPlaced) newCursorRow--;
                            scrollDownOneLine(0, mScreenRows, currentStyle);
                        } else {
                            currentOutputExternalRow++;
                        }
                        currentOutputExternalColumn = 0;
                    }
                    skippedBlankLines = 0;
                }

                int lastNonSpaceIndex = 0;
                boolean justToCursor = false;
                if (cursorAtThisRow || oldLine.mLineWrap) {
                    // Take the whole line, either because of cursor on it, or if line wrapping.
                    lastNonSpaceIndex = oldLine.getSpaceUsed();
                    if (oldLine.endsInWrapPadding() && !(cursorAtThisRow && oldCursorColumn == oldColumns - 1))
                        lastNonSpaceIndex--;
                    if (cursorAtThisRow) justToCursor = true;
                } else {
                    for (int i = 0; i < oldLine.getSpaceUsed(); i++)
                        // NEWLY INTRODUCED BUG! Should not index oldLine.mStyle with char indices
                        if (oldLine.mText[i] != ' '/* || oldLine.mStyle[i] != currentStyle */)
                            lastNonSpaceIndex = i + 1;
                }

                int currentOldCol = 0;
                long styleAtCol = 0;
                for (int i = 0; i < lastNonSpaceIndex; i++) {
                    // Note that looping over java character, not cells.
                    char c = oldLine.mText[i];
                    int codePoint = (Character.isHighSurrogate(c)) ? Character.toCodePoint(c, oldLine.mText[++i]) : c;
                    int displayWidth = WcWidth.width(codePoint);
                    // Not before the combining characters of the cell with the cursor:
                    if (displayWidth > 0 && justToCursor && newCursorPlaced) break;
                    // Use the last style if this is a zero-width character:
                    if (displayWidth > 0) styleAtCol = oldLine.getStyle(currentOldCol);

                    // Line wrap as necessary:
                    if (currentOutputExternalColumn + displayWidth > mColumns) {
                        if (currentOutputExternalRow == mScreenRows - 1 && newCursorRow == 0) break reflow;
                        setLineWrap(currentOutputExternalRow, currentOutputExternalColumn < mColumns);
                        if (currentOutputExternalRow == mScreenRows - 1) {
                            if (newCursorPlaced) newCursorRow--;
                            scrollDownOneLine(0, mScreenRows, currentStyle);
                        } else {
                            currentOutputExternalRow++;
                        }
                        currentOutputExternalColumn = 0;
                    }

                    int offsetDueToCombiningChar = ((displayWidth <= 0 && currentOutputExternalColumn > 0) ? 1 : 0);
                    int outputColumn = currentOutputExternalColumn - offsetDueToCombiningChar;
                    setChar(outputColumn, currentOutputExternalRow, codePoint, styleAtCol);

                    if (displayWidth > 0) {
                        if (!newCursorPlaced && oldCursorRow == externalOldRow
                            && oldCursorColumn >= currentOldCol && oldCursorColumn < currentOldCol + displayWidth) {
                            newCursorColumn = currentOutputExternalColumn + (oldCursorColumn - currentOldCol);
                            newCursorRow = currentOutputExternalRow;
                            newCursorPlaced = true;
                        }
                        currentOldCol += displayWidth;
                        currentOutputExternalColumn += displayWidth;
                    }
                }
                // Old row has been copied. Check if we need to insert newline if old line was not wrapping:
                if (externalOldRow != (oldScreenRows - 1) && !oldLine.mLineWrap) {
                    if (currentOutputExternalRow == mScreenRows - 1) {
                        if (newCursorRow == 0) break reflow;
                        if (newCursorPlaced) newCursorRow--;
                        scrollDownOneLine(0, mScreenRows, currentStyle);
                    } else {
                        currentOutputExternalRow++;
                    }
                    currentOutputExternalColumn = 0;
                }
            }

            cursor[0] = newCursorColumn;
            cursor[1] = newCursorRow;
        }

        // Handle cursor scrolling off screen:
        if (cursor[0] < 0 || cursor[1] < 0) cursor[0] = cursor[1] = 0;
    }

    /**
     * Block copy lines and associated metadata from one location to another in the circular buffer, taking wraparound
     * into account.
     *
     * @param srcInternal The first line to be copied.
     * @param len         The number of lines to be copied.
     */
    private void blockCopyLinesDown(int srcInternal, int len) {
        if (len == 0) return;
        int totalRows = mTotalRows;

        int start = len - 1;
        // Save away line to be overwritten:
        TerminalRow lineToBeOverWritten = mLines[(srcInternal + start + 1) % totalRows];
        // Do the copy from bottom to top.
        for (int i = start; i >= 0; --i)
            mLines[(srcInternal + i + 1) % totalRows] = mLines[(srcInternal + i) % totalRows];
        // Put back overwritten line, now above the block:
        mLines[(srcInternal) % totalRows] = lineToBeOverWritten;
    }

    /**
     * Scroll the screen down one line. To scroll the whole screen of a 24 line screen, the arguments would be (0, 24).
     *
     * @param topMargin    First line that is scrolled.
     * @param bottomMargin One line after the last line that is scrolled.
     * @param style        the style for the newly exposed line.
     */
    public void scrollDownOneLine(int topMargin, int bottomMargin, long style) {
        if (topMargin > bottomMargin - 1 || topMargin < 0 || bottomMargin > mScreenRows)
            throw new IllegalArgumentException("topMargin=" + topMargin + ", bottomMargin=" + bottomMargin + ", mScreenRows=" + mScreenRows);

        if (topMargin > 0) {
            // The first row of the region goes to the transcript, above the fixed rows: it no longer follows the one
            // before it, and what followed it no longer does. Except for the rest of a line whose start went there just
            // before: in the transcript the two are neighbours again.
            TerminalRow leaving = allocateFullLineIfNecessary(externalToInternalRow(topMargin));
            if (mActiveTranscriptRows > 0) {
                TerminalRow last = allocateFullLineIfNecessary(externalToInternalRow(-1));
                last.mLineWrap = last == mCutRow && leaving == mCutRowRest;
            }
            boolean isCut = leaving.mLineWrap && topMargin + 1 < bottomMargin;
            mCutRow = isCut ? leaving : null;
            mCutRowRest = isCut ? allocateFullLineIfNecessary(externalToInternalRow(topMargin + 1)) : null;
            endLineAt(topMargin - 1);
            endLineAt(topMargin);
        } else {
            // The rows are used again later, for other lines.
            mCutRow = mCutRowRest = null;
        }

        // Copy the fixed topMargin lines one line down so that they remain on screen in same position:
        blockCopyLinesDown(mScreenFirstRow, topMargin);
        // Copy the fixed mScreenRows-bottomMargin lines one line down so that they remain on screen in same
        // position:
        blockCopyLinesDown(externalToInternalRow(bottomMargin), mScreenRows - bottomMargin);

        // Update the screen location in the ring buffer:
        mScreenFirstRow = (mScreenFirstRow + 1) % mTotalRows;
        // Note that the history has grown if not already full:
        if (mActiveTranscriptRows < mTotalRows - mScreenRows) mActiveTranscriptRows++;

        // Blank the newly revealed line above the bottom margin:
        int blankRow = externalToInternalRow(bottomMargin - 1);
        if (mLines[blankRow] == null) {
            mLines[blankRow] = new TerminalRow(mColumns, style);
        } else {
            mLines[blankRow].clear(style);
        }
    }

    /**
     * Block copy characters from one position in the screen to another. The two positions can overlap. All characters
     * of the source and destination must be within the bounds of the screen, or else an InvalidParameterException will
     * be thrown.
     *
     * @param sx source X coordinate
     * @param sy source Y coordinate
     * @param w  width
     * @param h  height
     * @param dx destination X coordinate
     * @param dy destination Y coordinate
     */
    public void blockCopy(int sx, int sy, int w, int h, int dx, int dy) {
        if (w == 0) return;
        if (sx < 0 || sx + w > mColumns || sy < 0 || sy + h > mScreenRows || dx < 0 || dx + w > mColumns || dy < 0 || dy + h > mScreenRows)
            throw new IllegalArgumentException();
        boolean copyingUp = sy > dy;
        for (int y = 0; y < h; y++) {
            int y2 = copyingUp ? y : (h - (y + 1));
            TerminalRow sourceRow = allocateFullLineIfNecessary(externalToInternalRow(sy + y2));
            TerminalRow destRow = allocateFullLineIfNecessary(externalToInternalRow(dy + y2));
            destRow.copyInterval(sourceRow, sx, sx + w, dx);
            if (w == mColumns) {
                destRow.mLineWrap = sourceRow.mLineWrap;
                destRow.mLineWrapPadding = sourceRow.mLineWrapPadding;
            }
        }
        if (w == mColumns && sy != dy) {
            mCutRowRest = null;
            // The rows at the edges of the moved block no longer continue on the row below them. When moving down,
            // the callers clear the rows left free, so the row above the source has lost its continuation as well.
            endLineAt(dy - 1);
            endLineAt(dy + h - 1);
            if (dy > sy) endLineAt(sy - 1);
        }
    }

    /** Clear the wrap flag of a row, which may be in the transcript or, then without effect, above its start. */
    void endLineAt(int row) {
        if (row >= -mActiveTranscriptRows) allocateFullLineIfNecessary(externalToInternalRow(row)).mLineWrap = false;
    }

    /**
     * Block set characters. All characters must be within the bounds of the screen, or else and
     * InvalidParemeterException will be thrown. Typically this is called with a "val" argument of 32 to clear a block
     * of characters.
     */
    public void blockSet(int sx, int sy, int w, int h, int val, long style) {
        if (sx < 0 || sx + w > mColumns || sy < 0 || sy + h > mScreenRows) {
            throw new IllegalArgumentException(
                "Illegal arguments! blockSet(" + sx + ", " + sy + ", " + w + ", " + h + ", " + val + ", " + mColumns + ", " + mScreenRows + ")");
        }
        if (val == ' ' && sx == 0 && w == mColumns && w > 0) {
            for (int y = 0; y < h; y++) {
                int internalRow = externalToInternalRow(sy + y);
                if (mLines[internalRow] == mCutRowRest) mCutRowRest = null;
                if (mLines[internalRow] == null) {
                    mLines[internalRow] = new TerminalRow(mColumns, style);
                } else {
                    mLines[internalRow].clear(style);
                }
            }
            return;
        }
        final boolean clearWrap = (val == ' ' && w > 0 && sx + w == mColumns);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++)
                setChar(sx + x, sy + y, val, style);
            if (clearWrap) clearLineWrap(sy + y);
        }
    }

    public TerminalRow allocateFullLineIfNecessary(int row) {
        return (mLines[row] == null) ? (mLines[row] = new TerminalRow(mColumns, 0)) : mLines[row];
    }

    public void setChar(int column, int row, int codePoint, long style) {
        if (row < 0 || row >= mScreenRows || column < 0 || column >= mColumns)
            throw new IllegalArgumentException("TerminalBuffer.setChar(): row=" + row + ", column=" + column + ", mScreenRows=" + mScreenRows + ", mColumns=" + mColumns);
        row = externalToInternalRow(row);
        allocateFullLineIfNecessary(row).setChar(column, codePoint, style);
    }

    public long getStyleAt(int externalRow, int column) {
        return allocateFullLineIfNecessary(externalToInternalRow(externalRow)).getStyle(column);
    }

    /** Support for http://vt100.net/docs/vt510-rm/DECCARA and http://vt100.net/docs/vt510-rm/DECCARA */
    public void setOrClearEffect(int bits, boolean setOrClear, boolean reverse, boolean rectangular, int leftMargin, int rightMargin, int top, int left,
                                 int bottom, int right) {
        int clampedTop = Math.max(0, Math.min(top, mScreenRows));
        int clampedBottom = Math.max(0, Math.min(bottom, mScreenRows));
        int clampedLeftMargin = Math.max(0, Math.min(leftMargin, mColumns));
        int clampedRightMargin = Math.max(0, Math.min(rightMargin, mColumns));
        int clampedLeft = Math.max(0, Math.min(left, mColumns));
        int clampedRight = Math.max(0, Math.min(right, mColumns));
        for (int y = clampedTop; y < clampedBottom; y++) {
            TerminalRow line = allocateFullLineIfNecessary(externalToInternalRow(y));
            int startOfLine = (rectangular || y == clampedTop) ? clampedLeft : clampedLeftMargin;
            int endOfLine = (rectangular || y + 1 == clampedBottom) ? clampedRight : clampedRightMargin;
            for (int x = startOfLine; x < endOfLine; x++) {
                long currentStyle = line.getStyle(x);
                int foreColor = TextStyle.decodeForeColor(currentStyle);
                int backColor = TextStyle.decodeBackColor(currentStyle);
                int effect = TextStyle.decodeEffect(currentStyle);
                if (reverse) {
                    // Clear out the bits to reverse and add them back in reversed:
                    effect = (effect & ~bits) | (bits & ~effect);
                } else if (setOrClear) {
                    effect |= bits;
                } else {
                    effect &= ~bits;
                }
                line.mStyle[x] = TextStyle.encode(foreColor, backColor, effect);
            }
        }
    }

    public void clearTranscript() {
        if (mScreenFirstRow < mActiveTranscriptRows) {
            Arrays.fill(mLines, mTotalRows + mScreenFirstRow - mActiveTranscriptRows, mTotalRows, null);
            Arrays.fill(mLines, 0, mScreenFirstRow, null);
        } else {
            Arrays.fill(mLines, mScreenFirstRow - mActiveTranscriptRows, mScreenFirstRow, null);
        }
        mActiveTranscriptRows = 0;
    }

}
