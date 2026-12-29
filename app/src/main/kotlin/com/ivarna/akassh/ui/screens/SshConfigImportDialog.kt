package com.ivarna.akassh.ui.screens

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.sharp.ArrowBack
import androidx.compose.material.icons.sharp.FileUpload
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.ImportedConfigEntry
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.core.vault.SshConfigImport
import com.ivarna.akassh.core.vault.SshConfigParser
import com.ivarna.akassh.core.vault.SshConfigWarning
import com.ivarna.akassh.ui.components.LabeledField
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
import com.ivarna.akassh.ui.components.aka.akaTile
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.CodeStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reads an OpenSSH client config from a file or pasted text, then lets the user choose which hosts to
 * add. [onImport] gets only what was chosen; closing the dialog afterwards is up to the caller.
 */
@Composable
fun SshConfigImportDialog(
    onImport: (List<HostProfile>, List<PortForwardRule>) -> Unit,
    onDismiss: () -> Unit,
) {
    var found by remember { mutableStateOf<SshConfigImport?>(null) }
    var pasted by remember { mutableStateOf("") }

    when (val import = found) {
        null -> ConfigSource(
            pasted = pasted,
            onPastedChange = { pasted = it },
            onFound = { found = it },
            onDismiss = onDismiss,
        )
        else -> ConfigPreview(import = import, onImport = onImport, onBack = { found = null })
    }
}

