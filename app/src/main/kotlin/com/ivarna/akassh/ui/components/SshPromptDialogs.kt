package com.ivarna.akassh.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.GppBad
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import com.ivarna.akassh.core.runtime.PendingSshPrompt
import com.ivarna.akassh.core.ssh.AuthPrompts
import com.ivarna.akassh.core.ssh.HostKeyPrompt
import com.ivarna.akassh.core.ssh.sanitizeServerPromptText
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
import com.ivarna.akassh.ui.components.aka.AkaDestructiveButton
import com.ivarna.akassh.ui.components.aka.AkaDialog
import com.ivarna.akassh.ui.components.aka.AkaFieldLabel
import com.ivarna.akassh.ui.components.aka.AkaTextField
import com.ivarna.akassh.ui.components.aka.akaTile
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.CodeStyle

/**
 * Shows the question a connection is waiting on, over whatever screen is open. Every way out of a
 * dialog answers the prompt: the connecting thread waits until something does.
 */
@Composable
fun SshPromptHost(prompt: PendingSshPrompt?) {
    if (prompt == null) return
    // One prompt can follow another without a null in between: focus and shown passwords start over too.
    key(prompt) {
        when (prompt) {
            is PendingSshPrompt.HostKey -> when (val question = prompt.prompt) {
                is HostKeyPrompt.NewHost -> NewHostDialog(question, prompt.respond)
                is HostKeyPrompt.ChangedHost -> ChangedHostDialog(question, prompt.respond)
            }
            is PendingSshPrompt.Password -> PasswordDialog(prompt)
            is PendingSshPrompt.Passphrase -> PassphraseDialog(prompt)
            is PendingSshPrompt.KeyboardInteractive -> KeyboardInteractiveDialog(prompt)
        }
    }
}

@Composable
private fun NewHostDialog(question: HostKeyPrompt.NewHost, respond: (Boolean) -> Unit) {
    AkaDialog(
        title = "Trust this server?",
        onDismiss = { respond(false) },
        confirmButton = { AkaButton("Trust & connect", onClick = { respond(true) }) },
        dismissButton = { AkaButton("Cancel", onClick = { respond(false) }, kind = AkaButtonKind.SECONDARY) },
    ) {
        BodyText("This is the first connection to this server. If you can, compare the fingerprint with the server's own.")
        HostKeyIdentity(question)
        Fingerprint("SHA-256 fingerprint", question.fingerprintSha256)
    }
}

@Composable
private fun ChangedHostDialog(question: HostKeyPrompt.ChangedHost, respond: (Boolean) -> Unit) {
    AkaDialog(
        title = "Host key changed!",
        onDismiss = { respond(false) },
        // The usual place of "yes" holds the safe answer here.
        confirmButton = { AkaButton("Cancel", onClick = { respond(false) }) },
        dismissButton = { AkaDestructiveButton("Replace & connect", onClick = { respond(true) }) },
        warningIcon = Icons.Sharp.GppBad,
    ) {
        BodyText(
            "This is not the key you trusted before. Someone may be intercepting the connection, " +
                "or the server was reinstalled.",
        )
        HostKeyIdentity(question)
        Fingerprint("Trusted before", question.oldFingerprintSha256)
        Fingerprint("Offered now", question.newFingerprintSha256)
        BodyText("Replace the key only if you know why it changed.")
    }
}

@Composable
private fun PasswordDialog(prompt: PendingSshPrompt.Password) {
    var password by remember(prompt) { mutableStateOf("") }
    fun submit() {
        if (password.isNotEmpty()) prompt.respond(password)
    }
    AkaDialog(
        title = "Password",
        onDismiss = { prompt.respond(null) },
        confirmButton = { AkaButton("Connect", onClick = { submit() }, enabled = password.isNotEmpty()) },
        dismissButton = { AkaButton("Cancel", onClick = { prompt.respond(null) }, kind = AkaButtonKind.SECONDARY) },
        dismissOnClickOutside = false,
    ) {
        BodyText("To sign in to ${prompt.hostLabel}")
        AkaTextField(
            label = "Password for ${prompt.username}",
            value = password,
            onValueChange = { password = it },
            secret = true,
            autoFocus = true,
            imeAction = ImeAction.Go,
            onImeAction = { submit() },
        )
    }
}

