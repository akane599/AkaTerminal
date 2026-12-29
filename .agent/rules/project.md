---
trigger: always_on
---

# Project Information

## Overview
**AkaSSH** (`com.ivarna.akassh`) is a standalone, pure-JVM Android client for **SSH**, **Mosh**, **SFTP**, and **TCP port forwarding** (`-L`, `-R`, `-D`). It is written in Kotlin and Jetpack Compose with a vendored pure-Java Termux terminal emulator (`:terminal-emulator`), operates strictly locally with zero telemetry or cloud sync, and encrypts saved credentials in an `AndroidKeyStore`-backed AES-256-GCM vault.

## Project Structure
- **Root directory:** Gradle Kotlin DSL configuration (`build.gradle.kts`, `settings.gradle.kts`, `gradle/libs.versions.toml`), F-Droid recipe (`com.ivarna.akassh.yml`), and top-level docs (`README.md`, `PRODUCT.md`, `RELEASE.md`, `CLAUDE.md`).
- **`app/` (`:app`):** Main Android application module (`com.ivarna.akassh`) containing Kotlin source under `app/src/main/kotlin/com/ivarna/akassh/`, resources under `app/src/main/res/`, and JVM unit/integration tests under `app/src/test/kotlin/com/ivarna/akassh/`.
- **`terminal-emulator/` (`:terminal-emulator`):** Vendored pure-Java `termux-app` v0.118.0 terminal emulator (`com.termux.terminal`) adapted to `TerminalTransport`, plus unit tests under `terminal-emulator/src/test/`.
- **`docs/`:** User-facing privacy policy (`docs/privacy_policy.md`).
- **`fastlane/`:** F-Droid / Play Store metadata (`fastlane/metadata/android/en-US/`).
- **`scripts/`:** Launcher bitmap icon generator (`scripts/render_launcher_icon.py`).

## Technology Stack
- **Languages:** Kotlin (`:app`), Java (`:terminal-emulator`) — pure JVM, no NDK or C/C++
- **UI Framework:** Jetpack Compose (Material 3, dark-only Akane-iro theme)
- **Android SDK:** `compileSdk = 36`, `buildToolsVersion = "36.0.0"`, `targetSdk = 36`, `minSdk = 26`
- **Build System:** Gradle `8.14` with Kotlin DSL, AGP `8.7.3`, Kotlin `2.0.20`, JVM target `17`
- **SSH / Crypto:** `com.github.mwiede:jsch:2.28.9`, `org.bouncycastle:bcprov-jdk18on:1.85` (Ed25519, X25519, ChaCha20-Poly1305, AES-128-OCB3 for Mosh)
- **Terminal UI:** `com.github.termux.termux-app:terminal-view:v0.118.0` + `:terminal-emulator`
- **Serialization & Async:** `kotlinx-serialization-json:1.7.3`, `kotlinx-coroutines-android:1.9.0`
- **Security:** `AndroidKeyStore` (AES-256-GCM local vault), `androidx.biometric:1.1.0`
- **Storage:** Local encrypted vault file (`filesDir/vault/vault.enc`) + `SharedPreferences` (no SQLite/Room)

## Key Features
- **SSH & Mosh Terminal:** Interactive SSH shells and pure-Kotlin Mosh SSP v2 roaming UDP sessions across up to 12 tabs, with extra keys, key repeat, active-tab OSC 52 copy, tappable links, and custom monospace font import.
- **Multi-Hop & Import:** `ProxyJump` bastion routing, OpenSSH `~/.ssh/config` import, and quick-connect parsing.
- **SFTP File Browser:** SAF-based uploads/downloads, staged `0600` atomic overwrites, 512 KB text preview, and symlink-safe recursive deletion.
- **Port Forwarding:** Local (`-L`), remote (`-R`), and dynamic SOCKS5 (`-D`) TCP forwards on isolated SSH sessions.
- **Security Model:** Local-only `AndroidKeyStore` AES-256-GCM vault excluded from Android backup and device-to-device transfer (`allowBackup="false"`), strict TOFU `known_hosts`, optional biometric/device lock with 30 s grace period and `FLAG_SECURE`.
- **Foreground Service & Power:** `ConnectionService` (`specialUse`, `exported="false"`) with **Hold wakelock** and **Exit** controls, plus Mosh background Eco modes.

## Application Details
- **Application ID / Package:** `com.ivarna.akassh`
- **Version:** `0.1.0` (`versionCode = 1`)
- **Main Activity:** `MainActivity.kt` (single-activity Compose navigation across `Hosts`, `Tunnels`, `Keys`, `Settings`, `Terminal`, `SFTP`)
- **Variants:** `debug` and `release` (no product flavors; R8 minification & resource shrinking enabled in `release`; reproducible build settings for F-Droid)

## Build & Verification Commands
```sh
./gradlew :app:testDebugUnitTest :terminal-emulator:testDebugUnitTest
./gradlew :app:lintDebug :terminal-emulator:lintDebug
./gradlew :app:assembleDebug :app:assembleRelease
```
