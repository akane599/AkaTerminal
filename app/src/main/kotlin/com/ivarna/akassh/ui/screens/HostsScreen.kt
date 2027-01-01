package com.ivarna.akassh.ui.screens

import android.widget.Toast
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.Add
import androidx.compose.material.icons.sharp.Bolt
import androidx.compose.material.icons.sharp.Close
import androidx.compose.material.icons.sharp.Dns
import androidx.compose.material.icons.sharp.FileUpload
import androidx.compose.material.icons.sharp.Folder
import androidx.compose.material.icons.sharp.MoreVert
import androidx.compose.material.icons.sharp.Search
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ivarna.akassh.core.vault.AuthMethod
import com.ivarna.akassh.core.vault.ConnectionProtocol
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.PortForwardRule
import com.ivarna.akassh.core.vault.SshConfigParser
import com.ivarna.akassh.core.vault.SshKeyRecord
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
import com.ivarna.akassh.ui.components.aka.AkaDestructiveButton
import com.ivarna.akassh.ui.components.aka.AkaDialog
import com.ivarna.akassh.ui.components.aka.AkaMenu
import com.ivarna.akassh.ui.components.aka.AkaPickerField
import com.ivarna.akassh.ui.components.aka.AkaPickerOption
import com.ivarna.akassh.ui.components.aka.AkaSegments
import com.ivarna.akassh.ui.components.aka.AkaTextField
import com.ivarna.akassh.ui.components.aka.AkaWordmark
import com.ivarna.akassh.ui.components.aka.MarkState
import com.ivarna.akassh.ui.components.aka.SectionLabel
import com.ivarna.akassh.ui.components.aka.StatusMark
import com.ivarna.akassh.ui.components.aka.TileGap
import com.ivarna.akassh.ui.components.aka.akaTile
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.AkaTheme
import com.ivarna.akassh.ui.theme.CodeStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

/** With fewer hosts than this, all of them are in view anyway. */
private const val SEARCH_FROM_HOSTS = 4

private enum class HostsDialog { NEW, EDIT, DELETE, QUICK_CONNECT, IMPORT }

