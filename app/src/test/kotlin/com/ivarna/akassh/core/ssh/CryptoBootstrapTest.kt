package com.ivarna.akassh.core.ssh

import com.ivarna.akassh.core.vault.KeyAlgorithm
import com.ivarna.akassh.core.vault.SshKeyManager
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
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

    @Suppress("DEPRECATION")
    private class CutDownProvider : Provider(BouncyCastleProvider.PROVIDER_NAME, 1.0, "Cut down")
}
