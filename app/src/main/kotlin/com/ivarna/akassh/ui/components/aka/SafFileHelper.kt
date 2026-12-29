package com.ivarna.akassh.ui.components.aka

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Shared Storage Access Framework (SAF) helpers for launching document pickers safely,
 * reading bounded UTF-8 text streams without loading oversized or binary files into memory,
 * and querying sanitized display names.
 */
object SafFileHelper {

    /** Far beyond any real `~/.ssh/config`, while keeping accidentally picked media out of memory. */
    const val MAX_SSH_CONFIG_BYTES: Int = 1024 * 1024

    /** Far more than any private key needs, and small enough to display in a text field. */
    const val MAX_PRIVATE_KEY_BYTES: Int = 64 * 1024

    /** Upper bound for custom terminal font files copied into app storage. */
    const val MAX_FONT_BYTES: Long = 50L * 1024 * 1024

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
    fun queryDisplayName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index < 0 || cursor.isNull(index)) return null
            sanitizeDisplayName(cursor.getString(index))
        }
    } catch (_: Exception) {
        null
    }

    /** Strips directory prefixes, NUL bytes, and control characters from an untrusted display name. */
    internal fun sanitizeDisplayName(raw: String?): String? {
        if (raw.isNullOrEmpty() || '\u0000' in raw) return null
        val leaf = raw.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = leaf.filter { !it.isISOControl() }.trim()
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return null
        return cleaned
    }
}
