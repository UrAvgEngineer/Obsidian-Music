package com.varun.obsidian.core.audio

import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Immutable specification for a single parametric EQ band.
 */
data class ParametricEqBand(
    val enabled: Boolean,
    val type: DigitalFilterEngine.FilterType,
    val frequencyHz: Float,
    val gainDb: Float,
    val q: Float,
)

/**
 * Immutable snapshot of parametric EQ settings published to [ParametricEqProcessor]
 * through a single `@Volatile` reference.
 */
@ConsistentCopyVisibility
data class ParametricEqSnapshot private constructor(
    val enabled: Boolean,
    val bands: List<ParametricEqBand>,
    val hasActiveBand: Boolean,
) {
    companion object {
        val BYPASS = ParametricEqSnapshot(
            enabled = false,
            bands = emptyList(),
            hasActiveBand = false,
        )

        fun of(enabled: Boolean, bands: List<ParametricEqBand>): ParametricEqSnapshot {
            val cappedCount = minOf(bands.size, DigitalFilterEngine.MAX_BANDS)
            val sanitized = ArrayList<ParametricEqBand>(cappedCount)
            var anyEnabled = false
            for (i in 0 until cappedCount) {
                val raw = bands[i]
                val clean = DigitalFilterEngine.sanitizeBand(
                    DigitalFilterEngine.FilterBand(
                        enabled = raw.enabled,
                        type = raw.type,
                        frequencyHz = raw.frequencyHz,
                        gainDb = raw.gainDb,
                        q = raw.q,
                    ),
                    index = i,
                )
                if (clean.enabled) anyEnabled = true
                sanitized.add(
                    ParametricEqBand(
                        enabled = clean.enabled,
                        type = clean.type,
                        frequencyHz = clean.frequencyHz,
                        gainDb = clean.gainDb,
                        q = clean.q,
                    )
                )
            }
            val active = enabled && anyEnabled
            return ParametricEqSnapshot(
                enabled = active,
                bands = java.util.Collections.unmodifiableList(sanitized),
                hasActiveBand = active,
            )
        }
    }
}

/**
 * High-precision parametric EQ processor running in [DspChain] on normalized Float32 PCM.
 *
 * - Up to 16 cascaded biquads using Direct Form II Transposed with double-precision
 *   coefficients and per-channel, per-band delay states.
 * - Single source of truth for biquad formulas and peak headroom evaluation in
 *   [DigitalFilterEngine].
 * - Receives immutable [ParametricEqSnapshot] updates through a single `@Volatile` reference
 *   with zero locks, allocations, logging, or I/O in [process].
 * - Crossfades smoothly between old and new filter banks (and automatic headroom attenuation)
 *   over ~20 ms using a raised-cosine curve, merging rapid updates and always finishing on
 *   the latest published settings.
 * - Leaves samples bit-for-bit unchanged when disabled and no fade is active.
 */
class ParametricEqProcessor : FloatAudioProcessor {

    private class FilterBank {
        var active: Boolean = false
        var bandCount: Int = 0
        val b0 = DoubleArray(MAX_BANDS)
        val b1 = DoubleArray(MAX_BANDS)
        val b2 = DoubleArray(MAX_BANDS)
        val a1 = DoubleArray(MAX_BANDS)
        val a2 = DoubleArray(MAX_BANDS)
        val centerFrequenciesHz = DoubleArray(MAX_BANDS)
        val bandIndices = IntArray(MAX_BANDS)
        val bandTypeOrdinals = IntArray(MAX_BANDS)
        var headroomDb: Double = 0.0
        var headroomGain: Double = 1.0
        var z1 = DoubleArray(0)
        var z2 = DoubleArray(0)

        fun ensureStateCapacity(channelCount: Int) {
            val required = channelCount * MAX_BANDS
            if (z1.size != required) {
                z1 = DoubleArray(required)
                z2 = DoubleArray(required)
            } else {
                clearState()
            }
        }

