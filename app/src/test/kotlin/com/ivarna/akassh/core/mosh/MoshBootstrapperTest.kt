package com.ivarna.akassh.core.mosh

import com.ivarna.akassh.core.ssh.HostKeyPrompt
import com.ivarna.akassh.core.ssh.KeyboardInteractiveField
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshExecResult
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.SshKeyRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MoshBootstrapperTest {

    private val key = "AAECAwQFBgcICQoLDA0ODw"
    private val profile = HostProfile(id = "a", name = "a", hostname = "a.example.com", username = "akane")

    @Test
    fun connectLine_isParsed() {
        assertEquals(MoshSessionParams(60001, key), MoshBootstrapper.parseMoshConnect("MOSH CONNECT 60001 $key"))
        assertEquals(MoshSessionParams(1, key), MoshBootstrapper.parseMoshConnect("\r\nMOSH CONNECT 1 $key\r\n"))
        assertEquals(MoshSessionParams(65535, key), MoshBootstrapper.parseMoshConnect("MOSH CONNECT 65535 $key \n"))
    }

    @Test
    fun connectLine_isFoundBetweenOtherOutput() {
        val output = """
            |Welcome to Ubuntu 26.04 LTS
            |  * To use it, wait for MOSH CONNECT 1234 $key
            |MOSH CONNECT soon
            |MOSH CONNECT 99999 $key
            |
            |MOSH CONNECT 60002 $key
            |
            |mosh-server (mosh 1.4.0) [build mosh 1.4.0]
        """.trimMargin()
        assertEquals(MoshSessionParams(60002, key), MoshBootstrapper.parseMoshConnect(output))
    }

    @Test
    fun connectLine_isRejectedWithABadPortOrKey() {
        val bad = listOf(
            "",
            "MOSH CONNECT",
            "MOSH CONNECT 0 $key",
            "MOSH CONNECT 65536 $key",
            "MOSH CONNECT -1 $key",
            "MOSH CONNECT 999999999999 $key",
            "MOSH CONNECT 60001",
            "MOSH CONNECT 60001 ${key.dropLast(1)}",
            "MOSH CONNECT 60001 ${key}A",
            "MOSH CONNECT 60001 ${key.dropLast(1)}!",
            "MOSH CONNECT 60001 $key extra",
        )
        for (line in bad) assertNull(line, MoshBootstrapper.parseMoshConnect(line))
    }

    @Test
    fun key_staysOutOfToString() {
        assertFalse(MoshSessionParams(1, key).toString().contains(key))
        assertFalse(MoshBootstrapResult("192.0.2.1", 1, key).toString().contains(key))
    }

    @Test
    fun parseMoshConnect_zeroesTransientDecodedKeyBytes() {
        val capturedKeys = mutableListOf<ByteArray>()
        val parsed = MoshBootstrapper.parseMoshConnect("MOSH CONNECT 60001 $key\n") { raw ->
            MoshCrypto.parseBase64Key(raw).also { capturedKeys += it }
        }
        assertEquals(MoshSessionParams(60001, key), parsed)
        assertEquals(1, capturedKeys.size)
        assertEquals(MoshCrypto.KEY_BYTES, capturedKeys[0].size)
        assertTrue(
            "parseMoshConnect must zero transient decoded 16-byte Mosh key",
            capturedKeys[0].all { it == 0.toByte() },
        )
    }

    @Test
    fun command_isBuiltFromTheProfile() {
        val base = "new -s -c 256 -l LANG=en_US.UTF-8"
        fun command(server: String, ports: String = "") =
            MoshBootstrapper.buildServerCommand(profile.copy(moshServerCommand = server, moshPortRange = ports))

        assertEquals("mosh-server $base", MoshBootstrapper.buildServerCommand(profile))
        assertEquals("mosh-server $base", command("  "))
        assertEquals("~/bin/mosh-server $base -p 60001", command("~/bin/mosh-server", " 60001 "))
        assertEquals(
            "LC_ALL=C.UTF-8 /opt/mosh/bin/mosh-server $base -p 60000:61000",
            command("LC_ALL=C.UTF-8 /opt/mosh/bin/mosh-server", "60000:61000"),
        )
    }

    @Test
    fun command_refusesShellSyntax() {
        val commands = listOf(
            "mosh-server; rm -rf ~", "mosh-server && id", "mosh-server | sh", "mosh-server\nid", "\$(id)", "`id`",
            "mosh-server > /tmp/x", "mosh-server \$HOME", "'mosh-server'", "\"mosh-server\"", "mosh-server #",
            "mosh-server \\", "{id,}", "mosh*",
        )
        for (command in commands) {
            assertThrows(command, MoshBootstrapException::class.java) {
                MoshBootstrapper.buildServerCommand(profile.copy(moshServerCommand = command))
            }
        }
        val ranges = listOf(
            "60001; id", "60001 60002", "60001:", ":60001", "61000:60000", "0", "0:10", "65536", "1:99999", "-1",
            "a", "60001\nid", "1:2:3",
        )
        for (range in ranges) {
            assertThrows(range, MoshBootstrapException::class.java) {
                MoshBootstrapper.buildServerCommand(profile.copy(moshPortRange = range))
            }
        }
    }

    @Test
    fun bootstrap_usesTheAddressOfTheSshConnection() {
        val connector = FakeConnector(SshExecResult(0, "MOSH CONNECT 60001 $key\n", "", "192.0.2.7"))
        assertEquals(MoshBootstrapResult("192.0.2.7", 60001, key), bootstrap(connector))
        assertEquals(listOf(MoshBootstrapper.buildServerCommand(profile)), connector.commands)
    }

    @Test
    fun bootstrap_explainsWhatWentWrong() {
        fun failure(exitCode: Int, stdout: String, stderr: String): String =
            assertThrows(MoshBootstrapException::class.java) {
                bootstrap(FakeConnector(SshExecResult(exitCode, stdout, stderr, "192.0.2.7")))
            }.message.orEmpty()

        assertTrue(failure(127, "", "").contains("isn't installed on a.example.com"))
        assertTrue(failure(1, "", "zsh: command not found: mosh-server\n").contains("isn't installed"))
        assertTrue(failure(1, "", "mosh-server needs a UTF-8 native locale to run.\n").contains("LC_ALL=C.UTF-8"))
        assertTrue(failure(1, "", "warning\nbind: Address already in use\n\n").endsWith(": bind: Address already in use"))
        assertTrue(failure(3, "hello", "").endsWith("exit status 3"))
    }

    /** The stderr of mosh-server 1.4.0 on a host without the locale it was started with. */
    @Test
    fun missingLocale_isNotReportedAsMissingServer() {
        val stderr = """
            mosh-server needs a UTF-8 native locale to run.

            Unfortunately, the local environment (LANG=en_US.UTF-8) specifies
            the character set "US-ASCII",

            The client-supplied environment (LANG=en_US.UTF-8) specifies
            the character set "US-ASCII".

            locale: Cannot set LC_CTYPE to default locale: No such file or directory
            locale: Cannot set LC_MESSAGES to default locale: No such file or directory
            locale: Cannot set LC_ALL to default locale: No such file or directory
            LANG=en_US.UTF-8
        """.trimIndent()
        val message = failure(1, stderr)
        assertTrue(message, message.contains("LC_ALL=C.UTF-8 mosh-server"))
    }

    @Test
    fun setlocaleWarning_isNotReportedAsMissingServer() {
        val warning = "bash: warning: setlocale: LC_ALL: cannot change locale (en_US.UTF-8): No such file or directory\n"
        val message = failure(1, warning + "bind: Address already in use\n")
        assertTrue(message, message.endsWith(": bind: Address already in use"))

        val notInstalled = failure(1, warning + "sh: 1: mosh-server: not found\n")
        assertTrue(notInstalled, notInstalled.contains("isn't installed"))
    }

    @Test
    fun missingConfiguredCommand_isReportedAsMissingServer() {
        val message = failure(
            1,
            "bash: /home/me/bin/mosh-1.4: No such file or directory\n",
            profile.copy(moshServerCommand = "LC_ALL=C.UTF-8 ~/bin/mosh-1.4"),
        )
        assertTrue(message, message.contains("isn't installed"))
    }

    @Test
    fun remoteText_cannotReorderTheMessage() {
        val bidi = listOf(0x061C, 0x200E, 0x200F) + (0x202A..0x202E) + (0x2066..0x2069)
        val message = failure(1, bidi.joinToString("") { "a${it.toChar()}" } + "\u05D0 end")
        assertTrue(message, message.endsWith(": " + "a".repeat(bidi.size) + "\u05D0 end"))
    }

    private fun failure(exitCode: Int, stderr: String, of: HostProfile = profile): String =
        assertThrows(MoshBootstrapException::class.java) {
            bootstrap(FakeConnector(SshExecResult(exitCode, "", stderr, "192.0.2.7")), of)
        }.message.orEmpty()

    @Test
    fun bootstrap_sanitizesControlSequencesAndBoundsRemoteStderr() {
        fun failure(exitCode: Int, stderr: String): String =
            assertThrows(MoshBootstrapException::class.java) {
                bootstrap(FakeConnector(SshExecResult(exitCode, "", stderr, "192.0.2.7")))
            }.message.orEmpty()

        val payload = "\u001b]52;c;cHduZWQ=\u0007\u001b[2J\u001b[HFake error\u009dtitle\u009c\u0000\u007f"
        val message = failure(1, payload)
        assertTrue("expected readable text in: $message", message.contains("Fake error"))
        assertNoControlChars(message)

        val onlyControls = failure(42, "\u001b\u0007\u009b\u007f\r\n")
        assertTrue("expected exit status fallback in: $onlyControls", onlyControls.endsWith("exit status 42"))
        assertNoControlChars(onlyControls)

        val longStderr = "x".repeat(2_000)
        val bounded = failure(1, longStderr)
        assertTrue("expected bounded message length, was ${bounded.length}", bounded.length <= 600)

        val badCommandMessage = assertThrows(MoshBootstrapException::class.java) {
            MoshBootstrapper.buildServerCommand(profile.copy(moshServerCommand = "mosh\u001b]52;c;cHduZWQ=\u0007"))
        }.message.orEmpty()
        assertNoControlChars(badCommandMessage)
    }

    private fun assertNoControlChars(text: String) {
        for (ch in text) {
            assertFalse(
                "unexpected control char U+%04X in: %s".format(ch.code, text),
                ch.code < 0x20 || ch.code == 0x7F || ch.code in 0x80..0x9F,
            )
        }
    }

    private fun bootstrap(connector: SshConnector, of: HostProfile = profile) = runBlocking {
        MoshBootstrapper.bootstrap(connector, of, NoHosts, NoInteraction, SshConnectOptions())
    }

    private class FakeConnector(private val result: SshExecResult) : SshConnector {
        val commands = mutableListOf<String>()

        override suspend fun acquire(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            options: SshConnectOptions,
        ): SshSessionLease = error("Not needed")

        override suspend fun execCommand(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            command: String,
            timeoutMs: Long,
            options: SshConnectOptions,
        ): SshExecResult {
            commands += command
            return result
        }
    }

    private object NoHosts : HostLookup {
        override fun findHost(hostId: String): HostProfile? = null
        override fun findKey(keyId: String): SshKeyRecord? = null
    }

    private object NoInteraction : SshInteraction {
        override suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean = error("Unexpected prompt")
        override suspend fun promptPassword(hostLabel: String, username: String): String? = error("Unexpected prompt")
        override suspend fun promptPassphrase(keyName: String): String? = error("Unexpected prompt")
        override suspend fun promptKeyboardInteractive(
            name: String,
            instruction: String,
            fields: List<KeyboardInteractiveField>,
        ): List<String>? = error("Unexpected prompt")
    }
}
