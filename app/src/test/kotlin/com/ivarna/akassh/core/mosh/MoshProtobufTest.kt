package com.ivarna.akassh.core.mosh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MoshProtobufTest {

    @Test
    fun instruction_hasTheWireFormatOfTheProto() {
        val instruction = TransportInstruction(
            oldNum = 1, newNum = 300, ackNum = 0, throwawayNum = 1, diff = bytes(0xAA), chaff = bytes(0xBB, 0xCC),
        )
        assertArrayEquals(
            bytes(0x08, 2, 0x10, 1, 0x18, 0xAC, 0x02, 0x20, 0, 0x28, 1, 0x32, 1, 0xAA, 0x3A, 2, 0xBB, 0xCC),
            instruction.encode(),
        )
    }

    @Test
    fun instruction_roundTripsLargeNumbers() {
        val back = TransportInstruction.decode(
            TransportInstruction(oldNum = Long.MAX_VALUE, newNum = -1, ackNum = 1L shl 35, throwawayNum = 127).encode(),
        )
        assertEquals(2, back.protocolVersion)
        assertEquals(Long.MAX_VALUE, back.oldNum)
        assertEquals(-1L, back.newNum)
        assertEquals(1L shl 35, back.ackNum)
        assertEquals(127L, back.throwawayNum)
        assertNull(back.diff)
        assertNull(back.chaff)
    }

    @Test
    fun userMessage_hasTheWireFormatOfTheProto() {
        val encoded = MoshProtobuf.encodeUserMessage(
            listOf(UserAction.Keystroke("ls".encodeToByteArray()), UserAction.Resize(80, 200)),
        )
        assertArrayEquals(
            bytes(0x0A, 6, 0x12, 4, 0x22, 2, 'l'.code, 's'.code) +
                bytes(0x0A, 7, 0x1A, 5, 0x28, 80, 0x30, 0xC8, 0x01),
            encoded,
        )
    }

    @Test
    fun userMessage_roundTrips() {
        val actions = listOf(
            UserAction.Resize(100, 40),
            UserAction.Keystroke(ByteArray(300) { it.toByte() }),
            UserAction.Keystroke(ByteArray(0)),
        )
        assertEquals(actions, MoshProtobuf.decodeUserMessage(MoshProtobuf.encodeUserMessage(actions)))
    }

    @Test
    fun hostMessage_hasTheWireFormatOfTheProto() {
        val message = bytes(0x0A, 4, 0x3A, 2, 0x40, 9) +
            bytes(0x0A, 6, 0x1A, 4, 0x28, 80, 0x30, 24) +
            bytes(0x0A, 5, 0x12, 3, 0x22, 1, 'x'.code)
        val expected = listOf(
            HostAction.EchoAck(9), HostAction.Resize(80, 24), HostAction.HostBytes("x".encodeToByteArray()),
        )
        assertEquals(expected, MoshProtobuf.decodeHostMessage(message))
        assertArrayEquals(message, MoshProtobuf.encodeHostMessage(expected))
    }

    @Test
    fun unknownFields_areSkipped() {
        val unknown = bytes(0x78, 0x96, 0x01) + // field 15: varint
            bytes(0x79, 1, 2, 3, 4, 5, 6, 7, 8) + // fixed64
            bytes(0x7A, 2, 9, 9) + // bytes
            bytes(0x7B, 0x08, 1, 0x13, 0x14, 0x7C) + // a group with a varint and another group
            bytes(0x7D, 1, 2, 3, 4) // fixed32
        val hostBytes = unknown + bytes(0x22, 1, 'x'.code) + unknown
        val instruction = unknown + bytes(0x12, hostBytes.size) + hostBytes + unknown
        val message = unknown + bytes(0x0A, instruction.size) + instruction + unknown
        assertEquals(
            listOf(HostAction.HostBytes("x".encodeToByteArray())),
            MoshProtobuf.decodeHostMessage(message),
        )

        val transport = TransportInstruction(oldNum = 3, newNum = 4, ackNum = 5, throwawayNum = 6).encode()
        assertEquals(4L, TransportInstruction.decode(unknown + transport + unknown).newNum)
    }

    @Test
    fun malformedMessages_areRejected() {
        val bad = listOf(
            bytes(0x0A), // no length
            bytes(0x0A, 5, 1), // shorter than its length
            bytes(0x0A, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x01), // negative length
            bytes(0x08, 0x80), // unfinished varint
            bytes(0x08) + ByteArray(11) { 0x80.toByte() }, // endless varint
            bytes(0x00, 1), // field 0
            bytes(0x7B, 0x08, 1), // unfinished group
            bytes(0x7B, 0x14), // group closed by another one's end
            bytes(0x7C), // end without a group
            bytes(0x7E), // no such wire type
            bytes(0x79, 1, 2), // short fixed64
            bytes(0x7D, 1, 2), // short fixed32
        )
        for (message in bad) {
            assertThrows(MoshProtocolException::class.java) { MoshProtobuf.decodeHostMessage(message) }
            assertThrows(MoshProtocolException::class.java) { MoshProtobuf.decodeUserMessage(message) }
            assertThrows(MoshProtocolException::class.java) { TransportInstruction.decode(message) }
        }
    }

    @Test
    fun decodeUserMessage_andHostMessage_rejectMalformedNestedPayloads_andSkipUnknownFields() {
        // Malformed inner payloads wrapped inside a valid outer INSTRUCTION (field 1, wire bytes).
        val nestedUserBad = listOf(
            // Truncated KEYSTROKE (field 2, wire bytes) inside instruction
            ProtoWriter().bytes(1, bytes(0x12, 5, 0x22, 1)).toByteArray(),
            // Malformed TEXT length inside KEYSTROKE
            ProtoWriter().bytes(1, ProtoWriter().bytes(2, bytes(0x22, 10, 'a'.code)).toByteArray()).toByteArray(),
            // Invalid wire type inside KEYSTROKE
            ProtoWriter().bytes(1, ProtoWriter().bytes(2, bytes(0x7E)).toByteArray()).toByteArray(),
            // Truncated varint inside RESIZE (field 3)
            ProtoWriter().bytes(1, ProtoWriter().bytes(3, bytes(0x28, 0x80)).toByteArray()).toByteArray(),
            // Field 0 inside RESIZE
            ProtoWriter().bytes(1, ProtoWriter().bytes(3, bytes(0x00, 1)).toByteArray()).toByteArray(),
        )
        for (payload in nestedUserBad) {
            assertThrows(MoshProtocolException::class.java) { MoshProtobuf.decodeUserMessage(payload) }
        }

        // Malformed inner payloads inside HostMessage (HOST_BYTES=2, RESIZE=3, ECHO_ACK=7).
        val nestedHostBad = listOf(
            ProtoWriter().bytes(1, ProtoWriter().bytes(2, bytes(0x22, 8, 'x'.code)).toByteArray()).toByteArray(),
            ProtoWriter().bytes(1, ProtoWriter().bytes(3, bytes(0x30, 0x80)).toByteArray()).toByteArray(),
            ProtoWriter().bytes(1, ProtoWriter().bytes(7, bytes(0x40, 0x80)).toByteArray()).toByteArray(),
        )
        for (payload in nestedHostBad) {
            assertThrows(MoshProtocolException::class.java) { MoshProtobuf.decodeHostMessage(payload) }
        }

        // Unknown fields, non-bytes wire types on instruction/extension, and empty inner sub-messages in decodeUserMessage.
        val unknown = bytes(0x78, 0x01) + bytes(0x7D, 1, 2, 3, 4)
        val innerInstruction = unknown +
            bytes(0x10, 42) + // field 2 (KEYSTROKE) with varint wire type -> skipped
            ProtoWriter().bytes(99, bytes(1, 2, 3)).toByteArray() + // unknown extension -> skipped
            ProtoWriter().bytes(2, ByteArray(0)).toByteArray() + // empty KEYSTROKE -> Keystroke(empty)
            ProtoWriter().bytes(3, ByteArray(0)).toByteArray() + // empty RESIZE -> Resize(0, 0)
            ProtoWriter().bytes(2, unknown + ProtoWriter().bytes(4, "ok".encodeToByteArray()).toByteArray()).toByteArray()
        val userPayload = unknown +
            bytes(0x08, 7) + // field 1 (INSTRUCTION) with varint wire type -> skipped
            ProtoWriter().bytes(1, innerInstruction).toByteArray() +
            unknown
        assertEquals(
            listOf(
                UserAction.Keystroke(ByteArray(0)),
                UserAction.Resize(0, 0),
                UserAction.Keystroke("ok".encodeToByteArray()),
            ),
            MoshProtobuf.decodeUserMessage(userPayload),
        )
    }

    @Test
    fun deeplyNestedGroups_dontOverflowTheStack() {
        assertThrows(MoshProtocolException::class.java) {
            MoshProtobuf.decodeHostMessage(ByteArray(1_000_000) { 0x7B })
        }
    }

    @Test
    fun skipGroup_deeplyNestedGroups_rejectedWithoutHeapSpike() {
        // Nesting at exactly MAX_GROUP_DEPTH (100) is accepted.
        val validSuffix = TransportInstruction(oldNum = 1, newNum = 7, ackNum = 0, throwawayNum = 0).encode()
        val depth100 = ByteArray(100) { 0x7B } + ByteArray(100) { 0x7C } + validSuffix
        assertEquals(7L, TransportInstruction.decode(depth100).newNum)

        // Nesting above MAX_GROUP_DEPTH (101) is rejected even when properly closed.
        val depth101 = ByteArray(101) { 0x7B } + ByteArray(101) { 0x7C }
        assertThrows(MoshProtocolException::class.java) { TransportInstruction.decode(depth101) }
        assertThrows(MoshProtocolException::class.java) { MoshProtobuf.decodeHostMessage(depth101) }
        assertThrows(MoshProtocolException::class.java) { MoshProtobuf.decodeUserMessage(depth101) }

        // 4 MiB of nested field-128 group-start tags (0x83, 0x08) compresses to ~4 KiB on the wire.
        val groupBomb = ByteArray(MoshCompressor.MAX_BYTES) { if (it % 2 == 0) 0x83.toByte() else 0x08 }
        val compressed = MoshCompressor.compress(groupBomb)
        assertTrue("expected high compression ratio, got ${compressed.size} bytes", compressed.size < 8_192)
        val decompressed = MoshCompressor.decompress(compressed)

        // Warm up once, then verify decoding rejects quickly without a multi-MB heap spike.
        val allocatedForBomb = measureThreadAllocatedBytes {
            assertThrows(MoshProtocolException::class.java) { TransportInstruction.decode(decompressed) }
        }
        if (allocatedForBomb >= 0L) {
            assertTrue(
                "expected < 1 MiB heap allocation while rejecting nested group bomb, got $allocatedForBomb bytes",
                allocatedForBomb < 1024 * 1024,
            )
        }

        // Unknown WIRE_BYTES field must be skipped by advancing position without copying its payload.
        val skippedPayload = ProtoWriter().bytes(15, ByteArray(2 * 1024 * 1024)).toByteArray() + validSuffix
        val allocatedForSkip = measureThreadAllocatedBytes {
            assertEquals(7L, TransportInstruction.decode(skippedPayload).newNum)
        }
        if (allocatedForSkip >= 0L) {
            assertTrue(
                "expected < 512 KiB allocation when skipping 2 MiB unknown bytes field, got $allocatedForSkip bytes",
                allocatedForSkip < 512 * 1024,
            )
        }
    }

    @Test
    fun hostMessageWithTooManyActions_isRejected() {
        fun emptyActions(count: Int) =
            ProtoWriter().bytes(1, ByteArray(2 * count) { if (it % 2 == 0) 0x12 else 0 }).toByteArray()

        // Far more than the three of a real server: an echo acknowledgement, a resize and the output.
        assertEquals(4_096, MoshProtobuf.decodeHostMessage(emptyActions(4_096)).size)
        assertThrows(MoshProtocolException::class.java) { MoshProtobuf.decodeHostMessage(emptyActions(4_097)) }

        // Also when each action comes in an instruction of its own.
        val separate = MoshProtobuf.encodeHostMessage(List(4_097) { HostAction.EchoAck(it.toLong()) })
        assertThrows(MoshProtocolException::class.java) { MoshProtobuf.decodeHostMessage(separate) }
    }

    private fun measureThreadAllocatedBytes(block: () -> Unit): Long {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        val iface = Class.forName("com.sun.management.ThreadMXBean")
        if (!iface.isInstance(bean)) return -1L
        val supported = iface.getMethod("isThreadAllocatedMemorySupported").invoke(bean) as Boolean
        val enabled = iface.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) as Boolean
        if (!supported || !enabled) return -1L
        val currentBytes = iface.getMethod("getCurrentThreadAllocatedBytes")
        val before = currentBytes.invoke(bean) as Long
        block()
        return (currentBytes.invoke(bean) as Long) - before
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
}
