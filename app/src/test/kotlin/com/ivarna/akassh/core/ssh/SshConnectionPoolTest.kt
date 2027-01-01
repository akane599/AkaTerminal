package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.HostLookup
import com.ivarna.akassh.core.vault.HostProfile
import com.jcraft.jsch.Session
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@OptIn(ExperimentalCoroutinesApi::class)
class SshConnectionPoolTest {

    private val dialer = FakeDialer()
    private val manager = SshConnectionManager(dialer, ioDispatcher = Dispatchers.Unconfined)
    private val interaction = FakeInteraction()

    private val a = host("a")

    @Test
    fun sameHost_sharesOneConnectionUntilTheLastLeaseCloses() = runTest {
        val lookup = FakeLookup(a)
        val first = acquire(a, lookup)
        val second = acquire(a, lookup)
        assertEquals(listOf("a"), dialer.dialed)

        first.close()
        first.close()
        assertFalse(first.isConnected)
        assertTrue("closing one lease twice must not release the other", second.isConnected)

        second.close()
        assertEquals(listOf("a"), dialer.disconnected)

        acquire(a, lookup)
        assertEquals(listOf("a", "a"), dialer.dialed)
    }

    @Test
    fun simultaneousUsers_waitForOneConnection() = runTest(UnconfinedTestDispatcher()) {
        val lookup = FakeLookup(a, host("b"))
        val gate = CompletableDeferred<Unit>()
        dialer.beforeConnected = { if (it.id == "a") gate.await() }
        val first = async { acquire(a, lookup) }
        val second = async { acquire(a, lookup) }

        // Another host isn't held up by the slow one.
        assertTrue(acquire(host("b"), lookup).isConnected)

        gate.complete(Unit)
        assertTrue(first.await().isConnected && second.await().isConnected)
        assertEquals(1, dialer.dialed.count { it == "a" })
    }

    @Test
    fun cancelledConnection_leavesTheHostUsable() = runTest(UnconfinedTestDispatcher()) {
        val lookup = FakeLookup(a)
        dialer.beforeConnected = { CompletableDeferred<Unit>().await() }
        val stuck = async { acquire(a, lookup) }
        stuck.cancel()

        dialer.beforeConnected = {}
        assertTrue(acquire(a, lookup).isConnected)
    }

    @Test
    fun deadConnection_isReplaced() = runTest {
        val lookup = FakeLookup(a)
        val dead = acquire(a, lookup)
        dialer.links.single().isConnected = false

        val fresh = acquire(a, lookup)
        assertEquals(2, dialer.links.size)

        // The old lease must not take the new connection with it.
        dead.close()
        assertTrue(fresh.isConnected)
        assertTrue(acquire(a, lookup).isConnected)
        assertEquals(2, dialer.links.size)
    }

    @Test
    fun editedHost_getsANewConnection() = runTest {
        val lookup = FakeLookup(a)
        val old = acquire(a, lookup)
        val edited = a.copy(hostname = "new.example.com")
        lookup.hosts["a"] = edited

        acquire(edited, lookup)

        assertEquals(2, dialer.links.size)
        assertTrue(old.isConnected)
    }

    @Test
    fun unsavedHosts_areNotShared() = runTest {
        val quick = host("")
        acquire(quick, FakeLookup())
        acquire(quick, FakeLookup())
        acquire(host("temporary"), FakeLookup())
        acquire(host("temporary"), FakeLookup())

        assertEquals(4, dialer.links.size)
        manager.closeAll()
        assertTrue(dialer.links.none { it.isConnected })
    }

    @Test
    fun isolatedLease_hasAConnectionOfItsOwn() = runTest {
        val lookup = FakeLookup(a)
        val shell = acquire(a, lookup)
        val tunnel = acquire(a, lookup, isolated = true)
        val otherTunnel = acquire(a, lookup, isolated = true)
        assertEquals(3, dialer.links.size)

        tunnel.close()
        assertEquals(listOf(true, false, true), dialer.links.map { it.isConnected })
        assertTrue(shell.isConnected && otherTunnel.isConnected)

        // Nobody else gets to share it, and the shared one is still found.
        assertTrue(acquire(a, lookup).isConnected)
        assertEquals(3, dialer.links.size)

        manager.updateKeepAliveForAll(isInBackground = true, foregroundSeconds = 45, backgroundSeconds = 0)
        assertEquals(0, dialer.links.last().keepAlive)
        manager.closeAll()
        assertTrue(dialer.links.none { it.isConnected })
    }

