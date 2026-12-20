# Repository Instructions (AGENTS.md)

These rules apply to all contributors and automated coding agents working in this repository.

## 1. Security-First Always
- Treat security and user safety as non-negotiable. Never compromise on security for convenience or speed.
- Never disable TLS/certificate verification, weaken WebView origin/navigation checks, bypass signature or checksum verification, or store credentials in plaintext.
- Fail closed on cryptographic, Keystore, signature, checksum, and authentication errors.
- Keep `android:allowBackup="false"`, restrictive `backup_rules.xml` / `data_extraction_rules.xml`, strict `network_security_config.xml`, and minimal `FileProvider` paths.
- Scope exported Android components and Media3 custom commands to least privilege.

## 2. Zero Secrets, PII, or Device/Computer Information
Never commit, log, or include any of the following in source code, comments, tests, logs, commit messages, PR descriptions, or issue replies:
- Secrets, API keys, passwords, cookies (`SAPISID*`, `sp_dc`), OAuth tokens, bearer tokens, signing keys, or keystores.
- Real names or personal email addresses. Use GitHub noreply email (`<id>+<username>@users.noreply.github.com`) and your GitHub username only.
- Device or machine identifiers: serial numbers, IMEI, Android ID, hardware IDs, device model/codename/fingerprint, computer/hostname, OS username, or local user paths (`C:\Users\...`, `/Users/...`, `/home/...`).
- Network identifiers: IP addresses (IPv4/IPv6), MAC addresses, BSSID/SSID, or unredacted query strings containing tokens/signatures.

## 3. Logging & Diagnostics
- Always route **new** app logs through `ObsidianLog` (never raw `android.util.Log` or `println` for runtime/user data).
- Ensure every log message and exported diagnostic report passes through redaction (`redactSensitiveMediaUris`).
- Export only non-identifying platform info (e.g., generic Android OS release and API level). Never export `Build.MODEL`, `Build.MANUFACTURER`, `Build.DEVICE`, `Build.FINGERPRINT`, `Build.SERIAL`, `Build.HOST`, IPs, or emails.
- **Known debt (existing direct `android.util.Log` calls — do not migrate in unrelated PRs):**
  - `app/src/main/java/com/varun/obsidian/core/audio/DspChain.kt` (1)
  - `app/src/main/java/com/varun/obsidian/core/audio/PrecisionAudioSink.kt` (2)
  - `app/src/main/java/com/varun/obsidian/core/audio/dsp/AnalogBassEngine.kt` (1)
  - `app/src/main/java/com/varun/obsidian/core/audio/dsp/DigitalFilterEngine.kt` (1)
  - `app/src/main/java/com/varun/obsidian/core/audio/dsp/DspEngine.kt` (31)
  - `app/src/main/java/com/varun/obsidian/core/audio/dsp/JadooDspManager.kt` (2)
  - `app/src/main/java/com/varun/obsidian/core/playback/CrossfadeEngine.kt` (24)
  - `app/src/main/java/com/varun/obsidian/core/playback/DolbyManager.kt` (9)
  - `app/src/main/java/com/varun/obsidian/core/playback/ObsidianPlaybackService.kt` (35)
  - `app/src/main/java/com/varun/obsidian/core/playback/PlaybackController.kt` (4)
  - `app/src/main/java/com/varun/obsidian/core/playback/QueueCheckpoint.kt` (2)
  - `app/src/main/java/com/varun/obsidian/core/ui/FrozenPlayerGlass.kt` (2)
  - `app/src/main/java/com/varun/obsidian/core/utils/ObsidianCrashHandler.kt` (1)
  - `app/src/main/java/com/varun/obsidian/features/category/FolderViewModel.kt` (1)
  - `app/src/main/java/com/varun/obsidian/features/home/data/repository/HomeRepository.kt` (3)
  - `app/src/main/java/com/varun/obsidian/features/player/CanvasArtworkPlayer.kt` (1)
  - `app/src/main/java/com/varun/obsidian/features/profile/SpotifyIntegrationViewModel.kt` (1)
  - `app/src/main/java/com/varun/obsidian/features/widget/ObsidianWidgetProvider.kt` (3)
  - `app/src/main/java/com/varun/obsidian/features/widget/WidgetPersistence.kt` (1)

## 4. Verification & Git Hygiene
- Run unit tests and debug build verification before committing (`./gradlew testDebugUnitTest assembleDebug`).
- Configure repository git hooks: `git config core.hooksPath .githooks`.
- Verify git identity before committing: `git config user.name` (GitHub username only) and `git config user.email` (`users.noreply.github.com`).
- **Never put adb serials or device models in PR text, commit messages, or issues — GitHub keeps edit history.** Refer to test devices generically (e.g., `Android 14 (API 34) test device`).
