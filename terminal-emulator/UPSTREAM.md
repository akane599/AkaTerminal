# Upstream Provenance & Local Patches (`:terminal-emulator`)

This Android library module vendors the Java terminal emulation engine from
Termux (`terminal-emulator`) and pairs it with the vendored `:terminal-view`
module from the same upstream commit.

## Upstream Base

| Field | Value |
| --- | --- |
| Upstream repository | https://github.com/termux/termux-app |
| Upstream subdirectory | `terminal-emulator/` |
| Synced release tag | `v0.118.3` |
| Exact commit SHA | `5b657c6adf4304e5198951ce815fe0205dcac29c` |
| Matching `terminal-view` module | Vendored locally in [`:terminal-view`](../terminal-view/UPSTREAM.md) at the same commit SHA |
| License | GPL-3.0-only (GNU General Public License v3.0) |

## Removed Upstream Files (Pure-Java Transport Architecture)

AkaSSH connects to remote SSH and Mosh endpoints rather than spawning a local
Android PTY subprocess. The following upstream native/JNI files are intentionally
omitted so `:terminal-emulator` remains a pure-Java library with no native code:

- `src/main/java/com/termux/terminal/JNI.java`
- `src/main/jni/termux.c`
- `src/main/jni/Android.mk`
- `src/main/jni/Application.mk`

## Added AkaSSH Files

- `src/main/java/com/termux/terminal/TerminalTransport.java` — transport interface implemented by SSH (`SshShellTransport`) and Mosh (`MoshSspTransport`).
- `src/main/java/com/termux/terminal/InputQueue.java` — non-blocking bounded input queue for UI-thread typing/paste writes.
- `src/main/java/com/termux/terminal/PtySizeCoalescer.java` — debounces rapid keyboard/layout resize bursts before forwarding PTY resizes to the remote transport.
- `src/test/java/com/termux/terminal/TerminalSessionTransportTest.java` — transport, queue, resize coalescing, and disconnect-sanitization tests.
- `src/test/java/com/termux/terminal/TerminalEmulatorSecurityTest.java` — security, bounds, parser, and regression tests (`TEST-002`, `SEC-*`, `BUG-*`, `CONC-*`).
- `src/test/java/com/termux/terminal/TerminalEmulatorUpstreamSyncTest.java` — tests covering `v0.118.0 -> v0.118.3` upstream sync behaviors and API compatibility.

## Upstream Files Kept Verbatim (Unmodified vs `v0.118.3`)

- `ByteQueue.java`
- `Logger.java`
- `TerminalOutput.java`
- `TerminalSessionClient.java`
- `TextStyle.java`

## Local AkaSSH & Security/Correctness Patches Maintained on Top of `v0.118.3`

### AkaSSH Architecture & UX Patches

- **`TerminalSession.java`**:
  - Replaced local `JNI`/PTY subprocess management with `TerminalTransport`, `InputQueue` (2 MiB soft cap), `PtySizeCoalescer`, and a package-private `MainThread` test seam.
  - Exposes upstream `v0.118.3` 4-argument `updateSize(cols, rows, cellWidthPixels, cellHeightPixels)` and `initializeEmulator(cols, rows, cellWidthPixels, cellHeightPixels)` (required by `terminal-view:v0.118.3`) while keeping 2-argument overloads for `:app` callers and unit tests.
  - `getPid()` returns `0` and `getCwd()` returns `null` (remote session).
  - `noteUserInput()` / `getUserInputCount()` tell a paste that had to wait whether the terminal has got other input since.
  - Output of a DEC 2026 synchronized block is shown when the block ends: `drainOutput(...)` yields after a finished frame so that it is painted (within 16 ms of the last repaint only the last finished one that was read), a block that stays open for too long is ended, and frames of a transport that sends whole screens arrive through `queueFrameOutput(...)` (`TerminalTransport.Listener.onFrameOutput`).
  - `forceRefresh()` asks the remote program to redraw, through `TerminalTransport.refreshSize(...)`.
