package com.varun.obsidian.features.player

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.SpatialAudio
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.varun.obsidian.R
import com.varun.obsidian.core.audio.AudioQuality
import com.varun.obsidian.core.audio.MusicQuality
import com.varun.obsidian.core.data.local.UserPreferencesManager
import com.varun.obsidian.core.playback.CrossfadeCoordinator
import com.varun.obsidian.core.sources.NerdStats

private val badgeLineHeightStyle = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Proportional,
    trim = LineHeightStyle.Trim.None
)

@Suppress("DEPRECATION")
private val badgePlatformTextStyle = PlatformTextStyle(
    includeFontPadding = true
)

@Composable
fun PlaybackQualityLabel(
    mediaId: String?,
    isBuffering: Boolean,
    userPreferencesManager: UserPreferencesManager,
    crossfadeCoordinator: CrossfadeCoordinator,
    trackAudioQuality: AudioQuality?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val nerdStats by NerdStats.current.collectAsStateWithLifecycle()
    val racingLossless by NerdStats.racingLossless.collectAsStateWithLifecycle()
    val crossfadeState by crossfadeCoordinator.crossfadeState.collectAsStateWithLifecycle()

    val isStillRacing = mediaId != null && mediaId in racingLossless
    val wantsLossless = userPreferencesManager.effectiveAudioQuality.isLossless ||
        MusicQuality.isLossless(userPreferencesManager.musicQuality)

    // 1. Dolby Atmos (when stream is actually Dolby Atmos)
    if (nerdStats?.isDolbyAtmos == true) {
        DolbyAtmosProgressBadge(
            onClick = onClick,
            modifier = modifier
        )
        return
    }

    // 2. Genuine Hi-Res Lossless (Locked permanently — maximum tier)
    // Only in Hi-Res Lossless and Lossless: shows Lossless symbol in blur form with smooth progress sweep
    val isHiRes = nerdStats?.isHiRes == true || (trackAudioQuality?.lossless == true && ((trackAudioQuality.bitDepth ?: 0) > 16 || (trackAudioQuality.sampleRateHz ?: 0) > 48000))
    if (isHiRes) {
        val label = formatLosslessLabel(nerdStats, trackAudioQuality, isHiRes = true, isUpgrading = false)
        LosslessProgressBadge(
            text = label,
            onClick = onClick,
            modifier = modifier
        )
        return
    }

    // 3. Genuine FLAC Lossless (16-bit / 44.1kHz)
    val isGenuinelyLossless = nerdStats?.isLossless == true || (trackAudioQuality != null && trackAudioQuality.lossless)
    if (isGenuinelyLossless) {
        val labelText = formatLosslessLabel(nerdStats, trackAudioQuality, isHiRes = false, isUpgrading = isStillRacing)
        LosslessProgressBadge(
            text = labelText,
            onClick = onClick,
            modifier = modifier
        )
        return
    }

    // 4. Upgrading Quality in flight (for standard/lossy tracks before upgrade finishes)
    if (isStillRacing) {
        val baseLabel = formatLossyStreamLabel(nerdStats, userPreferencesManager.musicQuality)
        val labelText = "$baseLabel • Upgrading"
        StaticQualityBadge(
            text = labelText,
            icon = Icons.Rounded.GraphicEq,
            onClick = onClick,
            modifier = modifier
        )
        return
    }

    // 5. High Quality / Lossy stream with honest codec & bitrate badge
    if (nerdStats?.isHiQuality == true) {
        StaticQualityBadge(
            text = formatLossyStreamLabel(nerdStats, "High"),
            icon = Icons.Rounded.GraphicEq,
            onClick = onClick,
            modifier = modifier
        )
        return
    }

    // 6. Default / Standard stream label (shows actual codec/bitrate/source instead of static label)
    val fallbackText = formatLossyStreamLabel(nerdStats, userPreferencesManager.musicQuality)

    StaticQualityBadge(
        text = fallbackText,
        onClick = onClick,
        modifier = modifier
    )
}

