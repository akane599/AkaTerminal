package com.ivarna.akassh.core.vault

import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.KeyPair
import org.bouncycastle.asn1.ASN1InputStream
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.Security
import java.util.Base64
import java.util.UUID

sealed interface KeyImportResult {
    data class Ok(val record: SshKeyRecord) : KeyImportResult
    data object PassphraseRequired : KeyImportResult
    data object WrongPassphrase : KeyImportResult
    data class InvalidKey(val reason: String) : KeyImportResult
}

/**
 * Creates and imports SSH keys. Call off the main thread: RSA generation takes seconds on a
 * phone, and passphrases go through a deliberately slow key derivation.
 */
object SshKeyManager {

    private const val RSA_BITS = 4096
    private const val ECDSA_BITS = 256

    private const val MAX_ARGON2_MEMORY_KIB = 65_536
    private const val MAX_ARGON2_PASSES = 64
    private const val MAX_ARGON2_PARALLELISM = 16
    private const val MAX_SCRYPT_COST = 131_072
    private const val MAX_SCRYPT_BLOCK_SIZE = 32
    private const val MAX_SCRYPT_PARALLELISM = 16
    private const val MAX_SCRYPT_MEMORY_BYTES = 64L * 1024 * 1024
    private const val MAX_PBKDF2_ITERATIONS = 2_000_000
    private const val MAX_BCRYPT_ROUNDS = 1_024

    private const val OID_PBES2 = "1.2.840.113549.1.5.13"
    private const val OID_PBKDF2 = "1.2.840.113549.1.5.12"
    private const val OID_SCRYPT = "1.3.6.1.4.1.11591.4.11"
    private const val OPENSSH_V1_MAGIC = "openssh-key-v1\u0000"
    private const val KDF_LIMIT_ERROR = "Key encryption parameters exceed supported limits"
    private const val UNREADABLE_KEY_ERROR = "Not a readable private key"
    private val ALLOWED_ARGON2_VARIANTS = setOf("Argon2d", "Argon2i", "Argon2id")

    init {
        SshCryptoSupport.ensureBouncyCastleProvider()
    }

    /**
     * Makes a key pair in OpenSSH format. With a [passphrase] the private key is encrypted under
     * it, and the record keeps the passphrase so that connecting doesn't have to ask for it.
     *
     * @throws JSchException if the key can't be generated
     */
    fun generateKey(name: String, algorithm: KeyAlgorithm, passphrase: String? = null): SshKeyRecord =
        generateKeyInternal(name, algorithm, passphrase)

    internal fun generateKeyInternal(
        name: String,
        algorithm: KeyAlgorithm,
        passphrase: String? = null,
        onBufferCreated: (ByteArrayOutputStream) -> Unit = {},
        encodeBytes: (String) -> ByteArray = String::encodeToByteArray,
    ): SshKeyRecord {
        SshCryptoSupport.ensureBouncyCastleProvider()
        val secret = passphrase?.takeIf { it.isNotEmpty() }
        val keyPair = when (algorithm) {
            KeyAlgorithm.ED25519 -> KeyPair.genKeyPair(JSch(), KeyPair.ED25519)
            KeyAlgorithm.RSA -> KeyPair.genKeyPair(JSch(), KeyPair.RSA, RSA_BITS)
            KeyAlgorithm.ECDSA -> KeyPair.genKeyPair(JSch(), KeyPair.ECDSA, ECDSA_BITS)
        }
        val passphraseBytes = secret?.let(encodeBytes)
        val pem = ZeroingByteArrayOutputStream().also(onBufferCreated)
        return try {
            keyPair.publicKeyComment = commentFor(name)
            keyPair.writeOpenSSHv1PrivateKey(pem, passphraseBytes)
            record(name, algorithm, keyPair, pem.decodeToUtf8String(), secret)
        } finally {
            passphraseBytes?.fill(0)
            pem.close()
            keyPair.dispose()
        }
    }

