package com.varun.obsidian.core.security

import com.varun.obsidian.core.updater.UpdateManager
import com.varun.obsidian.core.utils.redactSensitiveMediaUris
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityHardeningTest {

    @Test
    fun updateDownloadUrlAllowsOnlyTrustedHttpsGithubReleases() {
        assertTrue(
            UpdateManager.isAllowedUpdateDownloadUrl(
                "https://github.com/Varun7009/Obsidian-Music/releases/download/V3.5.3/ObsidianMusic-v3.5.3.apk"
            )
        )
        assertTrue(
            UpdateManager.isAllowedUpdateDownloadUrl(
                "https://github.com/UrAvgEngineer/Obsidian-Music/releases/download/v3.5.4/ObsidianMusic-v3.5.4.apk"
            )
        )
        assertFalse(
            UpdateManager.isAllowedUpdateDownloadUrl(
                "http://github.com/Varun7009/Obsidian-Music/releases/download/V3.5.3/ObsidianMusic-v3.5.3.apk"
            )
        )
        assertFalse(
            UpdateManager.isAllowedUpdateDownloadUrl(
                "https://evil.example/Varun7009/Obsidian-Music/releases/download/V3.5.3/app.apk"
            )
        )
        assertFalse(
            UpdateManager.isAllowedUpdateDownloadUrl(
                "https://github.com/OtherUser/Obsidian-Music/releases/download/V3.5.3/app.apk"
            )
        )
    }

    @Test
    fun sha256ValidationAcceptsOnly64HexChars() {
        assertTrue(UpdateManager.isValidSha256Hex("0a5facab05fe0e9ef6d6aafceac6ac6a8c252a4fa57ec952357904a012f39b2f"))
        assertFalse(UpdateManager.isValidSha256Hex(null))
        assertFalse(UpdateManager.isValidSha256Hex(""))
        assertFalse(UpdateManager.isValidSha256Hex("deadbeef"))
        assertFalse(UpdateManager.isValidSha256Hex("g".repeat(64)))
    }

    @Test
    fun diagnosticRedactionMasksTokensCookiesHeadersAndEmails() {
        val sample = "Authorization: Bearer secret123 Cookie: SAPISID=abc123; sp_dc=xyz789 " +
            "https://example.com/stream?sig=mySig&apiKey=myKey user@example.com"
        val redacted = redactSensitiveMediaUris(sample)
        assertFalse(redacted.contains("secret123"))
        assertFalse(redacted.contains("abc123"))
        assertFalse(redacted.contains("xyz789"))
        assertFalse(redacted.contains("mySig"))
        assertFalse(redacted.contains("myKey"))
        assertFalse(redacted.contains("user@example.com"))
    }
}
