import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

// F-Droid reproducible builds: disable baseline profiles using Groovy script
apply(from = "fix-baseline-profiles.gradle")

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.ivarna.akassh"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.ivarna.akassh"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        vectorDrawables {
            useSupportLibrary = true
        }
        // The app ships only default (English) strings; drop the translations
        // bundled by AndroidX/Material libraries.
        resourceConfigurations += listOf("en")
    }

    // Disable dependency metadata block for F-Droid
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    val hasGitDir = rootProject.file(".git/HEAD").isFile
    if (!hasGitDir) {
        logger.warn("No .git/HEAD (linked worktree?): release APK will not embed version-control-info.textproto")
    }

    val keystorePropertiesFile = rootProject.file("keystore.properties")
    val keystoreProperties = Properties()
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use(keystoreProperties::load)
    }
    val requiredSigningKeys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
    val missingSigningKeys = if (keystorePropertiesFile.exists()) {
        requiredSigningKeys.filter { keystoreProperties.getProperty(it).isNullOrBlank() }
    } else {
        emptyList()
    }
    val hasCompleteSigningConfig = keystorePropertiesFile.exists() && missingSigningKeys.isEmpty()

    fun requireSigningProp(key: String): String =
        keystoreProperties.getProperty(key)?.takeIf { it.isNotBlank() }
            ?: throw GradleException("keystore.properties is missing required property '$key'")

    if (missingSigningKeys.isNotEmpty()) {
        val message =
            "keystore.properties is missing required property '${missingSigningKeys.first()}' " +
                "(missing: ${missingSigningKeys.joinToString(", ")})"
        logger.warn("$message; release signing is unavailable for release packaging tasks")
        val releaseSigningTasks = setOf(
            "assembleRelease",
            "bundleRelease",
            "packageRelease",
            "signReleaseBundle",
            "validateSigningRelease",
        )
        if (gradle.startParameter.taskNames.any { it.substringAfterLast(':') in releaseSigningTasks }) {
            throw GradleException(message)
        }
        gradle.taskGraph.whenReady {
            val requestedReleaseSigning = allTasks.any { task ->
                task.project == project && task.name in releaseSigningTasks
            }
            if (requestedReleaseSigning) {
                throw GradleException(message)
            }
        }
    }

    signingConfigs {
        create("release") {
            if (hasCompleteSigningConfig) {
                storeFile = rootProject.file(requireSigningProp("storeFile"))
                storePassword = requireSigningProp("storePassword")
                keyAlias = requireSigningProp("keyAlias")
                keyPassword = requireSigningProp("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // F-Droid has no keystore.properties; an empty signingConfig
            // ("release" without storeFile) fails assemble. Sign only locally.
            if (hasCompleteSigningConfig) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Embed META-INF/version-control-info.textproto (git revision) so the
            // release APK's commit can be checked against HEAD and the tag. AGP 8.7
            // reads <root>/.git/HEAD directly and fails the build in a linked git
            // worktree (.git is a file there), so worktree builds skip it; releases
            // are cut from the main checkout.
            vcsInfo {
                include = hasGitDir
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests {
            // android.util.Log etc. are stubs in JVM tests: return defaults instead of throwing
            isReturnDefaultValues = true
            isIncludeAndroidResources = true
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            // META-INF/services stays: ServiceLoader users (coroutines) read it.
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                // JSch and BouncyCastle are multi-release jars: classes for newer JVMs and
                // OSGi manifests, which Android never reads and which collide between them.
                "/META-INF/versions/**",
                // BouncyCastle's jar signatures don't match the dexed classes.
                "/META-INF/BC*.DSA",
                "/META-INF/BC*.SF",
                // BouncyCastle's tables for the Picnic signature and messages for X.509 reviews: 1.3 MB
                // that nothing here loads.
                "org/bouncycastle/pqc/crypto/picnic/**",
                "org/bouncycastle/pqc/legacy/picnic/**",
                "org/bouncycastle/x509/**",
                // Baseline profiles are off for F-Droid reproducible builds.
                "**.prof",
                "assets/dexopt/baseline.prof",
                // Coroutines debug agent probes are never used in release builds.
                "DebugProbesKt.bin",
            )
        }
    }
    lint {
        checkReleaseBuilds = true
        abortOnError = true
    }
}

// Reproducible builds configuration for F-Droid
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

configurations.configureEach {
    // Baseline profiles are disabled in fix-baseline-profiles.gradle for F-Droid reproducible builds,
    // so omit ProfileInstallerInitializer and exported ProfileInstallReceiver from the merged APK.
    exclude(group = "androidx.profileinstaller", module = "profileinstaller")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    // SSH transport; BouncyCastle supplies the algorithms Android's own provider lacks
    // (Ed25519/X25519 keys, and AES-OCB for Mosh).
    implementation(libs.jsch)
    implementation(libs.bouncycastle)

    // Embedded terminal (termux-app GPLv3: the app stays open source; see LICENSE/README).
    // The view is the published v0.118.3; the emulator is our patched :terminal-emulator source.
    implementation(libs.termux.terminal.view) {
        exclude(group = "com.github.termux.termux-app", module = "terminal-emulator")
    }
    implementation(project(":terminal-emulator"))

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core.ktx)
    testImplementation(libs.androidx.junit)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.ui.test.junit4)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.core.ktx)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
