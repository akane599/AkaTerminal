package com.ivarna.akassh.ui.screens

import android.content.Context
import android.graphics.Typeface
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.sharp.Add
import androidx.compose.material.icons.sharp.Close
import androidx.compose.material.icons.sharp.Coffee
import androidx.compose.material.icons.sharp.Dns
import androidx.compose.material.icons.sharp.Folder
import androidx.compose.material.icons.sharp.Keyboard
import androidx.compose.material.icons.sharp.KeyboardArrowDown
import androidx.compose.material.icons.sharp.Link
import androidx.compose.material.icons.sharp.Refresh
import androidx.compose.material.icons.sharp.Settings
import androidx.compose.material.icons.sharp.SwapHoriz
import androidx.compose.material.icons.sharp.Sync
import androidx.compose.material.icons.sharp.VpnKey
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.ivarna.akassh.R
import com.ivarna.akassh.core.terminal.ManagedSession
import com.ivarna.akassh.core.terminal.SessionConnectionState
import com.ivarna.akassh.core.terminal.SessionRegistry
import com.ivarna.akassh.core.terminal.TerminalFont
import com.ivarna.akassh.core.utils.TerminalPreferences
import com.ivarna.akassh.core.vault.ConnectionProtocol
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.ui.components.AkaSwitch
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
import com.ivarna.akassh.ui.components.aka.AkaDialog
import com.ivarna.akassh.ui.components.aka.AkaMenu
import com.ivarna.akassh.ui.components.aka.AkaWordmark
import com.ivarna.akassh.ui.components.aka.MarkState
import com.ivarna.akassh.ui.components.aka.StatusMark
import com.ivarna.akassh.ui.components.aka.TileGap
import com.ivarna.akassh.ui.components.aka.akaSelection
import com.ivarna.akassh.ui.components.aka.akaTile
import com.ivarna.akassh.ui.terminal.SelectTextSnapshot
import com.ivarna.akassh.ui.terminal.TerminalClipboard
import com.ivarna.akassh.ui.terminal.TerminalComposeBar
import com.ivarna.akassh.ui.terminal.TerminalExtraKeys
import com.ivarna.akassh.ui.terminal.TerminalLinks
import com.ivarna.akassh.ui.terminal.TerminalModifierState
import com.ivarna.akassh.ui.terminal.TerminalSelectTextDialog
import com.ivarna.akassh.ui.terminal.hideIme
import com.ivarna.akassh.ui.terminal.keepTerminalGestures
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.AkaTheme
import com.ivarna.akassh.ui.theme.CodeStyle
import com.ivarna.akassh.ui.theme.TerminalBackground
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/** Drawer sheet width cap, so the scrim stays visible (and tappable) on a phone. */
private val DRAWER_MAX_WIDTH = 300.dp
private val DRAWER_ROW_HEIGHT = 52.dp
private val DRAWER_ICON_SIZE = 24.dp
private val DRAWER_LIST_FADE = 28.dp

/** Below this the actions would leave no room for the session list, so the whole drawer scrolls. */
private val DRAWER_SPLIT_MIN_HEIGHT = 520.dp

/** The wordmark is a logo: it grows with font scale only this far, so it never clips in the sheet. */
private const val WORDMARK_MAX_FONT_SCALE = 1.15f

private val BANNER_HEIGHT = 40.dp
private val BANNER_BUTTON_HEIGHT = 30.dp
private val SMALL_ICON_SIZE = 18.dp

/** Left-edge swipe zone over the terminal: Termux's edge width, inside Android's 200dp-per-edge exclusion cap. */
private val EDGE_ZONE_WIDTH = 20.dp
private val EDGE_ZONE_HEIGHT = 192.dp

/** Lower-middle of the terminal area (centre at 75% of its height), above the extra keys. */
private val EDGE_ZONE_ALIGNMENT = BiasAlignment(horizontalBias = -1f, verticalBias = 0.5f)

/** A drag inward this long in the edge zone opens the drawer if the drawer's own drag missed it. */
private val EDGE_OPEN_DISTANCE = 48.dp

