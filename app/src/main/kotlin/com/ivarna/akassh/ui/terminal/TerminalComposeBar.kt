@file:OptIn(ExperimentalFoundationApi::class)

package com.ivarna.akassh.ui.terminal

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.sharp.Send
import androidx.compose.material.icons.automirrored.sharp.Undo
import androidx.compose.material.icons.sharp.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ivarna.akassh.R
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.AkaTheme
import com.ivarna.akassh.ui.theme.CodeStyle
import com.ivarna.akassh.ui.theme.TerminalBackground

private val COMPOSE_BAR_GAP = 3.dp
private val COMPOSE_CONTROL_SIZE = 44.dp
private val COMPOSE_ICON_SIZE = 20.dp

/**
 * Local command / prompt editor that sits above the extra-keys bar on [TerminalBackground].
 *
 * Gives full native Android text editing (word/selection handles, swipe typing, voice dictation,
 * multiline prompts, and one-tap clear with one-step undo) before delivering the text to the
 * remote session via bracketed paste. Tap Send to submit with Enter; long-press Send to insert
 * without Enter so the command can be edited or Tab-completed in the shell.
 *
 * [draftKey] tells the draft in [value] from those of other tabs.
 */
@Composable
fun TerminalComposeBar(
    draftKey: Any,
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    canUndoClear: Boolean,
    onClear: () -> Unit,
    onUndoClear: () -> Unit,
    onSend: () -> Unit,
    onInsert: () -> Unit,
    onClose: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val inks = AkaTheme.inks
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.extraSmall
    val focusRequester = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    val canSend = enabled && value.text.isNotEmpty()
    val sendInteraction = remember { MutableInteractionSource() }
    val sendPressed by sendInteraction.collectIsPressedAsState()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(TerminalBackground),
    ) {
        HorizontalDivider(color = inks.tileEdge)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = COMPOSE_BAR_GAP, vertical = AkaSpacing.xs),
            horizontalArrangement = Arrangement.spacedBy(COMPOSE_BAR_GAP),
            verticalAlignment = Alignment.Bottom,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = COMPOSE_CONTROL_SIZE)
                    .clip(shape)
                    .background(inks.tile)
                    .border(
                        width = 1.dp,
                        color = if (focused) colors.secondary else inks.controlLine,
                        shape = shape,
                    ),
                verticalAlignment = Alignment.Bottom,
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = COMPOSE_CONTROL_SIZE)
                        .padding(
                            start = AkaSpacing.md,
                            end = if (value.text.isNotEmpty() || canUndoClear) AkaSpacing.xs else AkaSpacing.md,
                            top = AkaSpacing.sm,
                            bottom = AkaSpacing.sm,
                        ),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    // A new field per draft: the field keeps an undo history of its own.
                    key(draftKey) {
                        BasicTextField(
                            value = value,
                            onValueChange = onValueChange,
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                                .onFocusChanged { focused = it.isFocused }
                                .onPreviewKeyEvent { event ->
                                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    when {
                                        event.key == Key.Escape -> {
                                            onClose()
                                            true
                                        }
                                        event.isCtrlPressed && (event.key == Key.Enter || event.key == Key.NumPadEnter) -> {
                                            if (canSend) onSend()
                                            true
                                        }
                                        else -> false
                                    }
                                },
                            textStyle = CodeStyle.copy(color = inks.onChrome),
                            cursorBrush = SolidColor(colors.secondary),
                            minLines = 1,
                            maxLines = 5,
                            keyboardOptions = KeyboardOptions(
                                autoCorrect = false,
                                keyboardType = KeyboardType.Text,
                                imeAction = ImeAction.Default,
                            ),
                            decorationBox = { innerTextField ->
                                if (value.text.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.terminal_compose_placeholder),
                                        style = CodeStyle,
                                        color = inks.onChromeMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                innerTextField()
                            },
                        )
                    }
                }

                when {
                    value.text.isNotEmpty() -> {
                        Box(
                            modifier = Modifier
                                .size(COMPOSE_CONTROL_SIZE)
                                .clip(shape)
                                .clickable(
                                    role = Role.Button,
                                    onClickLabel = stringResource(R.string.terminal_compose_clear),
                                    onClick = onClear,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Sharp.Close,
                                contentDescription = stringResource(R.string.terminal_compose_clear),
                                tint = inks.onChromeMuted,
                                modifier = Modifier.size(COMPOSE_ICON_SIZE),
                            )
                        }
                    }
                    canUndoClear -> {
                        Box(
                            modifier = Modifier
                                .size(COMPOSE_CONTROL_SIZE)
                                .clip(shape)
                                .clickable(
                                    role = Role.Button,
                                    onClickLabel = stringResource(R.string.terminal_compose_undo),
                                    onClick = onUndoClear,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Sharp.Undo,
                                contentDescription = stringResource(R.string.terminal_compose_undo),
                                tint = colors.secondary,
                                modifier = Modifier.size(COMPOSE_ICON_SIZE),
                            )
                        }
                    }
                }
            }

            val sendFill = when {
                canSend && sendPressed -> inks.primaryPressed
                canSend -> inks.primaryFill
                else -> inks.chrome
            }
            val sendIconTint = if (canSend) inks.onPrimaryFill else inks.onChromeMuted.copy(alpha = 0.6f)
            val sendLabel = stringResource(R.string.terminal_compose_send)
            val insertLabel = stringResource(R.string.terminal_compose_insert)

            Box(
                modifier = Modifier
                    .size(COMPOSE_CONTROL_SIZE)
                    .clip(shape)
                    .background(sendFill)
                    .then(if (canSend) Modifier else Modifier.border(1.dp, inks.tileEdge, shape))
                    .combinedClickable(
                        interactionSource = sendInteraction,
                        indication = LocalIndication.current,
                        enabled = canSend,
                        role = Role.Button,
                        onClickLabel = sendLabel,
                        onLongClickLabel = insertLabel,
                        onLongClick = onInsert,
                        onClick = onSend,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Sharp.Send,
                    contentDescription = sendLabel,
                    tint = sendIconTint,
                    modifier = Modifier.size(COMPOSE_ICON_SIZE),
                )
            }
        }
    }
}