    @Test
    fun isolatedLease_doesntShareItsJumpHostsEither() = runTest {
        val target = host("a", jump = "j")
        val lookup = FakeLookup(target, host("j"))
        val shell = acquire(target, lookup)

        acquire(target, lookup, isolated = true).close()

        assertEquals(listOf("j", "a", "j", "a"), dialer.dialed)
        assertEquals(listOf("a", "j"), dialer.disconnected)
        assertTrue(shell.isConnected)
    }

    @Test
    fun jumpChain_connectsInOrderAndClosesInReverse() = runTest {
        val target = host("a", jump = "b")
        val lookup = FakeLookup(target, host("b", jump = "c"), host("c"))

        val lease = acquire(target, lookup)
        assertEquals(listOf("c", "b", "a"), dialer.dialed)
        assertEquals(listOf(null, "c", "b"), dialer.links.map { it.via?.hostProfile?.id })

        lease.close()
        assertEquals(listOf("a", "b", "c"), dialer.disconnected)
    }

    @Test
    fun jumpHost_isSharedAndOutlivesOneOfItsTargets() = runTest {
        val a = host("a", jump = "j")
        val b = host("b", jump = "j")
        val lookup = FakeLookup(a, b, host("j"))
        val toA = acquire(a, lookup)
        val toB = acquire(b, lookup)
        assertEquals(listOf("j", "a", "b"), dialer.dialed)

        toA.close()
        assertEquals(listOf("a"), dialer.disconnected)
        toB.close()
        assertEquals(listOf("a", "b", "j"), dialer.disconnected)
    }

    @Test
    fun failedTarget_releasesTheJumpHost() = runTest {
        val target = host("a", jump = "j")
        dialer.beforeConnected = { if (it.id == "a") throw IOException("refused") }

        val failure = runCatching { acquire(target, FakeLookup(target, host("j"))) }.exceptionOrNull()

        assertEquals("refused", failure?.message)
        assertEquals(listOf("j"), dialer.disconnected)
    }

    @Test
    fun closeAll_disconnectsTargetsBeforeTheirJumpHosts() = runTest {
        val target = host("a", jump = "j")
        val lookup = FakeLookup(target, host("j"))
        val lease = acquire(target, lookup)

        manager.closeAll()
        lease.close()

        assertEquals(listOf("a", "j"), dialer.disconnected)
    }

    @Test
    fun closeAll_alsoStopsAConnectionInProgress() = runTest(UnconfinedTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        dialer.beforeConnected = { gate.await() }
        val connecting = async { runCatching { acquire(a, FakeLookup(a)) } }

        manager.closeAll()
        gate.complete(Unit)

        assertTrue(connecting.await().exceptionOrNull() is IOException)
        assertEquals(listOf("a"), dialer.disconnected)
    }

    @Test(timeout = 10_000)
    fun closeAll_stalledConnectionDoesNotBlockClosingHealthySessions() = runTest {
        val ioManager = SshConnectionManager(dialer, ioDispatcher = Dispatchers.IO)
        val lookup = FakeLookup(a, host("b"))
        val healthyDisconnected = CountDownLatch(1)
        val releaseStalled = CountDownLatch(1)
        val stalledAborted = CountDownLatch(1)

        val healthyLease = ioManager.acquire(a, lookup, interaction)
        val stalledLease = ioManager.acquire(host("b"), lookup, interaction)
        val healthyLink = dialer.links[0]
        val stalledLink = dialer.links[1]

        healthyLink.onBeforeDisconnect = { healthyDisconnected.countDown() }
        stalledLink.onBeforeDisconnect = { releaseStalled.await(5, TimeUnit.SECONDS) }
        stalledLink.onAbort = {
            stalledAborted.countDown()
            releaseStalled.countDown()
        }

        // `b` is last in `live` so sequential reverse teardown hits `b` before `a`.
        ioManager.closeAll()

        assertTrue(
            "healthy session must disconnect promptly even while another session's disconnect blocks",
            healthyDisconnected.await(500, TimeUnit.MILLISECONDS),
        )
        assertTrue(
            "stalled session must fall back to abort()",
            stalledAborted.await(5, TimeUnit.SECONDS),
        )
        assertFalse(healthyLease.isConnected)
        assertFalse(stalledLease.isConnected)
    }