    /**
     * Reads a private key in OpenSSH, PEM, PKCS#8 or PuTTY format. The record keeps the key text
     * as given, so an encrypted key stays encrypted, next to its passphrase.
     */
    fun importPrivateKey(name: String, privateKeyText: String, passphrase: String? = null): KeyImportResult =
        importPrivateKeyInternal(name, privateKeyText, passphrase)

    internal fun importPrivateKeyInternal(
        name: String,
        privateKeyText: String,
        passphrase: String? = null,
        encodeBytes: (String) -> ByteArray = String::encodeToByteArray,
        decodeBase64: (ByteArray) -> ByteArray = Base64.getDecoder()::decode,
    ): KeyImportResult {
        SshCryptoSupport.ensureBouncyCastleProvider()
        val text = normalize(privateKeyText)
        if (text.isBlank()) return KeyImportResult.InvalidKey("The key is empty")
        if (PUBLIC_KEY.containsMatchIn(text)) {
            return KeyImportResult.InvalidKey("This is a public key; the private key is needed")
        }
        validateKeyKdfParams(text, encodeBytes, decodeBase64)?.let { return KeyImportResult.InvalidKey(it) }
        val keyBytes = encodeBytes(text)
        val keyPair = try {
            KeyPair.load(JSch(), keyBytes, null)
        } catch (_: JSchException) {
            return KeyImportResult.InvalidKey(UNREADABLE_KEY_ERROR)
        } catch (_: OutOfMemoryError) {
            // JSch allocates whatever length the key names. Only that one array didn't fit.
            return KeyImportResult.InvalidKey(UNREADABLE_KEY_ERROR)
        } finally {
            keyBytes.fill(0)
        }
        return try {
            readKey(name, text, keyPair, passphrase?.takeIf { it.isNotEmpty() }, encodeBytes)
        } finally {
            keyPair.dispose()
        }
    }

    /** OpenSSH's `SHA256:<base64-no-pad>` fingerprint of a public key in SSH wire format. */
    fun computeSha256Fingerprint(publicKeyBlob: ByteArray): String =
        SshCryptoSupport.sha256Fingerprint(publicKeyBlob)

    private fun readKey(
        name: String,
        text: String,
        keyPair: KeyPair,
        passphrase: String?,
        encodeBytes: (String) -> ByteArray,
    ): KeyImportResult {
        val encrypted = keyPair.isEncrypted
        if (encrypted) {
            if (passphrase == null) return KeyImportResult.PassphraseRequired
            val passphraseBytes = encodeBytes(passphrase)
            val decrypted = try {
                keyPair.decrypt(passphraseBytes)
            } catch (_: RuntimeException) {
                // JSch's PuTTY EdDSA parser can throw NegativeArraySizeException when parsing
                // garbage plaintext produced by a wrong passphrase.
                false
            } catch (_: OutOfMemoryError) {
                // The same garbage can name a length that no array has.
                false
            } finally {
                passphraseBytes.fill(0)
            }
            if (!decrypted) return KeyImportResult.WrongPassphrase
        }
        // Only now: an encrypted PKCS#8 file doesn't say what it holds.
        val algorithm = when (keyPair.keyType) {
            KeyPair.ED25519 -> KeyAlgorithm.ED25519
            KeyPair.RSA -> KeyAlgorithm.RSA
            KeyPair.ECDSA -> KeyAlgorithm.ECDSA
            else -> return KeyImportResult.InvalidKey("Unsupported key type; use Ed25519, RSA or ECDSA")
        }
        if (keyPair.publicKeyBlob == null) return KeyImportResult.InvalidKey("The key is incomplete")
        return KeyImportResult.Ok(record(name, algorithm, keyPair, text, passphrase.takeIf { encrypted }))
    }

