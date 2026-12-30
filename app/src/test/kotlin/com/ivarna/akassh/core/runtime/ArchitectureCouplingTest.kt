package com.ivarna.akassh.core.runtime

import com.ivarna.akassh.core.mosh.MoshSspTransport
import com.ivarna.akassh.core.ssh.FakeInteraction
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshConnector
import com.ivarna.akassh.core.ssh.SshExecResult
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.SshSessionLease
import com.ivarna.akassh.core.ssh.SshShellTransport
import com.ivarna.akassh.core.ssh.host
import com.ivarna.akassh.core.terminal.OpenSessionResult
import com.ivarna.akassh.core.terminal.SessionRegistry
import com.ivarna.akassh.core.terminal.TerminalHost
import com.ivarna.akassh.core.utils.FakePrefsContext
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.VaultCipher
import com.ivarna.akassh.core.vault.VaultRepository
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Structural regression checks for ARCH-004 and ARCH-001: acyclic core layers, single composition root, managed scopes. */
class ArchitectureCouplingTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun mainKotlinRoot(): File {
        val candidates = listOf(
            File("src/main/kotlin/com/ivarna/akassh"),
            File("app/src/main/kotlin/com/ivarna/akassh"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate main Kotlin source directory from ${File("").absolutePath}")
    }

    @Test
    fun `core service package does not depend on runtime, MainActivity, or terminal`() {
        val serviceDir = File(mainKotlinRoot(), "core/service")
        val kotlinFiles = serviceDir.listFiles { file -> file.extension == "kt" }?.sortedBy { it.name }.orEmpty()
        assertTrue("Expected Kotlin files in $serviceDir", kotlinFiles.isNotEmpty())

        val forbiddenPrefixes = listOf(
            "import com.ivarna.akassh.core.runtime.",
            "import com.ivarna.akassh.MainActivity",
            "import com.ivarna.akassh.core.terminal.",
        )
        val violations = mutableListOf<String>()
        for (file in kotlinFiles) {
            file.readLines().forEachIndexed { index, line ->
                val trimmed = line.trim()
                if (forbiddenPrefixes.any { trimmed.startsWith(it) }) {
                    violations += "${file.name}:${index + 1}: $trimmed"
                }
            }
        }
        assertEquals("core.service must not import runtime, MainActivity, or terminal", emptyList<String>(), violations)
    }

    @Test
    fun `redundant VaultHolder and TunnelManagerHolder singletons are removed`() {
        val present = listOf(
            "com.ivarna.akassh.core.vault.VaultHolder",
            "com.ivarna.akassh.core.tunnel.TunnelManagerHolder",
        ).filter { name ->
            runCatching { Class.forName(name) }.isSuccess
        }
        assertEquals("Redundant global holder singletons should not exist", emptyList<String>(), present)
    }

    @Test
    fun `SftpClient and TunnelManager do not allocate ad-hoc CoroutineScope per call`() {
        val root = mainKotlinRoot()
        val files = listOf(
            File(root, "core/sftp/SftpClient.kt"),
            File(root, "core/tunnel/TunnelManager.kt"),
        )
        val adHocLaunch = Regex("""CoroutineScope\([^)]*\)\s*\.\s*launch\b""")
        val violations = mutableListOf<String>()
        for (file in files) {
            assertTrue("Missing expected source file $file", file.isFile)
            file.readLines().forEachIndexed { index, line ->
                if (adHocLaunch.containsMatchIn(line)) {
                    violations += "${file.name}:${index + 1}: ${line.trim()}"
                }
            }
        }
        assertEquals("Teardown/liveness paths must use an injected/member CoroutineScope", emptyList<String>(), violations)
    }

    @Test
    fun coreTerminalDoesNotImportAppRuntime_andDefaultForegroundFailsClosed() {
        val terminalDir = File(mainKotlinRoot(), "core/terminal")
        val kotlinFiles = terminalDir.listFiles { file -> file.extension == "kt" }?.sortedBy { it.name }.orEmpty()
        assertTrue("Expected Kotlin files in $terminalDir", kotlinFiles.isNotEmpty())

        val violations = mutableListOf<String>()
        for (file in kotlinFiles) {
            file.readLines().forEachIndexed { index, line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("import com.ivarna.akassh.core.runtime.")) {
                    violations += "${file.name}:${index + 1}: $trimmed"
                }
            }
        }
        assertEquals("core.terminal must not import core.runtime", emptyList<String>(), violations)

        // Standalone SessionRegistry without an explicit isAppForeground lambda must fail closed on OSC 52.
        val plain = object : VaultCipher {
            override fun encrypt(plaintext: ByteArray) = plaintext
            override fun decrypt(ciphertext: ByteArray) = ciphertext
        }
        val vault = VaultRepository(File(temp.root, "vault.enc"), plain, ioDispatcher = Dispatchers.Unconfined)
        val profile = host("web")
        runBlocking {
            vault.unlock()
            vault.upsertHost(profile)
        }
        val noConnector = object : SshConnector {
            override suspend fun acquire(
                profile: HostProfile,
                lookup: HostLookup,
                interaction: SshInteraction,
                options: SshConnectOptions,
            ): SshSessionLease = error("Never started")

            override suspend fun execCommand(
                profile: HostProfile,
                lookup: HostLookup,
                interaction: SshInteraction,
                command: String,
                timeoutMs: Long,
                options: SshConnectOptions,
            ): SshExecResult = error("Never started")
        }
        val copied = mutableListOf<String>()
        val registry = SessionRegistry(
            vault = vault,
            scope = CoroutineScope(Dispatchers.Unconfined),
            createSsh = { p, _ -> SshShellTransport(noConnector, p, vault, FakeInteraction()) },
            createMosh = { _, power -> MoshSspTransport("127.0.0.1", 60001, "AAECAwQFBgcICQoLDA0ODw", power) },
            startTunnels = { _, _ -> },
            onCountChanged = {},
            copyText = { _, text -> copied += text },
        )
        val opened = registry.openSession(FakePrefsContext(), profile) as OpenSessionResult.Opened
        registry.attachHost(
            object : TerminalHost {
                override fun show(session: TerminalSession) = Unit
                override fun onScreenUpdated() = Unit
            },
        )
        registry.sessions.value.single { it.id == opened.sessionId }.session.onCopyTextToClipboard("osc52-secret")
        assertEquals("Unconfigured SessionRegistry must fail closed for OSC 52", emptyList<String>(), copied)
    }

