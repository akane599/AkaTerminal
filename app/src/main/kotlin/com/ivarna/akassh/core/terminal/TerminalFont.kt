package com.ivarna.akassh.core.terminal

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import com.ivarna.akassh.core.utils.SafFileHelper
import com.ivarna.akassh.core.utils.TerminalPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * The terminal's typeface: the bundled JetBrainsMono Nerd Font, or a font file the user picked
 * in Terminal settings (copied into app storage, so the source can go away).
 */
object TerminalFont {

    private const val BUNDLED_ASSET = "fonts/font.ttf"
    private const val KEY_CUSTOM_NAME = "custom_font_name"

    /** Character widths compared by [isMonospace]: narrow, wide and punctuation glyphs. */
    const val PROBE_CHARS = "iWm.l0_"

    sealed interface ImportResult {
        data object Ok : ImportResult
        data object Unreadable : ImportResult
        data object NotMonospace : ImportResult
    }

    private val _generation = MutableStateFlow(0)

    /** Monotonically incremented whenever the configured terminal font changes via [import] or [reset]. */
    val generation: StateFlow<Int> = _generation.asStateFlow()

    @Volatile
    private var cachedTypeface: Typeface? = null

    private val commitLock = Any()
    private val operationGen = AtomicLong(0L)

    private fun customFile(ctx: Context) = File(ctx.applicationContext.filesDir, "terminal/font.ttf")

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(TerminalPreferences.PREFS_NAME, Context.MODE_PRIVATE)

    /** Display name of the picked font, or null when the bundled one is in use. */
    fun customName(ctx: Context): String? = synchronized(commitLock) {
        if (customFile(ctx).isFile) {
            prefs(ctx).getString(KEY_CUSTOM_NAME, null)
                ?.let(SafFileHelper::sanitizeDisplayName)
                ?.let { SafFileHelper.truncateCodePoints(it, SafFileHelper.MAX_DISPLAY_NAME_CHARS) }
                ?.trim()
                ?.takeIf { it.isNotBlank() && it != "." && it != ".." }
                ?: "font.ttf"
        } else {
            null
        }
    }

    /** Returns the already-loaded typeface without touching disk, or null if not yet loaded. */
    fun cached(): Typeface? = cachedTypeface

    /**
     * The typeface to draw with. Call off the main thread when [cached] is null (cold start or
     * after [reset]); warm calls return the cached instance directly without filesystem stat calls.
     * Same instance until the font changes, so callers can compare by identity before calling
     * TerminalView.setTypeface (which re-lays out the grid).
     */
    fun load(ctx: Context): Typeface {
        cachedTypeface?.let { return it }
        val appCtx = ctx.applicationContext
        val gen = operationGen.get()
        val file = customFile(appCtx)
        val loaded = (if (file.isFile) fromFile(file) else null) ?: bundled(appCtx)
        synchronized(commitLock) {
            cachedTypeface?.let { return it }
            if (operationGen.get() == gen) {
                cachedTypeface = loaded
                return loaded
            }
        }
        return load(appCtx)
    }

    private fun bundled(ctx: Context): Typeface =
        runCatching { Typeface.createFromAsset(ctx.assets, BUNDLED_ASSET) }.getOrDefault(Typeface.MONOSPACE)

    /** Null when Android can't parse the file or the font isn't monospace. */
    private fun fromFile(file: File): Typeface? =
        runCatching { Typeface.Builder(file).build() }.getOrNull()?.takeIf(::isMonospaceTypeface)

    private fun isMonospaceTypeface(typeface: Typeface): Boolean {
        val paint = Paint().apply {
            this.typeface = typeface
            textSize = 48f
        }
        return isMonospace(FloatArray(PROBE_CHARS.length) { paint.measureText(PROBE_CHARS, it, it + 1) })
    }

    /** True when every width is within 1 % of the first (a terminal grid needs one cell width). */
    fun isMonospace(widths: FloatArray): Boolean {
        if (widths.isEmpty()) return false
        val first = widths[0]
        if (first <= 0f) return false
        return widths.all { kotlin.math.abs(it - first) <= first * 0.01f }
    }