/**
 * The open sessions, one at a time, with the whole screen for the terminal: no top bar, only a slim
 * [SessionBanner] while a connection needs a word. Sessions, toggles and the way to the other screens
 * are in a Termux-style drawer, opened by a swipe towards it ([keepTerminalGestures],
 * [DrawerEdgeZone]) or by ☰ in the extra keys.
 *
 * Tapping a web link asks before opening it; other taps raise the keyboard. Pasting: the Paste key, Ctrl+Shift+V or
 * the clipboard menu (long-press on Paste, or "More…" on a selection).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TerminalScreen(
    sessionRegistry: SessionRegistry,
    wakeLockHeld: Boolean,
    onToggleWakeLock: () -> Unit,
    onOpenHosts: () -> Unit,
    onOpenSftp: (HostProfile) -> Unit,
    onOpenTunnels: () -> Unit,
    onOpenKeys: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val sessions by sessionRegistry.sessions.collectAsState()
    val activeIndex by sessionRegistry.activeIndex.collectAsState()
    // Null for a moment when the two flows change one after the other; only an empty list means "none".
    val active = sessions.getOrNull(activeIndex)

    // Shared between the TerminalViewClient, which reads it, and the extra keys, which set it.
    val modState = remember { TerminalModifierState() }
    var fontSize by remember { mutableIntStateOf(TerminalPreferences.getFontSize(context)) }
    var showExtraKeys by remember { mutableStateOf(TerminalPreferences.isExtraKeysEnabled(context)) }
    var accelerateKeys by remember { mutableStateOf(TerminalPreferences.isKeyRepeatAccelerated(context)) }
    var terminalViewRef by remember { mutableStateOf<TerminalView?>(null) }
    val style = remember { AppliedTerminalStyle() }
    val fontGeneration by TerminalFont.generation.collectAsState()
    var terminalTypeface by remember { mutableStateOf(TerminalFont.cached() ?: Typeface.MONOSPACE) }
    LaunchedEffect(fontGeneration) {
        val cached = TerminalFont.cached()
        if (cached != null) {
            terminalTypeface = cached
        } else {
            val appCtx = context.applicationContext
            terminalTypeface = withContext(Dispatchers.IO) { TerminalFont.load(appCtx) }
        }
    }
    // Links listed by the clipboard menu's "Open a link…"; null = dialog closed.
    var linkChoices by remember { mutableStateOf<List<String>?>(null) }
    var linksJob by remember { mutableStateOf<Job?>(null) }
    // Single link tapped in the terminal awaiting user confirmation; null = dialog closed.
    var pendingLink by remember { mutableStateOf<String?>(null) }
    // Frozen output snapshot for the full-screen native Select Text dialog; null = dialog closed.
    var selectTextSnapshot by remember { mutableStateOf<SelectTextSnapshot?>(null) }
    // Toggleable local command / prompt editor above the extra keys, with per-session drafts.
    val composeOpen by sessionRegistry.isComposeBarOpen.collectAsState()
    // True when the user has scrolled up into local scrollback (topRow <= -3).
    var scrolledUp by remember { mutableStateOf(false) }

    LaunchedEffect(showExtraKeys) {
        if (!showExtraKeys) sessionRegistry.setComposeBarOpen(false)
    }
    LaunchedEffect(composeOpen) {
        terminalViewRef?.let { refreshTerminalSize(it) }
    }

    // Settings may have changed while the screen was away.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                fontSize = TerminalPreferences.getFontSize(context)
                showExtraKeys = TerminalPreferences.isExtraKeysEnabled(context)
                accelerateKeys = TerminalPreferences.isKeyRepeatAccelerated(context)
                terminalViewRef?.let { style.apply(it, fontSize, terminalTypeface) }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Not saveable: a screen that is restored or returned to starts with the drawer closed.
    val drawerState = remember { DrawerState(DrawerValue.Closed) }
    val scope = rememberCoroutineScope()
    fun openDrawer() {
        scope.launch { drawerState.open() }
    }
    fun closeDrawer() {
        scope.launch { drawerState.close() }
    }
    val drawerOpening = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open
    // The keyboard would cover half the drawer: hide it as soon as the drawer heads open.
    LaunchedEffect(drawerOpening) {
        if (drawerOpening) {
            focusManager.clearFocus()
            terminalViewRef?.let { hideIme(it) }
        }
    }
    BackHandler(enabled = drawerOpening) { closeDrawer() }
    // The view ends a selection on KEYCODE_BACK, which Android 16 no longer sends to an app that targets it.
    var selecting by remember { mutableStateOf(false) }
    BackHandler(enabled = selecting) { terminalViewRef?.stopTextSelectionMode() }

    /** Drops the keyboard and the drawer, then goes to another screen. */
    fun leave(go: () -> Unit) {
        terminalViewRef?.let { hideIme(it) }
        scope.launch { drawerState.snapTo(DrawerValue.Closed) }
        go()
    }

    fun showLinks(view: TerminalView?) {
        val snapshot = TerminalClipboard.visibleTranscript(view)
        if (snapshot.isNullOrEmpty()) {
            Toast.makeText(context, R.string.terminal_links_empty, Toast.LENGTH_SHORT).show()
            return
        }
        linksJob?.cancel()
        linksJob = scope.launch {
            val links = withContext(Dispatchers.Default) {
                TerminalClipboard.linksFromTranscript(snapshot)
            }
            if (links.isEmpty()) {
                Toast.makeText(context, R.string.terminal_links_empty, Toast.LENGTH_SHORT).show()
            } else {
                linkChoices = links
            }
        }
    }

    // By id: the list may have changed between drawing a row and tapping it.
    fun withIndexOf(id: String, action: (Int) -> Unit) {
        val index = sessionRegistry.sessions.value.indexOfFirst { it.id == id }
        if (index >= 0) action(index)
    }
    fun close(id: String) = withIndexOf(id) { sessionRegistry.closeSession(context, it) }
    fun reconnect(id: String) = sessionRegistry.reconnectSession(context, id)

    fun openSelectText(view: TerminalView?) {
        focusManager.clearFocus()
        view?.stopTextSelectionMode()
        view?.let { hideIme(it) }
        val screen = TerminalClipboard.visibleScreen(view).orEmpty()
        val output = TerminalClipboard.selectableOutput(view).orEmpty()
        if (screen.isEmpty() && output.isEmpty()) {
            Toast.makeText(context, R.string.terminal_select_empty, Toast.LENGTH_SHORT).show()
            return
        }
        selectTextSnapshot = SelectTextSnapshot(screenText = screen, outputText = output)
    }

    fun refreshScreen(view: TerminalView?) {
        view ?: return
        view.updateSize()
        view.currentSession?.forceRefresh()
        view.onScreenUpdated()
    }

    ModalNavigationDrawer(
        modifier = modifier,
        drawerState = drawerState,
        drawerContent = {
            TerminalDrawerSheet(
                sessions = sessions,
                activeIndex = activeIndex,
                extraKeysVisible = showExtraKeys,
                wakeLockHeld = wakeLockHeld,
                onSelect = { id ->
                    withIndexOf(id) { sessionRegistry.switchSession(it) }
                    closeDrawer()
                },
                onReconnect = { id ->
                    reconnect(id)
                    closeDrawer()
                },
                onRefresh = { id ->
                    withIndexOf(id) { idx ->
                        val target = sessionRegistry.sessions.value.getOrNull(idx)
                        target?.session?.forceRefresh()
                        if (idx == activeIndex) terminalViewRef?.onScreenUpdated()
                    }
                    closeDrawer()
                },
                onClose = { close(it) },
                onCloseOthers = { id -> withIndexOf(id) { sessionRegistry.closeOtherSessions(context, it) } },
                onNewConnection = { leave(onOpenHosts) },
                onOpenSftp = { host -> leave { onOpenSftp(host) } },
                onToggleExtraKeys = {
                    showExtraKeys = !showExtraKeys
                    TerminalPreferences.setExtraKeysEnabled(context, showExtraKeys)
                    terminalViewRef?.let { refreshTerminalSize(it) }
                },
                onToggleWakeLock = onToggleWakeLock,
                onOpenHosts = { leave(onOpenHosts) },
                onOpenTunnels = { leave(onOpenTunnels) },
                onOpenKeys = { leave(onOpenKeys) },
                onOpenSettings = { leave(onOpenSettings) },
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                // Black under the status bar too, the colour TerminalView paints.
                .background(if (sessions.isEmpty()) MaterialTheme.colorScheme.background else TerminalBackground)
                .windowInsetsPadding(WindowInsets.statusBars)
                // In landscape the navigation bar and the cutout are at the sides.
                .windowInsetsPadding(
                    WindowInsets.navigationBars
                        .union(WindowInsets.displayCutout)
                        .only(WindowInsetsSides.Horizontal),
                )
                // The keyboard resizes the terminal once per show/hide, not on every animation
                // frame: a burst of sizes makes tmux panes and full-screen programs re-anchor until
                // they no longer fill the screen. The larger of the animation's start and end
                // heights: showing, the grid shrinks first and the keyboard slides into the gap;
                // hiding, it slides away first and the grid grows when it's gone.
                .windowInsetsPadding(
                    WindowInsets.imeAnimationSource
                        .union(WindowInsets.imeAnimationTarget)
                        .union(WindowInsets.navigationBars)
                        .only(WindowInsetsSides.Bottom),
                ),
        ) {
            if (sessions.isEmpty()) {
                TerminalEmptyState(onOpenHosts = onOpenHosts, modifier = Modifier.weight(1f))
            } else {
                // A dead session gets its banner above the terminal, where it hides no output. Over a
                // live one it lies on top: taking rows would resize the remote terminal each time a
                // connection comes up or a Mosh server goes silent for a moment.
                if (active != null && active.isDisconnected) {
                    SessionBanner(
                        session = active,
                        onReconnect = { reconnect(active.id) },
                        onClose = { close(active.id) },
                    )
                }
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    val activeTerminal = active?.session
                    AndroidView(
                        factory = { ctx ->
                            TerminalView(ctx, null).apply {
                                style.apply(this, fontSize, terminalTypeface)
                                setTerminalViewClient(
                                    AkaTerminalViewClient(
                                        view = this,
                                        modState = modState,
                                        fontSize = { fontSize },
                                        onFontSize = { size ->
                                            fontSize = size
                                            TerminalPreferences.setFontSize(ctx, size)
                                            style.apply(this, size, terminalTypeface)
                                        },
                                        onLinkTap = { url -> pendingLink = url },
                                        onCopyModeChanged = { selecting = it },
                                    ),
                                )
                                setOnTopRowChangedListener { topRow ->
                                    scrolledUp = topRow <= -3
                                }
                                TerminalClipboard.installContextMenu(
                                    view = this,
                                    onShowLinks = { showLinks(this) },
                                    onSelectText = { openSelectText(this) },
                                    onRefresh = { refreshScreen(this) },
                                )
                                terminalViewRef = this
                            }
                        },
                        update = { view ->
                            style.apply(view, fontSize, terminalTypeface)
                            // Only for a session the view doesn't show yet: attaching takes the focus.
                            if (activeTerminal != null && view.currentSession !== activeTerminal) {
                                sessionRegistry.attachView(view)
                                refreshTerminalSize(view)
                            }
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .keepTerminalGestures(rtl) { terminalViewRef },
                    )
                    DrawerEdgeZone(
                        drawerState = drawerState,
                        rtl = rtl,
                        onOpen = { openDrawer() },
                        onDown = { terminalViewRef?.stopFling() == true },
                        onTap = { terminalViewRef?.let { showTerminalIme(it) } },
                        modifier = Modifier.align(EDGE_ZONE_ALIGNMENT),
                    )
                    if (active != null && !active.isDisconnected && active.wantsBanner) {
                        SessionBanner(
                            session = active,
                            onReconnect = { reconnect(active.id) },
                            onClose = { close(active.id) },
                            modifier = Modifier.align(Alignment.TopCenter),
                        )
                    }
                    if (scrolledUp) {
                        JumpToBottomButton(
                            onClick = { terminalViewRef?.scrollToBottom() },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(AkaSpacing.md),
                        )
                    }
                }
                DisposableEffect(sessionRegistry) {
                    onDispose {
                        terminalViewRef?.let { hideIme(it) }
                        sessionRegistry.detachView()
                        terminalViewRef = null
                    }
                }
                if (composeOpen && active != null) {
                    // The text field needs its text at once, so it is mirrored in Compose state here.
                    val stored = active.composeDraft
                    var draft by remember(stored) { mutableStateOf(draftToContinue(stored.text)) }
                    var undoDraft by remember(stored) { mutableStateOf(stored.undo) }
                    fun setDraft(value: TextFieldValue, undo: String?) {
                        stored.text = value.text
                        stored.undo = undo
                        draft = value
                        undoDraft = undo
                    }
                    fun send(pressEnter: Boolean) {
                        if (sessionRegistry.sendComposedInput(active.id, draft.text, pressEnter)) {
                            terminalViewRef?.scrollToBottom()
                            // To be had back: a connection that is about to break loses what it accepted.
                            setDraft(TextFieldValue(), undo = draft.text)
                        }
                    }
                    TerminalComposeBar(
                        draftKey = stored,
                        value = draft,
                        onValueChange = { setDraft(it, undo = if (it.text.isEmpty()) undoDraft else null) },
                        canUndoClear = undoDraft != null,
                        onClear = { if (draft.text.isNotEmpty()) setDraft(TextFieldValue(), undo = draft.text) },
                        onUndoClear = { undoDraft?.let { setDraft(draftToContinue(it), undo = null) } },
                        onSend = { send(pressEnter = true) },
                        onInsert = { send(pressEnter = false) },
                        onClose = {
                            sessionRegistry.setComposeBarOpen(false)
                            terminalViewRef?.requestFocus()
                        },
                        enabled = !active.isDisconnected &&
                            active.connectionState != SessionConnectionState.CONNECTING,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (showExtraKeys) {
                    TerminalExtraKeys(
                        modState = modState,
                        terminalView = { terminalViewRef },
                        accelerateRepeat = accelerateKeys,
                        onOpenDrawer = { openDrawer() },
                        onPaste = { TerminalClipboard.pasteWithFeedback(terminalViewRef, context) },
                        onPasteLongPress = { terminalViewRef?.showContextMenu() },
                        onSelectText = { openSelectText(terminalViewRef) },
                        onSelectTextLongPress = { TerminalClipboard.copyVisibleScreen(terminalViewRef, context) },
                        composeOpen = composeOpen,
                        onToggleCompose = {
                            val open = !composeOpen
                            sessionRegistry.setComposeBarOpen(open)
                            if (!open) terminalViewRef?.requestFocus()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    linkChoices?.let { links ->
        TerminalLinksDialog(
            links = links,
            onOpen = { url ->
                linkChoices = null
                pendingLink = url
            },
            onCopy = { url ->
                linkChoices = null
                TerminalClipboard.copy(context, url, R.string.terminal_link_copied)
            },
            onDismiss = { linkChoices = null },
        )
    }

    pendingLink?.let { url ->
        ConfirmOpenLinkDialog(
            url = url,
            onOpen = {
                pendingLink = null
                TerminalClipboard.openLink(context, url)
            },
            onCopy = {
                pendingLink = null
                TerminalClipboard.copy(context, url, R.string.terminal_link_copied)
            },
            onDismiss = { pendingLink = null },
        )
    }

    selectTextSnapshot?.let { snapshot ->
        TerminalSelectTextDialog(
            snapshot = snapshot,
            typeface = terminalTypeface,
            onCopy = { text, confirmationRes ->
                TerminalClipboard.copy(context, TerminalClipboard.tailForShare(text), confirmationRes)
            },
            onShare = { text ->
                TerminalClipboard.share(context, text)
            },
            onDismiss = { selectTextSnapshot = null },
        )
    }
}

/** [text] with the cursor at its end, where typing goes on. */
private fun draftToContinue(text: String) = TextFieldValue(text, TextRange(text.length))

/** What the view draws with. Both setters lay out the grid again, so they only run on a change. */
private class AppliedTerminalStyle {
    private var view: TerminalView? = null
    private var textSize = 0
    private var typeface: Typeface? = null

    /** [size] is in dp. */
    fun apply(target: TerminalView, size: Int, font: Typeface) {
        val isNew = view !== target
        view = target
        // First, as it creates the renderer that the typeface is set on.
        if (isNew || size != textSize) {
            textSize = size
            target.setTextSize((size * target.resources.displayMetrics.density).roundToInt())
        }
        if (isNew || font !== typeface) {
            typeface = font
            target.setTypeface(font)
        }
    }
}

/** At least one step: a small size times a small pinch would round back to where it was. */
internal fun pinchedFontSize(size: Int, scale: Float): Int {
    val scaled = (size * scale).roundToInt()
    return (if (scale > 1f) maxOf(scaled, size + 1) else minOf(scaled, size - 1))
        .coerceIn(TerminalPreferences.FONT_MIN, TerminalPreferences.FONT_MAX)
}

/** Taps, pinch zoom, the paste shortcut and the latched modifiers of the extra keys. */
private class AkaTerminalViewClient(
    private val view: TerminalView,
    private val modState: TerminalModifierState,
    private val fontSize: () -> Int,
    private val onFontSize: (Int) -> Unit,
    private val onLinkTap: (String) -> Unit,
    private val onCopyModeChanged: (Boolean) -> Unit,
) : TerminalViewClient {

    override fun onScale(scale: Float): Float {
        if (scale in 0.9f..1.1f) return scale
        onFontSize(pinchedFontSize(fontSize(), scale))
        return 1.0f
    }

    // Also in programs that track the mouse: TerminalView has already sent them the click, and a tap
    // on a link prompts before leaving the app so hidden or untrusted URLs never open silently.
    override fun onSingleTapUp(e: MotionEvent) {
        val url = TerminalClipboard.linkAt(view, e)
        if (url != null) onLinkTap(url) else showTerminalIme(view)
    }

    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean {
        if (!TerminalClipboard.isPasteShortcut(keyCode, e.isCtrlPressed, e.isShiftPressed)) return false
        TerminalClipboard.pasteWithFeedback(view, view.context)
        return true
    }

    override fun readControlKey(): Boolean = modState.readCtrl()
    override fun readAltKey(): Boolean = modState.readAlt()
    override fun readShiftKey(): Boolean = modState.readShift()
    override fun readFnKey(): Boolean = modState.readFn()

    override fun shouldBackButtonBeMappedToEscape(): Boolean = false
    override fun shouldEnforceCharBasedInput(): Boolean = false
    override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
    override fun isTerminalViewSelected(): Boolean = true
    override fun copyModeChanged(copyMode: Boolean) = onCopyModeChanged(copyMode)
    override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
    override fun onLongPress(event: MotionEvent): Boolean = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false
    override fun onEmulatorSet() = Unit

    override fun logError(tag: String?, message: String?) = Unit
    override fun logWarn(tag: String?, message: String?) = Unit
    override fun logInfo(tag: String?, message: String?) = Unit
    override fun logDebug(tag: String?, message: String?) = Unit
    override fun logVerbose(tag: String?, message: String?) = Unit
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) = Unit
    override fun logStackTrace(tag: String?, e: Exception?) = Unit
}

/** Focus and keyboard (SHOW_FORCED for the phones that ignore the implicit request). */
@Suppress("DEPRECATION")
private fun showTerminalIme(view: TerminalView) {
    view.requestFocus()
    val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
    if (!imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)) {
        imm.showSoftInput(view, InputMethodManager.SHOW_FORCED)
    }
}

/** Fits the grid to the view after the next layout; the session passes a new size on to the server. */
private fun refreshTerminalSize(view: TerminalView) {
    view.post {
        if (view.width <= 0 || view.height <= 0 || view.currentSession == null) return@post
        view.updateSize()
        view.onScreenUpdated()
    }
}

private val ManagedSession.wantsBanner: Boolean
    get() = needsAttention ||
        connectionState == SessionConnectionState.DISCONNECTED ||
        connectionState == SessionConnectionState.CONNECTING

private val ManagedSession.mark: MarkState
    get() = when {
        connectionState == SessionConnectionState.DISCONNECTED -> if (cleanExit) MarkState.IDLE else MarkState.FAILED
        connectionState == SessionConnectionState.CONNECTING -> MarkState.WORKING
        connectionState == SessionConnectionState.SYNCING || needsAttention -> MarkState.HELD
        else -> MarkState.RUNNING
    }

/** The state of a connection that isn't simply up, in one slim bar with what can be done about it. */
@Composable
private fun SessionBanner(
    session: ManagedSession,
    onReconnect: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val inks = AkaTheme.inks
    val state = session.connectionState
    val text = when (state) {
        SessionConnectionState.CONNECTING -> "Connecting to ${session.title}…"
        SessionConnectionState.DISCONNECTED -> session.statusNote ?: "Disconnected"
        else -> session.statusNote ?: "Syncing…"
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer)
            // Taps on the bar must not reach the terminal under it.
            .pointerInput(Unit) { detectTapGestures { } },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = BANNER_HEIGHT)
                .padding(start = AkaSpacing.lg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusMark(session.mark)
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = AkaSpacing.sm, vertical = AkaSpacing.xs)
                    // Not while Mosh is silent: its note counts the seconds, each of which would be read out.
                    .then(
                        if (state == SessionConnectionState.CONNECTING || state == SessionConnectionState.DISCONNECTED) {
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        } else {
                            Modifier
                        },
                    ),
            )
            when (state) {
                SessionConnectionState.CONNECTING -> BannerButton("Cancel", primary = false, onClick = onClose)
                SessionConnectionState.DISCONNECTED -> {
                    BannerButton("Reconnect", primary = true, onClick = onReconnect)
                    Box(
                        modifier = Modifier
                            .size(width = AkaSpacing.touch, height = BANNER_HEIGHT)
                            .clickable(role = Role.Button, onClick = onClose),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Sharp.Close,
                            contentDescription = stringResource(R.string.terminal_tab_close_named, session.title),
                            tint = inks.onChromeMuted,
                            modifier = Modifier.size(SMALL_ICON_SIZE),
                        )
                    }
                }
                else -> Unit
            }
        }
        HorizontalDivider(color = inks.tileEdge)
    }
}

/** A button low enough for the banner; the whole height of the bar takes the tap. */
@Composable
private fun BannerButton(text: String, primary: Boolean, onClick: () -> Unit) {
    val inks = AkaTheme.inks
    val shape = MaterialTheme.shapes.extraSmall
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier = Modifier
            .heightIn(min = BANNER_HEIGHT)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = AkaSpacing.xs),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .heightIn(min = BANNER_BUTTON_HEIGHT)
                .then(
                    if (primary) {
                        Modifier
                            .clip(shape)
                            .background(if (pressed) inks.primaryPressed else inks.primaryFill)
                    } else {
                        Modifier.akaTile(shape, pressed = pressed, control = true)
                    },
                )
                .padding(horizontal = AkaSpacing.md, vertical = AkaSpacing.xs),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = if (primary) inks.onPrimaryFill else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
        }
    }
}