        fun clearState() {
            z1.fill(0.0)
            z2.fill(0.0)
        }

        fun reset() {
            active = false
            bandCount = 0
            headroomDb = 0.0
            headroomGain = 1.0
            b0.fill(0.0)
            b1.fill(0.0)
            b2.fill(0.0)
            a1.fill(0.0)
            a2.fill(0.0)
            centerFrequenciesHz.fill(0.0)
            bandIndices.fill(-1)
            bandTypeOrdinals.fill(-1)
            z1 = DoubleArray(0)
            z2 = DoubleArray(0)
        }

        fun matches(other: FilterBank): Boolean {
            if (active != other.active) return false
            if (!active) return true
            if (bandCount != other.bandCount) return false
            if (headroomGain != other.headroomGain) return false
            for (i in 0 until bandCount) {
                if (b0[i] != other.b0[i] ||
                    b1[i] != other.b1[i] ||
                    b2[i] != other.b2[i] ||
                    a1[i] != other.a1[i] ||
                    a2[i] != other.a2[i]
                ) {
                    return false
                }
            }
            return true
        }
    }

    @Volatile
    private var publishedSettings: ParametricEqSnapshot = ParametricEqSnapshot.BYPASS

    @Volatile
    private var snapRequested: Boolean = false

    @Volatile
    private var activeBankActive: Boolean = false

    @Volatile
    private var fadingState: Boolean = false

    private var appliedSettings: ParametricEqSnapshot? = null
    private var deferredSettings: ParametricEqSnapshot? = null

    private var bankA = FilterBank()
    private var bankB = FilterBank()
    private var activeBank: FilterBank = bankA
    private var targetBank: FilterBank = bankB

    private var sampleRate: Int = 0
    private var channelCount: Int = 0
    private var fadeFrames: Int = 1
    private var fadePos: Int = 0
    private var fading: Boolean = false

    // Preallocated per-channel block scratch buffers (zero allocation in process()).
    private var activeScratch = DoubleArray(CHUNK_FRAMES)
    private var targetScratch = DoubleArray(CHUNK_FRAMES)
    private var fadeWeights = DoubleArray(CHUNK_FRAMES)

    /** True while PEQ is enabled with an active band, currently active, or finishing a fade. */
    val isActiveOrFading: Boolean
        get() = publishedSettings.hasActiveBand || activeBankActive || fadingState

    /** Automatic headroom attenuation currently applied to the active filter bank (<= 0 dB). */
    val activeHeadroomDb: Double
        get() = if (activeBank.active) -activeBank.headroomDb else 0.0

    /** Publishes new settings to be crossfaded in smoothly on the audio thread. */
    fun updateSettings(snapshot: ParametricEqSnapshot) {
        publishedSettings = snapshot
    }

    /** Publishes new settings and applies them immediately with no fade (e.g. sink creation). */
    fun snapSettings(snapshot: ParametricEqSnapshot) {
        publishedSettings = snapshot
        snapRequested = true
    }

    override fun configure(sampleRate: Int, channelCount: Int) {
        if (sampleRate <= 0 || channelCount < 1) {
            reset()
            return
        }
        if (this.sampleRate == sampleRate && this.channelCount == channelCount) {
            return
        }
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        this.fadeFrames = ((sampleRate.toDouble() * CROSSFADE_MS) / 1000.0)
            .roundToInt()
            .coerceAtLeast(1)

        bankA.ensureStateCapacity(channelCount)
        bankB.ensureStateCapacity(channelCount)
        activeBank = bankA
        targetBank = bankB

        fading = false
        fadingState = false
        fadePos = 0
        deferredSettings = null
        snapRequested = false

        val snapshot = publishedSettings
        loadBank(activeBank, snapshot, sampleRate.toDouble())
        activeBank.clearState()
        targetBank.active = false
        targetBank.bandCount = 0
        targetBank.headroomDb = 0.0
        targetBank.headroomGain = 1.0
        appliedSettings = snapshot
        activeBankActive = activeBank.active
    }

