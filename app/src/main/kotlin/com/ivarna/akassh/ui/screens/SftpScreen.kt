package com.ivarna.akassh.ui.screens

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.sharp.ArrowBack
import androidx.compose.material.icons.automirrored.sharp.Sort
import androidx.compose.material.icons.sharp.ArrowUpward
import androidx.compose.material.icons.sharp.Check
import androidx.compose.material.icons.sharp.Close
import androidx.compose.material.icons.sharp.ContentCopy
import androidx.compose.material.icons.sharp.CreateNewFolder
import androidx.compose.material.icons.sharp.Delete
import androidx.compose.material.icons.sharp.Description
import androidx.compose.material.icons.sharp.Download
import androidx.compose.material.icons.sharp.Edit
import androidx.compose.material.icons.sharp.Folder
import androidx.compose.material.icons.sharp.Link
import androidx.compose.material.icons.sharp.MoreVert
import androidx.compose.material.icons.sharp.Refresh
import androidx.compose.material.icons.sharp.Upload
import androidx.compose.material.icons.sharp.Visibility
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ivarna.akassh.R
import com.ivarna.akassh.core.sftp.RemoteFileEntry
import com.ivarna.akassh.core.sftp.SftpOverwritePrompt
import com.ivarna.akassh.core.sftp.SftpPaths
import com.ivarna.akassh.core.sftp.SftpRepository
import com.ivarna.akassh.core.sftp.SftpSession
import com.ivarna.akassh.core.sftp.SftpSort
import com.ivarna.akassh.core.sftp.SftpTransferEvent
import com.ivarna.akassh.core.sftp.SftpTransferManager
import com.ivarna.akassh.core.sftp.SftpTransferState
import com.ivarna.akassh.core.sftp.SftpUploadSource
import com.ivarna.akassh.core.sftp.sftpNameProblem
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.ssh.readableMessage
import com.ivarna.akassh.core.utils.SafFileHelper
import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.VaultAccessGate
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
import com.ivarna.akassh.ui.components.aka.AkaConfirmDialog
import com.ivarna.akassh.ui.components.aka.AkaDestructiveButton
import com.ivarna.akassh.ui.components.aka.AkaDialog
import com.ivarna.akassh.ui.components.aka.AkaFieldLabel
import com.ivarna.akassh.ui.components.aka.AkaMenu
import com.ivarna.akassh.ui.components.aka.AkaRow
import com.ivarna.akassh.ui.components.aka.MarkState
import com.ivarna.akassh.ui.components.aka.StatusMark
import com.ivarna.akassh.ui.components.aka.TileGap
import com.ivarna.akassh.ui.components.aka.akaTile
import com.ivarna.akassh.ui.terminal.TerminalClipboard
import com.ivarna.akassh.ui.theme.AkaSpacing
import com.ivarna.akassh.ui.theme.AkaTheme
import com.ivarna.akassh.ui.theme.CodeStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val PREVIEW_MAX_BYTES = 512 * 1024

/** Longer lines are shown in pieces: laying out a minified file as one line would freeze the screen. */
private const val PREVIEW_LINE_CHARS = 1000

private val TOP_BAR_HEIGHT = 56.dp
private val FILE_ROW_HEIGHT = 52.dp

/**
 * The files of [host], over the connection its terminals and tunnels use too. Leaving the screen ends
 * only its browsing session; active transfers continue in [transferManager].
 *
 * @param isCovered the app is locked: no dialog or popup menu may show above the lock screen
 */
@Composable
fun SftpScreen(
    host: HostProfile,
    sftpRepository: SftpRepository,
    hostLookup: HostLookup,
    interaction: SshInteraction,
    connectOptions: () -> SshConnectOptions,
    transferManager: SftpTransferManager,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    vaultAccessGate: VaultAccessGate = VaultAccessGate { true },
    isCovered: Boolean = false,
) {
    // Another host starts from scratch, with the old one's browsing session closed.
    key(host.id) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        // Survives a rotation, unlike the browsing session.
        var savedPath by rememberSaveable { mutableStateOf("") }
        val browser = remember(host.id, transferManager) {
            SftpBrowser(
                context = context.applicationContext,
                host = host,
                openSession = { sftpRepository.open(host, hostLookup, interaction, connectOptions()) },
                scope = scope,
                initialPath = savedPath,
                transferManager = transferManager,
            )
        }
        LaunchedEffect(browser, browser.attempt) { browser.connect() }
        LaunchedEffect(browser.path) { savedPath = browser.path }
        LaunchedEffect(browser, transferManager) {
            transferManager.events.collect { event ->
                browser.say(event.message)
                val uploadDir = when (event) {
                    is SftpTransferEvent.Completed -> event.uploadDir
                    is SftpTransferEvent.Failed -> event.uploadDir
                    is SftpTransferEvent.Cancelled -> event.uploadDir
                    is SftpTransferEvent.Rejected -> null
                }
                if (
                    event.hostId == host.id &&
                    uploadDir != null &&
                    uploadDir == browser.path &&
                    browser.phase == SftpPhase.Ready
                ) {
                    browser.refreshAfterChange()
                }
            }
        }
        DisposableEffect(browser) { onDispose { browser.close() } }
        SftpBrowserContent(browser, vaultAccessGate, isCovered, onBack, modifier)
    }
}