/**
 * Thin strip on the terminal's start edge where an edge swipe opens the drawer instead of going
 * Back: [systemGestureExclusion] keeps the system Back gesture out of this bounded band. Elsewhere
 * on the terminal the drawer's own drag (on its container, an ancestor) takes swipes towards it
 * ([keepTerminalGestures]). This strip is hit before the terminal and consumes nothing, so its
 * touches reach that drag too, which follows the finger. If an inward swipe still leaves the
 * drawer unmoved, it opens the drawer itself; a plain tap is forwarded via [onTap] so the strip
 * doesn't leave a dead column. [onDown] returns true if the touch stopped a fling: then it is no tap.
 */
@Composable
private fun DrawerEdgeZone(
    drawerState: DrawerState,
    rtl: Boolean,
    onOpen: () -> Unit,
    onDown: () -> Boolean,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentOnOpen by rememberUpdatedState(onOpen)
    val currentOnDown by rememberUpdatedState(onDown)
    val currentOnTap by rememberUpdatedState(onTap)
    Box(
        modifier = modifier
            .width(EDGE_ZONE_WIDTH)
            .height(EDGE_ZONE_HEIGHT)
            // From the edge of the window, where the Back gesture starts: beside a cutout or a
            // navigation bar the terminal begins further in.
            .systemGestureExclusion { zone ->
                val x = zone.positionInRoot().x
                Rect(
                    left = if (rtl) 0f else -x,
                    top = 0f,
                    right = if (rtl) zone.findRootCoordinates().size.width - x else zone.size.width.toFloat(),
                    bottom = zone.size.height.toFloat(),
                )
            }
            .pointerInput(drawerState, rtl) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val stoppedFling = currentOnDown()
                    val startOffset = drawerState.currentOffset
                    var last = down
                    var moved = false
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        last = change
                        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                            moved = true
                        }
                        if (!change.pressed) break
                    }
                    val drawerUntouched = startOffset.isNaN() || abs(drawerState.currentOffset - startOffset) < 1f
                    when {
                        !moved && !stoppedFling && last.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis ->
                            currentOnTap()
                        moved && drawerUntouched && drawerState.isClosed &&
                            shouldOpenDrawerFromEdgeSwipe(
                                downX = down.position.x,
                                lastX = last.position.x,
                                thresholdPx = EDGE_OPEN_DISTANCE.toPx(),
                                rtl = rtl,
                            ) -> currentOnOpen()
                    }
                }
            },
    )
}

