package com.ivarna.akassh.ui.screens

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.Add
import androidx.compose.material.icons.sharp.ContentCopy
import androidx.compose.material.icons.sharp.Delete
import androidx.compose.material.icons.sharp.FileUpload
import androidx.compose.material.icons.sharp.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ivarna.akassh.R
import com.ivarna.akassh.core.vault.KeyAlgorithm
import com.ivarna.akassh.core.vault.KeyImportResult
import com.ivarna.akassh.core.vault.SshKeyManager
import com.ivarna.akassh.core.vault.SshKeyRecord
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
import com.ivarna.akassh.ui.components.aka.AkaConfirmDialog
import com.ivarna.akassh.ui.components.aka.AkaDialog
import com.ivarna.akassh.ui.components.aka.AkaSegments
import com.ivarna.akassh.ui.components.aka.AkaTextField
import com.ivarna.akassh.ui.components.aka.MarkState
import com.ivarna.akassh.ui.components.aka.SafFileHelper
import com.ivarna.akassh.ui.components.aka.StatusMark
import com.ivarna.akassh.ui.components.aka.TileGap
import com.ivarna.akassh.ui.components.aka.akaTile
import com.ivarna.akassh.ui.terminal.TerminalClipboard
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.AkaTheme
import com.ivarna.akassh.ui.theme.CodeStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class NewKeyDialog { GENERATE, IMPORT }

