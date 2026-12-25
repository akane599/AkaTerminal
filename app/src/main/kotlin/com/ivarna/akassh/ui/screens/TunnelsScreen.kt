package com.ivarna.akassh.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.Add
import androidx.compose.material.icons.sharp.ArrowDropDown
import androidx.compose.material.icons.sharp.Delete
import androidx.compose.material.icons.sharp.Edit
import androidx.compose.material.icons.sharp.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import com.ivarna.akassh.core.tunnel.ActiveTunnel
import com.ivarna.akassh.core.tunnel.TunnelStatus
import com.ivarna.akassh.core.vault.ForwardDirection
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.ui.components.AkaSwitch
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
import com.ivarna.akassh.ui.components.aka.LocalInTile
import com.ivarna.akassh.ui.components.aka.MarkState
import com.ivarna.akassh.ui.components.aka.StatusMark
import com.ivarna.akassh.ui.components.aka.TileGap
import com.ivarna.akassh.ui.components.aka.akaTile
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.AkaTheme
import com.ivarna.akassh.ui.theme.CodeStyle
import java.util.UUID

private const val LOOPBACK = "127.0.0.1"
private const val DEFAULT_SOCKS_PORT = "1080"

/** The editor is open for a new rule; otherwise it is the id of the rule being edited. */
private const val NEW_RULE = ""

/** The saved port forwards, each started and stopped with its own switch, no terminal needed. */
@Composable
fun TunnelsScreen(
    rules: List<PortForwardRule>,
    hosts: List<HostProfile>,
    activeTunnels: List<ActiveTunnel>,
    onStartTunnel: (PortForwardRule, HostProfile) -> Unit,
    onStopTunnel: (String) -> Unit,
    onStopAll: () -> Unit,
    onSaveRule: (PortForwardRule) -> Unit,
    onDeleteRule: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingId by rememberSaveable { mutableStateOf<String?>(null) }
    val tunnelsById = remember(activeTunnels) { activeTunnels.associateBy { it.rule.id } }
    val hostsById = remember(hosts) { hosts.associateBy { it.id } }
    val runningCount = activeTunnels.count { it.isOn }

    SettingsPageScaffold(
        title = "Port forwarding",
        modifier = modifier,
        actions = {
            if (rules.isNotEmpty()) {
                AkaButton(
                    "Add rule",
                    icon = Icons.Sharp.Add,
                    onClick = { editingId = NEW_RULE },
                    enabled = hosts.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = AkaSpacing.md, vertical = AkaSpacing.sm),
                    modifier = Modifier.padding(end = AkaSpacing.md),
                )
            }
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            // Outside the list: a tunnel can outlive its rule, and still has to be stoppable.
            if (runningCount > 0) RunningBar(runningCount, onStopAll)
            if (rules.isEmpty()) {
                NoRules(hasHosts = hosts.isNotEmpty(), onAdd = { editingId = NEW_RULE })
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = AkaSpacing.sm, bottom = AkaSpacing.xxl),
                ) {
                    items(rules, key = { it.id }) { rule ->
                        val host = hostsById[rule.hostId]
                        RuleRow(
                            rule = rule,
                            host = host,
                            tunnel = tunnelsById[rule.id],
                            onToggle = { on ->
                                if (!on) onStopTunnel(rule.id) else if (host != null) onStartTunnel(rule, host)
                            },
                            onEdit = { editingId = rule.id },
                            onDelete = { deletingId = rule.id },
                        )
                    }
                }
            }
        }
    }

    editingId?.let { id ->
        val rule = rules.firstOrNull { it.id == id }
        // The rule may have been deleted since, with its host.
        if (rule != null || id == NEW_RULE) {
            PortForwardEditorDialog(
                rule = rule,
                hosts = hosts,
                isRunning = tunnelsById[id]?.isOn == true,
                onSave = { saved ->
                    editingId = null
                    // It would go on forwarding the old way under the new description.
                    if (rule != null && !saved.forwardsLike(rule) && tunnelsById[id] != null) onStopTunnel(id)
                    onSaveRule(saved)
                },
                onDismiss = { editingId = null },
            )
        }
    }
    rules.firstOrNull { it.id == deletingId }?.let { rule ->
        SettingsPageConfirmDialog(
            title = "Delete ${rule.title}?",
            text = if (tunnelsById[rule.id]?.isOn == true) {
                "This stops the tunnel and removes the rule."
            } else {
                "This removes the rule. The host stays."
            },
            confirmLabel = "Delete",
            onConfirm = {
                deletingId = null
                if (tunnelsById[rule.id] != null) onStopTunnel(rule.id)
                onDeleteRule(rule.id)
            },
            onDismiss = { deletingId = null },
        )
    }
}