/** True when a fallback edge drag moved far enough inward toward opening the drawer. */
internal fun shouldOpenDrawerFromEdgeSwipe(
    downX: Float,
    lastX: Float,
    thresholdPx: Float,
    rtl: Boolean,
): Boolean {
    val towardsOpen = if (rtl) downX - lastX else lastX - downX
    return towardsOpen > thresholdPx
}

/**
 * The session drawer: the sessions on top, actions and the app's other screens below, within thumb
 * reach. Sessions are passed to the callbacks by id.
 */
@Composable
internal fun TerminalDrawerSheet(
    sessions: List<ManagedSession>,
    activeIndex: Int,
    extraKeysVisible: Boolean,
    wakeLockHeld: Boolean,
    onSelect: (String) -> Unit,
    onReconnect: (String) -> Unit,
    onClose: (String) -> Unit,
    onCloseOthers: (String) -> Unit,
    onNewConnection: () -> Unit,
    onOpenSftp: (HostProfile) -> Unit,
    onToggleExtraKeys: () -> Unit,
    onToggleWakeLock: () -> Unit,
    onOpenHosts: () -> Unit,
    onOpenTunnels: () -> Unit,
    onOpenKeys: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onRefresh: (String) -> Unit = {},
) {
    val inks = AkaTheme.inks

    val sessionList = @Composable {
        if (sessions.isEmpty()) {
            Text(
                text = stringResource(R.string.terminal_drawer_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = inks.onChromeMuted,
                modifier = Modifier.padding(horizontal = AkaSpacing.lg, vertical = AkaSpacing.sm),
            )
        }
        sessions.forEachIndexed { i, session ->
            DrawerSessionRow(
                session = session,
                selected = i == activeIndex,
                canCloseOthers = sessions.size > 1,
                onSelect = { onSelect(session.id) },
                onRefresh = { onRefresh(session.id) },
                onReconnect = { onReconnect(session.id) },
                onOpenSftp = { onOpenSftp(session.hostProfile) },
                onClose = { onClose(session.id) },
                onCloseOthers = { onCloseOthers(session.id) },
            )
        }
    }

    val actions = @Composable {
        AkaButton(
            text = "New connection",
            onClick = onNewConnection,
            icon = Icons.Sharp.Add,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = AkaSpacing.xs),
        )
        sessions.getOrNull(activeIndex)?.let { active ->
            DrawerActionRow(
                icon = Icons.Sharp.Folder,
                label = "Open SFTP",
                supporting = active.title,
                modifier = Modifier.clickable(role = Role.Button) { onOpenSftp(active.hostProfile) },
            )
        }
        DrawerActionRow(
            icon = Icons.Sharp.Keyboard,
            label = stringResource(R.string.terminal_extra_keys),
            modifier = Modifier.toggleable(
                value = extraKeysVisible,
                role = Role.Switch,
                onValueChange = { onToggleExtraKeys() },
            ),
        ) {
            AkaSwitch(
                checked = extraKeysVisible,
                onCheckedChange = null,
                modifier = Modifier.padding(end = AkaSpacing.md),
            )
        }
        // The service drops the lock with the last connection, so there is nothing to hold without one.
        val canHold = wakeLockHeld || sessions.any { !it.isDisconnected }
        DrawerActionRow(
            icon = Icons.Sharp.Coffee,
            label = stringResource(R.string.terminal_drawer_wakelock),
            supporting = stringResource(R.string.terminal_drawer_wakelock_sub),
            leadingMark = if (wakeLockHeld) MarkState.HELD else null,
            enabled = canHold,
            modifier = Modifier.toggleable(
                value = wakeLockHeld,
                enabled = canHold,
                role = Role.Switch,
                onValueChange = { onToggleWakeLock() },
            ),
        ) {
            AkaSwitch(
                checked = wakeLockHeld,
                onCheckedChange = null,
                modifier = Modifier.padding(end = AkaSpacing.md),
            )
        }
        Spacer(Modifier.height(AkaSpacing.sm))
        // Two by two, which leaves the height of two more sessions to the list.
        Row(horizontalArrangement = Arrangement.spacedBy(TileGap * 2)) {
            DrawerPlaceTile(Icons.Sharp.Dns, "Hosts", onOpenHosts, Modifier.weight(1f))
            DrawerPlaceTile(Icons.Sharp.SwapHoriz, "Tunnels", onOpenTunnels, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(TileGap * 2)) {
            DrawerPlaceTile(Icons.Sharp.VpnKey, "Keys", onOpenKeys, Modifier.weight(1f))
            DrawerPlaceTile(
                Icons.Sharp.Settings,
                stringResource(R.string.terminal_drawer_settings),
                onOpenSettings,
                Modifier.weight(1f),
            )
        }
    }

    ModalDrawerSheet(
        modifier = modifier.widthIn(max = DRAWER_MAX_WIDTH),
        // Square where it meets the screen edge, soft at the free edge.
        drawerShape = MaterialTheme.shapes.extraLarge.copy(
            topStart = CornerSize(0),
            bottomStart = CornerSize(0),
        ),
        drawerContainerColor = inks.chrome,
        drawerContentColor = inks.onChrome,
    ) {
        DrawerHeader()
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = AkaSpacing.md, vertical = AkaSpacing.sm),
        ) {
            val scroll = rememberScrollState()
            if (maxHeight >= DRAWER_SPLIT_MIN_HEIGHT) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            // A tile cut by the list's edge fades out, so it reads as "more below".
                            .fadeWhenScrollable(scroll, inks.chrome)
                            .verticalScroll(scroll),
                    ) { sessionList() }
                    Spacer(Modifier.height(AkaSpacing.sm))
                    actions()
                }
            } else {
                Column(modifier = Modifier.fillMaxSize().verticalScroll(scroll)) {
                    sessionList()
                    Spacer(Modifier.height(AkaSpacing.sm))
                    actions()
                }
            }
        }
    }
}

