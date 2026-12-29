package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.KeyAlgorithm
import com.ivarna.akassh.core.vault.SshKeyManager
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.Provider
import java.security.Security
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import javax.net.ssl.SSLContext

class CryptoBootstrapTest {

    private val name = BouncyCastleProvider.PROVIDER_NAME

    @After
    fun restoreProvider() = CryptoBootstrap.ensureInitialized()

    @Test
    fun registersBouncyCastleLast() {
        Security.removeProvider(name)
        val before = Security.getProviders().map { it.name }

        CryptoBootstrap.ensureInitialized()

        assertEquals(before + name, Security.getProviders().map { it.name })
    }

    @Test
    fun secondCallKeepsTheProvider() {
        CryptoBootstrap.ensureInitialized()
        val provider = Security.getProvider(name)

        CryptoBootstrap.ensureInitialized()

        assertSame(provider, Security.getProvider(name))
        assertEquals(1, Security.getProviders().count { it.name == name })
    }

    /** Android ships such a provider, somewhere in the middle of the list. */
    @Test
    fun replacesACutDownProviderOfTheSameName() {
        Security.removeProvider(name)
        Security.insertProviderAt(CutDownProvider(), 2)

        CryptoBootstrap.ensureInitialized()

        val providers = Security.getProviders()
        assertEquals(1, providers.count { it.name == name })
        assertTrue(providers.last() is BouncyCastleProvider)
    }

    @Test
    fun tlsStaysWithThePlatform() {
        Security.removeProvider(name)
        val before = SSLContext.getInstance("TLS").provider.name

        CryptoBootstrap.ensureInitialized()

        val context = SSLContext.getInstance("TLS").apply { init(null, null, null) }
        assertEquals(before, context.provider.name)
        assertNotEquals(name, context.provider.name)
        assertTrue(context.createSSLEngine().supportedProtocols.contains("TLSv1.3"))
    }

    @Test
    fun modernAlgorithmsRun() {
        assertEquals(emptyList<String>(), CryptoBootstrap.unavailableAlgorithms())
    }

    /** GitHub's published Ed25519 host key and fingerprint. */
    @Test
    fun fingerprintMatchesOpenSsh() {
        val blob = Base64.getDecoder()
            .decode("AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl")

        assertEquals("SHA256:+DiY3wvvV6TuJJhbpZisF/zLDA0zPMSvHdkr4UvCOqU", CryptoBootstrap.sha256Fingerprint(blob))
        assertEquals(SshKeyManager.computeSha256Fingerprint(blob), CryptoBootstrap.sha256Fingerprint(blob))
    }