    @Test(timeout = 10_000)
    fun release_stalledDisconnect_abortsWithinTimeout_andReleasesProxyJumpParent() = runTest {
        val ioManager = SshConnectionManager(dialer, ioDispatcher = Dispatchers.IO, closeTimeoutMs = 150L)
        val target = host("a", jump = "j")
        val lookup = FakeLookup(target, host("j"))
        val releaseStalled = CountDownLatch(1)
        val targetAborted = CountDownLatch(1)
        val bastionDisconnected = CountDownLatch(1)

        val lease = ioManager.acquire(target, lookup, interaction)
        val bastionLink = dialer.links[0]
        val targetLink = dialer.links[1]
        bastionLink.onBeforeDisconnect = { bastionDisconnected.countDown() }
        targetLink.onBeforeDisconnect = { releaseStalled.await(5, TimeUnit.SECONDS) }
        targetLink.onAbort = {
            targetAborted.countDown()
            releaseStalled.countDown()
        }

        lease.close()

        assertTrue("stalled release() must abort target link after closeTimeoutMs", targetAborted.await(2, TimeUnit.SECONDS))
        assertTrue("ProxyJump parent lease must be released once target teardown completes", bastionDisconnected.await(2, TimeUnit.SECONDS))

        // Orphan link rejected by register() after closeAll() must also abort on stalled disconnect.
        val dialer2 = FakeDialer()
        val ioManager2 = SshConnectionManager(dialer2, ioDispatcher = Dispatchers.IO, closeTimeoutMs = 150L)
        val dialStarted = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val orphanRelease = CountDownLatch(1)
        val orphanAborted = CountDownLatch(1)
        dialer2.beforeConnected = {
            dialStarted.complete(Unit)
            gate.await()
        }
        dialer2.onLinkCreated = { link ->
            link.onBeforeDisconnect = { orphanRelease.await(5, TimeUnit.SECONDS) }
            link.onAbort = {
                orphanAborted.countDown()
                orphanRelease.countDown()
            }
        }
        val connecting = async(Dispatchers.IO) { runCatching { ioManager2.acquire(a, FakeLookup(a), interaction) } }
        dialStarted.await()
        ioManager2.closeAll()
        gate.complete(Unit)

        assertTrue(connecting.await().exceptionOrNull() is IOException)
        assertTrue("stalled orphan link disconnect must abort after closeTimeoutMs", orphanAborted.await(2, TimeUnit.SECONDS))
    }

    @Test(timeout = 10_000)
    fun acquire_suspendedAcrossCloseAll_doesNotReusePostCloseConnection() = runTest {
        val unconfinedManager = SshConnectionManager(dialer, ioDispatcher = Dispatchers.Unconfined)
        val c = host("c")
        val b = host("b", jump = "c")
        val target = host("a", jump = "b")
        val lookup = FakeLookup(target, b, c)

        val bDialStarted = CompletableDeferred<Unit>()
        val allowBDial = CompletableDeferred<Unit>()
        val pausedBetweenHops = CountDownLatch(1)
        val allowPreCloseToContinue = CountDownLatch(1)
        val cCount = java.util.concurrent.atomic.AtomicInteger(0)

        dialer.beforeConnected = { profile ->
            if (profile.id == "b" && bDialStarted.complete(Unit)) {
                allowBDial.await()
            }
        }
        dialer.onLinkCreated = { link ->
            if (link.profile.id == "c" && cCount.incrementAndGet() == 2) {
                // Runs synchronously in connect("b")'s finally (after withConnectLock("b") releases)
                // when preClose reuses b1 and releases its orphaned c2 parent lease.
                link.onBeforeDisconnect = {
                    pausedBetweenHops.countDown()
                    allowPreCloseToContinue.await(5, TimeUnit.SECONDS)
                }
            }
        }

        // setupB creates c1 and holds connectLocks["b"] while dialing b1.
        val setupB = async(Dispatchers.IO) { unconfinedManager.acquire(b, lookup, interaction) }
        bDialStarted.await()
        // Mark c1 disconnected so preClose dials a separate c2, then queues behind setupB on connectLocks["b"].
        dialer.links.single { it.profile.id == "c" }.isConnected = false

        val preClose = async(Dispatchers.IO) {
            runCatching { unconfinedManager.acquire(target, lookup, interaction) }
        }
        // Wait until preClose has created c2 and queued on connectLocks["b"].
        while (cCount.get() < 2) Thread.sleep(1)

        // Release setupB: b1 enters pool["b"], preClose reuses b1, releases connectLocks["b"],
        // and pauses in c2.onBeforeDisconnect with zero connectLocks held right before connect("a").
        allowBDial.complete(Unit)
        val setupBLease = setupB.await()
        assertTrue(pausedBetweenHops.await(5, TimeUnit.SECONDS))

        // closeAll() runs, then a post-closeAll acquire() populates pool["a"].
        unconfinedManager.closeAll()
        val postCloseLease = unconfinedManager.acquire(target, lookup, interaction)
        assertTrue(postCloseLease.isConnected)

        allowPreCloseToContinue.countDown()
        val preCloseResult = preClose.await()

        assertTrue(
            "pre-closeAll acquire() must fail instead of reusing post-closeAll connection, got: $preCloseResult",
            preCloseResult.exceptionOrNull() is IOException,
        )
        assertTrue(postCloseLease.isConnected)
        setupBLease.close()
        postCloseLease.close()
        unconfinedManager.closeAll()
    }