/**
 * Fades the bottom [DRAWER_LIST_FADE] of a scrolling list into the sheet's [ground] while there
 * is more below (a plain gradient over the content: no offscreen layer or blend mode).
 */
private fun Modifier.fadeWhenScrollable(scroll: ScrollState, ground: Color): Modifier = drawWithContent {
    drawContent()
    if (scroll.canScrollForward) {
        val fade = DRAWER_LIST_FADE.toPx()
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(Color.Transparent, ground),
                startY = size.height - fade,
                endY = size.height,
            ),
            topLeft = Offset(0f, size.height - fade),
            size = Size(size.width, fade),
        )
    }
}

@Composable
private fun DrawerHeader() {
    val inks = AkaTheme.inks
    val density = LocalDensity.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = AkaSpacing.xl, end = AkaSpacing.lg, top = AkaSpacing.lg, bottom = AkaSpacing.md),
    ) {
        CompositionLocalProvider(
            LocalDensity provides Density(density.density, minOf(density.fontScale, WORDMARK_MAX_FONT_SCALE)),
        ) {
            AkaWordmark(style = MaterialTheme.typography.headlineMedium, restColor = inks.onChrome)
        }
        Text(
            text = stringResource(R.string.terminal_drawer_title),
            style = MaterialTheme.typography.titleSmall,
            color = inks.onChromeMuted,
            modifier = Modifier
                .padding(top = AkaSpacing.xs)
                .semantics { heading() },
        )
    }
    HorizontalDivider(color = inks.tileEdge)
}

