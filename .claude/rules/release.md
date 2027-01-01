---
description: AkaSSH release procedure (commit identity, two APKs)
paths:
  - "app/build.gradle.kts"
  - "fastlane/metadata/**"
  - "com.ivarna.akassh.yml"
---
- APK commit == tag commit == GitHub release commit == HEAD. No drift.
- Build from the main checkout, never a git worktree: AGP 8.7 can't find git in a worktree and silently omits `META-INF/version-control-info.textproto`.
- Clean tree, then build both APKs in one clean run from the same HEAD: `bash .claude/scripts/gradle-check.sh clean :app:assembleRelease :app:assembleDebug`.
- Release APKs are signed with the user's own key, `~/.config/fluxlinux-ubuntufied/signing/Akane.p12`, through the repo-root `keystore.properties` (gitignored, written by the user; never read, print or commit either file). Without that file the build outputs an unsigned `app-release-unsigned.apk`. The old fork key `release.jks` stays in the same folder; never regenerate or delete either key.
- Verify the release APK with `unzip -p <apk> META-INF/version-control-info.textproto | grep revision` against `git rev-parse HEAD` and the tag. The debug APK strips `META-INF/**`; check that `aapt2 dump badging` shows the same versionCode/versionName as the release APK.
- Releases go to `akane599/AkaSSH`, titled "AkaSSH v<ver>", with two assets: `app/build/outputs/apk/release/app-release.apk` as `AkaSSH-v<ver>.apk` and `app/build/outputs/apk/debug/app-debug.apk` as `AkaSSH-v<ver>-debug.apk`.
- The release commit is `chore(release): v<ver> (<code>); …`, with the version's entry in `CHANGELOG.md` and `fastlane/metadata/android/en-US/changelogs/<code>.txt`.
- After upload, download both assets and `cmp` them against the local builds. On any mismatch, delete the tag/release and redo from the correct commit.
- Release notes (GitHub release body only, from a scratch file) list both APKs' SHA-256, say the debug APK is debug-signed for diagnosis (`run-as` works) and can't update a release install (uninstall first, which deletes app data). Never commit the checksums: that changes HEAD and so the APK.
- Verify a release candidate on the real phone with the debug APK before publishing.
- `.agent/workflows/fdroid-update.md` is the upstream procedure; it names `abhay-byte/fluxlinux`, `assembleRelease` and no debug APK, so ignore those parts.