@Composable
private fun PassphraseDialog(prompt: PendingSshPrompt.Passphrase) {
    var passphrase by remember(prompt) { mutableStateOf("") }
    fun submit() {
        if (passphrase.isNotEmpty()) prompt.respond(passphrase)
    }
    AkaDialog(
        title = "Unlock key",
        onDismiss = { prompt.respond(null) },
        confirmButton = { AkaButton("Unlock", onClick = { submit() }, enabled = passphrase.isNotEmpty()) },
        dismissButton = { AkaButton("Cancel", onClick = { prompt.respond(null) }, kind = AkaButtonKind.SECONDARY) },
        dismissOnClickOutside = false,
    ) {
        AkaTextField(
            label = "Passphrase for ${prompt.keyName}",
            value = passphrase,
            onValueChange = { passphrase = it },
            secret = true,
            autoFocus = true,
            imeAction = ImeAction.Go,
            onImeAction = { submit() },
        )
    }
}

@Composable
private fun KeyboardInteractiveDialog(prompt: PendingSshPrompt.KeyboardInteractive) {
    val boundedFields = remember(prompt) { prompt.fields.take(AuthPrompts.MAX_KBI_PROMPTS) }
    val safeName = remember(prompt) {
        sanitizeServerPromptText(prompt.name, AuthPrompts.MAX_KBI_LABEL_CHARS).trim()
    }
    val safeInstruction = remember(prompt) {
        sanitizeServerPromptText(
            prompt.instruction,
            AuthPrompts.MAX_KBI_INSTRUCTION_CHARS,
            allowNewlines = true,
        ).trim()
    }
    val answers = remember(prompt) { mutableStateListOf<String>().apply { boundedFields.forEach { _ -> add("") } } }
    fun submit() {
        if (prompt.fields.size > AuthPrompts.MAX_KBI_PROMPTS) {
            prompt.respond(null)
        } else {
            prompt.respond(answers.toList())
        }
    }
    AkaDialog(
        title = "The server is asking",
        onDismiss = { prompt.respond(null) },
        confirmButton = { AkaButton("Continue", onClick = { submit() }) },
        dismissButton = { AkaButton("Cancel", onClick = { prompt.respond(null) }, kind = AkaButtonKind.SECONDARY) },
        dismissOnClickOutside = false,
    ) {
        formatKeyboardInteractiveTarget(prompt.hostLabel, prompt.username)?.let { target ->
            BodyText(target)
        }
        // Written by the server, so it stays below the app's own title and target identity.
        if (safeName.isNotBlank()) {
            Text(
                safeName,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        if (safeInstruction.isNotBlank()) BodyText(safeInstruction)
        boundedFields.forEachIndexed { index, field ->
            val isLast = index == boundedFields.lastIndex
            val label = sanitizeServerPromptText(field.prompt, AuthPrompts.MAX_KBI_LABEL_CHARS)
                .trim()
                .trimEnd(':')
                .ifEmpty { "Answer" }
            AkaTextField(
                label = label,
                value = answers[index],
                onValueChange = { answers[index] = it },
                secret = !field.echo,
                autoFocus = index == 0,
                imeAction = if (isLast) ImeAction.Go else ImeAction.Next,
                onImeAction = if (isLast) ({ submit() }) else null,
            )
        }
    }
}

@Composable
private fun BodyText(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

internal fun formatKeyboardInteractiveTarget(hostLabel: String, username: String): String? {
    val host = hostLabel.trim()
    val user = username.trim()
    return when {
        user.isNotEmpty() && host.isNotEmpty() -> "For $user@$host"
        host.isNotEmpty() -> "For $host"
        user.isNotEmpty() -> "For $user"
        else -> null
    }
}

@Composable
private fun HostKeyIdentity(question: HostKeyPrompt) {
    Column {
        Text(question.hostKeyId, style = CodeStyle, color = MaterialTheme.colorScheme.onSurface)
        Text(question.algorithm, style = CodeStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Fingerprint(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(AkaSpacing.xs)) {
        AkaFieldLabel(label)
        SelectionContainer {
            Text(
                value,
                style = CodeStyle,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .akaTile(MaterialTheme.shapes.small)
                    .padding(AkaSpacing.md),
            )
        }
    }
}
