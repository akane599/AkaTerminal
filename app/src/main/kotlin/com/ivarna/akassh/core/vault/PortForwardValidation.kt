package com.ivarna.akassh.core.vault

/**
 * Canonical validation and loopback classification for TCP port-forward rules (`-L`, `-R`, `-D`).
 *
 * Shared across `core/vault` (`SshConfigParser`), `core/tunnel` (`JschForwarder`), and `ui/screens`
 * (`TunnelsScreen`, `SshConfigImportDialog`) so bind exposure checks, ephemeral port `0` rules,
 * and host/bind address validation stay consistent everywhere.
 */
object PortForwardValidation {

    const val DEFAULT_LOOPBACK = "127.0.0.1"
    const val ALL_INTERFACES = "0.0.0.0"
    const val MIN_PORT = 1
    const val MAX_PORT = 65535
    const val MAX_ADDRESS_LENGTH = 255

    private val IPV6 = Regex("[0-9a-fA-F:.]+(%[^\\s\\[\\]]+)?")

    /**
     * True when [address] refers exclusively to loopback (`""`, `localhost`, IPv4 `127.0.0.0/8`
     * with four valid decimal octets, or IPv6 loopback such as `::1`, `[::1]`, `0:0:0:0:0:0:0:1`).
     *
     * Non-IPv4 hostnames starting with `"127."` (e.g. `127.example.com`) return `false`.
     */
    fun isLoopbackBindAddress(address: String): Boolean {
        val trimmed = address.trim()
        if (trimmed.isEmpty()) return true
        val lower = trimmed.lowercase()
        if (lower == "localhost") return true
        if (lower.startsWith("[")) {
            return lower.endsWith("]") && isIpv6Loopback(lower.substring(1, lower.length - 1))
        }
        if (':' in lower) return isIpv6Loopback(lower)
        return isIpv4Loopback(lower)
    }

    /**
     * True when [bindAddress] exposes the listening socket beyond loopback for [direction].
     *
     * An empty bind address defaults to `127.0.0.1` for local/dynamic forwards (loopback), while
     * for remote forwards it defers to the SSH server's bind policy (treated as potentially exposed).
     */
    fun isNonLoopbackBind(bindAddress: String, direction: ForwardDirection): Boolean {
        val trimmed = bindAddress.trim()
        if (trimmed.isEmpty()) return direction == ForwardDirection.REMOTE
        return !isLoopbackBindAddress(trimmed)
    }

    /** Local (`-L`) and dynamic (`-D`) listen ports allow `0` (ephemeral); remote (`-R`) does not. */
    fun allowsEphemeralListenPort(direction: ForwardDirection): Boolean =
        direction != ForwardDirection.REMOTE

    fun isValidPort(port: Int, allowEphemeral: Boolean = false): Boolean =
        port in (if (allowEphemeral) 0 else MIN_PORT)..MAX_PORT