/** One drawer action in its own tile. [modifier] carries the click or toggle; [leadingMark] replaces the icon. */
@Composable
private fun DrawerActionRow(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    leadingMark: MarkState? = null,
    enabled: Boolean = true,
    trailing: @Composable () -> Unit = {},
) {
    val inks = AkaTheme.inks
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = TileGap)
            .akaTile(MaterialTheme.shapes.medium)
            .heightIn(min = DRAWER_ROW_HEIGHT)
            .then(modifier)
            .alpha(if (enabled) 1f else 0.38f)
            .padding(start = AkaSpacing.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.size(DRAWER_ICON_SIZE), contentAlignment = Alignment.Center) {
            if (leadingMark != null) {
                StatusMark(state = leadingMark, size = 14.dp)
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = inks.onChromeMuted,
                    modifier = Modifier.size(DRAWER_ICON_SIZE),
                )
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = AkaSpacing.md, end = AkaSpacing.sm)
                .padding(vertical = if (supporting != null) AkaSpacing.sm else 0.dp),
        ) {
            Text(text = label, style = MaterialTheme.typography.labelLarge, color = inks.onChrome)
            if (supporting != null) {
                Text(
                    text = supporting,
                    style = MaterialTheme.typography.bodySmall,
                    color = inks.onChromeMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing()
    }
}

/** The way to one of the app's other screens. */
@Composable
private fun DrawerPlaceTile(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val inks = AkaTheme.inks
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = modifier
            .padding(vertical = TileGap)
            .akaTile(MaterialTheme.shapes.medium, pressed = pressed)
            .heightIn(min = AkaSpacing.touch)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = AkaSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = inks.onChromeMuted, modifier = Modifier.size(20.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = inks.onChrome,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = AkaSpacing.sm),
        )
    }
}