    @Test
    fun keepAlive_followsTheAppAndTheHostOverride() = runTest {
        val eager = host("b", keepAlive = 10)
        val lookup = FakeLookup(a, eager)
        acquire(a, lookup)
        acquire(eager, lookup)
        val (linkA, linkB) = dialer.links

        manager.updateKeepAliveForAll(isInBackground = true, foregroundSeconds = 45, backgroundSeconds = 0)
        assertEquals(listOf(0, 0), listOf(linkA.keepAlive, linkB.keepAlive))
        assertEquals(0, linkA.probes)

        manager.updateKeepAliveForAll(isInBackground = false, foregroundSeconds = 45, backgroundSeconds = 0)
        assertEquals(listOf(45, 10), listOf(linkA.keepAlive, linkB.keepAlive))
        assertEquals("a reader without a timeout has to be woken", 1, linkA.probes)
    }

    @Test
    fun keepAlive_reachesAConnectionInProgress() = runTest(UnconfinedTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        dialer.beforeConnected = { gate.await() }
        val connecting = async { acquire(a, FakeLookup(a)) }

        manager.updateKeepAliveForAll(isInBackground = true, foregroundSeconds = 45, backgroundSeconds = 0)
        gate.complete(Unit)
        connecting.await()

        assertEquals(0, dialer.links.single().keepAlive)
    }

    /** Automatic tunnels start one after another with the options of the first. */
    @Test
    fun connectionStartedWithOldOptions_getsTheCurrentPolicy() = runTest(UnconfinedTestDispatcher()) {
        val old = SshConnectOptions(foregroundKeepAliveSeconds = 45, isInBackground = false, isolated = true)
        manager.updateKeepAliveForAll(isInBackground = true, foregroundSeconds = 45, backgroundSeconds = 0)

        manager.acquire(a, FakeLookup(a), interaction, old)
        assertEquals(0, dialer.links.last().keepAlive)

        manager.updateKeepAliveForAll(isInBackground = false, foregroundSeconds = 45, backgroundSeconds = 0)
        manager.acquire(a, FakeLookup(a), interaction, old.copy(isInBackground = true))
        assertEquals(45, dialer.links.last().keepAlive)
    }

    @Test(timeout = 10_000)
    fun keepAlive_staleRegisterPolicyCannotOverwriteNewerUpdateKeepAliveForAll() = runTest {
        val ioManager = SshConnectionManager(dialer, ioDispatcher = Dispatchers.IO)
        val gate = CompletableDeferred<Unit>()
        val dialStarted = CompletableDeferred<Unit>()
        val triggered = AtomicBoolean(false)
        val updaterThread = AtomicReference<Thread?>()
        dialer.beforeConnected = {
            dialStarted.complete(Unit)
            gate.await()
        }
        dialer.onLinkCreated = { link ->
            link.onBeforeSetKeepAlive = { seconds ->
                if (seconds == 0 && triggered.compareAndSet(false, true)) {
                    updaterThread.set(
                        thread {
                            ioManager.updateKeepAliveForAll(
                                isInBackground = false,
                                foregroundSeconds = 45,
                                backgroundSeconds = 0,
                            )
                        },
                    )
                    Thread.sleep(80)
                }
            }
        }

        val connecting = async(Dispatchers.IO) { ioManager.acquire(a, FakeLookup(a), interaction) }
        dialStarted.await()
        ioManager.updateKeepAliveForAll(isInBackground = true, foregroundSeconds = 45, backgroundSeconds = 0)
        gate.complete(Unit)
        val lease = connecting.await()
        updaterThread.get()?.join(5_000)

        val link = dialer.links.single()
        assertEquals("newer foreground policy must win over stale register snapshot", 45, link.keepAlive)
        lease.close()
        ioManager.closeAll()
    }