    /** Parses ASCII-only decimal port strings in `1..65535` (or `0..65535` when [allowEphemeral]). */
    fun parsePort(text: String, allowEphemeral: Boolean = false): Int? =
        text.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }
            ?.toIntOrNull()
            ?.takeIf { isValidPort(it, allowEphemeral) }

    fun portError(text: String, allowEphemeral: Boolean): String? = when {
        text.isBlank() -> "Enter a port"
        parsePort(text.trim(), allowEphemeral) != null -> null
        allowEphemeral -> "Use 1 to 65535, or 0 for any free port"
        else -> "Use 1 to 65535"
    }

    fun requirePort(port: Int, name: String, allowEphemeral: Boolean = false) {
        val min = if (allowEphemeral) 0 else MIN_PORT
        require(isValidPort(port, allowEphemeral)) {
            "The $name port has to be between $min and $MAX_PORT"
        }
    }

    /** True when [hostname] is a syntactically safe unbracketed hostname, IPv4, or bare IPv6 address. */
    fun isValidHostname(hostname: String): Boolean {
        if (hostname.isEmpty() || hostname.length > MAX_ADDRESS_LENGTH) return false
        if (hostname.startsWith("-")) return false
        if (containsUnsafeDisplayCodePoint(hostname)) return false
        if (hostname.any { it.isWhitespace() || it == '/' || it == '@' }) return false
        val isBareIpv6 = hostname.count { it == ':' } > 1
        return if (isBareIpv6) {
            IPV6.matches(hostname)
        } else {
            hostname.none { it in "[]:" }
        }
    }

    fun bindAddressError(text: String, isRequired: Boolean = true): String? =
        addressError(text, isRequired = isRequired, allowWildcard = true)

    fun targetHostError(text: String): String? =
        addressError(text, isRequired = true, allowWildcard = false)

    fun isValidBindAddress(address: String, allowBlank: Boolean = false): Boolean =
        bindAddressError(address, isRequired = !allowBlank) == null

    fun isValidTargetHost(host: String): Boolean = targetHostError(host) == null

    /**
     * Normalizes [bindAddress] for JSch / SOCKS5 socket binding:
     * - `"*"` becomes `"0.0.0.0"` (JSch registers `"*"` inconsistently across add/del).
     * - Bracketed IPv6 like `"[::1]"` has its brackets stripped.
     * - Blank defaults to `"127.0.0.1"` for LOCAL/DYNAMIC, or `null` (server default) for REMOTE.
     */
    fun normalizeBindAddress(bindAddress: String, direction: ForwardDirection): String? {
        val unbracketed = stripIpv6Brackets(bindAddress.trim())
        return when {
            unbracketed.isEmpty() -> if (direction == ForwardDirection.REMOTE) null else DEFAULT_LOOPBACK
            unbracketed == "*" -> ALL_INTERFACES
            else -> unbracketed
        }
    }

    fun normalizeTargetHost(host: String): String = stripIpv6Brackets(host.trim())

    /** Validates all ports and addresses of [rule], throwing [IllegalArgumentException] on invalid values. */
    fun validateRule(rule: PortForwardRule) {
        when (rule.direction) {
            ForwardDirection.LOCAL -> {
                requirePort(rule.localPort, "local", allowEphemeral = true)
                requirePort(rule.remotePort, "target", allowEphemeral = false)
                require(isValidBindAddress(rule.bindAddress, allowBlank = true)) { "Invalid bind address" }
                require(isValidTargetHost(rule.remoteHost)) { "Invalid target host" }
            }

            ForwardDirection.REMOTE -> {
                requirePort(rule.remotePort, "remote", allowEphemeral = false)
                requirePort(rule.localPort, "target", allowEphemeral = false)
                require(isValidBindAddress(rule.bindAddress, allowBlank = true)) { "Invalid bind address" }
                require(isValidTargetHost(rule.localHost)) { "Invalid target host" }
            }

            ForwardDirection.DYNAMIC -> {
                requirePort(rule.localPort, "local", allowEphemeral = true)
                require(isValidBindAddress(rule.bindAddress, allowBlank = true)) { "Invalid bind address" }
            }
        }
    }

    private fun addressError(text: String, isRequired: Boolean, allowWildcard: Boolean): String? {
        if (text.isBlank()) return if (isRequired) "Enter an address" else null
        val trimmed = text.trim()
        if (trimmed.any { it.isWhitespace() }) return "An address has no spaces"
        if (containsUnsafeDisplayCodePoint(trimmed)) return "Enter a valid address"
        if (allowWildcard && trimmed == "*") return null
        if (trimmed == "*") return "Enter a valid address"
        val valid = if (trimmed.startsWith("[")) {
            if (!trimmed.endsWith("]")) {
                false
            } else {
                val inner = trimmed.substring(1, trimmed.length - 1)
                inner.length <= MAX_ADDRESS_LENGTH && ':' in inner && IPV6.matches(inner)
            }
        } else {
            isValidHostname(trimmed)
        }
        return if (valid) null else "Enter a valid address"
    }

    private fun stripIpv6Brackets(trimmed: String): String =
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) trimmed.substring(1, trimmed.length - 1) else trimmed

    /** Rejects ISO controls and all Unicode `Cf` format/BiDi code points, including supplementary planes (e.g. U+E0001). */
    internal fun containsUnsafeDisplayCodePoint(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (Character.isISOControl(cp) || Character.getType(cp).toByte() == Character.FORMAT) {
                return true
            }
            i += Character.charCount(cp)
        }
        return false
    }

    private fun isIpv4Loopback(address: String): Boolean {
        val parts = address.split('.')
        if (parts.size != 4 || parts[0] != "127") return false
        return parts.all { part ->
            part.isNotEmpty() &&
                part.length <= 3 &&
                part.all { it in '0'..'9' } &&
                (part.length == 1 || part[0] != '0') &&
                part.toInt() in 0..255
        }
    }

    private fun isIpv6Loopback(address: String): Boolean {
        if (address.isEmpty() || '%' in address) return false
        val halves = address.split("::")
        if (halves.size > 2) return false

        fun parseGroups(segment: String): List<Int>? {
            if (segment.isEmpty()) return emptyList()
            val parts = segment.split(':')
            val parsed = ArrayList<Int>(parts.size)
            for (part in parts) {
                if (part.isEmpty() || part.length > 4) return null
                var value = 0
                for (ch in part) {
                    val digit = ch.digitToIntOrNull(16) ?: return null
                    value = (value shl 4) or digit
                }
                parsed.add(value)
            }
            return parsed
        }

        val groups = if (halves.size == 1) {
            val all = parseGroups(halves[0]) ?: return false
            if (all.size != 8) return false
            all
        } else {
            val left = parseGroups(halves[0]) ?: return false
            val right = parseGroups(halves[1]) ?: return false
            val missing = 8 - left.size - right.size
            if (missing < 1) return false
            buildList(8) {
                addAll(left)
                repeat(missing) { add(0) }
                addAll(right)
            }
        }
        for (i in 0 until 7) {
            if (groups[i] != 0) return false
        }
        return groups[7] == 1
    }
}
