package com.ivarna.akassh.core.utils

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/** Metadata queried from a SAF document provider via [SafFileHelper.queryDisplayNameAndSize]. */
data class SafFileMetadata(
    val displayName: String?,
    val sizeBytes: Long,
)

/**
 * Shared Storage Access Framework (SAF) helpers for launching document pickers safely,
 * reading bounded UTF-8 text streams without loading oversized or binary files into memory,
 * and querying sanitized display names and sizes.
 */
object SafFileHelper {

    /** Far beyond any real `~/.ssh/config`, while keeping accidentally picked media out of memory. */
    const val MAX_SSH_CONFIG_BYTES: Int = 1024 * 1024

    /** Far more than any private key needs, and small enough to display in a text field. */
    const val MAX_PRIVATE_KEY_BYTES: Int = 64 * 1024

    /** Upper bound for custom terminal font files copied into app storage. */
    const val MAX_FONT_BYTES: Long = 50L * 1024 * 1024

    /** Upper bound for persisted/displayed SAF filenames. */
    const val MAX_DISPLAY_NAME_CHARS: Int = 255

    private const val READ_CHUNK_BYTES: Int = 8 * 1024

    /**
     * Launches a SAF document picker via [launch], catching [ActivityNotFoundException] when
     * the device or profile has no document provider UI. Unexpected exceptions propagate.
     *
     * @return `true` when [launch] completed normally, `false` when [ActivityNotFoundException] was caught.
     */
    fun launchSafPicker(
        launch: () -> Unit,
        onActivityNotFound: () -> Unit,
    ): Boolean = try {
        launch()
        true
    } catch (_: ActivityNotFoundException) {
        onActivityNotFound()
        false
    }

    /**
     * Reads at most [maxBytes] from [input] and decodes the payload as strict UTF-8 text.
     *
     * Returns `null` if:
     * - the stream yields more than [maxBytes] bytes,
     * - the payload contains any NUL byte (`0x00`),
     * - the payload is not valid UTF-8, or
     * - an [IOException] occurs while reading.
     */
    fun readBoundedUtf8Text(input: InputStream, maxBytes: Int): String? {
        require(maxBytes >= 0) { "maxBytes must be non-negative" }
        val initialCapacity = minOf(maxBytes, READ_CHUNK_BYTES)
        val chunk = ByteArray(minOf(maxBytes.coerceAtLeast(1), READ_CHUNK_BYTES))
        val out = ByteArrayOutputStream(initialCapacity)
        var total = 0
        try {
            while (total <= maxBytes) {
                val remainingWithSentinel = (maxBytes.toLong() - total.toLong()) + 1L
                val toRead = minOf(chunk.size.toLong(), remainingWithSentinel).toInt()
                val count = input.read(chunk, 0, toRead)
                if (count < 0) break
                if (count == 0) continue
                total += count
                if (total > maxBytes) return null
                for (i in 0 until count) {
                    if (chunk[i] == 0.toByte()) return null
                }
                out.write(chunk, 0, count)
            }
        } catch (_: IOException) {
            return null
        }
        return try {
            out.toByteArray().decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /**
     * Opens [uri] through [context]'s `ContentResolver` and reads it with [readBoundedUtf8Text].
     * Returns `null` if the provider cannot open the stream, throws, or the content is invalid.
     */
    fun readBoundedUtf8Text(context: Context, uri: Uri, maxBytes: Int): String? = try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            readBoundedUtf8Text(input, maxBytes)
        }
    } catch (_: Exception) {
        // Besides I/O errors, content providers can throw SecurityException or provider-specific errors.
        null
    }

    /**
     * Queries [OpenableColumns.DISPLAY_NAME] for [uri] using `getColumnIndex` and returns a
     * sanitized leaf file name, or `null` if unavailable or invalid.
     */
    fun queryDisplayName(context: Context, uri: Uri): String? =
        queryDisplayName(context.contentResolver, uri)

    /**
     * Queries [OpenableColumns.DISPLAY_NAME] for [uri] via [resolver] using `getColumnIndex` and
     * returns a sanitized leaf file name, or `null` if unavailable or invalid.
     */
    fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? = try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index < 0 || cursor.isNull(index)) return null
            sanitizeDisplayName(cursor.getString(index))
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Queries [OpenableColumns.DISPLAY_NAME] and [OpenableColumns.SIZE] for [uri] using
     * `getColumnIndex` and null guards. Returns a sanitized leaf display name (or `null`) and a
     * non-negative byte size (or `-1L` when unavailable).
     */
    fun queryDisplayNameAndSize(resolver: ContentResolver, uri: Uri): SafFileMetadata {
        var name: String? = null
        var size = -1L
        try {
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            resolver.query(uri, columns, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                        name = sanitizeDisplayName(cursor.getString(nameIndex))
                    }
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        size = cursor.getLong(sizeIndex).takeIf { it >= 0L } ?: -1L
                    }
                }
            }
        } catch (_: Exception) {
            // Content providers can throw SecurityException or provider-specific errors.
        }
        return SafFileMetadata(displayName = name, sizeBytes = size)
    }

    /**
     * True when [codePoint] is an ISO control character, a Unicode format/BiDi character
     * (`\p{Cf}`), or a Unicode line/paragraph separator.
     */
    internal fun isDisallowedNameCodePoint(codePoint: Int): Boolean {
        if (Character.isISOControl(codePoint)) return true
        return when (Character.getType(codePoint).toByte()) {
            Character.FORMAT,
            Character.LINE_SEPARATOR,
            Character.PARAGRAPH_SEPARATOR,
            -> true
            else -> false
        }
    }

    /** True when [value] contains any code point rejected by [isDisallowedNameCodePoint]. */
    internal fun containsDisallowedNameChars(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            if (isDisallowedNameCodePoint(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    /** Truncates [value] to at most [maxChars] UTF-16 code units without splitting a surrogate pair. */
    internal fun truncateCodePoints(value: String, maxChars: Int): String {
        require(maxChars >= 0) { "maxChars must be non-negative" }
        if (value.length <= maxChars) return value
        val end = if (maxChars > 0 && value[maxChars - 1].isHighSurrogate()) maxChars - 1 else maxChars
        return value.substring(0, end)
    }

    /** Strips directory prefixes, NUL bytes, ISO control chars, and Unicode BiDi/format chars. */
    internal fun sanitizeDisplayName(raw: String?): String? {
        if (raw.isNullOrEmpty() || '\u0000' in raw) return null
        val leaf = raw.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = buildString(leaf.length) {
            var i = 0
            while (i < leaf.length) {
                val cp = leaf.codePointAt(i)
                val count = Character.charCount(cp)
                if (!isDisallowedNameCodePoint(cp)) {
                    append(leaf, i, i + count)
                }
                i += count
            }
        }.trim()
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return null
        return cleaned
    }
}
