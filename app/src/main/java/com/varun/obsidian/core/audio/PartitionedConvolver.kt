package com.varun.obsidian.core.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * Uniform partitioned overlap-save FFT convolver operating on interleaved Float32 [AudioBlock]s.
 *
 * - Uses double precision (`DoubleArray`) throughout to avoid FFT round-off accumulation across
 *   long linear-phase FIR partitions (16,383-65,535 taps) and preserve >120 dB numerical dynamic
 *   range while keeping PC JVM throughput well below real time.
 * - Supports 1 to [MAX_CHANNELS] (8) channels and arbitrary incoming block sizes with
 *   block-size-independent output.
 * - Precomputes FFT twiddles and consumes precomputed half-spectrum partition FFTs from
 *   [LinearPhaseKernel], so [process] performs zero allocations, locks, logging, or I/O.
 * - Keeps one shared input history / Frequency Delay Line (FDL) across kernel swaps, running
 *   old and new kernels together and crossfading over ~20 ms using a raised-cosine curve.
 *   Rapid kernel updates are merged and processing always finishes on the latest kernel.
 * - Partition size scales with sample rate (1024 at 44.1/48 kHz, 2048 at 88.2/96 kHz,
 *   4096 at 176.4/192 kHz) to keep buffering latency (~21-23 ms) and partition count
 *   (4 / 8 / 16) constant across sample rates.
 */