    private fun record(
        name: String,
        algorithm: KeyAlgorithm,
        keyPair: KeyPair,
        privateKeyPem: String,
        passphrase: String?,
    ): SshKeyRecord {
        val publicKey = ByteArrayOutputStream()
        keyPair.writePublicKey(publicKey, commentFor(name))
        return SshKeyRecord(
            id = UUID.randomUUID().toString(),
            name = name,
            algorithm = algorithm,
            publicKeyOpenSsh = publicKey.toByteArray().decodeToString().trim(),
            privateKeyPem = privateKeyPem,
            passphrase = passphrase,
            fingerprintSha256 = computeSha256Fingerprint(keyPair.publicKeyBlob),
            createdAt = System.currentTimeMillis(),
        )
    }

    /** One line, so a name can't add a second entry to an `authorized_keys` file. */
    private fun commentFor(name: String): String = name.replace(LINE_BREAKING, " ").trim()

    /** Undoes what pasting does to keys: CRLF line ends, indentation, no final newline. */
    private fun normalize(keyText: String): String {
        val lines = keyText.removePrefix("\uFEFF").trim().lines()
        // PuTTY files authenticate their comment line, whose spaces therefore count.
        val clean = if (lines.first().startsWith("PuTTY-")) lines else lines.map { it.trim() }
        return clean.joinToString("\n", postfix = "\n")
    }

    private enum class PemVendor { NONE, OPENSSH_V1, PKCS8_ENCRYPTED }

    /**
     * Pre-validates KDF cost parameters in PuTTY PPKv3, encrypted PKCS#8 (PBES2 SCrypt/PBKDF2),
     * and encrypted OpenSSH v1 (bcrypt) private keys before JSch loads or decrypts them.
     * Returns an error message when the key must be rejected, or null if allowed to proceed.
     */
    internal fun validateKeyKdfParams(
        text: String,
        encodeBytes: (String) -> ByteArray = String::encodeToByteArray,
        decodeBase64: (ByteArray) -> ByteArray = Base64.getDecoder()::decode,
    ): String? {
        val ppkResult = validatePuttyPpkKdf(text)
        if (ppkResult != null) return ppkResult.ifEmpty { null }
        return validatePemKdf(text, encodeBytes, decodeBase64)
    }

    /**
     * Returns `null` if [text] is not a PuTTY PPK file, `""` if it is a valid PPK within limits,
     * or a non-empty error message if it must be rejected.
     */
    private fun validatePuttyPpkKdf(text: String): String? {
        val lines = text.split('\n').map { it.removeSuffix("\r") }
        val initialHeaders = mutableMapOf<String, String>()
        for (line in lines) {
            val colon = line.indexOf(':')
            if (colon < 0) break
            val key = line.substring(0, colon)
            val value = line.substring(colon + 1).removePrefix(" ")
            if (key in initialHeaders) return KDF_LIMIT_ERROR
            initialHeaders[key] = value
        }
        if ("PuTTY-User-Key-File-2" in initialHeaders) return ""
        if ("PuTTY-User-Key-File-3" !in initialHeaders) return null

        // Scan every header-like line anywhere in the PPKv3 file so parser differentials with JSch
        // (e.g., trailing `not-a-header\nEncryption: none`) can never override an earlier Encryption
        // header or smuggle unvalidated Argon2 parameters.
        val encryptionValues = mutableListOf<String>()
        val kdfValues = mutableListOf<String>()
        val memoryValues = mutableListOf<String>()
        val passesValues = mutableListOf<String>()
        val parallelismValues = mutableListOf<String>()
        for (line in lines) {
            val colon = line.indexOf(':')
            if (colon < 0) continue
            val key = line.substring(0, colon)
            val value = line.substring(colon + 1).removePrefix(" ")
            when (key) {
                "Encryption" -> encryptionValues += value
                "Key-Derivation" -> kdfValues += value
                "Argon2-Memory" -> memoryValues += value
                "Argon2-Passes" -> passesValues += value
                "Argon2-Parallelism" -> parallelismValues += value
            }
        }
        // Fail closed on missing or duplicate Encryption headers (prevents trailing `Encryption: none` spoofing).
        if (encryptionValues.size != 1) return KDF_LIMIT_ERROR
        val hasAnyKdfHeader = kdfValues.isNotEmpty() ||
            memoryValues.isNotEmpty() ||
            passesValues.isNotEmpty() ||
            parallelismValues.isNotEmpty()
        if (encryptionValues.single() == "none" && !hasAnyKdfHeader) return ""

        if (kdfValues.size != 1 || kdfValues.single() !in ALLOWED_ARGON2_VARIANTS) return KDF_LIMIT_ERROR
        if (memoryValues.size != 1 || passesValues.size != 1 || parallelismValues.size != 1) return KDF_LIMIT_ERROR
        if (parsePositiveAsciiInt(memoryValues.single(), MAX_ARGON2_MEMORY_KIB) == null) return KDF_LIMIT_ERROR
        if (parsePositiveAsciiInt(passesValues.single(), MAX_ARGON2_PASSES) == null) return KDF_LIMIT_ERROR
        if (parsePositiveAsciiInt(parallelismValues.single(), MAX_ARGON2_PARALLELISM) == null) return KDF_LIMIT_ERROR
        return ""
    }

