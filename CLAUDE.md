# CLAUDE.md — AkaSSH

AkaSSH (`com.ivarna.akassh`, `v0.1.0`, `versionCode = 1`) is a standalone, pure-JVM/Kotlin Android client for **SSH**, **Mosh**, **SFTP**, and **TCP port forwarding** (`-L`, `-R`, `-D`), paired with a vendored pure-Java Termux terminal emulator (`:terminal-emulator`) and Jetpack Compose UI.

## Stack & Structure
- **Toolchain:** JDK 17 · Gradle `8.14` · AGP `8.7.3` · Kotlin `2.0.20` · `compileSdk = 36` · `buildToolsVersion = "36.0.0"` · `targetSdk = 36` · `minSdk = 26`
- **Pure JVM:** No NDK, no JNI/C++, no git submodules, no product flavors (`debug` and `release` only), no DI framework, no Room/SQLite database, no analytics/HTTP backend.
- **Modules (`settings.gradle.kts`):**
  - `:app` (`app/src/main/kotlin/com/ivarna/akassh/`) — Kotlin + Jetpack Compose (Material 3 dark-only Akane-iro theme), single activity `MainActivity`, foreground service `ConnectionService`.
  - `:terminal-emulator` (`terminal-emulator/src/main/java/com/termux/terminal/`) — Vendored `termux-app` v0.118.3 pure-Java terminal emulator adapted to `TerminalTransport`.
  - `:terminal-view` (`terminal-view/src/main/java/com/termux/view/`) — Vendored `termux-app` v0.118.3 pure-Java `TerminalView` widget.
- **Key dependencies (`gradle/libs.versions.toml`):** `com.github.mwiede:jsch:2.28.9`, `org.bouncycastle:bcprov-jdk18on:1.86`, `kotlinx-serialization-json:1.7.3`, `kotlinx-coroutines-android:1.9.0`, `androidx.biometric:1.1.0` (verified via `gradle/verification-metadata.xml`; no JitPack dependency).

## Architecture Map (`:app`)
- `core/runtime/` — `AppRuntime` process-wide wiring, `SshInteractionBridge` (serialized UI prompt bridge), `VaultAutoLock` (30 s `elapsedRealtime` grace timer).
- `core/vault/` — `VaultCrypto` (`AndroidKeyStore` AES-256-GCM alias `AkaSshVaultMasterKey`), `VaultRepository` (atomic `.tmp` + `fsync` + move to `filesDir/vault/vault.enc`), `VaultModels` (secret-redacting `toString()`), `SshKeyManager`, `SshConfigParser`.
- `core/ssh/` — `CryptoBootstrap` (appends full `BouncyCastleProvider` last without shadowing Conscrypt/Keystore), `HostKeyVerifier` / `TofuHostKeyRepository` (`StrictHostKeyChecking=yes` bound to canonical `host:port`), `JschDialer` (single-hop + ProxyJump), `SshConnectionManager` (refcounted leases + `isolated = true` bypass), `SshShellTransport`.
- `core/mosh/` — Pure-Kotlin Mosh SSP v2: `MoshBootstrapper`, `MoshCrypto` (AES-128-OCB3), `MoshFragmenter` (zlib 4 MB cap), `MoshProtobuf`, `MoshSspTransport` (roaming UDP + background Eco modes).
- `core/tunnel/` — `TunnelManager`, `JschForwarder` (`-L`/`-R`/`-D` defaulting blank bind to `127.0.0.1`), `Socks5Server` (RFC 1928 CONNECT).
- `core/sftp/` — `SftpClient` / `SftpSession` (symlink-safe delete, staged `0600` overwrite, 512 KB text preview), `JschSftpChannel` (glob escaping, discard-on-error), `SftpPaths`.
- `core/terminal/`, `core/service/`, `core/power/` — `SessionRegistry` (up to 12 tabs), `TerminalFont`, `TerminalWakeLock`, `ConnectionService` (`specialUse`, `exported="false"`), `PowerAndNetworkMonitor`.
- `ui/` — Compose screens (`Hosts`, `Tunnels`, `Keys`, `Settings`, `Terminal`, `SFTP`, `TerminalSettings`, `KnownHosts`, `VaultLockScreen`), `SshPromptDialogs`, terminal gesture/clipboard/link/extra-keys helpers, Akane-iro theme.

## Security & Reliability Invariants
- **Vault & backups:** Never weaken `allowBackup="false"` or add anything other than `akassh_terminal_prefs.xml` to `backup_rules.xml` / `data_extraction_rules.xml`. Never overwrite an unreadable/corrupt `vault.enc`.
- **Fail-closed when locked:** `KnownHostsStore` throws `VaultLockedException` while locked; `SshPromptHost` stays suppressed when `VaultLockScreen` covers the UI.
- **Provider precedence:** Always append `BouncyCastleProvider` last; never insert it ahead of Android's Conscrypt or `AndroidKeyStore`.
- **Credential hygiene:** Zero transient key/passphrase byte arrays, remove JSch identities after dialing, never log secrets in `toString()` or exceptions, and never commit `keystore.properties`.
- **Lint & tests:** `app/build.gradle.kts` enables `lint { checkReleaseBuilds = true; abortOnError = true }`. Do not suppress lint warnings or weaken tests to make checks pass.

