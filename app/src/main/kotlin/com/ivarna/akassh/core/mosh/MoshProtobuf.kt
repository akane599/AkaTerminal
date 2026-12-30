package com.ivarna.akassh.core.mosh

import java.io.ByteArrayOutputStream
import java.io.IOException

/** Data from the peer that doesn't follow the protocol. */
class MoshProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * `TransportBuffers.Instruction`: the [diff] that turns state [oldNum] into [newNum], with an
 * acknowledgement of the peer's own states. The numbers are unsigned 64-bit.
 */
class TransportInstruction(
    val protocolVersion: Int = MOSH_PROTOCOL_VERSION,
    val oldNum: Long,
    val newNum: Long,
    val ackNum: Long,
    val throwawayNum: Long,
    val diff: ByteArray? = null,
    val chaff: ByteArray? = null,
) {
    fun encode(): ByteArray = ProtoWriter()
        .varint(1, protocolVersion.toLong())
        .varint(2, oldNum)
        .varint(3, newNum)
        .varint(4, ackNum)
        .varint(5, throwawayNum)
        .apply {
            diff?.let { bytes(6, it) }
            chaff?.let { bytes(7, it) }
        }
        .toByteArray()

    companion object {
        const val MOSH_PROTOCOL_VERSION = 2

        /** Throws [MoshProtocolException] if [data] isn't a protobuf message. */
        fun decode(data: ByteArray): TransportInstruction {
            var version = 0
            val numbers = LongArray(4)
            var diff: ByteArray? = null
            var chaff: ByteArray? = null
            ProtoReader(data).forEachField { field, reader ->
                when {
                    field == 1 && reader.isVarint -> version = reader.varint().toInt()
                    field in 2..5 && reader.isVarint -> numbers[field - 2] = reader.varint()
                    field == 6 && reader.isBytes -> diff = reader.bytes()
                    field == 7 && reader.isBytes -> chaff = reader.bytes()
                    else -> reader.skip()
                }
            }
            return TransportInstruction(version, numbers[0], numbers[1], numbers[2], numbers[3], diff, chaff)
        }
    }
}

/** What the user did: an entry of `ClientBuffers.UserMessage`. */
sealed interface UserAction {
    class Keystroke(val keys: ByteArray) : UserAction {
        override fun equals(other: Any?) = other is Keystroke && keys.contentEquals(other.keys)
        override fun hashCode() = keys.contentHashCode()
        override fun toString() = "Keystroke(${keys.size} bytes)"
    }

    data class Resize(val width: Int, val height: Int) : UserAction
}

/** What happened on the host's screen: an entry of `HostBuffers.HostMessage`. */
sealed interface HostAction {
    class HostBytes(val bytes: ByteArray) : HostAction {
        override fun equals(other: Any?) = other is HostBytes && bytes.contentEquals(other.bytes)
        override fun hashCode() = bytes.contentHashCode()
        override fun toString() = "HostBytes(${bytes.size} bytes)"
    }

    data class Resize(val width: Int, val height: Int) : HostAction

    data class EchoAck(val echoAckNum: Long) : HostAction
}

/**
 * The three protobuf messages of Mosh (`transportinstruction.proto`, `userinput.proto`,
 * `hostinput.proto`), by hand: they are too small to be worth a protobuf runtime.
 */
object MoshProtobuf {
    private const val INSTRUCTION = 1
    private const val KEYSTROKE = 2
    private const val HOST_BYTES = 2
    private const val RESIZE = 3
    private const val ECHO_ACK = 7
    private const val TEXT = 4
    private const val WIDTH = 5
    private const val HEIGHT = 6
    private const val ECHO_ACK_NUM = 8

    /** mosh-server sends at most three. Without a limit, 4 KB of traffic can expand to millions. */
    private const val MAX_ACTIONS_PER_MESSAGE = 4_096

    fun encodeUserMessage(actions: List<UserAction>): ByteArray {
        val message = ProtoWriter()
        for (action in actions) {
            val instruction = when (action) {
                is UserAction.Keystroke ->
                    ProtoWriter().bytes(KEYSTROKE, ProtoWriter().bytes(TEXT, action.keys).toByteArray())
                is UserAction.Resize -> ProtoWriter().bytes(RESIZE, encodeSize(action.width, action.height))
            }
            message.bytes(INSTRUCTION, instruction.toByteArray())
        }
        return message.toByteArray()
    }

    fun decodeUserMessage(data: ByteArray): List<UserAction> = decodeInstructions(data) { field, content ->
        when (field) {
            KEYSTROKE -> UserAction.Keystroke(decodeBytes(content, TEXT))
            RESIZE -> decodeSize(content).let { (width, height) -> UserAction.Resize(width, height) }
            else -> null
        }
    }

    fun encodeHostMessage(actions: List<HostAction>): ByteArray {
        val message = ProtoWriter()
        for (action in actions) {
            val instruction = when (action) {
                is HostAction.HostBytes ->
                    ProtoWriter().bytes(HOST_BYTES, ProtoWriter().bytes(TEXT, action.bytes).toByteArray())
                is HostAction.Resize -> ProtoWriter().bytes(RESIZE, encodeSize(action.width, action.height))
                is HostAction.EchoAck ->
                    ProtoWriter().bytes(ECHO_ACK, ProtoWriter().varint(ECHO_ACK_NUM, action.echoAckNum).toByteArray())
            }
            message.bytes(INSTRUCTION, instruction.toByteArray())
        }
        return message.toByteArray()
    }