    private fun parsePositiveAsciiInt(raw: String, maxInclusive: Int): Int? {
        if (raw.isEmpty() || raw.any { it !in '0'..'9' }) return null
        val value = raw.toIntOrNull() ?: return null
        return value.takeIf { it in 1..maxInclusive }
    }

    private fun validatePemKdf(
        text: String,
        encodeBytes: (String) -> ByteArray,
        decodeBase64: (ByteArray) -> ByteArray,
    ): String? {
        val bytes = encodeBytes(text)
        return try {
            val len = bytes.size
            // Scan EVERY `BEGI` marker in the full buffer so JSch's IV-skipping branches
            // (`CBC,`, `AES-128-`, `AES-192-`, `AES-256-`) or a second `BEGIN RSA` line can never
            // mask a `BEGIN ENCRYPTED PRIVATE KEY` or `BEGIN OPENSSH PRIVATE KEY` block.
            var detectedVendor = PemVendor.NONE
            var idx = 0
            while (idx + 3 < len) {
                if (matchesAscii(bytes, idx, "BEGI")) {
                    val kindPos = idx + 6
                    if (kindPos < len) {
                        when {
                            matchesAscii(bytes, kindPos, "ENCRYPTED") -> {
                                if (detectedVendor != PemVendor.NONE && detectedVendor != PemVendor.PKCS8_ENCRYPTED) {
                                    return UNREADABLE_KEY_ERROR
                                }
                                detectedVendor = PemVendor.PKCS8_ENCRYPTED
                            }
                            matchesAscii(bytes, kindPos, "OPENSSH") -> {
                                if (detectedVendor != PemVendor.NONE && detectedVendor != PemVendor.OPENSSH_V1) {
                                    return UNREADABLE_KEY_ERROR
                                }
                                detectedVendor = PemVendor.OPENSSH_V1
                            }
                        }
                    }
                }
                idx++
            }
            if (detectedVendor != PemVendor.PKCS8_ENCRYPTED && detectedVendor != PemVendor.OPENSSH_V1) {
                return null
            }

            // RFC 7468 PKCS#8 encrypted keys and OpenSSH v1 keys must have exactly one BEGIN marker,
            // exact BEGIN/END boundary lines, and NO PEM header lines (no `:` / `CBC,` / `AES-*`).
            val expectedBegin = if (detectedVendor == PemVendor.PKCS8_ENCRYPTED) {
                "-----BEGIN ENCRYPTED PRIVATE KEY-----"
            } else {
                "-----BEGIN OPENSSH PRIVATE KEY-----"
            }
            val expectedEnd = if (detectedVendor == PemVendor.PKCS8_ENCRYPTED) {
                "-----END ENCRYPTED PRIVATE KEY-----"
            } else {
                "-----END OPENSSH PRIVATE KEY-----"
            }

            val lines = text.split('\n').map { it.removeSuffix("\r") }
            val beginLineIdx = lines.indexOfFirst { it.trim() == expectedBegin }
            if (beginLineIdx < 0) return UNREADABLE_KEY_ERROR
            val endLineIdx = lines.indexOfFirst { it.trim() == expectedEnd }
            if (endLineIdx <= beginLineIdx) return UNREADABLE_KEY_ERROR
            // Not in the body: base64 spells `BEGI` by chance, and JSch looks for no marker there.
            val markerCount = lines.withIndex()
                .filter { it.index <= beginLineIdx || it.index >= endLineIdx }
                .sumOf { it.value.split("BEGI").size - 1 }
            if (markerCount != 1) return UNREADABLE_KEY_ERROR

            // Reject any extra BEGIN/END markers or header/cipher directives anywhere in the block.
            val b64Builder = StringBuilder()
            for (lineIdx in (beginLineIdx + 1) until endLineIdx) {
                val line = lines[lineIdx].trim()
                if (line.isEmpty()) continue
                if (':' in line || line.contains("CBC,") || line.contains("AES-")) {
                    return UNREADABLE_KEY_ERROR
                }
                b64Builder.append(line)
            }
            if (b64Builder.isEmpty()) return UNREADABLE_KEY_ERROR

            val b64Chars = CharArray(b64Builder.length) { b64Builder[it] }
            b64Builder.setLength(0)
            val b64Bytes = ByteArray(b64Chars.size)
            val decoded = try {
                for (k in b64Chars.indices) {
                    val ch = b64Chars[k]
                    if (ch.code > 0x7F) return UNREADABLE_KEY_ERROR
                    b64Bytes[k] = ch.code.toByte()
                }
                try {
                    decodeBase64(b64Bytes)
                } catch (_: IllegalArgumentException) {
                    return UNREADABLE_KEY_ERROR
                }
            } finally {
                b64Chars.fill('\u0000')
                b64Bytes.fill(0)
            }

            try {
                when (detectedVendor) {
                    PemVendor.PKCS8_ENCRYPTED -> validatePkcs8Kdf(decoded)
                    PemVendor.OPENSSH_V1 -> validateOpenSshV1Kdf(decoded)
                    else -> null
                }
            } finally {
                decoded.fill(0)
            }
        } finally {
            bytes.fill(0)
        }
    }

