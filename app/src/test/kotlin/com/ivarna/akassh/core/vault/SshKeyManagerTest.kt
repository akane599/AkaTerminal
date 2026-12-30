package com.ivarna.akassh.core.vault

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.Provider
import java.security.Security
import java.security.spec.InvalidKeySpecException
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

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

    @Suppress("DEPRECATION")
    private class CutDownBcProvider : Provider(BouncyCastleProvider.PROVIDER_NAME, 1.0, "Android BC stub")
}
