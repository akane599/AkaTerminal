package com.ivarna.akassh.ui

import androidx.biometric.BiometricManager.Authenticators
import com.ivarna.akassh.core.vault.ConnectionProtocol
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.ui.screens.ForwardDraft
import com.ivarna.akassh.ui.screens.ForwardDraftErrors
import com.ivarna.akassh.ui.screens.HostField
import com.ivarna.akassh.ui.screens.hostProblems
import com.ivarna.akassh.ui.screens.matching
import com.ivarna.akassh.ui.screens.sortedHosts
import com.ivarna.akassh.ui.screens.vaultAuthenticators
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The logic behind the screens that needs no Compose. */
class UiHelpersTest {

    private fun host(id: String, name: String = id, jump: String? = null, connectedAt: Long = 0) = HostProfile(
        id = id,
        name = name,
        hostname = "$id.example.com",
        username = "akane",
        jumpHostId = jump,
        lastConnectedAt = connectedAt,
    )

    // Hosts

    @Test
    fun `the latest connection comes first, then names whatever their case`() {
        val hosts = listOf(host("b"), host("C"), host("a"), host("old", connectedAt = 1), host("new", connectedAt = 2))
        assertEquals(listOf("new", "old", "a", "b", "C"), sortedHosts(hosts).map { it.id })
    }

    @Test
    fun `a host without a name sorts by what is shown for it`() {
        val hosts = listOf(host("x", name = "bastion"), host("y", name = ""))
        assertEquals(listOf("y", "x"), sortedHosts(hosts).map { it.id })
    }

    @Test
    fun `a search looks at the name, the address and the user`() {
        val hosts = listOf(host("web", name = "Shop"), host("db").copy(username = "postgres"))
        fun found(query: String) = hosts.matching(query).map { it.id }

        assertEquals(listOf("web"), found(" shop "))
        assertEquals(listOf("web"), found("WEB.example"))
        assertEquals(listOf("db"), found("postg"))
        assertEquals(listOf("web", "db"), found(""))
        assertEquals(emptyList<String>(), found("nothing"))
    }

    // Host editor

    @Test
    fun `a complete host has no problems`() {
        assertEquals(emptyMap<HostField, String>(), hostProblems(host("a", jump = "b"), listOf(host("b"))))
        assertEquals(emptyMap<HostField, String>(), hostProblems(host("a").copy(hostname = "fe80::1"), emptyList()))
        assertEquals(emptyMap<HostField, String>(), hostProblems(host("a").copy(hostname = "[fe80::1]"), emptyList()))
    }

    @Test
    fun `each missing or wrong field is named`() {
        val empty = host("a").copy(hostname = " ", username = "", port = 0)
        assertEquals(setOf(HostField.HOSTNAME, HostField.PORT, HostField.USERNAME), hostProblems(empty, emptyList()).keys)

        for (hostname in listOf("me@example.com", "example.com:22")) {
            assertEquals(hostname, setOf(HostField.HOSTNAME), hostProblems(host("a").copy(hostname = hostname), emptyList()).keys)
        }
        assertEquals(setOf(HostField.PORT), hostProblems(host("a").copy(port = 65_536), emptyList()).keys)
    }

    @Test
    fun `jump hosts that lead back are refused`() {
        assertEquals(setOf(HostField.JUMP_HOST), hostProblems(host("a", jump = "b"), listOf(host("b", jump = "a"))).keys)
    }

    @Test
    fun `Mosh settings only matter for Mosh`() {
        val host = host("a").copy(moshPortRange = "none")
        assertEquals(emptySet<HostField>(), hostProblems(host, emptyList()).keys)
        assertEquals(
            setOf(HostField.MOSH_PORTS),
            hostProblems(host.copy(protocol = ConnectionProtocol.MOSH), emptyList()).keys,
        )
    }

    @Test
    fun `secret-bearing host editor fields are not persisted in rememberSaveable`() {
        val src = File("src/main/kotlin/com/ivarna/akassh/ui/screens/HostEditorSheet.kt").readText()
        assertFalse(
            "password must not use rememberSaveable",
            Regex("""var\s+password\s+by\s+rememberSaveable\b""").containsMatchIn(src),
        )
        assertFalse(
            "startupCommand can hold secrets and must not use rememberSaveable",
            Regex("""var\s+startupCommand\s+by\s+rememberSaveable\b""").containsMatchIn(src),
        )
        assertTrue(
            "startupCommand must be kept in non-saveable remember state",
            Regex("""var\s+startupCommand\s+by\s+remember\s*\{""").containsMatchIn(src),
        )
    }

    // Port forwards

    private val draft = ForwardDraft(
        name = " db ",
        hostId = "web",
        direction = ForwardDirection.LOCAL,
        bindAddress = "127.0.0.1",
        localPort = " 5433 ",
        socksPort = "1080",
        localHost = "ignored here",
        remoteHost = "10.0.0.5",
        remotePort = "5432",
        autoStart = true,
    )

    @Test
    fun `a local forward takes its own fields`() {
        assertEquals(ForwardDraftErrors(), draft.check())
        val rule = checkNotNull(draft.toRule("r"))
        assertEquals("L 127.0.0.1:5433 -> 10.0.0.5:5432", rule.summary)
        assertEquals(listOf("r", "db", "web", "127.0.0.1", true), rule.run { listOf(id, name, hostId, localHost, autoStartWithSession) })
    }

    @Test
    fun `a SOCKS proxy uses its own port and ignores the targets`() {
        val rule = checkNotNull(
            draft.copy(direction = ForwardDirection.DYNAMIC, localPort = "", remoteHost = "", remotePort = "").toRule("r"),
        )
        assertEquals(1080, rule.localPort)
        assertEquals(0, rule.remotePort)
    }

    @Test
    fun `a remote forward may leave the address to the server, but needs both ports`() {
        val remote = draft.copy(direction = ForwardDirection.REMOTE, bindAddress = "", localHost = "localhost")
        assertEquals("R :5432 -> localhost:5433", remote.toRule("r")?.summary)
        assertNotNull(remote.copy(localPort = "0").check().localPort)
        assertNotNull(remote.copy(remotePort = "0").check().remotePort)
    }

    @Test
    fun `mistakes are found at their fields, and give no rule`() {
        assertEquals("Choose a host", draft.copy(hostId = null).check().host)
        assertEquals("Enter an address", draft.copy(bindAddress = " ").check().bindAddress)
        assertEquals("An address has no spaces", draft.copy(remoteHost = "a b").check().remoteHost)
        assertEquals("Enter a port", draft.copy(remotePort = "").check().remotePort)
        assertEquals("Use 1 to 65535", draft.copy(remotePort = "65536").check().remotePort)
        assertNull("any free port", draft.copy(localPort = "0").check().localPort)
        assertNull(draft.copy(localPort = "x").toRule("r"))
        assertNull(draft.copy(hostId = null).toRule("r"))
    }

    // App lock

    @Test
    fun `the screen lock always works, with weak biometrics only where strong ones can't join it`() {
        val strong = Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL
        val weak = Authenticators.BIOMETRIC_WEAK or Authenticators.DEVICE_CREDENTIAL
        assertEquals(
            listOf(strong, strong, weak, weak, strong, strong),
            listOf(26, 27, 28, 29, 30, 36).map { vaultAuthenticators(it) },
        )
    }
}
