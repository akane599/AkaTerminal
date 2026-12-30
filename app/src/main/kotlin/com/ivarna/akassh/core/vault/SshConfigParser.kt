package com.ivarna.akassh.core.vault

import java.io.ByteArrayOutputStream
import java.util.UUID

/** One host to import, already linked: tunnels to it by id, and it to its jump host. */
data class ImportedConfigEntry(
    /** The `Host` alias, or the `ProxyJump` value of a jump host that has no alias of its own. */
    val alias: String,
    val host: HostProfile,
    val tunnels: List<PortForwardRule> = emptyList(),
    /** `IdentityFile` paths on the computer the config came from: a hint for which key to attach. */
    val identityFiles: List<String> = emptyList(),
)

/** A line of the config that the import leaves out. */
data class SshConfigWarning(
    /** 1-based. */
    val line: Int,
    /** The lowercase keyword, e.g. `proxycommand`. */
    val keyword: String,
    val reason: Reason,
) {
    enum class Reason {
        /** Valid in OpenSSH, but the app has no equivalent. */
        UNSUPPORTED,
        INVALID_VALUE,

        /** The jump hosts lead back to the host itself. */
        PROXY_JUMP_LOOP,
    }
}

data class SshConfigImport(
    val entries: List<ImportedConfigEntry>,
    val warnings: List<SshConfigWarning>,
) {
    val hosts: List<HostProfile>
        get() = entries.map { it.host }

    val tunnels: List<PortForwardRule>
        get() = entries.flatMap { it.tunnels }
}

/** What was typed into quick connect; [hostname] has no brackets around an IPv6 address. */
data class QuickConnectTarget(
    val username: String?,
    val hostname: String,
    val port: Int = 22,
)

/** Reads OpenSSH client configs (`~/.ssh/config`) and `user@host:port` targets. */
object SshConfigParser {

    /**
     * Turns every concrete `Host` alias into a profile, with the settings `ssh <alias>` would use:
     * all matching blocks count, wildcard ones too, and the first value found wins.
     *
     * Hosts without a `User` get [defaultUsername]. Pass the result to
     * [VaultRepository.importHostsAndTunnels].
     */
    fun parse(
        text: String,
        defaultUsername: String = "",
        newId: () -> String = { UUID.randomUUID().toString() },
    ): SshConfigImport {
        val warnings = LinkedHashSet<SshConfigWarning>()
        val blocks = readBlocks(text, warnings)
        return ConfigResolver(blocks, warnings, defaultUsername, newId).resolve()
    }

    /** Parses `[ssh://][user@]host[:port]`; IPv6 needs `[brackets]` when a port follows. Null if malformed. */
    fun parseQuickConnect(input: String): QuickConnectTarget? =
        parseTarget(input)?.let { QuickConnectTarget(it.username, it.hostname, it.port ?: DEFAULT_PORT) }

    /**
     * True when [username] is non-blank and free of control characters and non-space whitespace
     * (newlines, tabs, etc.). Spaces and Unicode letters (e.g. `"ACİL DR"`) are allowed.
     */
    fun isValidUsername(username: String): Boolean =
        username.isNotBlank() && username.none { it.isISOControl() || (it.isWhitespace() && it != ' ') }
}

private const val DEFAULT_PORT = 22
private const val MAX_JUMP_HOPS = 16
private const val LOOPBACK = "127.0.0.1"
private const val ALL_INTERFACES = "0.0.0.0"
private const val URI_SCHEME = "ssh://"

private class Option(val line: Int, val keyword: String, val args: List<String>)

private class Block(val patterns: List<String>) {
    val options = mutableListOf<Option>()

    /** At least one pattern matches, and no `!negated` one does. */
    fun matches(alias: String): Boolean {
        val (negated, positive) = patterns.partition { it.startsWith("!") }
        return positive.any { globMatches(it, alias) } && negated.none { globMatches(it.drop(1), alias) }
    }
}

private fun globMatches(pattern: String, value: String): Boolean {
    var p = 0
    var v = 0
    var star = -1
    var match = 0
    while (v < value.length) {
        when {
            p < pattern.length && (pattern[p] == '?' || pattern[p] == value[v]) -> {
                p++
                v++
            }
            p < pattern.length && pattern[p] == '*' -> {
                star = p++
                match = v
            }
            star != -1 -> {
                p = star + 1
                v = ++match
            }
            else -> return false
        }
    }
    while (p < pattern.length && pattern[p] == '*') p++
    return p == pattern.length
}

