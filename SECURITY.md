# Security Policy

## Supported versions

Obsidian Music ships regular updates, so only the latest release receives security fixes. If you are on an older build, update from the [Releases](https://github.com/Varun7009/Obsidian-Music/releases) page before reporting.

| Version | Supported |
|---|---|
| Latest release | Yes |
| Older releases | No |
| Debug / source builds | Best effort |

## Reporting a vulnerability

**Please do not open a public issue, discussion, or pull request for a security problem.**

Report it privately through GitHub: go to the repository's **Security** tab and click **Report a vulnerability** (or contact [@Varun7009](https://github.com/Varun7009)). Only the maintainers can see private security advisories.

Please include:
- What the problem is and what impact it could have
- The affected component and app version
- Steps to reproduce, or a minimal proof of concept
- Any suggested fix or mitigation if known

Obsidian Music is maintained independently. We aim to acknowledge reports promptly, evaluate severity, and ship fixes in the next release where possible. Reporters will be credited in release notes unless they prefer to remain anonymous.

## Scope

In scope:
- The Obsidian Music Android application in this repository (including native `libFLAC` JNI bindings under `app/src/main/cpp`)
- How Obsidian Music stores and handles local credentials, tokens, WebDAV/SMB settings, and backup archives
- Official build configuration and release artifacts published on this repository's Releases page

Out of scope:
- Vulnerabilities in third-party services Obsidian Music communicates with (YouTube, Spotify, lyrics providers, etc.) — report those directly to the respective service
- Unofficial builds from third-party forks, mirrors, or external app stores
- Attacks requiring a rooted device or physical access to an unlocked device
- Outdated dependencies without a demonstrable exploit against Obsidian Music

## Safe harbor

We will not pursue or support legal action against anyone who researches security issues in good faith under this policy: stay within scope, do not access or alter other users' data, and allow reasonable time to resolve the issue before public disclosure.

## Security-First & Privacy / Anonymization Standards

This project enforces a strict **security-first** and **privacy-by-default** posture with no compromises:

- **Fail closed:** Cryptographic, Android Keystore, APK signature, SHA-256 checksum, and authentication failures must fail closed rather than falling back to insecure behavior.
- **Encrypted at rest:** Session cookies and tokens must be stored with Android Keystore AES-256-GCM encryption (with AAD binding) and excluded from cloud/device backups.
- **No secrets, PII, or tracking identifiers:** Source code, logs, diagnostic exports, commit messages, PR descriptions, and issue reports must never contain:
  - API keys, passwords, cookies (`SAPISID*`, `sp_dc`), bearer/session tokens, or signing keys.
  - Real names or personal email addresses (use GitHub username and `users.noreply.github.com` email only).
  - Device serial numbers, hardware IDs, device model/fingerprint/hostname, OS usernames, or local user paths (`C:\Users\...`, `/Users/...`, `/home/...`).
  - IP addresses, MAC addresses, or unredacted media/auth URLs.
- **Anonymized diagnostics:** Exported diagnostic logs include only non-identifying platform info (Android OS version/API level) and redact tokens, headers, cookies, emails, IPs, MACs, user paths, media URIs, and runtime device identifiers.
- **Zero-network region detection:** Prefer on-device signals (`TelephonyManager`, `Locale`) over external IP geolocation services.
