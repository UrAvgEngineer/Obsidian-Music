package com.varun.obsidian.features.equalizer

import com.varun.obsidian.core.audio.LinearPhaseAccuracy
import com.varun.obsidian.core.audio.LinearPhaseKernelManager
import com.varun.obsidian.core.audio.LinearPhaseQuality
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.BiquadBandState
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.FilterBand
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.FilterType
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.round
import kotlin.math.roundToInt

internal typealias PeqBand = BiquadBandState

internal fun PeqBand.toFilterBand() = FilterBand(isEnabled, type, frequency, gain, q)

internal val FilterType.usesGain: Boolean
    get() = this == FilterType.Peak || this == FilterType.LowShelf || this == FilterType.HighShelf

internal val FilterType.label: String
    get() = when (this) {
        FilterType.Peak -> "Peak"
        FilterType.LowShelf -> "Low shelf"
        FilterType.HighShelf -> "High shelf"
        FilterType.LowPass -> "Low pass"
        FilterType.HighPass -> "High pass"
        FilterType.BandPass -> "Band pass"
        FilterType.Notch -> "Notch"
        FilterType.AllPass -> "All pass"
    }

internal val LinearPhaseQuality.label: String
    get() = when (this) {
        LinearPhaseQuality.EFFICIENT -> "Efficient"
        LinearPhaseQuality.BALANCED -> "Balanced"
        LinearPhaseQuality.PRECISE -> "Precise"
    }

internal val LinearPhaseQuality.delayMs: Int
    get() = when (this) {
        LinearPhaseQuality.EFFICIENT -> 64
        LinearPhaseQuality.BALANCED -> 107
        LinearPhaseQuality.PRECISE -> 192
    }

/** Maps between 0..1 control positions and band values. Frequency and width are logarithmic. */
internal object PeqScale {
    private val LOG_MIN_HZ = ln(DigitalFilterEngine.MIN_FREQUENCY_HZ.toDouble())
    private val LOG_MAX_HZ = ln(DigitalFilterEngine.MAX_FREQUENCY_HZ.toDouble())
    private val LOG_MIN_Q = ln(DigitalFilterEngine.MIN_Q.toDouble())
    private val LOG_MAX_Q = ln(DigitalFilterEngine.MAX_Q.toDouble())

    fun frequencyToFraction(hz: Float): Float = toFraction(hz, LOG_MIN_HZ, LOG_MAX_HZ)

    fun fractionToFrequency(fraction: Float): Float =
        exp(LOG_MIN_HZ + fraction.coerceIn(0f, 1f) * (LOG_MAX_HZ - LOG_MIN_HZ)).toFloat()

    /** Steps a listener can read back: 0.1 Hz below 100 Hz, otherwise 1 Hz. */
    fun tidyFrequency(hz: Float): Float {
        val tidy = if (hz < 100f) round(hz * 10f) / 10f else round(hz)
        return tidy.coerceIn(DigitalFilterEngine.MIN_FREQUENCY_HZ, DigitalFilterEngine.MAX_FREQUENCY_HZ)
    }

    fun qToFraction(q: Float): Float = toFraction(q, LOG_MIN_Q, LOG_MAX_Q)

    fun fractionToQ(fraction: Float): Float {
        val q = exp(LOG_MIN_Q + fraction.coerceIn(0f, 1f) * (LOG_MAX_Q - LOG_MIN_Q)).toFloat()
        return (round(q * 100f) / 100f).coerceIn(DigitalFilterEngine.MIN_Q, DigitalFilterEngine.MAX_Q)
    }

    fun gainToFraction(db: Float): Float =
        ((db - DigitalFilterEngine.MIN_GAIN_DB) / (DigitalFilterEngine.MAX_GAIN_DB - DigitalFilterEngine.MIN_GAIN_DB))
            .coerceIn(0f, 1f)

    fun fractionToGain(fraction: Float): Float = tidyGain(
        DigitalFilterEngine.MIN_GAIN_DB +
            fraction.coerceIn(0f, 1f) * (DigitalFilterEngine.MAX_GAIN_DB - DigitalFilterEngine.MIN_GAIN_DB)
    )

    fun tidyGain(db: Float): Float =
        (round(db * 10f) / 10f).coerceIn(DigitalFilterEngine.MIN_GAIN_DB, DigitalFilterEngine.MAX_GAIN_DB)

    private fun toFraction(value: Float, logMin: Double, logMax: Double): Float =
        ((ln(value.coerceAtLeast(1e-3f).toDouble()) - logMin) / (logMax - logMin)).toFloat().coerceIn(0f, 1f)
}

