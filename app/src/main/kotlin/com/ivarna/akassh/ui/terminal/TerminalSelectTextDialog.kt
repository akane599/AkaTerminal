package com.ivarna.akassh.ui.terminal

import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.ContentCopy
import androidx.compose.material.icons.sharp.Share
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.ivarna.akassh.R
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
import com.ivarna.akassh.ui.components.aka.AkaFormDialog
import com.ivarna.akassh.ui.components.aka.AkaSegments
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.AkaTheme
import com.ivarna.akassh.ui.theme.TerminalBackground

/** Frozen snapshot of terminal output opened inside [TerminalSelectTextDialog]. */
data class SelectTextSnapshot(
    val screenText: String,
    val outputText: String,
)

private enum class SelectScope {
    SCREEN,
    OUTPUT,
}

/**
 * Full-screen native Android text selection over a frozen terminal snapshot.
 *
 * Uses a selectable Android [TextView] inside a [ScrollView] so double-tap word selection,
 * magnifier loupe, handle edge-scrolling, and the system Copy/Share/Select All bar all work
 * without fighting small terminal cell handles or popping up the soft keyboard.
 */
@Composable
fun TerminalSelectTextDialog(
    snapshot: SelectTextSnapshot,
    typeface: Typeface,
    onCopy: (text: String, confirmationRes: Int) -> Unit,
    onShare: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val hasDistinctScopes = snapshot.screenText.isNotEmpty() &&
        snapshot.outputText.isNotEmpty() &&
        snapshot.screenText != snapshot.outputText
    var scope by remember(snapshot) {
        mutableStateOf(if (snapshot.screenText.isNotEmpty()) SelectScope.SCREEN else SelectScope.OUTPUT)
    }
    val activeText = when (scope) {
        SelectScope.SCREEN -> snapshot.screenText.ifEmpty { snapshot.outputText }
        SelectScope.OUTPUT -> snapshot.outputText.ifEmpty { snapshot.screenText }
    }

    var textViewRef by remember { mutableStateOf<SelectableTerminalTextView?>(null) }
    var hasSelection by remember { mutableStateOf(false) }

    val inks = AkaTheme.inks
    val colors = MaterialTheme.colorScheme
    val textColorArgb = inks.onChrome.toArgb()
    val highlightColorArgb = inks.controlLine.copy(alpha = 0.45f).toArgb()

    val copyLabel = when {
        hasSelection -> stringResource(R.string.terminal_select_copy_selection)
        scope == SelectScope.SCREEN && hasDistinctScopes -> stringResource(R.string.terminal_select_copy_screen)
        else -> stringResource(R.string.terminal_select_copy_all)
    }

    val screenScopeLabel = stringResource(R.string.terminal_select_scope_screen)
    val outputScopeLabel = stringResource(R.string.terminal_select_scope_output)

    AkaFormDialog(
        title = stringResource(R.string.terminal_select_text),
        onClose = onDismiss,
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.background)
                    .navigationBarsPadding(),
            ) {
                HorizontalDivider(color = inks.tileEdge)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AkaSpacing.lg, vertical = AkaSpacing.md),
                    horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
                ) {
                    AkaButton(
                        text = stringResource(R.string.terminal_select_share),
                        icon = Icons.Sharp.Share,
                        kind = AkaButtonKind.SECONDARY,
                        enabled = activeText.isNotEmpty(),
                        onClick = {
                            val chosen = textViewRef?.selectedSubstringOrNull() ?: activeText
                            onShare(chosen)
                        },
                        modifier = Modifier.weight(1f),
                    )
                    AkaButton(
                        text = copyLabel,
                        icon = Icons.Sharp.ContentCopy,
                        kind = AkaButtonKind.PRIMARY,
                        enabled = activeText.isNotEmpty(),
                        onClick = {
                            val selected = textViewRef?.selectedSubstringOrNull()
                            if (selected != null) {
                                onCopy(selected, R.string.terminal_copied)
                            } else {
                                val confirmation = if (scope == SelectScope.SCREEN && hasDistinctScopes) {
                                    R.string.terminal_screen_copied
                                } else {
                                    R.string.terminal_output_copied
                                }
                                onCopy(activeText, confirmation)
                            }
                            onDismiss()
                        },
                        modifier = Modifier.weight(1.4f),
                    )
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = AkaSpacing.lg, vertical = AkaSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(AkaSpacing.sm),
        ) {
            if (hasDistinctScopes) {
                AkaSegments(
                    options = listOf(SelectScope.SCREEN, SelectScope.OUTPUT),
                    selected = scope,
                    onSelect = {
                        scope = it
                        hasSelection = false
                    },
                    label = {
                        when (it) {
                            SelectScope.SCREEN -> screenScopeLabel
                            SelectScope.OUTPUT -> outputScopeLabel
                        }
                    },
                )
            }

            Text(
                text = stringResource(R.string.terminal_select_hint),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )

            val boxShape = MaterialTheme.shapes.medium
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(boxShape)
                    .background(TerminalBackground)
                    .border(1.dp, inks.tileEdge, boxShape),
            ) {
                AndroidView(
                    factory = { ctx ->
                        val density = ctx.resources.displayMetrics.density
                        val pad = (16f * density).toInt()
                        val textView = SelectableTerminalTextView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            )
                            setPadding(pad, pad, pad, pad)
                            setTextColor(textColorArgb)
                            setHighlightColor(highlightColorArgb)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                            setLineSpacing(4f * density, 1.15f)
                            setTypeface(typeface)
                            setTextIsSelectable(true)
                            isVerticalScrollBarEnabled = false
                            onSelectionChange = { active -> hasSelection = active }
                        }
                        textViewRef = textView
                        ScrollView(ctx).apply {
                            isFillViewport = true
                            isVerticalScrollBarEnabled = true
                            addView(textView)
                        }
                    },
                    update = { scrollView ->
                        val textView = scrollView.getChildAt(0) as? SelectableTerminalTextView ?: return@AndroidView
                        textViewRef = textView
                        textView.setTypeface(typeface)
                        if (textView.text?.toString() != activeText) {
                            textView.text = activeText
                            hasSelection = false
                            if (scope == SelectScope.OUTPUT) {
                                scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
                            } else {
                                scrollView.scrollTo(0, 0)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

private class SelectableTerminalTextView(context: Context) : TextView(context) {
    var onSelectionChange: ((Boolean) -> Unit)? = null

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        onSelectionChange?.invoke(selStart >= 0 && selEnd >= 0 && selStart != selEnd)
    }

    fun selectedSubstringOrNull(): String? {
        val content = text ?: return null
        val start = selectionStart
        val end = selectionEnd
        if (start < 0 || end < 0 || start == end) return null
        val from = minOf(start, end).coerceIn(0, content.length)
        val to = maxOf(start, end).coerceIn(0, content.length)
        return content.subSequence(from, to).toString().takeIf { it.isNotEmpty() }
    }
}
