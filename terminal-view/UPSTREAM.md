# Upstream Provenance & Local Patches (`:terminal-view`)

This Android library module vendors the Java terminal view widget from Termux
(`terminal-view`) alongside `:terminal-emulator`, eliminating the mutable
third-party JitPack dependency for stronger supply-chain integrity and F-Droid
build reproducibility. The files under *Local AkaSSH Patches* are not verbatim and
must be merged by hand when syncing; the rest are.

## Upstream Base

| Field | Value |
| --- | --- |
| Upstream repository | https://github.com/termux/termux-app |
| Upstream subdirectory | `terminal-view/` |
| Synced release tag | `v0.118.3` |
| Exact commit SHA | `5b657c6adf4304e5198951ce815fe0205dcac29c` |
| License | GPL-3.0-only (GNU General Public License v3.0) |

## Upstream Files Kept Verbatim (Unmodified vs `v0.118.3`)

- `src/main/java/com/termux/view/TerminalViewClient.java`
- `src/main/java/com/termux/view/textselection/CursorController.java`
- `src/main/res/drawable/text_select_handle_left_material.xml`
- `src/main/res/drawable/text_select_handle_right_material.xml`

## Local Build Adaptation

- Replaced upstream Groovy `build.gradle` (JitPack / Maven publishing) and legacy `<manifest package="com.termux.view">` with Kotlin DSL `build.gradle.kts` declaring `namespace = "com.termux.view"`, `compileSdk = 36`, `minSdk = 26`, Java 17, `libs.androidx.annotation`, and `api(project(":terminal-emulator"))`.

## Local AkaSSH Patches Maintained on Top of `v0.118.3`

- **`src/main/res/values/strings.xml`**: `select_line_text`, the label of the `Line` action.
- **`src/main/java/com/termux/view/textselection/TextSelectionCursorController.java`**:
  - `ACTION_SELECT_LINE` / `selectLine()` expands a selection to the whole soft-wrapped line without leaving selection mode.
  - The toolbar's Paste goes through `TerminalView.pasteFromClipboard()`.
  - A forced end takes effect at once; upstream ignores every end within 300 ms of the long press.
  - The end handle maps back to the column before it, so grabbing a handle moves nothing (`view-1`, audit 2027-01-01).
  - A dragged handle passes zero-width characters, and an end on either cell of a wide character takes it whole (`view-3`, `buffer-1`).
  - A long press on a space selects only the space, not the words on both sides (`view-11`).
- **`src/main/java/com/termux/view/GestureAndScaleRecognizer.java`**: no `onUp` after a second finger came down, so a pinch sends no click (`view-5`, 2027-01-01).
- **`src/main/java/com/termux/view/TerminalRenderer.java`**: paints the default background itself, also one a program set with OSC 11 (`view-7`, 2027-01-01), and measures a character together with its combining ones, so that the text after an emoji with U+FE0F stays in its cells (`view-14`, 2027-01-01).
- **`src/main/java/com/termux/view/textselection/TextSelectionHandleView.java`**: no fixed touch offset below the finger, which moved a grabbed handle up a row (`view-1`).
- **`src/main/java/com/termux/view/TerminalView.java`**:

| Area | Patch | Audit ID (2026-12-30, second audit) |
| --- | --- | --- |
| Viewport | Sticky scrollback while output streams; `scrollToBottom()`, `OnTopRowChangedListener`; every user input returns to the live screen through `beforeUserInput()`, which also counts it (`TerminalSession.noteUserInput()`, as do mouse reports and scroll keys) | `ARCH-001` |
| Keyboard | Half of a surrogate pair from a keyboard is sent as U+FFFD instead of crashing or swallowing the next character | open item of `view` (2027-01-01) |
| Keyboard | A bare modifier key (Shift, Ctrl, ...) leaves the modifiers latched in the extra keys for the next key | open item of `view` (2027-01-01) |
| Paste | Public `pasteFromClipboard()` for every paste action; the middle mouse button pastes once per click; text with a control character that a keyboard commits as a block is pasted, not typed | `ARCH-001`, `SEC-002`, `SEC-006` |
| Drawing | `onDraw` stays inside the rows that exist after a resize or buffer switch; no cursor-blink redraw during a DECSET 2026 block | `BUG-006` |
| Scrolling | 3 rows per wheel tick with mouse tracking; `postOnAnimation` flings in pixels with a cloned `MotionEvent`, also in the alternate buffer; the touch that stops a fling is not a tap, also where a view on top gets it (`stopFling()`); a tap after a cancelled swipe is | `BUG-009`, `BUG-031`, `BUG-023` |
| Selection | Ends on a change of the session or grid and when its text is gone | `BUG-019`, `BUG-022` |
| Mouse | A tilt wheel doesn't scroll down; Shift+PgUp/PgDn with mouse tracking sends a page of wheel ticks, not one per row | `view-10` (2027-01-01) |
| Mouse | A wheel report is sent where the pointer is, not where the first wheel turn was | `view-6` (2027-01-01) |
| Mouse | What a mouse gesture does is decided once on its press: a middle click pastes and a right click opens the menu with nothing sent to the program; only a primary-button drag is reported, with every move once and no fling, long-press selection or stray release; a button-less touchpad scroll scrolls | `view-2`, `view-4`, `view-9`, `view-13` (2027-01-01) |
| Selection | `getCursorX`/`getCursorY` take the cell edge nearest to a handle, also in scrollback | `view-1` (2027-01-01) |
| Accessibility | The spoken text leaves out hidden (SGR 8) cells | `ARCH-002` |
| Accessibility | The spoken text follows a screen reader turned on later and a scroll into the history | `view-12` (2027-01-01) |

Tests for these are in `:app` (`TerminalScrollRobolectricTest`, `TerminalSelectLineRobolectricTest`, `TerminalImeRobolectricTest`, `TerminalDefaultColorsTest`), as this module has none of its own.

To sync, follow the steps in [`:terminal-emulator`](../terminal-emulator/UPSTREAM.md#re-syncing-with-future-upstream-releases), for both modules at once.
