# Product

<!-- impeccable:product-schema 1 -->

## Platform

android (`com.ivarna.akassh`, `minSdk 26`, `targetSdk 36`, `compileSdk 36`)

## Users
- **Primary:** Developers, systems administrators, and mobile power users connecting from Android devices to remote Linux/Unix servers for interactive shells, full-screen TUIs (`vim`, `tmux`, agent CLIs), roaming Mosh sessions, SFTP file management, and TCP port forwarding.
- **Secondary:** Privacy-conscious users seeking an open-source, reproducible, local-only SSH/Mosh client with hardware-backed credential encryption and zero cloud sync or telemetry.

## Product Purpose
AkaSSH is a standalone, pure-JVM Android client for SSH, Mosh, SFTP, and TCP port forwarding (`-L`, `-R`, `-D`). It combines a fast, Termux-grade embedded terminal emulator with an encrypted local vault (`AndroidKeyStore` AES-256-GCM), strict TOFU host-key verification, and battery-aware roaming so remote sessions stay reliable on mobile networks.

## Positioning
A single self-contained, zero-native-code Android app (pure Kotlin/Java, no NDK, no external plugins, no cloud account) that treats interactive terminal ergonomics, cryptographic hygiene, and mobile battery/network transitions as first-class requirements.

## Operating Context
- Used one-handed on phones and tablets for both quick remote checks and long-running terminal sessions, frequently with the soft keyboard and two-row extra-keys bar.
- Navigation: Single-activity Jetpack Compose app (`MainActivity`) with four bottom navigation tabs (`Hosts`, `Tunnels`, `Keys`, `Settings`), dedicated `Terminal` (with session drawer supporting up to 12 tabs) and `SFTP` screens, and modal `SshPromptHost` dialogs for host-key verification and authentication.
- Background continuity: A non-exported `specialUse` foreground service keeps active SSH/Mosh/SFTP/tunnel connections alive with a persistent notification carrying **Hold wakelock** and **Exit** actions.

## Capabilities and Constraints
- Pure-JVM three-module Gradle build (`:app` in Kotlin/Compose Material 3, `:terminal-emulator` and `:terminal-view` in Java derived from `termux-app` v0.118.3); no NDK, CMake, or git submodules.
- Local-only data model: credentials, keys, hosts, tunnels, and `known_hosts` live in `filesDir/vault/vault.enc` (AES-256-GCM, excluded from cloud backup and device-to-device transfer). No SQLite/Room database, no analytics, no remote backend.
- SFTP, OpenSSH config import, key import, and custom font selection use Android's Storage Access Framework (SAF) without requesting broad external storage permissions.
- Reproducible release builds for F-Droid (`com.ivarna.akassh.yml`, baseline profiles disabled, dependency metadata omitted).

## Brand Commitments
- **Name:** AkaSSH (`com.ivarna.akassh`), authored by `akane599`, licensed `GPL-3.0-only`.
- **Visual identity:** Dark-only Akane-iro (dusk madder red `#D2383F` over deep indigo-sumi surfaces) with the horizon line signature.
- **Launcher icon:** Twilight prompt chevron `›` and akane sun on the horizon; vector drawables are the source of truth and `scripts/render_launcher_icon.py` rasterizes mipmaps and `fastlane/metadata/android/en-US/images/icon.png`.

## Evidence on Hand
- No user counts, testimonials, or press claims; do not invent any.
- Runtime verification is backed by JVM unit tests and real local `sshd`/`mosh-server` integration tests under `app/src/test/` and `terminal-emulator/src/test/`.

## Product Principles
1. **Terminal ergonomics first:** Fast rendering, reliable extra keys, bracketed paste, and unobtrusive chrome.
2. **Fail-closed security:** Strict TOFU host-key checks, encrypted local-only vault, explicit confirmation for destructive or trust-changing actions, and backup exclusion for all secrets.
3. **Mobile network resilience:** First-class Mosh roaming, configurable background Eco modes, isolated tunnel sessions, and honest connection state.
4. **No surprises:** Clear, plain-language prompts and zero unsolicited network traffic.

## Accessibility & Inclusion
- Touch targets meet 48dp minimums; font scaling must not clip controls; interactive extra keys and lock overlays expose explicit content descriptions and semantics.
- The app ships dark-only (`ThemeMode.DARK`) with high-contrast Akane-iro / Shironeri ink tokens.
