package com.ivarna.akassh.core.mosh

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.OCBBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64

/** A datagram that isn't from our mosh-server, or a key that isn't one. */
class MoshCryptoException(message: String, cause: Throwable? = null) : IOException(message, cause)

enum class Direction { TO_SERVER, TO_CLIENT }

/** One datagram. The timestamps are 16-bit milliseconds; [NO_TIMESTAMP] stands for "none". */
class MoshPacket(
    val seq: Long,
    val direction: Direction,
    val timestamp: Int,
    val timestampReply: Int,
    val payload: ByteArray,
) {
    companion object {
        const val NO_TIMESTAMP = 0xFFFF
    }
}

/**
 * Mosh's packet encryption: AES-128-OCB3 with a 16-byte tag and no associated data. The nonce is the
 * direction bit and the sequence number, so a key must never encrypt two packets with the same [MoshPacket.seq].
 *
 * Thread-safe; encryption and decryption don't wait for each other.
 */
class MoshCrypto(key: ByteArray) {

    private val key: KeyParameter
    private val encryptor = newCipher()
    private val decryptor = newCipher()

    init {
        if (key.size != KEY_BYTES) throw MoshCryptoException("A Mosh key has $KEY_BYTES bytes, not ${key.size}")
        this.key = KeyParameter(key)
    }

    fun encrypt(packet: MoshPacket): ByteArray {
        val directionBit = if (packet.direction == Direction.TO_CLIENT) 1L else 0L
        val directionSeq = (directionBit shl 63) or (packet.seq and SEQUENCE_MASK)
        val plaintext = ByteBuffer.allocate(TIMESTAMP_BYTES + packet.payload.size)
            .putShort(packet.timestamp.toShort())
            .putShort(packet.timestampReply.toShort())
            .put(packet.payload)
            .array()

        val datagram = ByteArray(SEQUENCE_BYTES + plaintext.size + TAG_BYTES)
        ByteBuffer.wrap(datagram).putLong(directionSeq)
        synchronized(encryptor) {
            encryptor.init(true, parameters(directionSeq))
            val written = encryptor.processBytes(plaintext, 0, plaintext.size, datagram, SEQUENCE_BYTES)
            encryptor.doFinal(datagram, SEQUENCE_BYTES + written)
        }
        return datagram
    }

    /** Reads the first [length] bytes of [datagram]. Throws [MoshCryptoException] unless they are authentic. */
    fun decrypt(datagram: ByteArray, length: Int = datagram.size): MoshPacket {
        if (length < MIN_DATAGRAM_BYTES || length > datagram.size) throw MoshCryptoException("Truncated datagram")
        val directionSeq = ByteBuffer.wrap(datagram).long
        val plaintext = ByteArray(length - SEQUENCE_BYTES - TAG_BYTES)
        synchronized(decryptor) {
            decryptor.init(false, parameters(directionSeq))
            try {
                val written = decryptor.processBytes(datagram, SEQUENCE_BYTES, length - SEQUENCE_BYTES, plaintext, 0)
                decryptor.doFinal(plaintext, written)
            } catch (e: InvalidCipherTextException) {
                throw MoshCryptoException("The datagram failed its integrity check", e)
            }
        }
        val fields = ByteBuffer.wrap(plaintext)
        return MoshPacket(
            seq = directionSeq and SEQUENCE_MASK,
            direction = if (directionSeq < 0) Direction.TO_CLIENT else Direction.TO_SERVER,
            timestamp = fields.short.toInt() and 0xFFFF,
            timestampReply = fields.short.toInt() and 0xFFFF,
            payload = plaintext.copyOfRange(TIMESTAMP_BYTES, plaintext.size),
        )
    }

    private fun parameters(directionSeq: Long): AEADParameters {
        val nonce = ByteBuffer.allocate(NONCE_BYTES).putInt(0).putLong(directionSeq).array()
        return AEADParameters(key, TAG_BYTES * 8, nonce, null)
    }

    companion object {
        const val KEY_BYTES = 16
        private const val PRINTABLE_KEY_LENGTH = 22
        private const val SEQUENCE_BYTES = 8
        private const val TIMESTAMP_BYTES = 4
        private const val TAG_BYTES = 16
        private const val NONCE_BYTES = 12
        private const val MIN_DATAGRAM_BYTES = SEQUENCE_BYTES + TIMESTAMP_BYTES + TAG_BYTES
        private const val SEQUENCE_MASK = Long.MAX_VALUE

        /** The 16-byte key in the 22 unpadded base64 characters that mosh-server prints. */
        fun parseBase64Key(printable22: String): ByteArray {
            if (printable22.length != PRINTABLE_KEY_LENGTH) {
                throw MoshCryptoException("A Mosh key has $PRINTABLE_KEY_LENGTH characters, not ${printable22.length}")
            }
            val key = try {
                Base64.getDecoder().decode("$printable22==")
            } catch (e: IllegalArgumentException) {
                // Without the cause, whose message quotes a character of the key.
                throw MoshCryptoException("The Mosh key isn't valid base64")
            }
            // 22 characters carry 132 bits. As upstream does, refuse a key whose 4 spare bits aren't zero.
            if (key.size != KEY_BYTES || Base64.getEncoder().withoutPadding().encodeToString(key) != printable22) {
                throw MoshCryptoException("The Mosh key isn't an encoded 128-bit key")
            }
            return key
        }

        private fun newCipher() = OCBBlockCipher(AESEngine.newInstance(), AESEngine.newInstance())
    }
}
