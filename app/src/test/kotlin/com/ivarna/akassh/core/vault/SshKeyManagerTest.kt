package com.ivarna.akassh.core.vault

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.generators.SCrypt
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Provider
import java.security.Security
import java.security.spec.InvalidKeySpecException
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Private keys are made on the spot, so none (not even a throwaway) is in the repository. */
class SshKeyManagerTest {

    private fun blobOf(record: SshKeyRecord): ByteArray =
        Base64.getDecoder().decode(record.publicKeyOpenSsh.split(" ")[1])

    /** Loads the record the way a connection does, and signs with it. */
    private fun assertUsable(record: SshKeyRecord) {
        val loaded = KeyPair.load(JSch(), record.privateKeyPem.encodeToByteArray(), null)
        assertEquals(record.passphrase != null, loaded.isEncrypted)
        assertTrue(loaded.decrypt(record.passphrase?.encodeToByteArray()))
        assertNotNull(loaded.getSignature("data".encodeToByteArray()))
        assertTrue(loaded.publicKeyBlob.contentEquals(blobOf(record)))
        assertEquals(record.fingerprintSha256, SshKeyManager.computeSha256Fingerprint(blobOf(record)))
    }

    private fun import(text: String, passphrase: String? = null) =
        SshKeyManager.importPrivateKey("imported", text, passphrase)

    private fun imported(text: String, passphrase: String? = null) =
        (import(text, passphrase) as KeyImportResult.Ok).record

    /** An RSA key in the traditional `BEGIN RSA PRIVATE KEY` format. */
    private fun rsaPem(passphrase: String? = null): String {
        val out = ByteArrayOutputStream()
        KeyPair.genKeyPair(JSch(), KeyPair.RSA, 2048).writePrivateKey(out, passphrase?.encodeToByteArray())
        return out.toByteArray().decodeToString()
    }

    /** From BouncyCastle: like OpenSSL, and unlike the JDK, it puts the public point into EC keys. */
    private fun pkcs8(algorithm: String, bits: Int): String {
        val generator = KeyPairGenerator.getInstance(algorithm, BouncyCastleProvider())
        val key = generator.apply { initialize(bits) }.generateKeyPair().private
        val body = Base64.getMimeEncoder(64, "\n".encodeToByteArray()).encodeToString(key.encoded)
        return "-----BEGIN PRIVATE KEY-----\n$body\n-----END PRIVATE KEY-----\n"
    }

    @Test
    fun fingerprint_matchesSshKeygen() {
        val blob = "AAAAC3NzaC1lZDI1NTE5AAAAIFMGzeLMoDTHXmPSQRfpuHLrLhmfH3yh5fvx1i+1r9AY"
        assertEquals(
            "SHA256:vFBcg4phq1DfwuhbgOMB0lrRlmHCyUrVUv4qAU3naes",
            SshKeyManager.computeSha256Fingerprint(Base64.getDecoder().decode(blob)),
        )
    }