internal fun formatLosslessLabel(
    stats: NerdStats.Snapshot?,
    trackAudioQuality: AudioQuality?,
    isHiRes: Boolean,
    isUpgrading: Boolean,
): String {
    val codec = when {
        stats?.mimeType?.contains("alac", ignoreCase = true) == true -> "ALAC"
        stats?.mimeType?.contains("wav", ignoreCase = true) == true || stats?.mimeType?.contains("pcm", ignoreCase = true) == true -> "PCM"
        else -> "FLAC"
    }
    val hz = stats?.sampleRateHz ?: trackAudioQuality?.sampleRateHz
    val rateLabel = if (hz != null && hz > 0) {
        val khz = hz / 1000.0
        if (hz % 1000 == 0) "${hz / 1000} kHz" else String.format(java.util.Locale.US, "%.1f kHz", khz)
    } else null
    val base = when {
        isHiRes && rateLabel != null -> "$codec • $rateLabel"
        isHiRes -> "Hi-Res $codec"
        rateLabel != null -> "$codec • $rateLabel"
        else -> codec
    }
    return if (isUpgrading) "$base • Upgrading" else base
}

internal fun formatLossyStreamLabel(
    stats: NerdStats.Snapshot?,
    fallbackPrefQuality: String,
): String {
    val mime = stats?.mimeType?.lowercase(java.util.Locale.ROOT).orEmpty()
    val codec = when {
        mime.contains("opus") -> "Opus"
        mime.contains("mp4a") || mime.contains("aac") -> "AAC"
        mime.contains("mpeg") || mime.contains("mp3") -> "MP3"
        mime.contains("vorbis") -> "Vorbis"
        else -> null
    }
    val kbps = stats?.bitrateKbps?.takeIf { it > 0 } ?: stats?.claimed?.kbps?.takeIf { it > 0 }
    if (codec != null && kbps != null) return "$codec • $kbps kbps"
    if (codec != null) {
        val src = stats?.sourceName?.takeIf { it.isNotBlank() }
        return if (src != null) "$codec • $src" else codec
    }
    if (kbps != null) return "$kbps kbps"
    val src = stats?.sourceName?.takeIf { it.isNotBlank() }
    val tier = when {
        stats?.isMediumQuality == true -> "Standard"
        fallbackPrefQuality.equals("High", ignoreCase = true) -> "High Quality"
        fallbackPrefQuality.equals("Medium", ignoreCase = true) -> "Medium Quality"
        fallbackPrefQuality.equals("Low", ignoreCase = true) -> "Data Saver"
        else -> "Standard"
    }
    return if (src != null) "$tier • $src" else tier
}

/**
 * Internal content for the quality badge:
 * - Quality symbol in frosted/blur form (not solid color)
 * - Typography formatted matching iOS high-craft design
 */
@Composable
private fun QualityBadgeContent(
    text: String,
    @DrawableRes iconRes: Int = R.drawable.ic_lossless,
    iconWidth: Dp = 16.dp,
    iconHeight: Dp = 9.6.dp,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        // Quality symbol in blur form (not solid color)
        Box(
            modifier = Modifier.size(width = iconWidth, height = iconHeight),
            contentAlignment = Alignment.Center
        ) {
            // Ethereal blur form layer
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier
                    .fillMaxSize()
                    .blur(2.dp, BlurredEdgeTreatment.Unbounded)
                    .graphicsLayer { alpha = 0.65f }
            )
            // Translucent glass core
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = 0.85f }
            )
        }

        Spacer(modifier = Modifier.width(5.dp))

        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                lineHeight = 18.sp,
                letterSpacing = 0.5.sp,
                lineHeightStyle = badgeLineHeightStyle,
                platformStyle = badgePlatformTextStyle
            ),
            color = Color.White,
            maxLines = 1,
            softWrap = false
        )
    }
}

/**
 * Progress glow badge with luminous progress sweep and Gaussian bloom aura.
 * - Symbol rendered in soft blur form (not solid color)
 * - Luminous progress glow sweep glides slowly, smoothly, and fluidly from left to right across both the symbol and text
 * - Gaussian bloom aura radiates around each glyph as the progress beam travels
 */
