package com.ivarna.akassh.ui.screens

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.Add
import androidx.compose.material.icons.sharp.Remove
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.ivarna.akassh.R
import com.ivarna.akassh.core.terminal.TerminalFont
import com.ivarna.akassh.core.utils.SafFileHelper
import com.ivarna.akassh.core.utils.TerminalPreferences
import com.ivarna.akassh.core.vault.VaultAccessGate
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
import com.ivarna.akassh.ui.components.aka.SectionLabel
import com.ivarna.akassh.ui.components.aka.TileGap
import com.ivarna.akassh.ui.components.aka.akaTile
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.CodeStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val FONT_STEP = 1

/** Many file managers call fonts application/octet-stream; the import checks what it gets. */
private val FontMimeTypes = arrayOf(
    "font/*",
    "application/x-font-ttf",
    "application/x-font-otf",
    "application/font-sfnt",
    "application/vnd.ms-opentype",
    "application/octet-stream",
)

/** Text size, typeface and extra keys of every terminal. */
@Composable
fun TerminalSettingsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    vaultAccessGate: VaultAccessGate = VaultAccessGate { true },
) {
    val context = LocalContext.current
    var extraKeys by remember { mutableStateOf(TerminalPreferences.isExtraKeysEnabled(context)) }
    var acceleratedKeys by remember { mutableStateOf(TerminalPreferences.isKeyRepeatAccelerated(context)) }

    SettingsPageScaffold(title = "Terminal", onBack = onBack, modifier = modifier) { padding ->
        SettingsPageColumn(padding) {
            SectionLabel("Text")
            FontSizeTile()
            FontTile(vaultAccessGate = vaultAccessGate)

            SectionLabel("Keyboard")
            SettingsPageSwitchRow(
                title = "Extra keyboard rows",
                supporting = "Show CTRL, ALT, ESC, arrows and symbols under the terminal",
                checked = extraKeys,
                onCheckedChange = {
                    extraKeys = it
                    TerminalPreferences.setExtraKeysEnabled(context, it)
                },
            )
            SettingsPageSwitchRow(
                title = stringResource(R.string.terminal_settings_accelerate_keys),
                supporting = stringResource(R.string.terminal_settings_accelerate_keys_summary),
                checked = acceleratedKeys,
                onCheckedChange = {
                    acceleratedKeys = it
                    TerminalPreferences.setKeyRepeatAccelerated(context, it)
                },
            )
        }
    }
}

@Composable
private fun FontSizeTile() {
    val context = LocalContext.current
    var fontSize by remember { mutableIntStateOf(TerminalPreferences.getFontSize(context)) }
    val change = { step: Int ->
        fontSize = (fontSize + step).coerceIn(TerminalPreferences.FONT_MIN, TerminalPreferences.FONT_MAX)
        TerminalPreferences.setFontSize(context, fontSize)
    }
    SettingTile {
        SettingHead("Font size", "Pinching the terminal changes this too.")
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            StepButton(Icons.Sharp.Remove, "Smaller", enabled = fontSize > TerminalPreferences.FONT_MIN) {
                change(-FONT_STEP)
            }
            Text(
                stringResource(R.string.terminal_settings_font_size_value, fontSize),
                style = CodeStyle.copy(
                    fontSize = MaterialTheme.typography.headlineSmall.fontSize,
                    lineHeight = MaterialTheme.typography.headlineSmall.lineHeight,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            StepButton(Icons.Sharp.Add, "Larger", enabled = fontSize < TerminalPreferences.FONT_MAX) {
                change(FONT_STEP)
            }
        }
    }
}

@Composable
private fun FontTile(vaultAccessGate: VaultAccessGate) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    var customFont by remember { mutableStateOf(TerminalFont.customName(appContext)) }
    var isBusy by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || !vaultAccessGate.isVaultAccessible()) return@rememberLauncherForActivityResult
        isBusy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                TerminalFont.import(appContext, uri) { !isActive }
            }
            isBusy = false
            customFont = TerminalFont.customName(appContext)
            val message = when (result) {
                TerminalFont.ImportResult.Ok -> R.string.terminal_settings_font_ok
                TerminalFont.ImportResult.Unreadable -> R.string.terminal_settings_font_unreadable
                TerminalFont.ImportResult.NotMonospace -> R.string.terminal_settings_font_not_monospace
            }
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    SettingTile {
        SettingHead(
            stringResource(R.string.terminal_settings_font),
            stringResource(R.string.terminal_settings_font_summary),
        )
        Text(
            customFont?.let { stringResource(R.string.terminal_settings_font_custom, it) }
                ?: stringResource(R.string.terminal_settings_font_bundled),
            style = CodeStyle,
            color = MaterialTheme.colorScheme.secondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        // Stacked: two labelled buttons side by side don't fit a 360dp phone.
        AkaButton(
            stringResource(R.string.terminal_settings_font_choose),
            onClick = {
                SafFileHelper.launchSafPicker(
                    launch = { picker.launch(FontMimeTypes) },
                    onActivityNotFound = {
                        Toast.makeText(context, "No app can open files on this device", Toast.LENGTH_SHORT).show()
                    },
                )
            },
            enabled = !isBusy,
            kind = AkaButtonKind.SECONDARY,
            modifier = Modifier.fillMaxWidth(),
        )
        if (customFont != null) {
            AkaButton(
                stringResource(R.string.terminal_settings_font_reset),
                onClick = {
                    isBusy = true
                    scope.launch {
                        withContext(Dispatchers.IO) { TerminalFont.reset(appContext) }
                        isBusy = false
                        customFont = TerminalFont.customName(appContext)
                    }
                },
                enabled = !isBusy,
                kind = AkaButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun SettingTile(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AkaSpacing.lg, vertical = TileGap)
            .akaTile()
            .padding(AkaSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(AkaSpacing.md),
    ) {
        content()
    }
}

@Composable
private fun SettingHead(title: String, summary: String) {
    Column {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun StepButton(icon: ImageVector, description: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(
        onClick = onClick,
        modifier = Modifier.size(AkaSpacing.touch),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        colors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Icon(icon, contentDescription = description)
    }
}