private val OPTION_LINE = Regex("""([^\s="]+)(?:\s*=\s*|\s+)(.*)""")

private fun readBlocks(text: String, warnings: MutableSet<SshConfigWarning>): List<Block> {
    // Options above the first Host apply to every host.
    val blocks = mutableListOf(Block(listOf("*")))
    text.removePrefix("\uFEFF").lineSequence().forEachIndexed { index, raw ->
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
        val match = OPTION_LINE.matchEntire(line)
        val keyword = (match?.groupValues?.get(1) ?: line).lowercase()
        val args = match?.let { tokenize(it.groupValues[2]) }.orEmpty()
        fun warn(reason: SshConfigWarning.Reason) {
            warnings += SshConfigWarning(index + 1, keyword, reason)
        }
        if (args.isEmpty()) warn(SshConfigWarning.Reason.INVALID_VALUE)
        when (keyword) {
            "host" -> blocks += Block(args)
            "match" -> {
                val matchesAll = args.singleOrNull().equals("all", ignoreCase = true)
                if (!matchesAll && args.isNotEmpty()) warn(SshConfigWarning.Reason.UNSUPPORTED)
                // Without patterns the block, and so its options, applies to nothing.
                blocks += Block(if (matchesAll) listOf("*") else emptyList())
            }
            "include" -> if (args.isNotEmpty()) warn(SshConfigWarning.Reason.UNSUPPORTED)
            else -> if (args.isNotEmpty()) blocks.last().options += Option(index + 1, keyword, args)
        }
    }
    return blocks
}

/** Splits like OpenSSH: quotes group words, a word starting with `#` ends the line. Null if a quote stays open. */
private fun tokenize(text: String): List<String>? {
    val tokens = mutableListOf<String>()
    var i = 0
    while (true) {
        while (i < text.length && text[i].isWhitespace()) i++
        if (i == text.length || text[i] == '#') return tokens
        val token = StringBuilder()
        var quote: Char? = null
        while (i < text.length && (quote != null || !text[i].isWhitespace())) {
            val c = text[i]
            val next = text.getOrNull(i + 1)
            when {
                c == '\\' && (next == '"' || next == '\'' || next == '\\' || (next == ' ' && quote == null)) -> {
                    token.append(next)
                    i++
                }
                quote == null && (c == '"' || c == '\'') -> quote = c
                c == quote -> quote = null
                else -> token.append(c)
            }
            i++
        }
        if (quote != null) return null
        tokens += token.toString()
    }
}

