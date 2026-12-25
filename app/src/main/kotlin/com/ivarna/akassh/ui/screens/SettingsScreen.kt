package com.ivarna.akassh.ui.screens

import android.content.Context
import android.widget.Toast
import androidx.biometric.BiometricManager
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.sharp.ArrowBack
import androidx.compose.material.icons.automirrored.sharp.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ivarna.akassh.BuildConfig
import com.ivarna.akassh.core.utils.BatteryPreferences
import com.ivarna.akassh.core.utils.MoshBackgroundMode
import com.ivarna.akassh.ui.components.AkaSwitch
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
import com.ivarna.akassh.ui.components.aka.AkaRow
import com.ivarna.akassh.ui.components.aka.SectionLabel
import com.ivarna.akassh.ui.components.aka.TileGap
import com.ivarna.akassh.ui.components.aka.akaSelection
import com.ivarna.akassh.ui.components.aka.akaTile
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.CodeStyle

private val ForegroundKeepAliveChoices = listOf(0, 30, 45, 60, 120)
private val BackgroundKeepAliveChoices = listOf(0, 60, 120, 300)

private enum class KeepAliveSetting { FOREGROUND, BACKGROUND }

/**
 * The app's settings. Battery behaviour comes first; [onBatteryPolicyChanged] is called after a
 * connection preference was stored, so that open connections can take it over, and [onAppLockChanged]
 * after the app lock was turned on or off.
 */
@Composable
fun SettingsScreen(
    knownHostCount: Int,
    onOpenTerminalSettings: () -> Unit,
    onOpenKnownHosts: () -> Unit,
    onBatteryPolicyChanged: () -> Unit,
    onAppLockChanged: () -> Unit,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var moshMode by remember { mutableStateOf(BatteryPreferences.getMoshBackgroundMode(context)) }
    var foregroundSeconds by remember { mutableIntStateOf(BatteryPreferences.getSshKeepAliveSeconds(context)) }
    var backgroundSeconds by remember {
        mutableIntStateOf(BatteryPreferences.getSshBackgroundKeepAliveSeconds(context))
    }
    var autoReconnect by remember { mutableStateOf(BatteryPreferences.isAutoReconnectForeground(context)) }
    var appLock by remember { mutableStateOf(BatteryPreferences.isBiometricLockEnabled(context)) }
    var choosing by rememberSaveable { mutableStateOf<KeepAliveSetting?>(null) }

    SettingsPageScaffold(title = "Settings", onBack = onBack, modifier = modifier) { padding ->
        SettingsPageColumn(padding) {
            SectionLabel("Battery & connections")
            Text(
                "Mosh in the background",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = AkaSpacing.lg + AkaSpacing.xs, vertical = AkaSpacing.xs),
            )
            Column(Modifier.selectableGroup()) {
                MoshBackgroundMode.entries.forEach { mode ->
                    OptionTile(
                        title = mode.title,
                        supporting = mode.explanation,
                        selected = mode == moshMode,
                        onClick = {
                            moshMode = mode
                            BatteryPreferences.setMoshBackgroundMode(context, mode)
                            onBatteryPolicyChanged()
                        },
                        modifier = Modifier.padding(horizontal = AkaSpacing.lg, vertical = TileGap),
                    )
                }
            }
            Spacer(Modifier.height(AkaSpacing.md))
            ValueRow(
                title = "SSH keepalive while in use",
                supporting = "How often an open app checks that the connection is still there",
                value = keepAliveLabel(foregroundSeconds),
                onClick = { choosing = KeepAliveSetting.FOREGROUND },
            )
            ValueRow(
                title = "SSH keepalive in the background",
                supporting = "Every check wakes the radio. Off leaves it to TCP.",
                value = keepAliveLabel(backgroundSeconds),
                onClick = { choosing = KeepAliveSetting.BACKGROUND },
            )
            SettingsPageSwitchRow(
                title = "Reconnect on return",
                supporting = "Reconnect dropped SSH sessions when returning to the app",
                checked = autoReconnect,
                onCheckedChange = {
                    autoReconnect = it
                    BatteryPreferences.setAutoReconnectForeground(context, it)
                },
            )

            SectionLabel("Terminal")
            AkaRow(
                "Terminal appearance & keys",
                supporting = "Font size, custom font, extra keys, held-key repeat",
                onClick = onOpenTerminalSettings,
                trailing = { OpensPageIcon() },
            )

            SectionLabel("Security")
            SettingsPageSwitchRow(
                title = "Biometric / device lock",
                supporting = "Ask for your fingerprint, face or screen lock before showing the vault",
                checked = appLock,
                onCheckedChange = { wanted ->
                    val problem = if (wanted) appLockProblem(context) else null
                    if (problem == null) {
                        appLock = wanted
                        BatteryPreferences.setBiometricLockEnabled(context, wanted)
                        onAppLockChanged()
                    } else {
                        Toast.makeText(context, problem, Toast.LENGTH_LONG).show()
                    }
                },
            )
            AkaRow(
                "Known hosts",
                supporting = if (knownHostCount == 1) "1 trusted host key" else "$knownHostCount trusted host keys",
                onClick = onOpenKnownHosts,
                trailing = { OpensPageIcon() },
            )

            SectionLabel("About")
            AkaRow("AkaSSH", supporting = "v${BuildConfig.VERSION_NAME} · Pure Kotlin SSH / Mosh / SFTP")
        }
    }

    when (choosing) {
        KeepAliveSetting.FOREGROUND -> KeepAliveDialog(
            title = "SSH keepalive while in use",
            choices = ForegroundKeepAliveChoices,
            selected = foregroundSeconds,
            label = ::keepAliveLabel,
            onSelect = {
                foregroundSeconds = it
                BatteryPreferences.setSshKeepAliveSeconds(context, it)
                choosing = null
                onBatteryPolicyChanged()
            },
            onDismiss = { choosing = null },
        )

        KeepAliveSetting.BACKGROUND -> KeepAliveDialog(
            title = "SSH keepalive in the background",
            choices = BackgroundKeepAliveChoices,
            selected = backgroundSeconds,
            label = { if (it == 0) "Off — TCP only (Recommended)" else keepAliveLabel(it) },
            onSelect = {
                backgroundSeconds = it
                BatteryPreferences.setSshBackgroundKeepAliveSeconds(context, it)
                choosing = null
                onBatteryPolicyChanged()
            },
            onDismiss = { choosing = null },
        )

        null -> Unit
    }
}