internal sealed interface SftpPhase {
    data object Connecting : SftpPhase
    data object Ready : SftpPhase
    data class Failed(val message: String) : SftpPhase
}

/** @property childCount set once the folder turned out not to be empty, so everything in it goes too */
internal data class SftpDeleteRequest(val entry: RemoteFileEntry, val childCount: Int? = null)

private enum class SftpLoad { OPEN, BACK, REFRESH }

internal class SftpPreviewText(val name: String, val text: String, val lines: List<String>)

/**
 * UI-scoped browser state for [host]. Owns only directory browsing and short remote operations;
 * active transfers are delegated to the process-scoped [transferManager].
 */
@Stable
internal class SftpBrowser(
    private val context: Context,
    val host: HostProfile,
    private val openSession: suspend () -> SftpSession,
    private val scope: CoroutineScope,
    initialPath: String,
    private val transferManager: SftpTransferManager,
) {
    var phase by mutableStateOf<SftpPhase>(SftpPhase.Connecting)
        private set

    /** Changing it connects again. */
    var attempt by mutableIntStateOf(0)
        private set

    /** Empty until the first connection. */
    var path by mutableStateOf(initialPath)
        private set
    var entries by mutableStateOf<List<RemoteFileEntry>>(emptyList())
        private set
    var isLoading by mutableStateOf(false)
        private set

    /** What is being done besides listing, one thing at a time. */
    var busy by mutableStateOf<String?>(null)
        private set
    var sort by mutableStateOf(SftpSort.NAME)
        private set
    var showHidden by mutableStateOf(false)
        private set
    var pendingDelete by mutableStateOf<SftpDeleteRequest?>(null)
    var preview by mutableStateOf<SftpPreviewText?>(null)
    val messages = SnackbarHostState()

    val transferState: StateFlow<SftpTransferState?> get() = transferManager.transferState
    val overwritePrompt: StateFlow<SftpOverwritePrompt?> get() = transferManager.overwritePrompt

    private val history = ArrayDeque<String>()
    private val listStates = HashMap<String, LazyListState>()
    private var unresolvedSymlinks by mutableStateOf<Set<String>>(emptySet())
    private var session: SftpSession? = null
    private var loadJob: Job? = null

    /** What [loadJob] does, or null if nothing is loading. */
    private var loading: SftpLoad? = null

    /** [entries] lack a change, as another folder was being opened when it was made. */
    private var isOutdated = false
    private var resolveJob: Job? = null

    /** Going back to a folder finds it scrolled as it was. */
    fun listState(path: String): LazyListState = listStates.getOrPut(path) { LazyListState() }

    suspend fun connect() {
        phase = SftpPhase.Connecting
        session?.close()
        session = null
        try {
            val opened = openSession()
            session = opened
            val home = opened.pwd()
            val start = path.ifEmpty { home }
            try {
                show(opened, start)
            } catch (e: IOException) {
                // The folder from before may be gone.
                if (start == home || !opened.isConnected) throw e
                show(opened, home)
            }
            phase = SftpPhase.Ready
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            session?.close()
            session = null
            phase = SftpPhase.Failed(e.readable())
        }
    }

    fun retry() {
        attempt++
    }

    fun open(target: String) =
        load(target, if (SftpPaths.normalize(target) == path) SftpLoad.REFRESH else SftpLoad.OPEN)

    private fun load(target: String, kind: SftpLoad) {
        val current = session ?: return
        loadJob?.cancel()
        resolveJob?.cancel()
        isLoading = true
        loading = kind
        loadJob = scope.launch {
            try {
                val from = path
                show(current, target)
                when (kind) {
                    SftpLoad.OPEN -> history.addLast(from)
                    SftpLoad.BACK -> history.removeLastOrNull()
                    SftpLoad.REFRESH -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A load that was cancelled can come out as a failure too.
                currentCoroutineContext().ensureActive()
                // It may be gone, and would hold up going back any further.
                if (kind == SftpLoad.BACK) history.removeLastOrNull()
                onFailure(current, e)
            } finally {
                // Unless a newer one has taken over.
                if (loadJob === currentCoroutineContext()[Job]) {
                    isLoading = false
                    loading = null
                }
            }
            if (phase == SftpPhase.Ready) refreshIfOutdated()
        }
    }

    fun refresh() = load(path, SftpLoad.REFRESH)

    /** [refresh] that the user didn't ask for: it doesn't stop another folder from being opened. */
    fun refreshAfterChange() {
        isOutdated = true
        if (loading == null || loading == SftpLoad.REFRESH) refreshIfOutdated()
    }

    private fun refreshIfOutdated() {
        if (!isOutdated) return
        isOutdated = false
        refresh()
    }

    /** False if there is nowhere to go back to. */
    fun goBack(): Boolean {
        if (loading == SftpLoad.OPEN) {
            loadJob?.cancel()
            loadJob = null
            isLoading = false
            loading = null
            refreshIfOutdated()
            return true
        }
        // Back again before the previous folder has shown goes on to the one before it.
        if (loading == SftpLoad.BACK) history.removeLastOrNull()
        val previous = history.lastOrNull() ?: return false
        load(previous, SftpLoad.BACK)
        return true
    }

    fun sortBy(order: SftpSort) {
        if (sort == order) return
        sort = order
        entries = entries.sortedWith(SftpSession.comparator(order))
    }

    fun isUnresolvedSymlink(entry: RemoteFileEntry): Boolean =
        entry.isSymlink && entry.path in unresolvedSymlinks

    fun onEntryClick(entry: RemoteFileEntry, onSelect: (RemoteFileEntry) -> Unit) {
        when {
            entry.isDirectory -> open(entry.path)
            isUnresolvedSymlink(entry) -> resolveSymlink(entry) { resolved ->
                if (resolved.isDirectory) open(resolved.path) else onSelect(resolved)
            }
            else -> onSelect(entry)
        }
    }

    fun onEntryMore(entry: RemoteFileEntry, onSelect: (RemoteFileEntry) -> Unit) {
        if (isUnresolvedSymlink(entry)) {
            resolveSymlink(entry, onSelect)
        } else {
            onSelect(entry)
        }
    }

    fun toggleHidden() {
        showHidden = !showHidden
        refresh()
    }

    fun createFolder(name: String) {
        val target = SftpPaths.join(path, name)
        perform("Creating $name…") { it.mkdir(target) }
    }

    fun rename(entry: RemoteFileEntry, name: String) = perform("Renaming ${entry.name}…") {
        it.rename(entry.path, SftpPaths.join(SftpPaths.parent(entry.path), name))
    }

    /** Asks once more, through [pendingDelete], before it deletes a folder with something in it. */
    fun delete(request: SftpDeleteRequest) {
        pendingDelete = null
        val entry = request.entry
        perform("Deleting ${entry.name}…") { session ->
            if (entry.isDirectory && !entry.isSymlink && request.childCount == null) {
                val count = session.childCount(entry.path)
                if (count > 0) {
                    pendingDelete = request.copy(childCount = count)
                    return@perform
                }
            }
            session.delete(entry.path, recursive = request.childCount != null)
        }
    }

    fun openPreview(entry: RemoteFileEntry) = perform("Opening ${entry.name}…", refreshAfter = false) { session ->
        val text = session.readTextPreview(entry.path, PREVIEW_MAX_BYTES)
        if ('\u0000' in text) {
            say("${entry.name} isn't a text file")
            return@perform
        }
        val lines = withContext(Dispatchers.Default) {
            text.lineSequence()
                .flatMap { if (it.isEmpty()) sequenceOf("") else it.chunkedSequence(PREVIEW_LINE_CHARS) }
                .toList()
        }
        preview = SftpPreviewText(entry.name, text, lines)
    }

    fun download(remotePath: String, target: Uri) {
        transferManager.download(context, host, remotePath, target, openSession)
    }

    fun discardDownloadTarget(target: Uri) {
        transferManager.discardEmptyTarget(context, target)
    }

    fun upload(sources: List<Uri>, dir: String) {
        transferManager.upload(context, host, sources, dir, openSession)
    }

    internal fun uploadSources(
        resolveSources: () -> List<SftpUploadSource>,
        openInput: (SftpUploadSource) -> InputStream?,
        dir: String,
    ) {
        transferManager.uploadSources(
            hostId = host.id,
            hostTitle = host.displayTitle,
            dir = dir,
            openSession = openSession,
            resolveSources = resolveSources,
            openInput = openInput,
        )
    }

    fun respondToOverwrite(replace: Boolean) {
        transferManager.respondToOverwrite(replace)
    }

    fun cancelPendingOverwrite() {
        transferManager.cancelPendingOverwrite()
    }

    fun cancelTransfer() {
        transferManager.cancelTransfer()
    }

    fun say(message: String) {
        scope.launch {
            messages.currentSnackbarData?.dismiss()
            messages.showSnackbar(message)
        }
    }

    /** Cleans up only the browsing session and directory-listing job; in-flight transfers survive. */
    fun close() {
        loadJob?.cancel()
        resolveJob?.cancel()
        session?.close()
        session = null
    }

    private suspend fun show(session: SftpSession, target: String) {
        val requestedSort = sort
        val listing = session.listWithUnresolved(target, showHidden, requestedSort)
        entries = if (sort == requestedSort) {
            listing.entries
        } else {
            listing.entries.sortedWith(SftpSession.comparator(sort))
        }
        unresolvedSymlinks = listing.unresolvedSymlinkPaths
        path = SftpPaths.normalize(target)
        isOutdated = false
    }

    private fun resolveSymlink(entry: RemoteFileEntry, onResolved: (RemoteFileEntry) -> Unit) {
        val current = session ?: return
        if (busy != null) return
        val originPath = path
        busy = "Inspecting ${entry.name}…"
        resolveJob = scope.launch {
            val resolved: RemoteFileEntry
            try {
                resolved = current.resolveEntry(entry)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onFailure(current, e)
                return@launch
            } finally {
                if (resolveJob === currentCoroutineContext()[Job]) {
                    busy = null
                    resolveJob = null
                }
            }
            if (session !== current || path != originPath || phase != SftpPhase.Ready) return@launch
            unresolvedSymlinks = unresolvedSymlinks - entry.path
            entries = entries
                .map { if (it.path == entry.path) resolved else it }
                .sortedWith(SftpSession.comparator(sort))
            onResolved(resolved)
        }
    }

    private fun perform(label: String, refreshAfter: Boolean = true, work: suspend (SftpSession) -> Unit) {
        val current = session ?: return
        if (busy != null) return
        busy = label
        scope.launch {
            try {
                work(current)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onFailure(current, e)
            } finally {
                busy = null
            }
            // Also after a failure, which may have come halfway.
            if (refreshAfter && phase == SftpPhase.Ready) refreshAfterChange()
        }
    }

    private fun onFailure(failed: SftpSession, e: Exception) {
        if (session !== failed) return
        if (failed.isConnected) {
            say(e.readable())
        } else {
            phase = SftpPhase.Failed("The connection was lost")
        }
    }
}

/** Longer than elsewhere, as it often starts with a path. */
internal fun Throwable.readable(): String = readableMessage(this, maxChars = 512)

private val SFTP_SIZE_UNITS = listOf("KB", "MB", "GB", "TB")

private fun sftpSizeLabel(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    var value = bytes / 1024.0
    var unit = 0
    while (value >= 1024 && unit < SFTP_SIZE_UNITS.lastIndex) {
        value /= 1024
        unit++
    }
    return String.format(Locale.getDefault(), if (value < 10) "%.1f %s" else "%.0f %s", value, SFTP_SIZE_UNITS[unit])
}

/** Like `ls -l`: the time for this year's files, the year for others. */
private fun sftpDateLabel(epochSec: Long): String {
    val zone = ZoneId.systemDefault()
    val date = Instant.ofEpochSecond(epochSec).atZone(zone)
    val pattern = if (date.year == Instant.now().atZone(zone).year) "d MMM HH:mm" else "d MMM yyyy"
    return DateTimeFormatter.ofPattern(pattern, Locale.getDefault()).format(date)
}

private fun sftpDetails(entry: RemoteFileEntry): String = listOfNotNull(
    entry.permissionsString,
    // The size of a folder's own record says nothing to anyone.
    if (entry.isDirectory) null else sftpSizeLabel(entry.sizeBytes),
    if (entry.modifiedEpochSec > 0) sftpDateLabel(entry.modifiedEpochSec) else null,
).joinToString(" · ")

internal fun canDispatchSafTransfer(isCovered: Boolean, vaultAccessGate: VaultAccessGate): Boolean =
    !isCovered && vaultAccessGate.isVaultAccessible()

/** A toast, as the lock screen is about to cover the snackbar. */
private fun showTransferRefused(context: Context) {
    Toast.makeText(context, "The app was locked. Start the transfer again.", Toast.LENGTH_LONG).show()
}

internal data class SftpPreviewCopyResult(
    val copiedText: String,
    val wasTruncated: Boolean,
)

/**
 * Copies [text] from [SftpPreviewDialog], capping the clipboard payload to
 * [TerminalClipboard.SHARE_LIMIT_CHARS] so 512 KiB previews never exceed Android's 1 MiB Binder
 * transaction buffer (`TransactionTooLargeException`).
 */
internal fun copySftpPreviewText(
    context: Context,
    text: String,
    limit: Int = TerminalClipboard.SHARE_LIMIT_CHARS,
    copyToClipboard: (Context, String, Int) -> Unit = TerminalClipboard::copy,
    showTruncatedToast: (Context, String) -> Unit = { ctx, message ->
        Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
    },
): SftpPreviewCopyResult {
    require(limit >= 0) { "limit must be non-negative" }
    val wasTruncated = text.length > limit
    val copiedText = if (wasTruncated) {
        val end = if (limit > 0 && text[limit - 1].isHighSurrogate()) limit - 1 else limit
        text.substring(0, end)
    } else {
        text
    }
    copyToClipboard(context, copiedText, R.string.terminal_copied)
    if (wasTruncated) {
        val formattedLimit = String.format(Locale.getDefault(), "%,d", limit)
        showTruncatedToast(
            context,
            "Copied first $formattedLimit characters — download the file for the full text",
        )
    }
    return SftpPreviewCopyResult(copiedText = copiedText, wasTruncated = wasTruncated)
}

internal fun sftpOverwritePromptTitle(prompt: SftpOverwritePrompt): String =
    if (prompt.names.size == 1) {
        "Replace ${prompt.names.first()}?"
    } else {
        "Replace ${prompt.names.size} files?"
    }

internal fun sftpOverwritePromptMessage(prompt: SftpOverwritePrompt): String {
    val host = prompt.hostTitle.ifBlank { "the server" }
    val dir = prompt.remoteDir.ifBlank { "/" }
    val shown = prompt.names.take(5).joinToString()
    val suffix = if (prompt.names.size > 5) " and ${prompt.names.size - 5} more." else "."
    return "Already on $host ($dir): $shown$suffix"
}

/**
 * Global upload overwrite confirmation rendered at root level so leaving [SftpScreen] while an
 * upload is preparing never orphans the prompt or obscures which host and folder will be modified.
 */
@Composable
internal fun SftpOverwriteDialog(
    prompt: SftpOverwritePrompt,
    onReplace: () -> Unit,
    onSkip: () -> Unit,
    onCancel: () -> Unit,
) {
    key(prompt) {
        AkaDialog(
            title = sftpOverwritePromptTitle(prompt),
            onDismiss = onCancel,
            confirmButton = { AkaDestructiveButton("Replace", onClick = onReplace) },
            dismissButton = {
                AkaButton(
                    text = if (prompt.canSkip) "Skip" else "Cancel",
                    onClick = if (prompt.canSkip) onSkip else onCancel,
                    kind = AkaButtonKind.SECONDARY,
                )
            },
            dismissOnClickOutside = false,
        ) {
            Text(sftpOverwritePromptMessage(prompt))
        }
    }
}

@Composable
private fun SftpBrowserContent(
    browser: SftpBrowser,
    vaultAccessGate: VaultAccessGate,
    isCovered: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val transfer by browser.transferState.collectAsState()
    var selected by remember { mutableStateOf<RemoteFileEntry?>(null) }
    var renaming by remember { mutableStateOf<RemoteFileEntry?>(null) }
    var isNamingFolder by remember { mutableStateOf(false) }

    // The system may restart the app behind its file picker, so what it was opened for is saved.
    var downloadPath by rememberSaveable { mutableStateOf<String?>(null) }
    var uploadDir by rememberSaveable { mutableStateOf<String?>(null) }
    val downloadPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val path = downloadPath
        downloadPath = null
        if (uri == null || path == null) return@rememberLauncherForActivityResult
        if (canDispatchSafTransfer(isCovered, vaultAccessGate)) {
            browser.download(path, uri)
        } else {
            browser.discardDownloadTarget(uri)
            showTransferRefused(context)
        }
    }
    val uploadPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val dir = uploadDir
        uploadDir = null
        if (uris.isEmpty() || dir == null) return@rememberLauncherForActivityResult
        if (canDispatchSafTransfer(isCovered, vaultAccessGate)) {
            browser.upload(uris, dir)
        } else {
            showTransferRefused(context)
        }
    }

    BackHandler {
        if (browser.phase != SftpPhase.Ready || !browser.goBack()) onBack()
    }

    val phase = browser.phase
    val isReady = phase == SftpPhase.Ready
    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(
            modifier = Modifier.windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            ),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                SftpTopBar(
                    title = "${browser.host.displayTitle} · SFTP",
                    enabled = isReady,
                    canChange = isReady && browser.busy == null,
                    canUpload = isReady && transfer == null,
                    isCovered = isCovered,
                    sort = browser.sort,
                    showHidden = browser.showHidden,
                    onBack = onBack,
                    onRefresh = { browser.refresh() },
                    onNewFolder = { isNamingFolder = true },
                    onUpload = {
                        uploadDir = browser.path
                        SafFileHelper.launchSafPicker(
                            launch = { uploadPicker.launch(arrayOf("*/*")) },
                            onActivityNotFound = { browser.say("This device has no file picker") },
                        )
                    },
                    onSort = { browser.sortBy(it) },
                    onToggleHidden = { browser.toggleHidden() },
                )
                if (isReady) {
                    SftpBreadcrumbs(
                        path = browser.path,
                        isWorking = browser.isLoading,
                        onOpen = { browser.open(it) },
                    )
                }
                HorizontalDivider(color = AkaTheme.inks.tileEdge)
                transfer?.let {
                    SftpTransferBanner(
                        transfer = it,
                        currentHostId = browser.host.id,
                        onCancel = { browser.cancelTransfer() },
                    )
                }
                browser.busy?.let { SftpBusyBar(it) }
                when (phase) {
                    SftpPhase.Connecting -> SftpNotice(
                        mark = MarkState.WORKING,
                        text = "Connecting to ${browser.host.displayTitle}…",
                        modifier = Modifier.weight(1f),
                    )
                    is SftpPhase.Failed -> SftpNotice(
                        mark = MarkState.FAILED,
                        text = phase.message,
                        modifier = Modifier.weight(1f),
                        onRetry = { browser.retry() },
                    )
                    SftpPhase.Ready -> SftpFileList(
                        browser = browser,
                        onSelect = { selected = it },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            SnackbarHost(
                hostState = browser.messages,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding(),
            )
        }
    }

    LaunchedEffect(isCovered) {
        if (isCovered) browser.cancelPendingOverwrite()
    }
    if (isCovered) return
    selected?.let { entry ->
        SftpActionSheet(
            entry = entry,
            canChange = isReady && browser.busy == null,
            canDownload = transfer == null,
            onOpen = { browser.open(entry.path) },
            onDownload = {
                downloadPath = entry.path
                SafFileHelper.launchSafPicker(
                    launch = { downloadPicker.launch(entry.name) },
                    onActivityNotFound = { browser.say("This device has no file picker") },
                )
            },
            onPreview = { browser.openPreview(entry) },
            onRename = { renaming = entry },
            onCopyPath = { TerminalClipboard.copy(context, entry.path, R.string.terminal_copied) },
            onDelete = { browser.pendingDelete = SftpDeleteRequest(entry) },
            onDismiss = { selected = null },
        )
    }
    renaming?.let { entry ->
        SftpNameDialog(
            title = "Rename",
            confirm = "Rename",
            initial = entry.name,
            onConfirm = {
                renaming = null
                if (it != entry.name) browser.rename(entry, it)
            },
            onDismiss = { renaming = null },
        )
    }
    if (isNamingFolder) {
        SftpNameDialog(
            title = "New folder",
            confirm = "Create",
            initial = "",
            onConfirm = {
                isNamingFolder = false
                browser.createFolder(it)
            },
            onDismiss = { isNamingFolder = false },
        )
    }
    browser.pendingDelete?.let { request ->
        val name = request.entry.name
        SftpConfirmDialog(
            title = if (request.childCount == null) "Delete $name?" else "$name isn't empty",
            text = when {
                request.childCount == 1 -> "Delete the folder and the item in it, with everything inside? This can't be undone."
                request.childCount != null ->
                    "Delete the folder and all ${request.childCount} items in it, with everything inside? This can't be undone."
                request.entry.isSymlink -> "Only the link is deleted, not what it points to."
                else -> "This can't be undone."
            },
            confirm = if (request.childCount == null) "Delete" else "Delete everything",
            onConfirm = { browser.delete(request) },
            onDismiss = { browser.pendingDelete = null },
        )
    }
    browser.preview?.let { preview ->
        SftpPreviewDialog(
            preview = preview,
            onCopy = { copySftpPreviewText(context, preview.text) },
            onDismiss = { browser.preview = null },
        )
    }
}