    @Test
    fun unansweredProbe_cutsTheConnectionOff() = runTest {
        var detected = 0
        val manager = managerOn(testScheduler) { detected++ }
        val lookup = FakeLookup(a, host("b"))
        val dead = manager.acquire(a, lookup, interaction)
        val alive = manager.acquire(host("b"), lookup, interaction)
        val (deadLink, aliveLink) = dialer.links
        deadLink.answersProbes = false
        manager.returnToForeground()

        advanceTimeBy(9_999)
        assertTrue(dead.isConnected)
        assertEquals(1, deadLink.probes)
        advanceTimeBy(2)

        assertFalse(dead.isConnected)
        assertEquals("without a goodbye, which could block", 1, deadLink.aborts)
        assertTrue(alive.isConnected)
        assertEquals(0, aliveLink.aborts)
        assertEquals(1, detected)
        assertTrue(manager.acquire(a, lookup, interaction).isConnected)
        assertEquals(3, dialer.links.size)
    }

    /** The reader still waits with the longer background timeout, which a new one doesn't shorten. */
    @Test
    fun unansweredProbe_afterALongerBackgroundInterval_cutsTheConnectionOff() = runTest {
        var detected = 0
        val manager = managerOn(testScheduler) { detected++ }
        val dead = manager.acquire(a, FakeLookup(a), interaction)
        val link = dialer.links.single()
        link.answersProbes = false
        manager.updateKeepAliveForAll(isInBackground = true, foregroundSeconds = 45, backgroundSeconds = 60)
        manager.updateKeepAliveForAll(isInBackground = false, foregroundSeconds = 45, backgroundSeconds = 60)

        advanceTimeBy(10_001)

        assertEquals(1, link.probes)
        assertFalse(dead.isConnected)
        assertEquals(1, detected)
    }

    @Test
    fun connectionEndedByTheServer_isReportedInTheBackground() = runTest {
        var lost = 0
        val manager = SshConnectionManager(
            dialer,
            StandardTestDispatcher(testScheduler),
            onConnectionLost = { lost++ },
        )
        val lease = manager.acquire(a, FakeLookup(a), interaction)
        val link = dialer.links.single()

        link.endByItself()
        assertEquals("not on the thread that ended it", 0, lost)
        testScheduler.runCurrent()
        assertEquals(1, lost)
        assertFalse(lease.isConnected)
    }

    @Test
    fun unansweredProbe_isNoProofWhileTheReaderIsBusy_orInTheBackground() = runTest {
        val manager = managerOn(testScheduler)
        val lookup = FakeLookup(a)
        val lease = manager.acquire(a, lookup, interaction)
        val link = dialer.links.single()
        link.answersProbes = false

        link.isAwaitingData = false
        manager.returnToForeground()
        advanceTimeBy(20_000)
        assertTrue(lease.isConnected)

        link.isAwaitingData = true
        manager.returnToForeground()
        advanceTimeBy(5_000)
        manager.updateKeepAliveForAll(isInBackground = true, foregroundSeconds = 45, backgroundSeconds = 0)
        advanceTimeBy(20_000)
        assertTrue(lease.isConnected)
    }

    private fun managerOn(scheduler: TestCoroutineScheduler, onDead: () -> Unit = {}) =
        SshConnectionManager(dialer, StandardTestDispatcher(scheduler), onDead)

    private fun SshConnectionManager.returnToForeground() {
        updateKeepAliveForAll(isInBackground = true, foregroundSeconds = 45, backgroundSeconds = 0)
        updateKeepAliveForAll(isInBackground = false, foregroundSeconds = 45, backgroundSeconds = 0)
    }

