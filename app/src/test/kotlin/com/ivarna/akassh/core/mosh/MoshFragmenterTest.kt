package com.ivarna.akassh.core.mosh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class MoshFragmenterTest {

    private val fragmenter = Fragmenter()
    private val assembly = FragmentAssembly()

    private fun instruction(newNum: Long = 1, diff: ByteArray = ByteArray(0), ackNum: Long = 0) =
        TransportInstruction(oldNum = 0, newNum = newNum, ackNum = ackNum, throwawayNum = 0, diff = diff)

    /** Doesn't compress, so it takes several fragments. */
    private fun noise(size: Int) = Random(1).nextBytes(size)

    @Test
    fun compression_isAZlibStream() {
        for (size in listOf(0, 1, 5_000, 200_000)) {
            val data = noise(size)
            val compressed = MoshCompressor.compress(data)
            assertEquals(0x78, compressed[0].toInt())
            assertEquals(0, ((compressed[0].toInt() and 0xFF) * 256 + (compressed[1].toInt() and 0xFF)) % 31)
            assertArrayEquals(data, MoshCompressor.decompress(compressed))
        }
    }

    @Test
    fun decompress_rejectsWhatIsNoWholeStream() {
        val compressed = MoshCompressor.compress(noise(1_000))
        val bad = listOf(
            ByteArray(0),
            byteArrayOf(1, 2, 3),
            compressed.copyOf(compressed.size - 1),
            compressed.copyOf(20),
            MoshCompressor.compress(ByteArray(MoshCompressor.MAX_BYTES + 1)),
        )
        for (data in bad) {
            assertThrows(MoshProtocolException::class.java) { MoshCompressor.decompress(data) }
        }
    }

    @Test
    fun decompress_capsInitialBufferAllocationAtMaxBytes() {
        val largeInvalid = ByteArray(3 * 1024 * 1024) { 1 }
        // Warm up Inflater/exception classes before measuring.
        assertThrows(MoshProtocolException::class.java) { MoshCompressor.decompress(byteArrayOf(1, 2, 3)) }
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        val iface = Class.forName("com.sun.management.ThreadMXBean")
        val currentBytes = if (
            iface.isInstance(bean) &&
            (iface.getMethod("isThreadAllocatedMemorySupported").invoke(bean) as Boolean) &&
            (iface.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) as Boolean)
        ) {
            iface.getMethod("getCurrentThreadAllocatedBytes")
        } else {
            null
        }
        val before = currentBytes?.invoke(bean) as? Long ?: -1L
        assertThrows(MoshProtocolException::class.java) { MoshCompressor.decompress(largeInvalid) }
        if (before >= 0L && currentBytes != null) {
            val allocated = (currentBytes.invoke(bean) as Long) - before
            assertTrue(
                "expected initial output buffer capped at MAX_BYTES (<= 4.5 MiB), got $allocated bytes",
                allocated <= MoshCompressor.MAX_BYTES + 512 * 1024,
            )
        }
    }

    @Test
    fun fragment_headerIsBigEndian() {
        val encoded = Fragment(0x0102030405060708, 5, isFinal = true, byteArrayOf(42)).encode()
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 0x80.toByte(), 5, 42), encoded)
        val back = checkNotNull(Fragment.decode(encoded))
        assertEquals(0x0102030405060708, back.id)
        assertEquals(5, back.fragmentNum)
        assertTrue(back.isFinal)
        assertArrayEquals(byteArrayOf(42), back.contents)
    }

    @Test
    fun smallInstruction_isOneFinalFragment() {
        val fragment = fragmenter.fragment(instruction(diff = "hi".encodeToByteArray())).single()
        assertEquals(0, fragment.fragmentNum)
        assertTrue(fragment.isFinal)
        val back = checkNotNull(assembly.add(fragment.encode()))
        assertArrayEquals("hi".encodeToByteArray(), back.diff)
    }

    @Test
    fun largeInstruction_isPutTogetherInAnyOrder() {
        val diff = noise(10_000)
        val fragments = fragmenter.fragment(instruction(diff = diff))
        assertTrue(fragments.size > 8)
        assertTrue(fragments.all { it.encode().size <= Fragmenter.DEFAULT_MTU })
        assertEquals(listOf(fragments.last()), fragments.filter { it.isFinal })

        for (order in listOf(fragments, fragments.reversed(), fragments.shuffled(Random(2)))) {
            val target = FragmentAssembly()
            val results = order.map { target.add(it.encode()) }
            assertTrue(results.dropLast(1).all { it == null })
            assertArrayEquals(diff, checkNotNull(results.last()).diff)
        }
    }

    @Test
    fun duplicateFragments_areIgnored() {
        val fragments = fragmenter.fragment(instruction(diff = noise(3_000)))
        for (fragment in fragments.dropLast(1)) {
            assertNull(assembly.add(fragment))
            assertNull(assembly.add(fragment))
        }
        assertNotNull(assembly.add(fragments.last()))
        // It was delivered: late copies don't start it again.
        fragments.forEach { assertNull(assembly.add(it)) }
    }

    @Test
    fun ids_changeWithTheInstruction() {
        fun id(instruction: TransportInstruction) = fragmenter.fragment(instruction).first().id
        assertEquals(1L, id(instruction()))
        assertEquals(1L, id(instruction()))
        assertEquals(2L, id(instruction(ackNum = 1)))
        assertEquals(3L, id(instruction(newNum = 2, ackNum = 1)))
        assertEquals(4L, id(instruction(newNum = 1)))
    }

    @Test
    fun newerInstruction_replacesAnUnfinishedOne() {
        val old = fragmenter.fragment(instruction(newNum = 1, diff = noise(3_000)))
        val new = fragmenter.fragment(instruction(newNum = 2, diff = noise(3_000)))
        assertNull(assembly.add(old[0]))
        assertNull(assembly.add(new[0]))
        // Stale now.
        old.drop(1).forEach { assertNull(assembly.add(it)) }
        assertEquals(2L, new.drop(1).mapNotNull(assembly::add).single().newNum)
    }

    @Test
    fun ids_areUnsigned() {
        val payload = MoshCompressor.compress(instruction().encode())
        assertNotNull(assembly.add(Fragment(Long.MAX_VALUE, 0, true, payload)))
        assertNotNull(assembly.add(Fragment(Long.MIN_VALUE, 0, true, payload)))
        assertNull(assembly.add(Fragment(1, 0, true, payload)))
    }

    @Test
    fun malformedFragments_areDroppedAndDontBlockTheNext() {
        for (size in 0..9) assertNull(assembly.add(ByteArray(size)))
        val piece = ByteArray(1)
        val bad = listOf(
            // Not a zlib stream.
            listOf(Fragment(1, 0, true, byteArrayOf(1, 2, 3))),
            // zlib, but no instruction.
            listOf(Fragment(2, 0, true, MoshCompressor.compress(ByteArray(5) { -1 }))),
            // A piece beyond the final one, in both orders.
            listOf(Fragment(3, 1, true, piece), Fragment(3, 2, false, piece)),
            listOf(Fragment(4, 2, false, piece), Fragment(4, 1, true, piece)),
            // Two final ones.
            listOf(Fragment(5, 2, true, piece), Fragment(5, 1, true, piece), Fragment(5, 0, false, piece)),
            listOf(Fragment(6, 0x7FFF, true, piece)),
        )
        bad.flatten().forEach { assertNull(assembly.add(it.encode())) }

        val good = Fragment(7, 0, true, MoshCompressor.compress(instruction(newNum = 9).encode()))
        assertEquals(9L, checkNotNull(assembly.add(good.encode())).newNum)
    }
}