    /** Copies [uri] in and validates it; call off the main thread. Keeps the old font on failure. */
    fun import(ctx: Context, uri: Uri, isCancelled: () -> Boolean = { false }): ImportResult {
        val appCtx = ctx.applicationContext
        val target = customFile(appCtx)
        var resolvedName: String? = null
        return importStreamWithTypeface(
            target = target,
            openStream = { appCtx.contentResolver.openInputStream(uri) },
            validate = { staging ->
                val typeface = runCatching { Typeface.Builder(staging).build() }.getOrNull()
                    ?: return@importStreamWithTypeface ImportResult.Unreadable to null
                if (isMonospaceTypeface(typeface)) {
                    ImportResult.Ok to typeface
                } else {
                    ImportResult.NotMonospace to null
                }
            },
            beforeCommit = {
                resolvedName = SafFileHelper.queryDisplayName(appCtx, uri)
                    ?.let { SafFileHelper.truncateCodePoints(it, SafFileHelper.MAX_DISPLAY_NAME_CHARS) }
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && it != "." && it != ".." }
            },
            onCommit = {
                val editor = prefs(appCtx).edit()
                val name = resolvedName
                if (name != null) {
                    editor.putString(KEY_CUSTOM_NAME, name)
                } else {
                    editor.remove(KEY_CUSTOM_NAME)
                }
                editor.apply()
            },
            isCancelled = isCancelled,
        )
    }

    internal fun importStream(
        target: File,
        openStream: () -> InputStream?,
        validate: (File) -> ImportResult,
        onCommit: () -> Unit,
        isCancelled: () -> Boolean = { false },
    ): ImportResult = importStreamWithTypeface(
        target = target,
        openStream = openStream,
        validate = { file -> validate(file) to null },
        onCommit = onCommit,
        isCancelled = isCancelled,
    )

    internal fun importStreamWithTypeface(
        target: File,
        openStream: () -> InputStream?,
        validate: (File) -> Pair<ImportResult, Typeface?>,
        beforeCommit: () -> Unit = {},
        onCommit: () -> Unit,
        isCancelled: () -> Boolean = { false },
    ): ImportResult {
        val gen = operationGen.incrementAndGet()
        val dir = target.parentFile ?: return ImportResult.Unreadable
        dir.mkdirs()
        var staging: File? = null
        try {
            if (isCancelled() || operationGen.get() != gen) return ImportResult.Unreadable
            val temp = File.createTempFile("font-", ".new", dir)
            staging = temp
            val copied = openStream()?.use { input ->
                temp.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        if (isCancelled() || operationGen.get() != gen) return ImportResult.Unreadable
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > SafFileHelper.MAX_FONT_BYTES) return ImportResult.Unreadable
                        out.write(buffer, 0, n)
                    }
                }
                true
            } ?: false
            if (!copied || temp.length() == 0L) return ImportResult.Unreadable
            if (isCancelled() || operationGen.get() != gen) return ImportResult.Unreadable
            val (validation, typeface) = validate(temp)
            if (validation != ImportResult.Ok) return validation
            if (isCancelled() || operationGen.get() != gen) return ImportResult.Unreadable
            beforeCommit()
            synchronized(commitLock) {
                if (isCancelled() || operationGen.get() != gen) return ImportResult.Unreadable
                if (!temp.renameTo(target)) return ImportResult.Unreadable
                cachedTypeface = typeface
                onCommit()
                _generation.value += 1
            }
            return ImportResult.Ok
        } catch (_: Exception) {
            return ImportResult.Unreadable
        } finally {
            staging?.delete()
        }
    }

    /** Back to the bundled JetBrainsMono Nerd Font. */
    fun reset(ctx: Context) {
        val appCtx = ctx.applicationContext
        resetTarget(customFile(appCtx)) {
            prefs(appCtx).edit().remove(KEY_CUSTOM_NAME).apply()
        }
    }

    internal fun resetTarget(target: File, onReset: () -> Unit) {
        synchronized(commitLock) {
            operationGen.incrementAndGet()
            target.delete()
            cachedTypeface = null
            onReset()
            _generation.value += 1
        }
    }
}
