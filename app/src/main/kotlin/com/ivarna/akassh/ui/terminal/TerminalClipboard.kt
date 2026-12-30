package com.ivarna.akassh.ui.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Toast
import com.ivarna.akassh.R
import com.termux.terminal.TerminalBuffer
import com.termux.terminal.TerminalRow
import com.termux.terminal.TerminalSession
import com.termux.terminal.TextStyle
import com.termux.terminal.WcWidth
import com.termux.view.TerminalView

/** What a Paste request did, so the caller can say why nothing happened. */
enum class PasteResult { PASTED, EMPTY, NO_SESSION }

/**
 * Clipboard, link and transcript actions for the embedded [TerminalView].
 *
 * Pasting always goes through [TerminalSession.onPasteTextFromClipboard], i.e. the
 * session's client, which feeds `TerminalEmulator.paste` (bracketed paste
 * when the program asked for it; ESC and C1 controls stripped).
 */
object TerminalClipboard {

    /** Android 13+ shows its own "copied" confirmation; an app toast on top would double it. */
    internal fun systemConfirmsCopy(sdk: Int): Boolean = sdk >= Build.VERSION_CODES.TIRAMISU

    /**
     * Clipboard and share intents travel through Binder (about 1 MB per call): keep the newest
     * output, well under it. A full 10 000-row scrollback can be several times larger.
     */
    internal const val SHARE_LIMIT_CHARS = 100_000

    internal fun tailForShare(text: String, limit: Int = SHARE_LIMIT_CHARS): String =
        if (text.length <= limit) text else text.takeLast(limit)

    /** True for Ctrl+Shift+V and a keyboard's dedicated Paste key. */
    internal fun isPasteShortcut(keyCode: Int, ctrl: Boolean, shift: Boolean): Boolean =
        keyCode == KeyEvent.KEYCODE_PASTE || (ctrl && shift && keyCode == KeyEvent.KEYCODE_V)

    private fun clipboard(ctx: Context): ClipboardManager? =
        ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    fun hasText(ctx: Context): Boolean = runCatching {
        val cm = clipboard(ctx) ?: return false
        cm.hasPrimaryClip() && cm.primaryClipDescription?.let {
            it.hasMimeType("text/*") || it.hasMimeType("text/uri-list")
        } != false
    }.getOrDefault(false)

    fun paste(view: TerminalView?): PasteResult {
        val session = view?.currentSession ?: return PasteResult.NO_SESSION
        if (!hasText(view.context)) return PasteResult.EMPTY
        session.onPasteTextFromClipboard()
        return PasteResult.PASTED
    }

    /** [paste] with a short message when there was nothing to paste. */
    fun pasteWithFeedback(view: TerminalView?, ctx: Context) {
        if (paste(view) == PasteResult.EMPTY) {
            Toast.makeText(ctx, R.string.terminal_clipboard_empty, Toast.LENGTH_SHORT).show()
        }
    }

    /** Copies [text]; says so below Android 13, and always says when the copy failed. */
    fun copy(ctx: Context, text: String, @androidx.annotation.StringRes confirmation: Int) {
        val ok = runCatching {
            clipboard(ctx)?.setPrimaryClip(ClipData.newPlainText("terminal", text)) != null
        }.getOrDefault(false)
        when {
            !ok -> Toast.makeText(ctx, R.string.terminal_copy_failed, Toast.LENGTH_SHORT).show()
            !systemConfirmsCopy(Build.VERSION.SDK_INT) ->
                Toast.makeText(ctx, confirmation, Toast.LENGTH_SHORT).show()
        }
    }

    /** Maximum distinct recent links shown by "Open a link…". */
    internal const val MAX_LINKS = 200

    /** The whole scrollback plus screen of [view]'s session, trailing blank lines trimmed. */
    fun transcript(view: TerminalView?): String? =
        runCatching { view?.currentSession?.emulator?.screen?.transcriptText?.trimEnd() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }

    /** Zero-allocation check for whether [view]'s terminal buffer contains any non-whitespace text. */
    internal fun hasTranscript(view: TerminalView?): Boolean = runCatching {
        val screen = view?.currentSession?.emulator?.screen ?: return false
        hasTranscript(screen)
    }.getOrDefault(false)