    @Test
    fun uiScreensDoNotDependOnAppRuntimeOrServiceSingletons_andTransferRefcountsAreNotPublic() {
        val root = mainKotlinRoot()
        val sftpScreen = File(root, "ui/screens/SftpScreen.kt")
        val terminalScreen = File(root, "ui/screens/TerminalScreen.kt")
        val sftpForbidden = listOf(
            "import com.ivarna.akassh.core.runtime.",
            "import com.ivarna.akassh.core.vault.VaultRepository",
        )
        val terminalForbidden = listOf(
            "import com.ivarna.akassh.core.service.",
            "import com.ivarna.akassh.core.terminal.TerminalWakeLock",
        )
        val violations = mutableListOf<String>()
        sftpScreen.readLines().forEachIndexed { index, line ->
            val trimmed = line.trim()
            if (sftpForbidden.any { trimmed.startsWith(it) }) {
                violations += "${sftpScreen.name}:${index + 1}: $trimmed"
            }
        }
        terminalScreen.readLines().forEachIndexed { index, line ->
            val trimmed = line.trim()
            if (terminalForbidden.any { trimmed.startsWith(it) }) {
                violations += "${terminalScreen.name}:${index + 1}: $trimmed"
            }
        }
        assertEquals("UI screens must receive dependencies from the composition root", emptyList<String>(), violations)

        // Kotlin internal functions are mangled with a module suffix in JVM bytecode; unmangled names mean public API.
        val publicTransferMutators = AppRuntime::class.java.declaredMethods
            .map { it.name }
            .filter { it == "beginSftpTransfer" || it == "endSftpTransfer" }
        assertEquals(
            "beginSftpTransfer/endSftpTransfer must not be public API on AppRuntime",
            emptyList<String>(),
            publicTransferMutators,
        )
    }
}