    @Test
    fun generate_ed25519() {
        val record = SshKeyManager.generateKey("my phone", KeyAlgorithm.ED25519)
        assertEquals("my phone", record.name)
        assertEquals(KeyAlgorithm.ED25519, record.algorithm)
        assertTrue(record.publicKeyOpenSsh.startsWith("ssh-ed25519 AAAA"))
        assertTrue(record.publicKeyOpenSsh.endsWith(" my phone"))
        assertTrue(record.privateKeyPem.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----"))
        assertTrue(Regex("SHA256:[A-Za-z0-9+/]{43}").matches(record.fingerprintSha256))
        assertNull(record.passphrase)
        assertTrue(record.createdAt > 0)
        assertUsable(record)
    }

    @Test
    fun generate_rsa4096() {
        val record = SshKeyManager.generateKey("rsa", KeyAlgorithm.RSA)
        assertEquals(KeyAlgorithm.RSA, record.algorithm)
        assertTrue(record.publicKeyOpenSsh.startsWith("ssh-rsa AAAA"))
        assertTrue(record.privateKeyPem.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----"))
        assertEquals(4096, KeyPair.load(JSch(), record.privateKeyPem.encodeToByteArray(), null).keySize)
        assertUsable(record)
    }

    @Test
    fun generate_ecdsa256() {
        val record = SshKeyManager.generateKey("ec", KeyAlgorithm.ECDSA)
        assertEquals(KeyAlgorithm.ECDSA, record.algorithm)
        assertTrue(record.publicKeyOpenSsh.startsWith("ecdsa-sha2-nistp256 AAAA"))
        assertUsable(record)
    }

    @Test
    fun generate_withPassphrase_encryptsThePrivateKey() {
        val record = SshKeyManager.generateKey("locked", KeyAlgorithm.ED25519, "pässword")
        assertEquals("pässword", record.passphrase)
        assertUsable(record)
        assertFalse(
            KeyPair.load(JSch(), record.privateKeyPem.encodeToByteArray(), null).decrypt("other".encodeToByteArray()),
        )
    }

    @Test
    fun generate_withEmptyPassphrase_isUnencrypted() {
        val record = SshKeyManager.generateKey("open", KeyAlgorithm.ED25519, "")
        assertNull(record.passphrase)
        assertUsable(record)
    }

    @Test
    fun generate_makesANewKeyEachTime() {
        val first = SshKeyManager.generateKey("a", KeyAlgorithm.ED25519)
        val second = SshKeyManager.generateKey("a", KeyAlgorithm.ED25519)
        assertFalse(first.id == second.id)
        assertFalse(first.fingerprintSha256 == second.fingerprintSha256)
    }

    @Test
    fun nameWithLineBreaks_cantAddAnAuthorizedKeysEntry() {
        val record = SshKeyManager.generateKey("a\nssh-rsa AAAA evil\r\n", KeyAlgorithm.ED25519)
        assertEquals(1, record.publicKeyOpenSsh.lines().size)
        assertTrue(record.publicKeyOpenSsh.endsWith(" a ssh-rsa AAAA evil"))
    }

    @Test
    fun import_openSshKeys() {
        for (algorithm in listOf(KeyAlgorithm.ED25519, KeyAlgorithm.ECDSA)) {
            val original = SshKeyManager.generateKey("original", algorithm)
            val record = imported(original.privateKeyPem)
            assertEquals("imported", record.name)
            assertEquals(algorithm, record.algorithm)
            assertEquals(original.fingerprintSha256, record.fingerprintSha256)
            assertTrue(record.publicKeyOpenSsh.endsWith(" imported"))
            assertUsable(record)
        }
    }

    @Test
    fun import_encryptedKey_needsTheRightPassphrase() {
        val original = SshKeyManager.generateKey("original", KeyAlgorithm.ED25519, "secret")
        val text = original.privateKeyPem
        assertEquals(KeyImportResult.PassphraseRequired, import(text))
        assertEquals(KeyImportResult.PassphraseRequired, import(text, ""))
        assertEquals(KeyImportResult.WrongPassphrase, import(text, "Secret"))

        val record = imported(text, "secret")
        assertEquals("secret", record.passphrase)
        assertEquals(original.fingerprintSha256, record.fingerprintSha256)
        assertUsable(record)
    }

    @Test
    fun import_traditionalPem() {
        val plain = imported(rsaPem())
        assertEquals(KeyAlgorithm.RSA, plain.algorithm)
        assertUsable(plain)

        val locked = rsaPem("secret")
        assertEquals(KeyImportResult.PassphraseRequired, import(locked))
        assertEquals(KeyImportResult.WrongPassphrase, import(locked, "wrong"))
        assertUsable(imported(locked, "secret"))
    }

    /** What a wrong passphrase makes of a key can name such a length as well. */
    @Test
    fun import_keyThatNamesAHugeLength_isUnreadable() {
        // SEQUENCE { INTEGER 0, INTEGER of 2 GiB }
        val pem = "-----BEGIN RSA PRIVATE KEY-----\nMAsCAQAChH////8A\n-----END RSA PRIVATE KEY-----\n"
        assertTrue(import(pem) is KeyImportResult.InvalidKey)
    }

    @Test
    fun import_pkcs8() {
        val rsa = imported(pkcs8("RSA", 2048))
        assertEquals(KeyAlgorithm.RSA, rsa.algorithm)
        assertTrue(rsa.publicKeyOpenSsh.startsWith("ssh-rsa AAAA"))
        assertUsable(rsa)

        val ec = imported(pkcs8("EC", 256))
        assertEquals(KeyAlgorithm.ECDSA, ec.algorithm)
        assertUsable(ec)
    }

    @Test
    fun import_unencryptedKey_ignoresAPassphrase() {
        val record = imported(SshKeyManager.generateKey("a", KeyAlgorithm.ED25519).privateKeyPem, "unneeded")
        assertNull(record.passphrase)
        assertUsable(record)
    }

    @Test
    fun import_toleratesPastingDamage() {
        val original = SshKeyManager.generateKey("a", KeyAlgorithm.ED25519)
        val pasted = "\n" + original.privateKeyPem.trim().lines().joinToString("\r\n") { "    $it " }
        val record = imported(pasted)
        assertEquals(original.fingerprintSha256, record.fingerprintSha256)
        assertUsable(record)
    }

    /** A throwaway key whose base64 spells `BEGI`, as about one Ed25519 key in 50,000 does. */
    @Test
    fun import_openSshKey_whoseBodySpellsAMarker() {
        val body = """
            b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZWQyNTUx
            OQAAACDopD94HKfWxJvoTCqHeI2mfQg+X1scDf7oFqbuQRBiDAAAAIgSgzRdEoM0XQAAAAtzc2gt
            ZWQyNTUxOQAAACDopD94HKfWxJvoTCqHeI2mfQg+X1scDf7oFqbuQRBiDAAAAEBzNffZ1yJSQRKJ
            miKwpe2OYsAH/2XcPcZ5Pim1qeJt3eikP3gcp9bEm+hMKod4jaZ9CD5fWxwN/ugWpu5BEGIMAAAA
            AAECAwQF
        """.trimIndent()
        val pem = "-----BEGIN OPENSSH PRIVATE KEY-----\n$body\n-----END OPENSSH PRIVATE KEY-----\n"
        assertUsable(imported(pem))

        // JSch takes the type from a marker before the header, so that stays refused.
        assertTrue(import("-----\nBEGIN RSA\n$pem") is KeyImportResult.InvalidKey)
        assertTrue(import("$pem-----BEGIN RSA PRIVATE KEY-----\n") is KeyImportResult.InvalidKey)
    }

    @Test
    fun import_rejectsWhatIsNotAPrivateKey() {
        val key = SshKeyManager.generateKey("a", KeyAlgorithm.ED25519)
        val notKeys = listOf(
            "",
            "  \n ",
            "hello",
            key.publicKeyOpenSsh,
            key.privateKeyPem.take(120),
            "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAA\n-----END OPENSSH PRIVATE KEY-----",
            "-----BEGIN RSA PRIVATE KEY-----\n!!!!\n-----END RSA PRIVATE KEY-----",
            "-----BEGIN PRIVATE KEY-----\n-----END PRIVATE KEY-----",
        )
        for (text in notKeys) {
            assertTrue("accepted: $text", import(text) is KeyImportResult.InvalidKey)
        }
    }

    @Test
    fun import_rejectsDsa() {
        val out = ByteArrayOutputStream()
        KeyPair.genKeyPair(JSch(), KeyPair.DSA, 1024).writePrivateKey(out)
        assertTrue(import(out.toByteArray().decodeToString()) is KeyImportResult.InvalidKey)
    }

    @Test
    fun bouncyCastle_isRegistered_butNeverFirst() {
        SshKeyManager.computeSha256Fingerprint(ByteArray(0))
        val names = Security.getProviders().map { it.name }
        assertEquals(1, names.count { it == "BC" })
        assertTrue(names.indexOf("BC") > 0)
    }

    @Test
    fun keyOperations_replaceCutDownBcStubLast() {
        val bcName = BouncyCastleProvider.PROVIDER_NAME
        val samplePem = SshKeyManager.generateKey("seed", KeyAlgorithm.ED25519).privateKeyPem
        try {
            Security.removeProvider(bcName)
            Security.insertProviderAt(CutDownBcProvider(), 2)
            SshKeyManager.generateKey("after-stub", KeyAlgorithm.ED25519)
            val afterGenerate = Security.getProviders()
            assertEquals(1, afterGenerate.count { it.name == bcName })
            assertTrue("Expected full BouncyCastleProvider last after generateKey", afterGenerate.last() is BouncyCastleProvider)

            Security.removeProvider(bcName)
            Security.insertProviderAt(CutDownBcProvider(), 2)
            assertTrue(SshKeyManager.importPrivateKey("imported", samplePem) is KeyImportResult.Ok)
            val afterImport = Security.getProviders()
            assertEquals(1, afterImport.count { it.name == bcName })
            assertTrue("Expected full BouncyCastleProvider last after importPrivateKey", afterImport.last() is BouncyCastleProvider)
        } finally {
            if (Security.getProvider(bcName) !is BouncyCastleProvider) {
                Security.removeProvider(bcName)
                Security.addProvider(BouncyCastleProvider())
            }
        }
    }

    @Test
    fun bouncyCastlePbkdf2_rejectsExcessiveIterationCount_cve202617508() {
        SshCryptoSupport.ensureBouncyCastleProvider()
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256", BouncyCastleProvider.PROVIDER_NAME)
        // BouncyCastle 1.86 (CVE-2026-17508) enforces org.bouncycastle.pbe.max_iteration_count
        // (default 10,000,000) and rejects higher counts immediately with InvalidKeySpecException.
        val spec = PBEKeySpec("pw".toCharArray(), ByteArray(16) { 1 }, 10_000_001, 256)
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "bc-pbkdf2-test").apply { isDaemon = true }
        }
        try {
            val future = executor.submit<Throwable?> {
                try {
                    factory.generateSecret(spec)
                    null
                } catch (t: Throwable) {
                    t
                }
            }
            val thrown = try {
                future.get(1, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                null
            }
            assertTrue(
                "Expected BouncyCastle PBKDF2 to immediately reject >10,000,000 iterations (CVE-2026-17508), got: $thrown",
                thrown is InvalidKeySpecException,
            )
        } finally {
            executor.shutdownNow()
        }
    }

    private fun buildPpkV3(
        keyDerivation: String = "Argon2id",
        memoryKb: String = "8192",
        passes: String = "2",
        parallelism: String = "1",
        encryption: String = "aes256-cbc",
        extraPrefixHeader: String = "",
        extraTrailingHeader: String = "",
    ): String {
        val generated = SshKeyManager.generateKey("ppk-seed", KeyAlgorithm.ED25519)
        val pubBlob = blobOf(generated)
        val pubB64 = Base64.getEncoder().encodeToString(pubBlob)
        val dummyPrivB64 = Base64.getEncoder().encodeToString(ByteArray(48) { 0x42 })
        return buildString {
            if (extraPrefixHeader.isNotEmpty()) appendLine(extraPrefixHeader)
            appendLine("PuTTY-User-Key-File-3: ssh-ed25519")
            appendLine("Encryption: $encryption")
            appendLine("Comment: test")
            appendLine("Public-Lines: 1")
            appendLine(pubB64)
            if (encryption != "none") {
                appendLine("Key-Derivation: $keyDerivation")
                appendLine("Argon2-Memory: $memoryKb")
                appendLine("Argon2-Passes: $passes")
                appendLine("Argon2-Parallelism: $parallelism")
                appendLine("Argon2-Salt: 00112233445566778899aabbccddeeff")
            }
            appendLine("Private-Lines: 1")
            appendLine(dummyPrivB64)
            if (extraTrailingHeader.isNotEmpty()) appendLine(extraTrailingHeader)
            appendLine("Private-MAC: " + "00".repeat(32))
        }
    }

    private fun extractEd25519PubAndSeed(): Pair<ByteArray, ByteArray> {
        val kp = KeyPair.genKeyPair(JSch(), KeyPair.ED25519)
        try {
            val pubBlob = kp.publicKeyBlob
            val openssh = ByteArrayOutputStream().also { kp.writeOpenSSHv1PrivateKey(it, null) }.toByteArray().decodeToString()
            val body = openssh.lines().filterNot { it.startsWith("-----") }.joinToString("")
            val raw = Base64.getDecoder().decode(body)
            // Extract the 32-byte Ed25519 seed from the OpenSSH v1 private section:
            // magic (15) + cipher + kdf + kdfopts + nkeys(4) + pubkey + privblob; inside privblob:
            // check1(4) + check2(4) + keytype("ssh-ed25519") + pub(32) + priv(64 = seed32 || pub32).
            var pos = 15
            fun readStr(): ByteArray {
                val len = ((raw[pos].toInt() and 0xff) shl 24) or
                    ((raw[pos + 1].toInt() and 0xff) shl 16) or
                    ((raw[pos + 2].toInt() and 0xff) shl 8) or
                    (raw[pos + 3].toInt() and 0xff)
                pos += 4
                return raw.copyOfRange(pos, pos + len).also { pos += len }
            }
            readStr() // cipher
            readStr() // kdf
            readStr() // kdfopts
            pos += 4 // nkeys
            readStr() // pub
            val privSection = readStr()
            var p = 8 // check ints
            fun readPrivStr(): ByteArray {
                val len = ((privSection[p].toInt() and 0xff) shl 24) or
                    ((privSection[p + 1].toInt() and 0xff) shl 16) or
                    ((privSection[p + 2].toInt() and 0xff) shl 8) or
                    (privSection[p + 3].toInt() and 0xff)
                p += 4
                return privSection.copyOfRange(p, p + len).also { p += len }
            }
            readPrivStr() // ssh-ed25519
            readPrivStr() // pub32
            val seed32 = readPrivStr().copyOfRange(0, 32)
            return pubBlob to seed32
        } finally {
            kp.dispose()
        }
    }

    private fun buildValidPpkV2(
        passphrase: String?,
        comment: String = "test-ppk2",
    ): String {
        val (pubBlob, seed32) = extractEd25519PubAndSeed()
        val encryption = if (passphrase == null) "none" else "aes256-cbc"
        val privPlain = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(seed32.size)
                write(seed32)
                if (passphrase != null) {
                    // Pad to 16-byte AES block boundary (36 -> 48 bytes).
                    write(ByteArray(12))
                }
            }
        }.toByteArray()