/** The SSH keys in the vault. [onUpsertKey] may throw; the dialogs then say so and stay open. */
@Composable
fun KeysScreen(
    keys: List<SshKeyRecord>,
    onUpsertKey: suspend (SshKeyRecord) -> Unit,
    onDeleteKey: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var adding by rememberSaveable { mutableStateOf<NewKeyDialog?>(null) }
    var deletingId by rememberSaveable { mutableStateOf<String?>(null) }

    SettingsPageScaffold(title = "SSH keys", modifier = modifier) { padding ->
        if (keys.isEmpty()) {
            SettingsPageEmpty(
                title = "No keys yet",
                text = "A key signs you in without a password. Make one here and add its public half to your " +
                    "server, or bring a private key you already use.",
                padding = padding,
            ) {
                AkaButton(
                    "Generate Ed25519 key",
                    icon = Icons.Sharp.Add,
                    onClick = { adding = NewKeyDialog.GENERATE },
                    modifier = Modifier.fillMaxWidth(),
                )
                AkaButton(
                    "Import private key",
                    icon = Icons.Sharp.FileUpload,
                    onClick = { adding = NewKeyDialog.IMPORT },
                    kind = AkaButtonKind.SECONDARY,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(top = AkaSpacing.sm, bottom = AkaSpacing.xxl),
            ) {
                item(key = "actions", contentType = "actions") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = AkaSpacing.lg, end = AkaSpacing.lg, bottom = AkaSpacing.md),
                        horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
                    ) {
                        AkaButton(
                            "Generate",
                            icon = Icons.Sharp.Add,
                            onClick = { adding = NewKeyDialog.GENERATE },
                            contentPadding = PaddingValues(AkaSpacing.md),
                            modifier = Modifier.weight(1f),
                        )
                        AkaButton(
                            "Import",
                            icon = Icons.Sharp.FileUpload,
                            onClick = { adding = NewKeyDialog.IMPORT },
                            kind = AkaButtonKind.SECONDARY,
                            contentPadding = PaddingValues(AkaSpacing.md),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                items(keys, key = { "key ${it.id}" }, contentType = { "key" }) { key ->
                    KeyRow(key, onDelete = { deletingId = key.id })
                }
            }
        }
    }

    when (adding) {
        NewKeyDialog.GENERATE -> GenerateKeyDialog(onUpsertKey, onDismiss = { adding = null })
        NewKeyDialog.IMPORT -> ImportKeyDialog(onUpsertKey, onDismiss = { adding = null })
        null -> Unit
    }
    keys.firstOrNull { it.id == deletingId }?.let { key ->
        AkaConfirmDialog(
            title = "Delete ${key.name}?",
            text = "The private key is gone for good, and hosts that use it need another one. " +
                "Servers keep accepting its public key until you remove it there.",
            confirmLabel = "Delete",
            onConfirm = {
                deletingId = null
                onDeleteKey(key.id)
            },
            onDismiss = { deletingId = null },
        )
    }
}

@Composable
private fun KeyRow(key: SshKeyRecord, onDelete: () -> Unit) {
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AkaSpacing.lg, vertical = TileGap)
            .akaTile()
            .padding(start = AkaSpacing.lg, end = AkaSpacing.xs, top = AkaSpacing.md, bottom = AkaSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AkaSpacing.xs)) {
            Text(key.name, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
            ) {
                SettingsPageChip(key.algorithm.name)
                if (key.passphrase != null) {
                    Icon(
                        Icons.Sharp.Lock,
                        contentDescription = "Protected by a passphrase",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Text(key.fingerprintSha256, style = CodeStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(
            onClick = { TerminalClipboard.copy(context, key.publicKeyOpenSsh, R.string.terminal_copied) },
        ) {
            Icon(
                Icons.Sharp.ContentCopy,
                contentDescription = "Copy the public key of ${key.name}",
                tint = MaterialTheme.colorScheme.secondary,
            )
        }
        IconButton(onClick = onDelete) {
            Icon(
                Icons.Sharp.Delete,
                contentDescription = "Delete ${key.name}",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val KeyAlgorithm.choiceLabel: String
    get() = if (this == KeyAlgorithm.RSA) "RSA-4096" else name

@Composable
private fun GenerateKeyDialog(onUpsertKey: suspend (SshKeyRecord) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    // Leaving the dialog cancels this, so that a key still being made isn't saved.
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf("Phone Ed25519") }
    var algorithm by rememberSaveable { mutableStateOf(KeyAlgorithm.ED25519) }
    // Not saveable: secrets don't belong in the saved instance state.
    var passphrase by remember { mutableStateOf("") }
    var isBusy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }

    val generate: () -> Unit = {
        isBusy = true
        failure = null
        scope.launch {
            try {
                val record = withContext(Dispatchers.IO) {
                    SshKeyManager.generateKey(name.trim(), algorithm, passphrase.ifEmpty { null })
                }
                onUpsertKey(record)
                Toast.makeText(context, "${record.name} is ready", Toast.LENGTH_SHORT).show()
                onDismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = "Couldn't make the key: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                isBusy = false
            }
        }
    }

    AkaDialog(
        title = "Generate key",
        onDismiss = { if (!isBusy) onDismiss() },
        confirmButton = { AkaButton("Generate", onClick = generate, enabled = !isBusy && name.isNotBlank()) },
        dismissButton = { AkaButton("Cancel", onClick = onDismiss, kind = AkaButtonKind.SECONDARY) },
        dismissOnClickOutside = false,
    ) {
        AkaTextField(
            label = "Name",
            value = name,
            onValueChange = { name = it },
            error = if (name.isBlank()) "Give the key a name" else null,
            enabled = !isBusy,
        )
        AkaSegments(
            options = KeyAlgorithm.entries,
            selected = algorithm,
            onSelect = { chosen ->
                // The suggested name follows the algorithm until the user writes their own.
                if (name == suggestedName(algorithm)) name = suggestedName(chosen)
                algorithm = chosen
            },
            label = { it.choiceLabel },
            enabled = !isBusy,
        )
        AkaTextField(
            label = "Passphrase (optional)",
            value = passphrase,
            onValueChange = { passphrase = it },
            hint = "Kept in the vault, so connecting doesn't ask for it",
            enabled = !isBusy,
            secret = true,
            imeAction = ImeAction.Done,
        )
        if (isBusy) {
            BusyLine(if (algorithm == KeyAlgorithm.RSA) "Generating. RSA can take a while." else "Generating")
        }
        failure?.let { FailureLine(it) }
    }
}

private fun suggestedName(algorithm: KeyAlgorithm): String = when (algorithm) {
    KeyAlgorithm.ED25519 -> "Phone Ed25519"
    KeyAlgorithm.RSA -> "Phone RSA"
    KeyAlgorithm.ECDSA -> "Phone ECDSA"
}

@Composable
private fun ImportKeyDialog(onUpsertKey: suspend (SshKeyRecord) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf("") }
    // Not saveable: secrets don't belong in the saved instance state.
    var keyText by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var isBusy by remember { mutableStateOf(false) }
    var keyError by remember { mutableStateOf<String?>(null) }
    var passphraseError by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val passphraseFocus = remember { FocusRequester() }

    LaunchedEffect(passphraseError) {
        if (passphraseError != null) passphraseFocus.requestFocus()
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        isBusy = true
        scope.launch {
            val (text, fileName) = withContext(Dispatchers.IO) {
                SafFileHelper.readBoundedUtf8Text(context, uri, SafFileHelper.MAX_PRIVATE_KEY_BYTES) to
                    SafFileHelper.queryDisplayName(context, uri)
            }
            isBusy = false
            passphraseError = null
            if (text == null) {
                keyError = "That file isn't a private key"
            } else {
                keyError = null
                keyText = text
                if (name.isBlank()) name = fileName.orEmpty()
            }
        }
    }

    val import: () -> Unit = {
        isBusy = true
        keyError = null
        passphraseError = null
        failure = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    SshKeyManager.importPrivateKey(name.trim(), keyText, passphrase.ifEmpty { null })
                }
                when (result) {
                    is KeyImportResult.Ok -> {
                        onUpsertKey(result.record)
                        Toast.makeText(context, "${result.record.name} imported", Toast.LENGTH_SHORT).show()
                        onDismiss()
                    }
                    KeyImportResult.PassphraseRequired -> passphraseError = "This key needs its passphrase"
                    KeyImportResult.WrongPassphrase -> passphraseError = "That passphrase doesn't open the key"
                    is KeyImportResult.InvalidKey -> keyError = result.reason
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = "Couldn't import the key: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                isBusy = false
            }
        }
    }

    AkaDialog(
        title = "Import private key",
        onDismiss = { if (!isBusy) onDismiss() },
        confirmButton = {
            AkaButton("Import", onClick = import, enabled = !isBusy && name.isNotBlank() && keyText.isNotBlank())
        },
        dismissButton = { AkaButton("Cancel", onClick = onDismiss, kind = AkaButtonKind.SECONDARY) },
        dismissOnClickOutside = false,
    ) {
        AkaButton(
            "Choose file",
            icon = Icons.Sharp.FileUpload,
            onClick = {
                SafFileHelper.launchSafPicker(
                    launch = { picker.launch(arrayOf("*/*")) },
                    onActivityNotFound = {
                        failure = "No app can open files on this device. Paste the key instead."
                    },
                )
            },
            enabled = !isBusy,
            kind = AkaButtonKind.SECONDARY,
            modifier = Modifier.fillMaxWidth(),
        )
        AkaTextField(
            label = "Or paste the key",
            value = keyText,
            onValueChange = {
                keyText = it
                keyError = null
            },
            error = keyError,
            hint = "OpenSSH, PEM or PuTTY, starting with its BEGIN line",
            enabled = !isBusy,
            mono = true,
            minLines = 4,
            maxLines = 4,
            keyboardType = KeyboardType.Ascii,
            imeAction = ImeAction.Default,
        )
        AkaTextField(
            label = "Name",
            value = name,
            onValueChange = { name = it },
            enabled = !isBusy,
        )
        AkaTextField(
            label = "Passphrase, if it has one",
            value = passphrase,
            onValueChange = {
                passphrase = it
                passphraseError = null
            },
            focusRequester = passphraseFocus,
            error = passphraseError,
            enabled = !isBusy,
            secret = true,
            imeAction = ImeAction.Done,
        )
        if (isBusy) BusyLine("Reading the key")
        failure?.let { FailureLine(it) }
    }
}

@Composable
private fun BusyLine(text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
    ) {
        StatusMark(MarkState.WORKING)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun FailureLine(text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
    ) {
        StatusMark(MarkState.FAILED)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = AkaTheme.inks.failed)
    }
}
