package com.varun.obsidian.core.security

import com.varun.obsidian.core.updater.UpdateVerification
import com.varun.obsidian.core.utils.redactSensitiveMediaUris
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityHardeningTest {

    // Full URL, checksum and signer rules are covered by UpdateVerificationTest.
    @Test
    fun updateDownloadUrlAllowsOnlyUpstreamReleases() {
        assertTrue(
            UpdateVerification.isTrustedDownloadUrl(
                "https://github.com/Varun7009/Obsidian-Music/releases/download/V3.5.3/ObsidianMusic-v3.5.3.apk"
            )
        )
        assertFalse(
            "Fork releases must not be trusted by the upstream updater",
            UpdateVerification.isTrustedDownloadUrl(
                "https://github.com/UrAvgEngineer/Obsidian-Music/releases/download/v3.5.4/ObsidianMusic-v3.5.4.apk"
            )
        )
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

    @Test
    fun deviceTokenRedactionUsesWordBoundariesAndPreservesHostnamesAndGenericWords() {
        val sample = "Stream failed on https://rr1---sn-abc.googlevideo.com/videoplayback " +
            "from google api; crash on Acme One. device acmephone. acmephone-user sdk-acmephone-user " +
            "board=qcom host=acmephone.example.com"
        val redacted = redactSensitiveMediaUris(
            text = sample,
            deviceTokens = listOf("google", "acmephone", "Acme One", "qcom")
        )
        assertTrue("Hostname googlevideo.com must survive brand='google'", redacted.contains("googlevideo.com"))
        assertTrue("Generic brand word 'google' must not be stripped", redacted.contains("from google api"))
        assertTrue("Generic board name 'qcom' must not be stripped", redacted.contains("board=qcom"))
        assertTrue("Hostname containing codename must survive", redacted.contains("acmephone.example.com"))
        assertFalse("Trailing period model must be redacted", redacted.contains("Acme One"))
        assertFalse("Trailing period codename must be redacted", redacted.contains("device acmephone."))
        assertFalse("Hyphenated build token acmephone-user must be redacted", redacted.contains("acmephone-user"))
        assertFalse("Hyphenated build token sdk-acmephone-user must be redacted", redacted.contains("sdk-acmephone-user"))
    }
}