    private fun validatePkcs8Kdf(der: ByteArray): String? {
        val root = try {
            ASN1InputStream(der).use { input ->
                input.readObject() as? ASN1Sequence ?: return UNREADABLE_KEY_ERROR
            }
        } catch (_: Exception) {
            return UNREADABLE_KEY_ERROR
        }
        if (root.size() != 2) return UNREADABLE_KEY_ERROR
        val algId = root.getObjectAt(0) as? ASN1Sequence ?: return UNREADABLE_KEY_ERROR
        if (root.getObjectAt(1) !is ASN1OctetString) return UNREADABLE_KEY_ERROR
        if (algId.size() != 2) return UNREADABLE_KEY_ERROR
        val algOid = (algId.getObjectAt(0) as? ASN1ObjectIdentifier)?.id ?: return UNREADABLE_KEY_ERROR
        val algParams = algId.getObjectAt(1) as? ASN1Sequence ?: return UNREADABLE_KEY_ERROR
        if (algOid != OID_PBES2) return "Unsupported private key encryption format"
        if (algParams.size() != 2) return UNREADABLE_KEY_ERROR
        val kdfAlg = algParams.getObjectAt(0) as? ASN1Sequence ?: return UNREADABLE_KEY_ERROR
        if (algParams.getObjectAt(1) !is ASN1Sequence) return UNREADABLE_KEY_ERROR
        if (kdfAlg.size() != 2) return UNREADABLE_KEY_ERROR
        val kdfOid = (kdfAlg.getObjectAt(0) as? ASN1ObjectIdentifier)?.id ?: return UNREADABLE_KEY_ERROR
        val kdfParams = kdfAlg.getObjectAt(1) as? ASN1Sequence ?: return UNREADABLE_KEY_ERROR
        return when (kdfOid) {
            OID_PBKDF2 -> validatePkcs8Pbkdf2(kdfParams)
            OID_SCRYPT -> validatePkcs8Scrypt(kdfParams)
            else -> "Unsupported private key derivation algorithm"
        }
    }

