package com.ivarna.akassh.ui.screens

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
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
import com.ivarna.akassh.core.runtime.AppRuntime
import com.ivarna.akassh.core.sftp.RemoteFileEntry
import com.ivarna.akassh.core.sftp.SftpPaths
import com.ivarna.akassh.core.sftp.SftpRepository
import com.ivarna.akassh.core.sftp.SftpSession
import com.ivarna.akassh.core.sftp.SftpSort
import com.ivarna.akassh.core.sftp.TransferProgress
import com.ivarna.akassh.core.ssh.SshConnectOptions
import com.ivarna.akassh.core.ssh.SshInteraction
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.VaultRepository
import com.ivarna.akassh.ui.components.aka.AkaButton
import com.ivarna.akassh.ui.components.aka.AkaButtonKind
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val PREVIEW_MAX_BYTES = 512 * 1024

/** Longer lines are shown in pieces: laying out a minified file as one line would freeze the screen. */
private const val PREVIEW_LINE_CHARS = 1000

private const val PROGRESS_INTERVAL_MS = 100L
private val TOP_BAR_HEIGHT = 56.dp
private val FILE_ROW_HEIGHT = 52.dp

/**
 * The files of [host], over the connection its terminals and tunnels use too. Leaving the screen ends
 * its SFTP sessions (and a transfer), nothing else on the connection.
 *
 * @param isCovered the app is locked, and hides this screen while its transfer goes on: no dialog may
 *   show above the cover
 */
@Composable
fun SftpScreen(
    host: HostProfile,
    sftpRepository: SftpRepository,
    vault: VaultRepository,
    interaction: SshInteraction,
    connectOptions: () -> SshConnectOptions,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    isCovered: Boolean = false,
) {
    // Another host starts from scratch, with the old one's sessions closed.
    key(host.id) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        // Survives a rotation, unlike the connection.
        var savedPath by rememberSaveable { mutableStateOf("") }
        val browser = remember {
            SftpBrowser(
                context = context.applicationContext,
                host = host,
                openSession = { sftpRepository.open(host, vault, interaction, connectOptions()) },
                scope = scope,
                initialPath = savedPath,
            )
        }
        LaunchedEffect(browser, browser.attempt) { browser.connect() }
        LaunchedEffect(browser.path) { savedPath = browser.path }
        DisposableEffect(browser) { onDispose { browser.close() } }
        SftpBrowserContent(browser, isCovered, onBack, modifier)
    }
}

internal sealed interface SftpPhase {
    data object Connecting : SftpPhase
    data object Ready : SftpPhase
    data class Failed(val message: String) : SftpPhase
}

/** @property childCount set once the folder turned out not to be empty, so everything in it goes too */
internal data class SftpDeleteRequest(val entry: RemoteFileEntry, val childCount: Int? = null)

/** @property canSkip some of the files to upload are not in the way of anything */
internal class SftpOverwriteRequest(val names: List<String>, val canSkip: Boolean) {
    /** True to replace the files, false to leave them out. */
    val answer = CompletableDeferred<Boolean>()
}

internal class SftpPreviewText(val name: String, val text: String, val lines: List<String>)

internal class SftpUploadSource(val uri: Uri?, val name: String, val sizeBytes: Long)

/** A running transfer. Written by its background thread and read by the UI. */
@Stable
internal class SftpTransfer(val isUpload: Boolean, name: String) {
    var name by mutableStateOf(name)
        private set
    var position by mutableIntStateOf(1)
        private set
    var count by mutableIntStateOf(1)
        private set
    var progress by mutableStateOf(TransferProgress(0, -1))
        private set
    var isCancelling by mutableStateOf(false)
    private var reportedAt = 0L

    fun begin(name: String, position: Int, count: Int) {
        this.name = name
        this.position = position
        this.count = count
        progress = TransferProgress(0, -1)
    }

    /** Comes with every chunk, far more often than the screen needs it. */
    fun report(update: TransferProgress) {
        val now = SystemClock.elapsedRealtime()
        if (now - reportedAt < PROGRESS_INTERVAL_MS && update.bytesTransferred != update.totalBytes) return
        reportedAt = now
        progress = update
    }
}