/** Pixel geometry of the curve card. The insets keep edge dots fully visible. */
internal data class PeqPlot(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun x(hz: Float): Float = left + PeqScale.frequencyToFraction(hz) * (right - left)

    fun frequency(x: Float): Float = PeqScale.fractionToFrequency((x - left) / (right - left).coerceAtLeast(1f))

    /** Not clamped, so steep filters run out of view instead of flattening. */
    fun y(db: Float): Float = top + (RANGE_DB - db) / (2f * RANGE_DB) * (bottom - top)

    fun db(y: Float): Float = RANGE_DB - (y - top) / (bottom - top).coerceAtLeast(1f) * 2f * RANGE_DB

    companion object {
        const val RANGE_DB = 18f
    }
}

internal val PeqBand.dotGain: Float get() = if (type.usesGain) gain else 0f

/**
 * Finds the band dot under a finger: the nearest enabled dot in reach. The selected band wins
 * when it is about as close, so overlapping dots stay reachable.
 */
internal fun hitTestBand(
    plot: PeqPlot,
    bands: List<PeqBand>,
    selectedIndex: Int,
    x: Float,
    y: Float,
    reachPx: Float,
    preferSelectedPx: Float,
): Int? {
    fun distance(band: PeqBand) = hypot(plot.x(band.frequency) - x, plot.y(band.dotGain) - y)
    val nearest = bands.filter { it.isEnabled }.minByOrNull(::distance) ?: return null
    val nearestDistance = distance(nearest)
    if (nearestDistance > reachPx) return null
    val selected = bands.getOrNull(selectedIndex)?.takeIf { it.isEnabled } ?: return nearest.index
    val selectedDistance = distance(selected)
    return if (selectedDistance <= reachPx && selectedDistance <= nearestDistance + preferSelectedPx) {
        selected.index
    } else {
        nearest.index
    }
}

internal enum class PeqAvailability { READY, SWITCHED_OFF, EQUALIZER_OFF, BIT_PERFECT }

internal fun peqAvailability(bitPerfect: Boolean, masterEnabled: Boolean, peqEnabled: Boolean) = when {
    bitPerfect -> PeqAvailability.BIT_PERFECT
    !masterEnabled -> PeqAvailability.EQUALIZER_OFF
    !peqEnabled -> PeqAvailability.SWITCHED_OFF
    else -> PeqAvailability.READY
}

internal fun peqStatusText(availability: PeqAvailability, bandsOn: Int): String = when (availability) {
    PeqAvailability.BIT_PERFECT -> "Bypassed by Bit-Perfect"
    PeqAvailability.EQUALIZER_OFF -> "Equalizer is off"
    PeqAvailability.SWITCHED_OFF -> "Off"
    PeqAvailability.READY -> when (bandsOn) {
        0 -> "Active, no bands on"
        1 -> "Active, 1 band on"
        else -> "Active, $bandsOn bands on"
    }
}

internal data class PeqLinearMessage(
    val text: String,
    val isWarning: Boolean = false,
    val offerPrecise: Boolean = false,
)

/** [accuracy] must already belong to the current settings; pass null while it is being worked out. */
internal fun peqLinearMessage(
    bands: List<PeqBand>,
    quality: LinearPhaseQuality,
    accuracy: LinearPhaseAccuracy?,
): PeqLinearMessage {
    if (bands.none { it.isEnabled }) return PeqLinearMessage("Turn on a band to hear a change.")
    if (accuracy == null) return PeqLinearMessage("Preparing…")
    val error = "%.1f".format(accuracy.maxErrorDb.coerceAtLeast(0.1))
    val band = worstBand(bands, accuracy.worstFrequencyHz)
    if (accuracy.maxErrorDb < LinearPhaseKernelManager.NOTICEABLE_ERROR_DB || band == null) {
        return PeqLinearMessage("Matches your curve within $error dB.")
    }
    val isBell = band.type == FilterType.Peak || band.type == FilterType.Notch || band.type == FilterType.BandPass
    val problem = if (isBell) "narrow" else "steep"
    return PeqLinearMessage(
        text = "Band ${band.index + 1} is too $problem for ${quality.label}. " +
            "The sound can be off by up to $error dB.",
        isWarning = true,
        offerPrecise = accuracy.preciseClearlyHelps,
    )
}

/** The enabled band closest to [frequencyHz] on a log scale. All pass bands never cause an error. */
internal fun worstBand(bands: List<PeqBand>, frequencyHz: Double): PeqBand? {
    if (frequencyHz <= 0.0) return null
    return bands
        .filter { it.isEnabled && it.type != FilterType.AllPass }
        .minByOrNull { abs(ln(it.frequency.toDouble()) - ln(frequencyHz)) }
}

internal fun formatFrequency(hz: Float): String = when {
    hz >= 1_000f -> "${"%.2f".format(hz / 1_000f)} kHz"
    hz >= 100f || hz == round(hz) -> "${hz.roundToInt()} Hz"
    else -> "${"%.1f".format(hz)} Hz"
}

internal fun formatGain(db: Float): String = when {
    abs(db) < 0.05f -> "0.0 dB"
    db > 0f -> "+${"%.1f".format(db)} dB"
    else -> "−${"%.1f".format(-db)} dB"
}