    private fun validatePkcs8Pbkdf2(params: ASN1Sequence): String? {
        if (params.size() !in 2..4) return UNREADABLE_KEY_ERROR
        val iterations = (params.getObjectAt(1) as? ASN1Integer)?.value ?: return UNREADABLE_KEY_ERROR
        if (iterations < BigInteger.ONE || iterations > BigInteger.valueOf(MAX_PBKDF2_ITERATIONS.toLong())) {
            return KDF_LIMIT_ERROR
        }
        return null
    }

    private fun validatePkcs8Scrypt(params: ASN1Sequence): String? {
        if (params.size() !in 4..5) return UNREADABLE_KEY_ERROR
        val cost = (params.getObjectAt(1) as? ASN1Integer)?.value?.toPositiveIntOrNull() ?: return KDF_LIMIT_ERROR
        val blockSize = (params.getObjectAt(2) as? ASN1Integer)?.value?.toPositiveIntOrNull() ?: return KDF_LIMIT_ERROR
        val parallel = (params.getObjectAt(3) as? ASN1Integer)?.value?.toPositiveIntOrNull() ?: return KDF_LIMIT_ERROR
        val isPowerOfTwo = cost > 1 && (cost and (cost - 1)) == 0
        if (!isPowerOfTwo || cost > MAX_SCRYPT_COST) return KDF_LIMIT_ERROR
        if (blockSize !in 1..MAX_SCRYPT_BLOCK_SIZE) return KDF_LIMIT_ERROR
        if (parallel !in 1..MAX_SCRYPT_PARALLELISM) return KDF_LIMIT_ERROR
        val memoryBytes = 128L * cost.toLong() * blockSize.toLong() * parallel.toLong()
        if (memoryBytes > MAX_SCRYPT_MEMORY_BYTES) return KDF_LIMIT_ERROR
        return null
    }

    private fun validateOpenSshV1Kdf(payload: ByteArray): String? {
        val magic = OPENSSH_V1_MAGIC.encodeToByteArray()
        if (payload.size < magic.size) return UNREADABLE_KEY_ERROR
        for (idx in magic.indices) {
            if (payload[idx] != magic[idx]) return UNREADABLE_KEY_ERROR
        }
        val (cipherBytes, pos1) = readSshBytes(payload, magic.size) ?: return UNREADABLE_KEY_ERROR
        val (kdfNameBytes, pos2) = readSshBytes(payload, pos1) ?: return UNREADABLE_KEY_ERROR
        val (kdfOptsBytes, _) = readSshBytes(payload, pos2) ?: return UNREADABLE_KEY_ERROR
        val cipherName = cipherBytes.decodeToString()
        if (cipherName == "none") return null
        val kdfName = kdfNameBytes.decodeToString()
        if (kdfName != "bcrypt") return "Unsupported private key derivation algorithm"
        val (_, optPos) = readSshBytes(kdfOptsBytes, 0) ?: return UNREADABLE_KEY_ERROR
        if (optPos + 4 > kdfOptsBytes.size) return UNREADABLE_KEY_ERROR
        val rounds = readUInt32Be(kdfOptsBytes, optPos)
        if (rounds !in 1L..MAX_BCRYPT_ROUNDS.toLong()) return KDF_LIMIT_ERROR
        return null
    }

