package com.ivarna.akassh.core.vault

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.CopyOption
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

sealed interface VaultState {
    data object Locked : VaultState

    data class Unlocked(val data: VaultData) : VaultState {
        /** Keeps passwords and private keys out of logs. */
        override fun toString(): String = "Unlocked(hosts=${data.hosts.size}, keys=${data.keys.size})"
    }

    /** The vault file exists but can't be read. It is left untouched; [VaultRepository.unlock] retries. */
    data class Error(val message: String) : VaultState
}

/** The operation needs an unlocked vault. */
class VaultLockedException : IllegalStateException("The vault is locked")

/**
 * The encrypted vault: hosts, keys, tunnels and trusted host keys in one file.
 *
 * Every change is on disk before it shows in [state]; a failed write throws [IOException] or
 * [VaultCryptoException] and changes nothing. Changes throw [VaultLockedException] unless unlocked.
 */
class VaultRepository(
    private val vaultFile: File,
    private val cipher: VaultCipher,
    private val json: Json = defaultJson,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : KnownHostsStore, HostLookup {

    private val versionJson = Json(json) { ignoreUnknownKeys = true }

    private val mutableState = MutableStateFlow<VaultState>(VaultState.Locked)
    val state: StateFlow<VaultState> = mutableState.asStateFlow()

    /** Serializes reads and writes of the file. */
    private val fileMutex = Mutex()

    /** Guards [lockCount] together with writes to [mutableState]. */
    private val stateGuard = Any()
    private var lockCount = 0

    /** Reads the vault (a missing file is an empty vault) and returns the resulting state. */
    suspend fun unlock(): VaultState {
        val seenLockCount = synchronized(stateGuard) { lockCount }
        fileMutex.withLock {
            if (state.value !is VaultState.Unlocked) {
                publish(seenLockCount, withContext(ioDispatcher) { read() })
            }
        }
        return state.value
    }

    /**
     * Drops the decrypted data from memory at once; callable from any thread. An [unlock] or a
     * change still running finishes its file work but doesn't unlock the vault again.
     */
    fun lock() {
        synchronized(stateGuard) {
            lockCount++
            mutableState.value = VaultState.Locked
        }
    }

    suspend fun upsertHost(host: HostProfile) = update { data ->
        data.copy(hosts = data.hosts.upsert(host) { it.id })
    }

    /** Also removes the host's tunnels and unlinks it from hosts that jump through it. */
    suspend fun deleteHost(hostId: String) = update { data ->
        data.copy(
            hosts = data.hosts
                .filterNot { it.id == hostId }
                .map { if (it.jumpHostId == hostId) it.copy(jumpHostId = null) else it },
            tunnels = data.tunnels.filterNot { it.hostId == hostId },
        )
    }

    suspend fun markHostConnected(hostId: String, timestampMs: Long) = update { data ->
        data.copy(hosts = data.hosts.map { if (it.id == hostId) it.copy(lastConnectedAt = timestampMs) else it })
    }

    suspend fun upsertKey(key: SshKeyRecord) = update { data ->
        data.copy(keys = data.keys.upsert(key) { it.id })
    }

    /** Also unlinks the key from the hosts that use it. */
    suspend fun deleteKey(keyId: String) = update { data ->
        data.copy(
            hosts = data.hosts.map { if (it.keyId == keyId) it.copy(keyId = null) else it },
            keys = data.keys.filterNot { it.id == keyId },
        )
    }

    suspend fun upsertTunnel(rule: PortForwardRule) = update { data ->
        data.copy(tunnels = data.tunnels.upsert(rule) { it.id })
    }

    suspend fun deleteTunnel(ruleId: String) = update { data ->
        data.copy(tunnels = data.tunnels.filterNot { it.id == ruleId })
    }

    /** Adds everything in one write, replacing entries that have the same id. */
    suspend fun importHostsAndTunnels(hosts: List<HostProfile>, tunnels: List<PortForwardRule>) = update { data ->
        data.copy(
            hosts = data.hosts.upsertAll(hosts) { it.id },
            tunnels = data.tunnels.upsertAll(tunnels) { it.id },
        )
    }

    // The known-host reads throw when locked: an empty answer would make a changed (possibly
    // hostile) host key look like a new host.

    /** @throws VaultLockedException unless unlocked */
    override fun findAll(): List<KnownHostEntry> = requireData().knownHosts

    /** @throws VaultLockedException unless unlocked */
    override fun find(hostKeyId: String, algorithm: String): KnownHostEntry? =
        findAll().firstOrNull { it.hostKeyId == hostKeyId && it.algorithm == algorithm }

    /** @throws VaultLockedException unless unlocked */
    override fun findAnyForHost(hostKeyId: String): List<KnownHostEntry> =
        findAll().filter { it.hostKeyId == hostKeyId }

    /** Replaces the entry with the same host and algorithm. */
    override suspend fun save(entry: KnownHostEntry) = update { data ->
        data.copy(knownHosts = data.knownHosts.upsert(entry) { it.hostKeyId to it.algorithm })
    }

    /**
     * Atomically replaces every stored entry for [entry.hostKeyId] across all algorithms with
     * [entry] in a single vault write.
     */
    override suspend fun replaceForHost(entry: KnownHostEntry) = update { data ->
        data.copy(
            knownHosts = data.knownHosts.filterNot { it.hostKeyId == entry.hostKeyId } + entry,
        )
    }

    /** A null [algorithm] removes every key of the host. */
    override suspend fun remove(hostKeyId: String, algorithm: String?) = update { data ->
        data.copy(
            knownHosts = data.knownHosts.filterNot {
                it.hostKeyId == hostKeyId && (algorithm == null || it.algorithm == algorithm)
            },
        )
    }

    /** Removes every trusted host key in a single atomic vault write. */
    suspend fun clearKnownHosts() = update { data ->
        data.copy(knownHosts = emptyList())
    }

    override val isUnlocked: Boolean get() = state.value is VaultState.Unlocked

    /** Null when there is no such host, or the vault is locked. */
    override fun findHost(hostId: String): HostProfile? = dataOrNull()?.hosts?.firstOrNull { it.id == hostId }

    /** Null when there is no such key, or the vault is locked. */
    override fun findKey(keyId: String): SshKeyRecord? = dataOrNull()?.keys?.firstOrNull { it.id == keyId }

    private fun dataOrNull(): VaultData? = (state.value as? VaultState.Unlocked)?.data

    private fun requireData(): VaultData = dataOrNull() ?: throw VaultLockedException()

    private suspend fun update(transform: (VaultData) -> VaultData) {
        fileMutex.withLock {
            val (seenLockCount, current) = synchronized(stateGuard) { lockCount to requireData() }
            val changed = withContext(ioDispatcher) {
                transform(current).takeUnless { it == current }
            } ?: return
            // Not cancellable in between: memory must not fall behind the file, or the next
            // change would write the old data back.
            withContext(ioDispatcher + NonCancellable) {
                persist(changed)
                publish(seenLockCount, VaultState.Unlocked(changed))
            }
        }
    }

    /** Shows [next] unless [lock] was called since [seenLockCount] was read. */
    private fun publish(seenLockCount: Int, next: VaultState) {
        synchronized(stateGuard) {
            if (lockCount == seenLockCount) mutableState.value = next
        }
    }

    private fun read(): VaultState {
        // Left by a process that died while writing; never the only copy of anything saved.
        tempFile().delete()
        if (!vaultFile.exists()) return VaultState.Unlocked(VaultData())
        return try {
            val plaintextBytes = cipher.decrypt(vaultFile.readBytes())
            val plaintext = try {
                plaintextBytes.decodeToString()
            } finally {
                plaintextBytes.fill(0)
            }
            val header = versionJson.decodeFromString<VaultVersionHeader>(plaintext)
            if (header.version > VaultData.CURRENT_VERSION) {
                VaultState.Error("The vault was written by a newer version of the app")
            } else {
                VaultState.Unlocked(json.decodeFromString<VaultData>(plaintext))
            }
        } catch (e: IOException) {
            VaultState.Error("Couldn't read the vault file: ${e.message}")
        } catch (e: VaultCryptoException) {
            VaultState.Error(e.message ?: "Couldn't decrypt the vault")
        } catch (_: IllegalArgumentException) {
            // SerializationException is one; its message quotes the decrypted JSON, so it stays out.
            VaultState.Error("The vault contents are damaged")
        }
    }

    private fun persist(data: VaultData) {
        val plaintextBytes = json.encodeToString(data).encodeToByteArray()
        try {
            val encrypted = cipher.encrypt(plaintextBytes)
            // When cipher returns a distinct buffer (all real ciphers), wipe plaintext before disk I/O.
            if (encrypted !== plaintextBytes) plaintextBytes.fill(0)
            val temp = tempFile()
            temp.parentFile?.let { Files.createDirectories(it.toPath()) }
            try {
                FileOutputStream(temp).use { out ->
                    out.write(encrypted)
                    out.fd.sync()
                }
                replaceVaultFile(temp.toPath(), vaultFile.toPath())
            } finally {
                // Already gone after a move.
                temp.delete()
            }
        } finally {
            plaintextBytes.fill(0)
        }
    }

    private fun tempFile() = File(vaultFile.path + ".tmp")

    private companion object {
        val defaultJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        /** Replaces the item with the same key in place, or appends. */
        inline fun <T, K> List<T>.upsert(item: T, key: (T) -> K): List<T> {
            val index = indexOfFirst { key(it) == key(item) }
            return if (index < 0) this + item else toMutableList().also { it[index] = item }
        }

        /** Replaces items with the same key in place (last wins on duplicates), or appends. */
        inline fun <T, K> List<T>.upsertAll(items: List<T>, key: (T) -> K): List<T> {
            if (items.isEmpty()) return this
            val merged = LinkedHashMap<K, T>(size + items.size)
            for (existing in this) merged[key(existing)] = existing
            for (item in items) merged[key(item)] = item
            return merged.values.toList()
        }
    }
}

@Serializable
private data class VaultVersionHeader(val version: Int = VaultData.CURRENT_VERSION)

/**
 * Replaces [target] with already-synced [temp] and best-effort fsyncs the parent directory.
 * On filesystems without `ATOMIC_MOVE`, falls back to `Files.move(..., REPLACE_EXISTING)` +
 * target fsync rather than a non-atomic `Files.copy`.
 */
internal fun replaceVaultFile(
    temp: Path,
    target: Path,
    move: (Path, Path, Array<out CopyOption>) -> Unit = { src, dst, options -> Files.move(src, dst, *options) },
    syncFile: (Path) -> Unit = { path ->
        FileChannel.open(path, StandardOpenOption.WRITE).use { it.force(true) }
    },
    syncDirectory: (Path) -> Unit = { dir ->
        runCatching {
            FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) }
        }
    },
) {
    try {
        move(temp, target, arrayOf(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING))
    } catch (_: AtomicMoveNotSupportedException) {
        move(temp, target, arrayOf(StandardCopyOption.REPLACE_EXISTING))
        syncFile(target)
    }
    target.toAbsolutePath().parent?.let(syncDirectory)
}