- **`TerminalEmulator.java`**:
  - Keeps backward-compatible 5-argument constructor and 2-argument `resize(cols, rows)` overloads delegating to the `v0.118.3` cell-pixel-size signatures.
  - Uses `java.util.Base64` (standard on `minSdk = 26`) instead of `android.util.Base64` in OSC 52 decoding so JVM unit tests execute without Android stubs, and fixes the missing closing single quote in the OSC 52 error log message (matched by `:app`'s `OPS-001` log redactor).
  - Bracketed paste (`paste(String)`) emits the `\033[200~...\033[201~` payload in a single `mSession.write(...)` call so typing cannot interleave and end markers cannot be dropped separately.
  - Note: AkaSSH's earlier local `CSI <` / `CSI =` consumer (`ESC_CSI_UNSUPPORTED_PREFIX`) was superseded by upstream `v0.118.3`'s ECMA-48 `ESC_CSI_UNSUPPORTED_PARAMETER_BYTE` / `ESC_CSI_UNSUPPORTED_INTERMEDIATE_BYTE` state machine.
  - DEC private mode 1003 (any-event mouse tracking) counts as mouse tracking, and mode 2026 (synchronized output) is supported, also in `DECRQM` replies.
- **`TerminalBuffer.java`**:
  - `getVisibleText(...)` and `getVisibleRows(...)` leave out hidden (SGR 8) cells and are what every copy, share, link and accessibility text uses. `getSelectedText(...)` keeps the upstream behaviour, for counting columns.
  - `getWordAtLocation(int x, int y, int[] offsetInWord)` also tells where in the word the cell is.
  - `getWordAtLocation(int x, int y)` walks wrapped lines across the scrollback transcript (down to `-getActiveTranscriptRows()`) in linear time so tapping wrapped links in scrollback resolves the full URL without quadratic main-thread work.
- **`TerminalColorScheme.java`**:
  - Sets default foreground (`0xffeef0f5`, Shironeri), background (`0xff000000`, pure black), and cursor (`0xffd2383f`, Akane-iro) to match AkaSSH's theme tokens (`TerminalDefaultColorsTest` enforces parity).
- **`TerminalColors.java`**:
  - `getPerceivedBrightnessOfColor(int)` extracts RGB channels via bit-shifts rather than `android.graphics.Color`, producing identical results on Android while remaining accurate in JVM unit tests.
- **`WcWidth.java`**:
  - Synced to Unicode 15.0.0 tables and `zeroWidthCharsCount(...)` from `v0.118.3`, with an extra `i + 1 < chars.length` guard in `zeroWidthCharsCount` against trailing lone high surrogates.

### Security & Correctness Audit Patches

| Audit ID | File(s) | Summary |
| --- | --- | --- |
| `SEC-003` | `TerminalSession.java` | Sanitizes disconnect/exit reasons in `exitMessage(...)` (strips ESC, C0/C1 controls, DEL; normalizes whitespace; caps length at 512 chars) before appending to the emulator. |
| `SEC-009` | `TerminalEmulator.java` | Caps CSI and OSC (`value`, OSC 4 `colorIndex`) numeric parameters at `MAX_ESCAPE_PARAM = 9999` (matching `v0.118.3` CSI cap and extending to OSC), clamps `CSI S` (SU) to scroll-region height and `CSI b` (REP) to `mRows * mColumns`, and clamps `setCursorRow`/`setCursorCol`/`setCursorRowCol`. |
| `SEC-010` | `TerminalEmulator.java` | Validates DCS `+q` (XTGETTCAP) hex pairs strictly via `asciiHexDigit` (rejecting non-hex, signs, and non-ASCII digits without throwing or emitting bogus replies). |
| `SEC-011` | `TerminalEmulator.java`, `TerminalColors.java` | Bounds-checks OSC 104 indices (`0 <= i < 256`) with `NumberFormatException` handling and guards `TerminalColors.reset(int)` / `tryParseColor(int, String)`. |
| `SEC-012` | `TerminalEmulator.java`, `TerminalBuffer.java` | Guards `DECIC`/`DECDC` (`mCursorCol` within margins and `mCursorCol + columnsToMove` in `DECDC` `blockClear`, improving on `v0.118.3`'s removal of `blockClear`), guards `IL`/`DL` row margins, clamps `DECCARA`/`DECRARA` coordinates in `TerminalBuffer.setOrClearEffect`, guards `DECSLRM` left margin `>= 0`, prevents backspace underflow when `mLeftMargin > 0 && mCursorCol == 0`, and checks `mCursorCol == mColumns - 1` for wide chars under `DECLRMM`. |
| `BUG-002` | `TerminalRow.java` | Combines upstream `v0.118.3` (#3839) `MAX_COMBINING_CHARACTERS_PER_COLUMN = 15` (`WcWidth.zeroWidthCharsCount`) with `MAX_CHARS_PER_CELL = 32` UTF-16 cap, widened `int mSpaceUsed` (preventing `short` overflow), and doubling array growth (`Math.max(text.length * 2, ...)`). |
| `BUG-003` | `TerminalRow.java` | Snapshots `mStyle` alongside `mText` in `copyInterval` when copying within the same row (`this == line`). |
| `BUG-009` | `TerminalBuffer.java` | Computes exact UTF-16 char offset in `getWordAtLocation` for wide and combining characters and checks `(x, y)` bounds. |
| `BUG-010` | `KeyHandler.java` | Fixes swapped `kN` (Page Down) and `kP` (Page Up) termcap mappings. |
| `BUG-011` | `TerminalBuffer.java` | Requires `newTotalRows == mTotalRows` in `resize` fast path so alternate-screen vertical shrinks do not wrap rows. |
| `BUG-012` | `TerminalEmulator.java` | Uses `Locale.US` for SGR mouse event formatting (and hex/error formatting) to avoid non-ASCII digits under Arabic/Persian locales. |
| `BUG-013` | `TerminalEmulator.java` | Clears `mEffect`, `mUnderlineColor`, `mLastEmittedCodePoint`, and `mArgsSubParamsBitSet` in `reset()`. |
| `CONC-001` | `TerminalEmulator.java` | Marks `mCurrentDecSetFlags` `volatile` for safe cross-thread `paste()` reads of bracketed-paste mode. |
| `TEST-002` | `TerminalEmulatorSecurityTest.java` | Adds paste sanitization, OSC 52, malformed escape/UTF-8, and resize regression tests. |
| `BUG-010` (2026-12-30) | `TerminalRow.java`, `TerminalBuffer.java` | Resets `mLineWrap = false` in `TerminalRow.clear(...)` and clears `mLineWrap` in `TerminalBuffer.blockSet(...)` when blanking to the right edge so recycled/erased rows do not glue unrelated lines on copy, reflow, or word lookup. |
| `BUG-011` (2026-12-30) | `TerminalEmulator.java` | Fixes `XTSAVE` (`CSI ? Pm s`) to copy the actual current bit state from `mCurrentDecSetFlags` instead of unconditionally setting `mSavedDecSetFlags |= internalBit`. |
| `SEC-015` / `PERF-007` (2026-12-30) | `TerminalRow.java`, `TerminalEmulator.java`, `TerminalSession.java` | Eliminates `O(C^2)` rescanning in `TerminalRow.setChar(...)`, `findStartOfColumn(...)`, and `copyInterval(...)` via a lazily allocated column-start index and single-splice slice copying (preserving wide-char boundary splitting, combining marks, and same-row overlaps); coalesces horizontal-margin `CSI Ps S` (`SU`) into one `blockCopy` + `blockClear`; bounds `CSI Ps b` (`REP`) to graphic code points (`>= 0x20`, width `> 0`) and remaining columns on the current line with coalesced `IRM` shifting; and time-budgets `TerminalSession.drainOutput(...)` (8 ms per main-thread turn, yielding and re-posting when exceeded). |
| `BUG-008` (2026-12-30) | `TerminalRow.java` | Structurally resolved by `TerminalRow.setChar(...)`'s `mColumnStart` span replacement (`SEC-015`/`PERF-007`): writing a width-2 character replaces the full UTF-16 span of both `columnToSet` and `columnToSet + 1` (including trailing combining/zero-width marks) while keeping `mColumnStart` and `mSpaceUsed` consistent; covered by dedicated E2E, combining-budget, supplementary, and edge-column regression tests. |
| `BUG-009` (2026-12-30) | `TerminalEmulator.java`, `TerminalSession.java` | Adds `TerminalEmulator.abortPendingEscapeForStatusMessage()` and calls it before appending the local exit banner in `TerminalSession.handleMessage(...)` so incomplete OSC/APC/DCS/ESC/UTF-8 sequences or active DEC line-drawing mode cannot swallow or mangle `[Session ended]` / `[Disconnected: ...]`. |
| `BUG-012` (2026-12-30) | `TerminalEmulator.java` | Fixes `DECSED` (`CSI ? 0 J` / `CSI ? 1 J`) to compute per-row column bounds so rows below/above the cursor are selectively erased linearly across the full width instead of a column-bounded rectangle. |
| `BUG-013` (2026-12-30) | `TerminalEmulator.java` | Subtracts active `DECOM` (`DECSET_BIT_ORIGIN_MODE`) top/left margins from absolute `mCursorRow`/`mCursorCol` before calling `setCursorPosition(...)` in `CNL` (`CSI E`), `CPL` (`CSI F`), `VPR` (`CSI e`), and `HPA` (``CSI ` ``) so margins are not double-added. |
| `BUG-014` (2026-12-30) | `TerminalEmulator.java` | Routes truncated multi-byte UTF-8 replacement (`U+FFFD`) in `processByte(...)` through `processCodePoint(...)` instead of `emitCodePoint(...)` so malformed UTF-8 inside CSI/OSC/APC/DCS does not leak onto the screen, and fixes overlong 3-/4-byte bounds (`<= 0x7FF`, `<= 0xFFFF`). |
| `BUG-015` (2026-12-30) | `TerminalEmulator.java` | Fixes `OSC 10`/`11`/`12` chained `;` parameter stepping (removing in-body `++charIndex`) and formats `?` replies using the actual queried OSC code (`10`/`11`/`12`) instead of the initial `value`. |
| `BUG-016` (2026-12-30) | `TerminalEmulator.java` | Keeps `ESC_APC_ESCAPE` active on consecutive `ESC` bytes in `doApcEscape(...)` so APC payloads ending in `ESC ESC \` terminate cleanly instead of hanging terminal output. |
| `BUG-017` (2026-12-30) | `TerminalEmulator.java` | Allows `mArgIndex` in `parseArg(...)` to reach `mArgs.length` (guarding `mArgsSubParamsBitSet` with `mArgIndex < mArgs.length` and avoiding mutation in `logError(...)`) so 33rd+ CSI parameters are discarded cleanly instead of merging digits into `mArgs[31]`. |

### Patches of the Second Audit of 2026-12-30 (Mosh, Terminal Screen, Battery)

Its IDs start again from 001 and are unrelated to those above.

| Audit ID | File(s) | Summary |
| --- | --- | --- |
| `BUG-007`, `PERF-004` | `TerminalEmulator.java`, `TerminalSession.java` | Ends overdue synchronized blocks, paints finished frames, and keeps at most one drain message in the main looper. |
| `BUG-008` | `TerminalSession.java`, `PtySizeCoalescer.java` | `forceRefresh()` tells the size coalescer which size it sent, so that the remote pty ends at the size of the grid. |
| `BUG-010` | `TerminalBuffer.java` | `blockCopy(...)` moves the wrap flags together with whole rows, and `scrollDownOneLine(...)` ends the lines it takes apart below fixed rows, until their rest follows them into the transcript. |
| `BUG-011`, `BUG-012`, `BUG-036`, `BUG-030` | `TerminalBuffer.java`, `TerminalEmulator.java` | Resizing keeps the cursor on its text: across blank rows, on the second cell of a wide character, with text at the bottom of a shrinking screen, and with a wrap pending. |
| `BUG-019` | `TerminalBuffer.java` | A selection may start beyond the last column. |
| `BUG-013`, `BUG-014`, `BUG-035` | `KeyHandler.java` | Keypad Enter sends CR, paging and application keypad keys carry their modifiers, and Print Screen is left to Android. |
| `BUG-024`, `BUG-025` | `TerminalEmulator.java` | Overlong OSC/DCS strings are discarded whole (OSC 52 up to 1 MiB), and CAN, SUB and RIS end an APC. |
| `BUG-026` | `TerminalEmulator.java` | A full reset leaves the alternate screen. |
| `BUG-027` | `TerminalEmulator.java` | Autowrap below the scrolling region and reverse index above it only move the cursor. |
| `BUG-028` | `TerminalEmulator.java` | Keeps characters that the platform's Unicode tables don't know. |
| `BUG-029` | `TerminalEmulator.java` | Reads the colour behind the colour-space slot in `SGR 38:2::R:G:B`. |
| `ARCH-002` | `TerminalBuffer.java`, `TerminalEmulator.java` | One reader of visible text, see above. |
| `fix-regressions-2` | `TerminalEmulator.java`, `TerminalBuffer.java` | Clearing the screen (ED 2) ends a line that starts in the transcript, so that the new first row isn't joined to it. |

### Patches of the Audit of 2027-01-01 (Terminal Parser)

Its IDs are those of that audit's `vt-parser` lane.

| Audit ID | File(s) | Summary |
| --- | --- | --- |
| `vt-parser-1` | `TerminalEmulator.java` | A DCS ends only at `ESC \` (a backslash alone is Sixel data), any other byte after its ESC drops it, tmux passthrough keeps doubled ESCs, and `ESC c` resets also inside an unterminated OSC. |
| `vt-parser-2` | `TerminalEmulator.java` | C0 controls other than BEL (OSC end), CAN, SUB and ESC are ignored inside OSC and DCS strings, so line-wrapped OSC 52 base64 does not scroll. |
| `vt-parser-3` | `TerminalEmulator.java` | IL, DL, ICH and DCH stay inside the left and right margins and do nothing outside them; CUF, CUB, CR, tab stops and printing stop at a margin only when the cursor starts on its inner side. |
| `vt-parser-4` | `TerminalEmulator.java` | The line-drawing `d` and `h` show as U+240D and U+2424, DEL prints nothing, and CAN/SUB no longer emit DEL. |
| `vt-parser-5` | `TerminalEmulator.java` | Unsupported CSI and ESC sequences with intermediate bytes are consumed up to their final byte, and PM/SOS strings are ignored like APC. |
| `vt-parser-6` | `TerminalEmulator.java` | Entering the alternate screen after a resize keeps the cursor where it was. |
| `vt-parser-7` | `TerminalEmulator.java` | CPR, DECXCPR and VPA count from the margins in origin mode, and resetting origin mode homes the cursor. |
| `vt-parser-8` | `TerminalEmulator.java` | Reverse index and insert line drop a pending wrap. |

### Patches of the Audit of 2027-01-01

Its IDs name the audit's lanes and are unrelated to those above.

| Audit ID | File(s) | Summary |
| --- | --- | --- |
| `buffer-6` | `TerminalBuffer.java` | A reflow keeps a wrapped line whole that has a row of only spaces. |
| `buffer-5` | `TerminalRow.java` | A wide character gives its style to both of its cells. |
| `buffer-2` | `TerminalRow.java`, `TerminalBuffer.java`, `TerminalEmulator.java` | The empty last cell before a wide character that wrapped early is marked as padding: copied text, word lookup and reflow leave it out, and writing or erasing it ends that. |
| `buffer-3` | `TerminalBuffer.java` | A reflow that shrinks the screen cuts rows off at the bottom rather than scroll the cursor off it, as the fast path does. |
| `session-1` | `KeyHandler.java` | Num Lock overrides the application keypad, as in xterm, and the Num Lock key sends nothing. |
| `buffer-1` | `TerminalBuffer.java` | A selection that ends on the first cell of a wide character copies the character. |
| `session-2` | `PtySizeCoalescer.java`, `TerminalSession.java` | A burst of grid sizes that ends at the size the pty has asks the program to redraw (`TerminalTransport.refreshSize(...)`), and a size the grid already has starts no burst. |
| `session-3` | `KeyHandler.java` | Alt prefixes ESC to Escape, Tab and Ctrl+Space, as it does to Backspace and Enter. |

## Re-Syncing with Future Upstream Releases

1. Inspect `git diff v0.118.3 <new-tag> -- terminal-emulator/src/main/java/ terminal-view/src/main/java/` in `termux/termux-app`.
2. Check for any signature changes between `terminal-view` and `TerminalSession`/`TerminalEmulator`/`TerminalSessionClient`.
3. Re-apply upstream changes onto `:terminal-emulator` and `:terminal-view` while preserving every patch listed above and in [`terminal-view/UPSTREAM.md`](../terminal-view/UPSTREAM.md) (never dropping `SEC-*`/`BUG-*`/`CONC-*` guards). Only files listed as verbatim may be replaced as a whole.
4. Update the tag and commit SHA in both files, move files between the lists where that changed, and verify with `:terminal-emulator:testDebugUnitTest :app:testDebugUnitTest :terminal-emulator:lintDebug :app:lintDebug :app:assembleRelease`.
