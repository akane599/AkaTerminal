package com.ivarna.akassh.core.mosh

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

/** zlib streams (with their header), as the `compress`/`uncompress` that Mosh calls make them. */
internal object MoshCompressor {
    /** The size of Mosh's own buffer, so no legitimate instruction is larger. */
    const val MAX_BYTES = 4 * 1024 * 1024

    fun compress(data: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, false)
        try {
            deflater.setInput(data)
            deflater.finish()
            val out = ByteArrayOutputStream(data.size / 2 + 64)
            val buffer = ByteArray(BUFFER_BYTES)
            while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    /** Throws [MoshProtocolException] unless [data] is a whole zlib stream of at most [MAX_BYTES]. */
    fun decompress(data: ByteArray): ByteArray {
        val inflater = Inflater(false)
        try {
            inflater.setInput(data)
            val initialCapacity = minOf(data.size.toLong() * 2L + 64L, MAX_BYTES.toLong()).toInt()
            val out = ByteArrayOutputStream(initialCapacity)
            val buffer = ByteArray(BUFFER_BYTES)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                // No progress: the stream is cut short, or wants a preset dictionary.
                if (count == 0 && !inflater.finished()) throw MoshProtocolException("Truncated zlib stream")
                if (out.size() + count > MAX_BYTES) throw MoshProtocolException("Oversized instruction")
                out.write(buffer, 0, count)
            }
            return out.toByteArray()
        } catch (e: DataFormatException) {
            throw MoshProtocolException("Malformed zlib stream", e)
        } finally {
            inflater.end()
        }
    }

    private const val BUFFER_BYTES = 8192
}

/** A piece of a compressed instruction that fits into one datagram. [id] is unsigned. */
class Fragment(val id: Long, val fragmentNum: Int, val isFinal: Boolean, val contents: ByteArray) {

    fun encode(): ByteArray = ByteBuffer.allocate(HEADER_BYTES + contents.size)
        .putLong(id)
        .putShort(((if (isFinal) FINAL_BIT else 0) or (fragmentNum and MAX_FRAGMENT_NUM)).toShort())
        .put(contents)
        .array()

    companion object {
        const val HEADER_BYTES = 10
        const val MAX_FRAGMENT_NUM = 0x7FFF
        private const val FINAL_BIT = 0x8000

        /** Null if [data] is too short to be a fragment. */
        fun decode(data: ByteArray): Fragment? {
            if (data.size < HEADER_BYTES) return null
            val header = ByteBuffer.wrap(data)
            val id = header.long
            val combined = header.short.toInt() and 0xFFFF
            return Fragment(
                id = id,
                fragmentNum = combined and MAX_FRAGMENT_NUM,
                isFinal = combined and FINAL_BIT != 0,
                contents = data.copyOfRange(HEADER_BYTES, data.size),
            )
        }
    }
}

/** Splits instructions into fragments of at most [mtu] bytes, header included. Not thread-safe. */
class Fragmenter(private val mtu: Int = DEFAULT_MTU) {

    init {
        require(mtu > Fragment.HEADER_BYTES) { "The MTU leaves no room for data" }
    }

    private var lastId = 0L
    private var last: TransportInstruction? = null

    /** A repeated instruction keeps its id, so that the receiver can combine fragments of both copies. */
    fun fragment(instruction: TransportInstruction): List<Fragment> {
        if (!isRepeat(instruction)) lastId++
        last = instruction

        val payload = MoshCompressor.compress(instruction.encode())
        val room = mtu - Fragment.HEADER_BYTES
        val count = (payload.size + room - 1) / room
        if (count > Fragment.MAX_FRAGMENT_NUM + 1) throw MoshProtocolException("Oversized instruction")
        return List(count) { index ->
            val from = index * room
            Fragment(lastId, index, index == count - 1, payload.copyOfRange(from, minOf(from + room, payload.size)))
        }
    }

    private fun isRepeat(next: TransportInstruction): Boolean {
        val previous = last ?: return false
        return previous.protocolVersion == next.protocolVersion &&
            previous.oldNum == next.oldNum &&
            previous.newNum == next.newNum &&
            previous.ackNum == next.ackNum &&
            previous.throwawayNum == next.throwawayNum &&
            previous.chaff.orEmpty().contentEquals(next.chaff.orEmpty()) &&
            previous.diff.orEmpty().contentEquals(next.diff.orEmpty())
    }

    private fun ByteArray?.orEmpty() = this ?: EMPTY

    companion object {
        /** With 28 bytes of encryption it fits IPv6's minimum MTU, which every path carries unfragmented. */
        const val DEFAULT_MTU = 1200
        private val EMPTY = ByteArray(0)
    }
}

/**
 * Puts instructions back together from fragments in any order. Only the newest instruction is kept:
 * one that misses a fragment is given up when the next arrives, and SSP makes up for it. What makes
 * no sense is dropped. Not thread-safe.
 */
class FragmentAssembly {
    private var currentId: Long? = null
    private val pieces = HashMap<Int, ByteArray>()
    private var pieceBytes = 0
    private var total = UNKNOWN

    /** True once the current instruction is delivered or given up: the rest of it is ignored. */
    private var isDone = false

    /** The instruction that [data], an encoded fragment, completes; null if there is none. */
    fun add(data: ByteArray): TransportInstruction? = Fragment.decode(data)?.let(::add)

    fun add(fragment: Fragment): TransportInstruction? {
        val current = currentId
        if (current == null || java.lang.Long.compareUnsigned(fragment.id, current) > 0) {
            reset()
            currentId = fragment.id
            isDone = false
        } else if (fragment.id != current || isDone) {
            return null
        }

        val index = fragment.fragmentNum
        if (index in pieces) return null
        val isContradiction = if (fragment.isFinal) {
            total != UNKNOWN || pieces.keys.any { it > index }
        } else {
            total != UNKNOWN && index >= total
        }
        if (isContradiction || pieceBytes + fragment.contents.size > MoshCompressor.MAX_BYTES) {
            giveUp()
            return null
        }
        if (fragment.isFinal) total = index + 1
        pieces[index] = fragment.contents
        pieceBytes += fragment.contents.size
        if (pieces.size != total) return null

        val payload = ByteArrayOutputStream(pieceBytes)
        for (i in 0 until total) pieces.getValue(i).let { payload.write(it, 0, it.size) }
        giveUp()
        return try {
            TransportInstruction.decode(MoshCompressor.decompress(payload.toByteArray()))
        } catch (_: MoshProtocolException) {
            null
        }
    }

    private fun giveUp() {
        reset()
        isDone = true
    }

    private fun reset() {
        pieces.clear()
        pieceBytes = 0
        total = UNKNOWN
    }

    private companion object {
        const val UNKNOWN = -1
    }
}