/** One session: tap switches, ✕ closes, long-press opens the menu. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DrawerSessionRow(
    session: ManagedSession,
    selected: Boolean,
    canCloseOthers: Boolean,
    onSelect: () -> Unit,
    onRefresh: () -> Unit,
    onReconnect: () -> Unit,
    onOpenSftp: () -> Unit,
    onClose: () -> Unit,
    onCloseOthers: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val inks = AkaTheme.inks
    val title = session.title
    val mark = session.mark
    val markLabel = when (mark) {
        MarkState.RUNNING -> stringResource(R.string.terminal_aka_session_running)
        MarkState.IDLE -> stringResource(R.string.terminal_aka_session_exited)
        MarkState.FAILED -> "Disconnected"
        MarkState.WORKING -> "Connecting"
        MarkState.HELD -> "Waiting for the server"
    }
    val namedState = stringResource(R.string.terminal_aka_session_named, title, markLabel)
    val closeLabel = stringResource(R.string.terminal_tab_close_named, title)
    val switchLabel = stringResource(R.string.terminal_tab_switch, title)
    val menuLabel = stringResource(R.string.terminal_tab_menu)
    val protocol = when (session.protocol) {
        ConnectionProtocol.SSH -> "SSH"
        ConnectionProtocol.MOSH -> "MOSH"
    }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val content = if (selected) inks.onChrome else inks.onChromeMuted

    Box(modifier = Modifier.padding(vertical = TileGap)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .akaSelection(selected = selected, pressed = pressed)
                .heightIn(min = DRAWER_ROW_HEIGHT)
                .combinedClickable(
                    interactionSource = interaction,
                    indication = LocalIndication.current,
                    role = Role.Tab,
                    onClickLabel = switchLabel,
                    onLongClickLabel = menuLabel,
                    onLongClick = { menuOpen = true },
                    onClick = onSelect,
                )
                .semantics { this.selected = selected }
                .padding(start = AkaSpacing.lg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // In the icon column of the action rows below, so marks and icons line up.
            Box(modifier = Modifier.size(DRAWER_ICON_SIZE), contentAlignment = Alignment.Center) {
                StatusMark(mark)
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = AkaSpacing.md, end = AkaSpacing.xs)
                    .padding(vertical = AkaSpacing.xs),
            ) {
                Text(
                    text = title,
                    style = if (selected) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                    color = content,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { contentDescription = namedState },
                )
                Text(
                    text = session.rttMs?.let { "$protocol · ${it}ms" } ?: protocol,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = CodeStyle.fontFamily,
                        letterSpacing = 0.sp,
                    ),
                    color = inks.onChromeMuted,
                    maxLines = 1,
                )
            }
            Box(
                modifier = Modifier
                    .size(AkaSpacing.touch)
                    .clip(MaterialTheme.shapes.medium)
                    .clickable(role = Role.Button, onClick = onClose),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Sharp.Close,
                    contentDescription = closeLabel,
                    tint = content,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        AkaMenu(expanded = menuOpen, onDismiss = { menuOpen = false }) {
            SessionMenuItem(
                label = stringResource(R.string.terminal_menu_refresh),
                icon = Icons.Sharp.Sync,
                enabled = !session.isDisconnected,
            ) {
                menuOpen = false
                onRefresh()
            }
            SessionMenuItem("Reconnect", Icons.Sharp.Refresh) {
                menuOpen = false
                onReconnect()
            }
            SessionMenuItem("Open SFTP", Icons.Sharp.Folder) {
                menuOpen = false
                onOpenSftp()
            }
            HorizontalDivider()
            SessionMenuItem(stringResource(R.string.terminal_tab_close), Icons.Sharp.Close) {
                menuOpen = false
                onClose()
            }
            SessionMenuItem(stringResource(R.string.terminal_tab_close_others), icon = null, enabled = canCloseOthers) {
                menuOpen = false
                onCloseOthers()
            }
        }
    }
}

@Composable
private fun SessionMenuItem(label: String, icon: ImageVector?, enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = {
            // An empty box keeps the labels in one column.
            if (icon != null) Icon(icon, contentDescription = null) else Spacer(Modifier.size(DRAWER_ICON_SIZE))
        },
        enabled = enabled,
        onClick = onClick,
    )
}

/** Subtle bottom-right tile shown only while scrolled up into local scrollback. */
@Composable
private fun JumpToBottomButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val inks = AkaTheme.inks
    val shape = MaterialTheme.shapes.small
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier = modifier
            .size(AkaSpacing.touch)
            .akaTile(shape, pressed = pressed, control = true)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClickLabel = stringResource(R.string.terminal_jump_to_bottom),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Sharp.KeyboardArrowDown,
            contentDescription = stringResource(R.string.terminal_jump_to_bottom),
            tint = inks.onChrome,
            modifier = Modifier.size(24.dp),
        )
    }
}

