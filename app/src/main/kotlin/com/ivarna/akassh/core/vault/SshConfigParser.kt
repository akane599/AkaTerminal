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
        checkCancelled: () -> Unit = {},
    ): SshConfigImport {
        val warnings = LinkedHashSet<SshConfigWarning>()
        val blocks = readBlocks(text, warnings, checkCancelled)
        return ConfigResolver(blocks, warnings, defaultUsername, newId, checkCancelled).resolve()
    }

    /** Parses `[ssh://][user@]host[:port]`; IPv6 needs `[brackets]` when a port follows. Null if malformed. */
    fun parseQuickConnect(input: String): QuickConnectTarget? =
        parseTarget(input)?.let { QuickConnectTarget(it.username, it.hostname, it.port ?: DEFAULT_PORT) }

    /**
     * True when [username] is non-blank and free of control characters and non-space whitespace
     * (newlines, tabs, etc.). Spaces and Unicode letters (e.g. `"ACİL DR"`) are allowed.
     */
    fun isValidUsername(username: String): Boolean =
        username.isNotBlank() &&
            !PortForwardValidation.containsUnsafeDisplayCodePoint(username) &&
            username.none { it.isWhitespace() && it != ' ' }
}

private const val DEFAULT_PORT = 22
private const val MAX_JUMP_HOPS = 16
private const val MAX_HOSTNAME_LENGTH = PortForwardValidation.MAX_ADDRESS_LENGTH
private const val URI_SCHEME = "ssh://"

private class Option(val line: Int, val keyword: String, val args: List<String>)

private class Block(val index: Int, val line: Int, val patterns: List<String>) {
    val options = mutableListOf<Option>()
    private val positive: List<String>
    private val negated: List<String>
    val isExactOnly: Boolean
    val exactAliases: List<String>

    init {
        val pos = mutableListOf<String>()
        val neg = mutableListOf<String>()
        for (pattern in patterns) {
            if (pattern.startsWith("!")) neg += pattern.drop(1) else pos += pattern
        }
        positive = pos
        negated = neg
        isExactOnly = positive.isNotEmpty() && positive.all { '*' !in it && '?' !in it }
        exactAliases = if (isExactOnly) {
            positive.distinct().filter { alias -> negated.none { globMatches(it, alias) } }
        } else {
            emptyList()
        }
    }

    val hasPositivePatterns: Boolean
        get() = positive.isNotEmpty()

