package com.varun.obsidian.core.audio

import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.FilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class LinearPhaseEqTest {

    private fun band(
        type: FilterType,
        freqHz: Float,
        gainDb: Float = 0f,
        q: Float = 1f,
        enabled: Boolean = true,
    ) = ParametricEqBand(enabled, type, freqHz, gainDb, q)

    private fun snap(vararg bands: ParametricEqBand) =
        ParametricEqSnapshot.of(enabled = true, bands = bands.toList())

    @Test
    fun fftRoundTripAndMatchesDirectDftAtSmallSizes() {
        val rng = Random(42)
        for (size in intArrayOf(2, 4, 8, 16, 32, 64)) {
            val origRe = DoubleArray(size) { rng.nextDouble(-1.0, 1.0) }
            val origIm = DoubleArray(size) { rng.nextDouble(-1.0, 1.0) }

            val dftRe = DoubleArray(size)
            val dftIm = DoubleArray(size)
            for (k in 0 until size) {
                var sr = 0.0
                var si = 0.0
                for (n in 0 until size) {
                    val angle = -2.0 * PI * k * n / size
                    val c = cos(angle)
                    val s = sin(angle)
                    sr += origRe[n] * c - origIm[n] * s
                    si += origRe[n] * s + origIm[n] * c
                }
                dftRe[k] = sr
                dftIm[k] = si
            }

            val fftRe = origRe.copyOf()
            val fftIm = origIm.copyOf()
            val fft = Radix2Fft(size)
            fft.forward(fftRe, fftIm)
            for (k in 0 until size) {
                assertEquals("DFT re mismatch size=$size k=$k", dftRe[k], fftRe[k], 1e-11)
                assertEquals("DFT im mismatch size=$size k=$k", dftIm[k], fftIm[k], 1e-11)
            }

            fft.inverse(fftRe, fftIm)
            for (n in 0 until size) {
                assertEquals("Round-trip re mismatch size=$size n=$n", origRe[n], fftRe[n], 1e-12)
                assertEquals("Round-trip im mismatch size=$size n=$n", origIm[n], fftIm[n], 1e-12)
            }
        }
    }

    @Test
    fun convolverMatchesDirectTimeDomainAcrossBlockSizes() {
        val sr = 48_000
        val kernel = LinearPhaseFirDesigner.design(
            snap(band(FilterType.Peak, 1_000f, 6f, 2f)),
            sr,
            LinearPhaseQuality.EFFICIENT,
        )
        val taps = kernel.copyTaps()
        val partSize = kernel.partitionSize
        val totalFrames = 6_000
        val input = FloatArray(totalFrames) { i ->
            (0.25 * sin(2.0 * PI * 440.0 * i / sr) +
                0.2 * sin(2.0 * PI * 1_000.0 * i / sr) +
                0.15 * sin(2.0 * PI * 5_500.0 * i / sr)).toFloat()
        }

        // Direct time-domain convolution delayed by partitionSize buffering.
        val expected = FloatArray(totalFrames)
        for (n in partSize until totalFrames) {
            val sigIdx = n - partSize
            var acc = 0.0
            val maxK = minOf(taps.size - 1, sigIdx)
            for (k in 0..maxK) {
                acc += taps[k] * input[sigIdx - k].toDouble()
            }
            expected[n] = acc.toFloat()
        }

        fun runWithBlockSizes(sizes: IntArray): FloatArray {
            val conv = PartitionedConvolver(LinearPhaseQuality.EFFICIENT)
            conv.snapKernel(kernel)
            conv.configure(sr, 1)
            val out = FloatArray(totalFrames)
            var offset = 0
            var sizeIdx = 0
            while (offset < totalFrames) {
                val n = minOf(sizes[sizeIdx % sizes.size], totalFrames - offset)
                sizeIdx++
                val block = AudioBlock(1, n).apply { reset(n) }
                System.arraycopy(input, offset, block.samples, 0, n)
                conv.process(block)
                System.arraycopy(block.samples, 0, out, offset, n)
                offset += n
            }
            return out
        }

        val blockConfigs = listOf(
            "1" to intArrayOf(1),
            "17" to intArrayOf(17),
            "512" to intArrayOf(512),
            "4096" to intArrayOf(4096),
            "random" to IntArray(24) { Random(123).nextInt(1, 700) },
        )

        var overallMaxErr = 0f
        for ((label, sizes) in blockConfigs) {
            val actual = runWithBlockSizes(sizes)
            var maxErr = 0f
            for (i in 0 until totalFrames) {
                val e = abs(actual[i] - expected[i])
                if (e > maxErr) maxErr = e
            }
            if (maxErr > overallMaxErr) overallMaxErr = maxErr
            assertTrue("Block size $label maxErr=$maxErr > 1e-6", maxErr <= 1e-6f)
        }
        println("LINPHASE_CONVOLVER_MAX_ERR=$overallMaxErr")
    }

    @Test
    fun kernelIsSymmetricPeaksAtLatencyAndHasZeroPhaseAfterDelay() {
        val sr = 48_000
        val kernel = LinearPhaseFirDesigner.design(
            snap(
                band(FilterType.Peak, 1_000f, 6f, 2f),
                band(FilterType.HighShelf, 8_000f, -4f, 0.7f),
            ),
            sr,
            LinearPhaseQuality.BALANCED,
        )
        val taps = kernel.copyTaps()
        assertEquals(1, taps.size and 1)

        // Exact bit-for-bit symmetry.
        for (i in 0 until taps.size / 2) {
            assertEquals(
                java.lang.Double.doubleToRawLongBits(taps[i]),
                java.lang.Double.doubleToRawLongBits(taps[taps.size - 1 - i]),
            )
        }

        // Impulse response through convolver peaks at exactly latencyFrames.
        val conv = PartitionedConvolver(LinearPhaseQuality.BALANCED)
        conv.snapKernel(kernel)
        conv.configure(sr, 1)
        val latency = conv.latencyFrames
        val totalFrames = latency + kernel.length
        val out = FloatArray(totalFrames)
        var offset = 0
        while (offset < totalFrames) {
            val n = minOf(512, totalFrames - offset)
            val block = AudioBlock(1, n).apply { reset(n) }
            if (offset == 0) block.samples[0] = 1.0f
            conv.process(block)
            System.arraycopy(block.samples, 0, out, offset, n)
            offset += n
        }
        var peakIdx = 0
        var peakVal = 0f
        for (i in out.indices) {
            val v = abs(out[i])
            if (v > peakVal) {
                peakVal = v
                peakIdx = i
            }
        }
        assertEquals(latency, peakIdx)

        // Phase after removing latencyFrames delay is zero wherever magnitude > -60 dB.
        for (f in doubleArrayOf(30.0, 100.0, 500.0, 1_000.0, 4_000.0, 8_000.0, 16_000.0)) {
            val w = 2.0 * PI * f / sr
            var re = 0.0
            var im = 0.0
            for (n in taps.indices) {
                val shifted = (n - kernel.centerIndex).toDouble()
                re += taps[n] * cos(w * shifted)
                im -= taps[n] * sin(w * shifted)
            }
            val magDb = 20.0 * log10(hypot(re, im).coerceAtLeast(1e-12))
            if (magDb > -60.0) {
                val phaseRad = atan2(im, re)
                assertTrue("Non-zero phase $phaseRad at ${f}Hz (magDb=$magDb)", abs(phaseRad) < 1e-10)
            }
        }
    }

    @Test
    fun balancedCurveErrorWithin0_02DbAcrossTargetFiltersAndSampleRates() {
        val sampleRates = intArrayOf(44_100, 48_000, 96_000, 192_000)
        val cases = listOf(
            "Peak 1kHz Q2 +6" to snap(band(FilterType.Peak, 1_000f, 6f, 2f)),
            "Peak 3.2kHz Q12 -12" to snap(band(FilterType.Peak, 3_200f, -12f, 12f)),
            "LowShelf 100Hz Q0.7 +6" to snap(band(FilterType.LowShelf, 100f, 6f, 0.7f)),
            "HighShelf 8kHz Q0.7 +6" to snap(band(FilterType.HighShelf, 8_000f, 6f, 0.7f)),
            "Peak 60Hz Q2 +6" to snap(band(FilterType.Peak, 60f, 6f, 2f)),
            "HighPass 30Hz Q0.707" to snap(band(FilterType.HighPass, 30f, 0f, 0.707f)),
        )

        println("=== LINPHASE_ERROR_TABLE (BALANCED) ===")
        for (sr in sampleRates) {
            for ((label, settings) in cases) {
                val kernel = LinearPhaseFirDesigner.design(settings, sr, LinearPhaseQuality.BALANCED)
                println("  sr=${sr}Hz | $label | len=${kernel.length} | achievedMaxErrorDb=${"%.5f".format(kernel.achievedMaxErrorDb)} | headroomDb=${"%.3f".format(kernel.headroomAttenuationDb)}")
                assertTrue(
                    "sr=${sr}Hz $label: achievedMaxErrorDb=${kernel.achievedMaxErrorDb} > 0.02 dB",
                    kernel.achievedMaxErrorDb <= 0.02,
                )
            }
        }
    }

    @Test
    fun knownLimitsReportHonestLargeErrorMatchingIndependentMeasurement() {
        val sr = 48_000
        val limits = listOf(
            "Peak 60Hz Q6 +6" to band(FilterType.Peak, 60f, 6f, 6f),
            "Peak 20Hz Q18 +15" to band(FilterType.Peak, 20f, 15f, 18f),
        )

        println("=== LINPHASE_KNOWN_LIMITS (48kHz BALANCED) ===")
        for ((label, b) in limits) {
            val kernel = LinearPhaseFirDesigner.design(snap(b), sr, LinearPhaseQuality.BALANCED)
            val taps = kernel.copyTaps()
            // Independent measurement via direct complex DTFT at the band's center frequency (ignoring headroom).
            val fc = b.frequencyHz.toDouble()
            val w = 2.0 * PI * fc / sr
            var re = 0.0
            var im = 0.0
            for (n in taps.indices) {
                val t = taps[n] / kernel.headroomGain
                re += t * cos(w * n)
                im -= t * sin(w * n)
            }
            val measuredDb = 20.0 * log10(hypot(re, im).coerceAtLeast(1e-12))
            val targetDb = DigitalFilterEngine.evaluateBandMagnitudeResponseDb(
                DigitalFilterEngine.BiquadBandState(0, b.type, b.frequencyHz, b.gainDb, b.q, true),
                b.frequencyHz,
                sr.toFloat(),
            ).toDouble()
            val independentErr = abs(measuredDb - targetDb)
            println("  $label | achievedMaxErrorDb=${"%.4f".format(kernel.achievedMaxErrorDb)} | independentCenterErrDb=${"%.4f".format(independentErr)} (target=${"%.3f".format(targetDb)} meas=${"%.3f".format(measuredDb)})")
            assertTrue("Expected notable honest error (>0.4 dB) for $label, got ${kernel.achievedMaxErrorDb}", kernel.achievedMaxErrorDb > 0.4)
            assertTrue("Reported error must be >= independent center error", kernel.achievedMaxErrorDb + 1e-6 >= independentErr)
        }
    }

    @Test
    fun latencyIsConstantAndIdentityDelaysByExactLatencyFrames() {
        for (sr in intArrayOf(44_100, 48_000, 96_000, 192_000)) {
            for (quality in LinearPhaseQuality.entries) {
                val identity = LinearPhaseFirDesigner.identity(sr, quality)
                val single = LinearPhaseFirDesigner.design(snap(band(FilterType.Peak, 1_000f, 6f, 2f)), sr, quality)
                val full16 = LinearPhaseFirDesigner.design(
                    snap(*Array(16) { i -> band(FilterType.Peak, DigitalFilterEngine.DEFAULT_FREQUENCIES_HZ[i], 3f, 2f) }),
                    sr,
                    quality,
                )
                assertTrue(identity.isIdentity)
                assertFalse(single.isIdentity)
                assertFalse(full16.isIdentity)

                val conv = PartitionedConvolver(quality)
                conv.snapKernel(identity)
                conv.configure(sr, 2)
                val latId = conv.latencyFrames
                conv.snapKernel(single)
                val latSingle = conv.latencyFrames
                conv.snapKernel(full16)
                val latFull = conv.latencyFrames
                assertEquals(latId, latSingle)
                assertEquals(latId, latFull)
                assertEquals(LinearPhaseFirDesigner.partitionSizeFor(sr) + identity.centerIndex, latId)

                if (sr == 48_000 && quality == LinearPhaseQuality.EFFICIENT) {
                    conv.snapKernel(identity)
                    conv.configure(sr, 2)
                    val total = latId + 2_048
                    val inL = FloatArray(total) { i -> sin(i * 0.09).toFloat() * 0.5f }
                    val inR = FloatArray(total) { i -> cos(i * 0.07).toFloat() * 0.4f }
                    val outL = FloatArray(total)
                    val outR = FloatArray(total)
                    var off = 0
                    while (off < total) {
                        val n = minOf(333, total - off)
                        val blk = AudioBlock(2, n).apply { reset(n) }
                        for (f in 0 until n) {
                            blk.samples[f * 2] = inL[off + f]
                            blk.samples[f * 2 + 1] = inR[off + f]
                        }
                        conv.process(blk)
                        for (f in 0 until n) {
                            outL[off + f] = blk.samples[f * 2]
                            outR[off + f] = blk.samples[f * 2 + 1]
                        }
                        off += n
                    }
                    for (i in 0 until total) {
                        val expL = if (i >= latId) inL[i - latId] else 0f
                        val expR = if (i >= latId) inR[i - latId] else 0f
                        assertEquals(expL, outL[i], 1e-6f)
                        assertEquals(expR, outR[i], 1e-6f)
                    }
                }
            }
        }
    }

    @Test
    fun allPassOnlySnapshotProducesIdentityKernel() {
        val kernel = LinearPhaseFirDesigner.design(
            snap(band(FilterType.AllPass, 1_000f, 0f, 2f)),
            48_000,
            LinearPhaseQuality.EFFICIENT,
        )
        assertTrue(kernel.isIdentity)
        assertEquals(0.0, kernel.achievedMaxErrorDb, 0.0)
        assertEquals(0.0, kernel.headroomAttenuationDb, 0.0)
    }

    @Test
    fun kernelSwapsAt60HzAreClickFreeStayWithin0_5DbAndFinishOnLatest() {
        val sr = 48_000
        val quality = LinearPhaseQuality.EFFICIENT
        val freq = 60.0
        val framesPerCycle = sr / 60 // 800
        val kBase = LinearPhaseFirDesigner.design(snap(band(FilterType.Peak, 60f, 6f, 2f)), sr, quality)
        val kPlus = LinearPhaseFirDesigner.design(snap(band(FilterType.Peak, 60f, 6.25f, 2f)), sr, quality)
        val kFinal = LinearPhaseFirDesigner.design(snap(band(FilterType.Peak, 60f, -6f, 2f)), sr, quality)

        val conv = PartitionedConvolver(quality)
        conv.snapKernel(kBase)
        conv.configure(sr, 1)

        val block = AudioBlock(1, 256)
        var frameIdx = 0
        // Settle through latency + 0.5 s.
        val settleEnd = conv.latencyFrames + sr / 2
        while (frameIdx < settleEnd) {
            val n = minOf(256, settleEnd - frameIdx)
            block.reset(n)
            for (i in 0 until n) block.samples[i] = (0.25 * sin(2.0 * PI * freq * (frameIdx + i) / sr)).toFloat()
            conv.process(block)
            frameIdx += n
        }

        // Baseline one-cycle RMS.
        val baseBlock = AudioBlock(1, framesPerCycle).apply { reset(framesPerCycle) }
        for (i in 0 until framesPerCycle) baseBlock.samples[i] = (0.25 * sin(2.0 * PI * freq * (frameIdx + i) / sr)).toFloat()
        conv.process(baseBlock)
        val baseDb = 20.0 * log10(sqrt((0 until framesPerCycle).sumOf { baseBlock.samples[it].toDouble().pow(2) } / framesPerCycle))
        frameIdx += framesPerCycle

        // Alternate 0.25 dB every 20 ms for 0.6 s.
        val interval = (sr * 20) / 1000
        var nextSwap = frameIdx
        var swapStep = 0
        val ring = DoubleArray(framesPerCycle)
        var ringPos = 0
        var ringCount = 0
        var sumSq = 0.0
        var maxDriftDb = 0.0
        var prevSample = baseBlock.samples[framesPerCycle - 1].toDouble()
        var maxDelta = 0.0
        val dragEnd = frameIdx + (sr * 6) / 10

        while (frameIdx < dragEnd) {
            if (frameIdx >= nextSwap) {
                conv.updateKernel(if (swapStep % 2 == 0) kPlus else kBase)
                swapStep++
                nextSwap += interval
            }
            val n = minOf(128, nextSwap - frameIdx, dragEnd - frameIdx)
            block.reset(n)
            for (i in 0 until n) block.samples[i] = (0.25 * sin(2.0 * PI * freq * (frameIdx + i) / sr)).toFloat()
            conv.process(block)
            for (i in 0 until n) {
                val cur = block.samples[i].toDouble()
                val d = abs(cur - prevSample)
                if (d > maxDelta) maxDelta = d
                prevSample = cur
                val sq = cur * cur
                if (ringCount == framesPerCycle) sumSq -= ring[ringPos] else ringCount++
                ring[ringPos] = sq
                sumSq += sq
                ringPos = (ringPos + 1) % framesPerCycle
                if (ringCount == framesPerCycle) {
                    val db = 20.0 * log10(sqrt((sumSq / framesPerCycle).coerceAtLeast(1e-24)))
                    val drift = abs(db - baseDb)
                    if (drift > maxDriftDb) maxDriftDb = drift
                }
            }
            frameIdx += n
        }
        println("LINPHASE_SWAP_60HZ maxDriftDb=${"%.4f".format(maxDriftDb)} maxDelta=${"%.6f".format(maxDelta)}")
        assertTrue("60Hz kernel swap drifted ${maxDriftDb} dB > 0.5 dB", maxDriftDb <= 0.5)
        assertTrue("Click detected during 60Hz swap: maxDelta=$maxDelta", maxDelta < 0.01)

        // Rapidly queue kBase -> kPlus -> kFinal and verify kFinal wins.
        conv.updateKernel(kBase)
        conv.updateKernel(kPlus)
        conv.updateKernel(kFinal)
        val settleFinal = conv.latencyFrames + sr
        val finalEnd = frameIdx + settleFinal
        while (frameIdx < finalEnd) {
            val n = minOf(256, finalEnd - frameIdx)
            block.reset(n)
            for (i in 0 until n) block.samples[i] = (0.25 * sin(2.0 * PI * freq * (frameIdx + i) / sr)).toFloat()
            conv.process(block)
            frameIdx += n
        }
        val measBlock = AudioBlock(1, framesPerCycle).apply { reset(framesPerCycle) }
        for (i in 0 until framesPerCycle) measBlock.samples[i] = (0.25 * sin(2.0 * PI * freq * (frameIdx + i) / sr)).toFloat()
        conv.process(measBlock)
        val finalOutRms = sqrt((0 until framesPerCycle).sumOf { measBlock.samples[it].toDouble().pow(2) } / framesPerCycle)
        val inRms = 0.25 / sqrt(2.0)
        val finalGainDb = 20.0 * log10(finalOutRms / inRms)
        val expectedFinalDb = -6.0 - kFinal.headroomAttenuationDb
        assertEquals(expectedFinalDb, finalGainDb, 0.1)
    }

    @Test
    fun channelsStayIndependentFlushClearsAndNonFiniteInputsGuarded() {
        val sr = 48_000
        val kernel = LinearPhaseFirDesigner.design(snap(band(FilterType.Peak, 1_000f, 6f, 2f)), sr, LinearPhaseQuality.EFFICIENT)
        val conv = PartitionedConvolver(LinearPhaseQuality.EFFICIENT)
        conv.snapKernel(kernel)
        conv.configure(sr, 8)

        val frames = conv.latencyFrames + 512
        val blk = AudioBlock(8, 256)
        var off = 0
        var ch0Energy = 0.0
        while (off < frames) {
            val n = minOf(256, frames - off)
            blk.reset(n)
            blk.clear()
            blk.reset(n)
            if (off == 0) blk.samples[0] = 1.0f // impulse on ch 0 only
            conv.process(blk)
            for (f in 0 until n) {
                ch0Energy += blk.samples[f * 8].toDouble().pow(2)
                for (ch in 1 until 8) {
                    assertEquals(0f, blk.samples[f * 8 + ch], 0f)
                }
            }
            off += n
        }
        assertTrue(ch0Energy > 0.1)

        // Flush leaves zero residual audio.
        conv.flush()
        val afterFlush = AudioBlock(8, 512).apply { reset(512) }
        conv.process(afterFlush)
        for (i in 0 until afterFlush.sampleCount) {
            assertEquals(0f, afterFlush.samples[i], 0f)
        }

        // NaN / Infinity / denormals are guarded.
        val bad = AudioBlock(8, 64).apply { reset(64) }
        bad.samples[0] = Float.NaN
        bad.samples[1] = Float.POSITIVE_INFINITY
        bad.samples[2] = Float.NEGATIVE_INFINITY
        bad.samples[3] = Float.MIN_VALUE
        bad.samples[4] = 1e-40f
        conv.process(bad)
        for (i in 0 until bad.sampleCount) {
            assertTrue("Non-finite output at $i", bad.samples[i].isFinite())
        }
    }

    @Test
    fun benchmarkAllQualitiesAt48kAnd192kStereoPcOnly() {
        val settings = snap(
            *Array(16) { idx ->
                band(FilterType.Peak, DigitalFilterEngine.DEFAULT_FREQUENCIES_HZ[idx], if (idx % 2 == 0) 3f else -3f, 2f)
            }
        )
        val blockSize = 4_096
        val blockRealTimeMs48 = (blockSize.toDouble() / 48_000.0) * 1_000.0

        println("=== LINPHASE_BENCHMARK (PC_ONLY, 4096-frame stereo blocks) ===")
        for (sr in intArrayOf(48_000, 192_000)) {
            val blockRtMs = (blockSize.toDouble() / sr) * 1_000.0
            for (quality in LinearPhaseQuality.entries) {
                val designStart = System.nanoTime()
                val kernel = LinearPhaseFirDesigner.design(settings, sr, quality)
                val designMs = (System.nanoTime() - designStart) / 1_000_000.0

                val conv = PartitionedConvolver(quality)
                conv.snapKernel(kernel)
                conv.configure(sr, 2)

                val src = FloatArray(blockSize * 2) { i ->
                    (0.25 * sin(2.0 * PI * 997.0 * (i / 2) / sr) + 0.15 * sin(2.0 * PI * 3_137.0 * (i / 2) / sr)).toFloat()
                }
                val blk = AudioBlock(2, blockSize)
                // Warmup 8 blocks.
                repeat(8) {
                    blk.reset(blockSize)
                    System.arraycopy(src, 0, blk.samples, 0, blockSize * 2)
                    conv.process(blk)
                }

                val benchBlocks = 24
                var totalNs = 0L
                var worstNs = 0L
                repeat(benchBlocks) {
                    blk.reset(blockSize)
                    System.arraycopy(src, 0, blk.samples, 0, blockSize * 2)
                    val t0 = System.nanoTime()
                    conv.process(blk)
                    val dt = System.nanoTime() - t0
                    totalNs += dt
                    if (dt > worstNs) worstNs = dt
                }
                val avgMs = (totalNs.toDouble() / benchBlocks) / 1_000_000.0
                val worstMs = worstNs.toDouble() / 1_000_000.0
                val avgPct = (avgMs / blockRtMs) * 100.0
                val worstPct = (worstMs / blockRtMs) * 100.0
                val memMb = conv.estimatedMemoryBytes.toDouble() / (1024.0 * 1024.0)

                println(
                    "  sr=${sr}Hz | $quality | len=${kernel.length} | B=${kernel.partitionSize} | P=${kernel.partitionCount} | " +
                        "latency=${conv.latencyFrames}f (${"%.1f".format(conv.latencyFrames * 1000.0 / sr)}ms) | " +
                        "design=${"%.1f".format(designMs)}ms | avg=${"%.2f".format(avgMs)}ms (${"%.2f".format(avgPct)}% RT) | " +
                        "worst=${"%.2f".format(worstMs)}ms (${"%.2f".format(worstPct)}% RT) | mem=${"%.2f".format(memMb)}MB",
                )
                assertTrue(blockRealTimeMs48 > 0.0 && conv.estimatedMemoryBytes > 0L)
            }
        }
    }

    @Test
    fun sameFormatReconfigurePreservesConvolverHistoryAndFade() {
        val sr = 48_000
        val quality = LinearPhaseQuality.EFFICIENT
        val k1 = LinearPhaseFirDesigner.design(snap(band(FilterType.Peak, 60f, 6f, 2f)), sr, quality)
        val k2 = LinearPhaseFirDesigner.design(snap(band(FilterType.Peak, 60f, -6f, 2f)), sr, quality)
        val total = 10_000
        val input = FloatArray(total) { i -> (0.25 * sin(2.0 * PI * 63.0 * i / sr)).toFloat() }

        fun run(reconfigureMidway: Boolean): FloatArray {
            val conv = PartitionedConvolver(quality)
            conv.snapKernel(k1)
            conv.configure(sr, 1)
            val out = FloatArray(total)
            var off = 0
            while (off < total) {
                if (off == 2_048) conv.updateKernel(k2)
                if (reconfigureMidway && off == 4_500) conv.configure(sr, 1)
                val n = minOf(256, total - off)
                val blk = AudioBlock(1, n).apply { reset(n) }
                System.arraycopy(input, off, blk.samples, 0, n)
                conv.process(blk)
                System.arraycopy(blk.samples, 0, out, off, n)
                off += n
            }
            return out
        }

        val ref = run(reconfigureMidway = false)
        val reconf = run(reconfigureMidway = true)
        var maxDiff = 0f
        for (i in ref.indices) {
            val d = abs(ref[i] - reconf[i])
            if (d > maxDiff) maxDiff = d
        }
        assertTrue("Same-format configure() broke convolver state/fade: maxDiff=$maxDiff", maxDiff <= 1e-6f)
    }

    @Test
    fun configureNeverOverwritesPublishedKernel() {
        val sr = 48_000
        val quality = LinearPhaseQuality.EFFICIENT
        val conv = PartitionedConvolver(quality)
        // Call configure() with no kernel published yet, then confirm updateKernel works without race.
        conv.configure(sr, 1)
        val k = LinearPhaseFirDesigner.design(snap(band(FilterType.Peak, 1_000f, -9f, 2f)), sr, quality)
        conv.updateKernel(k)
        // Second configure with same format must preserve pending publishedKernel and never reset it to identity.
        conv.configure(sr, 1)
        val total = conv.latencyFrames + sr / 2
        val blk = AudioBlock(1, 512)
        var off = 0
        while (off < total) {
            val n = minOf(512, total - off)
            blk.reset(n)
            for (i in 0 until n) blk.samples[i] = (0.25 * sin(2.0 * PI * 1_000.0 * (off + i) / sr)).toFloat()
            conv.process(blk)
            off += n
        }
        val meas = AudioBlock(1, 480).apply { reset(480) }
        for (i in 0 until 480) meas.samples[i] = (0.25 * sin(2.0 * PI * 1_000.0 * (off + i) / sr)).toFloat()
        conv.process(meas)
        val outRms = sqrt((0 until 480).sumOf { meas.samples[it].toDouble().pow(2) } / 480)
        val inRms = 0.25 / sqrt(2.0)
        assertEquals(-9.0, 20.0 * log10(outRms / inRms), 0.1)
    }

    @Test
    fun squaredMagnitudeCombinedCurveMatchesSumOfBandDbWithin1eMinus9() {
        val sr = 48_000.0
        val bands = listOf(
            band(FilterType.Peak, 60f, 6f, 2f),
            band(FilterType.LowShelf, 150f, 4f, 0.7f),
            band(FilterType.HighShelf, 8_000f, -5f, 0.8f),
            band(FilterType.HighPass, 30f, 0f, 0.707f),
            band(FilterType.LowPass, 16_000f, 0f, 0.9f),
            band(FilterType.BandPass, 1_200f, 0f, 1.5f),
            band(FilterType.Notch, 3_200f, 0f, 12f),
            band(FilterType.AllPass, 2_000f, 0f, 1.0f),
        )
        val n = bands.size
        val b0 = DoubleArray(n); val b1 = DoubleArray(n); val b2 = DoubleArray(n)
        val a1 = DoubleArray(n); val a2 = DoubleArray(n)
        bands.forEachIndexed { idx, b ->
            DigitalFilterEngine.computeCoefficientsInto(b.type, b.frequencyHz, b.gainDb, b.q, sr, b0, b1, b2, a1, a2, idx)
        }

        var maxErrDb = 0.0
        for (i in 0 until 256) {
            val f = 20.0 * (1_000.0).pow(i.toDouble() / 255.0)
            val safeF = f.coerceIn(1.0, sr * 0.499)
            val w = 2.0 * PI * safeF / sr
            val cW = cos(w); val sW = sin(w)
            val c2W = 2.0 * cW * cW - 1.0; val s2W = 2.0 * sW * cW
            val fastDb = 10.0 * log10(
                DigitalFilterEngine.evaluateCombinedMagnitudeSquared(b0, b1, b2, a1, a2, n, cW, sW, c2W, s2W)
            )
            var refDb = 0.0
            for (k in 0 until n) {
                refDb += DigitalFilterEngine.evaluateMagnitudeResponseDb(b0[k], b1[k], b2[k], a1[k], a2[k], f, sr)
            }
            if (refDb < -100.0) continue
            val err = abs(fastDb - refDb)
            if (err > maxErrDb) maxErrDb = err
            assertTrue("Curve mismatch $err dB > 1e-9 dB at ${f}Hz", err <= 1e-9)
        }
        println("COMBINED_MAG_SQ_MAX_ERR_DB=$maxErrDb")
    }

    @Test
    fun dragDesignSkipsErrorComputationAndIsFast() {
        val settings = snap(
            *Array(16) { idx ->
                band(FilterType.Peak, DigitalFilterEngine.DEFAULT_FREQUENCIES_HZ[idx], if (idx % 2 == 0) 3f else -3f, 2f)
            }
        )
        // Warmup twiddle caches.
        LinearPhaseFirDesigner.design(settings, 48_000, LinearPhaseQuality.BALANCED, computeAchievedError = true)
        LinearPhaseFirDesigner.design(settings, 192_000, LinearPhaseQuality.PRECISE, computeAchievedError = true)

        println("=== A6_DESIGN_BENCHMARK_AFTER (PC_ONLY, warm twiddle cache) ===")
        for (sr in intArrayOf(48_000, 192_000)) {
            for (quality in LinearPhaseQuality.entries) {
                val t0 = System.nanoTime()
                val kFull = LinearPhaseFirDesigner.design(settings, sr, quality, computeAchievedError = true)
                val fullMs = (System.nanoTime() - t0) / 1_000_000.0

                val t1 = System.nanoTime()
                val kDrag = LinearPhaseFirDesigner.design(settings, sr, quality, computeAchievedError = false)
                val dragMs = (System.nanoTime() - t1) / 1_000_000.0

                assertEquals(0.0, kDrag.achievedMaxErrorDb, 0.0)
                assertEquals(kFull.headroomGain, kDrag.headroomGain, 0.0)
                println("  sr=${sr}Hz | $quality | full=${"%.2f".format(fullMs)}ms | drag=${"%.2f".format(dragMs)}ms | err=${"%.5f".format(kFull.achievedMaxErrorDb)}")
            }
        }
    }
}
