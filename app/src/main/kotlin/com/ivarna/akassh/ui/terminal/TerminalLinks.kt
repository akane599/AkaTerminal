package com.ivarna.akassh.ui.terminal

/**
 * Finds web links in terminal text (pure, JVM-tested).
 *
 * Only `http://`, `https://` and bare `www.` links: those are what a browser opens. `file://`
 * would throw FileUriExposedException on startActivity, and `ftp://` rarely has a handler.
 * Trailing sentence punctuation and closing brackets/quotes that have no opener inside the
 * link are trimmed, so `(see https://ubuntu.com).` yields `https://ubuntu.com`.
 */
object TerminalLinks {

    /**
     * Upper bound on accepted web URI length (normalized with `https://`). Well below Android's
     * ~1 MB Binder transaction limit so opening or displaying a link cannot crash or stall the UI.
     */
    internal const val MAX_URI_LENGTH = 8_192

    private val CANDIDATE = Regex("""(?i)(?:https?://|www\.)[^\s\p{Z}\p{Cc}\p{Cf}<>"'`|\u2500-\u257F]+""")
    private val TRAILING_PUNCTUATION = ".,;:!?"

    /** The link that covers [offset] in [text], or null, also on the punctuation trimmed off a link. */
    fun urlAt(text: String, offset: Int): String? {
        val match = CANDIDATE.findAll(text).firstOrNull { offset in it.range } ?: return null
        return clean(match.value)?.takeIf { offset < match.range.first + it.length }
    }

    /** First link in [text], or null. */
    fun urlIn(text: String): String? =
        CANDIDATE.findAll(text)
            .mapNotNull { clean(it.value) }
            .firstOrNull()

    /** Every distinct link in [text], in order of first appearance. */
    fun findAll(text: String): List<String> =
        CANDIDATE.findAll(text)
            .mapNotNull { clean(it.value) }
            .distinct()
            .toList()

    /** Up to [limit] most recent distinct links in [text], newest first. */
    fun findRecent(text: String, limit: Int): List<String> {
        if (limit <= 0) return emptyList()
        val recent = LinkedHashSet<String>(minOf(limit + 1, 256))
        for (match in CANDIDATE.findAll(text)) {
            val url = clean(match.value) ?: continue
            recent.remove(url)
            recent.add(url)
            if (recent.size > limit) {
                val oldest = recent.iterator()
                oldest.next()
                oldest.remove()
            }
        }
        return recent.toList().asReversed()
    }

    /**
     * The URI to hand to the browser: bare `www.` links get `https://`, and the scheme is
     * lowercased because Android matches intent schemes case-sensitively (`HTTPS://` finds no app).
     */
    fun toUri(url: String): String = when {
        url.startsWith("www.", ignoreCase = true) -> "https://$url"
        url.startsWith("https://", ignoreCase = true) -> "https://" + url.substring(8)
        url.startsWith("http://", ignoreCase = true) -> "http://" + url.substring(7)
        else -> url
    }

    /**
     * True if [text] contains any ASCII/Unicode whitespace (`\p{Z}`), control (`\p{Cc}`), or
     * format/BiDi (`\p{Cf}`, including supplementary tags) code point disallowed in web URIs.
     */
    internal fun hasDisallowedUriCodePoint(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (cp <= 0x20 || cp == 0x7F ||
                Character.isISOControl(cp) ||
                Character.isWhitespace(cp) ||
                Character.isSpaceChar(cp) ||
                Character.getType(cp) == Character.FORMAT.toInt()
            ) {
                return true
            }
            i += Character.charCount(cp)
        }
        return false
    }

    internal fun clean(candidate: String): String? {
        var end = candidate.length
        var parens = 0
        var brackets = 0
        var braces = 0
        for (i in 0 until end) {
            when (candidate[i]) {
                '(' -> parens++
                ')' -> parens--
                '[' -> brackets++
                ']' -> brackets--
                '{' -> braces++
                '}' -> braces--
            }
        }
        while (end > 0) {
            when (candidate[end - 1]) {
                in TRAILING_PUNCTUATION -> end--
                ')' -> if (parens < 0) { parens++; end-- } else break
                ']' -> if (brackets < 0) { brackets++; end-- } else break
                '}' -> if (braces < 0) { braces++; end-- } else break
                else -> break
            }
        }
        if (end == 0) return null
        val maxRawLength = if (candidate.startsWith("www.", ignoreCase = true)) {
            MAX_URI_LENGTH - "https://".length
        } else {
            MAX_URI_LENGTH
        }
        if (end > maxRawLength) return null
        val s = if (end == candidate.length) candidate else candidate.substring(0, end)
        if (hasDisallowedUriCodePoint(s)) return null
        return s.takeIf(::hasHost)
    }

    /** A host must follow the scheme (or `www.`): rejects `https://` and `www.` alone. */
    private fun hasHost(s: String): Boolean {
        val rest = when {
            s.startsWith("https://", ignoreCase = true) -> s.substring(8)
            s.startsWith("http://", ignoreCase = true) -> s.substring(7)
            s.startsWith("www.", ignoreCase = true) -> s.substring(4)
            else -> return false
        }
        return rest.isNotEmpty() && (rest[0].isLetterOrDigit() || rest[0] == '[')
    }
}