    private fun readSshBytes(buf: ByteArray, offset: Int): Pair<ByteArray, Int>? {
        if (offset < 0 || offset + 4 > buf.size) return null
        val length = readUInt32Be(buf, offset)
        if (length > (buf.size - (offset + 4)).toLong()) return null
        val end = offset + 4 + length.toInt()
        return buf.copyOfRange(offset + 4, end) to end
    }

    private fun readUInt32Be(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xffL) shl 24) or
            ((buf[offset + 1].toLong() and 0xffL) shl 16) or
            ((buf[offset + 2].toLong() and 0xffL) shl 8) or
            (buf[offset + 3].toLong() and 0xffL)

    private fun BigInteger.toPositiveIntOrNull(): Int? =
        if (signum() > 0 && bitLength() <= 31) toInt() else null

    private fun matchesAscii(bytes: ByteArray, offset: Int, literal: String): Boolean {
        if (offset < 0 || offset + literal.length > bytes.size) return false
        for (idx in literal.indices) {
            if (bytes[offset + idx] != literal[idx].code.toByte()) return false
        }
        return true
    }

    private val LINE_BREAKING = Regex("[\\p{Cntrl}\\u2028\\u2029]+")
    private val PUBLIC_KEY = Regex("^(ssh-|ecdsa-sha2-|sk-|-----BEGIN (RSA )?PUBLIC KEY|---- BEGIN SSH2 PUBLIC KEY)")
}

/**
 * Shared JCA BouncyCastle provider setup and SSH SHA-256 fingerprinting used by both
 * [SshKeyManager] (`core/vault`) and `CryptoBootstrap` (`core/ssh`).
 */
internal object SshCryptoSupport {

    /**
     * Registers the full BouncyCastle provider last so it never shadows Android's Conscrypt or
     * Keystore providers. Android's own cut-down `"BC"` stub blocks the name and is replaced.
     */
    @Synchronized
    fun ensureBouncyCastleProvider() {
        val current = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)
        if (current is BouncyCastleProvider) return
        val full = BouncyCastleProvider()
        if (current != null) Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        Security.addProvider(full)
    }

    /** OpenSSH's `SHA256:<base64-no-pad>` fingerprint of a public key in SSH wire format. */
    fun sha256Fingerprint(publicKeyBlob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKeyBlob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }
}

/**
 * [ByteArrayOutputStream] that zeroes every superseded backing buffer on growth as well as its
 * final buffer on [reset] / [close], and decodes directly to UTF-8 without an extra copy.
 */
internal class ZeroingByteArrayOutputStream(initialSize: Int = 4096) : ByteArrayOutputStream(initialSize) {

    @Synchronized
    override fun write(b: Int) {
        ensureZeroingCapacity(count + 1)
        super.write(b)
    }

    @Synchronized
    override fun write(b: ByteArray, off: Int, len: Int) {
        if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
        if (len == 0) return
        ensureZeroingCapacity(count + len)
        super.write(b, off, len)
    }

    @Synchronized
    fun decodeToUtf8String(): String = String(buf, 0, count, Charsets.UTF_8)

    @Synchronized
    fun wipe() {
        buf.fill(0)
        count = 0
    }

    @Synchronized
    override fun reset() {
        wipe()
    }

    @Synchronized
    override fun close() {
        wipe()
        super.close()
    }

    private fun ensureZeroingCapacity(minCapacity: Int) {
        if (minCapacity < 0) throw OutOfMemoryError()
        if (minCapacity <= buf.size) return
        var newCapacity = buf.size shl 1
        if (newCapacity < 0 || newCapacity < minCapacity) newCapacity = minCapacity
        val old = buf
        val next = ByteArray(newCapacity)
        System.arraycopy(old, 0, next, 0, count)
        old.fill(0)
        buf = next
    }
}
