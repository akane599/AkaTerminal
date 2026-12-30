package com.ivarna.akassh

import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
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

    private fun repoRoot(): File {
        val buildGradle = appBuildGradle().canonicalFile
        return requireNotNull(buildGradle.parentFile?.parentFile) {
            "Could not resolve repo root from $buildGradle"
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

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

    @Test
    fun bundledFontLicenses_areDocumentedAndPackagedInAssets() {
        val root = repoRoot()
        val thirdPartyFontsDir = File(root, "third_party/fonts")
        val assetLicensesDir = File(root, "app/src/main/assets/licenses")
        val bundledTerminalFont = File(root, "app/src/main/assets/fonts/font.ttf")

        assertTrue("Expected bundled terminal font at $bundledTerminalFont", bundledTerminalFont.isFile)

        val requiredLicenses = mapOf(
            "OFL-Archivo.txt" to listOf("The Archivo Project Authors", "SIL OPEN FONT LICENSE Version 1.1"),
            "OFL-JetBrainsMono.txt" to listOf("The JetBrains Mono Project Authors", "SIL OPEN FONT LICENSE Version 1.1"),
            "LICENSE-NerdFonts.txt" to listOf("The MIT License (MIT)", "Ryan L McIntyre", "Nerd Fonts"),
        )

        for ((fileName, expectedSnippets) in requiredLicenses) {
            val sourceFile = File(thirdPartyFontsDir, fileName)
            val assetFile = File(assetLicensesDir, fileName)
            assertTrue("Missing source font license file: $sourceFile", sourceFile.isFile)
            assertTrue("Missing APK-packaged asset font license file: $assetFile", assetFile.isFile)
            assertEquals(
                "Packaged asset license $fileName must match third_party/fonts/$fileName byte-for-byte",
                sourceFile.readText(),
                assetFile.readText(),
            )
            val text = assetFile.readText()
            for (snippet in expectedSnippets) {
                assertTrue(
                    "Expected $fileName to contain \"$snippet\"",
                    text.contains(snippet),
                )
            }
        }

        val readme = File(thirdPartyFontsDir, "README.md").readText()
        val fontSha256 = sha256Hex(bundledTerminalFont)
        assertTrue("third_party/fonts/README.md must document font.ttf", readme.contains("font.ttf"))
        assertTrue("third_party/fonts/README.md must record Nerd Fonts 3.2.1 provenance", readme.contains("3.2.1"))
        assertTrue("third_party/fonts/README.md must reference LICENSE-NerdFonts.txt", readme.contains("LICENSE-NerdFonts.txt"))
        assertTrue(
            "third_party/fonts/README.md must record current font.ttf SHA-256 ($fontSha256)",
            readme.contains(fontSha256, ignoreCase = true),
        )
    }

    @Test
    fun ciAndBuildApkWorkflows_gateReleaseBuildsWithTestsLintAndApkVerification() {
        val root = repoRoot()
        val verifyScript = File(root, "scripts/verify_release_apk.py")
        assertTrue("Missing release APK verification script at $verifyScript", verifyScript.isFile)
        assertTrue("scripts/verify_release_apk.py must be executable", verifyScript.canExecute())

        val ciWorkflow = File(root, ".github/workflows/ci.yml").readText()
        assertTrue(
            "ci.yml must run :app:testReleaseUnitTest",
            ciWorkflow.contains(":app:testReleaseUnitTest"),
        )
        assertTrue(
            "ci.yml must invoke scripts/verify_release_apk.py on the built release APK",
            ciWorkflow.contains("scripts/verify_release_apk.py"),
        )

        val buildApkWorkflow = File(root, ".github/workflows/build-apk.yml").readText()
        for (requiredGate in listOf(
            ":app:testDebugUnitTest",
            ":terminal-emulator:testDebugUnitTest",
            ":app:lintDebug",
            ":terminal-emulator:lintDebug",
            "scripts/verify_release_apk.py",
        )) {
            assertTrue(
                "build-apk.yml must enforce gate '$requiredGate'",
                buildApkWorkflow.contains(requiredGate),
            )
        }
    }

    @Test
    fun verifyReleaseApkScript_passesSelfTestSuite() {
        val root = repoRoot()
        val selfTestScript = File(root, "scripts/test_verify_release_apk.py")
        assertTrue("Missing verifier self-test script at $selfTestScript", selfTestScript.isFile)

        val process = ProcessBuilder("python3", "-B", selfTestScript.absolutePath)
            .directory(root)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        assertEquals(
            "scripts/test_verify_release_apk.py failed (exit=$exitCode):\n$output",
            0,
            exitCode,
        )
    }

    @Test
    fun supplyChain_noJitpackRepo_vendoredTerminalView_andVerificationMetadataEnabled() {
        val root = repoRoot()
        val settingsText = File(root, "settings.gradle.kts").readText()
        assertFalse(
            "settings.gradle.kts must not depend on JitPack after vendoring :terminal-view",
            settingsText.contains("jitpack.io", ignoreCase = true),
        )
        assertTrue(
            "settings.gradle.kts must include local :terminal-view module",
            settingsText.contains("""include(":terminal-view")"""),
        )
        assertTrue(
            "Expected vendored terminal-view/build.gradle.kts",
            File(root, "terminal-view/build.gradle.kts").isFile,
        )
        assertTrue(
            "Expected vendored TerminalView.java",
            File(root, "terminal-view/src/main/java/com/termux/view/TerminalView.java").isFile,
        )

        val verificationFile = File(root, "gradle/verification-metadata.xml")
        assertTrue("Expected Gradle dependency verification file at $verificationFile", verificationFile.isFile)
        val xml = verificationFile.readText()
        assertTrue("verification-metadata.xml must enable metadata verification", xml.contains("<verify-metadata>true</verify-metadata>"))
        assertTrue("verification-metadata.xml must pin sha256 hashes", xml.contains("<sha256 value="))
        assertFalse(
            "verification-metadata.xml must not retain external JitPack termux-app artifacts",
            xml.contains("com.github.termux.termux-app"),
        )
    }
}
