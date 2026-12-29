# Privacy Policy for AkaSSH

**Last updated:** December 29, 2026

AkaSSH (`com.ivarna.akassh`) is a standalone SSH, Mosh, SFTP, and TCP port-forwarding client for Android. This policy explains what data the app handles, which permissions it uses, and where your data is stored.

## 1. No Data Collection or Cloud Sync

AkaSSH operates entirely on your device. There is no developer-operated backend server, no account system, no cloud sync, no analytics, no advertising SDK, no tracking, and no third-party crash reporting.

## 2. Network Connections

AkaSSH does not phone home or download external assets in the background. All network traffic goes exclusively to servers and endpoints that you configure and initiate:

- **SSH sessions** (including multi-hop `ProxyJump` bastions you configure)
- **Mosh UDP sessions** bootstrapped over SSH to your remote `mosh-server`
- **SFTP file transfers** over your authenticated SSH sessions
- **Port forwarding** (`-L` local, `-R` remote, and `-D` dynamic SOCKS5) configured by you

If you explicitly tap a web link (`http://` or `https://`) in terminal output, Android hands that URL to your chosen browser app.

## 3. Permissions & Platform Capabilities

AkaSSH requests only the permissions declared in `AndroidManifest.xml`:

- **Network (`INTERNET`, `ACCESS_NETWORK_STATE`)**: Connects to your SSH, Mosh, and SFTP hosts, operates user-configured port forwards, and detects network changes (such as Wi-Fi to cellular handoff) to roam Mosh sessions and check tunnel liveness.
- **Notifications (`POST_NOTIFICATIONS`)**: Displays the ongoing connection notification showing active sessions, tunnels, and transfers, with **Hold wakelock** and **Exit** controls.
- **Foreground service (`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`)**: Keeps user-started SSH, Mosh, SFTP, and port-forwarding connections alive while you switch to other apps.
- **Wake lock (`WAKE_LOCK`)**: Opt-in partial wake lock (**Hold wakelock**), used only when you turn it on and released automatically when you release it or when all active sessions, tunnels, and transfers end.
- **Biometric / device credential lock (optional)**: When enabled in Settings, AkaSSH uses Android's system `BiometricPrompt` to lock access to your vault and enables `FLAG_SECURE` to prevent screenshots and recents previews. AkaSSH never accesses or stores raw biometric data.
- **Document picker (Storage Access Framework)**: AkaSSH does not request `MANAGE_EXTERNAL_STORAGE` or broad external storage permissions. When you choose files for SFTP uploads/downloads, import an OpenSSH config or SSH key, or select a custom monospace font, Android grants access only to the specific files you select.

## 4. Local Storage, Encryption & Backup Exclusion

- **Encrypted local vault**: Host profiles, SSH private keys, optional key passphrases, saved host passwords, startup commands, port-forwarding rules, and trusted `known_hosts` fingerprints are stored locally in app-private storage (`vault.enc`), encrypted with **AES-256-GCM** under a non-exportable, device-bound master key in `AndroidKeyStore`.
- **Excluded from backups and device transfers**: Android backup is disabled (`android:allowBackup="false"`), and Android backup and device-to-device transfer rules (`backup_rules.xml`, `data_extraction_rules.xml`) strictly exclude the encrypted vault, connection settings, and lock settings so credentials never leave your device. Only non-sensitive terminal display preferences (`akassh_terminal_prefs.xml`) are listed in the allowlist.
- **In-memory data**: Decrypted vault contents and terminal scrollback stay in process memory only while the vault is unlocked or sessions are open, and are cleared when the vault locks or the app exits.
- **Deleting your data**: Uninstalling AkaSSH or clearing its app data in Android Settings permanently deletes the encrypted vault, saved keys, `known_hosts`, custom font, and preferences. Files you downloaded to shared storage through the Android document picker remain where you saved them.

## 5. Changes

Updates to this privacy policy are published in `docs/privacy_policy.md` in the project repository.

## 6. Contact

For privacy questions or issues, please open an issue at [github.com/akane599/AkaSSH/issues](https://github.com/akane599/AkaSSH/issues).