    @Test
    fun concurrentInitializationWithSshKeyManagerInstallsSingleProviderLast() {
        Security.removeProvider(name)
        Security.insertProviderAt(CutDownProvider(), 2)

        val pool = Executors.newFixedThreadPool(4)
        try {
            val start = CountDownLatch(1)
            val futures = List(4) { index ->
                pool.submit {
                    start.await()
                    if (index % 2 == 0) {
                        CryptoBootstrap.ensureInitialized()
                    } else {
                        SshKeyManager.generateKey("concurrent-$index", KeyAlgorithm.ED25519)
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }

        val providers = Security.getProviders()
        assertEquals(1, providers.count { it.name == name })
        assertTrue(providers.last() is BouncyCastleProvider)
    }

    @Test
    fun proguardRulesKeepAllRequiredBouncyCastleServicesAndExcludeUnusedSuites() {
        val rulesFile = listOf(File("proguard-rules.pro"), File("app/proguard-rules.pro")).first(File::isFile)
        val keepSpecs = rulesFile.readLines()
            .map(String::trim)
            .filter { it.startsWith("-keep class ") }
            .map { it.removePrefix("-keep class ").substringBefore("{").trim() }

        fun matchesSpec(className: String, spec: String): Boolean {
            val parts = spec.split(',').map(String::trim).filter(String::isNotEmpty)
            val negatives = parts.filter { it.startsWith("!") }.map { it.removePrefix("!") }
            val positives = parts.filterNot { it.startsWith("!") }
            fun globToRegex(glob: String): Regex {
                val sb = StringBuilder("^")
                var i = 0
                while (i < glob.length) {
                    when {
                        glob.startsWith("**", i) -> {
                            sb.append(".*")
                            i += 2
                        }
                        glob[i] == '*' -> {
                            sb.append("[^.]*")
                            i++
                        }
                        else -> {
                            if (glob[i] in ".+$^()[]{}|\\?") sb.append('\\')
                            sb.append(glob[i])
                            i++
                        }
                    }
                }
                return Regex(sb.append("$").toString())
            }
            if (negatives.any { globToRegex(it).matches(className) }) return false
            return positives.any { globToRegex(it).matches(className) }
        }

        fun isKept(className: String): Boolean = keepSpecs.any { matchesSpec(className, it) }

        val provider = BouncyCastleProvider()
        val requiredServices = listOf(
            "Signature" to "Ed25519",
            "Signature" to "Ed448",
            "KeyFactory" to "Ed25519",
            "KeyPairGenerator" to "Ed25519",
            "KeyAgreement" to "X25519",
            "KeyAgreement" to "X448",
            "KeyFactory" to "X25519",
            "KeyPairGenerator" to "X25519",
            "Signature" to "SHA1withRSA",
            "Signature" to "SHA256withRSA",
            "Signature" to "SHA512withRSA",
            "KeyFactory" to "RSA",
            "KeyPairGenerator" to "RSA",
            "Signature" to "SHA256withECDSA",
            "Signature" to "SHA384withECDSA",
            "Signature" to "SHA512withECDSA",
            "KeyAgreement" to "ECDH",
            "KeyFactory" to "EC",
            "KeyPairGenerator" to "EC",
            "AlgorithmParameters" to "EC",
            "KeyAgreement" to "DH",
            "KeyFactory" to "DH",
            "KeyPairGenerator" to "DH",
            "Signature" to "SHA1withDSA",
            "Cipher" to "AES",
            "Cipher" to "ChaCha20-Poly1305",
            "Cipher" to "Blowfish",
            "Cipher" to "Twofish",
            "Cipher" to "DESede",
            "SecretKeyFactory" to "DESede",
            "MessageDigest" to "MD5",
            "MessageDigest" to "SHA-1",
            "MessageDigest" to "SHA-224",
            "MessageDigest" to "SHA-256",
            "MessageDigest" to "SHA-384",
            "MessageDigest" to "SHA-512",
            "MessageDigest" to "BLAKE2B-256",
            "Mac" to "HmacMD5",
            "Mac" to "HmacSHA1",
            "Mac" to "HmacSHA256",
            "Mac" to "HmacSHA384",
            "Mac" to "HmacSHA512",
            "SecretKeyFactory" to "PBKDF2WithHmacSHA1",
            "SecretKeyFactory" to "PBKDF2WithHmacSHA256",
            "SecretKeyFactory" to "PBKDF2WithHmacSHA512",
            "SecretKeyFactory" to "SCRYPT",
            "SecretKeyFactory" to "Argon2",
            "SecureRandom" to "DEFAULT",
        )
        for ((type, algorithm) in requiredServices) {
            val service = provider.getService(type, algorithm)
            assertNotNull("BouncyCastleProvider missing $type/$algorithm", service)
            assertTrue(
                "proguard-rules.pro does not keep ${service.className} for $type/$algorithm",
                isKept(service.className),
            )
        }

        val excludedClasses = listOf(
            "org.bouncycastle.jcajce.provider.digest.GOST3411\$Mappings",
            "org.bouncycastle.jcajce.provider.asymmetric.FrodoKEM\$Mappings",
            "org.bouncycastle.jcajce.provider.asymmetric.X509\$Mappings",
            "org.bouncycastle.jcajce.provider.symmetric.Camellia\$Mappings",
            "org.bouncycastle.jcajce.provider.symmetric.SEED\$Mappings",
            "org.bouncycastle.jcajce.provider.symmetric.SM4\$Mappings",
            "org.bouncycastle.jcajce.provider.asymmetric.ec.GMCipherSpi",
            "org.bouncycastle.jcajce.provider.asymmetric.ec.KeyFactorySpi\$ECGOST3410",
            "org.bouncycastle.jcajce.provider.symmetric.PBEPBKDF2\$PBKDF2withGOST3411",
        )
        for (excluded in excludedClasses) {
            assertFalse("proguard-rules.pro should not keep unused $excluded", isKept(excluded))
        }
    }

    @Suppress("DEPRECATION")
    private class CutDownProvider : Provider(BouncyCastleProvider.PROVIDER_NAME, 1.0, "Cut down")
}