private class ConfigResolver(
    private val blocks: List<Block>,
    private val warnings: MutableSet<SshConfigWarning>,
    private val defaultUsername: String,
    private val newId: () -> String,
) {
    private data class Endpoint(val hostname: String, val port: Int, val username: String)

    private val aliasIds: Map<String, String> = blocks
        .flatMap { it.patterns }
        .filterNot { it.isEmpty() || it.startsWith("!") || '*' in it || '?' in it }
        .distinct()
        .associateWith { newId() }

    /** Jump hosts without an alias of their own, by the `ProxyJump` chain that leads to them. */
    private val unnamedJumpIds = mutableMapOf<String, String>()
    private val unnamedJumps = mutableListOf<ImportedConfigEntry>()

    /** Line of the `ProxyJump` each host id got its jump host from. */
    private val jumpLines = mutableMapOf<String, Int>()

    fun resolve(): SshConfigImport {
        val named = aliasIds.map { (alias, id) ->
            val options = optionsFor(alias)
            ImportedConfigEntry(
                alias = alias,
                host = profile(id, name = alias, endpoint(alias), options, configuredJump(alias, options)),
                tunnels = options.mapNotNull { forwardRule(it, id, alias) },
                identityFiles = identityFiles(options),
            )
        }
        return SshConfigImport(withoutLoops(named + unnamedJumps), warnings.toList())
    }

    private fun optionsFor(alias: String): List<Option> = blocks.filter { it.matches(alias) }.flatMap { it.options }

    /** The first value [parse] accepts; the ones it rejects on the way are reported. */
    private fun <T : Any> List<Option>.first(keyword: String, parse: (String) -> T?): T? =
        filter { it.keyword == keyword }.firstNotNullOfOrNull { option ->
            parse(option.args.first()).also {
                if (it == null) warn(option, SshConfigWarning.Reason.INVALID_VALUE)
            }
        }

    /** Like [first], but joins multi-token arguments (e.g. unquoted `User ACİL DR`). */
    private fun <T : Any> List<Option>.firstJoined(keyword: String, parse: (String) -> T?): T? =
        filter { it.keyword == keyword }.firstNotNullOfOrNull { option ->
            parse(option.args.joinToString(" ")).also {
                if (it == null) warn(option, SshConfigWarning.Reason.INVALID_VALUE)
            }
        }

    private fun identityFiles(options: List<Option>): List<String> = options
        .filter { it.keyword == "identityfile" }
        .map { it.args.first() }
        .filterNot { it.equals("none", ignoreCase = true) }
        .distinct()

    private fun warn(option: Option, reason: SshConfigWarning.Reason) {
        warnings += SshConfigWarning(option.line, option.keyword, reason)
    }

    private fun endpoint(alias: String, username: String? = null, port: Int? = null): Endpoint {
        val options = optionsFor(alias)
        return Endpoint(
            hostname = options.first("hostname") { expandHostName(it, alias).ifBlank { null } } ?: alias,
            port = port ?: options.first("port", ::parsePort) ?: DEFAULT_PORT,
            username = username ?: options.firstJoined("user") {
                it.trim().takeIf(SshConfigParser::isValidUsername)
            } ?: defaultUsername,
        )
    }

    private fun profile(
        id: String,
        name: String,
        endpoint: Endpoint,
        options: List<Option>,
        jump: Jump?,
    ): HostProfile {
        if (jump != null) jumpLines[id] = jump.option.line
        return buildProfile(id, name, endpoint, options, jump?.let(::jumpHostId))
    }

    private fun buildProfile(
        id: String,
        name: String,
        endpoint: Endpoint,
        options: List<Option>,
        jumpHostId: String?,
    ): HostProfile = HostProfile(
        id = id,
        name = name,
        hostname = endpoint.hostname,
        port = endpoint.port,
        username = endpoint.username,
        jumpHostId = jumpHostId,
        keepAliveSeconds = options.first("serveraliveinterval", ::parseSeconds),
    )

    /** The hops of one `ProxyJump`, first to connect first. */
    private class Jump(val option: Option, val hops: List<String>)

    private class PendingJump(
        val id: String,
        val alias: String,
        val endpoint: Endpoint,
        val options: List<Option>,
    )

    private fun configuredJump(alias: String, options: List<Option>): Jump? {
        // The two share one slot in OpenSSH: whichever comes first turns the other off.
        val option = options.firstOrNull { it.keyword == "proxyjump" || it.keyword == "proxycommand" } ?: return null
        if (option.args.first().equals("none", ignoreCase = true)) return null
        if (option.keyword == "proxycommand") {
            warn(option, SshConfigWarning.Reason.UNSUPPORTED)
            return null
        }
        val hops = option.args.joinToString(" ").split(',').map { it.trim() }
        if (hops.size > MAX_JUMP_HOPS) {
            warn(option, SshConfigWarning.Reason.INVALID_VALUE)
            return null
        }
        val targets = hops.map(::parseTarget)
        if (null in targets) {
            warn(option, SshConfigWarning.Reason.INVALID_VALUE)
            return null
        }
        // `Host *` with `ProxyJump bastion` matches the bastion too, which is then reached directly.
        if (targets.any { it?.hostname == alias }) return null
        return Jump(option, hops)
    }

    private fun jumpHostId(jump: Jump): String? {
        val pending = mutableListOf<PendingJump>()
        var current: Jump? = jump
        var terminalId: String? = null
        while (current != null) {
            val target = parseTarget(current.hops.last()) ?: break
            val wanted = endpoint(target.hostname, target.username, target.port)
            val earlierHops = current.hops.dropLast(1)
            if (earlierHops.isEmpty()) {
                val sameEndpoint = aliasIds.keys.filter { endpoint(it) == wanted }
                val alias = target.hostname.takeIf { it in sameEndpoint } ?: sameEndpoint.firstOrNull()
                if (alias != null) {
                    terminalId = aliasIds[alias]
                    break
                }
            }
            val chain = current.hops.joinToString(",")
            val existing = unnamedJumpIds[chain]
            if (existing != null) {
                terminalId = existing
                break
            }
            // Known before its own jump host is looked up, so hosts that jump in a circle end here.
            val id = newId().also { unnamedJumpIds[chain] = it }
            val options = optionsFor(target.hostname)
            val nextJump = if (earlierHops.isEmpty()) {
                configuredJump(target.hostname, options)
            } else {
                Jump(current.option, earlierHops)
            }
            if (nextJump != null) jumpLines[id] = nextJump.option.line
            pending += PendingJump(id = id, alias = current.hops.last(), endpoint = wanted, options = options)
            current = nextJump
        }
        if (pending.isEmpty()) return terminalId
        for (i in pending.lastIndex downTo 0) {
            val hop = pending[i]
            val hopJumpId = if (i + 1 < pending.size) pending[i + 1].id else terminalId
            // No tunnels: OpenSSH doesn't open any on jump connections.
            unnamedJumps += ImportedConfigEntry(
                alias = hop.alias,
                host = buildProfile(hop.id, name = hop.alias, hop.endpoint, hop.options, hopJumpId),
                identityFiles = identityFiles(hop.options),
            )
        }
        return pending.first().id
    }

    private fun withoutLoops(entries: List<ImportedConfigEntry>): List<ImportedConfigEntry> {
        val jumpIds = entries.associate { it.host.id to it.host.jumpHostId }
        return entries.map { entry ->
            val visited = mutableSetOf<String>()
            var hop = entry.host.jumpHostId
            while (hop != null && visited.add(hop)) hop = jumpIds[hop]
            if (entry.host.id !in visited) return@map entry
            val line = jumpLines[entry.host.id] ?: 0
            warnings += SshConfigWarning(line, "proxyjump", SshConfigWarning.Reason.PROXY_JUMP_LOOP)
            entry.copy(host = entry.host.copy(jumpHostId = null))
        }
    }

    private fun forwardRule(option: Option, hostId: String, alias: String): PortForwardRule? {
        val direction = when (option.keyword) {
            "localforward" -> ForwardDirection.LOCAL
            "remoteforward" -> ForwardDirection.REMOTE
            "dynamicforward" -> ForwardDirection.DYNAMIC
            else -> return null
        }
        val target = option.args.getOrNull(1)
        // Unix sockets, and a RemoteForward without a target (a SOCKS proxy on the server).
        val isSocket = option.args.first().startsWith("/") || target?.startsWith("/") == true
        if (isSocket || (direction == ForwardDirection.REMOTE && target == null)) {
            warn(option, SshConfigWarning.Reason.UNSUPPORTED)
            return null
        }
        val listen = splitPort(option.args.first())
        val destination = target?.let(::splitPort)
        val destinationHost = destination?.first.orEmpty()
        if (listen == null || (direction != ForwardDirection.DYNAMIC && destinationHost.isEmpty())) {
            warn(option, SshConfigWarning.Reason.INVALID_VALUE)
            return null
        }
        val (bind, listenPort) = listen
        val destinationPort = destination?.second ?: 0
        val rule = PortForwardRule(
            id = newId(),
            name = "$alias :$listenPort",
            hostId = hostId,
            direction = direction,
            bindAddress = when (bind) {
                null -> LOOPBACK
                "", "*" -> ALL_INTERFACES
                else -> bind
            },
            localPort = listenPort,
            // ssh opens a config's forwards with every session.
            autoStartWithSession = true,
        )
        return when (direction) {
            ForwardDirection.LOCAL -> rule.copy(remoteHost = destinationHost, remotePort = destinationPort)
            ForwardDirection.REMOTE ->
                rule.copy(remotePort = listenPort, localHost = destinationHost, localPort = destinationPort)
            ForwardDirection.DYNAMIC -> rule
        }
    }
}

