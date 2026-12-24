package com.ivarna.akassh.core.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ProxyJumpChainTest {

    @Test
    fun withoutAJump_isTheHostItself() {
        assertEquals(listOf("a"), chain("a", FakeLookup(host("a"))))
        assertEquals(listOf("a"), chain("a", FakeLookup(host("a", jump = ""))))
    }

    @Test
    fun jumps_areOutermostFirst() {
        val lookup = FakeLookup(host("a", jump = "b"), host("b", jump = "c"), host("c"))

        assertEquals(listOf("c", "b", "a"), chain("a", lookup))
        assertEquals(listOf("c", "b"), chain("b", lookup))
    }

    @Test
    fun unsavedTarget_canUseASavedJump() {
        val target = host("", jump = "b")

        assertEquals(listOf("b", ""), resolveJumpChain(target, FakeLookup(host("b"))).map { it.id })
    }

    @Test
    fun jumpThroughItself_isRejected() = assertRejected("a", FakeLookup(host("a", jump = "a")))

    @Test
    fun longerCircle_isRejected() {
        assertRejected("a", FakeLookup(host("a", jump = "b"), host("b", jump = "a")))
        // The circle doesn't have to go through the target.
        assertRejected("a", FakeLookup(host("a", jump = "b"), host("b", jump = "c"), host("c", jump = "b")))
    }

    @Test
    fun missingJump_isRejected() {
        assertRejected("a", FakeLookup(host("a", jump = "gone")))
        assertRejected("a", FakeLookup(host("a", jump = "b"), host("b", jump = "gone")))
    }

    private fun chain(id: String, lookup: FakeLookup) =
        resolveJumpChain(lookup.hosts.getValue(id), lookup).map { it.id }

    private fun assertRejected(id: String, lookup: FakeLookup) {
        assertThrows(IllegalArgumentException::class.java) { chain(id, lookup) }
    }
}