/**
 * The home screen: tap a host to connect. [onConnectHost] gets saved hosts, [onQuickConnect] one that
 * is in no list and has an id of its own, and [onSaveAndConnect] one like it that has to be saved first.
 * Where [onQuickConnect] throws, its dialog stays open and shows the message.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HostsScreen(
    hosts: List<HostProfile>,
    keys: List<SshKeyRecord>,
    tunnels: List<PortForwardRule>,
    activeSessionCount: Int,
    onConnectHost: (HostProfile) -> Unit,
    onQuickConnect: (HostProfile) -> Unit,
    onOpenSftp: (HostProfile) -> Unit,
    onOpenActiveTerminal: () -> Unit,
    onSaveHost: suspend (HostProfile) -> Unit,
    onSaveAndConnect: suspend (HostProfile) -> Unit,
    onDeleteHost: (String) -> Unit,
    onImportConfig: suspend (List<HostProfile>, List<PortForwardRule>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dialog by rememberSaveable { mutableStateOf<HostsDialog?>(null) }
    /** The host that EDIT and DELETE are about. */
    var targetId by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    val closeDialog = { dialog = null }

    Scaffold(
        modifier = modifier,
        topBar = {
            HostsTopBar(
                activeSessionCount = activeSessionCount,
                onOpenActiveTerminal = onOpenActiveTerminal,
                onImport = { dialog = HostsDialog.IMPORT },
                onQuickConnect = { dialog = HostsDialog.QUICK_CONNECT },
            )
        },
        floatingActionButton = {
            if (hosts.isNotEmpty()) {
                AkaButton("Add host", onClick = { dialog = HostsDialog.NEW }, icon = Icons.Sharp.Add)
            }
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        if (hosts.isEmpty()) {
            NoHosts(
                onAdd = { dialog = HostsDialog.NEW },
                onQuickConnect = { dialog = HostsDialog.QUICK_CONNECT },
                onImport = { dialog = HostsDialog.IMPORT },
                modifier = Modifier.padding(padding),
            )
        } else {
            HostList(
                hosts = hosts,
                keys = keys,
                query = query,
                onQueryChange = { query = it },
                onConnect = onConnectHost,
                onOpenSftp = onOpenSftp,
                onSave = { updated ->
                    scope.launch {
                        runDialogSubmit(
                            fallbackError = "Couldn't save host",
                            onError = { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() },
                        ) {
                            onSaveHost(updated)
                        }
                    }
                },
                onEdit = {
                    targetId = it.id
                    dialog = HostsDialog.EDIT
                },
                onDelete = {
                    targetId = it.id
                    dialog = HostsDialog.DELETE
                },
                modifier = Modifier
                    .padding(padding)
                    .consumeWindowInsets(padding)
                    .imePadding(),
            )
        }
    }

    val target = hosts.find { it.id == targetId }
    when (dialog) {
        null -> Unit
        HostsDialog.NEW -> HostEditorDialog(
            initial = null,
            existingHosts = hosts,
            keys = keys,
            onSave = onSaveHost,
            onDismiss = closeDialog,
        )
        HostsDialog.EDIT -> if (target != null) {
            HostEditorDialog(
                initial = target,
                existingHosts = hosts,
                keys = keys,
                onSave = onSaveHost,
                onDismiss = closeDialog,
            )
        }
        HostsDialog.DELETE -> if (target != null) {
            DeleteHostDialog(
                host = target,
                tunnelCount = tunnels.count { it.hostId == target.id },
                dependents = hosts.filter { it.jumpHostId == target.id },
                onDelete = {
                    closeDialog()
                    onDeleteHost(target.id)
                },
                onDismiss = closeDialog,
            )
        }
        HostsDialog.QUICK_CONNECT -> QuickConnectDialog(
            keys = keys,
            onConnect = { host, save ->
                if (save) onSaveAndConnect(host) else onQuickConnect(host)
            },
            onDismiss = closeDialog,
        )
        HostsDialog.IMPORT -> SshConfigImportDialog(
            onImport = onImportConfig,
            onDismiss = closeDialog,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HostsTopBar(
    activeSessionCount: Int,
    onOpenActiveTerminal: () -> Unit,
    onImport: () -> Unit,
    onQuickConnect: () -> Unit,
) {
    val background = MaterialTheme.colorScheme.background
    TopAppBar(
        title = { AkaWordmark(style = MaterialTheme.typography.titleLarge) },
        actions = {
            if (activeSessionCount > 0) LiveSessions(activeSessionCount, onOpenActiveTerminal)
            IconButton(onClick = onImport) {
                Icon(Icons.Sharp.FileUpload, contentDescription = "Import ~/.ssh/config")
            }
            IconButton(onClick = onQuickConnect) {
                Icon(Icons.Sharp.Bolt, contentDescription = "Quick connect")
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = background, scrolledContainerColor = background),
    )
}

@Composable
private fun LiveSessions(count: Int, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .akaTile(MaterialTheme.shapes.small, control = true)
            .clickable(onClickLabel = "Open the terminal", role = Role.Button, onClick = onClick)
            .padding(horizontal = AkaSpacing.md, vertical = AkaSpacing.sm),
        horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusMark(MarkState.RUNNING)
        Text(
            "$count live",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
    }
}

@Composable
private fun NoHosts(
    onAdd: () -> Unit,
    onQuickConnect: () -> Unit,
    onImport: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(AkaSpacing.xl)
                .widthIn(max = 320.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AkaSpacing.md),
        ) {
            Icon(
                Icons.Sharp.Dns,
                contentDescription = null,
                modifier = Modifier.size(AkaSpacing.touch),
                tint = MaterialTheme.colorScheme.outline,
            )
            Text(
                "No hosts yet",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                "Save a server once, then connect with one tap.",
                modifier = Modifier.padding(bottom = AkaSpacing.md),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            AkaButton("Add host", onClick = onAdd, modifier = Modifier.fillMaxWidth())
            AkaButton(
                "Quick connect",
                onClick = onQuickConnect,
                modifier = Modifier.fillMaxWidth(),
                kind = AkaButtonKind.SECONDARY,
            )
            AkaButton(
                "Import ~/.ssh/config",
                onClick = onImport,
                modifier = Modifier.fillMaxWidth(),
                kind = AkaButtonKind.SECONDARY,
            )
        }
    }
}

@Composable
private fun HostList(
    hosts: List<HostProfile>,
    keys: List<SshKeyRecord>,
    query: String,
    onQueryChange: (String) -> Unit,
    onConnect: (HostProfile) -> Unit,
    onOpenSftp: (HostProfile) -> Unit,
    onSave: (HostProfile) -> Unit,
    onEdit: (HostProfile) -> Unit,
    onDelete: (HostProfile) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isSearchable = hosts.size >= SEARCH_FROM_HOSTS
    val shown = remember(hosts, query, isSearchable) {
        // Without the field, a query left in it would hide hosts for no visible reason.
        sortedHosts(if (isSearchable) hosts.matching(query) else hosts)
    }
    val (pinned, others) = shown.partition { it.pinned }

    fun LazyListScope.section(label: String, members: List<HostProfile>) {
        if (members.isEmpty()) return
        item(key = "section-$label") { SectionLabel(label) }
        items(members, key = { it.id }) { host ->
            HostRow(
                host = host,
                jumpName = host.jumpHostId?.let { id -> hosts.find { it.id == id }?.displayTitle },
                isKeyMissing = host.authMethod == AuthMethod.KEY && keys.none { it.id == host.keyId },
                onConnect = { onConnect(host) },
                onOpenSftp = { onOpenSftp(host) },
                onTogglePin = { onSave(host.copy(pinned = !host.pinned)) },
                onEdit = { onEdit(host) },
                onDuplicate = { onSave(host.duplicate()) },
                onDelete = { onDelete(host) },
            )
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        // Room to scroll the last row out from under the "Add host" button.
        contentPadding = PaddingValues(bottom = AkaSpacing.touch + AkaSpacing.xxl),
    ) {
        if (isSearchable) item(key = "search") { SearchField(query, onQueryChange) }
        section("Pinned", pinned)
        section("Hosts", others)
        if (shown.isEmpty()) {
            item(key = "no-match") {
                Text(
                    "No host matches \"${query.trim()}\"",
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AkaSpacing.xl),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun SearchField(query: String, onQueryChange: (String) -> Unit) {
    val inks = AkaTheme.inks
    val colors = MaterialTheme.colorScheme
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AkaSpacing.lg, vertical = AkaSpacing.sm)
            .semantics { contentDescription = "Search hosts" },
        placeholder = { Text("Search hosts") },
        leadingIcon = { Icon(Icons.Sharp.Search, contentDescription = null) },
        trailingIcon = if (query.isEmpty()) {
            null
        } else {
            {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Sharp.Close, contentDescription = "Clear search")
                }
            }
        },
        keyboardOptions = KeyboardOptions(autoCorrect = false, imeAction = ImeAction.Search),
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = inks.tile,
            unfocusedContainerColor = inks.tile,
            focusedBorderColor = colors.secondary,
            unfocusedBorderColor = inks.tileEdge,
            cursorColor = colors.secondary,
        ),
    )
}

@Composable
private fun HostRow(
    host: HostProfile,
    jumpName: String?,
    isKeyMissing: Boolean,
    onConnect: () -> Unit,
    onOpenSftp: () -> Unit,
    onTogglePin: () -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val isPressed by interaction.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AkaSpacing.lg, vertical = TileGap)
            .akaTile(pressed = isPressed)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                onClickLabel = "Connect",
                role = Role.Button,
                onClick = onConnect,
            )
            .heightIn(min = 64.dp)
            .padding(start = AkaSpacing.lg, top = AkaSpacing.sm, bottom = AkaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AkaSpacing.xxs)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    host.displayTitle,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                ProtocolPill(host.protocol)
            }
            Text(
                host.endpointLabel,
                style = CodeStyle,
                color = colors.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (jumpName != null) {
                Text(
                    "via $jumpName",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isKeyMissing) {
                Text("No key chosen", style = MaterialTheme.typography.bodySmall, color = colors.tertiary)
            }
        }
        IconButton(onClick = onOpenSftp) {
            Icon(
                Icons.Sharp.Folder,
                contentDescription = "Open SFTP on ${host.displayTitle}",
                tint = colors.onSurfaceVariant,
            )
        }
        HostMenu(
            host = host,
            onConnect = onConnect,
            onOpenSftp = onOpenSftp,
            onTogglePin = onTogglePin,
            onEdit = onEdit,
            onDuplicate = onDuplicate,
            onDelete = onDelete,
        )
    }
}

