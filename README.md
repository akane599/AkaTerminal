# AkaSSH

A standalone, pure-JVM Android client for **SSH**, **Mosh**, **SFTP**, and **TCP port forwarding**, built with Jetpack Compose and a Termux-derived terminal emulator.

By [akane599](https://github.com/akane599) · GPL-3.0-only · Android 8.0+ (`minSdk 26`, `targetSdk 36`) · `com.ivarna.akassh`

---

## Features

- **SSH & roaming Mosh terminal.** Up to 12 concurrent terminal tabs (4,000-row scrollback each) with a two-row extra-keys bar, configurable key repeat, active-tab OSC 52 clipboard copy, bracketed paste, tappable `http://`/`https://` links, and built-in JetBrainsMono Nerd Font (or any user-imported monospace `.ttf`/`.otf` font).
- **Pure-Kotlin Mosh SSP v2.** Bootstraps `mosh-server` over SSH and runs AES-128-OCB3 UDP transport in pure Kotlin/JVM with seamless Wi-Fi/cellular roaming and configurable background power modes (`BACKGROUND_ECO`, `BACKGROUND_NAT_60S`, `BACKGROUND_ALWAYS`).
- **Multi-hop ProxyJump & OpenSSH config import.** Connect through jump hosts, import `~/.ssh/config` via Android's document picker or clipboard, or quick-connect using `[ssh://][user@]host[:port]`.
- **SFTP file manager.** Browse remote directories, preview text files (up to 512 KB), upload/download via Android's Storage Access Framework (no broad storage permission required), perform staged atomic overwrites, and run symlink-safe recursive deletes.
- **TCP port forwarding.** Local (`-L`), remote (`-R`), and dynamic SOCKS5 (`-D`, RFC 1928 `CONNECT`) forwards, each running on an isolated SSH session with optional auto-start on connect.
- **Encrypted local vault & TOFU host keys.**
  - Saved hosts, Ed25519 / RSA-4096 / ECDSA-256 private keys, passphrases, passwords, startup commands, tunnel rules, and `known_hosts` are stored in `filesDir/vault/vault.enc`, encrypted with **AES-256-GCM** using a non-exportable `AndroidKeyStore` master key.
  - Strict Trust-On-First-Use (`StrictHostKeyChecking=yes`) host-key verification bound to canonical `host:port` targets.
  - Optional biometric / device-credential app lock with a 30-second background grace period and `FLAG_SECURE` screenshot/recents protection.
  - Local-only operation with zero telemetry, zero cloud sync, and strict Android backup / device-to-device transfer exclusion (`allowBackup="false"`, allowlist limited to terminal UI preferences).
- **Background session control.** Non-exported `specialUse` foreground service displays live session, tunnel, and transfer counts with **Hold wakelock** and **Exit** notification actions.

## Architecture

AkaSSH is a three-module pure-JVM Gradle project with no NDK, no JNI/C++ code, no git submodules, and no SQLite/Room database:

- **`:app` (`com.ivarna.akassh`)** — Kotlin + Jetpack Compose (Material 3 dark-only Akane-iro theme), `mwiede/jsch` + BouncyCastle (`bcprov-jdk18on`) for SSH/SFTP/Mosh cryptography, `kotlinx.serialization` for vault storage, and `AndroidKeyStore` + `androidx.biometric` for vault security.
- **`:terminal-emulator` (`com.termux.terminal`)** — Vendored pure-Java `termux-app` v0.118.3 terminal emulator stripped of PTY/JNI code and adapted to AkaSSH's `TerminalTransport` interface.
- **`:terminal-view` (`com.termux.view`)** — Vendored pure-Java `termux-app` v0.118.3 `TerminalView` widget paired with `:terminal-emulator` (no external JitPack dependency).

## Build & Test

Prerequisites: **JDK 17** and the **Android SDK** (`compileSdk 36`, `buildToolsVersion 36.0.0`) configured via `ANDROID_HOME`.

```sh
# Run JVM unit tests (and real-server SSH/Mosh integration tests if sshd & mosh-server are installed)
./gradlew :app:testDebugUnitTest :terminal-emulator:testDebugUnitTest

# Run Android Lint
./gradlew :app:lintDebug :terminal-emulator:lintDebug

# Assemble debug and release APKs
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

Release signing reads an optional, gitignored `keystore.properties` file at the repository root (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). Without it, `:app:assembleRelease` produces an unsigned, R8-minified reproducible APK compatible with the F-Droid recipe in [com.ivarna.akassh.yml](com.ivarna.akassh.yml).

## Documentation

| Document | Description |
|----------|-------------|
| [Privacy policy](docs/privacy_policy.md) | Permissions, local AES-256-GCM vault, backup exclusion, and zero telemetry |
| [Product](PRODUCT.md) | Product scope, UX principles, and platform constraints |
| [Release guide](RELEASE.md) | v0.1.0 release summary and reproducible build verification |

## Issues

Report bugs or request features at [github.com/akane599/AkaSSH/issues](https://github.com/akane599/AkaSSH/issues).

## License

GNU General Public License v3.0 (`GPL-3.0-only`). See [LICENSE](LICENSE).

AkaSSH bundles [termux-app](https://github.com/termux/termux-app) v0.118.3 (GPLv3) for `TerminalEmulator` (`:terminal-emulator`) and `TerminalView` (`:terminal-view`). UI and terminal typefaces (Archivo and JetBrains Mono) are licensed under the SIL Open Font License 1.1; see [third_party/fonts/README.md](third_party/fonts/README.md).
