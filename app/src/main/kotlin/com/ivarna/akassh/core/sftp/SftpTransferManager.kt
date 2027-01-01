package com.ivarna.akassh.core.sftp

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import com.ivarna.akassh.core.utils.SafFileHelper
import com.ivarna.akassh.core.vault.HostProfile
import com.ivarna.akassh.core.vault.VaultAccessGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Immutable snapshot of the active SFTP transfer, observed by UI and service layers. */
data class SftpTransferState(
    val hostId: String,
    val hostTitle: String,
    val isUpload: Boolean,
    val name: String,
    val position: Int = 1,
    val count: Int = 1,
    val progress: TransferProgress = TransferProgress(0, -1),
    val isCancelling: Boolean = false,
)

/**
 * Interactive confirmation required before an upload replaces files that already exist on the server.
 * Does NOT count toward active transfer refcounts until confirmed.
 *
 * @property canSkip some of the files to upload do not collide with existing files
 */
class SftpOverwritePrompt internal constructor(
    val hostId: String,
    val hostTitle: String,
    val remoteDir: String,
    val names: List<String>,
    val canSkip: Boolean,
) {
    /** True to replace the colliding files, false to skip them. */
    internal val answer = CompletableDeferred<Boolean>()
}

/** One-shot transfer lifecycle notifications for UI snackbars and post-upload directory refresh. */
sealed interface SftpTransferEvent {
    val hostId: String
    val message: String

    data class Completed(
        override val hostId: String,
        val isUpload: Boolean,
        val uploadDir: String?,
        override val message: String,
    ) : SftpTransferEvent

    data class Failed(
        override val hostId: String,
        val isUpload: Boolean,
        val uploadDir: String?,
        override val message: String,
    ) : SftpTransferEvent

    data class Cancelled(
        override val hostId: String,
        val isUpload: Boolean,
        val uploadDir: String?,
        override val message: String,
    ) : SftpTransferEvent

    data class Rejected(
        override val hostId: String,
        override val message: String,
    ) : SftpTransferEvent
}

data class SftpUploadSource(
    val uri: Uri?,
    val name: String,
    val sizeBytes: Long,
)

/**
 * Process-scoped owner of active SFTP uploads and downloads.
 *
 * Runs transfers on [scope] (owned by `AppRuntime`) rather than a Composable scope so transfers
 * survive navigating away from `SftpScreen` and unhandled configuration changes. Only active file
 * I/O is counted via [beginTransfer]/[endTransfer] — never interactive overwrite prompts.
 */
