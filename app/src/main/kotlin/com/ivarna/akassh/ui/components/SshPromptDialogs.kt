package com.ivarna.akassh.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.GppBad
import androidx.compose.material.icons.sharp.Visibility
import androidx.compose.material.icons.sharp.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.ivarna.akassh.core.runtime.PendingSshPrompt
import com.ivarna.akassh.core.ssh.AuthPrompts
import com.ivarna.akassh.core.ssh.HostKeyPrompt
import com.ivarna.akassh.core.ssh.sanitizeServerPromptText
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
import com.ivarna.akassh.ui.components.aka.akaTile
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.AkaTheme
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
    PromptDialog(
        title = "Trust this server?",
        onDismiss = { respond(false) },
        confirm = { AkaButton("Trust & connect", onClick = { respond(true) }) },
        dismiss = { AkaButton("Cancel", onClick = { respond(false) }, kind = AkaButtonKind.SECONDARY) },
    ) {
        BodyText("This is the first connection to this server. If you can, compare the fingerprint with the server's own.")
        HostKeyIdentity(question)
        Fingerprint("SHA-256 fingerprint", question.fingerprintSha256)
    }
}

@Composable
private fun ChangedHostDialog(question: HostKeyPrompt.ChangedHost, respond: (Boolean) -> Unit) {
    PromptDialog(
        title = "Host key changed!",
        onDismiss = { respond(false) },
        // The usual place of "yes" holds the safe answer here.
        confirm = { AkaButton("Cancel", onClick = { respond(false) }) },
        dismiss = { DestructiveButton("Replace & connect", onClick = { respond(true) }) },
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
    PromptDialog(
        title = "Password",
        onDismiss = { prompt.respond(null) },
        confirm = { AkaButton("Connect", onClick = ::submit, enabled = password.isNotEmpty()) },
        dismiss = { AkaButton("Cancel", onClick = { prompt.respond(null) }, kind = AkaButtonKind.SECONDARY) },
        dismissOnClickOutside = false,
    ) {
        BodyText("To sign in to ${prompt.hostLabel}")
        LabeledField(
            label = "Password for ${prompt.username}",
            value = password,
            onValueChange = { password = it },
            secret = true,
            autoFocus = true,
            imeAction = ImeAction.Go,
            onImeAction = ::submit,
        )
    }
}

@Composable
private fun PassphraseDialog(prompt: PendingSshPrompt.Passphrase) {
    var passphrase by remember(prompt) { mutableStateOf("") }
    fun submit() {
        if (passphrase.isNotEmpty()) prompt.respond(passphrase)
    }
    PromptDialog(
        title = "Unlock key",
        onDismiss = { prompt.respond(null) },
        confirm = { AkaButton("Unlock", onClick = ::submit, enabled = passphrase.isNotEmpty()) },
        dismiss = { AkaButton("Cancel", onClick = { prompt.respond(null) }, kind = AkaButtonKind.SECONDARY) },
        dismissOnClickOutside = false,
    ) {
        LabeledField(
            label = "Passphrase for ${prompt.keyName}",
            value = passphrase,
            onValueChange = { passphrase = it },
            secret = true,
            autoFocus = true,
            imeAction = ImeAction.Go,
            onImeAction = ::submit,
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
    PromptDialog(
        title = "The server is asking",
        onDismiss = { prompt.respond(null) },
        confirm = { AkaButton("Continue", onClick = ::submit) },
        dismiss = { AkaButton("Cancel", onClick = { prompt.respond(null) }, kind = AkaButtonKind.SECONDARY) },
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
            LabeledField(
                label = label,
                value = answers[index],
                onValueChange = { answers[index] = it },
                secret = !field.echo,
                autoFocus = index == 0,
                imeAction = if (isLast) ImeAction.Go else ImeAction.Next,
                onImeAction = if (isLast) ::submit else null,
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
        FieldLabel(label)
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

/** The app's small dialog. A [warningIcon] also turns the title into a warning. */
@Composable
internal fun PromptDialog(
    title: String,
    onDismiss: () -> Unit,
    confirm: @Composable () -> Unit,
    dismiss: @Composable () -> Unit,
    warningIcon: ImageVector? = null,
    /** Off where something is typed: a tap beside the dialog would throw it away. */
    dismissOnClickOutside: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = confirm,
        dismissButton = dismiss,
        icon = warningIcon?.let { { Icon(it, contentDescription = null) } },
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AkaSpacing.md),
                content = content,
            )
        },
        // One dye below the tiles and fields on it.
        containerColor = colors.surfaceContainer,
        iconContentColor = colors.error,
        titleContentColor = if (warningIcon != null) colors.error else colors.onSurface,
        tonalElevation = 0.dp,
        properties = DialogProperties(dismissOnClickOutside = dismissOnClickOutside),
    )
}

/** For an action that can't be undone; [AkaButton]'s akane fill means "main action", not "danger". */
@Composable
internal fun DestructiveButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = AkaSpacing.touch),
        shape = MaterialTheme.shapes.small,
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = colors.errorContainer,
            contentColor = colors.onErrorContainer,
        ),
        border = BorderStroke(1.dp, colors.error),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

/** The name above a form control. */
@Composable
internal fun FieldLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.secondary,
    )
}

/**
 * A text field with its label above it. A [secret] one is masked and has a button to show it. No
 * autocorrect: everything typed into these forms is a name, an address or a secret.
 */
@Composable
internal fun LabeledField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    hint: String? = null,
    error: String? = null,
    mono: Boolean = false,
    secret: Boolean = false,
    autoFocus: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = 1,
    keyboardType: KeyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Next,
    onImeAction: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val inks = AkaTheme.inks
    val textStyle = if (mono) CodeStyle else MaterialTheme.typography.bodyLarge
    val focus = remember { FocusRequester() }
    var isShown by remember { mutableStateOf(false) }
    if (autoFocus) LaunchedEffect(focus) { focus.requestFocus() }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(AkaSpacing.xs)) {
        FieldLabel(label)
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focus)
                .semantics { contentDescription = label },
            textStyle = textStyle,
            placeholder = placeholder?.let { { Text(it, style = textStyle) } },
            trailingIcon = if (secret) {
                {
                    IconButton(onClick = { isShown = !isShown }) {
                        Icon(
                            if (isShown) Icons.Sharp.VisibilityOff else Icons.Sharp.Visibility,
                            contentDescription = if (isShown) "Hide" else "Show",
                        )
                    }
                }
            } else {
                null
            },
            supportingText = (error ?: hint)?.let { { Text(it) } },
            isError = error != null,
            visualTransformation = if (secret && !isShown) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = keyboardType, imeAction = imeAction),
            keyboardActions = if (onImeAction != null) KeyboardActions { onImeAction() } else KeyboardActions.Default,
            singleLine = maxLines == 1,
            minLines = minLines,
            maxLines = maxLines,
            shape = MaterialTheme.shapes.small,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = inks.tile,
                unfocusedContainerColor = inks.tile,
                errorContainerColor = inks.tile,
                focusedBorderColor = colors.secondary,
                unfocusedBorderColor = inks.controlLine,
                cursorColor = colors.secondary,
            ),
        )
    }
}
