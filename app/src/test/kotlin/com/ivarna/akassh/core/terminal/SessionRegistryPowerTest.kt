package com.ivarna.akassh.core.terminal

import com.ivarna.akassh.core.mosh.MoshPowerState
import com.ivarna.akassh.core.mosh.MoshSspTransport
import com.ivarna.akassh.core.ssh.host
import com.ivarna.akassh.core.utils.FakePrefsContext
import com.ivarna.akassh.core.vault.ConnectionProtocol
import com.ivarna.akassh.core.vault.VaultCipher
import com.ivarna.akassh.core.vault.VaultRepository
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** What [SessionRegistry.applyMoshPowerState] does to sessions that are open already. */
class SessionRegistryPowerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val ctx = FakePrefsContext()
    private val web = host("web").copy(protocol = ConnectionProtocol.MOSH)

    /** Never started, as no terminal is ever laid out. */
    private val transports = mutableListOf<MoshSspTransport>()
    private lateinit var registry: SessionRegistry

    @Before
    fun setUp() {
        val plain = object : VaultCipher {
            override fun encrypt(plaintext: ByteArray) = plaintext
            override fun decrypt(ciphertext: ByteArray) = ciphertext
        }
        val vault = VaultRepository(File(temp.root, "vault.enc"), plain, ioDispatcher = Dispatchers.Unconfined)
        runBlocking {
            vault.unlock()
            vault.upsertHost(web)
        }
        registry = SessionRegistry(
            vault = vault,
            scope = CoroutineScope(Dispatchers.Unconfined),
            createSsh = { _, _ -> error("Only Mosh here") },
            createMosh = { _, power ->
                MoshSspTransport("127.0.0.1", 60001, "AAECAwQFBgcICQoLDA0ODw", power).also { transports += it }
            },
            startTunnels = { _, _ -> },
            onCountChanged = {},
        )
    }

    private fun states() = transports.map { it.powerStateForTest }

    @Test
    fun `open Mosh sessions follow the power state, and ended ones are left alone`() {
        repeat(2) { assertTrue(registry.openSession(ctx, web) is OpenSessionResult.Opened) }
        assertEquals(List(2) { MoshPowerState.FOREGROUND }, states())

        registry.applyMoshPowerState(MoshPowerState.BACKGROUND_ECO)
        assertEquals(List(2) { MoshPowerState.BACKGROUND_ECO }, states())

        // Has the main thread process the end of the session, as its message queue doesn't run here.
        TerminalSession::class.java
            .getDeclaredMethod("handleMessage", Int::class.java, Int::class.java, String::class.java)
            .apply { isAccessible = true }
            .invoke(registry.sessions.value.first().session, 4, -1, "")
        registry.applyMoshPowerState(MoshPowerState.BACKGROUND_ALWAYS)

        assertEquals(listOf(MoshPowerState.BACKGROUND_ECO, MoshPowerState.BACKGROUND_ALWAYS), states())
        registry.closeAll(ctx)
    }
}