@Composable
private fun SftpTopBar(
    title: String,
    enabled: Boolean,
    canChange: Boolean,
    canUpload: Boolean,
    isCovered: Boolean,
    sort: SftpSort,
    showHidden: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onNewFolder: () -> Unit,
    onUpload: () -> Unit,
    onSort: (SftpSort) -> Unit,
    onToggleHidden: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = TOP_BAR_HEIGHT)
            .padding(horizontal = AkaSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SftpBarButton(Icons.AutoMirrored.Sharp.ArrowBack, "Back", onClick = onBack)
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = AkaSpacing.xs)
                .semantics { heading() },
        )
        SftpBarButton(Icons.Sharp.Refresh, "Refresh", enabled, onRefresh)
        SftpBarButton(Icons.Sharp.CreateNewFolder, "New folder", canChange, onNewFolder)
        SftpBarButton(Icons.Sharp.Upload, "Upload files", canUpload, onUpload)
        Box {
            var isMenuOpen by remember { mutableStateOf(false) }
            LaunchedEffect(isCovered) { if (isCovered) isMenuOpen = false }
            SftpBarButton(Icons.AutoMirrored.Sharp.Sort, "Sort and view", enabled && !isCovered) {
                if (!isCovered) isMenuOpen = true
            }
            AkaMenu(
                expanded = isSftpTopBarMenuExpanded(isMenuOpen, isCovered),
                onDismiss = { isMenuOpen = false },
            ) {
                val orders = listOf(
                    SftpSort.NAME to "Name",
                    SftpSort.MODIFIED to "Modified",
                    SftpSort.SIZE to "Size",
                )
                orders.forEach { (order, label) ->
                    SftpCheckItem(label, isChecked = order == sort) {
                        isMenuOpen = false
                        onSort(order)
                    }
                }
                HorizontalDivider()
                SftpCheckItem("Hidden files (.*)", isChecked = showHidden) {
                    isMenuOpen = false
                    onToggleHidden()
                }
            }
        }
    }
}