@Composable
private fun ProtocolPill(protocol: ConnectionProtocol) {
    val shape = MaterialTheme.shapes.extraSmall
    val size = MaterialTheme.typography.labelSmall
    Text(
        protocol.name,
        modifier = Modifier
            .border(1.dp, AkaTheme.inks.controlLine, shape)
            .padding(horizontal = AkaSpacing.xs),
        style = CodeStyle.copy(fontSize = size.fontSize, lineHeight = size.lineHeight),
        color = MaterialTheme.colorScheme.secondary,
        maxLines = 1,
    )
}

@Composable
private fun HostMenu(
    host: HostProfile,
    onConnect: () -> Unit,
    onOpenSftp: () -> Unit,
    onTogglePin: () -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    var isOpen by remember { mutableStateOf(false) }

    fun closeThen(action: () -> Unit): () -> Unit = {
        isOpen = false
        action()
    }

    Box {
        IconButton(onClick = { isOpen = true }) {
            Icon(
                Icons.Sharp.MoreVert,
                contentDescription = "More for ${host.displayTitle}",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        AkaMenu(expanded = isOpen, onDismiss = { isOpen = false }) {
            HostMenuItem("Connect", onClick = closeThen(onConnect))
            HostMenuItem("Open SFTP", onClick = closeThen(onOpenSftp))
            HostMenuItem(if (host.pinned) "Unpin" else "Pin to top", onClick = closeThen(onTogglePin))
            HostMenuItem("Edit", onClick = closeThen(onEdit))
            HostMenuItem("Duplicate", onClick = closeThen(onDuplicate))
            HostMenuItem("Delete", onClick = closeThen(onDelete), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun HostMenuItem(
    text: String,
    onClick: () -> Unit,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    DropdownMenuItem(
        text = { Text(text, style = MaterialTheme.typography.bodyLarge, color = color) },
        onClick = onClick,
    )
}

@Composable
private fun DeleteHostDialog(
    host: HostProfile,
    tunnelCount: Int,
    /** The hosts that connect through [host]. */
    dependents: List<HostProfile>,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    AkaDialog(
        title = "Delete ${host.displayTitle}?",
        onDismiss = onDismiss,
        confirmButton = { AkaDestructiveButton("Delete", onClick = onDelete) },
        dismissButton = { AkaButton("Cancel", onClick = onDismiss, kind = AkaButtonKind.SECONDARY) },
    ) {
        val consequences = listOfNotNull(
            "The host and its saved settings are removed from this phone.",
            tunnelCount.takeIf { it > 0 }?.let { "Also deletes ${countLabel(it, "tunnel")}." },
            dependents.takeIf { it.isNotEmpty() }
                ?.joinToString(prefix = "No longer a jump host for: ") { it.displayTitle },
        )
        consequences.forEach {
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun QuickConnectDialog(
    keys: List<SshKeyRecord>,
    onConnect: suspend (host: HostProfile, save: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var protocol by rememberSaveable { mutableStateOf(ConnectionProtocol.SSH) }
    var keyId by rememberSaveable { mutableStateOf<String?>(null) }
    // Not saveable: that would hand the password to the system in plain text.
    var password by remember { mutableStateOf("") }
    var save by rememberSaveable { mutableStateOf(false) }
    var isBusy by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val key = keys.find { it.id == keyId }

    fun connect() {
        if (isBusy) return
        val target = SshConfigParser.parseQuickConnect(address)
        val username = target?.username
        when {
            target == null -> error = "Use the form user@host or user@host:port"
            username == null -> error = "Add a username, such as root@${target.hostname}"
            else -> {
                val profile = HostProfile(
                    id = UUID.randomUUID().toString(),
                    name = "",
                    hostname = target.hostname,
                    port = target.port,
                    username = username,
                    protocol = protocol,
                    authMethod = when {
                        key != null -> AuthMethod.KEY
                        password.isNotEmpty() -> AuthMethod.PASSWORD
                        else -> AuthMethod.ASK_EVERY_TIME
                    },
                    keyId = key?.id,
                    password = password.takeIf { key == null && it.isNotEmpty() },
                )
                isBusy = true
                saveError = null
                scope.launch {
                    runDialogSubmit(
                        fallbackError = "Couldn't save host",
                        onError = { saveError = it },
                        onFinished = { isBusy = false },
                        onSuccess = onDismiss,
                    ) {
                        onConnect(profile, save)
                    }
                }
            }
        }
    }

    AkaDialog(
        title = "Quick connect",
        onDismiss = { if (!isBusy) onDismiss() },
        confirmButton = {
            AkaButton(
                if (save) "Save & connect" else "Connect",
                onClick = { connect() },
                enabled = !isBusy,
            )
        },
        dismissButton = { AkaButton("Cancel", onClick = onDismiss, kind = AkaButtonKind.SECONDARY) },
        dismissOnClickOutside = false,
    ) {
        AkaTextField(
            label = "Address",
            value = address,
            onValueChange = {
                address = it
                error = null
            },
            placeholder = "user@host:22",
            error = error,
            mono = true,
            autoFocus = true,
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Go,
            onImeAction = { connect() },
        )
        AkaSegments(
            options = PROTOCOL_CHOICES.map { it.first },
            selected = protocol,
            onSelect = { protocol = it },
            label = { choice -> PROTOCOL_CHOICES.first { it.first == choice }.second },
            title = "Protocol",
        )
        if (keys.isNotEmpty()) {
            AkaPickerField(
                label = "Key",
                value = key?.name ?: "None",
                options = listOf(AkaPickerOption<String?>(null, "None")) +
                    keys.map { AkaPickerOption(it.id, it.name, it.algorithm.name) },
                onPick = { keyId = it },
            )
        }
        if (key == null) {
            AkaTextField(
                label = "Password (optional)",
                value = password,
                onValueChange = { password = it },
                hint = "Leave empty to be asked.",
                secret = true,
                imeAction = ImeAction.Go,
                onImeAction = { connect() },
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(value = save, enabled = !isBusy, role = Role.Checkbox, onValueChange = { save = it })
                .heightIn(min = AkaSpacing.touch),
            horizontalArrangement = Arrangement.spacedBy(AkaSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val colors = MaterialTheme.colorScheme
            Checkbox(
                checked = save,
                onCheckedChange = null,
                enabled = !isBusy,
                colors = CheckboxDefaults.colors(checkedColor = colors.secondary, checkmarkColor = colors.onSecondary),
            )
            Text("Save to my hosts", style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
        }
        saveError?.let { InlineFailureRow(it) }
    }
}

/**
 * Runs a suspending dialog persistence action so dialogs stay open with inline errors on failure,
 * dismiss only on success, reset busy state on completion, and never swallow [CancellationException].
 */
internal suspend inline fun runDialogSubmit(
    fallbackError: String,
    crossinline onError: (String) -> Unit,
    crossinline onFinished: () -> Unit = {},
    crossinline onSuccess: () -> Unit = {},
    crossinline block: suspend () -> Unit,
) {
    try {
        block()
        onSuccess()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onError(e.message?.takeIf { it.isNotBlank() } ?: fallbackError)
    } finally {
        onFinished()
    }
}

@Composable
internal fun InlineFailureRow(message: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
    ) {
        StatusMark(MarkState.FAILED)
        Text(message, style = MaterialTheme.typography.bodyMedium, color = AkaTheme.inks.failed)
    }
}

/** Latest connection first; hosts never connected to follow by name. */
internal fun sortedHosts(hosts: List<HostProfile>): List<HostProfile> = hosts.sortedWith(
    compareByDescending<HostProfile> { it.lastConnectedAt }
        .thenBy(String.CASE_INSENSITIVE_ORDER) { it.displayTitle },
)

internal fun List<HostProfile>.matching(query: String): List<HostProfile> {
    val text = query.trim()
    return filter { host ->
        listOf(host.name, host.hostname, host.username).any { it.contains(text, ignoreCase = true) }
    }
}

private fun HostProfile.duplicate(): HostProfile = copy(
    id = UUID.randomUUID().toString(),
    name = "$displayTitle copy",
    pinned = false,
    lastConnectedAt = 0L,
)