    override fun process(block: AudioBlock) {
        val frameCount = block.frameCount
        val channels = channelCount
        val sr = sampleRate
        if (frameCount == 0 || sr <= 0 || channels < 1 || block.channelCount != channels) return

        val incoming = publishedSettings
        if (snapRequested) {
            snapRequested = false
            deferredSettings = null
            fading = false
            fadingState = false
            fadePos = 0
            loadBank(activeBank, incoming, sr.toDouble())
            activeBank.clearState()
            appliedSettings = incoming
            activeBankActive = activeBank.active
        } else if (incoming !== appliedSettings) {
            if (!fading) {
                startFadeIfChanged(incoming, sr.toDouble())
            } else {
                deferredSettings = incoming
            }
        }

        if (!fading && !activeBank.active) {
            return
        }

        val samples = block.samples
        var frameOffset = 0

        while (frameOffset < frameCount) {
            val remaining = frameCount - frameOffset
            if (fading) {
                val totalFadeFrames = fadeFrames
                val chunkLen = minOf(remaining, CHUNK_FRAMES, totalFadeFrames - fadePos)
                val wBuf = fadeWeights
                for (i in 0 until chunkLen) {
                    val progress = (fadePos + i + 1).toDouble() / totalFadeFrames.toDouble()
                    wBuf[i] = if (progress >= 1.0) 1.0 else 0.5 * (1.0 - cos(PI * progress))
                }

                val oldBank = activeBank
                val newBank = targetBank
                val oldActive = oldBank.active
                val newActive = newBank.active
                val oldHeadroom = oldBank.headroomGain
                val newHeadroom = newBank.headroomGain
                val oldScratch = activeScratch
                val newScratch = targetScratch

                for (ch in 0 until channels) {
                    var idx = frameOffset * channels + ch
                    for (i in 0 until chunkLen) {
                        val x = sanitizeInput(samples[idx])
                        oldScratch[i] = x
                        newScratch[i] = x
                        idx += channels
                    }

                    val oldOk = if (oldActive) processBankChunk(oldBank, ch, oldScratch, chunkLen) else true
                    val newOk = if (newActive) processBankChunk(newBank, ch, newScratch, chunkLen) else true

                    idx = frameOffset * channels + ch
                    for (i in 0 until chunkLen) {
                        val oldY = if (!oldOk) 0.0 else if (oldActive) oldScratch[i] * oldHeadroom else oldScratch[i]
                        val newY = if (!newOk) 0.0 else if (newActive) newScratch[i] * newHeadroom else newScratch[i]
                        samples[idx] = sanitizeOutput(oldY + (newY - oldY) * wBuf[i])
                        idx += channels
                    }
                }

                frameOffset += chunkLen
                fadePos += chunkLen
                if (fadePos >= totalFadeFrames) {
                    val prevActive = activeBank
                    activeBank = targetBank
                    targetBank = prevActive
                    activeBankActive = activeBank.active
                    fading = false
                    fadingState = false
                    fadePos = 0

                    val pending = deferredSettings ?: publishedSettings
                    deferredSettings = null
                    if (pending !== appliedSettings) {
                        startFadeIfChanged(pending, sr.toDouble())
                    }
                }
            } else {
                val currentBank = activeBank
                if (!currentBank.active) return

                val chunkLen = minOf(remaining, CHUNK_FRAMES)
                val headroom = currentBank.headroomGain
                val scratch = activeScratch

                for (ch in 0 until channels) {
                    var idx = frameOffset * channels + ch
                    for (i in 0 until chunkLen) {
                        scratch[i] = sanitizeInput(samples[idx])
                        idx += channels
                    }

                    val ok = processBankChunk(currentBank, ch, scratch, chunkLen)

                    idx = frameOffset * channels + ch
                    if (ok) {
                        for (i in 0 until chunkLen) {
                            samples[idx] = sanitizeOutput(scratch[i] * headroom)
                            idx += channels
                        }
                    } else {
                        for (i in 0 until chunkLen) {
                            samples[idx] = 0f
                            idx += channels
                        }
                    }
                }
                frameOffset += chunkLen
            }
        }
    }

