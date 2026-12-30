package com.ivarna.akassh.ui

import android.content.ActivityNotFoundException
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.core.vault.SshConfigParser
import com.ivarna.akassh.core.vault.SshConfigWarning
import com.ivarna.akassh.ui.screens.MAX_DISPLAYED_TUNNELS_PER_HOST
import com.ivarna.akassh.ui.screens.MAX_DISPLAYED_WARNINGS
import com.ivarna.akassh.ui.screens.MAX_WARNING_KEYWORD_LENGTH
import com.ivarna.akassh.ui.screens.formatTunnelPreview
import com.ivarna.akassh.ui.screens.formatWarning
import com.ivarna.akassh.ui.screens.importButtonLabel
import com.ivarna.akassh.ui.screens.isNonLoopbackBind
import com.ivarna.akassh.ui.screens.launchConfigFilePicker
import com.ivarna.akassh.ui.screens.selectDisplayedTunnels
import com.ivarna.akassh.ui.screens.selectDisplayedWarnings
import com.ivarna.akassh.ui.screens.selectImportedTunnels
import com.ivarna.akassh.ui.screens.tunnelWarnings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class SshConfigImportDialogTest {

    private fun dialogSource(): String =
        File("src/main/kotlin/com/ivarna/akassh/ui/screens/SshConfigImportDialog.kt").readText()

    @Test
    fun configPreview_doesNotUnconditionallyImportParsedTunnelsWithAutoStart() {
        val src = dialogSource()
        assertFalse(
            "ConfigPreview must not unconditionally pass raw chosen tunnels to onImport",
            src.contains("onImport(hosts, chosen.flatMap { it.tunnels })"),
        )
        assertTrue(
            "ConfigPreview must route tunnel selection through selectImportedTunnels",
            src.contains("selectImportedTunnels(chosen, importTunnels)"),
        )
        assertTrue(
            "ConfigPreview must default importTunnels opt-in to false",
            src.contains("var importTunnels by remember(import) { mutableStateOf(false) }"),
        )
        assertTrue(
            "EntryRow must display each tunnel's summary instead of hiding details behind a count",
            src.contains("formatTunnelPreview(rule)"),
        )
    }

    @Test
    fun selectImportedTunnels_omitsAllTunnelsUnlessOptedIn_andDisablesAutoStartWhenOptedIn() {
        val config = """
            Host prod
              HostName prod.example.com
              User deploy
            Host *
              RemoteForward 0.0.0.0:9000 127.0.0.1:5555
              DynamicForward *:1080
              LocalForward 5432 db.internal:5432
        """.trimIndent()
        val parsed = SshConfigParser.parse(config)
        val chosen = parsed.entries
        assertEquals(3, chosen.single().tunnels.size)
        // Parser preserves OpenSSH semantics (autoStartWithSession = true).
        assertTrue(chosen.single().tunnels.all { it.autoStartWithSession })

        // Default: tunnels are not imported at all.
        assertEquals(emptyList<PortForwardRule>(), selectImportedTunnels(chosen, importTunnels = false))

        // When user explicitly opts in, tunnels are imported with autoStartWithSession disabled.
        val optedIn = selectImportedTunnels(chosen, importTunnels = true)
        assertEquals(3, optedIn.size)
        assertTrue("Imported tunnels must never silently auto-start", optedIn.none { it.autoStartWithSession })
    }

    @Test
    fun formatTunnelPreview_showsSummaryAndFlagsRemoteAndNonLoopbackBinds() {
        val config = """
            Host prod
              HostName prod.example.com
              User deploy
              RemoteForward 0.0.0.0:9000 127.0.0.1:5555
              DynamicForward *:1080
              LocalForward 5432 db.internal:5432
        """.trimIndent()
        val tunnels = SshConfigParser.parse(config).entries.single().tunnels
        val remote = tunnels.single { it.direction == ForwardDirection.REMOTE }
        val dynamic = tunnels.single { it.direction == ForwardDirection.DYNAMIC }
        val local = tunnels.single { it.direction == ForwardDirection.LOCAL }

        val remotePreview = formatTunnelPreview(remote)
        assertTrue(remotePreview.contains(remote.summary))
        assertTrue(remotePreview.contains("reverse forward"))
        assertTrue(remotePreview.contains("0.0.0.0"))

        val dynamicPreview = formatTunnelPreview(dynamic)
        assertTrue(dynamicPreview.contains(dynamic.summary))
        assertTrue(dynamicPreview.contains("0.0.0.0"))

        // Plain loopback local forward shows summary with no warnings.
        assertEquals(emptyList<String>(), tunnelWarnings(local))
        assertEquals(local.summary, formatTunnelPreview(local))
    }

    @Test
    fun isNonLoopbackBind_distinguishesLoopbackFromExposedAddresses() {
        assertFalse(isNonLoopbackBind("127.0.0.1", ForwardDirection.LOCAL))
        assertFalse(isNonLoopbackBind("localhost", ForwardDirection.DYNAMIC))
        assertFalse(isNonLoopbackBind("::1", ForwardDirection.LOCAL))
        assertFalse(isNonLoopbackBind("[::1]", ForwardDirection.REMOTE))
        assertFalse(isNonLoopbackBind("", ForwardDirection.LOCAL))

        assertTrue(isNonLoopbackBind("0.0.0.0", ForwardDirection.LOCAL))
        assertTrue(isNonLoopbackBind("*", ForwardDirection.DYNAMIC))
        assertTrue(isNonLoopbackBind("::", ForwardDirection.LOCAL))
        assertTrue(isNonLoopbackBind("192.168.1.5", ForwardDirection.LOCAL))
        assertTrue(isNonLoopbackBind("", ForwardDirection.REMOTE))
    }

    @Test
    fun importButtonLabel_reflectsWhetherTunnelsAreIncluded() {
        assertEquals("Import 1 host", importButtonLabel(hostCount = 1, tunnelCount = 0))
        assertEquals("Import 2 hosts, 1 tunnel", importButtonLabel(hostCount = 2, tunnelCount = 1))
        assertEquals("Import 1 host, 3 tunnels", importButtonLabel(hostCount = 1, tunnelCount = 3))
    }

    @Test
    fun chooseFile_handlesActivityNotFoundException() {
        val src = dialogSource()
        assertTrue(
            "SshConfigImportDialog must catch ActivityNotFoundException when launching filePicker",
            src.contains("ActivityNotFoundException"),
        )
        assertFalse(
            "Choose file must not launch filePicker without catching ActivityNotFoundException",
            src.contains("onClick = { filePicker.launch(arrayOf(\"*/*\")) }"),
        )
    }

    @Test
    fun launchConfigFilePicker_catchesActivityNotFoundAndReportsError() {
        var reportedError: String? = null
        launchConfigFilePicker(
            launch = { throw ActivityNotFoundException("No Activity found") },
            onNoFilePicker = { reportedError = it },
        )
        assertEquals("This device has no file picker", reportedError)
    }

    @Test
    fun launchConfigFilePicker_succeedsWithoutErrorAndPropagatesUnexpectedExceptions() {
        var launched = false
        var reportedError: String? = null
        launchConfigFilePicker(
            launch = { launched = true },
            onNoFilePicker = { reportedError = it },
        )
        assertTrue(launched)
        assertNull(reportedError)

        try {
            launchConfigFilePicker(
                launch = { throw IllegalStateException("unexpected") },
                onNoFilePicker = { fail("should not report no-file-picker for unrelated exceptions") },
            )
            fail("Expected IllegalStateException to propagate")
        } catch (_: IllegalStateException) {
            // Expected.
        }
    }

    @Test
    fun configPreview_rendersWarningsLazilyAndBoundsPerHostTunnels_perf005() {
        val src = dialogSource()
        assertFalse(
            "ConfigPreview must not eagerly render all warnings in a non-lazy Column",
            src.contains("import.warnings.forEach"),
        )
        assertFalse(
            "EntryRow must not eagerly render unbounded entry.tunnels in one item",
            src.contains("entry.tunnels.forEach"),
        )
        assertTrue(
            "ConfigPreview must render warnings lazily via LazyColumn items",
            src.contains("itemsIndexed(shownWarnings") || src.contains("items(shownWarnings") ||
                src.contains("items = shownWarnings"),
        )
    }

    @Test
    fun formatWarning_truncatesLongKeyword_andCapsDisplayedWarnings_perf005() {
        val hugeKeyword = "x".repeat(50_000)
        val formatted = formatWarning(SshConfigWarning(42, hugeKeyword, SshConfigWarning.Reason.INVALID_VALUE))
        assertTrue(
            "Formatted warning should stay bounded, was ${formatted.length} chars",
            formatted.length <= MAX_WARNING_KEYWORD_LENGTH + 64,
        )
        assertTrue("Truncated keyword should include ellipsis", formatted.contains("\u2026"))
        assertTrue(formatted.startsWith("Line 42: "))

        val shortFormatted = formatWarning(SshConfigWarning(3, "proxycommand", SshConfigWarning.Reason.UNSUPPORTED))
        assertEquals("Line 3: proxycommand isn't supported here", shortFormatted)

        val manyWarnings = List(5_000) { idx ->
            SshConfigWarning(idx + 1, "port", SshConfigWarning.Reason.INVALID_VALUE)
        }
        val slice = selectDisplayedWarnings(manyWarnings)
        assertEquals(MAX_DISPLAYED_WARNINGS, slice.shown.size)
        assertEquals(5_000 - MAX_DISPLAYED_WARNINGS, slice.hiddenCount)

        val smallSlice = selectDisplayedWarnings(manyWarnings.take(5))
        assertEquals(5, smallSlice.shown.size)
        assertEquals(0, smallSlice.hiddenCount)
    }

    @Test
    fun selectDisplayedTunnels_capsPerHostAndCountsHiddenRiskyTunnels_perf005() {
        val tunnels = List(25) { idx ->
            PortForwardRule(
                id = "t-$idx",
                name = "t-$idx",
                hostId = "h1",
                direction = if (idx == 20) ForwardDirection.REMOTE else ForwardDirection.LOCAL,
                bindAddress = if (idx == 22) "0.0.0.0" else "127.0.0.1",
                localPort = 8000 + idx,
                remoteHost = "db.internal",
                remotePort = 5432,
            )
        }
        val slice = selectDisplayedTunnels(tunnels)
        assertEquals(MAX_DISPLAYED_TUNNELS_PER_HOST, slice.shown.size)
        assertEquals(25 - MAX_DISPLAYED_TUNNELS_PER_HOST, slice.hiddenCount)
        assertEquals(2, slice.hiddenRiskyCount)

        val smallSlice = selectDisplayedTunnels(tunnels.take(4))
        assertEquals(4, smallSlice.shown.size)
        assertEquals(0, smallSlice.hiddenCount)
        assertEquals(0, smallSlice.hiddenRiskyCount)
    }
}