    /** At least one pattern matches, and no `!negated` one does. */
    fun matches(alias: String): Boolean =
        positive.any { globMatches(it, alias) } && negated.none { globMatches(it, alias) }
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

private fun readBlocks(
    text: String,
    warnings: MutableSet<SshConfigWarning>,
    checkCancelled: () -> Unit,
): List<Block> {
    // Options above the first Host apply to every host.
    val blocks = mutableListOf(Block(index = 0, line = 1, patterns = listOf("*")))
    text.removePrefix("\uFEFF").lineSequence().forEachIndexed { index, raw ->
        if (index and 63 == 0) checkCancelled()
        val lineNumber = index + 1
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
        val match = OPTION_LINE.matchEntire(line)
        val keyword = (match?.groupValues?.get(1) ?: line).lowercase()
        val args = match?.let { tokenize(it.groupValues[2]) }.orEmpty()
        fun warn(reason: SshConfigWarning.Reason) {
            warnings += SshConfigWarning(lineNumber, keyword, reason)
        }
        if (args.isEmpty()) warn(SshConfigWarning.Reason.INVALID_VALUE)
        when (keyword) {
            "host" -> blocks += Block(index = blocks.size, line = lineNumber, patterns = args)
            "match" -> {
                val matchesAll = args.singleOrNull().equals("all", ignoreCase = true)
                if (!matchesAll && args.isNotEmpty()) warn(SshConfigWarning.Reason.UNSUPPORTED)
                // Without patterns the block, and so its options, applies to nothing.
                blocks += Block(
                    index = blocks.size,
                    line = lineNumber,
                    patterns = if (matchesAll) listOf("*") else emptyList(),
                )
            }
            "include" -> if (args.isNotEmpty()) warn(SshConfigWarning.Reason.UNSUPPORTED)
            else -> if (args.isNotEmpty()) blocks.last().options += Option(lineNumber, keyword, args)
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
    private val checkCancelled: () -> Unit,
) {
    private data class Endpoint(val hostname: String, val port: Int, val username: String)

    private val aliasLines: Map<String, Int> = linkedMapOf<String, Int>().apply {
        for (block in blocks) {
            for (pattern in block.patterns) {
                if (pattern.isEmpty() || pattern.startsWith("!") || '*' in pattern || '?' in pattern) continue
                putIfAbsent(pattern, block.line)
            }
        }
    }

    private val aliasIds: Map<String, String> = linkedMapOf<String, String>().apply {
        for (alias in aliasLines.keys) put(alias, newId())
    }

    private val exactBlocksByAlias: Map<String, List<Block>>
    private val wildcardBlocks: List<Block>

    init {
        val exact = HashMap<String, MutableList<Block>>()
        val wildcards = mutableListOf<Block>()
        for (block in blocks) {
            if (block.options.isEmpty() || !block.hasPositivePatterns) continue
            if (block.isExactOnly) {
                for (alias in block.exactAliases) {
                    exact.getOrPut(alias) { mutableListOf() }.add(block)
                }
            } else {
                wildcards += block
            }
        }
        exactBlocksByAlias = exact
        wildcardBlocks = wildcards
    }

    private val optionsCache = HashMap<String, List<Option>>()
    private val baseEndpointCache = HashMap<String, Endpoint?>()

    /** The first alias for each address, separately for each `ProxyJump` that leads there. */
    private val aliasByRoute: Map<Pair<Endpoint, Option?>, String> by lazy {
        val index = HashMap<Pair<Endpoint, Option?>, String>()
        for (alias in aliasIds.keys) {
            checkCancelled()
            if (!isValidAliasName(alias)) continue
            val ep = baseEndpoint(alias) ?: continue
            index.putIfAbsent(ep to jumpOption(alias), alias)
        }
        index
    }

    /** Jump hosts without an alias of their own, by the `ProxyJump` chain that leads to them. */
    private val unnamedJumpIds = mutableMapOf<String, String>()
    private val unnamedJumps = mutableListOf<ImportedConfigEntry>()

    /** Line of the `ProxyJump` each host id got its jump host from. */
    private val jumpLines = mutableMapOf<String, Int>()

    fun resolve(): SshConfigImport {
        val named = mutableListOf<ImportedConfigEntry>()
        for ((alias, id) in aliasIds) {
            checkCancelled()
            val options = optionsFor(alias)
            val resolvedEndpoint = baseEndpoint(alias)
            if (!isValidAliasName(alias) || resolvedEndpoint == null) {
                warnings += SshConfigWarning(aliasLines[alias] ?: 0, "host", SshConfigWarning.Reason.INVALID_VALUE)
                continue
            }
            named += ImportedConfigEntry(
                alias = alias,
                host = profile(id, name = alias, resolvedEndpoint, options, configuredJump(alias, options)),
                tunnels = options.mapNotNull { forwardRule(it, id, alias) },
                identityFiles = identityFiles(options),
            )
        }
        return SshConfigImport(withoutLoops(named + unnamedJumps), warnings.toList())
    }

    private fun optionsFor(alias: String): List<Option> = optionsCache.getOrPut(alias) {
        val exact = exactBlocksByAlias[alias].orEmpty()
        if (exact.isEmpty() && wildcardBlocks.isEmpty()) return@getOrPut emptyList()
        val result = mutableListOf<Option>()
        var e = 0
        var w = 0
        while (e < exact.size || w < wildcardBlocks.size) {
            val useExact = when {
                e >= exact.size -> false
                w >= wildcardBlocks.size -> true
                else -> exact[e].index < wildcardBlocks[w].index
            }
            if (useExact) {
                result += exact[e++].options
            } else {
                if (w and 63 == 0) checkCancelled()
                val block = wildcardBlocks[w++]
                if (block.matches(alias)) result += block.options
            }
        }
        result
    }

    private fun baseEndpoint(alias: String): Endpoint? {
        if (alias in baseEndpointCache) return baseEndpointCache[alias]
        val resolved = computeEndpoint(alias, username = null, port = null)
        baseEndpointCache[alias] = resolved
        return resolved
    }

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

    private fun endpoint(alias: String, username: String? = null, port: Int? = null): Endpoint? =
        if (username == null && port == null) {
            baseEndpoint(alias)
        } else {
            computeEndpoint(alias, username, port)
        }

    private fun computeEndpoint(alias: String, username: String?, port: Int?): Endpoint? {
        val options = optionsFor(alias)
        val hostname = options.first("hostname") { expandHostName(it, alias) }
            ?: alias.takeIf(::isValidHostname)
            ?: return null
        return Endpoint(
            hostname = hostname,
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

    private fun jumpOption(alias: String): Option? {
        val jump = configuredJump(alias, optionsFor(alias)) ?: return null
        // A host that jumps through its own address is reached directly, see withoutLoops().
        val onlyHop = jump.hops.singleOrNull()?.let(::parseTarget) ?: return jump.option
        val leadsToItself = endpoint(onlyHop.hostname, onlyHop.username, onlyHop.port) == baseEndpoint(alias)
        return jump.option.takeUnless { leadsToItself }
    }

    private fun isAliasFor(name: String, endpoint: Endpoint): Boolean =
        name in aliasIds && isValidAliasName(name) && baseEndpoint(name) == endpoint

    private fun jumpHostId(jump: Jump): String? {
        val pending = mutableListOf<PendingJump>()
        var current: Jump? = jump
        var terminalId: String? = null
        while (current != null) {
            checkCancelled()
            val target = parseTarget(current.hops.last()) ?: break
            val wanted = endpoint(target.hostname, target.username, target.port) ?: break
            val earlierHops = current.hops.dropLast(1)
            if (earlierHops.isEmpty()) {
                val alias = target.hostname.takeIf { isAliasFor(it, wanted) }
                    ?: aliasByRoute[wanted to jumpOption(target.hostname)]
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
        val jumpIds = HashMap<String, String?>(entries.size * 2)
        for (entry in entries) jumpIds[entry.host.id] = entry.host.jumpHostId

        // 1 = safe (not on any cycle), 2 = on a cycle.
        val state = HashMap<String, Int>(entries.size * 2)
        for (entry in entries) {
            checkCancelled()
            val startId = entry.host.id
            if (startId in state) continue
            val path = mutableListOf<String>()
            val indexInPath = HashMap<String, Int>()
            var cur: String? = startId
            while (cur != null && cur !in state && cur !in indexInPath) {
                indexInPath[cur] = path.size
                path += cur
                cur = jumpIds[cur]
            }
            val cycleStart = if (cur != null && cur !in state) indexInPath[cur] else null
            if (cycleStart != null) {
                for (i in 0 until cycleStart) state[path[i]] = 1
                for (i in cycleStart until path.size) state[path[i]] = 2
            } else {
                for (id in path) state[id] = 1
            }
        }

        return entries.map { entry ->
            if (state[entry.host.id] != 2) return@map entry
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
        val listen = splitPort(
            option.args.first(),
            allowEphemeral = PortForwardValidation.allowsEphemeralListenPort(direction),
        )
        val destination = target?.let { splitPort(it, allowEphemeral = false) }
        val destinationHost = destination?.first.orEmpty()
        val rawBind = listen?.first
        val bindValid = rawBind == null || rawBind.isEmpty() || PortForwardValidation.isValidBindAddress(rawBind)
        val destValid = direction == ForwardDirection.DYNAMIC ||
            (destination != null && destinationHost.isNotEmpty() && PortForwardValidation.isValidTargetHost(destinationHost))
        if (listen == null || !bindValid || !destValid) {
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
                null -> PortForwardValidation.DEFAULT_LOOPBACK
                "", "*" -> PortForwardValidation.ALL_INTERFACES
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

private fun expandHostName(value: String, alias: String): String? {
    val out = StringBuilder(minOf(value.length, MAX_HOSTNAME_LENGTH))
    var i = 0
    while (i < value.length) {
        if (value[i] == '%' && i + 1 < value.length) {
            when (value[i + 1]) {
                'h' -> {
                    if (out.length + alias.length > MAX_HOSTNAME_LENGTH) return null
                    out.append(alias)
                    i += 2
                    continue
                }
                '%' -> {
                    if (out.length + 1 > MAX_HOSTNAME_LENGTH) return null
                    out.append('%')
                    i += 2
                    continue
                }
            }
        }
        if (out.length + 1 > MAX_HOSTNAME_LENGTH) return null
        out.append(value[i++])
    }
    return out.toString().takeIf(::isValidHostname)
}

private fun isValidAliasName(alias: String): Boolean =
    alias.isNotBlank() &&
        alias.length <= MAX_HOSTNAME_LENGTH &&
        !PortForwardValidation.containsUnsafeDisplayCodePoint(alias) &&
        alias.none { it.isWhitespace() && it != ' ' }

private fun isValidHostname(hostname: String): Boolean = PortForwardValidation.isValidHostname(hostname)

/** Only ASCII digits: [String.toIntOrNull] alone would take `+22` and other scripts' digits. */
private fun parsePort(text: String, allowEphemeral: Boolean = false): Int? =
    PortForwardValidation.parsePort(text, allowEphemeral = allowEphemeral)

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
private fun splitPort(value: String, allowEphemeral: Boolean = false): Pair<String?, Int>? {
    if (value.startsWith("[")) {
        val end = value.indexOf("]:")
        if (end < 0) return null
        return parsePort(value.substring(end + 2), allowEphemeral)?.let { value.substring(1, end) to it }
    }
    val colon = value.lastIndexOf(':')
    val host = if (colon < 0) null else value.substring(0, colon)
    if (host != null && ':' in host) return null
    return parsePort(value.substring(colon + 1), allowEphemeral)?.let { host to it }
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
        !isValidHostname(hostname) -> false
        address.startsWith("[") || isBareIpv6 -> ':' in hostname && IPV6.matches(hostname)
        else -> true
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