    /**
     * Runs every active band in [bank] over [buf][0 until len] one band at a time using
     * local variables for coefficients and delay state. Checks finiteness and flushes
     * denormals once per band per block (never per sample).
     */
    private fun processBankChunk(
        bank: FilterBank,
        channel: Int,
        buf: DoubleArray,
        len: Int,
    ): Boolean {
        val chBase = channel * MAX_BANDS
        val bandCount = bank.bandCount
        val b0Arr = bank.b0
        val b1Arr = bank.b1
        val b2Arr = bank.b2
        val a1Arr = bank.a1
        val a2Arr = bank.a2
        val z1Arr = bank.z1
        val z2Arr = bank.z2

        for (b in 0 until bandCount) {
            val b0 = b0Arr[b]
            val b1 = b1Arr[b]
            val b2 = b2Arr[b]
            val a1 = a1Arr[b]
            val a2 = a2Arr[b]
            val st = chBase + b
            var lz1 = z1Arr[st]
            var lz2 = z2Arr[st]

            for (i in 0 until len) {
                val s = buf[i]
                val y = b0 * s + lz1
                lz1 = b1 * s - a1 * y + lz2
                lz2 = b2 * s - a2 * y
                buf[i] = y
            }

            if (!lz1.isFinite() || !lz2.isFinite()) {
                for (k in 0 until bandCount) {
                    z1Arr[chBase + k] = 0.0
                    z2Arr[chBase + k] = 0.0
                }
                return false
            }
            if (abs(lz1) < DENORMAL_THRESHOLD) lz1 = 0.0
            if (abs(lz2) < DENORMAL_THRESHOLD) lz2 = 0.0
            z1Arr[st] = lz1
            z2Arr[st] = lz2
        }
        return true
    }

    override fun flush() {
        bankA.clearState()
        bankB.clearState()
        fading = false
        fadingState = false
        fadePos = 0
        deferredSettings = null
        snapRequested = false
        if (sampleRate > 0 && channelCount > 0) {
            val snapshot = publishedSettings
            loadBank(activeBank, snapshot, sampleRate.toDouble())
            appliedSettings = snapshot
            activeBankActive = activeBank.active
        } else {
            activeBank.active = false
            activeBankActive = false
        }
    }

    override fun reset() {
        bankA.reset()
        bankB.reset()
        activeBank = bankA
        targetBank = bankB
        sampleRate = 0
        channelCount = 0
        fadeFrames = 1
        fadePos = 0
        fading = false
        fadingState = false
        activeBankActive = false
        appliedSettings = null
        deferredSettings = null
        snapRequested = false
    }

    private fun startFadeIfChanged(snapshot: ParametricEqSnapshot, sampleRateHz: Double) {
        loadBank(targetBank, snapshot, sampleRateHz)
        if (activeBank.matches(targetBank)) {
            appliedSettings = snapshot
            return
        }
        if (activeBank.active && targetBank.active) {
            copyMatchingState(from = activeBank, to = targetBank)
        } else {
            targetBank.clearState()
        }
        fadePos = 0
        fading = true
        fadingState = true
        appliedSettings = snapshot
    }