private val ActiveTunnel.isOn: Boolean get() = status != TunnelStatus.ERROR

private val PortForwardRule.title: String
    get() = name.ifBlank {
        when (direction) {
            ForwardDirection.LOCAL -> "Local forward"
            ForwardDirection.REMOTE -> "Remote forward"
            ForwardDirection.DYNAMIC -> "SOCKS5 proxy"
        }
    }

/** The rule as it runs: with the port that was picked, where the rule left that open. */
private val ActiveTunnel.boundRule: PortForwardRule
    get() = when {
        status != TunnelStatus.ACTIVE -> rule
        rule.direction == ForwardDirection.REMOTE -> rule.copy(remotePort = boundPort)
        else -> rule.copy(localPort = boundPort)
    }

/** Whether a running tunnel of [other] already does what this rule says. */
private fun PortForwardRule.forwardsLike(other: PortForwardRule): Boolean =
    this == other.copy(name = name, autoStartWithSession = autoStartWithSession)

@Composable
private fun RunningBar(count: Int, onStopAll: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AkaSpacing.lg, vertical = AkaSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        SettingsPageChip("$count active", leading = { StatusMark(MarkState.RUNNING) })
        AkaButton(
            "Stop all",
            onClick = onStopAll,
            kind = AkaButtonKind.SECONDARY,
            contentPadding = PaddingValues(horizontal = AkaSpacing.lg, vertical = AkaSpacing.sm),
        )
    }
}