        val privWire = if (passphrase == null) {
            privPlain
        } else {
            val pw = passphrase.encodeToByteArray()
            val h0 = MessageDigest.getInstance("SHA-1").run {
                update(byteArrayOf(0, 0, 0, 0))
                update(pw)
                digest()
            }
            val h1 = MessageDigest.getInstance("SHA-1").run {
                update(byteArrayOf(0, 0, 0, 1))
                update(pw)
                digest()
            }
            val encKey = (h0 + h1).copyOfRange(0, 32)
            Cipher.getInstance("AES/CBC/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(encKey, "AES"), IvParameterSpec(ByteArray(16)))
                doFinal(privPlain)
            }
        }

        val macKey = MessageDigest.getInstance("SHA-1").run {
            update("putty-private-key-file-mac-key".encodeToByteArray())
            if (passphrase != null) update(passphrase.encodeToByteArray())
            digest()
        }
        val macData = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                fun writeSshBytes(b: ByteArray) {
                    writeInt(b.size)
                    write(b)
                }
                writeSshBytes("ssh-ed25519".encodeToByteArray())
                writeSshBytes(encryption.encodeToByteArray())
                writeSshBytes(comment.encodeToByteArray())
                writeSshBytes(pubBlob)
                writeSshBytes(privPlain)
            }
        }.toByteArray()
        val macHex = Mac.getInstance("HmacSHA1").run {
            init(SecretKeySpec(macKey, "HmacSHA1"))
            doFinal(macData)
        }.joinToString("") { "%02x".format(it) }

        val pubLines = Base64.getMimeEncoder(64, "\n".encodeToByteArray()).encodeToString(pubBlob).lines()
        val privLines = Base64.getMimeEncoder(64, "\n".encodeToByteArray()).encodeToString(privWire).lines()
        return buildString {
            appendLine("PuTTY-User-Key-File-2: ssh-ed25519")
            appendLine("Encryption: $encryption")
            appendLine("Comment: $comment")
            appendLine("Public-Lines: ${pubLines.size}")
            pubLines.forEach(::appendLine)
            appendLine("Private-Lines: ${privLines.size}")
            privLines.forEach(::appendLine)
            appendLine("Private-MAC: $macHex")
        }
    }

    private fun buildValidPlainPpkV3(comment: String = "test-ppk3"): String {
        val (pubBlob, seed32) = extractEd25519PubAndSeed()
        val privPlain = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(seed32.size)
                write(seed32)
            }
        }.toByteArray()
        val macData = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                fun writeSshBytes(b: ByteArray) {
                    writeInt(b.size)
                    write(b)
                }
                writeSshBytes("ssh-ed25519".encodeToByteArray())
                writeSshBytes("none".encodeToByteArray())
                writeSshBytes(comment.encodeToByteArray())
                writeSshBytes(pubBlob)
                writeSshBytes(privPlain)
            }
        }.toByteArray()
        // RFC 2104: HMAC-SHA256 with a 0-byte key zero-pads to the 64-byte block size.
        val macHex = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(ByteArray(64), "HmacSHA256"))
            doFinal(macData)
        }.joinToString("") { "%02x".format(it) }

        val pubLines = Base64.getMimeEncoder(64, "\n".encodeToByteArray()).encodeToString(pubBlob).lines()
        val privLines = Base64.getMimeEncoder(64, "\n".encodeToByteArray()).encodeToString(privPlain).lines()
        return buildString {
            appendLine("PuTTY-User-Key-File-3: ssh-ed25519")
            appendLine("Encryption: none")
            appendLine("Comment: $comment")
            appendLine("Public-Lines: ${pubLines.size}")
            pubLines.forEach(::appendLine)
            appendLine("Private-Lines: ${privLines.size}")
            privLines.forEach(::appendLine)
            appendLine("Private-MAC: $macHex")
        }
    }

    private fun buildValidEncryptedPpkV3(passphrase: String, comment: String = "test"): String {
        val (pubBlob, seed32) = extractEd25519PubAndSeed()
        val privPlain = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(seed32.size)
                write(seed32)
                // Pad to 16-byte AES block boundary (36 -> 48 bytes).
                write(ByteArray(12))
            }
        }.toByteArray()

        val salt = ByteArray(16) { (it + 1).toByte() }
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(salt)
            .withMemoryAsKB(8192)
            .withIterations(2)
            .withParallelism(1)
            .build()
        val derived = ByteArray(80)
        Argon2BytesGenerator().apply { init(params) }.generateBytes(passphrase.encodeToByteArray(), derived)
        val encKey = derived.copyOfRange(0, 32)
        val iv = derived.copyOfRange(32, 48)
        val macKey = derived.copyOfRange(48, 80)

        val encryptedPriv = Cipher.getInstance("AES/CBC/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(encKey, "AES"), IvParameterSpec(iv))
            doFinal(privPlain)
        }
        val macData = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                fun writeSshBytes(b: ByteArray) {
                    writeInt(b.size)
                    write(b)
                }
                writeSshBytes("ssh-ed25519".encodeToByteArray())
                writeSshBytes("aes256-cbc".encodeToByteArray())
                writeSshBytes(comment.encodeToByteArray())
                writeSshBytes(pubBlob)
                writeSshBytes(privPlain)
            }
        }.toByteArray()
        val macHex = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(macKey, "HmacSHA256"))
            doFinal(macData)
        }.joinToString("") { "%02x".format(it) }

        val pubLines = Base64.getMimeEncoder(64, "\n".encodeToByteArray()).encodeToString(pubBlob).lines()
        val privLines = Base64.getMimeEncoder(64, "\n".encodeToByteArray()).encodeToString(encryptedPriv).lines()
        val saltHex = salt.joinToString("") { "%02x".format(it) }
        return buildString {
            appendLine("PuTTY-User-Key-File-3: ssh-ed25519")
            appendLine("Encryption: aes256-cbc")
            appendLine("Comment: $comment")
            appendLine("Public-Lines: ${pubLines.size}")
            pubLines.forEach(::appendLine)
            appendLine("Key-Derivation: Argon2id")
            appendLine("Argon2-Memory: 8192")
            appendLine("Argon2-Passes: 2")
            appendLine("Argon2-Parallelism: 1")
            appendLine("Argon2-Salt: $saltHex")
            appendLine("Private-Lines: ${privLines.size}")
            privLines.forEach(::appendLine)
            appendLine("Private-MAC: $macHex")
        }
    }

    private fun buildEncryptedPkcs8Pem(
        kdfOid: String,
        kdfParams: DERSequence,
        ciphertext: ByteArray = ByteArray(32) { 0x55 },
        iv: ByteArray = ByteArray(16) { 0x11 },
        outerAlgOid: String = "1.2.840.113549.1.5.13", // PBES2
        prefix: String = "",
    ): String {
        val outerAlg = if (outerAlgOid == "1.2.840.113549.1.5.13") {
            val kdfAlgId = DERSequence(arrayOf<ASN1Encodable>(ASN1ObjectIdentifier(kdfOid), kdfParams))
            val encAlgId = DERSequence(
                arrayOf<ASN1Encodable>(
                    ASN1ObjectIdentifier("2.16.840.1.101.3.4.1.2"), // aes128-CBC
                    DEROctetString(iv),
                ),
            )
            val pbes2Params = DERSequence(arrayOf<ASN1Encodable>(kdfAlgId, encAlgId))
            DERSequence(arrayOf<ASN1Encodable>(ASN1ObjectIdentifier(outerAlgOid), pbes2Params))
        } else {
            DERSequence(arrayOf<ASN1Encodable>(ASN1ObjectIdentifier(outerAlgOid), kdfParams))
        }
        val epki = DERSequence(arrayOf<ASN1Encodable>(outerAlg, DEROctetString(ciphertext)))
        val body = Base64.getMimeEncoder(64, "\n".encodeToByteArray()).encodeToString(epki.encoded)
        return "${prefix}-----BEGIN ENCRYPTED PRIVATE KEY-----\n$body\n-----END ENCRYPTED PRIVATE KEY-----\n"
    }

    private fun buildValidEncryptedPkcs8Pbkdf2(
        passphrase: String,
        iterations: Int = 2048,
        algorithm: String = "RSA",
        bits: Int = 2048,
    ): String {
        val key = KeyPairGenerator.getInstance(algorithm, BouncyCastleProvider())
            .apply { initialize(bits) }
            .generateKeyPair().private.encoded
        val salt = ByteArray(16) { (it + 3).toByte() }
        val iv = ByteArray(16) { (it + 7).toByte() }
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(passphrase.toCharArray(), salt, iterations, 128)).encoded
        val ciphertext = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(derived, "AES"), IvParameterSpec(iv))
            doFinal(key)
        }
        val prf = DERSequence(
            arrayOf<ASN1Encodable>(
                ASN1ObjectIdentifier("1.2.840.113549.2.9"), // hmacWithSHA256
                DERNull.INSTANCE,
            ),
        )
        val pbkdf2Params = DERSequence(
            arrayOf<ASN1Encodable>(
                DEROctetString(salt),
                ASN1Integer(iterations.toLong()),
                prf,
            ),
        )
        return buildEncryptedPkcs8Pem("1.2.840.113549.1.5.12", pbkdf2Params, ciphertext, iv)
    }

    private fun buildValidEncryptedPkcs8Scrypt(passphrase: String, cost: Int = 16384, blockSize: Int = 8, parallel: Int = 1): String {
        val key = KeyPairGenerator.getInstance("RSA", BouncyCastleProvider())
            .apply { initialize(2048) }
            .generateKeyPair().private.encoded
        val salt = ByteArray(16) { (it + 5).toByte() }
        val iv = ByteArray(16) { (it + 9).toByte() }
        val derived = SCrypt.generate(passphrase.encodeToByteArray(), salt, cost, blockSize, parallel, 16)
        val ciphertext = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(derived, "AES"), IvParameterSpec(iv))
            doFinal(key)
        }
        val scryptParams = DERSequence(
            arrayOf<ASN1Encodable>(
                DEROctetString(salt),
                ASN1Integer(cost.toLong()),
                ASN1Integer(blockSize.toLong()),
                ASN1Integer(parallel.toLong()),
            ),
        )
        return buildEncryptedPkcs8Pem("1.3.6.1.4.1.11591.4.11", scryptParams, ciphertext, iv)
    }

    private fun buildOpenSshV1WithBcryptRounds(
        rounds: Int,
        kdfName: String = "bcrypt",
        prefix: String = "",
    ): String {
        val pubBlob = blobOf(SshKeyManager.generateKey("openssh-seed", KeyAlgorithm.ED25519))
        val kdfOpts = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                val salt = ByteArray(16) { 0x0a }
                writeInt(salt.size)
                write(salt)
                writeInt(rounds)
            }
        }.toByteArray()
        val payload = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                fun writeSshBytes(b: ByteArray) {
                    writeInt(b.size)
                    write(b)
                }
                write("openssh-key-v1\u0000".encodeToByteArray())
                writeSshBytes("aes256-ctr".encodeToByteArray())
                writeSshBytes(kdfName.encodeToByteArray())
                writeSshBytes(kdfOpts)
                writeInt(1)
                writeSshBytes(pubBlob)
                writeSshBytes(ByteArray(128) { 0x77 })
            }
        }.toByteArray()
        val body = Base64.getMimeEncoder(70, "\n".encodeToByteArray()).encodeToString(payload)
        return "${prefix}-----BEGIN OPENSSH PRIVATE KEY-----\n$body\n-----END OPENSSH PRIVATE KEY-----\n"
    }

    @Test
    fun import_rejectsExcessivePuttyArgon2Params_sec003() {
        val excessive = listOf(
            "excessive memory (2 GiB)" to buildPpkV3(memoryKb = "2097152", passes = "1", parallelism = "1"),
            "memory just above 64 MiB" to buildPpkV3(memoryKb = "65537", passes = "1", parallelism = "1"),
            "excessive passes" to buildPpkV3(memoryKb = "8192", passes = "65", parallelism = "1"),
            "excessive parallelism" to buildPpkV3(memoryKb = "8192", passes = "1", parallelism = "17"),
            "zero memory" to buildPpkV3(memoryKb = "0", passes = "1", parallelism = "1"),
            "negative passes" to buildPpkV3(memoryKb = "8192", passes = "-1", parallelism = "1"),
            "smuggled trailing Argon2-Memory" to buildPpkV3(
                memoryKb = "8192",
                passes = "1",
                parallelism = "1",
                extraTrailingHeader = "Argon2-Memory: 2097152",
            ),
            "prefixed header before PPKv3" to buildPpkV3(
                memoryKb = "2097152",
                passes = "1",
                parallelism = "1",
                extraPrefixHeader = "Note: crafted",
            ),
            "unsupported KDF name" to buildPpkV3(keyDerivation = "Argon99", memoryKb = "8192", passes = "1", parallelism = "1"),
        )
        for ((label, ppk) in excessive) {
            assertTrue(
                "Expected InvalidKey (null passphrase) for $label, got ${import(ppk, null)}",
                import(ppk, null) is KeyImportResult.InvalidKey,
            )
            assertTrue(
                "Expected InvalidKey (with passphrase) for $label, got ${import(ppk, "pw")}",
                import(ppk, "pw") is KeyImportResult.InvalidKey,
            )
        }
    }

    @Test
    fun import_rejectsExcessivePkcs8ScryptPbkdf2AndOpensshBcrypt_sec018() {
        val salt = DEROctetString(ByteArray(16) { 0x01 })
        val scryptOid = "1.3.6.1.4.1.11591.4.11"
        val pbkdf2Oid = "1.2.840.113549.1.5.12"

        val excessive = listOf(
            "PKCS#8 SCrypt 8 GiB OOM bomb" to buildEncryptedPkcs8Pem(
                scryptOid,
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(1_048_576), ASN1Integer(64), ASN1Integer(1))),
            ),
            "PKCS#8 SCrypt 256 MiB via parallelism" to buildEncryptedPkcs8Pem(
                scryptOid,
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(65_536), ASN1Integer(8), ASN1Integer(4))),
            ),
            "PKCS#8 SCrypt blockSize > 32" to buildEncryptedPkcs8Pem(
                scryptOid,
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(1024), ASN1Integer(33), ASN1Integer(1))),
            ),
            "PKCS#8 SCrypt parallel > 16" to buildEncryptedPkcs8Pem(
                scryptOid,
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(1024), ASN1Integer(8), ASN1Integer(17))),
            ),
            "PKCS#8 SCrypt non-power-of-two cost" to buildEncryptedPkcs8Pem(
                scryptOid,
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(12), ASN1Integer(8), ASN1Integer(1))),
            ),
            "PKCS#8 SCrypt with leading text before BEGIN" to buildEncryptedPkcs8Pem(
                scryptOid,
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(1_048_576), ASN1Integer(64), ASN1Integer(1))),
                prefix = "Leading comment before PEM\n",
            ),
            "PKCS#8 PBKDF2 2B iterations" to buildEncryptedPkcs8Pem(
                pbkdf2Oid,
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(2_000_000_000L))),
            ),
            "PKCS#8 PBKDF2 iterations just above 2M cap" to buildEncryptedPkcs8Pem(
                pbkdf2Oid,
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(2_000_001L))),
            ),
            "PKCS#8 PBKDF2 zero iterations" to buildEncryptedPkcs8Pem(
                pbkdf2Oid,
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(0L))),
            ),
            "PKCS#8 PBKDF2 BigInteger overflow iterations" to buildEncryptedPkcs8Pem(
                pbkdf2Oid,
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(BigInteger.ONE.shiftLeft(80)))),
            ),
            "PKCS#8 unknown PBES2 KDF OID" to buildEncryptedPkcs8Pem(
                "1.2.840.113549.1.5.99",
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(1000L))),
            ),
            "PKCS#8 non-PBES2 outer OID" to buildEncryptedPkcs8Pem(
                pbkdf2Oid,
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(1000L))),
                outerAlgOid = "1.2.840.113549.1.5.3",
            ),
            "OpenSSH v1 bcrypt 1,048,576 rounds" to buildOpenSshV1WithBcryptRounds(1_048_576),
            "OpenSSH v1 bcrypt 1,025 rounds" to buildOpenSshV1WithBcryptRounds(1_025),
            "OpenSSH v1 bcrypt 0 rounds" to buildOpenSshV1WithBcryptRounds(0),
            "OpenSSH v1 bcrypt negative/unsigned rounds" to buildOpenSshV1WithBcryptRounds(Int.MIN_VALUE),
            "OpenSSH v1 bcrypt with leading text" to buildOpenSshV1WithBcryptRounds(
                1_048_576,
                prefix = "Comment line before PEM\n",
            ),
            "OpenSSH v1 unknown KDF name" to buildOpenSshV1WithBcryptRounds(16, kdfName = "argon2"),
            // Parser-differential bypass regression tests (SEC-003 / SEC-018):
            "PPKv3 encrypted Argon2 bomb with trailing not-a-header + Encryption: none" to (
                buildPpkV3(memoryKb = "2097152", passes = "1", parallelism = "1") +
                    "\nnot-a-header\nEncryption: none\n"
                ),
            "PKCS#8 SCrypt OOM bomb with smuggled CBC,BEGIN RSA header" to buildEncryptedPkcs8Pem(
                scryptOid,
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(1_048_576), ASN1Integer(64), ASN1Integer(1))),
            ).replace(
                "-----BEGIN ENCRYPTED PRIVATE KEY-----\n",
                "-----BEGIN ENCRYPTED PRIVATE KEY-----\nX: CBC,BEGIN RSA0000000\n\n",
            ),
            "PKCS#8 PBKDF2 2B iterations with smuggled CBC,BEGIN RSA header" to buildEncryptedPkcs8Pem(
                pbkdf2Oid,
                DERSequence(arrayOf<ASN1Encodable>(salt, ASN1Integer(2_000_000_000L))),
            ).replace(
                "-----BEGIN ENCRYPTED PRIVATE KEY-----\n",
                "-----BEGIN ENCRYPTED PRIVATE KEY-----\nX: CBC,BEGIN RSA0000000\n\n",
            ),
            "OpenSSH v1 bcrypt 1M rounds with smuggled CBC,BEGIN RSA header" to buildOpenSshV1WithBcryptRounds(1_048_576)
                .replace(
                    "-----BEGIN OPENSSH PRIVATE KEY-----\n",
                    "-----BEGIN OPENSSH PRIVATE KEY-----\nX: CBC,BEGIN RSA0000000\n\n",
                ),
            "OpenSSH v1 bcrypt 1M rounds with smuggled X: BEGIN RSA header" to buildOpenSshV1WithBcryptRounds(1_048_576)
                .replace(
                    "-----BEGIN OPENSSH PRIVATE KEY-----\n",
                    "-----BEGIN OPENSSH PRIVATE KEY-----\nX: BEGIN RSA\n\n",
                ),
        )
        for ((label, pem) in excessive) {
            assertTrue(
                "Expected InvalidKey (null passphrase) for $label, got ${import(pem, null)}",
                import(pem, null) is KeyImportResult.InvalidKey,
            )
            assertTrue(
                "Expected InvalidKey (with passphrase) for $label, got ${import(pem, "pw")}",
                import(pem, "pw") is KeyImportResult.InvalidKey,
            )
        }
    }

    @Test
    fun import_acceptsLegitimateEncryptedPkcs8AndPuttyV3Keys() {
        val ppk = buildValidEncryptedPpkV3("ppk-secret")
        assertEquals(KeyImportResult.PassphraseRequired, import(ppk, null))
        for (i in 0 until 8) {
            assertEquals(KeyImportResult.WrongPassphrase, import(ppk, "wrong-$i"))
        }
        val ppkRecord = imported(ppk, "ppk-secret")
        assertEquals(KeyAlgorithm.ED25519, ppkRecord.algorithm)
        assertUsable(ppkRecord)

        val pbkdf2Pem = buildValidEncryptedPkcs8Pbkdf2("pkcs8-secret", iterations = 2048)
        assertEquals(KeyImportResult.PassphraseRequired, import(pbkdf2Pem, null))
        assertEquals(KeyImportResult.WrongPassphrase, import(pbkdf2Pem, "wrong"))
        val pbkdf2Record = imported(pbkdf2Pem, "pkcs8-secret")
        assertEquals(KeyAlgorithm.RSA, pbkdf2Record.algorithm)
        assertUsable(pbkdf2Record)

        val scryptPem = buildValidEncryptedPkcs8Scrypt("scrypt-secret", cost = 16384, blockSize = 8, parallel = 1)
        assertEquals(KeyImportResult.PassphraseRequired, import(scryptPem, null))
        assertEquals(KeyImportResult.WrongPassphrase, import(scryptPem, "wrong"))
        val scryptRecord = imported(scryptPem, "scrypt-secret")
        assertEquals(KeyAlgorithm.RSA, scryptRecord.algorithm)
        assertUsable(scryptRecord)
    }

    @Test
    fun import_puttyPpkV2_plainAndEncrypted_andPreservesCommentSpaces() {
        val plainPpk2 = buildValidPpkV2(passphrase = null, comment = "  plain v2 comment  ")
        val plainPasted = "\uFEFF" + plainPpk2.trimEnd('\n').replace("\n", "\r\n")
        val plainRecord = imported(plainPasted)
        assertEquals(KeyAlgorithm.ED25519, plainRecord.algorithm)
        assertNull(plainRecord.passphrase)
        assertTrue(plainRecord.privateKeyPem.contains("Comment:   plain v2 comment  \n"))
        assertUsable(plainRecord)

        val encryptedPpk2 = buildValidPpkV2(passphrase = "ppk2-secret", comment = "  encrypted v2 comment  ")
        val encryptedPasted = "\uFEFF" + encryptedPpk2.trimEnd('\n').replace("\n", "\r\n")
        assertEquals(KeyImportResult.PassphraseRequired, import(encryptedPasted, null))
        assertEquals(KeyImportResult.PassphraseRequired, import(encryptedPasted, ""))
        assertEquals(KeyImportResult.WrongPassphrase, import(encryptedPasted, "wrong-ppk2"))
        val encryptedRecord = imported(encryptedPasted, "ppk2-secret")
        assertEquals(KeyAlgorithm.ED25519, encryptedRecord.algorithm)
        assertEquals("ppk2-secret", encryptedRecord.passphrase)
        assertTrue(encryptedRecord.privateKeyPem.contains("Comment:   encrypted v2 comment  \n"))
        assertUsable(encryptedRecord)

        // Corrupted Private-Lines in plain PPKv2 is InvalidKey; corrupted ciphertext in encrypted PPKv2 fails decrypt.
        val corruptPlain = plainPpk2.replace(
            Regex("Private-Lines: 1\\n[^\\n]+"),
            "Private-Lines: 1\n" + Base64.getEncoder().encodeToString(byteArrayOf(0, 0, 0, 32)),
        )
        val corruptPlainResult = import(corruptPlain)
        assertTrue("Expected InvalidKey for truncated PPKv2 private key, got $corruptPlainResult", corruptPlainResult is KeyImportResult.InvalidKey)
        val corruptEncrypted = encryptedPpk2.replace(
            Regex("Private-Lines: 1\\n[^\\n]+"),
            "Private-Lines: 1\n" + Base64.getEncoder().encodeToString(ByteArray(48) { 0x5A }),
        )
        assertEquals(KeyImportResult.WrongPassphrase, import(corruptEncrypted, "ppk2-secret"))
    }

    @Test
    fun import_puttyPpkV3_plain_andCommentSpacesPreservedForMac() {
        val plainPpk3 = buildValidPlainPpkV3(comment = "  plain v3 comment  ")
        val plainPasted = "\uFEFF" + plainPpk3.trimEnd('\n').replace("\n", "\r\n")
        val plainRecord = imported(plainPasted)
        assertEquals(KeyAlgorithm.ED25519, plainRecord.algorithm)
        assertNull(plainRecord.passphrase)
        assertTrue(plainRecord.privateKeyPem.contains("Comment:   plain v3 comment  \n"))
        assertUsable(plainRecord)

        // Encrypted PPKv3 with leading/trailing spaces in Comment verifies normalize() does not trim PuTTY lines.
        val spacedEncryptedPpk3 = buildValidEncryptedPpkV3("ppk3-spaced", comment = "  spaced v3 comment  ")
        val pastedEncrypted = "\uFEFF" + spacedEncryptedPpk3.trimEnd('\n').replace("\n", "\r\n")
        val spacedRecord = imported(pastedEncrypted, "ppk3-spaced")
        assertEquals(KeyAlgorithm.ED25519, spacedRecord.algorithm)
        assertEquals("ppk3-spaced", spacedRecord.passphrase)
        assertTrue(spacedRecord.privateKeyPem.contains("Comment:   spaced v3 comment  \n"))
        assertUsable(spacedRecord)
    }

    @Test
    fun import_encryptedPkcs8_ecdsa_detectsAlgorithmAfterDecrypt() {
        val ecPem = buildValidEncryptedPkcs8Pbkdf2("ec-secret", iterations = 2048, algorithm = "EC", bits = 256)
        assertEquals(KeyImportResult.PassphraseRequired, import(ecPem, null))
        assertEquals(KeyImportResult.PassphraseRequired, import(ecPem, ""))
        assertEquals(KeyImportResult.WrongPassphrase, import(ecPem, "wrong-ec"))
        val record = imported(ecPem, "ec-secret")
        assertEquals(KeyAlgorithm.ECDSA, record.algorithm)
        assertEquals("ec-secret", record.passphrase)
        assertTrue(record.publicKeyOpenSsh.startsWith("ecdsa-sha2-nistp256 AAAA"))
        assertUsable(record)
    }

    @Test
    fun generateAndImport_zeroTransientKeyPassphraseAndKdfByteArrays() {
        val bufField = ByteArrayOutputStream::class.java.getDeclaredField("buf").apply { isAccessible = true }
        val generatedEncoded = mutableListOf<ByteArray>()
        var capturedPemStream: ByteArrayOutputStream? = null

        val generated = SshKeyManager.generateKeyInternal(
            name = "sec019-gen",
            algorithm = KeyAlgorithm.ED25519,
            passphrase = "gen-secret-passphrase",
            onBufferCreated = { capturedPemStream = it },
            encodeBytes = { s -> s.encodeToByteArray().also { generatedEncoded += it } },
        )
        assertEquals(1, generatedEncoded.size)
        assertTrue(
            "generateKey must zero transient passphrase ByteArray",
            generatedEncoded[0].all { it == 0.toByte() },
        )
        val pemBuf = bufField.get(capturedPemStream!!) as ByteArray
        assertTrue(
            "generateKey must zero ByteArrayOutputStream internal buffer holding private key PEM",
            pemBuf.all { it == 0.toByte() },
        )

        // Import encrypted OpenSSH key: both text encoding (KDF check + JSch load), decoded KDF bytes, and passphrase bytes.
        val importEncoded = mutableListOf<ByteArray>()
        val importDecoded = mutableListOf<ByteArray>()
        val okResult = SshKeyManager.importPrivateKeyInternal(
            name = "sec019-imp",
            privateKeyText = generated.privateKeyPem,
            passphrase = "gen-secret-passphrase",
            encodeBytes = { s -> s.encodeToByteArray().also { importEncoded += it } },
            decodeBase64 = { b -> Base64.getDecoder().decode(b).also { importDecoded += it } },
        )
        assertTrue("Expected KeyImportResult.Ok, got $okResult", okResult is KeyImportResult.Ok)
        assertTrue("Expected encoded transient arrays for key + passphrase", importEncoded.size >= 3)
        assertTrue(
            "importPrivateKey must zero all transient encoded key/passphrase ByteArrays",
            importEncoded.all { arr -> arr.all { it == 0.toByte() } },
        )
        assertEquals(1, importDecoded.size)
        assertTrue(
            "importPrivateKey KDF validation must zero decoded private key ByteArray",
            importDecoded[0].all { it == 0.toByte() },
        )

        // Import unencrypted OpenSSH key: decoded payload contains raw unencrypted private key material.
        val plain = SshKeyManager.generateKey("sec019-plain", KeyAlgorithm.ED25519)
        val plainDecoded = mutableListOf<ByteArray>()
        val plainEncoded = mutableListOf<ByteArray>()
        val plainResult = SshKeyManager.importPrivateKeyInternal(
            name = "sec019-plain-imp",
            privateKeyText = plain.privateKeyPem,
            encodeBytes = { s -> s.encodeToByteArray().also { plainEncoded += it } },
            decodeBase64 = { b -> Base64.getDecoder().decode(b).also { plainDecoded += it } },
        )
        assertTrue(plainResult is KeyImportResult.Ok)
        assertTrue(
            "importPrivateKey must zero transient encoded unencrypted key bytes",
            plainEncoded.all { arr -> arr.all { it == 0.toByte() } },
        )
        assertEquals(1, plainDecoded.size)
        assertTrue(
            "importPrivateKey KDF validation must zero decoded unencrypted OpenSSH private key bytes",
            plainDecoded[0].all { it == 0.toByte() },
        )

        // Wrong passphrase must also zero the passphrase buffer.
        val wrongEncoded = mutableListOf<ByteArray>()
        assertEquals(
            KeyImportResult.WrongPassphrase,
            SshKeyManager.importPrivateKeyInternal(
                name = "sec019-wrong",
                privateKeyText = generated.privateKeyPem,
                passphrase = "wrong-secret-passphrase",
                encodeBytes = { s -> s.encodeToByteArray().also { wrongEncoded += it } },
            ),
        )
        assertTrue(
            "importPrivateKey must zero passphrase ByteArray even on WrongPassphrase",
            wrongEncoded.all { arr -> arr.all { it == 0.toByte() } },
        )

        // ZeroingByteArrayOutputStream must also zero superseded buffers on growth and final buffer on close.
        val stream = ZeroingByteArrayOutputStream(initialSize = 8)
        val initialBuf = bufField.get(stream) as ByteArray
        stream.write("01234567".encodeToByteArray())
        stream.write("89abcdef01234567".encodeToByteArray())
        val grownBuf = bufField.get(stream) as ByteArray
        assertFalse("expected backing buffer to grow", initialBuf === grownBuf)
        assertTrue("superseded buffer must be zeroed on growth", initialBuf.all { it == 0.toByte() })
        assertEquals("0123456789abcdef01234567", stream.decodeToUtf8String())
        stream.close()
        assertTrue("final backing buffer must be zeroed on close", grownBuf.all { it == 0.toByte() })
    }

    @Suppress("DEPRECATION")
    private class CutDownBcProvider : Provider(BouncyCastleProvider.PROVIDER_NAME, 1.0, "Android BC stub")
}