    private fun copyMatchingState(from: FilterBank, to: FilterBank) {
        to.clearState()
        val channels = channelCount
        val fromCount = from.bandCount
        val toCount = to.bandCount
        for (tb in 0 until toCount) {
            val origIndex = to.bandIndices[tb]
            val typeOrd = to.bandTypeOrdinals[tb]
            var matchSlot = -1
            for (ab in 0 until fromCount) {
                if (from.bandIndices[ab] == origIndex && from.bandTypeOrdinals[ab] == typeOrd) {
                    matchSlot = ab
                    break
                }
            }
            if (matchSlot < 0) continue
            for (ch in 0 until channels) {
                val chBase = ch * MAX_BANDS
                to.z1[chBase + tb] = from.z1[chBase + matchSlot]
                to.z2[chBase + tb] = from.z2[chBase + matchSlot]
            }
        }
    }

    private fun loadBank(bank: FilterBank, snapshot: ParametricEqSnapshot, sampleRateHz: Double) {
        if (!snapshot.enabled || !snapshot.hasActiveBand) {
            bank.active = false
            bank.bandCount = 0
            bank.headroomDb = 0.0
            bank.headroomGain = 1.0
            return
        }
        val bands = snapshot.bands
        val max = minOf(bands.size, MAX_BANDS)
        var count = 0
        val sr = DigitalFilterEngine.sanitizeSampleRate(sampleRateHz)
        val nyquistClamp = sr * 0.475

        for (i in 0 until max) {
            val band = bands[i]
            if (!band.enabled) continue
            DigitalFilterEngine.computeCoefficientsInto(
                type = band.type,
                rawFrequencyHz = band.frequencyHz,
                rawGainDb = band.gainDb,
                rawQ = band.q,
                rawSampleRateHz = sr,
                outB0 = bank.b0,
                outB1 = bank.b1,
                outB2 = bank.b2,
                outA1 = bank.a1,
                outA2 = bank.a2,
                index = count,
            )
            val safeFreq = (band.frequencyHz.takeIf(Float::isFinite)?.toDouble() ?: 1_000.0)
                .coerceIn(
                    DigitalFilterEngine.MIN_FREQUENCY_HZ.toDouble(),
                    DigitalFilterEngine.MAX_FREQUENCY_HZ.toDouble(),
                )
                .coerceAtMost(nyquistClamp)
            bank.centerFrequenciesHz[count] = safeFreq
            bank.bandIndices[count] = i
            bank.bandTypeOrdinals[count] = band.type.ordinal
            count++
        }

        if (count == 0) {
            bank.active = false
            bank.bandCount = 0
            bank.headroomDb = 0.0
            bank.headroomGain = 1.0
            return
        }

        bank.bandCount = count
        val peakDb = DigitalFilterEngine.computePeakPositiveGainDb(
            b0 = bank.b0,
            b1 = bank.b1,
            b2 = bank.b2,
            a1 = bank.a1,
            a2 = bank.a2,
            centerFrequenciesHz = bank.centerFrequenciesHz,
            bandCount = count,
            sampleRateHz = sr,
            gridPoints = HEADROOM_GRID_POINTS,
        )
        bank.headroomDb = if (peakDb.isFinite() && peakDb > 0.0) peakDb else 0.0
        val gain = if (bank.headroomDb > 0.0) 10.0.pow(-bank.headroomDb / 20.0) else 1.0
        bank.headroomGain = if (gain.isFinite() && gain > 0.0 && gain <= 1.0) gain else 1.0
        bank.active = true
    }

    private fun sanitizeInput(sample: Float): Double {
        val d = sample.toDouble()
        return if (d.isFinite()) d else 0.0
    }

    private fun sanitizeOutput(sample: Double): Float {
        if (!sample.isFinite()) return 0f
        if (abs(sample) < DENORMAL_THRESHOLD) return 0f
        val f = sample.toFloat()
        return if (f.isFinite()) f else 0f
    }

    companion object {
        const val MAX_BANDS = DigitalFilterEngine.MAX_BANDS
        const val CROSSFADE_MS = 20.0
        const val HEADROOM_GRID_POINTS = 512
        private const val CHUNK_FRAMES = 512
        private const val DENORMAL_THRESHOLD = 1e-24
    }
}
