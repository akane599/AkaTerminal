# Upstream Provenance (`:terminal-view`)

This Android library module vendors the Java terminal view widget from Termux
(`terminal-view`) verbatim alongside `:terminal-emulator`, eliminating the
mutable third-party JitPack dependency for stronger supply-chain integrity and
F-Droid build reproducibility.

## Upstream Base

| Field | Value |
| --- | --- |
| Upstream repository | https://github.com/termux/termux-app |
| Upstream subdirectory | `terminal-view/` |
| Synced release tag | `v0.118.3` |
| Exact commit SHA | `5b657c6adf4304e5198951ce815fe0205dcac29c` |
| License | GPL-3.0-only (GNU General Public License v3.0) |

## Vendored Files (Verbatim vs `v0.118.3`)

- `src/main/java/com/termux/view/GestureAndScaleRecognizer.java`
- `src/main/java/com/termux/view/TerminalRenderer.java`
- `src/main/java/com/termux/view/TerminalView.java`
- `src/main/java/com/termux/view/TerminalViewClient.java`
- `src/main/java/com/termux/view/textselection/CursorController.java`
- `src/main/java/com/termux/view/textselection/TextSelectionCursorController.java`
- `src/main/java/com/termux/view/textselection/TextSelectionHandleView.java`
- `src/main/res/drawable/text_select_handle_left_material.xml`
- `src/main/res/drawable/text_select_handle_right_material.xml`
- `src/main/res/values/strings.xml`

## Local Build Adaptation

- Replaced upstream Groovy `build.gradle` (JitPack / Maven publishing) and legacy `<manifest package="com.termux.view">` with Kotlin DSL `build.gradle.kts` declaring `namespace = "com.termux.view"`, `compileSdk = 36`, `minSdk = 26`, Java 17, `libs.androidx.annotation`, and `api(project(":terminal-emulator"))`.
- Added `ACTION_SELECT_LINE` / `selectLine()` (`Line` ActionMode item in `TextSelectionCursorController.java` + `select_line_text` in `strings.xml`) to expand an active selection to the full logical soft-wrapped line without leaving selection mode.
- Improved touch scrolling and redraw behavior in `TerminalView.java` for tmux and AI CLIs: sticky scrollback viewport during live streaming, `scrollToBottom()` on user input + `OnTopRowChangedListener`, 3-rows-per-wheel-tick mouse-tracking sensitivity, pixel-space `postOnAnimation` fling physics with cloned `MotionEvent` and immediate touch-down fling abort (without firing a spurious mouse click), and skipping cursor-blink invalidations during DECSET 2026 synchronized updates.