private fun expandHostName(value: String, alias: String): String =
    value.replace(Regex("%[%h]")) { if (it.value == "%h") alias else "%" }

/** Only ASCII digits: [String.toIntOrNull] alone would take `+22` and other scripts' digits. */
private fun parsePort(text: String): Int? =
    text.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 1..65535 }

/** OpenSSH time: `45`, `90s`, `1m30s`, `1h`. */
private fun parseSeconds(text: String): Int? {
    if (text.isEmpty()) return null
    var i = 0
    var total = 0L
    while (i < text.length) {
        val start = i
        var number = 0L
        while (i < text.length && text[i] in '0'..'9') {
            number = number * 10 + (text[i] - '0')
            if (number > Int.MAX_VALUE) return null
            i++
        }
        if (i == start) return null
        val multiplier = if (i < text.length) {
            when (text[i++]) {
                's', 'S' -> 1L
                'm', 'M' -> 60L
                'h', 'H' -> 3_600L
                'd', 'D' -> 86_400L
                'w', 'W' -> 604_800L
                else -> return null
            }
        } else {
            1L
        }
        if (number > (Int.MAX_VALUE - total) / multiplier) return null
        total += number * multiplier
    }
    return total.toInt()
}

/** Splits `port`, `host:port` or `[ipv6]:port`; the host is null when there is none. */
private fun splitPort(value: String): Pair<String?, Int>? {
    if (value.startsWith("[")) {
        val end = value.indexOf("]:")
        if (end < 0) return null
        return parsePort(value.substring(end + 2))?.let { value.substring(1, end) to it }
    }
    val colon = value.lastIndexOf(':')
    val host = if (colon < 0) null else value.substring(0, colon)
    if (host != null && ':' in host) return null
    return parsePort(value.substring(colon + 1))?.let { host to it }
}