@Composable
private fun SftpBarButton(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) { Icon(icon, contentDescription = label) }
}

internal fun isSftpTopBarMenuExpanded(isMenuOpen: Boolean, isCovered: Boolean): Boolean =
    isMenuOpen && !isCovered

@Composable
private fun SftpCheckItem(label: String, isChecked: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(label) },
        trailingIcon = { if (isChecked) Icon(Icons.Sharp.Check, contentDescription = "On") },
        onClick = onClick,
    )
}

@Composable
private fun SftpBreadcrumbs(path: String, isWorking: Boolean, onOpen: (String) -> Unit) {
    val scroll = rememberScrollState()
    // The current folder is at the end.
    LaunchedEffect(path, scroll.maxValue) { scroll.animateScrollTo(scroll.maxValue) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(scroll)
                .padding(horizontal = AkaSpacing.md),
            horizontalArrangement = Arrangement.spacedBy(TileGap * 2),
        ) {
            val crumbs = SftpPaths.breadcrumbs(path)
            crumbs.forEachIndexed { index, crumb ->
                val isCurrent = index == crumbs.lastIndex
                Box(
                    modifier = Modifier
                        .height(AkaSpacing.touch)
                        .clickable(role = Role.Button) { onOpen(crumb.path) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = crumb.label,
                        style = CodeStyle,
                        color = if (isCurrent) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.secondary,
                        maxLines = 1,
                        modifier = Modifier
                            .akaTile(MaterialTheme.shapes.extraSmall, selected = isCurrent)
                            .padding(horizontal = AkaSpacing.md, vertical = AkaSpacing.xs),
                    )
                }
            }
        }
        // Its place is kept, so the path doesn't jump.
        Box(modifier = Modifier.width(AkaSpacing.xxl), contentAlignment = Alignment.Center) {
            if (isWorking) StatusMark(MarkState.WORKING, label = "Loading")
        }
    }
}

