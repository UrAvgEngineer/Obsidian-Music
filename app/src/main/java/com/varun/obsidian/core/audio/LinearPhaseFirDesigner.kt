package com.varun.obsidian.core.audio

import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

/**
 * Standard iterative Cooley-Tukey radix-2 complex FFT in double precision.
 * Precomputes bit-reversal indices and twiddle factors so transforms allocate nothing.
 */
internal class Radix2Fft(val size: Int) {
    init {
        require(size >= 2 && (size and (size - 1)) == 0) {
            "FFT size must be a power of two >= 2, got $size"
        }
    }

    private val half = size ushr 1
    private val bitRev = IntArray(size)
    internal val cosTable = DoubleArray(half)
    internal val sinTable = DoubleArray(half)

    init {
        val bits = Integer.numberOfTrailingZeros(size)
        for (i in 0 until size) {
            bitRev[i] = Integer.reverse(i) ushr (32 - bits)
        }
        val angleStep = -2.0 * PI / size
        for (k in 0 until half) {
            val angle = angleStep * k
            cosTable[k] = cos(angle)
            sinTable[k] = sin(angle)
        }
    }

    fun forward(real: DoubleArray, imag: DoubleArray) {
        transform(real, imag, inverse = false)
    }

    fun inverse(real: DoubleArray, imag: DoubleArray) {
        transform(real, imag, inverse = true)
    }

    private fun transform(real: DoubleArray, imag: DoubleArray, inverse: Boolean) {
        val n = size
        for (i in 0 until n) {
            val j = bitRev[i]
            if (j > i) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }

        val sinSign = if (inverse) -1.0 else 1.0
        var len = 2
        while (len <= n) {
            val halfLen = len ushr 1
            val tableStep = n / len
            var start = 0
            while (start < n) {
                var tableIdx = 0
                for (k in 0 until halfLen) {
                    val i1 = start + k
                    val i2 = i1 + halfLen
                    val wr = cosTable[tableIdx]
                    val wi = sinTable[tableIdx] * sinSign
                    val r2 = real[i2]
                    val im2 = imag[i2]
                    val tr = wr * r2 - wi * im2
                    val ti = wr * im2 + wi * r2
                    real[i2] = real[i1] - tr
                    imag[i2] = imag[i1] - ti
                    real[i1] += tr
                    imag[i1] += ti
                    tableIdx += tableStep
                }
                start += len
            }
            len = len shl 1
        }

        if (inverse) {
            val invN = 1.0 / n
            for (i in 0 until n) {
                real[i] *= invN
                imag[i] *= invN
            }
        }
    }
}

/**
 * Filter-length presets for linear-phase FIR EQ.
 * Base tap counts apply at 44.1 / 48 kHz and scale with sample rate to keep
 * the impulse time span approximately equal (x2 at 88.2 / 96 kHz, x4 at 176.4 / 192 kHz).
 */
enum class LinearPhaseQuality(val baseTaps: Int) {
    EFFICIENT(4_095),
    BALANCED(8_191),
    PRECISE(16_383),
}

/**
 * Immutable linear-phase FIR kernel produced by [LinearPhaseFirDesigner].
 *
 * Precomputes packed half-spectrum partition FFTs off the audio thread so
 * [PartitionedConvolver] can swap kernels with zero allocations in `process()`.
 *
 * Note: [DigitalFilterEngine.FilterType.AllPass] bands have flat magnitude response,
 * so they have no effect in linear-phase mode.
 */
class LinearPhaseKernel internal constructor(
    val sampleRateHz: Int,
    val quality: LinearPhaseQuality,
    internal val tapsInternal: DoubleArray,
    val headroomAttenuationDb: Double,
    val headroomGain: Double,
    val achievedMaxErrorDb: Double,
    val isIdentity: Boolean,
    val partitionSize: Int,
    val partitionCount: Int,
    internal val partitionRe: DoubleArray,
    internal val partitionIm: DoubleArray,
) {
    val length: Int get() = tapsInternal.size
    val centerIndex: Int get() = (tapsInternal.size - 1) / 2
    val halfBins: Int get() = partitionSize + 1

    /** Returns a defensive copy of the symmetric FIR taps (scaled by [headroomGain]). */
    fun copyTaps(): DoubleArray = tapsInternal.copyOf()

    /** Memory occupied by the precomputed partition spectra (bytes). */
    val spectrumBytes: Long
        get() = (partitionRe.size.toLong() + partitionIm.size.toLong()) * 8L
}

