package com.ivarna.akassh.ui.components.aka

import android.os.Build
import android.view.ViewGroup
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.ivarna.akassh.ui.theme.AkaSpacing

/**
 * The app's standard modal dialog. Sits on `surfaceContainer` (one dye below the tiles and fields
 * inside it) with scrollable content. A [warningIcon] also colors the icon and title with `error`.
 * Set [dismissOnClickOutside] to `false` for dialogs containing form input so an accidental tap
 * beside the dialog does not discard typed input.
 */
@Composable
fun AkaDialog(
    title: String,
    onDismiss: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    warningIcon: ImageVector? = null,
    dismissOnClickOutside: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = confirmButton,
        dismissButton = dismissButton,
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
        textContentColor = colors.onSurfaceVariant,
        tonalElevation = 0.dp,
        properties = DialogProperties(dismissOnClickOutside = dismissOnClickOutside),
    )
}

/**
 * For an action that can't be undone; [AkaButton]'s akane fill means "main action", not "danger".
 */
@Composable
fun AkaDestructiveButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = AkaSpacing.touch),
        enabled = enabled,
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

/** Confirmation dialog for removing or resetting something permanently. */
@Composable
fun AkaConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    dismissLabel: String = "Cancel",
    destructive: Boolean = true,
) {
    AkaDialog(
        title = title,
        onDismiss = onDismiss,
        confirmButton = {
            if (destructive) {
                AkaDestructiveButton(confirmLabel, onClick = onConfirm)
            } else {
                AkaButton(confirmLabel, onClick = onConfirm)
            }
        },
        dismissButton = { AkaButton(dismissLabel, onClick = onDismiss, kind = AkaButtonKind.SECONDARY) },
    ) {
        Text(text)
    }
}

/**
 * A form over the whole screen. The padding given to [content] keeps it clear of the system bars
 * and the keyboard. The back gesture does the same as the button at the top left, [onClose].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AkaFormDialog(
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
        // Fit the full screen so WindowInsets.safeDrawing (status bar, nav bar and IME) reaches
        // Scaffold instead of Android 15+ shrinking the Dialog frame behind Compose 1.6's back.
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            if (window != null) {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                @Suppress("DEPRECATION")
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val attrs = window.attributes
                    if (attrs.fitInsetsTypes != 0) {
                        attrs.fitInsetsTypes = 0
                        window.attributes = attrs
                    }
                }
            }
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