@Composable
private fun NoRules(hasHosts: Boolean, onAdd: () -> Unit) {
    SettingsPageEmpty(
        title = "No forwards yet",
        text = "Tunnels run on their own in the background, without an open terminal.",
        padding = PaddingValues(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(TileGap * 2)) {
            ForwardDirection.entries.forEach { direction ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .akaTile()
                        .padding(AkaSpacing.lg),
                    horizontalArrangement = Arrangement.spacedBy(AkaSpacing.lg),
                ) {
                    Text(direction.flag, style = CodeStyle, color = MaterialTheme.colorScheme.secondary)
                    Column {
                        Text(
                            if (direction == ForwardDirection.REMOTE) "Remote (reverse)" else direction.label,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            direction.explanation,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (!hasHosts) {
            Text(
                "Add a host first: a tunnel runs through one.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        AkaButton(
            "Add rule",
            icon = Icons.Sharp.Add,
            onClick = onAdd,
            enabled = hasHosts,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun RuleRow(
    rule: PortForwardRule,
    host: HostProfile?,
    tunnel: ActiveTunnel?,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val isOn = tunnel?.isOn == true
    val (mark, stateText) = when (tunnel?.status) {
        TunnelStatus.ACTIVE -> MarkState.RUNNING to "Running"
        TunnelStatus.STARTING -> MarkState.WORKING to "Starting"
        TunnelStatus.ERROR -> MarkState.FAILED to "Failed"
        null -> MarkState.IDLE to "Stopped"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AkaSpacing.lg, vertical = TileGap)
            .akaTile()
            .padding(start = AkaSpacing.lg, top = AkaSpacing.md, bottom = AkaSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusMark(mark, label = stateText)
        Spacer(Modifier.width(AkaSpacing.lg))
        Column(Modifier.weight(1f)) {
            Text(rule.title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                host?.displayTitle ?: "Its host is gone; edit the rule to pick another",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                (tunnel?.boundRule ?: rule).summary,
                style = CodeStyle,
                color = MaterialTheme.colorScheme.secondary,
            )
            if (tunnel?.status == TunnelStatus.ERROR) {
                Text(
                    tunnel.errorMessage ?: "The tunnel failed",
                    style = MaterialTheme.typography.bodySmall,
                    color = AkaTheme.inks.failed,
                )
            }
        }
        Spacer(Modifier.width(AkaSpacing.sm))
        AkaSwitch(
            checked = isOn,
            onCheckedChange = onToggle,
            enabled = isOn || host != null,
            modifier = Modifier.semantics { contentDescription = rule.title },
        )
        RuleMenu(rule.title, onEdit, onDelete)
    }
}

@Composable
private fun RuleMenu(title: String, onEdit: () -> Unit, onDelete: () -> Unit) {
    var isOpen by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { isOpen = true }) {
            Icon(
                Icons.Sharp.MoreVert,
                contentDescription = "Options for $title",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(expanded = isOpen, onDismissRequest = { isOpen = false }) {
            DropdownMenuItem(
                text = { Text("Edit") },
                leadingIcon = { Icon(Icons.Sharp.Edit, contentDescription = null) },
                onClick = {
                    isOpen = false
                    onEdit()
                },
            )
            DropdownMenuItem(
                text = { Text("Delete") },
                leadingIcon = { Icon(Icons.Sharp.Delete, contentDescription = null) },
                onClick = {
                    isOpen = false
                    onDelete()
                },
            )
        }
    }
}

private val ForwardDirection.label: String
    get() = when (this) {
        ForwardDirection.LOCAL -> "Local"
        ForwardDirection.REMOTE -> "Remote"
        ForwardDirection.DYNAMIC -> "Dynamic"
    }

private val ForwardDirection.flag: String
    get() = when (this) {
        ForwardDirection.LOCAL -> "-L"
        ForwardDirection.REMOTE -> "-R"
        ForwardDirection.DYNAMIC -> "-D"
    }

private val ForwardDirection.explanation: String
    get() = when (this) {
        ForwardDirection.LOCAL -> "Opens a port on this phone that leads to a service the server can reach."
        ForwardDirection.REMOTE -> "Opens a port on the server that leads to a service this phone can reach."
        ForwardDirection.DYNAMIC -> "A SOCKS5 proxy on this phone that sends its traffic through the server."
    }

/** What the editor's fields hold. Each direction uses some of them; the others are ignored. */
internal data class ForwardDraft(
    val name: String,
    val hostId: String?,
    val direction: ForwardDirection,
    val bindAddress: String,
    val localPort: String,
    val socksPort: String,
    val localHost: String,
    val remoteHost: String,
    val remotePort: String,
    val autoStart: Boolean,
) {
    /** The local port field that [direction] shows. */
    private val shownLocalPort: String
        get() = if (direction == ForwardDirection.DYNAMIC) socksPort else localPort

    fun check(): ForwardDraftErrors = ForwardDraftErrors(
        host = if (hostId == null) "Choose a host" else null,
        bindAddress = addressError(bindAddress, isRequired = direction != ForwardDirection.REMOTE),
        localPort = portError(shownLocalPort, allowsAuto = direction != ForwardDirection.REMOTE),
        localHost = if (direction == ForwardDirection.REMOTE) addressError(localHost) else null,
        remoteHost = if (direction == ForwardDirection.LOCAL) addressError(remoteHost) else null,
        remotePort = if (direction == ForwardDirection.DYNAMIC) null else portError(remotePort, allowsAuto = false),
    )

    /** Null while [check] finds something. */
    fun toRule(id: String): PortForwardRule? {
        val host = hostId ?: return null
        if (check() != ForwardDraftErrors()) return null
        val isLocal = direction == ForwardDirection.LOCAL
        val isRemote = direction == ForwardDirection.REMOTE
        return PortForwardRule(
            id = id,
            name = name.trim(),
            hostId = host,
            direction = direction,
            bindAddress = bindAddress.trim(),
            localPort = shownLocalPort.trim().toInt(),
            localHost = if (isRemote) localHost.trim() else LOOPBACK,
            remoteHost = if (isLocal) remoteHost.trim() else LOOPBACK,
            remotePort = if (isLocal || isRemote) remotePort.trim().toInt() else 0,
            autoStartWithSession = autoStart,
        )
    }

    private fun portError(text: String, allowsAuto: Boolean): String? {
        val port = text.trim().toIntOrNull()
        return when {
            text.isBlank() -> "Enter a port"
            port != null && port in (if (allowsAuto) 0 else 1)..65535 -> null
            allowsAuto -> "Use 1 to 65535, or 0 for any free port"
            else -> "Use 1 to 65535"
        }
    }

    private fun addressError(text: String, isRequired: Boolean = true): String? = when {
        text.isBlank() -> if (isRequired) "Enter an address" else null
        text.trim().any { it.isWhitespace() } -> "An address has no spaces"
        else -> null
    }
}

/** What to say at each field, null where it is fine. */
internal data class ForwardDraftErrors(
    val host: String? = null,
    val bindAddress: String? = null,
    val localPort: String? = null,
    val localHost: String? = null,
    val remoteHost: String? = null,
    val remotePort: String? = null,
)

/** @param rule the rule to edit, or null for a new one */
@Composable
private fun PortForwardEditorDialog(
    rule: PortForwardRule?,
    hosts: List<HostProfile>,
    isRunning: Boolean,
    onSave: (PortForwardRule) -> Unit,
    onDismiss: () -> Unit,
) {
    val isSocksRule = rule?.direction == ForwardDirection.DYNAMIC
    var name by rememberSaveable { mutableStateOf(rule?.name.orEmpty()) }
    var hostId by rememberSaveable { mutableStateOf(if (rule != null) rule.hostId else hosts.singleOrNull()?.id) }
    var direction by rememberSaveable { mutableStateOf(rule?.direction ?: ForwardDirection.LOCAL) }
    var bindAddress by rememberSaveable { mutableStateOf(rule?.bindAddress ?: LOOPBACK) }
    var localPort by rememberSaveable {
        mutableStateOf(if (rule == null || isSocksRule) "" else rule.localPort.toString())
    }
    // Apart from the other local port, so that switching directions doesn't mix them up.
    var socksPort by rememberSaveable {
        mutableStateOf(if (rule != null && isSocksRule) rule.localPort.toString() else DEFAULT_SOCKS_PORT)
    }
    var localHost by rememberSaveable { mutableStateOf(rule?.localHost ?: LOOPBACK) }
    var remoteHost by rememberSaveable { mutableStateOf(rule?.remoteHost ?: LOOPBACK) }
    var remotePort by rememberSaveable {
        mutableStateOf(rule?.remotePort?.takeIf { it > 0 }?.toString().orEmpty())
    }
    var autoStart by rememberSaveable { mutableStateOf(rule?.autoStartWithSession ?: false) }
    // Empty fields aren't mistakes before the first try.
    var showsMissing by rememberSaveable { mutableStateOf(false) }

    val draft = ForwardDraft(
        name = name,
        hostId = hostId?.takeIf { id -> hosts.any { it.id == id } },
        direction = direction,
        bindAddress = bindAddress,
        localPort = localPort,
        socksPort = socksPort,
        localHost = localHost,
        remoteHost = remoteHost,
        remotePort = remotePort,
        autoStart = autoStart,
    )
    val errors = draft.check()
    fun shown(error: String?, value: String?): String? = error.takeIf { showsMissing || !value.isNullOrBlank() }

    SettingsPageDialog(
        title = if (rule == null) "New forward" else "Edit forward",
        onDismiss = onDismiss,
        confirmButton = {
            AkaButton(
                "Save",
                onClick = {
                    val saved = draft.toRule(rule?.id ?: UUID.randomUUID().toString())
                    if (saved != null) onSave(saved) else showsMissing = true
                },
            )
        },
        dismissButton = { AkaButton("Cancel", onClick = onDismiss, kind = AkaButtonKind.SECONDARY) },
    ) {
        SettingsPageSegments(
            options = ForwardDirection.entries,
            selected = direction,
            onSelect = { direction = it },
            label = { it.label },
            code = { it.flag },
        )
        Text(direction.explanation, style = MaterialTheme.typography.bodySmall)
        HostPicker(
            hosts = hosts,
            selectedId = draft.hostId,
            onSelect = { hostId = it },
            error = shown(errors.host, draft.hostId),
        )
        SettingsPageField(name, { name = it }, label = "Name (optional)")

        val bindHint = "Other devices on the network can use this port"
            .takeUnless { bindAddress.isBlank() || isLoopback(bindAddress) }
        when (direction) {
            ForwardDirection.LOCAL -> {
                AddressField(
                    bindAddress,
                    { bindAddress = it },
                    "Local bind address",
                    shown(errors.bindAddress, bindAddress),
                    bindHint,
                )
                PortField(
                    localPort,
                    { localPort = it },
                    "Local port",
                    shown(errors.localPort, localPort),
                    listenHint(localPort),
                )
                AddressField(
                    remoteHost,
                    { remoteHost = it },
                    "Remote host",
                    shown(errors.remoteHost, remoteHost),
                    "As the server sees it",
                )
                PortField(remotePort, { remotePort = it }, "Remote port", shown(errors.remotePort, remotePort))
            }

            ForwardDirection.REMOTE -> {
                AddressField(
                    bindAddress,
                    { bindAddress = it },
                    "Remote bind address",
                    shown(errors.bindAddress, bindAddress),
                    "Other addresses need GatewayPorts on the server".takeUnless { isLoopback(bindAddress) },
                )
                PortField(
                    remotePort,
                    { remotePort = it },
                    "Remote listen port",
                    shown(errors.remotePort, remotePort),
                )
                AddressField(
                    localHost,
                    { localHost = it },
                    "Local target host",
                    shown(errors.localHost, localHost),
                    "As this phone sees it",
                )
                PortField(localPort, { localPort = it }, "Local target port", shown(errors.localPort, localPort))
            }

            ForwardDirection.DYNAMIC -> {
                AddressField(
                    bindAddress,
                    { bindAddress = it },
                    "Local SOCKS5 bind address",
                    shown(errors.bindAddress, bindAddress),
                    bindHint,
                )
                PortField(
                    socksPort,
                    { socksPort = it },
                    "Local SOCKS5 port",
                    shown(errors.localPort, socksPort),
                    listenHint(socksPort),
                )
            }
        }

        Box(Modifier.akaTile()) {
            CompositionLocalProvider(LocalInTile provides true) {
                SettingsPageSwitchRow(
                    title = "Auto-start with SSH session",
                    supporting = "Starts when you open a terminal on this host",
                    checked = autoStart,
                    onCheckedChange = { autoStart = it },
                )
            }
        }
        if (rule != null && isRunning) {
            Text(
                "This tunnel is running. Changing where it leads stops it; turn it on again afterwards.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private fun isLoopback(address: String): Boolean =
    address.trim().let { it.startsWith("127.") || it == "::1" || it.equals("localhost", ignoreCase = true) }

/** For a port that this phone listens on. */
private fun listenHint(port: String): String = when (port.trim().toIntOrNull()) {
    in 1..1023 -> "Android usually blocks ports below 1024"
    else -> "0 picks any free port"
}

@Composable
private fun AddressField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    error: String?,
    hint: String? = null,
) {
    SettingsPageField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        error = error,
        hint = hint,
        code = true,
        keyboardType = KeyboardType.Uri,
    )
}

@Composable
private fun PortField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    error: String?,
    hint: String? = null,
) {
    SettingsPageField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        error = error,
        hint = hint,
        code = true,
        keyboardType = KeyboardType.Number,
    )
}

@Composable
private fun HostPicker(
    hosts: List<HostProfile>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    error: String?,
) {
    var isOpen by remember { mutableStateOf(false) }
    val selected = hosts.firstOrNull { it.id == selectedId }
    Column(verticalArrangement = Arrangement.spacedBy(AkaSpacing.xs)) {
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .akaTile(MaterialTheme.shapes.small, control = true)
                    .clickable(role = Role.DropdownList) { isOpen = true }
                    .heightIn(min = AkaSpacing.touch)
                    .padding(horizontal = AkaSpacing.lg, vertical = AkaSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Host", style = MaterialTheme.typography.bodySmall)
                    Text(
                        selected?.displayTitle ?: "Choose a host",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Icon(Icons.Sharp.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(expanded = isOpen, onDismissRequest = { isOpen = false }) {
                hosts.forEach { host ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(host.displayTitle)
                                if (host.name.isNotBlank()) {
                                    Text(
                                        host.endpointLabel,
                                        style = CodeStyle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                        onClick = {
                            isOpen = false
                            onSelect(host.id)
                        },
                    )
                }
            }
        }
        if (error != null) {
            Text(
                error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = AkaSpacing.lg),
            )
        }
    }
}