private val MoshBackgroundMode.title: String
    get() = when (this) {
        MoshBackgroundMode.ECO -> "Eco — sleep completely (Recommended)"
        MoshBackgroundMode.NAT_KEEPALIVE_60S -> "NAT keepalive — 60s"
        MoshBackgroundMode.ALWAYS_ACTIVE -> "Always active — 3s"
    }

private val MoshBackgroundMode.explanation: String
    get() = when (this) {
        MoshBackgroundMode.ECO -> "Sends nothing until you come back, then catches up"
        MoshBackgroundMode.NAT_KEEPALIVE_60S -> "One small packet a minute, for networks that forget idle connections"
        MoshBackgroundMode.ALWAYS_ACTIVE -> "The full heartbeat, which uses the most battery"
    }

private fun keepAliveLabel(seconds: Int): String = if (seconds == 0) "Off" else "${seconds}s"

/** Why the app lock can't be turned on, or null when the device is able to unlock it again. */
private fun appLockProblem(context: Context): String? =
    when (BiometricManager.from(context).canAuthenticate(vaultAuthenticators())) {
        BiometricManager.BIOMETRIC_SUCCESS -> null
        BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ->
            "Set up a screen lock or fingerprint in Android settings first"
        else -> "This device can't check a fingerprint, face or screen lock right now"
    }

@Composable
private fun KeepAliveDialog(
    title: String,
    choices: List<Int>,
    selected: Int,
    label: (Int) -> String,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    SettingsPageDialog(
        title = title,
        onDismiss = onDismiss,
        confirmButton = { AkaButton("Cancel", onClick = onDismiss, kind = AkaButtonKind.SECONDARY) },
    ) {
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(TileGap * 2)) {
            choices.forEach { OptionTile(title = label(it), selected = it == selected, onClick = { onSelect(it) }) }
        }
    }
}

