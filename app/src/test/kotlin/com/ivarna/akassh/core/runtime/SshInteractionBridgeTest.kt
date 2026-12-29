package com.ivarna.akassh.core.runtime

import com.ivarna.akassh.core.ssh.HostKeyPrompt
import com.ivarna.akassh.core.ssh.KeyboardInteractiveField
import com.ivarna.akassh.ui.components.formatKeyboardInteractiveTarget
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SshInteractionBridgeTest {

    private val bridge = SshInteractionBridge()
    private val newHost = HostKeyPrompt.NewHost("web:22", "ssh-ed25519", "SHA256:abc")

    private inline fun <reified T : PendingSshPrompt> TestScope.pending(): T {
        testScheduler.runCurrent()
        return bridge.pendingPrompt.value as T
    }

    @Test
    fun `a host key prompt gets the answer and goes away`() = runTest {
        for (isTrusted in listOf(true, false)) {
            val answer = async { bridge.confirmHostKey(newHost) }
            val prompt = pending<PendingSshPrompt.HostKey>()
            assertEquals(newHost, prompt.prompt)

            prompt.respond(isTrusted)

            assertEquals(isTrusted, answer.await())
            assertNull(bridge.pendingPrompt.value)
        }
    }

    @Test
    fun `password and passphrase prompts return what was typed, or null when dismissed`() = runTest {
        val password = async { bridge.promptPassword("Web", "akane") }
        pending<PendingSshPrompt.Password>().run {
            assertEquals("Web" to "akane", hostLabel to username)
            respond("secret")
        }
        assertEquals("secret", password.await())

        val passphrase = async { bridge.promptPassphrase("laptop") }
        pending<PendingSshPrompt.Passphrase>().run {
            assertEquals("laptop", keyName)
            respond(null)
        }
        assertNull(passphrase.await())
        assertNull(bridge.pendingPrompt.value)
    }

    @Test
    fun `keyboard interactive prompts pass on the fields and the answers`() = runTest {
        val fields = listOf(KeyboardInteractiveField("Code:", echo = true))
        val answers = async { bridge.promptKeyboardInteractive("2FA", "Enter the code", fields) }

        pending<PendingSshPrompt.KeyboardInteractive>().run {
            assertEquals(Triple("2FA", "Enter the code", fields), Triple(name, instruction, this.fields))
            respond(listOf("123456"))
        }

        assertEquals(listOf("123456"), answers.await())
    }

    @Test
    fun `keyboard interactive prompts preserve app-trusted host and username`() = runTest {
        val fields = listOf(KeyboardInteractiveField("Code:", echo = false))
        val answers = async {
            bridge.promptKeyboardInteractive("Bastion", "admin", "Prod", "Enter root password", fields)
        }

        pending<PendingSshPrompt.KeyboardInteractive>().run {
            assertEquals("Bastion", hostLabel)
            assertEquals("admin", username)
            assertEquals("Prod", name)
            assertEquals("Enter root password", instruction)
            assertEquals(fields, this.fields)
            respond(listOf("otp"))
        }

        assertEquals(listOf("otp"), answers.await())
        assertEquals("For admin@Bastion", formatKeyboardInteractiveTarget("Bastion", "admin"))
        assertEquals("For Bastion", formatKeyboardInteractiveTarget("Bastion", ""))
        assertEquals("For admin", formatKeyboardInteractiveTarget("", "admin"))
        assertNull(formatKeyboardInteractiveTarget("  ", ""))
    }

    @Test
    fun `parallel prompts are shown one after the other`() = runTest {
        val first = async { bridge.promptPassword("a", "akane") }
        val second = async { bridge.promptPassword("b", "akane") }

        val firstPrompt = pending<PendingSshPrompt.Password>()
        assertEquals("a", firstPrompt.hostLabel)
        firstPrompt.respond("1")

        val secondPrompt = pending<PendingSshPrompt.Password>()
        assertEquals("b", secondPrompt.hostLabel)
        // A second tap on the first dialog must not answer the next one.
        firstPrompt.respond("again")
        testScheduler.runCurrent()
        assertFalse(second.isCompleted)
        secondPrompt.respond("2")

        assertEquals("1" to "2", first.await() to second.await())
        assertNull(bridge.pendingPrompt.value)
    }

    @Test
    fun `asking the same again is a new prompt`() = runTest {
        val first = async { bridge.promptPassword("a", "akane") }
        val firstPrompt = pending<PendingSshPrompt.Password>()
        firstPrompt.respond("wrong")
        first.await()

        val second = async { bridge.promptPassword("a", "akane") }
        val secondPrompt = pending<PendingSshPrompt.Password>()

        assertNotEquals(firstPrompt, secondPrompt)
        secondPrompt.respond(null)
        second.await()
    }

    @Test
    fun `cancelling the connection takes its prompt away and lets the next one ask`() = runTest {
        val cancelled = launch { bridge.promptPassword("a", "akane") }
        val next = async { bridge.promptPassword("b", "akane") }
        val stale = pending<PendingSshPrompt.Password>()
        assertEquals("a", stale.hostLabel)

        cancelled.cancelAndJoin()

        val prompt = pending<PendingSshPrompt.Password>()
        assertEquals("b", prompt.hostLabel)
        stale.respond("ignored")
        prompt.respond("ok")
        assertEquals("ok", next.await())
    }

    @Test
    fun `cancelling the only connection leaves no prompt behind`() = runTest {
        val cancelled = launch { bridge.confirmHostKey(newHost) }
        assertTrue(pending<PendingSshPrompt>() is PendingSshPrompt.HostKey)

        cancelled.cancelAndJoin()

        assertNull(bridge.pendingPrompt.value)
    }

    @Test
    fun `a connection cancelled while it waits its turn never asks`() = runTest {
        val first = async { bridge.promptPassword("a", "akane") }
        val waiting = launch { bridge.promptPassword("b", "akane") }
        val prompt = pending<PendingSshPrompt.Password>()

        waiting.cancelAndJoin()

        assertEquals(prompt, bridge.pendingPrompt.value)
        prompt.respond("1")
        assertEquals("1", first.await())
        assertNull(bridge.pendingPrompt.value)
    }
}
