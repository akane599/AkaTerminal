package com.ivarna.akassh.core.runtime

import com.ivarna.akassh.core.ssh.HostKeyPrompt
import com.ivarna.akassh.core.ssh.KeyboardInteractiveField
import com.ivarna.akassh.core.ssh.SshInteraction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A question a connection is waiting on. Answer it through `respond`, from any thread; only the first
 * answer counts, and one that comes after the connection was given up is ignored.
 */
sealed interface PendingSshPrompt {
    /** True trusts the key and saves it. */
    data class HostKey(val prompt: HostKeyPrompt, val respond: (Boolean) -> Unit) : PendingSshPrompt

    /** Null cancels, as in the prompts below. */
    data class Password(
        val hostLabel: String,
        val username: String,
        val respond: (String?) -> Unit,
    ) : PendingSshPrompt

    data class Passphrase(val keyName: String, val respond: (String?) -> Unit) : PendingSshPrompt

    /** Takes one answer per field. */
    data class KeyboardInteractive(
        val name: String,
        val instruction: String,
        val fields: List<KeyboardInteractiveField>,
        val respond: (List<String>?) -> Unit,
        val hostLabel: String = "",
        val username: String = "",
    ) : PendingSshPrompt
}

/**
 * Shows the questions of all connections to the UI, one at a time.
 *
 * Every prompt is a new, unequal object, also when the same question is asked again. The UI has to key
 * what was typed to it, as one prompt may follow another without a null in between being seen.
 */
class SshInteractionBridge : SshInteraction {

    private val mutex = Mutex()
    private val _pendingPrompt = MutableStateFlow<PendingSshPrompt?>(null)

    /** Null while there is nothing to ask, and again once the connection that asked is given up. */
    val pendingPrompt: StateFlow<PendingSshPrompt?> = _pendingPrompt.asStateFlow()

    override suspend fun confirmHostKey(prompt: HostKeyPrompt): Boolean =
        ask { respond -> PendingSshPrompt.HostKey(prompt, respond) }

    override suspend fun promptPassword(hostLabel: String, username: String): String? =
        ask { respond -> PendingSshPrompt.Password(hostLabel, username, respond) }

    override suspend fun promptPassphrase(keyName: String): String? =
        ask { respond -> PendingSshPrompt.Passphrase(keyName, respond) }

    override suspend fun promptKeyboardInteractive(
        name: String,
        instruction: String,
        fields: List<KeyboardInteractiveField>,
    ): List<String>? = promptKeyboardInteractive("", "", name, instruction, fields)

    override suspend fun promptKeyboardInteractive(
        hostLabel: String,
        username: String,
        name: String,
        instruction: String,
        fields: List<KeyboardInteractiveField>,
    ): List<String>? = ask { respond ->
        PendingSshPrompt.KeyboardInteractive(
            name = name,
            instruction = instruction,
            fields = fields,
            respond = respond,
            hostLabel = hostLabel,
            username = username,
        )
    }

    private suspend fun <T> ask(prompt: (respond: (T) -> Unit) -> PendingSshPrompt): T = mutex.withLock {
        val answer = CompletableDeferred<T>()
        try {
            _pendingPrompt.value = prompt { answer.complete(it) }
            answer.await()
        } finally {
            // Also when cancelled. Before the lock is released, so it can't hit the next prompt.
            _pendingPrompt.value = null
        }
    }
}