    internal fun hasTranscript(screen: TerminalBuffer): Boolean {
        val activeTranscript = screen.activeTranscriptRows
        val screenRows = screen.activeRows - activeTranscript
        for (row in (screenRows - 1) downTo -activeTranscript) {
            val line = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row))
            val text = line.mText
            val used = line.spaceUsed
            for (i in 0 until used) {
                if (!text[i].isWhitespace()) return true
            }
        }
        return false
    }

    /**
     * Snapshots [view]'s scrollback + screen with wrapped/full lines joined and SGR 8 invisible
     * cells replaced by `' '`. Must run on the main thread (owner of [TerminalBuffer]); pass the
     * snapshot to [linksFromTranscript] on a background dispatcher.
     */
    internal fun visibleTranscript(view: TerminalView?): String? = runCatching {
        val screen = view?.currentSession?.emulator?.screen ?: return null
        visibleTranscriptWithFullLinesJoined(screen)
    }.getOrNull()

    /** Extracts up to [limit] most recent distinct links from [text], newest first. Safe off main thread. */
    internal fun linksFromTranscript(text: String, limit: Int = MAX_LINKS): List<String> =
        TerminalLinks.findRecent(text, limit)

    /** Links in the session's visible output, newest first (capped at [MAX_LINKS]). */
    fun links(view: TerminalView?): List<String> {
        val text = visibleTranscript(view) ?: return emptyList()
        return linksFromTranscript(text)
    }

    internal fun links(screen: TerminalBuffer, limit: Int = MAX_LINKS): List<String> =
        linksFromTranscript(visibleTranscriptWithFullLinesJoined(screen), limit)

    /** The link under a tap, if any (see the [linkAt] overload for the cell rules). */
    fun linkAt(view: TerminalView, event: MotionEvent): String? = runCatching {
        val screen = view.currentSession?.emulator?.screen ?: return null
        val (column, row) = view.getColumnAndRow(event, true).let { it[0] to it[1] }
        linkAt(screen, column, row)
    }.getOrNull()

    /**
     * The link in the word at [column], [row] of [screen]; [row] is relative to the scroll, as
     * TerminalView reports it (negative in the scrollback). The word spans every row of a
     * soft-wrapped line, also rows that have scrolled into the scrollback, so a long URL broken
     * across rows opens whole whichever of its rows is tapped. Any SGR 8 invisible cell is treated
     * as a space separator so hidden text cannot trigger or alter a tapped link.
     */
    internal fun linkAt(screen: TerminalBuffer, column: Int, row: Int): String? {
        val word = visibleWordAtLocation(screen, column, row)
        if (word.isEmpty()) return null
        return TerminalLinks.urlIn(word)
    }

    private fun isInvisibleStyle(style: Long): Boolean =
        (TextStyle.decodeEffect(style) and TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) != 0

    private fun appendVisibleRow(line: TerminalRow, out: StringBuilder): Int {
        val text = line.mText
        val spaceUsed = line.spaceUsed
        var col = 0
        var i = 0
        var currentInvisible = false
        var lastNonSpace = -1
        while (i < spaceUsed) {
            val cp = Character.codePointAt(text, i)
            val charCount = Character.charCount(cp)
            val width = WcWidth.width(cp)
            if (width > 0) {
                currentInvisible = isInvisibleStyle(line.getStyle(col))
                if (currentInvisible) {
                    out.append(' ')
                } else {
                    out.append(text, i, charCount)
                    if (cp != ' '.code) lastNonSpace = out.length - 1
                }
                col += width
            } else if (!currentInvisible) {
                out.append(text, i, charCount)
                if (cp != ' '.code) lastNonSpace = out.length - 1
            }
            i += charCount
        }
        return lastNonSpace
    }

    private fun rowJoinsNext(screen: TerminalBuffer, row: Int): Boolean {
        val line = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row))
        if (screen.getLineWrap(row)) return true
        val text = line.mText
        val spaceUsed = line.spaceUsed
        if (spaceUsed <= 0 || text[spaceUsed - 1] == ' ') return false
        var col = 0
        var i = 0
        var lastCellInvisible = false
        while (i < spaceUsed) {
            val cp = Character.codePointAt(text, i)
            val width = WcWidth.width(cp)
            if (width > 0) {
                lastCellInvisible = isInvisibleStyle(line.getStyle(col))
                col += width
            }
            i += Character.charCount(cp)
        }
        return !lastCellInvisible
    }

    internal fun visibleTranscriptWithFullLinesJoined(screen: TerminalBuffer): String {
        val activeTranscript = screen.activeTranscriptRows
        val screenRows = screen.activeRows - activeTranscript
        val startRow = -activeTranscript
        val endRow = screenRows - 1
        if (startRow > endRow) return ""

        val builder = StringBuilder()
        val rowBuf = StringBuilder()
        for (row in startRow..endRow) {
            val line = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row))
            val rowLineWrap = screen.getLineWrap(row)
            rowBuf.setLength(0)
            val lastVisibleNonSpace = appendVisibleRow(line, rowBuf)
            val lineFillsWidth = lastVisibleNonSpace != -1 && lastVisibleNonSpace == rowBuf.length - 1
            if (rowLineWrap) {
                builder.append(rowBuf)
            } else if (lastVisibleNonSpace != -1) {
                builder.append(rowBuf, 0, lastVisibleNonSpace + 1)
            }
            if (!rowLineWrap && !lineFillsWidth && row < endRow) {
                builder.append('\n')
            }
        }
        return builder.toString().trim()
    }

    internal fun visibleWordAtLocation(screen: TerminalBuffer, column: Int, row: Int): String {
        val activeTranscript = screen.activeTranscriptRows
        val screenRows = screen.activeRows - activeTranscript
        if (column < 0 || row < -activeTranscript || row >= screenRows) return ""

        val targetLine = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row))
        var targetFound = false
        run {
            val text = targetLine.mText
            val spaceUsed = targetLine.spaceUsed
            var col = 0
            var i = 0
            while (i < spaceUsed) {
                val cp = Character.codePointAt(text, i)
                val width = WcWidth.width(cp)
                if (width > 0) {
                    if (column in col until (col + width)) {
                        if (isInvisibleStyle(targetLine.getStyle(col))) return ""
                        targetFound = true
                        break
                    }
                    col += width
                }
                i += Character.charCount(cp)
            }
        }
        if (!targetFound) return ""

        var y1 = row
        var y2 = row
        while (y1 > -activeTranscript && rowJoinsNext(screen, y1 - 1)) y1--
        while (y2 < screenRows - 1 && rowJoinsNext(screen, y2)) y2++

        val builder = StringBuilder()
        var textOffset = -1
        for (r in y1..y2) {
            val line = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(r))
            val text = line.mText
            val spaceUsed = line.spaceUsed
            var col = 0
            var i = 0
            var currentInvisible = false
            while (i < spaceUsed) {
                val cp = Character.codePointAt(text, i)
                val charCount = Character.charCount(cp)
                val width = WcWidth.width(cp)
                if (width > 0) {
                    if (r == row && column in col until (col + width)) {
                        textOffset = builder.length
                    }
                    currentInvisible = isInvisibleStyle(line.getStyle(col))
                    if (currentInvisible) {
                        builder.append(' ')
                    } else {
                        builder.append(text, i, charCount)
                    }
                    col += width
                } else if (!currentInvisible) {
                    builder.append(text, i, charCount)
                }
                i += charCount
            }
        }
        if (textOffset < 0 || textOffset >= builder.length) return ""
        val x1 = builder.lastIndexOf(' ', textOffset)
        val x2 = builder.indexOf(' ', textOffset).let { if (it == -1) builder.length else it }
        if (x1 == x2) return ""
        return builder.substring(x1 + 1, x2)
    }

    internal const val MAX_URI_LENGTH = TerminalLinks.MAX_URI_LENGTH

    /** Normalizes [url] and accepts only `http://` or `https://` URIs with a host (defense in depth). */
    internal fun validatedWebUri(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_URI_LENGTH) return null
        val normalized = TerminalLinks.toUri(trimmed)
        if (normalized.length > MAX_URI_LENGTH) return null
        val lower = normalized.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
        if (TerminalLinks.hasDisallowedUriCodePoint(normalized)) return null
        val rest = normalized.substringAfter("://")
        if (rest.isEmpty() || !(rest[0].isLetterOrDigit() || rest[0] == '[')) return null
        return normalized
    }

    /** Opens [url] in the default browser; false (with a message) when nothing can open it. */
    fun openLink(ctx: Context, url: String): Boolean {
        val safeUri = validatedWebUri(url) ?: return false
        val parsed = Uri.parse(safeUri)
        if (parsed?.scheme !in setOf("http", "https")) return false
        val intent = Intent(Intent.ACTION_VIEW, parsed)
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            true
        } catch (_: RuntimeException) {
            // Covers ActivityNotFoundException, SecurityException, and Binder failures
            // (e.g. TransactionTooLargeException wrapped in RuntimeException by Instrumentation).
            Toast.makeText(ctx, R.string.terminal_link_no_app, Toast.LENGTH_SHORT).show()
            false
        }
    }

    fun share(ctx: Context, text: String) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, tailForShare(text))
        val chooser = Intent.createChooser(send, ctx.getString(R.string.terminal_share_title))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(chooser) }
    }

    /**
     * The menu behind the selection toolbar's "More…" (TerminalView calls showContextMenu()
     * after ending the selection). Without a listener that button did nothing.
     */
    fun installContextMenu(view: TerminalView, onShowLinks: () -> Unit) {
        view.setOnCreateContextMenuListener { menu, v, _ ->
            val tv = v as TerminalView
            val ctx = tv.context
            menu.add(R.string.terminal_menu_paste).apply {
                isEnabled = hasText(ctx)
                setOnMenuItemClickListener { pasteWithFeedback(tv, ctx); true }
            }
            menu.add(R.string.terminal_menu_links).setOnMenuItemClickListener {
                onShowLinks()
                true
            }
            val hasOutput = hasTranscript(tv)
            menu.add(R.string.terminal_menu_copy_all).apply {
                isEnabled = hasOutput
                setOnMenuItemClickListener {
                    transcript(tv)?.let { copy(ctx, tailForShare(it), R.string.terminal_output_copied) }
                    true
                }
            }
            menu.add(R.string.terminal_menu_share).apply {
                isEnabled = hasOutput
                setOnMenuItemClickListener {
                    transcript(tv)?.let { share(ctx, it) }
                    true
                }
            }
        }
    }
}