## Commands
Set `ANDROID_HOME` to the Android SDK path (e.g. `ANDROID_HOME=/home/akane/Android/Sdk`) and run from the repository root:

```sh
# Unit & real-server integration tests (sshd + mosh-server run automatically when installed)
./gradlew :app:testDebugUnitTest :terminal-emulator:testDebugUnitTest

# Android Lint across all modules
./gradlew :app:lintDebug :terminal-emulator:lintDebug :terminal-view:lintDebug

# Debug and R8-minified release APKs
./gradlew :app:assembleDebug :app:assembleRelease

# Compact log wrapper (preserves exit code, saves full log to .claude/logs/)
bash .claude/scripts/gradle-check.sh :app:testDebugUnitTest :terminal-emulator:testDebugUnitTest
```

- **Install & launch debug build on device:**
  `./gradlew :app:installDebug && adb shell am start -n com.ivarna.akassh/.MainActivity`
- **CI (`.github/workflows/ci.yml`):** Runs `:app:testDebugUnitTest`, `:app:testReleaseUnitTest`, `:terminal-emulator:testDebugUnitTest`, `:app:compileDebugAndroidTestKotlin`, `:app:lintDebug`, `:terminal-emulator:lintDebug`, `:terminal-view:lintDebug`, `:app:assembleDebug`, and `:app:assembleRelease` with `openssh-server` and `mosh` installed, then `scripts/verify_release_apk.py` on the release APK. On-demand APK builds live in `.github/workflows/build-apk.yml`.
- **Release & metadata:** F-Droid recipe is `com.ivarna.akassh.yml`, store metadata is in `fastlane/metadata/android/en-US/`, and launcher bitmap icons are regenerated via `python3 scripts/render_launcher_icon.py`.

## Workflow Conventions
- Write or update a reproducing unit test for every bug fix where feasible.
- Give parallel agents explicit, disjoint file ownership; never run concurrent Gradle builds inside the same working directory.
- Commit explicit file paths (never `git commit -a`).
- Run the full unit test, lint, and build suite before finalizing changes.

<!-- BATON:RULES:START -->
## Handoff protocol (baton)

This workspace keeps durable handoff state so that any agent (Codex, Claude Code, opencode, Antigravity) can take over
mid-task. Text between these markers is managed by `baton`; put your own rules outside them.

**Which task is it?**

- The user's request is the task. A new request stays the task also when these notes describe an older one:
  keep the old objective out of it, and replace the snapshot when the new work starts.
- "Continue" or "devam et" inside a conversation means that conversation's own task. Go on with it; no takeover
  is needed.

**Taking over earlier work** (a new session asked to continue, resume or pick up what another one left)

1. Run `baton resume` (if `baton` is not on PATH: `python3 ~/.baton/bin/baton resume`). It reports how the
   previous session ended, its last commands and errors, the git state, whether the notes are stale, and any
   task that has a record of its own.
2. Read `AGENT_HANDOFF.md`, then `.agent-handoff/snapshot.md`, `risks.md` and `backlog.md`. Open the other files in `.agent-handoff/` only when the task needs them.
3. When the notes and the code disagree, trust the code and the resume brief, then correct the notes.
4. Before changing code, state what the previous agent was doing and the next concrete step. Resume from the
   brief and the notes instead of asking the user to repeat the task.

**While working**

- After every meaningful step (a patch applied, a build or test that passed or failed, a decision), update `.agent-handoff/snapshot.md` in place: objective, status, next actions, active files, blockers.
  Do not wait for the end of the task: a session can be cut off at any moment.
- Record build and test results in `validation.md`, durable decisions in `decisions.md`, follow-ups in `backlog.md`, risks and unknowns in `risks.md`.
- After updating the notes, run `baton checkpoint -m "<what just happened>"`.
- Keep the snapshot short and current; replace stale lines instead of appending history.
- Never put secrets, long logs or transcript dumps in handoff files. Mark unverified facts `UNKNOWN`.

**When a skill keeps its own record of the task**

- Some skills keep the state of their task in files of their own: an audit run by `repo-audit` keeps it under
  `.audit/`. While such a skill runs, that record is the handoff state. Follow the skill's rules about what
  may be written in this workspace, also where they allow less than the lines above, and never edit its
  files by hand.
- `baton resume` reports such a record and names the skill that continues it. Take the task over through
  that skill, not from the notes.
- When that task ends, bring `.agent-handoff/snapshot.md` up to date (what was done, where the result is) and run
  `baton checkpoint`.

**Before the final response of a non-trivial task**

- Refresh `.agent-handoff/snapshot.md`, then run `baton checkpoint -m "closeout"`.

Files under `.agent-handoff/baton/` are machine-written. Do not edit them.
<!-- BATON:RULES:END -->