    /**
     * Skips what it doesn't know. Throws [MoshProtocolException] if [data] isn't a protobuf message or
     * has more than [MAX_ACTIONS_PER_MESSAGE] actions.
     */
    fun decodeHostMessage(data: ByteArray): List<HostAction> = decodeInstructions(data) { field, content ->
        when (field) {
            HOST_BYTES -> HostAction.HostBytes(decodeBytes(content, TEXT))
            RESIZE -> decodeSize(content).let { (width, height) -> HostAction.Resize(width, height) }
            ECHO_ACK -> HostAction.EchoAck(decodeVarint(content, ECHO_ACK_NUM))
            else -> null
        }
    }

    private fun <T : Any> decodeInstructions(data: ByteArray, decode: (field: Int, content: ByteArray) -> T?): List<T> {
        val actions = mutableListOf<T>()
        ProtoReader(data).forEachField { field, message ->
            if (field == INSTRUCTION && message.isBytes) {
                ProtoReader(message.bytes()).forEachField { extension, instruction ->
                    if (instruction.isBytes) {
                        decode(extension, instruction.bytes())?.let {
                            if (actions.size >= MAX_ACTIONS_PER_MESSAGE) {
                                throw MoshProtocolException("Too many actions in one message")
                            }
                            actions += it
                        }
                    } else {
                        instruction.skip()
                    }
                }
            } else {
                message.skip()
            }
        }
        return actions
    }

    private fun encodeSize(width: Int, height: Int): ByteArray =
        ProtoWriter().varint(WIDTH, width.toLong()).varint(HEIGHT, height.toLong()).toByteArray()

    private fun decodeSize(data: ByteArray): Pair<Int, Int> =
        decodeVarint(data, WIDTH).toInt() to decodeVarint(data, HEIGHT).toInt()

    private fun decodeVarint(data: ByteArray, wanted: Int): Long {
        var value = 0L
        ProtoReader(data).forEachField { field, reader ->
            if (field == wanted && reader.isVarint) value = reader.varint() else reader.skip()
        }
        return value
    }

    private fun decodeBytes(data: ByteArray, wanted: Int): ByteArray {
        var value = ByteArray(0)
        ProtoReader(data).forEachField { field, reader ->
            if (field == wanted && reader.isBytes) value = reader.bytes() else reader.skip()
        }
        return value
    }
}

private const val WIRE_VARINT = 0
private const val WIRE_FIXED64 = 1
private const val WIRE_BYTES = 2
private const val WIRE_GROUP_START = 3
private const val WIRE_GROUP_END = 4
private const val WIRE_FIXED32 = 5

internal class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun varint(field: Int, value: Long) = apply {
        tag(field, WIRE_VARINT)
        raw(value)
    }

    fun bytes(field: Int, value: ByteArray) = apply {
        tag(field, WIRE_BYTES)
        raw(value.size.toLong())
        out.write(value, 0, value.size)
    }

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun tag(field: Int, wireType: Int) = raw(field.toLong() shl 3 or wireType.toLong())

    private fun raw(value: Long) {
        var rest = value
        while (rest and 0x7FL.inv() != 0L) {
            out.write((rest.toInt() and 0x7F) or 0x80)
            rest = rest ushr 7
        }
        out.write(rest.toInt())
    }
}

/** Walks the fields of one message. Every read is bounds-checked: the data comes from the network. */
internal class ProtoReader(private val data: ByteArray) {
    private var position = 0
    private var field = 0
    private var wireType = 0

    val isVarint: Boolean get() = wireType == WIRE_VARINT
    val isBytes: Boolean get() = wireType == WIRE_BYTES

    /** [onField] has to consume the field's value, with [varint], [bytes] or [skip]. */
    inline fun forEachField(onField: (field: Int, reader: ProtoReader) -> Unit) {
        while (next()) onField(currentField(), this)
    }

    fun currentField(): Int = field

    fun next(): Boolean {
        if (position == data.size) return false
        val tag = varint()
        wireType = (tag and 7).toInt()
        val number = tag ushr 3
        if (number !in 1..MAX_FIELD_NUMBER) malformed()
        field = number.toInt()
        return true
    }

    fun varint(): Long {
        var value = 0L
        for (shift in 0..63 step 7) {
            if (position == data.size) malformed()
            val byte = data[position++].toInt()
            value = value or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return value
        }
        malformed()
    }

    fun bytes(): ByteArray {
        val length = readLength()
        val start = position
        position += length
        return data.copyOfRange(start, position)
    }

    fun skip() {
        when (wireType) {
            WIRE_VARINT -> varint()
            WIRE_FIXED64 -> advance(8)
            WIRE_BYTES -> skipBytes()
            WIRE_FIXED32 -> advance(4)
            WIRE_GROUP_START -> skipGroup()
            else -> malformed()
        }
    }

    private fun skipBytes() {
        val length = readLength()
        position += length
    }

    /** Groups nest. Counting the open ones, rather than recursing, can't overflow the stack. */
    private fun skipGroup() {
        val open = ArrayDeque<Int>()
        open.addLast(field)
        while (open.isNotEmpty()) {
            if (!next()) malformed()
            when (wireType) {
                WIRE_GROUP_START -> {
                    if (open.size >= MAX_GROUP_DEPTH) malformed()
                    open.addLast(field)
                }
                WIRE_GROUP_END -> if (open.removeLast() != field) malformed()
                else -> skip()
            }
        }
    }

    private fun readLength(): Int {
        val length = varint()
        if (length < 0 || length > data.size - position) malformed()
        return length.toInt()
    }

    private fun advance(count: Int) {
        if (count > data.size - position) malformed()
        position += count
    }

    private fun malformed(): Nothing = throw MoshProtocolException("Malformed protobuf message")

    private companion object {
        const val MAX_FIELD_NUMBER = (1L shl 29) - 1
        const val MAX_GROUP_DEPTH = 100
    }
}