class PartitionedConvolver(
    quality: LinearPhaseQuality = LinearPhaseQuality.BALANCED,
) : FloatAudioProcessor {

    @Volatile
    var quality: LinearPhaseQuality = quality
        private set

    @Volatile
    private var publishedKernel: LinearPhaseKernel? = null

    @Volatile
    private var snapRequested: Boolean = false

    private var activeKernel: LinearPhaseKernel? = null
    private var targetKernel: LinearPhaseKernel? = null

    private var sampleRate: Int = 0
    private var channelCount: Int = 0
    private var partitionSize: Int = 0
    private var fftSize: Int = 0
    private var halfBins: Int = 0
    private var partitionCount: Int = 0
    private var kernelLength: Int = 0
    private var fadeFrames: Int = 1

    private var fft: Radix2Fft? = null

    // Shared input history (overlap-save window of 2 * partitionSize per channel).
    private var inHist = DoubleArray(0)
    // Shared Frequency Delay Line: [channel][fdlSlot][bin] packed half-spectrum.
    private var fdlRe = DoubleArray(0)
    private var fdlIm = DoubleArray(0)

    // Scratch buffers for FFT transforms (audio-thread owned, allocated in configure()).
    private var fftRe = DoubleArray(0)
    private var fftIm = DoubleArray(0)
    private var accRe = DoubleArray(0)
    private var accIm = DoubleArray(0)

    // Per-channel output partition buffers (partitionSize frames per channel).
    private var activeOutBuf = DoubleArray(0)
    private var targetOutBuf = DoubleArray(0)

    private var inPos: Int = 0
    private var outPos: Int = 0
    private var fdlHead: Int = 0

    private var fading: Boolean = false
    private var fadePos: Int = 0

    /**
     * Constant total latency in frames: FIR center delay + one partition buffering block.
     * Unchanged across EQ settings for a given sample rate and quality.
     */
    val latencyFrames: Int
        get() = if (partitionSize > 0 && kernelLength > 0) {
            partitionSize + (kernelLength - 1) / 2
        } else {
            0
        }

    /** Approximate heap memory held by this convolver instance and its active kernel (bytes). */
    val estimatedMemoryBytes: Long
        get() {
            val stateDoubles = inHist.size.toLong() +
                fdlRe.size.toLong() + fdlIm.size.toLong() +
                fftRe.size.toLong() + fftIm.size.toLong() +
                accRe.size.toLong() + accIm.size.toLong() +
                activeOutBuf.size.toLong() + targetOutBuf.size.toLong()
            val kernelBytes = (activeKernel?.spectrumBytes ?: 0L) +
                (if (targetKernel != null && targetKernel !== activeKernel) targetKernel!!.spectrumBytes else 0L)
            return stateDoubles * 8L + kernelBytes
        }

    /** Publishes a new precomputed kernel to be crossfaded in cleanly on the audio thread. */
    fun updateKernel(kernel: LinearPhaseKernel) {
        publishedKernel = kernel
    }

    /** Publishes a new precomputed kernel and applies it immediately without crossfading. */
    fun snapKernel(kernel: LinearPhaseKernel) {
        publishedKernel = kernel
        snapRequested = true
    }

    override fun configure(sampleRate: Int, channelCount: Int) {
        configure(sampleRate, channelCount, quality)
    }

    /** Configures the convolver for [sampleRate], [channelCount], and latched [targetQuality]. */
    fun configure(sampleRate: Int, channelCount: Int, targetQuality: LinearPhaseQuality) {
        if (sampleRate <= 0 || channelCount !in 1..MAX_CHANNELS) {
            reset()
            return
        }
        if (this.sampleRate == sampleRate && this.channelCount == channelCount && this.quality == targetQuality) {
            return
        }
        this.quality = targetQuality
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        this.partitionSize = LinearPhaseFirDesigner.partitionSizeFor(sampleRate)
        this.fftSize = partitionSize * 2
        this.halfBins = partitionSize + 1
        this.kernelLength = LinearPhaseFirDesigner.kernelLengthFor(sampleRate, targetQuality)
        this.partitionCount = (kernelLength + partitionSize - 1) / partitionSize
        this.fadeFrames = ((sampleRate.toDouble() * CROSSFADE_MS) / 1000.0)
            .roundToInt()
            .coerceAtLeast(1)

        this.fft = LinearPhaseFirDesigner.getFft(fftSize)
        val histSize = channelCount * fftSize
        val fdlSize = channelCount * partitionCount * halfBins
        val outSize = channelCount * partitionSize

        if (inHist.size != histSize) inHist = DoubleArray(histSize) else inHist.fill(0.0)
        if (fdlRe.size != fdlSize) {
            fdlRe = DoubleArray(fdlSize)
            fdlIm = DoubleArray(fdlSize)
        } else {
            fdlRe.fill(0.0)
            fdlIm.fill(0.0)
        }
        if (fftRe.size != fftSize) {
            fftRe = DoubleArray(fftSize)
            fftIm = DoubleArray(fftSize)
            accRe = DoubleArray(halfBins)
            accIm = DoubleArray(halfBins)
        }
        if (activeOutBuf.size != outSize) {
            activeOutBuf = DoubleArray(outSize)
            targetOutBuf = DoubleArray(outSize)
        } else {
            activeOutBuf.fill(0.0)
            targetOutBuf.fill(0.0)
        }

        inPos = 0
        outPos = 0
        fdlHead = 0
        fading = false
        fadePos = 0
        targetKernel = null
        snapRequested = false

        val initial = publishedKernel
        // Never design an identity kernel or run large FFT builds synchronously on configure().
        activeKernel = if (initial != null && isCompatible(initial)) initial else null
    }

    override fun process(block: AudioBlock) {
        val frameCount = block.frameCount
        val channels = channelCount
        val partSize = partitionSize
        if (frameCount == 0 || sampleRate <= 0 || channels < 1 || partSize <= 0 || block.channelCount != channels) {
            return
        }

        val currentPublished = publishedKernel
        if (snapRequested) {
            snapRequested = false
            fading = false
            fadePos = 0
            targetKernel = null
            if (currentPublished != null && isCompatible(currentPublished)) {
                activeKernel = currentPublished
            }
        }

        val samples = block.samples
        val totalFade = fadeFrames
        val histStride = fftSize

        for (frame in 0 until frameCount) {
            val baseIdx = frame * channels
            val weight = if (fading) {
                val progress = (fadePos + 1).toDouble() / totalFade.toDouble()
                if (progress >= 1.0) 1.0 else 0.5 * (1.0 - cos(PI * progress))
            } else {
                0.0
            }

            for (ch in 0 until channels) {
                val idx = baseIdx + ch
                val x = sanitizeInput(samples[idx])
                val outOffset = ch * partSize + outPos
                val outSample = if (fading) {
                    val oldY = activeOutBuf[outOffset]
                    val newY = targetOutBuf[outOffset]
                    oldY + (newY - oldY) * weight
                } else {
                    activeOutBuf[outOffset]
                }
                samples[idx] = sanitizeOutput(outSample)
                inHist[ch * histStride + partSize + inPos] = x
            }

            if (fading) {
                fadePos++
                if (fadePos >= totalFade) {
                    activeKernel = targetKernel
                    targetKernel = null
                    val tmpBuf = activeOutBuf
                    activeOutBuf = targetOutBuf
                    targetOutBuf = tmpBuf
                    fading = false
                    fadePos = 0
                }
            }

            inPos++
            outPos++
            if (inPos == partSize) {
                inPos = 0
                outPos = 0
                maybeStartFadeAtPartitionBoundary()
                processPartition()
            }
        }
    }

    override fun flush() {
        inHist.fill(0.0)
        fdlRe.fill(0.0)
        fdlIm.fill(0.0)
        activeOutBuf.fill(0.0)
        targetOutBuf.fill(0.0)
        inPos = 0
        outPos = 0
        fdlHead = 0
        fading = false
        fadePos = 0
        targetKernel = null
        snapRequested = false
        val currentPublished = publishedKernel
        if (sampleRate > 0 && currentPublished != null && isCompatible(currentPublished)) {
            activeKernel = currentPublished
        }
    }

    override fun reset() {
        inHist = DoubleArray(0)
        fdlRe = DoubleArray(0)
        fdlIm = DoubleArray(0)
        fftRe = DoubleArray(0)
        fftIm = DoubleArray(0)
        accRe = DoubleArray(0)
        accIm = DoubleArray(0)
        activeOutBuf = DoubleArray(0)
        targetOutBuf = DoubleArray(0)
        fft = null
        activeKernel = null
        targetKernel = null
        sampleRate = 0
        channelCount = 0
        partitionSize = 0
        fftSize = 0
        halfBins = 0
        partitionCount = 0
        kernelLength = 0
        fadeFrames = 1
        inPos = 0
        outPos = 0
        fdlHead = 0
        fading = false
        fadePos = 0
        snapRequested = false
    }

    private fun maybeStartFadeAtPartitionBoundary() {
        if (fading) return
        val next = publishedKernel ?: return
        if (!isCompatible(next)) return
        if (activeKernel == null) {
            activeKernel = next
            return
        }
        if (next !== activeKernel) {
            targetKernel = next
            fading = true
            fadePos = 0
        }
    }

    private fun processPartition() {
        val localFft = fft ?: return
        val active = activeKernel ?: return
        val target = if (fading) targetKernel else null
        val channels = channelCount
        val partSize = partitionSize
        val fSize = fftSize
        val bins = halfBins
        val pCount = partitionCount
        val head = fdlHead
        val channelFdlStride = pCount * bins

        for (ch in 0 until channels) {
            val histBase = ch * fSize
            System.arraycopy(inHist, histBase, fftRe, 0, fSize)
            fftIm.fill(0.0)
            localFft.forward(fftRe, fftIm)

            val chFdlBase = ch * channelFdlStride
            val slotBase = chFdlBase + head * bins
            System.arraycopy(fftRe, 0, fdlRe, slotBase, bins)
            System.arraycopy(fftIm, 0, fdlIm, slotBase, bins)

            convolveKernel(localFft, active, chFdlBase, head, ch * partSize, activeOutBuf)
            if (target != null) {
                convolveKernel(localFft, target, chFdlBase, head, ch * partSize, targetOutBuf)
            }

            // Shift second half (current block) down into first half (previous block).
            System.arraycopy(inHist, histBase + partSize, inHist, histBase, partSize)
        }

        val nextHead = head + 1
        fdlHead = if (nextHead >= pCount) 0 else nextHead
    }

    private fun convolveKernel(
        localFft: Radix2Fft,
        kernel: LinearPhaseKernel,
        chFdlBase: Int,
        head: Int,
        outBase: Int,
        outBuf: DoubleArray,
    ) {
        val bins = halfBins
        val pCount = partitionCount
        val partSize = partitionSize
        val fSize = fftSize
        val hRe = kernel.partitionRe
        val hIm = kernel.partitionIm

        accRe.fill(0.0)
        accIm.fill(0.0)

        for (p in 0 until pCount) {
            var slot = head - p
            if (slot < 0) slot += pCount
            val fdlOffset = chFdlBase + slot * bins
            val hOffset = p * bins
            for (k in 0 until bins) {
                val xr = fdlRe[fdlOffset + k]
                val xi = fdlIm[fdlOffset + k]
                val hr = hRe[hOffset + k]
                val hi = hIm[hOffset + k]
                accRe[k] += xr * hr - xi * hi
                accIm[k] += xr * hi + xi * hr
            }
        }

        // Reconstruct conjugate-symmetric full spectrum for real IFFT.
        fftRe[0] = accRe[0]
        fftIm[0] = 0.0
        fftRe[partSize] = accRe[partSize]
        fftIm[partSize] = 0.0
        for (k in 1 until partSize) {
            val r = accRe[k]
            val im = accIm[k]
            fftRe[k] = r
            fftIm[k] = im
            fftRe[fSize - k] = r
            fftIm[fSize - k] = -im
        }

        localFft.inverse(fftRe, fftIm)
        // Overlap-save: discard first partSize aliased samples, keep second partSize.
        for (i in 0 until partSize) {
            val v = fftRe[partSize + i]
            outBuf[outBase + i] = if (v.isFinite() && abs(v) >= DENORMAL_THRESHOLD) v else 0.0
        }
    }

    private fun isCompatible(kernel: LinearPhaseKernel): Boolean =
        kernel.sampleRateHz == sampleRate &&
            kernel.quality == quality &&
            kernel.partitionSize == partitionSize &&
            kernel.partitionCount == partitionCount &&
            kernel.length == kernelLength

    private fun sanitizeInput(sample: Float): Double {
        val d = sample.toDouble()
        return if (d.isFinite() && abs(d) >= DENORMAL_THRESHOLD) d else 0.0
    }

    private fun sanitizeOutput(sample: Double): Float {
        if (!sample.isFinite() || abs(sample) < DENORMAL_THRESHOLD) return 0f
        val f = sample.toFloat()
        return if (f.isFinite()) f else 0f
    }

    companion object {
        const val MAX_CHANNELS = 8
        const val CROSSFADE_MS = 20.0
        private const val DENORMAL_THRESHOLD = 1e-24
    }
}
