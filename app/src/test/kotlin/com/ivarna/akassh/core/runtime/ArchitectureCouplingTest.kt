package com.ivarna.akassh.core.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Structural regression checks for ARCH-004: acyclic core.service, single composition root, managed scopes. */
class ArchitectureCouplingTest {

    private fun mainKotlinRoot(): File {
        val candidates = listOf(
            File("src/main/kotlin/com/ivarna/akassh"),
            File("app/src/main/kotlin/com/ivarna/akassh"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate main Kotlin source directory from ${File("").absolutePath}")
    }

    @Test
    fun `core service package does not depend on runtime, MainActivity, or terminal`() {
        val serviceDir = File(mainKotlinRoot(), "core/service")
        val kotlinFiles = serviceDir.listFiles { file -> file.extension == "kt" }?.sortedBy { it.name }.orEmpty()
        assertTrue("Expected Kotlin files in $serviceDir", kotlinFiles.isNotEmpty())

        val forbiddenPrefixes = listOf(
            "import com.ivarna.akassh.core.runtime.",
            "import com.ivarna.akassh.MainActivity",
            "import com.ivarna.akassh.core.terminal.",
        )
        val violations = mutableListOf<String>()
        for (file in kotlinFiles) {
            file.readLines().forEachIndexed { index, line ->
                val trimmed = line.trim()
                if (forbiddenPrefixes.any { trimmed.startsWith(it) }) {
                    violations += "${file.name}:${index + 1}: $trimmed"
                }
            }
        }
        assertEquals("core.service must not import runtime, MainActivity, or terminal", emptyList<String>(), violations)
    }

    @Test
    fun `redundant VaultHolder and TunnelManagerHolder singletons are removed`() {
        val present = listOf(
            "com.ivarna.akassh.core.vault.VaultHolder",
            "com.ivarna.akassh.core.tunnel.TunnelManagerHolder",
        ).filter { name ->
            runCatching { Class.forName(name) }.isSuccess
        }
        assertEquals("Redundant global holder singletons should not exist", emptyList<String>(), present)
    }

    @Test
    fun `SftpClient and TunnelManager do not allocate ad-hoc CoroutineScope per call`() {
        val root = mainKotlinRoot()
        val files = listOf(
            File(root, "core/sftp/SftpClient.kt"),
            File(root, "core/tunnel/TunnelManager.kt"),
        )
        val adHocLaunch = Regex("""CoroutineScope\([^)]*\)\s*\.\s*launch\b""")
        val violations = mutableListOf<String>()
        for (file in files) {
            assertTrue("Missing expected source file $file", file.isFile)
            file.readLines().forEachIndexed { index, line ->
                if (adHocLaunch.containsMatchIn(line)) {
                    violations += "${file.name}:${index + 1}: ${line.trim()}"
                }
            }
        }
        assertEquals("Teardown/liveness paths must use an injected/member CoroutineScope", emptyList<String>(), violations)
    }
}
