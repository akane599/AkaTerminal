package com.ivarna.akassh.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.ivarna.akassh.core.vault.KnownHostEntry
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
import com.ivarna.akassh.ui.components.aka.AkaConfirmDialog
import com.ivarna.akassh.ui.components.aka.TileGap
import com.ivarna.akassh.ui.components.aka.akaTile
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.CodeStyle

/** The host keys the user has trusted. Removing one brings the trust question back. */
@Composable
fun KnownHostsScreen(
    entries: List<KnownHostEntry>,
    onRemove: (hostKeyId: String, algorithm: String) -> Unit,
    onClearAll: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var removing by remember { mutableStateOf<KnownHostEntry?>(null) }
    var isClearing by rememberSaveable { mutableStateOf(false) }

    SettingsPageScaffold(
        title = "Known hosts",
        onBack = onBack,
        modifier = modifier,
        actions = {
            if (entries.isNotEmpty()) {
                AkaButton(
                    "Clear all",
                    onClick = { isClearing = true },
                    kind = AkaButtonKind.SECONDARY,
                    contentPadding = PaddingValues(horizontal = AkaSpacing.md, vertical = AkaSpacing.sm),
                    modifier = Modifier.padding(end = AkaSpacing.md),
                )
            }
        },
    ) { padding ->
        if (entries.isEmpty()) {
            SettingsPageEmpty(
                title = "No trusted hosts yet",
                text = "The first time you connect to a server, AkaSSH shows its fingerprint and asks whether " +
                    "you trust it. The keys you accept are listed here.",
                padding = padding,
                actions = {},
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(top = AkaSpacing.sm, bottom = AkaSpacing.xxl),
            ) {
                items(entries, key = { "${it.hostKeyId} ${it.algorithm}" }) { entry ->
                    KnownHostRow(entry, onRemove = { removing = entry })
                }
            }
        }
    }

    removing?.let { entry ->
        AkaConfirmDialog(
            title = "Remove this host key?",
            text = "The next connection to ${entry.hostKeyId} asks you to check its fingerprint again.",
            confirmLabel = "Remove",
            onConfirm = {
                removing = null
                onRemove(entry.hostKeyId, entry.algorithm)
            },
            onDismiss = { removing = null },
        )
    }
    if (isClearing) {
        AkaConfirmDialog(
            title = "Remove all host keys?",
            text = "Every server asks you to check its fingerprint again on the next connection.",
            confirmLabel = "Remove all",
            onConfirm = {
                isClearing = false
                onClearAll()
            },
            onDismiss = { isClearing = false },
        )
    }
}

@Composable
private fun KnownHostRow(entry: KnownHostEntry, onRemove: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AkaSpacing.lg, vertical = TileGap)
            .akaTile()
            .padding(start = AkaSpacing.lg, end = AkaSpacing.xs, top = AkaSpacing.md, bottom = AkaSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AkaSpacing.xs)) {
            Text(
                entry.hostKeyId,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            SettingsPageChip(entry.algorithm)
            Text(
                entry.fingerprintSha256,
                style = CodeStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onRemove) {
            Icon(
                Icons.Sharp.Delete,
                contentDescription = "Remove the key of ${entry.hostKeyId}",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