    @Test
    fun boundedOutput_dropsTheExcess() {
        val output = BoundedOutput(4)
        output.write("abc".toByteArray())
        output.write("def".toByteArray())
        output.write('g'.code)

        assertEquals("abcd", output.text())
    }

    @Test
    fun poolAndLease_stripPlaintextSecretsAfterDialing() = runTest {
        val jump = host("j").copy(password = "jump-secret", startupCommand = "export J=1")
        val target = host("a", jump = "j").copy(password = "target-secret", startupCommand = "export T=1")
        val lookup = FakeLookup(target, jump)

        val lease = acquire(target, lookup)
        val reused = acquire(target, lookup)

        // Dialer received the live credentials during dialing.
        assertEquals(listOf("jump-secret", "target-secret"), dialer.dialedProfiles.map { it.password })

        // Leases and jump leases must only expose redacted metadata.
        assertNull(lease.hostProfile.password)
        assertEquals("", lease.hostProfile.startupCommand)
        assertNull(reused.hostProfile.password)
        assertEquals("", reused.hostProfile.startupCommand)
        val jumpVia = dialer.links.last().via
        assertNull(jumpVia?.hostProfile?.password)
        assertEquals("", jumpVia?.hostProfile?.startupCommand)

        // Internal pool/live structures must not retain plaintext secrets.
        val retainedProfiles = collectHostProfiles(manager)
        assertTrue("Expected pooled HostProfile metadata", retainedProfiles.isNotEmpty())
        assertTrue(
            "Pool must not retain plaintext password or startupCommand: $retainedProfiles",
            retainedProfiles.all { it.password == null && it.startupCommand.isEmpty() },
        )

        reused.close()
        lease.close()
    }

