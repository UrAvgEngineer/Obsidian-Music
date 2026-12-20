## Summary
<!-- Describe what this pull request changes and why. Do not include secrets, PII, device serials, hostnames, or IPs. -->

## Related Issue
<!-- Link the related issue if applicable (e.g., Fixes #123). -->

## Testing
- [ ] `./gradlew testDebugUnitTest` passes
- [ ] `./gradlew assembleDebug` succeeds
- [ ] On-device verification (if any) described generically (e.g., `Android 14 (API 34) test device` — no serial/model/IP/hostname)

## Security & Privacy Checklist
- [ ] Security-first: no weakened TLS, WebView origin checks, updater verification, backup rules, or credential encryption
- [ ] No secrets, API keys, cookies, tokens, keystores, or build artifacts included
- [ ] No real names, personal emails, device serials, device/computer info, hostnames, local home paths, or IP/MAC addresses in code, logs, commit messages, or PR description
- [ ] Commit author uses GitHub username and `users.noreply.github.com` email
- [ ] Changes follow [CONTRIBUTING.md](CONTRIBUTING.md), [AGENTS.md](AGENTS.md), and [SECURITY.md](SECURITY.md)
- [ ] Any new dependencies or assets comply with GPLv3 ([LICENSE](LICENSE))