/** The state of the screen and everything it does with the server. For the main thread. */
@Stable
internal class SftpBrowser(
    private val context: Context,
    val host: HostProfile,
    private val openSession: suspend () -> SftpSession,
    private val scope: CoroutineScope,
    initialPath: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val beginTransfer: () -> Unit = AppRuntime::beginSftpTransfer,
    private val endTransfer: () -> Unit = AppRuntime::endSftpTransfer,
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
    var transfer by mutableStateOf<SftpTransfer?>(null)
        private set
    var pendingDelete by mutableStateOf<SftpDeleteRequest?>(null)
    var overwrite by mutableStateOf<SftpOverwriteRequest?>(null)
        private set
    var preview by mutableStateOf<SftpPreviewText?>(null)
    val messages = SnackbarHostState()

    private val resolver get() = context.contentResolver
    private val history = ArrayDeque<String>()
    private val listStates = HashMap<String, LazyListState>()
    private var session: SftpSession? = null
    private var loadJob: Job? = null
    private var transferJob: Job? = null

    /** Transfers have a session of their own, or browsing would wait for them. */
    @Volatile private var transferSession: SftpSession? = null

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

    fun open(target: String, remember: Boolean = true) {
        val current = session ?: return
        loadJob?.cancel()
        isLoading = true
        loadJob = scope.launch {
            try {
                val from = path
                show(current, target)
                if (remember && path != from) history.addLast(from)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onFailure(current, e)
            } finally {
                // Unless a newer one has taken over.
                if (loadJob === currentCoroutineContext()[Job]) isLoading = false
            }
        }
    }

    fun refresh() = open(path, remember = false)

    /** False if there is nowhere to go back to. */
    fun goBack(): Boolean {
        val previous = history.removeLastOrNull() ?: return false
        open(previous, remember = false)
        return true
    }

    fun sortBy(order: SftpSort) {
        sort = order
        refresh()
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
                val count = session.list(entry.path, showHidden = true).size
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
        val name = remotePath.substringAfterLast('/')
        startTransfer(SftpTransfer(isUpload = false, name)) { transfer ->
            var isWritten = false
            var isComplete = false
            try {
                trackActiveTransfer {
                    withTransferSession { session ->
                        openOutput(target).use { output ->
                            isWritten = true
                            session.download(remotePath, output, transfer::report)
                        }
                    }
                }
                isComplete = true
            } finally {
                // Half a file is of no use, and neither is the empty one the picker made. But a file that
                // was picked to be replaced and hasn't been touched yet stays.
                if (!isComplete && (isWritten || describe(target).sizeBytes == 0L)) {
                    runCatching { DocumentsContract.deleteDocument(resolver, target) }
                }
            }
            "Downloaded $name"
        }
    }

    fun upload(sources: List<Uri>, dir: String) {
        if (sources.isEmpty()) return
        uploadSources(
            resolveSources = { sources.map(::describe) },
            openInput = { file -> file.uri?.let(resolver::openInputStream) },
            dir = dir,
        )
    }

    internal fun uploadSources(
        resolveSources: () -> List<SftpUploadSource>,
        openInput: (SftpUploadSource) -> InputStream?,
        dir: String,
    ) {
        startTransfer(SftpTransfer(isUpload = true, "Preparing…"), uploadDir = dir) { transfer ->
            withTransferSession { session ->
                val files = withUniqueNames(resolveSources())
                val existing = session.list(dir, showHidden = true).mapTo(HashSet()) { it.name }
                val taken = files.filter { it.name in existing }
                val chosen = if (taken.isEmpty() || askToReplace(taken, files)) files else files - taken.toSet()
                if (chosen.isEmpty()) return@withTransferSession "Nothing uploaded"
                trackActiveTransfer {
                    chosen.forEachIndexed { index, file ->
                        transfer.begin(file.name, index + 1, chosen.size)
                        uploadFile(session, file, dir, isNew = file.name !in existing, transfer, openInput)
                    }
                }
                if (chosen.size == 1) "Uploaded ${chosen.first().name}" else "Uploaded ${chosen.size} files"
            }
        }
    }

    fun cancelTransfer() {
        val current = transfer ?: return
        if (current.isCancelling) return
        current.isCancelling = true
        transferJob?.cancel()
        // Cancelling alone waits for the next chunk, which a dead connection never delivers.
        transferSession?.closeAfterCancelling()
        say(
            if (current.isUpload) "Upload cancelled. A new file may be incomplete on the server."
            else "Download cancelled",
        )
    }

    fun say(message: String) {
        scope.launch {
            messages.currentSnackbarData?.dismiss()
            messages.showSnackbar(message)
        }
    }

    fun close() {
        loadJob?.cancel()
        transferJob?.cancel()
        transferSession?.closeAfterCancelling()
        session?.close()
        session = null
    }

    private suspend fun show(session: SftpSession, target: String) {
        val listed = session.list(target, showHidden, sort)
        entries = listed
        path = SftpPaths.normalize(target)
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
            if (refreshAfter && phase == SftpPhase.Ready) refresh()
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

    /** Runs [work] in the background; it returns what to tell the user at the end. */
    private fun startTransfer(
        started: SftpTransfer,
        uploadDir: String? = null,
        work: suspend (SftpTransfer) -> String,
    ) {
        if (transfer != null) {
            say("Wait for the current transfer to finish")
            return
        }
        transfer = started
        transferJob = scope.launch {
            try {
                say(withContext(ioDispatcher) { work(started) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Cancelling closes the session, which can come out as a failure too.
                ensureActive()
                say(e.readable())
            } finally {
                transfer = null
                if (uploadDir != null && uploadDir == path && phase == SftpPhase.Ready) refresh()
            }
        }
    }

    /** Counts only actual I/O against the active transfer refcount, never interactive prompts. */
    private suspend fun <T> trackActiveTransfer(work: suspend () -> T): T {
        beginTransfer()
        return try {
            work()
        } finally {
            endTransfer()
        }
    }

    private suspend fun <T> withTransferSession(work: suspend (SftpSession) -> T): T =
        openSession().use { opened ->
            transferSession = opened
            try {
                // [cancelTransfer] either saw the session, or is seen here.
                currentCoroutineContext().ensureActive()
                work(opened)
            } finally {
                transferSession = null
            }
        }

    private suspend fun uploadFile(
        session: SftpSession,
        file: SftpUploadSource,
        dir: String,
        isNew: Boolean,
        transfer: SftpTransfer,
        openInput: (SftpUploadSource) -> InputStream?,
    ) {
        val input = openInput(file) ?: throw IOException("Couldn't read ${file.name}")
        input.use {
            try {
                session.upload(it, SftpPaths.join(dir, file.name), file.sizeBytes, transfer::report)
            } catch (e: IOException) {
                throw if (isNew) {
                    IOException("${e.readable()}. ${file.name} may be incomplete on the server.", e)
                } else {
                    e
                }
            }
        }
    }

    private suspend fun askToReplace(taken: List<SftpUploadSource>, all: List<SftpUploadSource>): Boolean {
        val request = SftpOverwriteRequest(taken.map { it.name }, canSkip = taken.size < all.size)
        overwrite = request
        try {
            return request.answer.await()
        } finally {
            overwrite = null
        }
    }

    private fun openOutput(target: Uri): OutputStream {
        val output = try {
            // Truncates, which plain "w" doesn't for every provider.
            resolver.openOutputStream(target, "wt")
        } catch (_: Exception) {
            resolver.openOutputStream(target)
        }
        return output ?: throw IOException("Couldn't write to the chosen file")
    }

    private fun describe(uri: Uri): SftpUploadSource {
        var name: String? = null
        var size = -1L
        runCatching {
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            resolver.query(uri, columns, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameColumn >= 0) name = cursor.getString(nameColumn)
                    if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
                }
            }
        }
        // The name comes from another app: it must not lead out of the folder.
        val safeName = sanitizeSftpUploadName(name, uri.lastPathSegment)
        return SftpUploadSource(uri, safeName, size)
    }
}

internal fun sanitizeSftpUploadName(displayName: String?, lastPathSegment: String?): String {
    val raw = (displayName ?: lastPathSegment).orEmpty()
    if ('\u0000' in raw) return "upload"
    val safeName = raw.substringAfterLast('/').substringAfterLast('\\')
    return safeName.takeIf { sftpNameProblem(it) == null } ?: "upload"
}

/** Two files of the same name, picked from different folders, would overwrite each other. */
private fun withUniqueNames(files: List<SftpUploadSource>): List<SftpUploadSource> {
    val used = HashSet<String>()
    return files.map { file ->
        val stem = file.name.substringBeforeLast('.', file.name)
        val extension = file.name.removePrefix(stem)
        var name = file.name
        var number = 1
        while (!used.add(name)) name = "$stem (${number++})$extension"
        SftpUploadSource(file.uri, name, file.sizeBytes)
    }
}

private fun Throwable.readable(): String = message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName

/** Why [name] can't be the name of a file, or null if it can. */
internal fun sftpNameProblem(name: String): String? = when {
    name.isBlank() -> "Enter a name"
    '/' in name || '\\' in name -> "A name can't contain / or \\"
    '\u0000' in name -> "A name can't contain NUL"
    name == "." || name == ".." -> "This name is reserved"
    else -> null
}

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

@Composable
private fun SftpBrowserContent(
    browser: SftpBrowser,
    isCovered: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var selected by remember { mutableStateOf<RemoteFileEntry?>(null) }
    var renaming by remember { mutableStateOf<RemoteFileEntry?>(null) }
    var isNamingFolder by remember { mutableStateOf(false) }
    var isConfirmingLeave by remember { mutableStateOf(false) }

    // The system may restart the app behind its file picker, so what it was opened for is saved.
    var downloadPath by rememberSaveable { mutableStateOf<String?>(null) }
    var uploadDir by rememberSaveable { mutableStateOf<String?>(null) }
    val downloadPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val path = downloadPath
        downloadPath = null
        if (uri != null && path != null) browser.download(path, uri)
    }
    val uploadPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val dir = uploadDir
        uploadDir = null
        if (dir != null) browser.upload(uris, dir)
    }
    fun pick(launch: () -> Unit) {
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            browser.say("This device has no file picker")
        }
    }

    fun leave() {
        if (browser.transfer != null) isConfirmingLeave = true else onBack()
    }
    BackHandler {
        if (browser.phase != SftpPhase.Ready || !browser.goBack()) leave()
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
                    canUpload = isReady && browser.transfer == null,
                    isCovered = isCovered,
                    sort = browser.sort,
                    showHidden = browser.showHidden,
                    onBack = ::leave,
                    onRefresh = { browser.refresh() },
                    onNewFolder = { isNamingFolder = true },
                    onUpload = {
                        uploadDir = browser.path
                        pick { uploadPicker.launch(arrayOf("*/*")) }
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
                browser.transfer?.let { SftpTransferBanner(it, onCancel = { browser.cancelTransfer() }) }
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
        if (isCovered && browser.overwrite != null) browser.cancelTransfer()
    }
    if (isCovered) return
    selected?.let { entry ->
        SftpActionSheet(
            entry = entry,
            canChange = isReady && browser.busy == null,
            canDownload = browser.transfer == null,
            onOpen = { browser.open(entry.path) },
            onDownload = {
                downloadPath = entry.path
                pick { downloadPicker.launch(entry.name) }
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
    browser.overwrite?.let { request ->
        SftpConfirmDialog(
            title = if (request.names.size == 1) "Replace ${request.names.first()}?" else "Replace ${request.names.size} files?",
            text = "Already on the server: " + request.names.take(5).joinToString() +
                if (request.names.size > 5) " and ${request.names.size - 5} more." else ".",
            confirm = "Replace",
            dismiss = if (request.canSkip) "Skip" else "Cancel",
            onConfirm = { request.answer.complete(true) },
            onDecline = { if (request.canSkip) request.answer.complete(false) else browser.cancelTransfer() },
            onDismiss = { browser.cancelTransfer() },
        )
    }
    if (isConfirmingLeave) {
        SftpConfirmDialog(
            title = "Stop the transfer?",
            text = "Leaving the file browser ends the transfer that is running.",
            confirm = "Stop and leave",
            dismiss = "Stay",
            onConfirm = {
                isConfirmingLeave = false
                onBack()
            },
            onDismiss = { isConfirmingLeave = false },
        )
    }
    browser.preview?.let { preview ->
        SftpPreviewDialog(
            preview = preview,
            onCopy = { TerminalClipboard.copy(context, preview.text, R.string.terminal_copied) },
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
            DropdownMenu(
                expanded = isSftpTopBarMenuExpanded(isMenuOpen, isCovered),
                onDismissRequest = { isMenuOpen = false },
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
private fun SftpTransferBanner(transfer: SftpTransfer, onCancel: () -> Unit) {
    val progress = transfer.progress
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
                    text = transfer.name,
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
                    onClick = { if (entry.isDirectory) browser.open(entry.path) else onSelect(entry) },
                    onMore = { onSelect(entry) },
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
    val problem = sftpNameProblem(value.text)
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text("Name") },
                singleLine = true,
                // An empty field is no mistake yet.
                isError = problem != null && value.text.isNotEmpty(),
                supportingText = { if (problem != null && value.text.isNotEmpty()) Text(problem) },
                keyboardOptions = KeyboardOptions(autoCorrect = false, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (problem == null) onConfirm(value.text) }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focus),
            )
        },
        confirmButton = {
            AkaButton(text = confirm, onClick = { onConfirm(value.text) }, enabled = problem == null)
        },
        dismissButton = {
            AkaButton(text = "Cancel", onClick = onDismiss, kind = AkaButtonKind.SECONDARY)
        },
    )
}

/** For what can't be taken back. [onDecline] is the second button; [onDismiss] also Back and a tap outside. */
@Composable
private fun SftpConfirmDialog(
    title: String,
    text: String,
    confirm: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    dismiss: String = "Cancel",
    onDecline: () -> Unit = onDismiss,
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                shape = MaterialTheme.shapes.small,
                colors = ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError),
                modifier = Modifier.heightIn(min = AkaSpacing.touch),
            ) { Text(confirm) }
        },
        dismissButton = {
            AkaButton(text = dismiss, onClick = onDecline, kind = AkaButtonKind.SECONDARY)
        },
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
