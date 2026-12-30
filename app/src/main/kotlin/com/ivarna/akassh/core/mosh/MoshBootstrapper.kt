package com.ivarna.akassh.core.mosh

import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshExecResult
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import java.io.IOException

/** mosh-server couldn't be started. The message is meant for the user. */
class MoshBootstrapException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** What mosh-server printed. The key is the session's only secret, so it stays out of [toString]. */
data class MoshSessionParams(val udpPort: Int, val keyBase64: String) {
    override fun toString() = "MoshSessionParams(udpPort=$udpPort)"
}

/** Where a Mosh session listens. The key is the session's only secret, so it stays out of [toString]. */
data class MoshBootstrapResult(val serverIp: String, val udpPort: Int, val keyBase64: String) {
    override fun toString() = "MoshBootstrapResult(serverIp=$serverIp, udpPort=$udpPort)"
}

/** Starts mosh-server on a host, over SSH. */
object MoshBootstrapper {
    private const val DEFAULT_SERVER_COMMAND = "mosh-server"
    private const val COMMAND_NOT_FOUND = 127

    private val connectLine = Regex("""^MOSH CONNECT (\d{1,5}) (\S+)\s*$""")

    /**
     * Characters no shell gives a meaning beyond `~` and `VAR=value`, so that a profile can say
     * `~/bin/mosh-server` or `LC_ALL=C.UTF-8 mosh-server`, but not run a second command.
     */
    private val safeCommand = Regex("""[A-Za-z0-9_./~=+:@%, -]+""")
    private val portRange = Regex("""(\d{1,5})(?::(\d{1,5}))?""")
    private val notFound = Regex("not found|no such file|unknown command", RegexOption.IGNORE_CASE)

    /** The last valid `MOSH CONNECT` line of [output], which can have a banner or MOTD around it. */
    fun parseMoshConnect(output: String): MoshSessionParams? =
        parseMoshConnect(output, MoshCrypto::parseBase64Key)

    internal fun parseMoshConnect(
        output: String,
        parseKey: (String) -> ByteArray,
    ): MoshSessionParams? = output.lineSequence().mapNotNull { parseLine(it, parseKey) }.lastOrNull()

    private fun parseLine(line: String, parseKey: (String) -> ByteArray): MoshSessionParams? {
        val (port, key) = connectLine.find(line)?.destructured ?: return null
        val udpPort = port.toInt().takeIf { it in 1..65535 } ?: return null
        return try {
            val keyBytes = parseKey(key)
            keyBytes.fill(0)
            MoshSessionParams(udpPort, key)
        } catch (_: MoshCryptoException) {
            null
        }
    }

    /** Throws [MoshBootstrapException] if the profile's settings could do more than start mosh-server. */
    fun buildServerCommand(profile: HostProfile): String {
        val server = profile.moshServerCommand.trim().ifEmpty { DEFAULT_SERVER_COMMAND }
        if (!safeCommand.matches(server)) {
            throw MoshBootstrapException(
                "The mosh-server command contains characters that aren't allowed: ${sanitizeMoshMessage(server)}",
            )
        }
        val ports = profile.moshPortRange.trim()
        if (ports.isNotEmpty() && !isPortRange(ports)) {
            throw MoshBootstrapException(
                "The Mosh port range should look like 60001 or 60000:61000, not ${sanitizeMoshMessage(ports)}",
            )
        }
        return buildString {
            append(server).append(" new -s -c 256 -l LANG=en_US.UTF-8")
            if (ports.isNotEmpty()) append(" -p ").append(ports)
        }
    }

    private fun isPortRange(text: String): Boolean {
        val match = portRange.matchEntire(text) ?: return false
        val low = match.groupValues[1].toInt()
        val high = match.groupValues[2].ifEmpty { match.groupValues[1] }.toInt()
        return low in 1..65535 && high in low..65535
    }

    /** Throws [MoshBootstrapException] if the host has no working mosh-server; SSH errors pass through. */
    suspend fun bootstrap(
        connector: SshConnector,
        profile: HostProfile,
        lookup: HostLookup,
        interaction: SshInteraction,
        options: SshConnectOptions = SshConnectOptions(),
    ): MoshBootstrapResult {
        val command = buildServerCommand(profile)
        val result = connector.execCommand(profile, lookup, interaction, command, options = options)
        val session = parseMoshConnect(result.stdout) ?: throw MoshBootstrapException(describeFailure(profile, result))
        return MoshBootstrapResult(
            serverIp = result.resolvedRemoteAddress.ifBlank { profile.hostname },
            udpPort = session.udpPort,
            keyBase64 = session.keyBase64,
        )
    }

    private fun describeFailure(profile: HostProfile, result: SshExecResult): String {
        val host = sanitizeMoshMessage(profile.hostname)
        // First: what else is printed in this case ends in "No such file or directory".
        if (result.stderr.contains("UTF-8 native locale")) {
            return "mosh-server found no UTF-8 locale on $host. Install en_US.UTF-8 there, " +
                "or set the host's mosh-server command to: LC_ALL=C.UTF-8 mosh-server"
        }
        // In one line with the command's name, as shells also warn of locale files that are not found.
        val binary = profile.moshServerCommand.trim().ifEmpty { DEFAULT_SERVER_COMMAND }
            .substringAfterLast(' ').substringAfterLast('/')
        if (result.exitCode == COMMAND_NOT_FOUND ||
            result.stderr.lineSequence().any { binary in it && notFound.containsMatchIn(it) }
        ) {
            return "mosh-server isn't installed on $host. Install the mosh package there, " +
                "or set the path of mosh-server in the host's settings."
        }
        val detail = result.stderr.lineSequence().map(::sanitizeMoshMessage).lastOrNull(String::isNotEmpty)
        return "mosh-server didn't start on $host" +
            (detail ?: "exit status ${result.exitCode}").let { ": $it" }
    }
}

private const val MAX_MOSH_MESSAGE_LENGTH = 512

/**
 * Strips C0 (`0x00..0x1F`, replacing CR/LF/TAB with spaces), DEL (`0x7F`), and C1 (`0x80..0x9F`)
 * control characters and caps length so remote stderr/disconnect text cannot inject VT/OSC sequences.
 * BiDi controls go too: they could make the text read differently from what it is.
 */
internal fun sanitizeMoshMessage(raw: String, maxLength: Int = MAX_MOSH_MESSAGE_LENGTH): String {
    val out = StringBuilder(minOf(raw.length, maxLength))
    for (ch in raw) {
        if (out.length >= maxLength) break
        when {
            ch == '\r' || ch == '\n' || ch == '\t' -> if (out.isNotEmpty()) out.append(' ')
            ch.code == 0x20 -> if (out.isNotEmpty()) out.append(' ')
            isBidiControl(ch.code) -> Unit
            ch.code in 0x21..0x7E || ch.code > 0x9F -> out.append(ch)
        }
    }
    return out.toString().trimEnd()
}

private fun isBidiControl(code: Int): Boolean =
    code == 0x061C || code == 0x200E || code == 0x200F || code in 0x202A..0x202E || code in 0x2066..0x2069