private class Target(val username: String?, val hostname: String, val port: Int?)

private val IPV6 = Regex("[0-9a-fA-F:.]+(%[^\\s\\[\\]]+)?")

private fun parseTarget(input: String): Target? {
    var text = input.trim()
    val isUri = text.startsWith(URI_SCHEME, ignoreCase = true)
    if (isUri) text = text.drop(URI_SCHEME.length).removeSuffix("/")
    if (text.isEmpty()) return null

    val at = text.lastIndexOf('@')
    val rawUsername = if (at < 0) null else text.substring(0, at)
    val username = if (rawUsername == null) {
        null
    } else {
        // In a URI, user:password would put the password into the username.
        if (isUri && ':' in rawUsername) return null
        val decoded = if (isUri && '%' in rawUsername) {
            decodePercentUtf8(rawUsername) ?: return null
        } else {
            rawUsername
        }
        if (decoded.any { it.isISOControl() || (it.isWhitespace() && it != ' ') }) return null
        val trimmed = decoded.trim()
        if (trimmed.isEmpty() || '/' in trimmed || (isUri && ':' in trimmed)) return null
        trimmed
    }

    val address = text.substring(at + 1)
    if (address.isEmpty() || address.any { it.isWhitespace() || it == '/' }) return null
    val isBareIpv6 = !address.startsWith("[") && address.count { it == ':' } > 1
    val hasPort = !isBareIpv6 && ':' in address.substringAfterLast(']')
    val hostname: String
    val port: Int?
    if (hasPort) {
        val (host, number) = splitPort(address) ?: return null
        hostname = host.orEmpty()
        port = number
    } else {
        hostname = if (address.startsWith("[")) address.removeSurrounding("[", "]") else address
        port = null
    }
    val valid = when {
        hostname.isEmpty() || hostname.startsWith("-") -> false
        address.startsWith("[") || isBareIpv6 -> ':' in hostname && IPV6.matches(hostname)
        else -> hostname.none { it in "[]:" }
    }
    return if (valid) Target(username, hostname, port) else null
}

/** Decodes UTF-8 `%HH` sequences without altering `+`; returns null on malformed escapes or invalid UTF-8. */
private fun decodePercentUtf8(text: String): String? {
    val bytes = ByteArrayOutputStream(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '%') {
            if (i + 2 >= text.length) return null
            val hi = text[i + 1].digitToIntOrNull(16) ?: return null
            val lo = text[i + 2].digitToIntOrNull(16) ?: return null
            bytes.write((hi shl 4) or lo)
            i += 3
        } else {
            val codePoint = Character.codePointAt(text, i)
            val charCount = Character.charCount(codePoint)
            bytes.write(text.substring(i, i + charCount).encodeToByteArray())
            i += charCount
        }
    }
    return try {
        bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        null
    }
}
