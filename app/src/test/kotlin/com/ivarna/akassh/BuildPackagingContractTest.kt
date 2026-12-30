package com.ivarna.akassh

import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/**
 * Contract tests for `:app` Gradle packaging, signing configuration, and bundled font license
 * notices.
 */
class BuildPackagingContractTest {

    private fun appBuildGradle(): File = listOf(
        File("build.gradle.kts"),
        File("app/build.gradle.kts"),
    ).firstOrNull { it.isFile }
        ?: error("Could not locate app/build.gradle.kts from ${File("").absolutePath}")

    private fun extractPackagingResourceExcludes(buildScript: String): List<String> {
        val blockRegex = Regex(
            """excludes\s*\+=\s*listOf\s*\((.*?)\)""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
        val match = blockRegex.find(buildScript)
            ?: error("Could not find packaging.resources excludes += listOf(...) in app/build.gradle.kts")
        val stringLiteralRegex = Regex(""""([^"]+)"""")
        return stringLiteralRegex.findAll(match.groupValues[1])
            .map { it.groupValues[1] }
            .toList()
    }

    private fun matchesPackagingGlob(entryPath: String, rawGlob: String): Boolean {
        val normalizedPath = entryPath.removePrefix("/")
        val normalizedGlob = rawGlob.removePrefix("/")
        val regex = buildString {
            append("^")
            var i = 0
            while (i < normalizedGlob.length) {
                when {
                    normalizedGlob.startsWith("**", i) -> {
                        append(".*")
                        i += 2
                    }
                    normalizedGlob[i] == '*' -> {
                        append("[^/]*")
                        i += 1
                    }
                    normalizedGlob[i] == '{' -> {
                        val close = normalizedGlob.indexOf('}', i)
                        if (close > i) {
                            val alternatives = normalizedGlob.substring(i + 1, close)
                                .split(',')
                                .joinToString("|") { Regex.escape(it) }
                            append("(?:").append(alternatives).append(")")
                            i = close + 1
                        } else {
                            append(Regex.escape("{"))
                            i += 1
                        }
                    }
                    else -> {
                        append(Regex.escape(normalizedGlob[i].toString()))
                        i += 1
                    }
                }
            }
            append("$")
        }
        return Regex(regex).matches(normalizedPath)
    }

    @Test
    fun bouncycastlePicnicTables_areExcludedFromApkPackaging() {
        val excludes = extractPackagingResourceExcludes(appBuildGradle().readText())
        val bcLocation = requireNotNull(
            BouncyCastleProvider::class.java.protectionDomain?.codeSource?.location,
        ) { "Could not resolve BouncyCastle jar location" }
        val bcJar = File(bcLocation.toURI())
        assertTrue("Expected BouncyCastle jar at $bcJar", bcJar.isFile)

        val picnicResourcesInJar = ZipFile(bcJar).use { zip ->
            zip.entries().asSequence()
                .filter { !it.isDirectory && !it.name.endsWith(".class") }
                .map { it.name }
                .filter { it.contains("picnic", ignoreCase = true) }
                .toList()
        }
        val knownPicnicPaths = listOf(
            "org/bouncycastle/pqc/crypto/picnic/lowmcL1.bin.properties",
            "org/bouncycastle/pqc/legacy/picnic/lowmcL1.bin.properties",
        )
        val targets = (knownPicnicPaths + picnicResourcesInJar).distinct()

        val unexcluded = targets.filter { entry ->
            excludes.none { glob -> matchesPackagingGlob(entry, glob) }
        }
        assertTrue(
            "Unexcluded BouncyCastle Picnic resources in app/build.gradle.kts: $unexcluded (excludes=$excludes)",
            unexcluded.isEmpty(),
        )
    }

    @Test
    fun releaseSigningConfig_resolvesStoreFileFromRootAndValidatesPropertiesCleanly() {
        val buildScript = appBuildGradle().readText()

        assertTrue(
            "storeFile must resolve relative to rootProject, not :app subproject",
            !buildScript.contains("""storeFile = file(keystoreProperties"""),
        )
        assertTrue(
            "storeFile must be resolved via rootProject.file(...)",
            buildScript.contains("""storeFile = rootProject.file(requireSigningProp("storeFile"))"""),
        )
        assertTrue(
            "keystore.properties entries must not use unchecked `as String` casts",
            !Regex("""keystoreProperties\[[^\]]+]\s+as\s+String""").containsMatchIn(buildScript),
        )
        assertTrue(
            "app/build.gradle.kts must validate signing properties with GradleException",
            buildScript.contains("fun requireSigningProp(") &&
                buildScript.contains("GradleException("),
        )
        assertTrue(
            "incomplete keystore.properties must fail release signing tasks without breaking non-release tasks",
            buildScript.contains("missingSigningKeys") &&
                buildScript.contains("gradle.taskGraph.whenReady"),
        )
    }
}
