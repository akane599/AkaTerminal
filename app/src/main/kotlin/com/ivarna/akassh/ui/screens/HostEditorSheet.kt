package com.ivarna.akassh.ui.screens

import android.view.WindowManager
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.ArrowDropDown
import androidx.compose.material.icons.sharp.Close
import androidx.compose.material.icons.sharp.ExpandLess
import androidx.compose.material.icons.sharp.ExpandMore
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.ivarna.akassh.core.mosh.MoshBootstrapException
import com.ivarna.akassh.core.mosh.MoshBootstrapper
import com.ivarna.akassh.core.ssh.resolveJumpChain
import com.ivarna.akassh.core.vault.AuthMethod
import com.ivarna.akassh.core.vault.ConnectionProtocol
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.SshConfigParser
import com.ivarna.akassh.core.vault.SshKeyRecord
import com.ivarna.akassh.ui.components.AkaSwitch
import com.ivarna.akassh.ui.components.FieldLabel
import com.ivarna.akassh.ui.components.LabeledField
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.akaSelection
import com.ivarna.akassh.ui.components.aka.akaTile
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.AkaTheme
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Creates a host, or edits [initial]. [onSave] gets a valid profile only; closing the dialog
 * afterwards is up to the caller.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HostEditorDialog(
    initial: HostProfile?,
    existingHosts: List<HostProfile>,
    keys: List<SshKeyRecord>,
    onSave: (HostProfile) -> Unit,
    onDismiss: () -> Unit,
) {
    val id = rememberSaveable { initial?.id ?: UUID.randomUUID().toString() }
    var name by rememberSaveable { mutableStateOf(initial?.name.orEmpty()) }
    var hostname by rememberSaveable { mutableStateOf(initial?.hostname.orEmpty()) }
    var port by rememberSaveable { mutableStateOf((initial?.port ?: DEFAULT_SSH_PORT).toString()) }
    var username by rememberSaveable { mutableStateOf(initial?.username.orEmpty()) }
    var protocol by rememberSaveable { mutableStateOf(initial?.protocol ?: ConnectionProtocol.SSH) }
    var authMethod by rememberSaveable {
        mutableStateOf(initial?.authMethod ?: if (keys.isEmpty()) AuthMethod.ASK_EVERY_TIME else AuthMethod.KEY)
    }
    var keyId by rememberSaveable {
        mutableStateOf(if (initial != null) initial.keyId else keys.singleOrNull()?.id)
    }
    // Not saveable: that would hand the password to the system in plain text.
    var password by remember { mutableStateOf(initial?.password.orEmpty()) }
    var jumpHostId by rememberSaveable { mutableStateOf(initial?.jumpHostId) }
    // Not saveable: startupCommand can hold secrets too (see HostProfile.toString).
    var startupCommand by remember { mutableStateOf(initial?.startupCommand.orEmpty()) }
    var moshCommand by rememberSaveable { mutableStateOf(initial?.moshServerCommand ?: DEFAULT_MOSH_SERVER) }
    var moshPorts by rememberSaveable { mutableStateOf(initial?.moshPortRange.orEmpty()) }
    var keepAlive by rememberSaveable { mutableStateOf(initial?.keepAliveSeconds?.toString().orEmpty()) }
    var pinned by rememberSaveable { mutableStateOf(initial?.pinned ?: false) }
    var isAdvancedOpen by rememberSaveable { mutableStateOf(false) }
    var showsErrors by rememberSaveable { mutableStateOf(false) }

    val otherHosts = existingHosts.filter { it.id != id }
    val key = keys.find { it.id == keyId }
    val jumpHost = otherHosts.find { it.id == jumpHostId }

    val edited = (initial ?: HostProfile(id = id, name = "", hostname = "", username = "")).copy(
        name = name.trim(),
        hostname = hostname.trim(),
        port = port.toIntOrNull() ?: 0,
        username = username.trim(),
        protocol = protocol,
        authMethod = authMethod,
        keyId = key?.id.takeIf { authMethod == AuthMethod.KEY },
        password = password.takeIf { authMethod == AuthMethod.PASSWORD && it.isNotEmpty() },
        jumpHostId = jumpHost?.id,
        startupCommand = startupCommand.trim(),
        moshServerCommand = moshCommand.trim().ifEmpty { DEFAULT_MOSH_SERVER },
        moshPortRange = moshPorts.trim(),
        keepAliveSeconds = keepAlive.toIntOrNull(),
        pinned = pinned,
    )
    val problems = hostProblems(edited, otherHosts)
    val spots = remember { HostField.entries.associateWith { BringIntoViewRequester() } }
    val scope = rememberCoroutineScope()

    fun errorOf(field: HostField): String? = problems[field].takeIf { showsErrors }
    fun Modifier.spot(field: HostField): Modifier = bringIntoViewRequester(spots.getValue(field))

    fun save() {
        val first = HostField.entries.firstOrNull { it in problems }
        if (first == null) {
            onSave(edited)
            return
        }
        showsErrors = true
        if (first.isAdvanced) isAdvancedOpen = true
        scope.launch {
            // The section may only just be opening: it is laid out by the end of the next frame.
            repeat(2) { withFrameNanos { } }
            spots.getValue(first).bringIntoView()
        }
    }

    FormDialog(
        title = if (initial == null) "New host" else "Edit host",
        onClose = onDismiss,
        actions = {
            AkaButton(
                "Save",
                onClick = ::save,
                contentPadding = PaddingValues(horizontal = AkaSpacing.lg, vertical = AkaSpacing.sm),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(AkaSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(AkaSpacing.lg),
        ) {
            LabeledField(
                label = "Name (optional)",
                value = name,
                onValueChange = { name = it },
                placeholder = if (edited.username.isEmpty() || edited.hostname.isEmpty()) {
                    "user@host"
                } else {
                    "${edited.username}@${edited.hostname}"
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm)) {
                LabeledField(
                    label = "Hostname",
                    value = hostname,
                    onValueChange = { hostname = it },
                    modifier = Modifier
                        .weight(2f)
                        .spot(HostField.HOSTNAME),
                    placeholder = "example.com",
                    error = errorOf(HostField.HOSTNAME),
                    keyboardType = KeyboardType.Uri,
                )
                LabeledField(
                    label = "Port",
                    value = port,
                    onValueChange = { port = it.digits() },
                    modifier = Modifier
                        .weight(1f)
                        .spot(HostField.PORT),
                    error = errorOf(HostField.PORT),
                    keyboardType = KeyboardType.Number,
                )
            }
            LabeledField(
                label = "Username",
                value = username,
                onValueChange = { username = it },
                modifier = Modifier.spot(HostField.USERNAME),
                error = errorOf(HostField.USERNAME),
                imeAction = ImeAction.Done,
            )

            ChoiceTiles(
                label = "Protocol",
                options = PROTOCOL_CHOICES,
                selected = protocol,
                onSelect = { protocol = it },
            )

            ChoiceTiles(
                label = "Sign in with",
                options = AUTH_CHOICES,
                selected = authMethod,
                onSelect = { authMethod = it },
            )
            when (authMethod) {
                AuthMethod.KEY -> if (keys.isEmpty()) {
                    HintText("No keys yet. Create or import a key in the Keys tab, then choose it here.")
                } else {
                    PickerField(
                        label = "Key",
                        value = key?.name ?: "Choose a key",
                        options = keys.map { PickerOption(it.id, it.name, it.algorithm.name) },
                        onPick = { keyId = it },
                        hint = if (key == null) "This host can't connect until a key is chosen." else null,
                    )
                }
                AuthMethod.PASSWORD -> LabeledField(
                    label = "Password",
                    value = password,
                    onValueChange = { password = it },
                    hint = if (password.isEmpty()) "Leave empty to be asked when connecting." else null,
                    secret = true,
                    imeAction = ImeAction.Done,
                )
                AuthMethod.ASK_EVERY_TIME -> HintText("You're asked for the password each time you connect.")
            }

            PickerField(
                label = "Jump host (ProxyJump)",
                value = jumpHost?.displayTitle ?: "None",
                options = listOf(PickerOption<String?>(null, "None")) +
                    otherHosts.map { PickerOption(it.id, it.displayTitle, it.endpointLabel) },
                onPick = { jumpHostId = it },
                modifier = Modifier.spot(HostField.JUMP_HOST),
                hint = jumpRoute(edited, otherHosts)
                    ?.takeIf { it.size > 1 }
                    ?.joinToString(prefix = "Connects through ", separator = ", then ") { it.displayTitle },
                // At once, not after Save: it says why this choice can't be kept.
                error = problems[HostField.JUMP_HOST],
            )

            LabeledField(
                label = "Startup command (optional)",
                value = startupCommand,
                onValueChange = { startupCommand = it },
                placeholder = "tmux new -A -s main",
                mono = true,
                imeAction = ImeAction.Done,
            )

            AdvancedHeader(isOpen = isAdvancedOpen, onToggle = { isAdvancedOpen = !isAdvancedOpen })
            if (isAdvancedOpen) {
                if (protocol == ConnectionProtocol.MOSH) {
                    LabeledField(
                        label = "Mosh server command",
                        value = moshCommand,
                        onValueChange = { moshCommand = it },
                        modifier = Modifier.spot(HostField.MOSH_COMMAND),
                        placeholder = DEFAULT_MOSH_SERVER,
                        error = errorOf(HostField.MOSH_COMMAND),
                        mono = true,
                    )
                    LabeledField(
                        label = "Mosh UDP ports",
                        value = moshPorts,
                        onValueChange = { moshPorts = it },
                        modifier = Modifier.spot(HostField.MOSH_PORTS),
                        placeholder = "60000:61000",
                        hint = "Leave empty to let the server choose.",
                        error = errorOf(HostField.MOSH_PORTS),
                        mono = true,
                    )
                }
                LabeledField(
                    label = "SSH keepalive (seconds)",
                    value = keepAlive,
                    onValueChange = { keepAlive = it.digits() },
                    hint = "Leave empty to use the battery setting. 0 turns it off.",
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .akaTile(MaterialTheme.shapes.small)
                        .toggleable(value = pinned, role = Role.Switch, onValueChange = { pinned = it })
                        .heightIn(min = AkaSpacing.touch)
                        .padding(horizontal = AkaSpacing.lg, vertical = AkaSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Pin to top",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    AkaSwitch(checked = pinned, onCheckedChange = null)
                }
            }
        }
    }
}

private const val DEFAULT_SSH_PORT = 22
private const val DEFAULT_MOSH_SERVER = "mosh-server"

internal val PROTOCOL_CHOICES = listOf(ConnectionProtocol.SSH to "SSH", ConnectionProtocol.MOSH to "Mosh")

private val AUTH_CHOICES = listOf(
    AuthMethod.KEY to "Key",
    AuthMethod.PASSWORD to "Password",
    AuthMethod.ASK_EVERY_TIME to "Ask",
)

/** What can be wrong with a host, in the order of the form. */
internal enum class HostField(val isAdvanced: Boolean = false) {
    HOSTNAME,
    PORT,
    USERNAME,
    JUMP_HOST,
    MOSH_COMMAND(isAdvanced = true),
    MOSH_PORTS(isAdvanced = true),
}

/** Why [host] can't be saved, by field; empty if it can. */
internal fun hostProblems(host: HostProfile, otherHosts: List<HostProfile>): Map<HostField, String> = buildMap {
    if (host.hostname.isBlank()) {
        put(HostField.HOSTNAME, "Enter a hostname or IP address")
    } else if (SshConfigParser.parseQuickConnect(host.hostname)?.hostname != host.hostname.removeSurrounding("[", "]")) {
        // It reads as more than a hostname, such as user@host or host:22, or not at all.
        put(HostField.HOSTNAME, "Only the hostname or IP address")
    }
    if (host.port !in 1..65535) put(HostField.PORT, "1 to 65535")
    if (host.username.isBlank()) put(HostField.USERNAME, "Enter a username")
    if (jumpRoute(host, otherHosts) == null) {
        put(HostField.JUMP_HOST, "These jump hosts lead back to each other. Choose another one.")
    }
    if (host.protocol == ConnectionProtocol.MOSH) {
        moshProblem(host.copy(moshPortRange = ""))?.let { put(HostField.MOSH_COMMAND, it) }
        moshProblem(host.copy(moshServerCommand = ""))?.let { put(HostField.MOSH_PORTS, it) }
    }
}

/** The jump hosts on the way to [host], first to connect first; null if they never get there. */
private fun jumpRoute(host: HostProfile, otherHosts: List<HostProfile>): List<HostProfile>? {
    val lookup = object : HostLookup {
        override fun findHost(hostId: String): HostProfile? = otherHosts.find { it.id == hostId }
        override fun findKey(keyId: String): SshKeyRecord? = null
    }
    return try {
        resolveJumpChain(host, lookup).dropLast(1)
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun moshProblem(host: HostProfile): String? = try {
    MoshBootstrapper.buildServerCommand(host)
    null
} catch (e: MoshBootstrapException) {
    e.message
}

/** Enough digits for any port. */
private fun String.digits(): String = filter { it in '0'..'9' }.take(5)

@Composable
private fun HintText(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun AdvancedHeader(isOpen: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .akaTile(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = onToggle)
            .semantics { stateDescription = if (isOpen) "Expanded" else "Collapsed" }
            .heightIn(min = AkaSpacing.touch)
            .padding(horizontal = AkaSpacing.lg, vertical = AkaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Advanced",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Icon(
            if (isOpen) Icons.Sharp.ExpandLess else Icons.Sharp.ExpandMore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * A form over the whole screen. The padding given to [content] keeps it clear of the system bars and
 * the keyboard. The back gesture does the same as the button at the top left, [onClose].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FormDialog(
    title: String,
    onClose: () -> Unit,
    closeIcon: ImageVector = Icons.Sharp.Close,
    closeLabel: String = "Close",
    actions: @Composable RowScope.() -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        // Otherwise Android may also pan the window, on top of the padding for the keyboard.
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            @Suppress("DEPRECATION")
            window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        val background = MaterialTheme.colorScheme.background
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = onClose) { Icon(closeIcon, contentDescription = closeLabel) }
                    },
                    actions = actions,
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = background,
                        scrolledContainerColor = background,
                    ),
                )
            },
            bottomBar = bottomBar,
            containerColor = background,
            contentWindowInsets = WindowInsets.safeDrawing,
            content = content,
        )
    }
}

/** A few choices side by side, one of them selected. */
@Composable
internal fun <T> ChoiceTiles(
    label: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AkaSpacing.xs)) {
        FieldLabel(label)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
        ) {
            options.forEach { (value, text) ->
                val isSelected = value == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .akaSelection(isSelected, shape = MaterialTheme.shapes.small)
                        .selectable(selected = isSelected, role = Role.RadioButton, onClick = { onSelect(value) })
                        .heightIn(min = AkaSpacing.touch)
                        .padding(horizontal = AkaSpacing.xs, vertical = AkaSpacing.sm),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

internal data class PickerOption<out T>(val value: T, val title: String, val detail: String? = null)

/** Shows [value] and opens a menu of [options]: for lists too long for [ChoiceTiles]. */
@Composable
internal fun <T> PickerField(
    label: String,
    value: String,
    options: List<PickerOption<T>>,
    onPick: (T) -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    error: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    var isOpen by remember { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AkaSpacing.xs)) {
        FieldLabel(label)
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .akaTile(MaterialTheme.shapes.small, control = true)
                    .clickable(role = Role.DropdownList, onClick = { isOpen = true })
                    .semantics { contentDescription = "$label: $value" }
                    .heightIn(min = AkaSpacing.touch)
                    .padding(horizontal = AkaSpacing.lg, vertical = AkaSpacing.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    value,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(Icons.Sharp.ArrowDropDown, contentDescription = null, tint = colors.onSurfaceVariant)
            }
            AkaMenu(expanded = isOpen, onDismiss = { isOpen = false }) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(option.title, style = MaterialTheme.typography.bodyLarge)
                                option.detail?.let {
                                    Text(
                                        it,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                        onClick = {
                            isOpen = false
                            onPick(option.value)
                        },
                    )
                }
            }
        }
        (error ?: hint)?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (error != null) colors.error else colors.onSurfaceVariant,
            )
        }
    }
}

/** Material's menu is the colour of the ground here, so it gets a dye that stands out from it. */
@Composable
internal fun AkaMenu(expanded: Boolean, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier.background(AkaTheme.inks.tilePressed),
    ) {
        content()
    }
}
