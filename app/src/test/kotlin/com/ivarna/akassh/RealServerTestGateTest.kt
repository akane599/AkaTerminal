package com.ivarna.akassh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.AssumptionViolatedException
import org.junit.Test
import java.io.File

class RealServerTestGateTest {

    @Test
    fun missingPrerequisite_failsHardInCi() {
        val error = assertThrows(AssertionError::class.java) {
            RealServerTestGate.require(
                available = false,
                message = "sshd missing",
                ciEnv = "true",
                requireProp = null,
            )
        }
        assertEquals("sshd missing", error.message)
    }

    @Test
    fun missingPrerequisite_failsHardWhenExplicitlyRequired() {
        val error = assertThrows(AssertionError::class.java) {
            RealServerTestGate.require(
                available = false,
                message = "mosh-server missing",
                ciEnv = null,
                requireProp = "true",
            )
        }
        assertEquals("mosh-server missing", error.message)
    }

    @Test
    fun missingPrerequisite_skipsLocallyWhenNotStrict() {
        assertThrows(AssumptionViolatedException::class.java) {
            RealServerTestGate.require(
                available = false,
                message = "sshd missing",
                ciEnv = null,
                requireProp = null,
            )
        }
        assertThrows(AssumptionViolatedException::class.java) {
            RealServerTestGate.require(
                available = false,
                message = "sshd missing",
                ciEnv = "false",
                requireProp = "false",
            )
        }
    }

    @Test
    fun availablePrerequisite_succeedsInStrictAndNonStrictModes() {
        RealServerTestGate.require(available = true, message = "unused", ciEnv = "true", requireProp = null)
        RealServerTestGate.require(available = true, message = "unused", ciEnv = null, requireProp = "true")
        RealServerTestGate.require(available = true, message = "unused", ciEnv = null, requireProp = null)
    }

    @Test
    fun twoArgRequire_honorsSystemProperty() {
        val previous = System.getProperty(RealServerTestGate.REQUIRE_REAL_SERVER_PROP)
        try {
            System.setProperty(RealServerTestGate.REQUIRE_REAL_SERVER_PROP, "true")
            assertThrows(AssertionError::class.java) {
                RealServerTestGate.require(available = false, message = "required daemon missing")
            }
            RealServerTestGate.require(available = true, message = "present")
        } finally {
            if (previous == null) {
                System.clearProperty(RealServerTestGate.REQUIRE_REAL_SERVER_PROP)
            } else {
                System.setProperty(RealServerTestGate.REQUIRE_REAL_SERVER_PROP, previous)
            }
        }
    }

    @Test
    fun allRealServerSuites_useRealServerTestGate_withoutRawAssumeOrSilentSkips() {
        val testRoot = listOf(
            File("src/test/kotlin"),
            File("app/src/test/kotlin"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/test/kotlin from ${File("").absolutePath}")

        val allowedAssumeFiles = setOf("RealServerTestGate.kt", "RealServerTestGateTest.kt")
        val rawAssumeViolations = testRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name !in allowedAssumeFiles }
            .filter { file ->
                val text = file.readText()
                text.contains("org.junit.Assume") || Regex("""\bassume(True|False|NotNull|NoException|That)\s*\(""").containsMatchIn(text)
            }
            .map { it.relativeTo(testRoot).path }
            .sorted()
            .toList()
        assertEquals(
            "All real-server test prerequisites must route through RealServerTestGate instead of raw JUnit Assume",
            emptyList<String>(),
            rawAssumeViolations,
        )

        val realServerSuites = listOf(
            "com/ivarna/akassh/core/ssh/SshRealServerIntegrationTest.kt",
            "com/ivarna/akassh/core/mosh/MoshRealServerIntegrationTest.kt",
            "com/ivarna/akassh/core/ssh/JschDialerSecurityTest.kt",
            "com/ivarna/akassh/core/tunnel/JschForwarderTest.kt",
            "com/ivarna/akassh/core/sftp/JschSftpChannelIntegrationTest.kt",
        )
        for (relativePath in realServerSuites) {
            val file = File(testRoot, relativePath)
            assertTrue("Expected test suite at $relativePath", file.isFile)
            assertTrue(
                "$relativePath must enforce prerequisites through RealServerTestGate.require",
                file.readText().contains("RealServerTestGate.require("),
            )
        }

        val sftpIntegration = File(testRoot, "com/ivarna/akassh/core/sftp/JschSftpChannelIntegrationTest.kt").readText()
        assertFalse(
            "JschSftpChannelIntegrationTest must assert mid-download StreamGuard failure unconditionally",
            sftpIntegration.contains("if (readFailure != null)"),
        )
        assertFalse(
            "JschSftpChannelIntegrationTest must not silently skip /dev/full upload failure assertions",
            sftpIntegration.contains("if (devFull.exists()"),
        )
    }
}