@Composable
private fun ConfigSource(
    pasted: String,
    onPastedChange: (String) -> Unit,
    onFound: (SshConfigImport) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }

    fun load(read: () -> String?) {
        isBusy = true
        error = null
        scope.launch {
            val text = withContext(Dispatchers.IO) { read() }
            val import = text?.let { withContext(Dispatchers.Default) { SshConfigParser.parse(it) } }
            isBusy = false
            when {
                import == null -> error = "This file can't be read as an SSH config."
                import.entries.isEmpty() -> error = "No hosts found. A config names each one in a line such as: Host web"
                else -> onFound(import)
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) load { readConfig(context, uri) }
    }

    FormDialog(title = "Import SSH config", onClose = onDismiss) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(AkaSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(AkaSpacing.lg),
        ) {
            Text(
                "Add the hosts from a computer's ~/.ssh/config: choose the file, or paste its text.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AkaButton(
                "Choose file",
                // The file has no extension, so providers report all kinds of types for it.
                onClick = {
                    launchConfigFilePicker(
                        launch = { filePicker.launch(arrayOf("*/*")) },
                        onNoFilePicker = { error = it },
                    )
                },
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Sharp.FileUpload,
                enabled = !isBusy,
                kind = AkaButtonKind.SECONDARY,
            )
            LabeledField(
                label = "Config text",
                value = pasted,
                onValueChange = onPastedChange,
                placeholder = "Host web\n  HostName example.com\n  User root",
                mono = true,
                minLines = 8,
                maxLines = 14,
                imeAction = ImeAction.Default,
            )
            error?.let {
                Text(
                    it,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            AkaButton(
                "Find hosts",
                onClick = { load { pasted } },
                modifier = Modifier.fillMaxWidth(),
                enabled = !isBusy && pasted.isNotBlank(),
            )
        }
    }
}

@Composable
private fun ConfigPreview(
    import: SshConfigImport,
    onImport: (List<HostProfile>, List<PortForwardRule>) -> Unit,
    onBack: () -> Unit,
) {
    val entries = import.entries
    var picked by remember(import) { mutableStateOf(entries.map { it.host.id }.toSet()) }
    var defaultUsername by remember(import) { mutableStateOf("") }
    // Port forwards (especially -R or 0.0.0.0 from Host *) require explicit opt-in.
    var importTunnels by remember(import) { mutableStateOf(false) }

    val included = withJumpHosts(entries, picked)
    val chosen = entries.filter { it.host.id in included }
    val hosts = chosen.map { it.host.withDefaultUsername(defaultUsername) }
    val tunnelsToImport = selectImportedTunnels(chosen, importTunnels)
    val availableTunnelCount = chosen.sumOf { it.tunnels.size }

    FormDialog(
        title = "Choose hosts",
        onClose = onBack,
        closeIcon = Icons.AutoMirrored.Sharp.ArrowBack,
        closeLabel = "Back",
        bottomBar = {
            Box(
                Modifier
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
                    )
                    .padding(AkaSpacing.lg),
            ) {
                AkaButton(
                    importButtonLabel(hosts.size, tunnelsToImport.size),
                    onClick = { onImport(hosts, tunnelsToImport) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = hosts.isNotEmpty() && hosts.none { it.username.isBlank() },
                )
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(AkaSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
        ) {
            if (entries.any { it.host.username.isBlank() }) {
                item(key = "username") {
                    LabeledField(
                        label = "Username for hosts without one",
                        value = defaultUsername,
                        onValueChange = { defaultUsername = it },
                        hint = "The config leaves it out where it's the same as on your computer.",
                        imeAction = ImeAction.Done,
                    )
                }
            }
            if (entries.any { it.tunnels.isNotEmpty() }) {
                item(key = "tunnels") {
                    val colors = MaterialTheme.colorScheme
                    val hasRiskyTunnels = chosen.any { entry -> entry.tunnels.any { tunnelWarnings(it).isNotEmpty() } }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .akaTile(selected = importTunnels)
                            .toggleable(
                                value = importTunnels,
                                role = Role.Checkbox,
                                onValueChange = { importTunnels = it },
                            )
                            .heightIn(min = AkaSpacing.touch)
                            .padding(horizontal = AkaSpacing.lg, vertical = AkaSpacing.md),
                        horizontalArrangement = Arrangement.spacedBy(AkaSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = importTunnels,
                            onCheckedChange = null,
                            colors = CheckboxDefaults.colors(
                                checkedColor = colors.secondary,
                                checkmarkColor = colors.onSecondary,
                            ),
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AkaSpacing.xxs)) {
                            Text(
                                "Import port forwards (${countLabel(availableTunnelCount, "tunnel")})",
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.onSurface,
                            )
                            Text(
                                if (hasRiskyTunnels) {
                                    "Review reverse (-R) and network-exposed forwards below. Imported tunnels won't auto-start."
                                } else {
                                    "Off by default. Imported tunnels won't auto-start until you enable them in Tunnels."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (hasRiskyTunnels) colors.error else colors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            item(key = "summary") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Private keys aren't in the config. After importing, edit each host to choose its key.",
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = AkaSpacing.md),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    AkaButton(
                        if (picked.isEmpty()) "Select all" else "Clear",
                        onClick = {
                            picked = if (picked.isEmpty()) entries.map { it.host.id }.toSet() else emptySet()
                        },
                        kind = AkaButtonKind.SECONDARY,
                        contentPadding = PaddingValues(horizontal = AkaSpacing.lg, vertical = AkaSpacing.sm),
                    )
                }
            }
            items(entries, key = { it.host.id }) { entry ->
                val hostId = entry.host.id
                EntryRow(
                    entry = entry,
                    endpoint = entry.host.withDefaultUsername(defaultUsername).endpointLabel.removePrefix("@"),
                    jumpAlias = entries.find { it.host.id == entry.host.jumpHostId }?.alias,
                    isChecked = hostId in included,
                    isRequired = hostId in included && hostId !in picked,
                    onCheckedChange = { picked = if (hostId in picked) picked - hostId else picked + hostId },
                )
            }
            if (import.warnings.isNotEmpty()) {
                item(key = "warnings") {
                    Column(
                        modifier = Modifier.padding(top = AkaSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(AkaSpacing.xs),
                    ) {
                        Text(
                            "Left out of the import",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                        import.warnings.forEach {
                            Text(
                                it.describe(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EntryRow(
    entry: ImportedConfigEntry,
    endpoint: String,
    jumpAlias: String?,
    isChecked: Boolean,
    /** Included only because a chosen host jumps through it. */
    isRequired: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val details = listOfNotNull(
        jumpAlias?.let { "via $it" },
        "needed as a jump host".takeIf { isRequired },
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .akaTile(selected = isChecked)
            .toggleable(
                value = isChecked,
                enabled = !isRequired,
                role = Role.Checkbox,
                onValueChange = onCheckedChange,
            )
            .heightIn(min = AkaSpacing.touch)
            .padding(horizontal = AkaSpacing.lg, vertical = AkaSpacing.md),
        horizontalArrangement = Arrangement.spacedBy(AkaSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = isChecked,
            onCheckedChange = null,
            enabled = !isRequired,
            colors = CheckboxDefaults.colors(checkedColor = colors.secondary, checkmarkColor = colors.onSecondary),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AkaSpacing.xxs)) {
            Text(entry.alias, style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
            Text(endpoint, style = CodeStyle, color = colors.onSurfaceVariant)
            if (details.isNotEmpty()) {
                Text(
                    details.joinToString(", "),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.secondary,
                )
            }
            entry.tunnels.forEach { rule ->
                val hasWarnings = tunnelWarnings(rule).isNotEmpty()
                Text(
                    formatTunnelPreview(rule),
                    style = CodeStyle,
                    color = if (hasWarnings) colors.error else colors.onSurfaceVariant,
                )
            }
            if (entry.identityFiles.isNotEmpty()) {
                Text(
                    "Key: ${entry.identityFiles.joinToString()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

/** [picked] and every host they jump through: a host without its jump host couldn't connect. */
internal fun withJumpHosts(entries: List<ImportedConfigEntry>, picked: Set<String>): Set<String> {
    val jumpIds = entries.associate { it.host.id to it.host.jumpHostId }
    val included = mutableSetOf<String>()
    for (id in picked) {
        var next: String? = id
        while (next != null && included.add(next)) next = jumpIds[next]
    }
    return included
}

private fun HostProfile.withDefaultUsername(name: String): HostProfile =
    if (username.isBlank()) copy(username = name.trim()) else this

private fun SshConfigWarning.describe(): String {
    val problem = when (reason) {
        SshConfigWarning.Reason.UNSUPPORTED -> "$keyword isn't supported here"
        SshConfigWarning.Reason.INVALID_VALUE -> "$keyword has a value that can't be read"
        SshConfigWarning.Reason.PROXY_JUMP_LOOP -> "the jump hosts lead back to the host itself"
    }
    return "Line $line: $problem"
}

internal fun countLabel(count: Int, noun: String): String = if (count == 1) "1 $noun" else "$count ${noun}s"

private val LOOPBACK_BIND_ADDRESSES = setOf("127.0.0.1", "localhost", "::1", "[::1]")

/** True when [bindAddress] exposes the listener beyond loopback (e.g. `0.0.0.0`, `*`, `::`, LAN IP). */
internal fun isNonLoopbackBind(bindAddress: String, direction: ForwardDirection): Boolean {
    val trimmed = bindAddress.trim().lowercase()
    if (trimmed.isEmpty()) return direction == ForwardDirection.REMOTE
    return trimmed !in LOOPBACK_BIND_ADDRESSES
}

/** Security warnings for an imported port-forward rule; empty for plain loopback -L/-D rules. */
internal fun tunnelWarnings(rule: PortForwardRule): List<String> = buildList {
    if (rule.direction == ForwardDirection.REMOTE) {
        add("reverse forward: exposes device port")
    }
    if (isNonLoopbackBind(rule.bindAddress, rule.direction)) {
        val target = rule.bindAddress.trim().ifEmpty { "server default" }
        add("exposed on $target")
    }
}

/** One-line preview of an imported tunnel showing direction, bind/target, and any security warnings. */
internal fun formatTunnelPreview(rule: PortForwardRule): String {
    val warnings = tunnelWarnings(rule)
    return if (warnings.isEmpty()) {
        rule.summary
    } else {
        "${rule.summary} [${warnings.joinToString("; ")}]"
    }
}

/**
 * Tunnels to persist for [chosen] hosts. Tunnels are omitted unless the user explicitly opts in
 * via [importTunnels], and imported rules always have [PortForwardRule.autoStartWithSession]
 * cleared so an imported config cannot silently start forwards on first connect.
 */
internal fun selectImportedTunnels(
    chosen: List<ImportedConfigEntry>,
    importTunnels: Boolean,
): List<PortForwardRule> =
    if (!importTunnels) emptyList() else chosen.flatMap { it.tunnels }.map { it.copy(autoStartWithSession = false) }

internal fun importButtonLabel(hostCount: Int, tunnelCount: Int): String =
    if (tunnelCount > 0) {
        "Import ${countLabel(hostCount, "host")}, ${countLabel(tunnelCount, "tunnel")}"
    } else {
        "Import ${countLabel(hostCount, "host")}"
    }

internal fun launchConfigFilePicker(launch: () -> Unit, onNoFilePicker: (String) -> Unit) {
    try {
        launch()
    } catch (_: ActivityNotFoundException) {
        onNoFilePicker("This device has no file picker")
    }
}

/** Far beyond any real config, but keeps a wrongly chosen video out of memory. */
private const val MAX_CONFIG_BYTES = 1024 * 1024

/** The text of the file; null if it can't be opened, is too large or isn't text. */
private fun readConfig(context: Context, uri: Uri): String? {
    val buffer = ByteArray(MAX_CONFIG_BYTES + 1)
    var size = 0
    try {
        val stream = context.contentResolver.openInputStream(uri) ?: return null
        stream.use {
            while (size < buffer.size) {
                val count = it.read(buffer, size, buffer.size - size)
                if (count < 0) break
                size += count
            }
        }
    } catch (_: Exception) {
        // Besides I/O errors, whatever the app that provides the file throws.
        return null
    }
    if (size > MAX_CONFIG_BYTES) return null
    return buffer.decodeToString(0, size).takeIf { '\u0000' !in it }
}
