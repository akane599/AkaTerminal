# Release Guide — AkaSSH v0.1.0

## v0.1.0 (`versionCode = 1`) Summary

### Features
- **SSH & Mosh terminal:** Multi-tab terminal emulator (up to 12 tabs, 4,000-row scrollback) powered by vendored pure-Java `:terminal-emulator` and `:terminal-view` (`termux-app` v0.118.3), with two-row extra keys, configurable key repeat, OSC 52 copy (active tab only), clickable web links, and custom monospace font import.
- **Pure-Kotlin Mosh SSP v2:** SSH `exec` bootstrap with AES-128-OCB3 UDP transport, roaming socket rebind on network handoff, and background power modes (`BACKGROUND_ECO`, `BACKGROUND_NAT_60S`, `BACKGROUND_ALWAYS`).
- **Multi-hop & config import:** `ProxyJump` bastion chains, OpenSSH `~/.ssh/config` import via SAF or clipboard, and quick-connect target parsing.
- **SFTP client:** SAF-based uploads/downloads, staged atomic overwrites (`0600`), 512 KB text preview, and symlink-safe recursive deletion.
- **Port forwarding:** Local (`-L`), remote (`-R`), and dynamic SOCKS5 (`-D`) tunnels on isolated SSH leases with optional auto-start.
- **Security & vault:** Local `AndroidKeyStore` AES-256-GCM vault (`vault.enc`), Ed25519 / RSA-4096 / ECDSA-256 key generation and import, strict TOFU `known_hosts`, optional biometric/device-credential lock with 30 s grace timer and `FLAG_SECURE`, and backup/D2D transfer exclusion.
- **Foreground service:** Live notification counters with opt-in **Hold wakelock** and **Exit** actions.

### Build & F-Droid Reproducibility
- Pure-JVM build (`:app` + `:terminal-emulator` + `:terminal-view`); no NDK, CMake, or git submodules.
- `app/fix-baseline-profiles.gradle` disables baseline profiles; `dependenciesInfo` is disabled; archive tasks use deterministic ordering without timestamps; `vcsInfo` embeds commit metadata when built from a standard checkout (not a linked worktree).
- F-Droid recipe: [com.ivarna.akassh.yml](com.ivarna.akassh.yml) (`com.ivarna.akassh`, `versionName: '0.1.0'`, `versionCode: 1`, `subdir: app`, `gradle: [yes]`).

## Pre-Release Verification Checklist

1. Confirm version metadata matches across:
   - `app/build.gradle.kts` (`applicationId = "com.ivarna.akassh"`, `versionCode = 1`, `versionName = "0.1.0"`)
   - `com.ivarna.akassh.yml` (`versionName`, `versionCode`, `CurrentVersion`, `CurrentVersionCode`)
   - `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` (`<= 500` chars)
2. Run the full verification suite (install `openssh-server` and `mosh` on Linux to include real-server integration tests):
   ```sh
   ./gradlew :app:testDebugUnitTest :app:testReleaseUnitTest :terminal-emulator:testDebugUnitTest :app:compileDebugAndroidTestKotlin :app:lintDebug :terminal-emulator:lintDebug :terminal-view:lintDebug :app:assembleDebug :app:assembleRelease
   ```
3. Signing:
   - Place signing credentials in a gitignored `keystore.properties` (`chmod 600`) at the repository root before running `:app:assembleRelease` to produce a signed release APK (`app/build/outputs/apk/release/app-release.apk`).
   - Never commit `keystore.properties` or keystore files.
4. Check the signed APK that will be published:
   ```sh
   python3 scripts/verify_release_apk.py app/build/outputs/apk/release/app-release.apk
   ```
5. Tag the release commit (`v0.1.0`) from the main checkout so `vcsInfo` embeds the exact tagged revision in the release APK.
