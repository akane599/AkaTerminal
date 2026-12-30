package com.ivarna.akassh.ui

import androidx.biometric.BiometricManager.Authenticators
import com.ivarna.akassh.core.vault.ConnectionProtocol
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.ui.screens.ForwardDraft
import com.ivarna.akassh.ui.screens.ForwardDraftErrors
import com.ivarna.akassh.ui.screens.HostField
import com.ivarna.akassh.ui.screens.hostProblems
import com.ivarna.akassh.ui.screens.matching
import com.ivarna.akassh.ui.screens.runDialogSubmit
import com.ivarna.akassh.ui.screens.saveTunnelRule
import com.ivarna.akassh.ui.screens.sortedHosts
import com.ivarna.akassh.ui.screens.vaultAuthenticators
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException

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
    fun `spaced and Turkish Unicode usernames are accepted and searchable`() {
        val acil = host("acil", name = "Acil PC").copy(username = "ACİL DR")
        val domain = host("ad", name = "AD PC").copy(username = "HOSPITAL\\ACİL DR")
        assertEquals(emptyMap<HostField, String>(), hostProblems(acil, emptyList()))
        assertEquals(emptyMap<HostField, String>(), hostProblems(domain, emptyList()))

        for (bad in listOf("ACİL\nDR", "ACİL\tDR", "ACİL\u0000DR")) {
            assertEquals(
                setOf(HostField.USERNAME),
                hostProblems(acil.copy(username = bad), emptyList()).keys,
            )
        }

        val hosts = listOf(acil, host("other"))
        assertEquals(listOf("acil"), hosts.matching("ACİL DR").map { it.id })
        assertEquals(listOf("acil"), hosts.matching("acil").map { it.id })
        assertEquals(listOf("acil"), hosts.matching("dr").map { it.id })
    }

    @Test
    fun `compose UI does not pass local function references that ignore captured state`() {
        // Kotlin's FunctionReferenceImpl.equals() ignores captured local variables (KT-53212),
        // causing Compose and Modifier.clickable to keep stale callbacks across recompositions.
        val uiFiles = buildList {
            add(File("src/main/kotlin/com/ivarna/akassh/MainActivity.kt"))
            File("src/main/kotlin/com/ivarna/akassh/ui").walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { add(it) }
        }
        val localFunDecl = Regex("""^\s+fun\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(""")
        val unboundRef = Regex("""(?<![A-Za-z0-9_.])::([A-Za-z_][A-Za-z0-9_]*)""")
        val offenders = mutableListOf<String>()
        for (file in uiFiles) {
            val lines = file.readLines()
            val localNames = lines.mapNotNull { localFunDecl.find(it)?.groupValues?.get(1) }.toSet()
            if (localNames.isEmpty()) continue
            lines.forEachIndexed { idx, line ->
                unboundRef.findAll(line).forEach { match ->
                    val name = match.groupValues[1]
                    if (name in localNames) {
                        offenders += "${file.path}:${idx + 1}: ::$name"
                    }
                }
            }
        }
        assertEquals(
            "Local function references in Compose UI capture stale state; use lambdas `{ fn() }` instead",
            emptyList<String>(),
            offenders,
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

    @Test
    fun `secret-bearing fields across key, prompt, and host screens never use rememberSaveable`() {
        val filesToCheck = listOf(
            "src/main/kotlin/com/ivarna/akassh/ui/screens/KeysScreen.kt",
            "src/main/kotlin/com/ivarna/akassh/ui/components/SshPromptDialogs.kt",
            "src/main/kotlin/com/ivarna/akassh/ui/screens/HostsScreen.kt",
            "src/main/kotlin/com/ivarna/akassh/ui/screens/HostEditorSheet.kt",
        )
        val forbiddenSaveable = Regex(
            """\b(?:var|val)\s+(password|passphrase|keyText|startupCommand|answers)\s+(?:by|=)\s+rememberSaveable\b""",
        )
        val offenders = mutableListOf<String>()
        for (path in filesToCheck) {
            val file = File(path)
            assertTrue("Expected source file $path to exist", file.isFile)
            file.readLines().forEachIndexed { idx, line ->
                if (forbiddenSaveable.containsMatchIn(line)) {
                    offenders += "$path:${idx + 1}: ${line.trim()}"
                }
            }
        }
        assertEquals(
            "Secret-bearing UI state must use remember (never rememberSaveable); see also SecurityUiBoundariesRobolectricTest",
            emptyList<String>(),
            offenders,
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

    // Dialog submit & tunnel save ordering (ARCH-005 / BUG-001)

    @Test
    fun runDialogSubmit_dismissesOnlyOnSuccess_showsInlineErrorOnFailure_andRethrowsCancellation() = runTest {
        var dismissed = 0
        var finished = 0
        val errors = mutableListOf<String>()

        // 1. Success dismisses and resets busy state without errors.
        runDialogSubmit(
            fallbackError = "Save failed",
            onError = { errors += it },
            onFinished = { finished++ },
            onSuccess = { dismissed++ },
        ) { /* succeeds */ }
        assertEquals(1, dismissed)
        assertEquals(1, finished)
        assertEquals(emptyList<String>(), errors)

        // 2. Persistence error keeps dialog open (no dismiss), resets busy, and surfaces message or fallback.
        runDialogSubmit(
            fallbackError = "Save failed",
            onError = { errors += it },
            onFinished = { finished++ },
            onSuccess = { dismissed++ },
        ) { throw IOException("Vault is locked") }
        runDialogSubmit(
            fallbackError = "Save failed",
            onError = { errors += it },
            onFinished = { finished++ },
            onSuccess = { dismissed++ },
        ) { throw IOException("   ") }
        assertEquals(1, dismissed)
        assertEquals(3, finished)
        assertEquals(listOf("Vault is locked", "Save failed"), errors)

        // 3. CancellationException propagates without dismissing or reporting an error, while still finishing.
        var caughtCancel = false
        try {
            runDialogSubmit(
                fallbackError = "Save failed",
                onError = { errors += it },
                onFinished = { finished++ },
                onSuccess = { dismissed++ },
            ) { throw CancellationException("left composition") }
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue(caughtCancel)
        assertEquals(1, dismissed)
        assertEquals(4, finished)
        assertEquals(listOf("Vault is locked", "Save failed"), errors)
    }

    @Test
    fun saveTunnelRule_stopsActiveTunnelOnlyAfterPersistSucceedsAndEndpointChanges() = runTest {
        val original = PortForwardRule(
            id = "r1",
            name = "db",
            hostId = "web",
            direction = ForwardDirection.LOCAL,
            bindAddress = "127.0.0.1",
            localPort = 5433,
            remoteHost = "10.0.0.5",
            remotePort = 5432,
        )
        val changedPort = original.copy(localPort = 5434)
        val renamedOnly = original.copy(name = "primary db", autoStartWithSession = true)

        // 1. Failed persist must NOT stop the running tunnel.
        val stopped = mutableListOf<String>()
        var threw = false
        try {
            saveTunnelRule(
                previous = original,
                saved = changedPort,
                isActive = true,
                persistRule = { throw IOException("disk full") },
                stopTunnel = { stopped += it },
            )
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(emptyList<String>(), stopped)

        // 2. Successful persist changing endpoint stops active tunnel strictly AFTER persist.
        val events = mutableListOf<String>()
        saveTunnelRule(
            previous = original,
            saved = changedPort,
            isActive = true,
            persistRule = { events += "persist:${it.localPort}" },
            stopTunnel = { events += "stop:$it" },
        )
        assertEquals(listOf("persist:5434", "stop:r1"), events)

        // 3. Metadata-only edit or inactive tunnel does not stop anything.
        events.clear()
        saveTunnelRule(
            previous = original,
            saved = renamedOnly,
            isActive = true,
            persistRule = { events += "persist:${it.name}" },
            stopTunnel = { events += "stop:$it" },
        )
        saveTunnelRule(
            previous = original,
            saved = changedPort,
            isActive = false,
            persistRule = { events += "persist-inactive" },
            stopTunnel = { events += "stop:$it" },
        )
        assertEquals(listOf("persist:primary db", "persist-inactive"), events)
    }

    // ARCH-006

    @Test
    fun uiPrimitives_noRawAlertDialogOrDropdownMenuOutsideAka_andNoLegacyAliasWrappers() {
        val mainRoot = File("src/main/kotlin/com/ivarna/akassh")
        val akaPrefix = "src/main/kotlin/com/ivarna/akassh/ui/components/aka/"
        val rawAlertDialog = Regex("""\bAlertDialog\s*\(""")
        val rawDropdownMenu = Regex("""\bDropdownMenu\s*\(""")
        val shadowAkaMenuDecl = Regex("""\bfun\s+AkaMenu\b""")
        val removedAliases = Regex(
            """\b(PromptDialog|DestructiveButton|LabeledField|PickerOption|ChoiceTiles|PickerField|SettingsPageConfirmDialog|SharedAkaMenu)\b""",
        )

        val rawDialogOffenders = mutableListOf<String>()
        val rawMenuOffenders = mutableListOf<String>()
        val aliasOffenders = mutableListOf<String>()

        mainRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val normalized = file.path.replace('\\', '/')
                val inAka = normalized.contains(akaPrefix)
                file.readLines().forEachIndexed { idx, line ->
                    val location = "$normalized:${idx + 1}"
                    if (!inAka && rawAlertDialog.containsMatchIn(line)) {
                        rawDialogOffenders += "$location: ${line.trim()}"
                    }
                    if (!inAka && rawDropdownMenu.containsMatchIn(line)) {
                        rawMenuOffenders += "$location: ${line.trim()}"
                    }
                    if (!inAka && shadowAkaMenuDecl.containsMatchIn(line)) {
                        aliasOffenders += "$location: ${line.trim()}"
                    }
                    removedAliases.find(line)?.let { match ->
                        aliasOffenders += "$location: ${match.value}"
                    }
                }
            }

        assertEquals(
            "Screens and components outside ui/components/aka/ must use AkaDialog/AkaConfirmDialog instead of raw AlertDialog",
            emptyList<String>(),
            rawDialogOffenders,
        )
        assertEquals(
            "Screens and components outside ui/components/aka/ must use ui.components.aka.AkaMenu instead of raw DropdownMenu",
            emptyList<String>(),
            rawMenuOffenders,
        )
        assertEquals(
            "Removed legacy UI alias wrappers must not remain in main source",
            emptyList<String>(),
            aliasOffenders,
        )

        val sftpSrc = File("src/main/kotlin/com/ivarna/akassh/ui/screens/SftpScreen.kt").readText()
        val nameDialogBody = sftpSrc.substringAfter("private fun SftpNameDialog(")
            .substringBefore("private fun SftpConfirmDialog(")
        assertTrue(
            "SftpNameDialog must use AkaDialog",
            nameDialogBody.contains("AkaDialog("),
        )
        assertTrue(
            "SftpNameDialog must disable outside-click dismissal so typed names aren't lost",
            nameDialogBody.contains("dismissOnClickOutside = false"),
        )
        val confirmDialogBody = sftpSrc.substringAfter("private fun SftpConfirmDialog(")
            .substringBefore("private fun SftpPreviewDialog(")
        assertTrue(
            "SftpConfirmDialog must delegate to AkaConfirmDialog (scrollable AkaDialog + AkaDestructiveButton)",
            confirmDialogBody.contains("AkaConfirmDialog("),
        )
    }
}