@Composable
private fun SftpTransferBanner(
    transfer: SftpTransferState,
    currentHostId: String,
    onCancel: () -> Unit,
) {
    val progress = transfer.progress
    val displayName = if (transfer.hostId == currentHostId) {
        transfer.name
    } else {
        "${transfer.hostTitle}: ${transfer.name}"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(start = AkaSpacing.lg, end = AkaSpacing.sm, top = AkaSpacing.sm, bottom = AkaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (transfer.isUpload) Icons.Sharp.Upload else Icons.Sharp.Download,
                    contentDescription = if (transfer.isUpload) "Uploading" else "Downloading",
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = AkaSpacing.sm),
                )
            }
            val barModifier = Modifier
                .fillMaxWidth()
                .padding(vertical = AkaSpacing.xs)
            val barColor = MaterialTheme.colorScheme.secondary
            val trackColor = AkaTheme.inks.tilePressed
            if (progress.totalBytes > 0) {
                val fraction = (progress.bytesTransferred.toFloat() / progress.totalBytes).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = barModifier,
                    color = barColor,
                    trackColor = trackColor,
                )
            } else {
                LinearProgressIndicator(modifier = barModifier, color = barColor, trackColor = trackColor)
            }
            Text(
                text = when {
                    transfer.isCancelling -> "Cancelling…"
                    else -> listOfNotNull(
                        if (transfer.count > 1) "${transfer.position} of ${transfer.count}" else null,
                        sftpSizeLabel(progress.bytesTransferred) +
                            if (progress.totalBytes > 0) " / ${sftpSizeLabel(progress.totalBytes)}" else "",
                    ).joinToString(" · ")
                },
                style = sftpDetailStyle(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(AkaSpacing.sm))
        AkaButton(
            text = "Cancel",
            onClick = onCancel,
            enabled = !transfer.isCancelling,
            kind = AkaButtonKind.SECONDARY,
            contentPadding = PaddingValues(horizontal = AkaSpacing.md, vertical = AkaSpacing.sm),
        )
    }
    HorizontalDivider(color = AkaTheme.inks.tileEdge)
}