/** One of several exclusive options; its parent is a `selectableGroup`. */
@Composable
private fun OptionTile(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .akaSelection(selected, pressed = pressed)
            .selectable(
                selected = selected,
                interactionSource = interaction,
                indication = null,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .heightIn(min = AkaSpacing.touch)
            .padding(horizontal = AkaSpacing.lg, vertical = AkaSpacing.md),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        if (supporting != null) {
            Text(
                supporting,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ValueRow(title: String, supporting: String, value: String, onClick: () -> Unit) {
    AkaRow(
        title,
        supporting = supporting,
        onClick = onClick,
        trailing = {
            Text(value, style = CodeStyle, color = MaterialTheme.colorScheme.secondary)
        },
    )
}

@Composable
private fun OpensPageIcon() {
    Icon(
        Icons.AutoMirrored.Sharp.KeyboardArrowRight,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

// ─── Building blocks of the settings, keys, tunnels and known-hosts pages ─────

/** A page with a flat top bar on the ground. [content] has to apply the padding it gets. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsPageScaffold(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val scheme = MaterialTheme.colorScheme
    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = scheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        title,
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Sharp.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                actions = actions,
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = scheme.background,
                    scrolledContainerColor = scheme.surfaceContainer,
                    navigationIconContentColor = scheme.onBackground,
                    titleContentColor = scheme.onBackground,
                    actionIconContentColor = scheme.onSurfaceVariant,
                ),
            )
        },
        content = content,
    )
}

/** The scrolling body of a page that isn't a list. */
@Composable
internal fun SettingsPageColumn(padding: PaddingValues, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(padding)
            .verticalScroll(rememberScrollState())
            .padding(bottom = AkaSpacing.xxl),
        content = content,
    )
}

/** A setting with a switch; the whole row toggles it. */
@Composable
internal fun SettingsPageSwitchRow(
    title: String,
    supporting: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    AkaRow(
        title = title,
        supporting = supporting,
        modifier = Modifier.toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange),
        trailing = { AkaSwitch(checked = checked, onCheckedChange = null) },
    )
}

/** What a list page shows while it has nothing to list. */
@Composable
internal fun SettingsPageEmpty(
    title: String,
    text: String,
    padding: PaddingValues,
    actions: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(padding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AkaSpacing.xl, vertical = AkaSpacing.xxl),
        verticalArrangement = Arrangement.spacedBy(AkaSpacing.md),
    ) {
        Text(title, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onBackground)
        Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(AkaSpacing.xs))
        actions()
    }
}

/** A small label in a container: an algorithm, a count. */
@Composable
internal fun SettingsPageChip(
    text: String,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .akaTile(MaterialTheme.shapes.extraSmall, control = true)
            .padding(horizontal = AkaSpacing.sm, vertical = AkaSpacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
    ) {
        leading?.invoke()
        Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

/** A dialog whose content scrolls. It sits a dye below the tiles, so that they stand out on it. */
@Composable
internal fun SettingsPageDialog(
    title: String,
    onDismiss: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = confirmButton,
        dismissButton = dismissButton,
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AkaSpacing.md),
                content = content,
            )
        },
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        tonalElevation = 0.dp,
    )
}

/** Asks before something is removed for good. */
@Composable
internal fun SettingsPageConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    SettingsPageDialog(
        title = title,
        onDismiss = onDismiss,
        confirmButton = {
            Button(
                onClick = onConfirm,
                modifier = Modifier.heightIn(min = AkaSpacing.touch),
                shape = MaterialTheme.shapes.small,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text(confirmLabel, style = MaterialTheme.typography.labelLarge)
            }
        },
        dismissButton = { AkaButton("Cancel", onClick = onDismiss, kind = AkaButtonKind.SECONDARY) },
    ) {
        Text(text)
    }
}

/** A dialog's text field. An [error] takes the place of the [hint]. */
@Composable
internal fun SettingsPageField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    error: String? = null,
    hint: String? = null,
    enabled: Boolean = true,
    code: Boolean = false,
    secret: Boolean = false,
    lines: Int = 1,
    keyboardType: KeyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
) {
    val note = error ?: hint
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        enabled = enabled,
        textStyle = if (code) CodeStyle else LocalTextStyle.current,
        label = { Text(label) },
        supportingText = if (note != null) {
            { Text(note) }
        } else {
            null
        },
        isError = error != null,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(autoCorrect = !(code || secret), keyboardType = keyboardType),
        singleLine = lines == 1,
        minLines = lines,
        maxLines = lines,
        shape = MaterialTheme.shapes.small,
    )
}

/** A few short exclusive options next to each other, each with an optional second line in code. */
@Composable
internal fun <T> SettingsPageSegments(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    label: (T) -> String,
    enabled: Boolean = true,
    code: ((T) -> String)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
    ) {
        options.forEach { option ->
            val interaction = remember { MutableInteractionSource() }
            val pressed by interaction.collectIsPressedAsState()
            Column(
                modifier = Modifier
                    .weight(1f)
                    .akaSelection(option == selected, pressed = pressed, shape = MaterialTheme.shapes.small)
                    .selectable(
                        selected = option == selected,
                        interactionSource = interaction,
                        indication = null,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { onSelect(option) },
                    )
                    .heightIn(min = AkaSpacing.touch)
                    .padding(horizontal = AkaSpacing.xs, vertical = AkaSpacing.sm),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    label(option),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
                if (code != null) {
                    Text(code(option), style = CodeStyle, color = MaterialTheme.colorScheme.secondary)
                }
            }
        }
    }
}