/** Shown once the last tab is closed. */
@Composable
internal fun TerminalEmptyState(onOpenHosts: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = AkaSpacing.xl, vertical = AkaSpacing.xxl),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            AkaWordmark()
            Text(
                text = stringResource(R.string.terminal_drawer_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = AkaSpacing.lg),
            )
            AkaButton(
                text = "Open hosts",
                onClick = onOpenHosts,
                icon = Icons.Sharp.Dns,
                modifier = Modifier.padding(top = AkaSpacing.xl),
            )
        }
    }
}

/** Links found in the session's output, newest first: tap confirms before opening, long-press copies. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TerminalLinksDialog(
    links: List<String>,
    onOpen: (String) -> Unit,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val copyLabel = stringResource(R.string.terminal_link_copy)
    val colors = MaterialTheme.colorScheme
    AkaDialog(
        title = stringResource(R.string.terminal_links_title),
        onDismiss = onDismiss,
        confirmButton = {
            AkaButton(
                text = stringResource(R.string.terminal_links_close),
                onClick = onDismiss,
                kind = AkaButtonKind.SECONDARY,
            )
        },
    ) {
        Text(
            text = stringResource(R.string.terminal_links_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
        )
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp),
        ) {
            items(links, key = { it }) { url ->
                val openLabel = stringResource(R.string.terminal_link_open, url)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = AkaSpacing.touch)
                        .clip(MaterialTheme.shapes.small)
                        .combinedClickable(
                            role = Role.Button,
                            onClickLabel = openLabel,
                            onLongClickLabel = copyLabel,
                            onLongClick = { onCopy(url) },
                            onClick = { onOpen(url) },
                        )
                        .padding(horizontal = AkaSpacing.sm, vertical = AkaSpacing.md),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(
                        imageVector = Icons.Sharp.Link,
                        contentDescription = null,
                        tint = colors.secondary,
                        modifier = Modifier.size(SMALL_ICON_SIZE),
                    )
                    Text(
                        text = url,
                        style = CodeStyle,
                        color = colors.secondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = AkaSpacing.sm),
                    )
                }
            }
        }
    }
}

/** Confirms opening a URL tapped in the terminal, showing the full target before leaving the app. */
@Composable
internal fun ConfirmOpenLinkDialog(
    url: String,
    onOpen: () -> Unit,
    onCopy: () -> Unit,
    onDismiss: () -> Unit,
) {
    val target = TerminalLinks.toUri(url)
    val buttonPadding = PaddingValues(horizontal = AkaSpacing.md, vertical = AkaSpacing.sm)
    AkaDialog(
        title = "Open link?",
        onDismiss = onDismiss,
        confirmButton = {
            AkaButton("Open", onClick = onOpen, contentPadding = buttonPadding)
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(AkaSpacing.sm)) {
                AkaButton(
                    text = stringResource(R.string.terminal_link_copy),
                    onClick = onCopy,
                    kind = AkaButtonKind.SECONDARY,
                    contentPadding = buttonPadding,
                )
                AkaButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    kind = AkaButtonKind.SECONDARY,
                    contentPadding = buttonPadding,
                )
            }
        },
    ) {
        Text(
            text = target,
            style = CodeStyle,
            color = MaterialTheme.colorScheme.secondary,
        )
    }
}
