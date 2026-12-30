package com.ivarna.akassh.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.text.style.TextOverflow
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.ImportedConfigEntry
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.core.vault.SshConfigImport
import com.ivarna.akassh.core.vault.SshConfigParser
import com.ivarna.akassh.core.vault.SshConfigWarning
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
import com.ivarna.akassh.ui.components.aka.AkaFormDialog
import com.ivarna.akassh.ui.components.aka.AkaTextField
import com.ivarna.akassh.ui.components.aka.SafFileHelper
import com.ivarna.akassh.ui.components.aka.akaTile
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.CodeStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reads an OpenSSH client config from a file or pasted text, then lets the user choose which hosts to
 * add. [onImport] gets only what was chosen and may throw; on failure the dialog shows the error
 * inline and stays open, and dismisses only after [onImport] succeeds.
 */
@Composable
fun SshConfigImportDialog(
    onImport: suspend (List<HostProfile>, List<PortForwardRule>) -> Unit,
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
        else -> ConfigPreview(
            import = import,
            onImport = onImport,
            onBack = { found = null },
            onDismiss = onDismiss,
        )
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
            val import = text?.let {
                withContext(Dispatchers.Default) {
                    SshConfigParser.parse(it, checkCancelled = { ensureActive() })
                }
            }
            isBusy = false
            when {
                import == null -> error = "This file can't be read as an SSH config."
                import.entries.isEmpty() -> error = "No hosts found. A config names each one in a line such as: Host web"
                else -> onFound(import)
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            load { SafFileHelper.readBoundedUtf8Text(context, uri, SafFileHelper.MAX_SSH_CONFIG_BYTES) }
        }
    }

    AkaFormDialog(title = "Import SSH config", onClose = onDismiss) { padding ->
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
            AkaTextField(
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
    onImport: suspend (List<HostProfile>, List<PortForwardRule>) -> Unit,
    onBack: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val entries = import.entries
    var picked by remember(import) { mutableStateOf(entries.map { it.host.id }.toSet()) }
    var defaultUsername by remember(import) { mutableStateOf("") }
    // Port forwards (especially -R or 0.0.0.0 from Host *) require explicit opt-in.
    var importTunnels by remember(import) { mutableStateOf(false) }
    var isBusy by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf<String?>(null) }

    val included = withJumpHosts(entries, picked)
    val chosen = entries.filter { it.host.id in included }
    val hosts = chosen.map { it.host.withDefaultUsername(defaultUsername) }
    val tunnelsToImport = selectImportedTunnels(chosen, importTunnels)
    val availableTunnelCount = chosen.sumOf { it.tunnels.size }
    val aliasById = remember(entries) { entries.associate { it.host.id to it.alias } }
    val warningSlice = remember(import.warnings) { selectDisplayedWarnings(import.warnings) }
    val shownWarnings = warningSlice.shown

    AkaFormDialog(
        title = "Choose hosts",
        onClose = { if (!isBusy) onBack() },
        closeIcon = Icons.AutoMirrored.Sharp.ArrowBack,
        closeLabel = "Back",
        bottomBar = {
            Column(
                Modifier
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
                    )
                    .padding(AkaSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
            ) {
                importError?.let { InlineFailureRow(it) }
                AkaButton(
                    importButtonLabel(hosts.size, tunnelsToImport.size),
                    onClick = {
                        if (isBusy) return@AkaButton
                        isBusy = true
                        importError = null
                        scope.launch {
                            runDialogSubmit(
                                fallbackError = "Import failed",
                                onError = { importError = it },
                                onFinished = { isBusy = false },
                                onSuccess = onDismiss,
                            ) {
                                onImport(hosts, tunnelsToImport)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isBusy && hosts.isNotEmpty() && hosts.all { SshConfigParser.isValidUsername(it.username) },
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
                    AkaTextField(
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
                    jumpAlias = entry.host.jumpHostId?.let(aliasById::get),
                    isChecked = hostId in included,
                    isRequired = hostId in included && hostId !in picked,
                    onCheckedChange = { picked = if (hostId in picked) picked - hostId else picked + hostId },
                )
            }
            if (import.warnings.isNotEmpty()) {
                item(key = "warnings-header") {
                    Text(
                        "Left out of the import",
                        modifier = Modifier.padding(top = AkaSpacing.md),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                itemsIndexed(
                    items = shownWarnings,
                    key = { index, warning -> "warning:$index:${warning.line}:${warning.reason}" },
                ) { _, warning ->
                    Text(
                        formatWarning(warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (warningSlice.hiddenCount > 0) {
                    item(key = "warnings-overflow") {
                        Text(
                            "+ ${countLabel(warningSlice.hiddenCount, "more warning")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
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
            val tunnelSlice = remember(entry.tunnels) { selectDisplayedTunnels(entry.tunnels) }
            tunnelSlice.shown.forEach { rule ->
                val hasWarnings = tunnelWarnings(rule).isNotEmpty()
                Text(
                    formatTunnelPreview(rule),
                    style = CodeStyle,
                    color = if (hasWarnings) colors.error else colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (tunnelSlice.hiddenCount > 0) {
                val overflowLabel = if (tunnelSlice.hiddenRiskyCount > 0) {
                    "+ ${countLabel(tunnelSlice.hiddenCount, "more tunnel")} " +
                        "(${countLabel(tunnelSlice.hiddenRiskyCount, "reverse or exposed")})"
                } else {
                    "+ ${countLabel(tunnelSlice.hiddenCount, "more tunnel")}"
                }
                Text(
                    overflowLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (tunnelSlice.hiddenRiskyCount > 0) colors.error else colors.onSurfaceVariant,
                )
            }
            if (entry.identityFiles.isNotEmpty()) {
                val shownKeys = entry.identityFiles.take(MAX_DISPLAYED_IDENTITY_FILES)
                val hiddenKeys = entry.identityFiles.size - shownKeys.size
                val keySummary = buildString {
                    append("Key: ")
                    append(shownKeys.joinToString())
                    if (hiddenKeys > 0) append(" (+$hiddenKeys more)")
                }
                Text(
                    keySummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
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

internal const val MAX_DISPLAYED_WARNINGS = 200
internal const val MAX_WARNING_KEYWORD_LENGTH = 80
internal const val MAX_DISPLAYED_TUNNELS_PER_HOST = 10
internal const val MAX_DISPLAYED_IDENTITY_FILES = 5

internal data class WarningPreviewSlice(
    val shown: List<SshConfigWarning>,
    val hiddenCount: Int,
)

internal data class TunnelPreviewSlice(
    val shown: List<PortForwardRule>,
    val hiddenCount: Int,
    val hiddenRiskyCount: Int,
)

internal fun selectDisplayedWarnings(warnings: List<SshConfigWarning>): WarningPreviewSlice {
    val shown = warnings.take(MAX_DISPLAYED_WARNINGS)
    return WarningPreviewSlice(shown = shown, hiddenCount = (warnings.size - shown.size).coerceAtLeast(0))
}

internal fun selectDisplayedTunnels(tunnels: List<PortForwardRule>): TunnelPreviewSlice {
    val shown = tunnels.take(MAX_DISPLAYED_TUNNELS_PER_HOST)
    val hiddenCount = (tunnels.size - shown.size).coerceAtLeast(0)
    var hiddenRiskyCount = 0
    for (i in shown.size until tunnels.size) {
        if (tunnelWarnings(tunnels[i]).isNotEmpty()) hiddenRiskyCount++
    }
    return TunnelPreviewSlice(shown = shown, hiddenCount = hiddenCount, hiddenRiskyCount = hiddenRiskyCount)
}

internal fun formatWarning(warning: SshConfigWarning): String {
    val keyword = if (warning.keyword.length <= MAX_WARNING_KEYWORD_LENGTH) {
        warning.keyword
    } else {
        warning.keyword.take(MAX_WARNING_KEYWORD_LENGTH - 1) + "\u2026"
    }
    val problem = when (warning.reason) {
        SshConfigWarning.Reason.UNSUPPORTED -> "$keyword isn't supported here"
        SshConfigWarning.Reason.INVALID_VALUE -> "$keyword has a value that can't be read"
        SshConfigWarning.Reason.PROXY_JUMP_LOOP -> "the jump hosts lead back to the host itself"
    }
    return "Line ${warning.line}: $problem"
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

/** Launches the SAF picker via [SafFileHelper.launchSafPicker], catching `ActivityNotFoundException`. */
internal fun launchConfigFilePicker(launch: () -> Unit, onNoFilePicker: (String) -> Unit) {
    SafFileHelper.launchSafPicker(
        launch = launch,
        onActivityNotFound = { onNoFilePicker("This device has no file picker") },
    )
}