class SftpTransferManager internal constructor(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val beginTransfer: () -> Unit = {},
    private val endTransfer: () -> Unit = {},
    private val isTransferAllowed: VaultAccessGate = VaultAccessGate { true },
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
    private val progressIntervalMs: Long = PROGRESS_INTERVAL_MS,
) {
    constructor(
        scope: CoroutineScope,
        beginTransfer: () -> Unit,
        endTransfer: () -> Unit,
        isTransferAllowed: VaultAccessGate = VaultAccessGate { true },
    ) : this(
        scope = scope,
        ioDispatcher = Dispatchers.IO,
        beginTransfer = beginTransfer,
        endTransfer = endTransfer,
        isTransferAllowed = isTransferAllowed,
    )

    private val _transferState = MutableStateFlow<SftpTransferState?>(null)
    val transferState: StateFlow<SftpTransferState?> = _transferState.asStateFlow()

    private val _overwritePrompt = MutableStateFlow<SftpOverwritePrompt?>(null)
    val overwritePrompt: StateFlow<SftpOverwritePrompt?> = _overwritePrompt.asStateFlow()

    private val _events = MutableSharedFlow<SftpTransferEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<SftpTransferEvent> = _events.asSharedFlow()

    private val lock = Any()
    private var activeTransferId = 0L
    private var activeJob: Job? = null
    private var activeUploadDir: String? = null

    /** Transfers have a session of their own, so browsing never waits for them. Guarded by [lock]. */
    private var activeSession: SftpSession? = null

    fun download(
        context: Context,
        host: HostProfile,
        remotePath: String,
        target: Uri,
        openSession: suspend () -> SftpSession,
    ): Boolean {
        val resolver = context.applicationContext.contentResolver
        return downloadToStream(
            hostId = host.id,
            hostTitle = host.displayTitle,
            remotePath = remotePath,
            openSession = openSession,
            openOutput = { openOutput(resolver, target) },
            isTargetEmpty = { isEmpty(resolver, target) },
            deleteTarget = { delete(resolver, target) },
        )
    }

    /** Deletes the file that the picker made for a download that won't start, unless something is in it. */
    fun discardEmptyTarget(context: Context, target: Uri) {
        val resolver = context.applicationContext.contentResolver
        scope.launch(ioDispatcher) {
            if (isEmpty(resolver, target)) delete(resolver, target)
        }
    }

    internal fun downloadToStream(
        hostId: String,
        hostTitle: String,
        remotePath: String,
        openSession: suspend () -> SftpSession,
        openOutput: () -> OutputStream,
        isTargetEmpty: () -> Boolean = { true },
        deleteTarget: () -> Unit = {},
    ): Boolean {
        val name = remotePath.substringAfterLast('/')
        return startTransfer(
            initial = SftpTransferState(
                hostId = hostId,
                hostTitle = hostTitle,
                isUpload = false,
                name = name,
            ),
        ) { transferId ->
            val reporter = ProgressReporter(transferId)
            var isWritten = false
            var isComplete = false
            try {
                withTransferSession(transferId, openSession) { session ->
                    if (!isTransferAllowed.isVaultAccessible()) {
                        throw CancellationException("Transfer cancelled: vault locked")
                    }
                    trackActiveTransfer {
                        openOutput().use { output ->
                            isWritten = true
                            session.download(remotePath, output, reporter::report)
                        }
                    }
                }
                isComplete = true
            } finally {
                // Half a file is of no use, and neither is the empty one the picker made. But a file that
                // was picked to be replaced and hasn't been touched yet stays.
                if (!isComplete && (isWritten || isTargetEmpty())) {
                    deleteTarget()
                }
            }
            "Downloaded $name"
        }
    }

    fun upload(
        context: Context,
        host: HostProfile,
        sources: List<Uri>,
        dir: String,
        openSession: suspend () -> SftpSession,
    ): Boolean {
        if (sources.isEmpty()) return false
        val resolver = context.applicationContext.contentResolver
        return uploadSources(
            hostId = host.id,
            hostTitle = host.displayTitle,
            dir = dir,
            openSession = openSession,
            resolveSources = { sources.map { describe(resolver, it) } },
            openInput = { file -> file.uri?.let(resolver::openInputStream) },
        )
    }

    internal fun uploadSources(
        hostId: String,
        hostTitle: String,
        dir: String,
        openSession: suspend () -> SftpSession,
        resolveSources: () -> List<SftpUploadSource>,
        openInput: (SftpUploadSource) -> InputStream?,
    ): Boolean = startTransfer(
        initial = SftpTransferState(
            hostId = hostId,
            hostTitle = hostTitle,
            isUpload = true,
            name = "Preparing…",
        ),
        uploadDir = dir,
    ) { transferId ->
        val reporter = ProgressReporter(transferId)
        withTransferSession(transferId, openSession) { session ->
            val files = withUniqueNames(resolveSources())
            val existing = session.existingNames(dir, files.map { it.name })
            val taken = files.filter { it.name in existing }
            val chosen = if (taken.isEmpty() || askToReplace(transferId, hostId, hostTitle, dir, taken, files)) {
                files
            } else {
                files - taken.toSet()
            }
            if (chosen.isEmpty()) return@withTransferSession "Nothing uploaded"
            if (!isTransferAllowed.isVaultAccessible()) {
                throw CancellationException("Transfer cancelled: vault locked")
            }
            trackActiveTransfer {
                chosen.forEachIndexed { index, file ->
                    reporter.reset()
                    updateState(transferId) {
                        it.copy(
                            name = file.name,
                            position = index + 1,
                            count = chosen.size,
                            progress = TransferProgress(0, -1),
                        )
                    }
                    uploadFile(session, file, dir, isNew = file.name !in existing, reporter::report, openInput)
                }
            }
            if (chosen.size == 1) "Uploaded ${chosen.first().name}" else "Uploaded ${chosen.size} files"
        }
    }

    /** Answers a pending overwrite prompt; returns false if no prompt is awaiting or skip is unavailable. */
    fun respondToOverwrite(replace: Boolean): Boolean {
        val prompt = synchronized(lock) {
            val current = _overwritePrompt.value ?: return false
            if (!replace && !current.canSkip) return false
            _overwritePrompt.value = null
            current
        }
        return prompt.answer.complete(replace)
    }

    /** Cancels the currently running transfer or pending overwrite prompt. */
    fun cancelTransfer() {
        cancelInternal(onlyIfOverwritePending = false)
    }

    /**
     * Cancels an upload only if it is currently blocked on an overwrite confirmation prompt
     * (e.g. when the vault locks or is covered). Leaves active I/O transfers running.
     */
    fun cancelPendingOverwrite(): Boolean = cancelInternal(onlyIfOverwritePending = true)

    /** Cancels any active transfer or pending prompt (e.g. on AppExit). */
    fun cancelAll() {
        cancelInternal(onlyIfOverwritePending = false)
    }

    private fun cancelInternal(onlyIfOverwritePending: Boolean): Boolean {
        val current: SftpTransferState
        val jobToCancel: Job?
        val promptToCancel: SftpOverwritePrompt?
        val sessionToClose: SftpSession?
        val uploadDir: String?
        synchronized(lock) {
            val state = _transferState.value ?: return false
            if (onlyIfOverwritePending && _overwritePrompt.value == null) return false
            if (state.isCancelling) return false
            current = state.copy(isCancelling = true)
            _transferState.value = current
            jobToCancel = activeJob
            promptToCancel = _overwritePrompt.value
            _overwritePrompt.value = null
            sessionToClose = activeSession
            activeSession = null
            uploadDir = activeUploadDir
        }
        promptToCancel?.answer?.cancel()
        jobToCancel?.cancel()
        // Cancelling alone waits for the next chunk, which a dead connection never delivers.
        sessionToClose?.closeAfterCancelling()
        _events.tryEmit(
            SftpTransferEvent.Cancelled(
                hostId = current.hostId,
                isUpload = current.isUpload,
                uploadDir = uploadDir,
                message = if (current.isUpload) {
                    "Upload cancelled. A new or replaced file may be incomplete on the server."
                } else {
                    "Download cancelled"
                },
            ),
        )
        return true
    }

    private fun startTransfer(
        initial: SftpTransferState,
        uploadDir: String? = null,
        work: suspend (transferId: Long) -> String,
    ): Boolean {
        val transferId: Long
        val job: Job
        synchronized(lock) {
            if (!isTransferAllowed.isVaultAccessible()) {
                _events.tryEmit(
                    SftpTransferEvent.Rejected(
                        hostId = initial.hostId,
                        message = "Unlock the vault to transfer files",
                    ),
                )
                return false
            }
            if (_transferState.value != null) {
                _events.tryEmit(
                    SftpTransferEvent.Rejected(
                        hostId = initial.hostId,
                        message = "Wait for the current transfer to finish",
                    ),
                )
                return false
            }
            transferId = ++activeTransferId
            activeUploadDir = uploadDir
            _transferState.value = initial
            job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                try {
                    val message = work(transferId)
                    val shouldEmitCompleted = synchronized(lock) {
                        if (activeTransferId == transferId && _transferState.value?.isCancelling != true) {
                            clearActiveTransferLocked()
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldEmitCompleted) {
                        _events.tryEmit(
                            SftpTransferEvent.Completed(
                                hostId = initial.hostId,
                                isUpload = initial.isUpload,
                                uploadDir = uploadDir,
                                message = message,
                            ),
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Cancelling closes the session, which can come out as a failure too.
                    ensureActive()
                    val shouldEmitFailed = synchronized(lock) {
                        if (activeTransferId == transferId && _transferState.value?.isCancelling != true) {
                            clearActiveTransferLocked()
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldEmitFailed) {
                        _events.tryEmit(
                            SftpTransferEvent.Failed(
                                hostId = initial.hostId,
                                isUpload = initial.isUpload,
                                uploadDir = uploadDir,
                                message = e.readable(),
                            ),
                        )
                    }
                }
            }
            activeJob = job
        }
        job.invokeOnCompletion {
            synchronized(lock) {
                if (activeTransferId == transferId) {
                    clearActiveTransferLocked()
                }
            }
        }
        job.start()
        return true
    }

    private fun clearActiveTransferLocked() {
        _transferState.value = null
        _overwritePrompt.value = null
        activeJob = null
        activeUploadDir = null
        activeSession = null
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

    private suspend fun <T> withTransferSession(
        transferId: Long,
        openSession: suspend () -> SftpSession,
        work: suspend (SftpSession) -> T,
    ): T = openSession().use { opened ->
        synchronized(lock) {
            if (activeTransferId != transferId || _transferState.value?.isCancelling == true) {
                throw CancellationException("Transfer cancelled")
            }
            activeSession = opened
        }
        try {
            // [cancelTransfer] either saw the session, or is seen here.
            currentCoroutineContext().ensureActive()
            work(opened)
        } finally {
            synchronized(lock) {
                if (activeTransferId == transferId && activeSession === opened) {
                    activeSession = null
                }
            }
        }
    }

    private suspend fun uploadFile(
        session: SftpSession,
        file: SftpUploadSource,
        dir: String,
        isNew: Boolean,
        onProgress: (TransferProgress) -> Unit,
        openInput: (SftpUploadSource) -> InputStream?,
    ) {
        val input = openInput(file) ?: throw IOException("Couldn't read ${file.name}")
        input.use {
            try {
                session.upload(it, SftpPaths.join(dir, file.name), file.sizeBytes, onProgress)
            } catch (e: IOException) {
                throw if (isNew) {
                    IOException("${e.readable()}. ${file.name} may be incomplete on the server.", e)
                } else {
                    e
                }
            }
        }
    }

    private suspend fun askToReplace(
        transferId: Long,
        hostId: String,
        hostTitle: String,
        remoteDir: String,
        taken: List<SftpUploadSource>,
        all: List<SftpUploadSource>,
    ): Boolean {
        val prompt = SftpOverwritePrompt(
            hostId = hostId,
            hostTitle = hostTitle,
            remoteDir = SftpPaths.normalize(remoteDir),
            names = taken.map { it.name },
            canSkip = taken.size < all.size,
        )
        synchronized(lock) {
            if (activeTransferId != transferId ||
                _transferState.value?.isCancelling == true ||
                !isTransferAllowed.isVaultAccessible()
            ) {
                throw CancellationException("Overwrite prompt cancelled")
            }
            _overwritePrompt.value = prompt
        }
        return try {
            prompt.answer.await()
        } finally {
            synchronized(lock) {
                if (_overwritePrompt.value === prompt) {
                    _overwritePrompt.value = null
                }
            }
        }
    }

    private fun updateState(transferId: Long, transform: (SftpTransferState) -> SftpTransferState) {
        synchronized(lock) {
            if (activeTransferId != transferId) return
            val current = _transferState.value ?: return
            _transferState.value = transform(current)
        }
    }

    private inner class ProgressReporter(private val transferId: Long) {
        private var reportedAt = Long.MIN_VALUE

        fun reset() {
            reportedAt = Long.MIN_VALUE
        }

        /** Comes with every chunk, far more often than the screen needs it. */
        fun report(update: TransferProgress) {
            val now = elapsedRealtimeMs()
            val isFinal = update.totalBytes >= 0 && update.bytesTransferred == update.totalBytes
            if (reportedAt != Long.MIN_VALUE && now - reportedAt < progressIntervalMs && !isFinal) return
            reportedAt = now
            updateState(transferId) { it.copy(progress = update) }
        }
    }

    private fun openOutput(resolver: ContentResolver, target: Uri): OutputStream {
        val output = try {
            // Truncates, which plain "w" doesn't for every provider.
            resolver.openOutputStream(target, "wt")
        } catch (_: Exception) {
            resolver.openOutputStream(target)
        }
        return output ?: throw IOException("Couldn't write to the chosen file")
    }

    private fun isEmpty(resolver: ContentResolver, target: Uri): Boolean =
        describe(resolver, target).sizeBytes == 0L

    private fun delete(resolver: ContentResolver, target: Uri) {
        runCatching { DocumentsContract.deleteDocument(resolver, target) }
    }

    private fun describe(resolver: ContentResolver, uri: Uri): SftpUploadSource {
        val meta = SafFileHelper.queryDisplayNameAndSize(resolver, uri)
        // The name comes from another app: it must not lead out of the folder.
        val safeName = sanitizeSftpUploadName(meta.displayName, uri.lastPathSegment)
        return SftpUploadSource(uri, safeName, meta.sizeBytes)
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 100L
    }
}

internal fun sanitizeSftpUploadName(displayName: String?, lastPathSegment: String?): String {
    val safeName = SafFileHelper.sanitizeDisplayName(displayName ?: lastPathSegment)
    return safeName?.takeIf { sftpNameProblem(it) == null } ?: "upload"
}

/** Why [name] can't be the name of a file, or null if it can. */
internal fun sftpNameProblem(name: String): String? = when {
    name.isBlank() -> "Enter a name"
    '/' in name || '\\' in name -> "A name can't contain / or \\"
    '\u0000' in name -> "A name can't contain NUL"
    SafFileHelper.containsDisallowedNameChars(name) -> "A name can't contain control characters"
    name == "." || name == ".." -> "This name is reserved"
    else -> null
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