/**
 * Designs symmetric linear-phase FIR kernels matching [DigitalFilterEngine]'s exact
 * combined magnitude response.
 *
 * Runs on a background thread only — never call [design] or [identity] from the audio thread.
 *
 * Note: [DigitalFilterEngine.FilterType.AllPass] bands have flat magnitude response,
 * so they do nothing in linear-phase mode.
 */
object LinearPhaseFirDesigner {

    /** [frequencyHz] is 0 when there is no error to locate. */
    data class AchievedError(val maxErrorDb: Double, val frequencyHz: Double) {
        companion object {
            val NONE = AchievedError(0.0, 0.0)
        }
    }

    private const val MIN_FFT_MULTIPLIER = 8
    private const val ERROR_GRID_POINTS = 512
    private const val ERROR_FLOOR_DB = -60.0
    private const val MIN_ERROR_FREQ_HZ = 20.0
    private const val MAX_ERROR_FREQ_HZ = 20_000.0
    private const val BASE_PARTITION_SIZE = 1_024
    private const val MAX_PARTITION_FFT_SIZE = 8_192
    private const val MAX_LARGE_DESIGN_FFTS = 2

    // Keep small partition FFTs (<= 8192) resident; bound large design FFTs (> 8192) to at most 2.
    private val smallFftCache = java.util.concurrent.ConcurrentHashMap<Int, Radix2Fft>()
    private val largeFftLock = Any()
    private val largeFftCache = object : LinkedHashMap<Int, Radix2Fft>(MAX_LARGE_DESIGN_FFTS + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Radix2Fft>?): Boolean =
            size > MAX_LARGE_DESIGN_FFTS
    }

    internal fun getFft(size: Int): Radix2Fft {
        if (size <= MAX_PARTITION_FFT_SIZE) {
            return smallFftCache.computeIfAbsent(size) { Radix2Fft(it) }
        }
        synchronized(largeFftLock) {
            largeFftCache[size]?.let { return it }
            val created = Radix2Fft(size)
            largeFftCache[size] = created
            return created
        }
    }

    /** Returns a cached FFT table without creating one on the calling thread. */
    internal fun getCachedFftOrNull(size: Int): Radix2Fft? =
        if (size <= MAX_PARTITION_FFT_SIZE) {
            smallFftCache[size]
        } else {
            synchronized(largeFftLock) { largeFftCache[size] }
        }

    /** Releases large design FFT twiddle tables while retaining small partition FFTs. */
    fun releaseLargeFftCache() {
        synchronized(largeFftLock) {
            largeFftCache.clear()
        }
    }

    internal fun smallFftCacheSize(): Int = smallFftCache.size

    internal fun largeFftCacheSize(): Int = synchronized(largeFftLock) { largeFftCache.size }

    /** Sample-rate multiplier keeping FIR time span roughly constant across 44.1-192 kHz. */
    fun sampleRateMultiplier(sampleRateHz: Int): Int = when {
        sampleRateHz <= 56_000 -> 1
        sampleRateHz <= 112_000 -> 2
        else -> 4
    }

    /** Odd symmetric kernel length for [sampleRateHz] and [quality]. */
    fun kernelLengthFor(sampleRateHz: Int, quality: LinearPhaseQuality): Int {
        require(sampleRateHz > 0) { "sampleRateHz must be positive: $sampleRateHz" }
        val mult = sampleRateMultiplier(sampleRateHz)
        return (quality.baseTaps + 1) * mult - 1
    }

    /** Uniform overlap-save partition size for [sampleRateHz]. */
    fun partitionSizeFor(sampleRateHz: Int): Int {
        require(sampleRateHz > 0) { "sampleRateHz must be positive: $sampleRateHz" }
        return BASE_PARTITION_SIZE * sampleRateMultiplier(sampleRateHz)
    }

    /**
     * Pure-delay identity kernel (unit impulse at centerIndex) with the exact same
     * length, partition layout, and latency as an active EQ kernel.
     */
    fun identity(sampleRateHz: Int, quality: LinearPhaseQuality): LinearPhaseKernel {
        val length = kernelLengthFor(sampleRateHz, quality)
        val taps = DoubleArray(length)
        taps[(length - 1) / 2] = 1.0
        val partitionSize = partitionSizeFor(sampleRateHz)
        val (pCount, re, im) = buildPartitionSpectra(taps, partitionSize)
        return LinearPhaseKernel(
            sampleRateHz = sampleRateHz,
            quality = quality,
            tapsInternal = taps,
            headroomAttenuationDb = 0.0,
            headroomGain = 1.0,
            achievedMaxErrorDb = 0.0,
            isIdentity = true,
            partitionSize = partitionSize,
            partitionCount = pCount,
            partitionRe = re,
            partitionIm = im,
        )
    }

    /**
     * Designs a linear-phase FIR kernel for [snapshot] at [sampleRateHz] and [quality].
     * Uses plain truncation (no full-length Kaiser/Hann window) to preserve low-frequency
     * and high-Q accuracy. All-pass bands have flat magnitude so they are effectively ignored.
     *
     * Must only be called on a background thread.
     */
    fun design(
        snapshot: ParametricEqSnapshot,
        sampleRateHz: Int,
        quality: LinearPhaseQuality,
        computeAchievedError: Boolean = true,
    ): LinearPhaseKernel {
        val length = kernelLengthFor(sampleRateHz, quality)
        val partitionSize = partitionSizeFor(sampleRateHz)
        if (!snapshot.enabled || !snapshot.hasActiveBand) {
            return identity(sampleRateHz, quality)
        }

        val sr = DigitalFilterEngine.sanitizeSampleRate(sampleRateHz.toDouble())
        val nyquistClamp = sr * 0.475

        val b0 = DoubleArray(DigitalFilterEngine.MAX_BANDS)
        val b1 = DoubleArray(DigitalFilterEngine.MAX_BANDS)
        val b2 = DoubleArray(DigitalFilterEngine.MAX_BANDS)
        val a1 = DoubleArray(DigitalFilterEngine.MAX_BANDS)
        val a2 = DoubleArray(DigitalFilterEngine.MAX_BANDS)
        val centerFreqs = DoubleArray(DigitalFilterEngine.MAX_BANDS)
        var activeCount = 0
        var hasMagnitudeEffect = false

        val maxBands = minOf(snapshot.bands.size, DigitalFilterEngine.MAX_BANDS)
        for (i in 0 until maxBands) {
            val band = snapshot.bands[i]
            if (!band.enabled) continue
            if (band.type != DigitalFilterEngine.FilterType.AllPass) {
                hasMagnitudeEffect = true
            }
            DigitalFilterEngine.computeCoefficientsInto(
                type = band.type,
                rawFrequencyHz = band.frequencyHz,
                rawGainDb = band.gainDb,
                rawQ = band.q,
                rawSampleRateHz = sr,
                outB0 = b0,
                outB1 = b1,
                outB2 = b2,
                outA1 = a1,
                outA2 = a2,
                index = activeCount,
            )
            centerFreqs[activeCount] = (band.frequencyHz.takeIf(Float::isFinite)?.toDouble() ?: 1_000.0)
                .coerceIn(
                    DigitalFilterEngine.MIN_FREQUENCY_HZ.toDouble(),
                    DigitalFilterEngine.MAX_FREQUENCY_HZ.toDouble(),
                )
                .coerceAtMost(nyquistClamp)
            activeCount++
        }

        if (activeCount == 0 || !hasMagnitudeEffect) {
            return identity(sampleRateHz, quality)
        }

        // FFT grid at least 8x the filter length.
        val fftSize = nextPowerOfTwo(length * MIN_FFT_MULTIPLIER)
        val halfFft = fftSize ushr 1
        val fft = getFft(fftSize)
        val cosTable = fft.cosTable
        val sinTable = fft.sinTable
        val real = DoubleArray(fftSize)
        val imag = DoubleArray(fftSize)
        val minW = 2.0 * PI * 1.0 / sr
        val maxW = 2.0 * PI * 0.499
        val minCw = cos(minW); val minSw = sin(minW)
        val minC2w = 2.0 * minCw * minCw - 1.0; val minS2w = 2.0 * minSw * minCw
        val maxCw = cos(maxW); val maxSw = sin(maxW)
        val maxC2w = 2.0 * maxCw * maxCw - 1.0; val maxS2w = 2.0 * maxSw * maxCw

        for (k in 0..halfFft) {
            val freqHz = (k.toDouble() * sr) / fftSize
            val cW: Double
            val sW: Double
            val c2W: Double
            val s2W: Double
            when {
                freqHz <= 1.0 -> {
                    cW = minCw; sW = minSw; c2W = minC2w; s2W = minS2w
                }
                freqHz >= sr * 0.499 -> {
                    cW = maxCw; sW = maxSw; c2W = maxC2w; s2W = maxS2w
                }
                k == halfFft -> {
                    cW = -1.0; sW = 0.0; c2W = 1.0; s2W = 0.0
                }
                else -> {
                    cW = cosTable[k]
                    sW = -sinTable[k]
                    c2W = 2.0 * cW * cW - 1.0
                    s2W = 2.0 * sW * cW
                }
            }
            val totalHPow2 = DigitalFilterEngine.evaluateCombinedMagnitudeSquared(
                b0, b1, b2, a1, a2, activeCount, cW, sW, c2W, s2W,
            )
            val mag = if (totalHPow2 <= 1e-12) 0.0 else kotlin.math.sqrt(totalHPow2)
            real[k] = mag
            imag[k] = 0.0
            if (k in 1 until halfFft) {
                real[fftSize - k] = mag
                imag[fftSize - k] = 0.0
            }
        }

        // Zero-phase inverse FFT.
        fft.inverse(real, imag)

        // Center and plain-truncate to odd length, enforcing exact bit-for-bit symmetry.
        val center = (length - 1) / 2
        val rawTaps = DoubleArray(length)
        rawTaps[center] = real[0]
        for (d in 1..center) {
            val sym = 0.5 * (real[d] + real[fftSize - d])
            rawTaps[center - d] = sym
            rawTaps[center + d] = sym
        }

        // Compute target curve peak (same rule as ParametricEqProcessor, never boost).
        val targetPeakDb = DigitalFilterEngine.computePeakPositiveGainDb(
            b0 = b0,
            b1 = b1,
            b2 = b2,
            a1 = a1,
            a2 = a2,
            centerFrequenciesHz = centerFreqs,
            bandCount = activeCount,
            sampleRateHz = sr,
        )

        // Measure finished kernel's actual peak across the full >=8x FFT grid.
        real.fill(0.0)
        imag.fill(0.0)
        System.arraycopy(rawTaps, 0, real, 0, length)
        fft.forward(real, imag)
        var kernelPeakDb = 0.0
        for (k in 0..halfFft) {
            val mag = hypot(real[k], imag[k])
            if (mag > 1.0) {
                val db = 20.0 * log10(mag)
                if (db.isFinite() && db > kernelPeakDb) kernelPeakDb = db
            }
        }

        var achievedMaxErrorDb = 0.0
        if (computeAchievedError) {
            val errLo = MIN_ERROR_FREQ_HZ.coerceAtMost(sr * 0.499)
            val errHi = MAX_ERROR_FREQ_HZ.coerceAtMost(sr * 0.499)
            val logLo = ln(errLo)
            val logHi = ln(errHi)

            fun evaluateErrorAt(freqHz: Double) {
                val safeF = freqHz.coerceIn(1.0, sr * 0.499)
                val w = 2.0 * PI * safeF / sr
                val cW = cos(w)
                val sW = sin(w)
                val c2W = 2.0 * cW * cW - 1.0
                val s2W = 2.0 * sW * cW
                val targetDb = 10.0 * log10(
                    DigitalFilterEngine.evaluateCombinedMagnitudeSquared(
                        b0, b1, b2, a1, a2, activeCount, cW, sW, c2W, s2W,
                    )
                )
                val kernelMag = evaluateSymmetricFirMagnitude(rawTaps, freqHz, sr)
                val kernelDb = 20.0 * log10(kernelMag.coerceAtLeast(1e-12))
                if (kernelDb > kernelPeakDb) kernelPeakDb = kernelDb
                if (!targetDb.isFinite() || targetDb < ERROR_FLOOR_DB) return
                val err = abs(kernelDb - targetDb)
                if (err.isFinite() && err > achievedMaxErrorDb) {
                    achievedMaxErrorDb = err
                }
            }

            for (s in 0 until ERROR_GRID_POINTS) {
                val t = s.toDouble() / (ERROR_GRID_POINTS - 1)
                val f = exp(logLo + (logHi - logLo) * t)
                evaluateErrorAt(f)
            }
            for (i in 0 until activeCount) {
                val fc = centerFreqs[i]
                if (fc in errLo..errHi) {
                    evaluateErrorAt(fc)
                }
            }
        } else {
            // Still check exact band center peaks for headroom even while dragging.
            for (i in 0 until activeCount) {
                val kernelMag = evaluateSymmetricFirMagnitude(rawTaps, centerFreqs[i], sr)
                val kernelDb = 20.0 * log10(kernelMag.coerceAtLeast(1e-12))
                if (kernelDb > kernelPeakDb) kernelPeakDb = kernelDb
            }
        }

        val headroomAttenuationDb = maxOf(0.0, targetPeakDb, kernelPeakDb)
        val headroomGain = if (headroomAttenuationDb > 0.0) {
            10.0.pow(-headroomAttenuationDb / 20.0).coerceIn(0.0, 1.0)
        } else {
            1.0
        }

        val scaledTaps = if (headroomGain < 1.0) {
            DoubleArray(length) { i -> rawTaps[i] * headroomGain }
        } else {
            rawTaps
        }
        // Re-enforce exact symmetry bit-for-bit after scaling.
        for (d in 1..center) {
            val sym = scaledTaps[center - d]
            scaledTaps[center + d] = sym
        }

        val (pCount, partRe, partIm) = buildPartitionSpectra(scaledTaps, partitionSize)
        return LinearPhaseKernel(
            sampleRateHz = sampleRateHz,
            quality = quality,
            tapsInternal = scaledTaps,
            headroomAttenuationDb = headroomAttenuationDb,
            headroomGain = headroomGain,
            achievedMaxErrorDb = achievedMaxErrorDb,
            isIdentity = false,
            partitionSize = partitionSize,
            partitionCount = pCount,
            partitionRe = partRe,
            partitionIm = partIm,
        )
    }

    /**
     * Computes `achievedMaxErrorDb` for an already-built [kernel] against [snapshot]
     * without redesigning the FIR kernel or rebuilding partition spectra.
     */
    fun computeAchievedMaxErrorDb(
        snapshot: ParametricEqSnapshot,
        kernel: LinearPhaseKernel,
    ): Double = computeAchievedError(snapshot, kernel).maxErrorDb

    /** Largest error of [kernel] against [snapshot], and the frequency where it happens. */
    fun computeAchievedError(
        snapshot: ParametricEqSnapshot,
        kernel: LinearPhaseKernel,
    ): AchievedError {
        if (!snapshot.enabled || !snapshot.hasActiveBand || kernel.isIdentity) return AchievedError.NONE
        val sr = DigitalFilterEngine.sanitizeSampleRate(kernel.sampleRateHz.toDouble())
        val nyquistClamp = sr * 0.475
        val b0 = DoubleArray(DigitalFilterEngine.MAX_BANDS)
        val b1 = DoubleArray(DigitalFilterEngine.MAX_BANDS)
        val b2 = DoubleArray(DigitalFilterEngine.MAX_BANDS)
        val a1 = DoubleArray(DigitalFilterEngine.MAX_BANDS)
        val a2 = DoubleArray(DigitalFilterEngine.MAX_BANDS)
        val centerFreqs = DoubleArray(DigitalFilterEngine.MAX_BANDS)
        var activeCount = 0
        var hasMagnitudeEffect = false
        val maxBands = minOf(snapshot.bands.size, DigitalFilterEngine.MAX_BANDS)
        for (i in 0 until maxBands) {
            val band = snapshot.bands[i]
            if (!band.enabled) continue
            if (band.type != DigitalFilterEngine.FilterType.AllPass) hasMagnitudeEffect = true
            DigitalFilterEngine.computeCoefficientsInto(
                type = band.type,
                rawFrequencyHz = band.frequencyHz,
                rawGainDb = band.gainDb,
                rawQ = band.q,
                rawSampleRateHz = sr,
                outB0 = b0,
                outB1 = b1,
                outB2 = b2,
                outA1 = a1,
                outA2 = a2,
                index = activeCount,
            )
            centerFreqs[activeCount] = (band.frequencyHz.takeIf(Float::isFinite)?.toDouble() ?: 1_000.0)
                .coerceIn(
                    DigitalFilterEngine.MIN_FREQUENCY_HZ.toDouble(),
                    DigitalFilterEngine.MAX_FREQUENCY_HZ.toDouble(),
                )
                .coerceAtMost(nyquistClamp)
            activeCount++
        }
        if (activeCount == 0 || !hasMagnitudeEffect) return AchievedError.NONE

        val invHeadroom = if (kernel.headroomGain > 0.0) 1.0 / kernel.headroomGain else 1.0
        val taps = kernel.tapsInternal
        val errLo = MIN_ERROR_FREQ_HZ.coerceAtMost(sr * 0.499)
        val errHi = MAX_ERROR_FREQ_HZ.coerceAtMost(sr * 0.499)
        val logLo = ln(errLo)
        val logHi = ln(errHi)
        var maxErr = 0.0
        var maxErrFrequencyHz = 0.0

        fun evaluateAt(freqHz: Double) {
            val safeF = freqHz.coerceIn(1.0, sr * 0.499)
            val w = 2.0 * PI * safeF / sr
            val cW = cos(w)
            val sW = sin(w)
            val c2W = 2.0 * cW * cW - 1.0
            val s2W = 2.0 * sW * cW
            val targetDb = 10.0 * log10(
                DigitalFilterEngine.evaluateCombinedMagnitudeSquared(
                    b0, b1, b2, a1, a2, activeCount, cW, sW, c2W, s2W,
                )
            )
            if (!targetDb.isFinite() || targetDb < ERROR_FLOOR_DB) return
            val kernelMag = evaluateSymmetricFirMagnitude(taps, freqHz, sr) * invHeadroom
            val kernelDb = 20.0 * log10(kernelMag.coerceAtLeast(1e-12))
            val err = abs(kernelDb - targetDb)
            if (err.isFinite() && err > maxErr) {
                maxErr = err
                maxErrFrequencyHz = safeF
            }
        }

        for (s in 0 until ERROR_GRID_POINTS) {
            val t = s.toDouble() / (ERROR_GRID_POINTS - 1)
            evaluateAt(exp(logLo + (logHi - logLo) * t))
        }
        for (i in 0 until activeCount) {
            val fc = centerFreqs[i]
            if (fc in errLo..errHi) evaluateAt(fc)
        }
        return AchievedError(maxErr, maxErrFrequencyHz)
    }

    /**
     * Exact magnitude of an odd-length symmetric FIR filter at [frequencyHz]:
     *   |H(w)| = |h[c] + 2 * sum_{d=1..c} h[c-d] * cos(d * w)|
     * Uses a complex phasor recurrence renormalized every 256 steps for high accuracy and speed.
     */
    internal fun evaluateSymmetricFirMagnitude(
        taps: DoubleArray,
        frequencyHz: Double,
        sampleRateHz: Double,
    ): Double {
        val center = (taps.size - 1) / 2
        val w = 2.0 * PI * frequencyHz / sampleRateHz
        val cw = cos(w)
        val sw = sin(w)
        var cr = 1.0
        var sr = 0.0
        var acc = taps[center]
        for (d in 1..center) {
            val nextCr = cr * cw - sr * sw
            val nextSr = cr * sw + sr * cw
            cr = nextCr
            sr = nextSr
            if ((d and 0xFF) == 0) {
                val invNorm = 1.0 / hypot(cr, sr)
                cr *= invNorm
                sr *= invNorm
            }
            acc += 2.0 * taps[center - d] * cr
        }
        return abs(acc)
    }

    private fun buildPartitionSpectra(
        taps: DoubleArray,
        partitionSize: Int,
    ): Triple<Int, DoubleArray, DoubleArray> {
        val fftSize = partitionSize * 2
        val halfBins = partitionSize + 1
        val partitionCount = (taps.size + partitionSize - 1) / partitionSize
        val partRe = DoubleArray(partitionCount * halfBins)
        val partIm = DoubleArray(partitionCount * halfBins)
        val fft = getFft(fftSize)
        val tmpRe = DoubleArray(fftSize)
        val tmpIm = DoubleArray(fftSize)

        for (p in 0 until partitionCount) {
            tmpRe.fill(0.0)
            tmpIm.fill(0.0)
            val srcStart = p * partitionSize
            val copyLen = minOf(partitionSize, taps.size - srcStart)
            System.arraycopy(taps, srcStart, tmpRe, 0, copyLen)
            fft.forward(tmpRe, tmpIm)
            val dstStart = p * halfBins
            System.arraycopy(tmpRe, 0, partRe, dstStart, halfBins)
            System.arraycopy(tmpIm, 0, partIm, dstStart, halfBins)
        }

        return Triple(partitionCount, partRe, partIm)
    }

    private fun nextPowerOfTwo(value: Int): Int {
        var n = 2
        while (n < value) {
            n = n shl 1
        }
        return n
    }
}
