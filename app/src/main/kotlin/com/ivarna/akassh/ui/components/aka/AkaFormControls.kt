package com.ivarna.akassh.ui.components.aka

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.ArrowDropDown
import androidx.compose.material.icons.sharp.Visibility
import androidx.compose.material.icons.sharp.VisibilityOff
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.AkaTheme
import com.ivarna.akassh.ui.theme.CodeStyle

/** The name above a form control. */
@Composable
fun AkaFieldLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.secondary,
    )
}

/**
 * A text field with its label above it. A [secret] field is masked and provides a button to toggle
 * visibility. Autocorrect is off: form values here are hostnames, keys, commands, or secrets.
 */
@Composable
fun AkaTextField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    hint: String? = null,
    error: String? = null,
    enabled: Boolean = true,
    mono: Boolean = false,
    secret: Boolean = false,
    autoFocus: Boolean = false,
    focusRequester: FocusRequester? = null,
    minLines: Int = 1,
    maxLines: Int = 1,
    keyboardType: KeyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Next,
    onImeAction: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val inks = AkaTheme.inks
    val textStyle = if (mono) CodeStyle else MaterialTheme.typography.bodyLarge
    val focus = focusRequester ?: remember { FocusRequester() }
    var isShown by remember { mutableStateOf(false) }
    if (autoFocus) LaunchedEffect(focus) { focus.requestFocus() }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(AkaSpacing.xs)) {
        AkaFieldLabel(label)
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focus)
                .semantics { contentDescription = label },
            enabled = enabled,
            textStyle = textStyle,
            placeholder = placeholder?.let { { Text(it, style = textStyle) } },
            trailingIcon = if (secret) {
                {
                    IconButton(onClick = { isShown = !isShown }, enabled = enabled) {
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
                disabledContainerColor = inks.chrome,
                errorContainerColor = inks.tile,
                focusedBorderColor = colors.secondary,
                unfocusedBorderColor = inks.controlLine,
                disabledBorderColor = inks.tileEdge,
                cursorColor = colors.secondary,
            ),
        )
    }
}

/** Material's menu is the colour of the ground here, so it gets a dye that stands out from it. */
@Composable
fun AkaMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier.background(AkaTheme.inks.tilePressed),
        content = content,
    )
}

/**
 * A few short exclusive options side by side, each with an optional [code] second line and an
 * optional [title] above the group.
 */
@Composable
fun <T> AkaSegments(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    title: String? = null,
    enabled: Boolean = true,
    code: ((T) -> String)? = null,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AkaSpacing.xs)) {
        if (title != null) {
            AkaFieldLabel(title)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
        ) {
            options.forEach { option ->
                val isSelected = option == selected
                val interaction = remember { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .akaSelection(isSelected, pressed = pressed, shape = MaterialTheme.shapes.small)
                        .selectable(
                            selected = isSelected,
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
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (code != null) {
                        Text(code(option), style = CodeStyle, color = MaterialTheme.colorScheme.secondary)
                    }
                }
            }
        }
    }
}

data class AkaPickerOption<out T>(
    val value: T,
    val title: String,
    val detail: String? = null,
)

/** Shows [value] and opens an [AkaMenu] of [options]: for lists too long for [AkaSegments]. */
@Composable
fun <T> AkaPickerField(
    label: String,
    value: String,
    options: List<AkaPickerOption<T>>,
    onPick: (T) -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    error: String? = null,
    monoDetail: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    var isOpen by remember { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AkaSpacing.xs)) {
        AkaFieldLabel(label)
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
                                        style = if (monoDetail) CodeStyle else MaterialTheme.typography.bodySmall,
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
