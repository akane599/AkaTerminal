package com.ivarna.akassh.core.mosh

import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.OCBBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class MoshCryptoTest {

    private val key = ByteArray(16) { it.toByte() }
    private val crypto = MoshCrypto(key)

    private fun packet(payload: ByteArray, seq: Long = 7, direction: Direction = Direction.TO_SERVER) =
        MoshPacket(seq, direction, 0x1234, 0xFFFE, payload)

    @Test
    fun cipher_matchesTheRfc7253Vector() {
        // RFC 7253, appendix A: no associated data, 8 bytes of plaintext.
        val cipher = OCBBlockCipher(AESEngine.newInstance(), AESEngine.newInstance())
        cipher.init(true, AEADParameters(KeyParameter(key), 128, hex("BBAA99887766554433221103"), null))
        val out = ByteArray(24)
        val written = cipher.processBytes(hex("0001020304050607"), 0, 8, out, 0)
        cipher.doFinal(out, written)
        assertArrayEquals(hex("45DD69F8F5AAE72414054CD1F35D82760B2CD00D2F99BFA9"), out)
    }

    @Test
    fun roundTrip_keepsEveryField() {
        for (size in listOf(0, 1, 11, 12, 13, 16, 100, 1200)) {
            for (direction in Direction.entries) {
                val payload = ByteArray(size) { (it * 7).toByte() }
                val back = crypto.decrypt(crypto.encrypt(packet(payload, seq = 123_456_789_012, direction)))
                assertEquals(123_456_789_012, back.seq)
                assertEquals(direction, back.direction)
                assertEquals(0x1234, back.timestamp)
                assertEquals(0xFFFE, back.timestampReply)
                assertArrayEquals(payload, back.payload)
            }
        }
    }

    @Test
    fun datagram_startsWithTheDirectionAndSequence() {
        val toServer = crypto.encrypt(packet(ByteArray(3), seq = 5))
        val toClient = crypto.encrypt(packet(ByteArray(3), seq = 5, Direction.TO_CLIENT))
        assertEquals(5L, ByteBuffer.wrap(toServer).long)
        assertEquals(Long.MIN_VALUE or 5L, ByteBuffer.wrap(toClient).long)
        assertEquals(8 + 4 + 3 + 16, toServer.size)
    }

    @Test
    fun nonce_isFourZeroBytesAndTheHeader() {
        val datagram = crypto.encrypt(packet("hi".encodeToByteArray(), seq = 9, Direction.TO_CLIENT))
        val cipher = OCBBlockCipher(AESEngine.newInstance(), AESEngine.newInstance())
        cipher.init(false, AEADParameters(KeyParameter(key), 128, ByteArray(4) + datagram.copyOf(8), null))
        val plaintext = ByteArray(6)
        val written = cipher.processBytes(datagram, 8, datagram.size - 8, plaintext, 0)
        cipher.doFinal(plaintext, written)
        assertArrayEquals(hex("1234FFFE") + "hi".encodeToByteArray(), plaintext)
    }

    @Test
    fun decrypt_ignoresTheBufferBeyondTheLength() {
        val datagram = crypto.encrypt(packet("abc".encodeToByteArray()))
        val back = crypto.decrypt(datagram + ByteArray(500) { 1 }, datagram.size)
        assertArrayEquals("abc".encodeToByteArray(), back.payload)
    }

    @Test
    fun decrypt_rejectsAnyChangedByte() {
        val datagram = crypto.encrypt(packet("payload".encodeToByteArray()))
        for (index in datagram.indices) {
            val changed = datagram.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            assertThrows("byte $index", MoshCryptoException::class.java) { crypto.decrypt(changed) }
        }
        // Still usable afterwards.
        crypto.decrypt(datagram)
    }

    @Test
    fun decrypt_rejectsAnotherKey() {
        val datagram = MoshCrypto(ByteArray(16)).encrypt(packet(ByteArray(5)))
        assertThrows(MoshCryptoException::class.java) { crypto.decrypt(datagram) }
    }

    @Test
    fun decrypt_rejectsTruncatedDatagrams() {
        val datagram = crypto.encrypt(packet(ByteArray(0)))
        assertEquals(28, datagram.size)
        for (length in 0..27) {
            assertThrows(MoshCryptoException::class.java) { crypto.decrypt(datagram, length) }
        }
        assertThrows(MoshCryptoException::class.java) { crypto.decrypt(datagram, 29) }
    }

    @Test
    fun key_isDecodedFromBase64() {
        assertArrayEquals(ByteArray(16), MoshCrypto.parseBase64Key("AAAAAAAAAAAAAAAAAAAAAA"))
        assertArrayEquals(key, MoshCrypto.parseBase64Key("AAECAwQFBgcICQoLDA0ODw"))
    }

    @Test
    fun key_isRejectedUnlessItIsAnEncoded128BitKey() {
        val bad = listOf(
            "",
            "AAECAwQFBgcICQoLDA0OD", // 21 characters
            "AAECAwQFBgcICQoLDA0ODw==",
            "AAECAwQFBgcICQoLDA0OD!",
            "AAECAwQFBgcICQoLDA0ODx", // bits set beyond the 128th
            "AAECAwQFBgcICQoLDA0O==",
        )
        for (text in bad) {
            assertThrows(text, MoshCryptoException::class.java) { MoshCrypto.parseBase64Key(text) }
        }
        assertThrows(MoshCryptoException::class.java) { MoshCrypto(ByteArray(15)) }
    }

    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
