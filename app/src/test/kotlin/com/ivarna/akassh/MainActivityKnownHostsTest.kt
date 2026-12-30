package com.ivarna.akassh

import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.KnownHostEntry
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.core.vault.SoftwareAesGcmVaultCipher
import com.ivarna.akassh.core.vault.VaultCipher
import com.ivarna.akassh.core.vault.VaultCryptoException
import com.ivarna.akassh.core.vault.VaultRepository
import com.ivarna.akassh.core.vault.VaultState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivityKnownHostsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val baseCipher = SoftwareAesGcmVaultCipher(ByteArray(32) { 7 })

    private inner class HookedCipher(var onEncrypt: () -> Unit = {}) : VaultCipher by baseCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray {
            onEncrypt()
            return baseCipher.encrypt(plaintext)
        }
    }

    private fun known(host: String, algorithm: String) = KnownHostEntry(
        hostKeyId = host,
        algorithm = algorithm,
        fingerprintSha256 = "SHA256:$host",
        keyBase64 = "AAAA",
    )

    @Test
    fun clearAllKnownHosts_clearsAllEntriesInSingleWrite_withoutError() = runTest {
        var encryptCount = 0
        val cipher = HookedCipher { encryptCount++ }
        val vault = VaultRepository(File(folder.root, "vault/vault.enc"), cipher)
        vault.unlock()
        vault.save(known("h1:22", "ssh-ed25519"))
        vault.save(known("h2:22", "ssh-rsa"))
        vault.save(known("h3:2222", "ssh-ed25519"))

        encryptCount = 0
        val errors = mutableListOf<String>()
        clearAllKnownHosts(vault) { errors += it }

        assertEquals(1, encryptCount)
        assertTrue(vault.findAll().isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun clearAllKnownHosts_surfacesVaultErrors_andFallsBackWhenMessageMissing() = runTest {
        val cipher = HookedCipher()
        val vault = VaultRepository(File(folder.root, "vault/vault.enc"), cipher)
        vault.unlock()
        vault.save(known("h1:22", "ssh-ed25519"))
        vault.save(known("h2:22", "ssh-rsa"))

        val errors = mutableListOf<String>()

        cipher.onEncrypt = { throw VaultCryptoException("disk full") }
        clearAllKnownHosts(vault) { errors += it }
        assertEquals(listOf("disk full"), errors)
        assertEquals(2, vault.findAll().size)

        cipher.onEncrypt = { throw IOException() }
        clearAllKnownHosts(vault) { errors += it }
        assertEquals(listOf("disk full", "Couldn't clear known hosts"), errors)
        assertEquals(2, vault.findAll().size)

        cipher.onEncrypt = {}
        vault.lock()
        clearAllKnownHosts(vault) { errors += it }
        assertEquals(listOf("disk full", "Couldn't clear known hosts", "The vault is locked"), errors)
    }

    @Test
    fun clearAllKnownHosts_rethrowsCancellationException_withoutSurfacingError() = runBlocking {
        val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "vault-cancel-test") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val releaseEncrypt = CountDownLatch(1)
        try {
            val encryptEntered = CompletableDeferred<Unit>()
            var blockNextEncrypt = false
            val cipher = HookedCipher {
                if (blockNextEncrypt) {
                    encryptEntered.complete(Unit)
                    assertTrue(releaseEncrypt.await(5, TimeUnit.SECONDS))
                }
            }
            val vault = VaultRepository(File(folder.root, "vault/vault.enc"), cipher, ioDispatcher = ioDispatcher)
            vault.unlock()
            vault.save(known("h1:22", "ssh-ed25519"))
            vault.save(known("h2:22", "ssh-rsa"))

            blockNextEncrypt = true
            val holder = launch(ioDispatcher) {
                vault.upsertHost(HostProfile(id = "busy", name = "busy", hostname = "busy.example", username = "me"))
            }
            encryptEntered.await()

            val errors = mutableListOf<String>()
            var caughtCancellation: CancellationException? = null
            val clearJob = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    clearAllKnownHosts(vault) { errors += it }
                    fail("Expected CancellationException to be rethrown")
                } catch (e: CancellationException) {
                    caughtCancellation = e
                    throw e
                }
            }
            clearJob.cancel()
            releaseEncrypt.countDown()

            holder.join()
            clearJob.join()

            assertNotNull(caughtCancellation)
            assertTrue(clearJob.isCancelled)
            assertTrue(errors.isEmpty())
            assertEquals(2, vault.findAll().size)
        } finally {
            releaseEncrypt.countDown()
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }
    }

    private fun mainSourceFile(relativePath: String): String {
        val candidates = listOf(
            File("src/main/kotlin/com/ivarna/akassh/$relativePath"),
            File("app/src/main/kotlin/com/ivarna/akassh/$relativePath"),
        )
        return candidates.first { it.isFile }.readText()
    }

    @Test
    fun mainActivityAndDialogs_enforceVaultMutationContract_bug001_arch005() {
        val mainSrc = mainSourceFile("MainActivity.kt")
        val hostsSrc = mainSourceFile("ui/screens/HostsScreen.kt")
        val editorSrc = mainSourceFile("ui/screens/HostEditorSheet.kt")
        val importSrc = mainSourceFile("ui/screens/SshConfigImportDialog.kt")
        val tunnelsSrc = mainSourceFile("ui/screens/TunnelsScreen.kt")

        // BUG-001: MainActivity must never wrap suspending vault mutations in runCatching.
        assertTrue(
            "MainActivity must not use runCatching around suspending vault mutations (swallows CancellationException)",
            !mainSrc.contains("runCatching { vault."),
        )

        // ARCH-005: Editor/import callbacks must be suspending and awaited by dialogs before dismiss.
        assertTrue("HostsScreen.onSaveHost must be suspend", hostsSrc.contains("onSaveHost: suspend (HostProfile) -> Unit"))
        assertTrue("HostsScreen.onSaveAndConnect must be suspend", hostsSrc.contains("onSaveAndConnect: suspend (HostProfile) -> Unit"))
        assertTrue(
            "HostsScreen.onImportConfig must be suspend",
            hostsSrc.contains("onImportConfig: suspend (List<HostProfile>, List<PortForwardRule>) -> Unit"),
        )
        assertTrue("HostEditorDialog.onSave must be suspend", editorSrc.contains("onSave: suspend (HostProfile) -> Unit"))
        assertTrue(
            "SshConfigImportDialog.onImport must be suspend",
            importSrc.contains("onImport: suspend (List<HostProfile>, List<PortForwardRule>) -> Unit"),
        )
        assertTrue("TunnelsScreen.onSaveRule must be suspend", tunnelsSrc.contains("onSaveRule: suspend (PortForwardRule) -> Unit"))

        // ARCH-005: Dialogs must not dismiss synchronously before persistence.
        assertTrue(
            "HostsScreen must not call closeDialog() synchronously before onSaveHost",
            !Regex("""closeDialog\(\)\s*\n\s*onSaveHost\(""").containsMatchIn(hostsSrc),
        )
        assertTrue(
            "HostsScreen must not call closeDialog() synchronously before onSaveAndConnect",
            !Regex("""closeDialog\(\)\s*\n\s*if \(save\) onSaveAndConnect\(""").containsMatchIn(hostsSrc),
        )
        assertTrue(
            "HostsScreen must not call closeDialog() synchronously before onImportConfig",
            !Regex("""closeDialog\(\)\s*\n\s*onImportConfig\(""").containsMatchIn(hostsSrc),
        )
        assertTrue(
            "TunnelsScreen must not clear editingId synchronously before onSaveRule",
            !Regex("""editingId = null[\s\S]{0,200}?onSaveRule\(""").containsMatchIn(tunnelsSrc),
        )

        // ARCH-005: TunnelsScreen delete path must not duplicate onStopTunnel before onDeleteRule.
        val deleteBlock = tunnelsSrc.substringAfter("title = \"Delete \${rule.title}?\"")
            .substringBefore("onDismiss = { deletingId = null }")
        assertTrue(
            "TunnelsScreen delete confirmation must not redundantly call onStopTunnel before onDeleteRule",
            !deleteBlock.contains("onStopTunnel("),
        )
        assertTrue(
            "MainActivity onDeleteHost must not stop tunnels before vault.deleteHost succeeds",
            !Regex("""tunnels\.stopTunnelsForHost\(hostId\)[\s\S]{0,80}?vault\.deleteHost\(""").containsMatchIn(mainSrc),
        )
        assertTrue(
            "MainActivity onDeleteRule must not stop tunnel before vault.deleteTunnel succeeds",
            !Regex("""tunnels\.stopTunnel\(ruleId\)[\s\S]{0,80}?vault\.deleteTunnel\(""").containsMatchIn(mainSrc),
        )
        assertTrue("HostEditorDialog must route saves through runDialogSubmit", editorSrc.contains("runDialogSubmit("))
        assertTrue("SshConfigImportDialog must route imports through runDialogSubmit", importSrc.contains("runDialogSubmit("))
        assertTrue("TunnelsScreen must route saves through saveTunnelRule", tunnelsSrc.contains("saveTunnelRule("))
    }

    @Test
    fun launchVaultMutation_rethrowsCancellationException_andDeleteRunsTeardownOnlyAfterPersist() = runBlocking {
        val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "vault-mut-test") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val releaseEncrypt = CountDownLatch(1)
        try {
            val encryptEntered = CompletableDeferred<Unit>()
            var blockNextEncrypt = false
            val events = mutableListOf<String>()
            var failEncrypt: (() -> Unit)? = null
            val cipher = HookedCipher {
                failEncrypt?.invoke()
                events += "encrypt"
                if (blockNextEncrypt) {
                    encryptEntered.complete(Unit)
                    assertTrue(releaseEncrypt.await(5, TimeUnit.SECONDS))
                }
            }
            val vault = VaultRepository(File(folder.root, "vault/mut.enc"), cipher, ioDispatcher = ioDispatcher)
            vault.unlock()
            val targetHost = HostProfile(id = "h1", name = "web", hostname = "web.example", username = "me")
            val targetRule = PortForwardRule(
                id = "r1",
                name = "pg",
                hostId = "h1",
                direction = ForwardDirection.LOCAL,
                localPort = 5433,
                remoteHost = "127.0.0.1",
                remotePort = 5432,
            )
            vault.upsertHost(targetHost)
            vault.upsertTunnel(targetRule)

            // 1. Cancelling a suspended launchVaultMutation must propagate CancellationException without error callback.
            blockNextEncrypt = true
            val holder = launch(ioDispatcher) {
                vault.upsertHost(HostProfile(id = "busy", name = "busy", hostname = "busy.example", username = "me"))
            }
            encryptEntered.await()

            val errors = mutableListOf<String>()
            val stopped = mutableListOf<String>()
            val deleteJob = launchVaultMutation(
                fallbackError = "Couldn't delete host",
                onError = { errors += it },
            ) {
                deleteHostAndStopTunnels(vault, "h1") { stopped += "host:$it" }
            }
            // Yield until deleteJob suspends on vault mutex, then cancel it.
            while (!deleteJob.isActive) { /* wait */ }
            deleteJob.cancel()
            releaseEncrypt.countDown()
            holder.join()
            deleteJob.join()

            assertTrue("Cancelled launchVaultMutation job must be cancelled", deleteJob.isCancelled)
            assertTrue("Cancellation must not surface an error toast", errors.isEmpty())
            assertTrue("Cancelled delete must not stop tunnels", stopped.isEmpty())
            assertTrue(
                "Cancelled delete must leave host in vault",
                (vault.state.value as VaultState.Unlocked).data.hosts.any { it.id == "h1" },
            )

            // 2. Failed vault.deleteTunnel must surface error (with blank/null fallback) and NOT stop tunnel.
            blockNextEncrypt = false
            failEncrypt = { throw VaultCryptoException("disk full") }
            launchVaultMutation("Couldn't delete tunnel", { errors += it }) {
                deleteTunnelAndStop(vault, "r1") { stopped += "rule:$it" }
            }.join()
            failEncrypt = { throw IOException("   ") }
            launchVaultMutation("Couldn't delete host", { errors += it }) {
                deleteHostAndStopTunnels(vault, "h1") { stopped += "host:$it" }
            }.join()

            assertEquals(listOf("disk full", "Couldn't delete host"), errors)
            assertTrue("Failed vault delete must not stop tunnels", stopped.isEmpty())
            assertEquals(1, (vault.state.value as VaultState.Unlocked).data.tunnels.size)

            // 3. Successful deleteTunnel and deleteHost stop tunnels strictly AFTER vault persistence succeeds.
            failEncrypt = null
            events.clear()
            launchVaultMutation("Couldn't delete tunnel", { errors += it }) {
                deleteTunnelAndStop(vault, "r1") {
                    events += "stop-rule:$it"
                    stopped += "rule:$it"
                }
            }.join()
            assertEquals(listOf("encrypt", "stop-rule:r1"), events)
            assertTrue((vault.state.value as VaultState.Unlocked).data.tunnels.isEmpty())

            events.clear()
            launchVaultMutation("Couldn't delete host", { errors += it }) {
                deleteHostAndStopTunnels(vault, "h1") {
                    events += "stop-host:$it"
                    stopped += "host:$it"
                }
            }.join()
            assertEquals(listOf("encrypt", "stop-host:h1"), events)
            assertFalse((vault.state.value as VaultState.Unlocked).data.hosts.any { it.id == "h1" })
            assertEquals(listOf("rule:r1", "host:h1"), stopped)
            assertEquals(listOf("disk full", "Couldn't delete host"), errors)
        } finally {
            releaseEncrypt.countDown()
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }
    }
}