@Composable
private fun SftpBusyBar(text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = AkaSpacing.lg, vertical = AkaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusMark(MarkState.WORKING)
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = AkaSpacing.sm),
        )
    }
}

/** The state of the connection while there are no files to show. */
@Composable
private fun SftpNotice(mark: MarkState, text: String, modifier: Modifier = Modifier, onRetry: (() -> Unit)? = null) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(AkaSpacing.xl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        StatusMark(mark, size = 14.dp)
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = AkaSpacing.md),
        )
        if (onRetry != null) {
            AkaButton(
                text = "Retry",
                onClick = onRetry,
                icon = Icons.Sharp.Refresh,
                modifier = Modifier.padding(top = AkaSpacing.xl),
            )
        }
    }
}

@Composable
private fun SftpFileList(browser: SftpBrowser, onSelect: (RemoteFileEntry) -> Unit, modifier: Modifier = Modifier) {
    val path = browser.path
    val entries = browser.entries
    key(path) {
        LazyColumn(
            state = browser.listState(path),
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = AkaSpacing.md,
                end = AkaSpacing.md,
                top = AkaSpacing.sm,
                bottom = AkaSpacing.sm + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(),
            ),
        ) {
            if (path != "/") {
                item {
                    SftpFileRow(
                        icon = Icons.Sharp.ArrowUpward,
                        isFolder = true,
                        name = "..",
                        details = null,
                        onClick = { browser.open(SftpPaths.parent(path)) },
                    )
                }
            }
            if (entries.isEmpty()) {
                item {
                    Text(
                        text = if (browser.showHidden) "This folder is empty" else "Nothing here, except maybe hidden files",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(AkaSpacing.xl),
                    )
                }
            }
            // No keys: names that aren't valid UTF-8 can decode to the same text, and equal keys crash.
            items(entries) { entry ->
                SftpFileRow(
                    icon = when {
                        entry.isSymlink -> Icons.Sharp.Link
                        entry.isDirectory -> Icons.Sharp.Folder
                        else -> Icons.Sharp.Description
                    },
                    isFolder = entry.isDirectory,
                    name = entry.name,
                    details = remember(entry) { sftpDetails(entry) },
                    onClick = { browser.onEntryClick(entry, onSelect) },
                    onMore = { browser.onEntryMore(entry, onSelect) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SftpFileRow(
    icon: ImageVector,
    isFolder: Boolean,
    name: String,
    details: String?,
    onClick: () -> Unit,
    onMore: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = TileGap)
            .akaTile(MaterialTheme.shapes.medium, pressed = pressed)
            .heightIn(min = FILE_ROW_HEIGHT)
            .combinedClickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Button,
                onLongClickLabel = if (onMore != null) "Actions" else null,
                onLongClick = onMore,
                onClick = onClick,
            )
            .padding(start = AkaSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = if (isFolder) "Folder" else null,
            tint = if (isFolder) colors.secondary else colors.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = AkaSpacing.md, top = AkaSpacing.xs, bottom = AkaSpacing.xs),
        ) {
            Text(
                text = name,
                style = MaterialTheme.typography.titleSmall,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (details != null) {
                Text(
                    text = details,
                    style = sftpDetailStyle(),
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onMore != null) {
            IconButton(onClick = onMore) {
                Icon(Icons.Sharp.MoreVert, contentDescription = "Actions for $name", tint = colors.onSurfaceVariant)
            }
        }
    }
}

/** Permissions, sizes and dates: the mono face at the smallest label size. */
@Composable
private fun sftpDetailStyle(): TextStyle =
    MaterialTheme.typography.labelSmall.copy(fontFamily = CodeStyle.fontFamily, letterSpacing = 0.sp)

/** What can be done with [entry]. Every action closes the sheet first. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SftpActionSheet(
    entry: RemoteFileEntry,
    canChange: Boolean,
    canDownload: Boolean,
    onOpen: () -> Unit,
    onDownload: () -> Unit,
    onPreview: () -> Unit,
    onRename: () -> Unit,
    onCopyPath: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    fun closing(action: () -> Unit): () -> Unit = {
        onDismiss()
        action()
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = AkaTheme.inks.chrome,
        contentColor = AkaTheme.inks.onChrome,
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(bottom = AkaSpacing.lg),
        ) {
            Column(modifier = Modifier.padding(horizontal = AkaSpacing.xl).padding(bottom = AkaSpacing.md)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                Text(text = sftpDetails(entry), style = sftpDetailStyle(), color = colors.onSurfaceVariant)
            }
            if (entry.isDirectory) {
                AkaRow(title = "Open", icon = Icons.Sharp.Folder, onClick = closing(onOpen))
            } else {
                AkaRow(
                    title = "Download",
                    icon = Icons.Sharp.Download,
                    supporting = if (canDownload) null else "Another transfer is running",
                    enabled = canDownload,
                    onClick = closing(onDownload),
                )
                if (entry.sizeBytes <= PREVIEW_MAX_BYTES) {
                    AkaRow(
                        title = "Preview text",
                        icon = Icons.Sharp.Visibility,
                        enabled = canChange,
                        onClick = closing(onPreview),
                    )
                }
            }
            AkaRow(title = "Rename", icon = Icons.Sharp.Edit, enabled = canChange, onClick = closing(onRename))
            AkaRow(title = "Copy path", icon = Icons.Sharp.ContentCopy, onClick = closing(onCopyPath))
            AkaRow(
                title = "Delete",
                icon = Icons.Sharp.Delete,
                iconTint = colors.error,
                titleColor = colors.error,
                enabled = canChange,
                onClick = closing(onDelete),
            )
        }
    }
}

@Composable
private fun SftpNameDialog(
    title: String,
    confirm: String,
    initial: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    // Selected up to the extension, which usually stays.
    var value by remember {
        val stem = initial.lastIndexOf('.').takeIf { it > 0 } ?: initial.length
        mutableStateOf(TextFieldValue(initial, TextRange(0, stem)))
    }
    val colors = MaterialTheme.colorScheme
    val inks = AkaTheme.inks
    val problem = sftpNameProblem(value.text)
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AkaDialog(
        title = title,
        onDismiss = onDismiss,
        confirmButton = {
            AkaButton(text = confirm, onClick = { onConfirm(value.text) }, enabled = problem == null)
        },
        dismissButton = {
            AkaButton(text = "Cancel", onClick = onDismiss, kind = AkaButtonKind.SECONDARY)
        },
        dismissOnClickOutside = false,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(AkaSpacing.xs)) {
            AkaFieldLabel("Name")
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                // An empty field is no mistake yet.
                isError = problem != null && value.text.isNotEmpty(),
                supportingText = if (problem != null && value.text.isNotEmpty()) {
                    { Text(problem) }
                } else {
                    null
                },
                keyboardOptions = KeyboardOptions(autoCorrect = false, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (problem == null) onConfirm(value.text) }),
                shape = MaterialTheme.shapes.small,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = inks.tile,
                    unfocusedContainerColor = inks.tile,
                    errorContainerColor = inks.tile,
                    focusedBorderColor = colors.secondary,
                    unfocusedBorderColor = inks.controlLine,
                    cursorColor = colors.secondary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focus)
                    .semantics { contentDescription = "Name" },
            )
        }
    }
}

/** For what can't be taken back. */
@Composable
private fun SftpConfirmDialog(
    title: String,
    text: String,
    confirm: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    dismiss: String = "Cancel",
) {
    AkaConfirmDialog(
        title = title,
        text = text,
        confirmLabel = confirm,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        dismissLabel = dismiss,
        destructive = true,
    )
}

@Composable
private fun SftpPreviewDialog(preview: SftpPreviewText, onCopy: () -> Unit, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(AkaSpacing.lg),
            shape = MaterialTheme.shapes.large,
            color = AkaTheme.inks.chrome,
            contentColor = AkaTheme.inks.onChrome,
        ) {
            Column {
                Row(
                    modifier = Modifier.padding(start = AkaSpacing.lg, end = AkaSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = preview.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { heading() },
                    )
                    SftpBarButton(Icons.Sharp.Close, "Close", onClick = onDismiss)
                }
                HorizontalDivider(color = AkaTheme.inks.tileEdge)
                // Line by line, as a single text this long is slow and can exceed the largest layout.
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(AkaSpacing.lg),
                ) {
                    items(preview.lines) { line -> Text(text = line, style = CodeStyle) }
                }
                HorizontalDivider(color = AkaTheme.inks.tileEdge)
                AkaButton(
                    text = "Copy",
                    onClick = onCopy,
                    icon = Icons.Sharp.ContentCopy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AkaSpacing.md),
                )
            }
        }
    }
}
