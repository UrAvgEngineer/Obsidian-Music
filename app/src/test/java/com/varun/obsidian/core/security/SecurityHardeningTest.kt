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
            "https://example.com/stream?sig=mySig&apiKey=myKey user@example.com " +
            "ip=192.168.1.42 ipv6=2001:0db8:85a3:0000:0000:8a2e:0370:7334 " +
            "mac=AA:BB:CC:DD:EE:FF path=C:\\Users\\alice\\project"
        val redacted = redactSensitiveMediaUris(sample)
        assertFalse(redacted.contains("secret123"))
        assertFalse(redacted.contains("abc123"))
        assertFalse(redacted.contains("xyz789"))
        assertFalse(redacted.contains("mySig"))
        assertFalse(redacted.contains("myKey"))
        assertFalse(redacted.contains("user@example.com"))
        assertFalse(redacted.contains("192.168.1.42"))
        assertFalse(redacted.contains("2001:0db8:85a3"))
        assertFalse(redacted.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(redacted.contains("alice"))
    }

    @Test
    fun transparentQualityBadgesReflectActualStreamCodecAndBitrate() {
        val opusSnap = com.varun.obsidian.core.sources.NerdStats.Snapshot(
            mimeType = "audio/opus",
            bitrateKbps = 128,
            sampleRateHz = 48_000,
            channels = 2,
            sourceName = "YouTube"
        )
        org.junit.Assert.assertEquals(
            "Opus • 128 kbps",
            com.varun.obsidian.features.player.formatLossyStreamLabel(opusSnap, "Lossless")
        )

        val flacSnap = com.varun.obsidian.core.sources.NerdStats.Snapshot(
            mimeType = "audio/flac",
            bitrateKbps = 900,
            sampleRateHz = 44_100,
            channels = 2,
            bitDepth = 16,
            sourceName = "Monochrome"
        )
        org.junit.Assert.assertEquals(
            "FLAC • 44.1 kHz",
            com.varun.obsidian.features.player.formatLosslessLabel(flacSnap, null, isHiRes = false, isUpgrading = false)
        )
        org.junit.Assert.assertEquals(
            "FLAC • 96 kHz",
            com.varun.obsidian.features.player.formatLosslessLabel(
                com.varun.obsidian.core.sources.NerdStats.Snapshot("audio/flac", 2400, 96_000, 2, bitDepth = 24),
                null,
                isHiRes = true,
                isUpgrading = false
            )
        )
    }
}