    private fun collectHostProfiles(root: Any): List<HostProfile> {
        val found = mutableListOf<HostProfile>()
        val visited = java.util.IdentityHashMap<Any, Boolean>()
        val queue = ArrayDeque<Any>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (visited.put(current, true) != null) continue
            when (current) {
                is HostProfile -> found += current
                is Map<*, *> -> current.values.filterNotNull().forEach(queue::add)
                is Iterable<*> -> current.filterNotNull().forEach(queue::add)
                else -> {
                    val clsName = current.javaClass.name
                    if (!clsName.startsWith("com.ivarna.akassh.core.ssh.SshConnectionManager")) continue
                    var cls: Class<*>? = current.javaClass
                    while (cls != null && cls.name.startsWith("com.ivarna.akassh.")) {
                        for (field in cls.declaredFields) {
                            if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                            field.isAccessible = true
                            field.get(current)?.let(queue::add)
                        }
                        cls = cls.superclass
                    }
                }
            }
        }
        return found
    }

    @Test
    fun connectLocks_evictsIdleEntriesAfterConnectCompletesOrFails() = runTest {
        val hosts = (1..20).map { host("h$it") }
        val failingHost = host("fail")
        val lookup = FakeLookup(*(hosts + failingHost).toTypedArray())

        for (h in hosts) {
            val lease = acquire(h, lookup)
            lease.close()
        }

        dialer.beforeConnected = { if (it.id == "fail") throw IOException("refused") }
        try {
            acquire(failingHost, lookup)
            org.junit.Assert.fail("Expected failing dial to throw")
        } catch (_: IOException) {
        } finally {
            dialer.beforeConnected = {}
        }

        // Concurrent acquires for the same host still serialize on one lock and evict when all waiters exit.
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        dialer.beforeConnected = {
            started.complete(Unit)
            gate.await()
        }
        val first = async { acquire(a, FakeLookup(a)) }
        started.await()
        val second = async { acquire(a, FakeLookup(a)) }
        val cancelledWaiter = async { acquire(a, FakeLookup(a)) }
        testScheduler.runCurrent()
        cancelledWaiter.cancel()
        gate.complete(Unit)
        val lease1 = first.await()
        val lease2 = second.await()
        assertEquals(listOf("a"), dialer.dialed.filter { it == "a" })
        lease1.close()
        lease2.close()
        dialer.beforeConnected = {}

        val field = SshConnectionManager::class.java.getDeclaredField("connectLocks").apply {
            isAccessible = true
        }
        val lockMap = field.get(manager) as Map<*, *>
        assertEquals("Idle connectLocks entries should be evicted", 0, lockMap.size)
    }

    @Test
    fun closedLease_cannotOpenChannelsOrForwardsOnSharedSession() = runTest {
        assertTrue(
            "SshSessionLease must not expose raw JSch Session getter",
            SshSessionLease::class.java.methods.none { it.name == "getSession" },
        )

        val sharedSession = com.jcraft.jsch.JSch().getSession("akane", "127.0.0.1", 22)
        Session::class.java.getDeclaredField("isConnected").apply {
            isAccessible = true
            setBoolean(sharedSession, true)
        }
        dialer.onLinkCreated = { it.customSession = sharedSession }

        val lookup = FakeLookup(a)
        val lease1 = acquire(a, lookup)
        val lease2 = acquire(a, lookup)
        assertTrue(lease1.isConnected && lease2.isConnected)

        lease1.close()
        assertFalse(lease1.isConnected)
        assertTrue("closing lease1 must keep lease2 alive on shared session", lease2.isConnected)

        val openChannelErr = runCatching { lease1.openChannel("sftp") }.exceptionOrNull()
        assertTrue("closed lease openChannel must fail with IOException", openChannelErr is IOException)
        assertEquals("SSH lease is closed", openChannelErr?.message)

        val directTcpErr = runCatching { lease1.openDirectTcpIp("127.0.0.1", 80, 1_000) }.exceptionOrNull()
        assertTrue("closed lease openDirectTcpIp must fail with IOException", directTcpErr is IOException)
        assertEquals("SSH lease is closed", directTcpErr?.message)

        val fwdLErr = runCatching { lease1.setPortForwardingL("127.0.0.1", 0, "127.0.0.1", 80) }.exceptionOrNull()
        assertTrue("closed lease setPortForwardingL must fail with IOException", fwdLErr is IOException)
        assertEquals("SSH lease is closed", fwdLErr?.message)

        val delLErr = runCatching { lease1.delPortForwardingL("127.0.0.1", 8080) }.exceptionOrNull()
        assertTrue("closed lease delPortForwardingL must fail with IOException", delLErr is IOException)
        assertEquals("SSH lease is closed", delLErr?.message)

        val fwdRErr = runCatching { lease1.setPortForwardingR(null, 8080, "127.0.0.1", 80) }.exceptionOrNull()
        assertTrue("closed lease setPortForwardingR must fail with IOException", fwdRErr is IOException)
        assertEquals("SSH lease is closed", fwdRErr?.message)

        val delRErr = runCatching { lease1.delPortForwardingR(null, 8080) }.exceptionOrNull()
        assertTrue("closed lease delPortForwardingR must fail with IOException", delRErr is IOException)
        assertEquals("SSH lease is closed", delRErr?.message)

        // Meanwhile lease2 can still open channels on the live shared session.
        val liveChannel = lease2.openChannel("sftp")
        assertTrue(liveChannel is com.jcraft.jsch.ChannelSftp)
        liveChannel.disconnect()
        lease2.close()
    }

    @Test
    fun editedJumpHost_dialsNewRoute_andDeadTargetReusesLiveJumpHost() = runTest {
        val jump = host("j")
        val target = host("a", jump = "j")
        val lookup = FakeLookup(target, jump)

        val firstLease = acquire(target, lookup)
        assertEquals(listOf("j", "a"), dialer.dialed)
        val firstJumpLink = dialer.links[0]
        val firstTargetLink = dialer.links[1]

        // Dead target with live jump host must reuse the live jump host and only redial target.
        firstTargetLink.isConnected = false
        val secondLease = acquire(target, lookup)
        assertEquals(listOf("j", "a", "a"), dialer.dialed)
        assertTrue(firstJumpLink.isConnected)
        assertTrue(secondLease.isConnected)

        // Editing the jump host changes the route of target, superseding the pooled target without closing live leases.
        val editedJump = jump.copy(hostname = "jump2.example.com")
        lookup.hosts["j"] = editedJump
        val thirdLease = acquire(target, lookup)
        assertEquals(listOf("j", "a", "a", "j", "a"), dialer.dialed)
        assertTrue(secondLease.isConnected)
        assertTrue(thirdLease.isConnected)

        firstLease.close()
        secondLease.close()
        thirdLease.close()
        assertTrue(dialer.links.none { it.isConnected })
    }

    @Test
    fun lease_setKeepAliveSeconds_appliesWhileOpen_andIsIgnoredAfterClose() = runTest {
        val lookup = FakeLookup(a)
        val lease1 = acquire(a, lookup)
        val lease2 = acquire(a, lookup)
        val link = dialer.links.single()

        lease1.setKeepAliveSeconds(0)
        assertEquals(0, link.keepAlive)
        assertEquals(0, link.probes)

        lease1.setKeepAliveSeconds(30)
        assertEquals(30, link.keepAlive)
        assertEquals("transitioning from 0 to positive must trigger a probe", 1, link.probes)

        lease1.close()
        lease1.setKeepAliveSeconds(5)
        assertEquals("closed lease must not alter shared connection keepalive", 30, link.keepAlive)
        assertTrue(lease2.isConnected)

        lease2.close()
    }

    @Test
    fun resolveJumpChain_lockedVaultMessage_andCloseAllOnEmptyManager() = runTest {
        val target = host("a", jump = "j")
        val lockedLookup = object : HostLookup {
            override val isUnlocked = false
            override fun findHost(id: String): HostProfile? = null
            override fun findKey(id: String) = null
        }
        val lockedError = runCatching { resolveJumpChain(target, lockedLookup) }.exceptionOrNull()
        assertTrue(lockedError is IllegalArgumentException)
        assertTrue(lockedError?.message.orEmpty().contains("Unlock the vault"))

        val unlockedError = runCatching { resolveJumpChain(target, FakeLookup(target)) }.exceptionOrNull()
        assertTrue(unlockedError is IllegalArgumentException)
        assertTrue(unlockedError?.message.orEmpty().contains("no longer exists"))

        // closeAll() on an empty manager is a safe no-op and does not break subsequent acquires.
        manager.closeAll()
        val lease = acquire(a, FakeLookup(a))
        assertTrue(lease.isConnected)
        lease.close()
    }

    private suspend fun acquire(profile: HostProfile, lookup: HostLookup, isolated: Boolean = false) =
        manager.acquire(profile, lookup, interaction, SshConnectOptions(isolated = isolated))

    private class FakeDialer : SshDialer {
        val dialed = mutableListOf<String>()
        val dialedProfiles = mutableListOf<HostProfile>()
        val disconnected = mutableListOf<String>()
        val links = mutableListOf<FakeLink>()
        var beforeConnected: suspend (HostProfile) -> Unit = {}
        var onLinkCreated: (FakeLink) -> Unit = {}

        override suspend fun dial(
            profile: HostProfile,
            lookup: HostLookup,
            interaction: SshInteraction,
            options: SshConnectOptions,
            via: SshSessionLease?,
        ): SshLink {
            dialed += profile.id
            dialedProfiles += profile
            beforeConnected(profile)
            val keepAlive = options.effectiveKeepAliveSeconds(profile.keepAliveSeconds)
            return FakeLink(profile, via, keepAlive) { disconnected += profile.id }.also {
                onLinkCreated(it)
                links += it
            }
        }
    }

    private class FakeLink(
        val profile: HostProfile,
        val via: SshSessionLease?,
        @Volatile var keepAlive: Int,
        private val onDisconnect: () -> Unit,
    ) : SshLink {
        @Volatile var probes = 0
        @Volatile var aborts = 0
        var answersProbes = true
        var onBeforeSetKeepAlive: (Int) -> Unit = {}
        var onBeforeDisconnect: () -> Unit = {}
        var onAbort: () -> Unit = {}
        var customSession: Session? = null
        private var onLost: () -> Unit = {}

        fun endByItself() {
            isConnected = false
            onLost()
        }

        override fun setOnLost(listener: () -> Unit) {
            onLost = listener
        }

        override var lastReadAtNanos = System.nanoTime()
        override var isAwaitingData = true

        override val session: Session get() = customSession ?: error("No real session")
        override val remoteAddress = "192.0.2.1"
        @Volatile override var isConnected = true

        override fun setKeepAliveSeconds(seconds: Int): Boolean {
            onBeforeSetKeepAlive(seconds)
            val old = keepAlive
            keepAlive = seconds
            return seconds > 0 && (old == 0 || seconds < old)
        }

        override fun probe() {
            probes++
            if (answersProbes) lastReadAtNanos = System.nanoTime()
        }

        override fun disconnect() {
            onBeforeDisconnect()
            if (isConnected) onDisconnect()
            isConnected = false
        }

        override fun abort() {
            aborts++
            isConnected = false
            onAbort()
        }
    }
}