@Composable
private fun GlowingProgressBadge(
    text: String,
    @DrawableRes iconRes: Int,
    iconWidth: Dp,
    iconHeight: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sweepAnim = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        while (true) {
            sweepAnim.snapTo(0f)
            sweepAnim.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = 3200,
                    easing = CubicBezierEasing(0.38f, 0.0f, 0.22f, 1.0f)
                )
            )
            kotlinx.coroutines.delay(1400L)
        }
    }

    val beamSpan = 56.dp

    Box(
        modifier = modifier
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .defaultMinSize(minHeight = 28.dp)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center
    ) {
        // 1. Soft radiant Gaussian bloom halo (Glow aura around text and symbol)
        QualityBadgeContent(
            text = text,
            iconRes = iconRes,
            iconWidth = iconWidth,
            iconHeight = iconHeight,
            modifier = Modifier
                .blur(5.dp, BlurredEdgeTreatment.Unbounded)
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .drawWithContent {
                    drawContent()
                    val spanPx = beamSpan.toPx()
                    val totalDistance = size.width + 2f * spanPx
                    val currentX = -spanPx + sweepAnim.value * totalDistance
                    val halfWidth = spanPx * 0.9f

                    val auraBrush = Brush.linearGradient(
                        colorStops = arrayOf(
                            0.0f to Color.White.copy(alpha = 0.04f),
                            0.25f to Color.White.copy(alpha = 0.12f),
                            0.50f to Color.White.copy(alpha = 0.80f),
                            0.75f to Color.White.copy(alpha = 0.12f),
                            1.0f to Color.White.copy(alpha = 0.04f)
                        ),
                        start = Offset(currentX - halfWidth, 0f),
                        end = Offset(currentX + halfWidth, 0f),
                        tileMode = TileMode.Clamp
                    )
                    drawRect(brush = auraBrush, blendMode = BlendMode.SrcIn)
                }
        )

        // 2. Crisp specular foreground layer (Symbol + Text)
        QualityBadgeContent(
            text = text,
            iconRes = iconRes,
            iconWidth = iconWidth,
            iconHeight = iconHeight,
            modifier = Modifier
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .drawWithContent {
                    drawContent()
                    val spanPx = beamSpan.toPx()
                    val totalDistance = size.width + 2f * spanPx
                    val currentX = -spanPx + sweepAnim.value * totalDistance
                    val halfWidth = spanPx * 0.8f

                    val beamBrush = Brush.linearGradient(
                        colorStops = arrayOf(
                            0.0f to Color.White.copy(alpha = 0.45f),
                            0.20f to Color.White.copy(alpha = 0.52f),
                            0.35f to Color.White.copy(alpha = 0.72f),
                            0.50f to Color.White.copy(alpha = 1.0f),
                            0.65f to Color.White.copy(alpha = 0.72f),
                            0.80f to Color.White.copy(alpha = 0.52f),
                            1.0f to Color.White.copy(alpha = 0.45f)
                        ),
                        start = Offset(currentX - halfWidth, 0f),
                        end = Offset(currentX + halfWidth, 0f),
                        tileMode = TileMode.Clamp
                    )
                    drawRect(brush = beamBrush, blendMode = BlendMode.SrcIn)
                }
        )
    }
}

/**
 * Progress glow badge exclusively for Lossless and Hi-Res Lossless.
 */
@Composable
private fun LosslessProgressBadge(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    GlowingProgressBadge(
        text = text,
        iconRes = R.drawable.ic_lossless,
        iconWidth = 16.dp,
        iconHeight = 9.6.dp,
        onClick = onClick,
        modifier = modifier
    )
}

/**
 * Progress glow badge exclusively for genuine Dolby Atmos.
 * Uses official Dolby Double-D emblem with continuous luminous progress sweep.
 */
@Composable
private fun DolbyAtmosProgressBadge(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    GlowingProgressBadge(
        text = "Dolby Atmos",
        iconRes = R.drawable.ic_dolby,
        iconWidth = 14.8.dp,
        iconHeight = 10.dp,
        onClick = onClick,
        modifier = modifier
    )
}

@Composable
private fun StaticQualityBadge(
    text: String,
    icon: ImageVector? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .defaultMinSize(minHeight = 28.dp)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.65f),
                modifier = Modifier.size(12.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp,
                lineHeight = 18.sp,
                letterSpacing = 0.4.sp,
                lineHeightStyle = badgeLineHeightStyle,
                platformStyle = badgePlatformTextStyle
            ),
            color = Color.White.copy(alpha = 0.75f),
            maxLines = 1,
            softWrap = false
        )
    }
}
