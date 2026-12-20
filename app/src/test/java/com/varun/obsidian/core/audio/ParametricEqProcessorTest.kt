package com.varun.obsidian.core.audio

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import com.varun.obsidian.core.audio.dsp.BackupCodec
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.FilterBand
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.FilterType
import com.varun.obsidian.core.audio.dsp.DspEngine
import com.varun.obsidian.core.audio.dsp.EqBands
import com.varun.obsidian.core.audio.dsp.JadooDspManager
import com.varun.obsidian.core.audio.dsp.PeqBandCodec
import com.varun.obsidian.core.audio.dsp.SavedEqPreset
import com.varun.obsidian.core.audio.dsp.SessionState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

@androidx.annotation.OptIn(UnstableApi::class)
class ParametricEqProcessorTest {

    @Before
    @After
    fun resetDspState() {
        DspEngine.latestAttachedState = null
        DspEngine.lastDetachReason = null
    }

    private fun band(
        type: FilterType,
        freqHz: Float,
        gainDb: Float = 0f,
        q: Float = 1f,
        enabled: Boolean = true,
    ) = ParametricEqBand(enabled, type, freqHz, gainDb, q)

    private fun snap(enabled: Boolean = true, bands: List<ParametricEqBand>) =
        ParametricEqSnapshot.of(enabled, bands)

    private fun measureSineGainDb(
        processor: ParametricEqProcessor,
        sampleRate: Int,
        testFreqHz: Double,
    ): Double {
        processor.flush()
        val amplitude = 0.25
        val settleFrames = maxOf(sampleRate / 2, 16_384)
        val measureFrames = maxOf(sampleRate / 2, 16_384)
        val blockSize = 512
        val block = AudioBlock(channelCount = 1, capacityFrames = blockSize)
        var phase = 0.0
        val phaseInc = 2.0 * PI * testFreqHz / sampleRate

        var settled = 0
        while (settled < settleFrames) {
            val n = minOf(blockSize, settleFrames - settled)
            block.reset(n)
            for (i in 0 until n) {
                block.samples[i] = (amplitude * sin(phase)).toFloat()
                phase += phaseInc
            }
            processor.process(block)
            settled += n
        }

        var sumOutSq = 0.0
        var sumInSq = 0.0
        var measured = 0
        while (measured < measureFrames) {
            val n = minOf(blockSize, measureFrames - measured)
            block.reset(n)
            for (i in 0 until n) {
                val sample = (amplitude * sin(phase)).toFloat()
                block.samples[i] = sample
                sumInSq += sample.toDouble() * sample.toDouble()
                phase += phaseInc
            }
            processor.process(block)
            for (i in 0 until n) {
                val out = block.samples[i].toDouble()
                sumOutSq += out * out
            }
            measured += n
        }
        val inRms = sqrt(sumInSq / measured)
        val outRms = sqrt(sumOutSq / measured)
        if (outRms <= 1e-12) return -120.0
        return 20.0 * log10(outRms / inRms)
    }

    private fun expectedDbForBand(
        b: ParametricEqBand,
        testFreqHz: Double,
        sampleRate: Int,
        headroomAppliedDb: Double,
    ): Double {
        val state = DigitalFilterEngine.BiquadBandState(0, b.type, b.frequencyHz, b.gainDb, b.q, b.enabled)
        return DigitalFilterEngine.evaluateBandMagnitudeResponseDb(
            state,
            testFreqHz.toFloat(),
            sampleRate.toFloat(),
        ).toDouble() + headroomAppliedDb
    }

    @Test
    fun measuredResponseMatchesCurveWithin0_1DbAcrossAllFilterTypesAndSampleRates() {
        val sampleRates = intArrayOf(44_100, 48_000, 96_000, 192_000)
        val cases = listOf(
            band(FilterType.Peak, freqHz = 1_000f, gainDb = 6f, q = 2.0f) to doubleArrayOf(100.0, 500.0, 1_000.0, 2_000.0, 8_000.0),
            band(FilterType.Peak, freqHz = 3_200f, gainDb = -12f, q = 12.0f) to doubleArrayOf(1_000.0, 2_800.0, 3_200.0, 3_500.0, 4_000.0, 8_000.0),
            band(FilterType.LowShelf, freqHz = 200f, gainDb = 5f, q = 0.707f) to doubleArrayOf(50.0, 200.0, 1_000.0, 8_000.0),
            band(FilterType.HighShelf, freqHz = 4_000f, gainDb = -6f, q = 0.707f) to doubleArrayOf(200.0, 2_000.0, 4_000.0, 12_000.0),
            band(FilterType.LowPass, freqHz = 2_000f, gainDb = 0f, q = 0.707f) to doubleArrayOf(100.0, 1_000.0, 2_000.0, 4_000.0, 8_000.0),
            band(FilterType.HighPass, freqHz = 500f, gainDb = 0f, q = 0.707f) to doubleArrayOf(100.0, 250.0, 500.0, 2_000.0, 10_000.0),
            band(FilterType.BandPass, freqHz = 1_000f, gainDb = 0f, q = 2.0f) to doubleArrayOf(250.0, 500.0, 1_000.0, 2_000.0, 4_000.0),
            band(FilterType.Notch, freqHz = 3_200f, gainDb = 0f, q = 12.0f) to doubleArrayOf(1_000.0, 2_900.0, 3_500.0, 4_000.0, 8_000.0),
            band(FilterType.AllPass, freqHz = 1_000f, gainDb = 0f, q = 1.5f) to doubleArrayOf(100.0, 500.0, 1_000.0, 4_000.0, 12_000.0),
        )

        var maxErrorDb = 0.0
        var worstDetail = ""
        var testedPoints = 0

        for (sr in sampleRates) {
            for ((b, freqs) in cases) {
                val proc = ParametricEqProcessor()
                proc.snapSettings(snap(true, listOf(b)))
                proc.configure(sr, 1)
                val headroomDb = proc.activeHeadroomDb

                for (f in freqs) {
                    val expected = expectedDbForBand(b, f, sr, headroomDb)
                    if (expected < -60.0) continue
                    val measured = measureSineGainDb(proc, sr, f)
                    val err = abs(measured - expected)
                    testedPoints++
                    if (err > maxErrorDb) {
                        maxErrorDb = err
                        worstDetail = "${b.type} fc=${b.frequencyHz} Q=${b.q} @ ${f}Hz sr=${sr}Hz (exp=${"%.6f".format(expected)} meas=${"%.6f".format(measured)})"
                    }
                    assertTrue(
                        "Error ${"%.6f".format(err)} dB > 0.1 dB for ${b.type} fc=${b.frequencyHz} Q=${b.q} @ ${f}Hz sr=${sr}Hz: expected=$expected measured=$measured",
                        err <= 0.1,
                    )
                }
            }
        }
        assertTrue("Expected >150 measured points, got $testedPoints", testedPoints > 150)
        println("PEQ_MAX_MEASURED_ERROR_DB=${"%.6f".format(maxErrorDb)} across $testedPoints points ($worstDetail)")
    }

    @Test
    fun blockByBandMatchesSampleBySampleReferenceWithin1eMinus6() {
        val sr = 48_000
        val bands1 = listOf(
            band(FilterType.LowShelf, 120f, 4.5f, 0.7f),
            band(FilterType.Peak, 60f, 6f, 2f),
            band(FilterType.Peak, 3_200f, -12f, 12f),
            band(FilterType.HighShelf, 8_000f, 3f, 0.7f),
        )
        val bands2 = listOf(
            band(FilterType.LowShelf, 120f, 2.0f, 0.7f, enabled = false),
            band(FilterType.Peak, 60f, 8.0f, 2f),
            band(FilterType.Peak, 3_200f, -6f, 8f),
            band(FilterType.HighShelf, 8_000f, 5f, 0.7f),
        )
        val snap1 = snap(true, bands1)
        val snap2 = snap(true, bands2)
        val total = 4_096
        val input = FloatArray(total * 2) { i ->
            (0.25 * sin(2.0 * PI * 63.0 * (i / 2) / sr) + 0.15 * sin(2.0 * PI * 3_197.0 * (i / 2) / sr)).toFloat()
        }

        // Independent sample-by-sample reference for steady state, fade, and band on/off.
        class RefBank(s: ParametricEqSnapshot) {
            val active = s.hasActiveBand
            val idxs = IntArray(16)
            val types = IntArray(16)
            val b0 = DoubleArray(16); val b1 = DoubleArray(16); val b2 = DoubleArray(16)
            val a1 = DoubleArray(16); val a2 = DoubleArray(16)
            val cFreq = DoubleArray(16)
            val z1 = DoubleArray(2 * 16)
            val z2 = DoubleArray(2 * 16)
            var count = 0
            var headroomGain = 1.0
            init {
                s.bands.forEachIndexed { idx, b ->
                    if (!b.enabled) return@forEachIndexed
                    DigitalFilterEngine.computeCoefficientsInto(b.type, b.frequencyHz, b.gainDb, b.q, sr.toDouble(), b0, b1, b2, a1, a2, count)
                    cFreq[count] = b.frequencyHz.toDouble()
                    idxs[count] = idx
                    types[count] = b.type.ordinal
                    count++
                }
                if (count > 0) {
                    val peakDb = DigitalFilterEngine.computePeakPositiveGainDb(b0, b1, b2, a1, a2, cFreq, count, sr.toDouble())
                    headroomGain = if (peakDb > 0.0) 10.0.pow(-peakDb / 20.0) else 1.0
                }
            }
            fun copyMatchingFrom(other: RefBank) {
                for (tb in 0 until count) {
                    for (ab in 0 until other.count) {
                        if (other.idxs[ab] == idxs[tb] && other.types[ab] == types[tb]) {
                            for (ch in 0..1) {
                                z1[ch * 16 + tb] = other.z1[ch * 16 + ab]
                                z2[ch * 16 + tb] = other.z2[ch * 16 + ab]
                            }
                            break
                        }
                    }
                }
            }
            fun step(ch: Int, x: Double): Double {
                var s = x
                val base = ch * 16
                for (b in 0 until count) {
                    val y = b0[b] * s + z1[base + b]
                    z1[base + b] = b1[b] * s - a1[b] * y + z2[base + b]
                    z2[base + b] = b2[b] * s - a2[b] * y
                    s = y
                }
                return s * headroomGain
            }
        }

        val fadeFrames = (sr * 20.0 / 1000.0).toInt()
        val refA = RefBank(snap1)
        val refB = RefBank(snap2)
        val expected = FloatArray(total * 2)
        var fading = false
        var fadePos = 0
        for (f in 0 until total) {
            if (f == 1_000) {
                refB.copyMatchingFrom(refA)
                fading = true
                fadePos = 0
            }
            val w = if (fading) {
                val p = (fadePos + 1).toDouble() / fadeFrames
                if (p >= 1.0) 1.0 else 0.5 * (1.0 - kotlin.math.cos(PI * p))
            } else 0.0
            for (ch in 0..1) {
                val x = input[f * 2 + ch].toDouble()
                val y = if (fading) {
                    val oldY = refA.step(ch, x)
                    val newY = refB.step(ch, x)
                    oldY + (newY - oldY) * w
                } else {
                    if (fadePos == 0 && f < 1_000) refA.step(ch, x) else refB.step(ch, x)
                }
                expected[f * 2 + ch] = y.toFloat()
            }
            if (fading) {
                fadePos++
                if (fadePos >= fadeFrames) fading = false
            }
        }

        for (blockSize in intArrayOf(1, 17, 64, 256, 513, 4_096)) {
            val proc = ParametricEqProcessor().apply { snapSettings(snap1) }
            proc.configure(sr, 2)
            val actual = FloatArray(total * 2)
            val blk = AudioBlock(2, blockSize)
            var f = 0
            var switched = false
            while (f < total) {
                if (!switched && f >= 1_000) {
                    proc.updateSettings(snap2)
                    switched = true
                }
                val n = minOf(blockSize, if (!switched) 1_000 - f else total - f)
                blk.reset(n)
                System.arraycopy(input, f * 2, blk.samples, 0, n * 2)
                proc.process(blk)
                System.arraycopy(blk.samples, 0, actual, f * 2, n * 2)
                f += n
            }
            var maxErr = 0f
            for (i in expected.indices) {
                val e = abs(expected[i] - actual[i])
                if (e > maxErr) maxErr = e
            }
            assertTrue("blockSize=$blockSize maxErr=$maxErr > 1e-6", maxErr <= 1e-6f)
        }
    }

    @Test
    fun narrowQ12CutBetweenFixedBandsPreservesExactDepthAndNeighbors() {
        val sr = 48_000
        val cutBand = band(FilterType.Peak, freqHz = 3_200f, gainDb = -12f, q = 12f)
        val proc = ParametricEqProcessor()
        proc.snapSettings(snap(true, listOf(cutBand)))
        proc.configure(sr, 1)

        assertEquals(0.0, proc.activeHeadroomDb, 1e-6)
        val atCenter = measureSineGainDb(proc, sr, 3_200.0)
        val atNeighbor = measureSineGainDb(proc, sr, 4_000.0)
        assertEquals(-12.0, atCenter, 0.1)
        assertEquals(expectedDbForBand(cutBand, 4_000.0, sr, 0.0), atNeighbor, 0.1)
    }

    @Test
    fun offStateIsBitIdentical() {
        val proc = ParametricEqProcessor()
        proc.snapSettings(ParametricEqSnapshot.BYPASS)
        proc.configure(48_000, 2)

        val block = AudioBlock(2, 256)
        block.reset(256)
        val originalBits = IntArray(block.sampleCount)
        for (i in 0 until block.sampleCount) {
            val v = if (i == 0) Float.NaN else (sin(i * 0.17) * 0.99).toFloat()
            block.samples[i] = v
            originalBits[i] = java.lang.Float.floatToRawIntBits(v)
        }

        proc.process(block)
        for (i in 0 until block.sampleCount) {
            assertEquals(originalBits[i], java.lang.Float.floatToRawIntBits(block.samples[i]))
        }
    }

    @Test
    fun differentBlockSizesProduceIdenticalOutput() {
        val settings = snap(
            true,
            listOf(
                band(FilterType.LowShelf, 120f, 4.5f, 0.7f),
                band(FilterType.Peak, 3_200f, -10f, 12f),
                band(FilterType.HighShelf, 8_000f, 3f, 0.8f),
            ),
        )
        val totalFrames = 2_048
        val input = FloatArray(totalFrames * 2) { i -> (sin(i * 0.07) * 0.5 + sin(i * 0.31) * 0.3).toFloat() }

        fun runWithBlockSize(blockSize: Int): FloatArray {
            val proc = ParametricEqProcessor()
            proc.snapSettings(settings)
            proc.configure(48_000, 2)
            val out = FloatArray(input.size)
            val block = AudioBlock(2, blockSize)
            var offset = 0
            while (offset < totalFrames) {
                val n = minOf(blockSize, totalFrames - offset)
                block.reset(n)
                System.arraycopy(input, offset * 2, block.samples, 0, n * 2)
                proc.process(block)
                System.arraycopy(block.samples, 0, out, offset * 2, n * 2)
                offset += n
            }
            return out
        }

        val reference = runWithBlockSize(totalFrames)
        for (size in intArrayOf(1, 17, 64, 256, 513)) {
            val actual = runWithBlockSize(size)
            for (i in reference.indices) {
                assertEquals("Mismatch at sample $i for block size $size", reference[i], actual[i], 1e-6f)
            }
        }
    }

    @Test
    fun channelsStayIndependentAcrossMonoStereoAndMultichannel() {
        val settings = snap(true, listOf(band(FilterType.Peak, 1_000f, 6f, 2f)))
        for (channels in intArrayOf(1, 2, 6)) {
            val proc = ParametricEqProcessor()
            proc.snapSettings(settings)
            proc.configure(48_000, channels)
            val frames = 128
            val block = AudioBlock(channels, frames)
            block.reset(frames)
            block.samples[0] = 1.0f // impulse strictly on channel 0
            proc.process(block)

            var ch0Energy = 0.0
            for (f in 0 until frames) {
                ch0Energy += block.samples[f * channels].toDouble().pow(2)
                for (ch in 1 until channels) {
                    assertEquals("Channel $ch leaked from ch 0 at frame $f", 0.0f, block.samples[f * channels + ch], 0.0f)
                }
            }
            assertTrue(ch0Energy > 0.1)
        }
    }

    @Test
    fun rapidUpdatesCrossfadeSmoothlyAndAlwaysFinishOnLatestSettings() {
        val sr = 48_000
        val proc = ParametricEqProcessor()
        val initial = snap(true, listOf(band(FilterType.Peak, 1_000f, 0f, 1f)))
        proc.snapSettings(initial)
        proc.configure(sr, 1)

        val blockSize = 128
        val block = AudioBlock(1, blockSize)
        val freq = 1_000.0
        var phase = 0.0
        val inc = 2.0 * PI * freq / sr
        var prevSample = 0.0
        var maxDelta = 0.0
        val maxStepPerSample = abs(0.5 * 2.0 * PI * freq / sr) * 2.5

        // Rapidly drag gain across 20 updates inside <20ms windows, ending at -9 dB.
        val gains = FloatArray(20) { idx -> if (idx % 2 == 0) 9f else -6f }.also { it[it.lastIndex] = -9f }
        var updateIdx = 0
        for (chunk in 0 until 40) {
            if (updateIdx < gains.size) {
                proc.updateSettings(snap(true, listOf(band(FilterType.Peak, 1_000f, gains[updateIdx++], 2f))))
            }
            block.reset(blockSize)
            for (i in 0 until blockSize) {
                block.samples[i] = (0.5 * sin(phase)).toFloat()
                phase += inc
            }
            proc.process(block)
            for (i in 0 until blockSize) {
                val cur = block.samples[i].toDouble()
                val delta = abs(cur - prevSample)
                if (chunk > 0 || i > 0) {
                    if (delta > maxDelta) maxDelta = delta
                }
                prevSample = cur
            }
        }
        assertTrue("Expected smooth transition without clicks, maxDelta=$maxDelta limit=$maxStepPerSample", maxDelta < maxStepPerSample)

        // Let any queued fade settle and verify the latest setting (-9 dB) won.
        repeat(64) {
            block.reset(blockSize)
            proc.process(block)
        }
        val measuredFinal = measureSineGainDb(proc, sr, 1_000.0)
        assertEquals(-9.0, measuredFinal, 0.1)
    }

    @Test
    fun automaticHeadroomAttenuatesPositivePeaksAndNeverBoosts() {
        val sr = 48_000
        val boostProc = ParametricEqProcessor()
        boostProc.snapSettings(
            snap(
                true,
                listOf(
                    band(FilterType.Peak, 1_000f, 8f, 1.0f),
                    band(FilterType.Peak, 1_100f, 6f, 1.0f),
                ),
            ),
        )
        boostProc.configure(sr, 1)
        assertTrue("Overlapping boosts must attenuate headroom, got ${boostProc.activeHeadroomDb}", boostProc.activeHeadroomDb < -12.0)

        val cutProc = ParametricEqProcessor()
        cutProc.snapSettings(snap(true, listOf(band(FilterType.Peak, 1_000f, -12f, 2.0f))))
        cutProc.configure(sr, 1)
        assertEquals(0.0, cutProc.activeHeadroomDb, 1e-9)

        val notchProc = ParametricEqProcessor()
        notchProc.snapSettings(snap(true, listOf(band(FilterType.Notch, 3_200f, 0f, 12f))))
        notchProc.configure(sr, 1)
        assertEquals(0.0, notchProc.activeHeadroomDb, 1e-9)

        val resonantLp = ParametricEqProcessor()
        resonantLp.snapSettings(snap(true, listOf(band(FilterType.LowPass, 2_000f, 0f, 12f))))
        resonantLp.configure(sr, 1)
        assertTrue("Resonant LP peak must receive headroom attenuation", resonantLp.activeHeadroomDb < -15.0)
    }

    @Test
    fun nanInfinityAndDenormalsAreGuarded() {
        val proc = ParametricEqProcessor()
        proc.snapSettings(snap(true, listOf(band(FilterType.Peak, 1_000f, 6f, 4f))))
        proc.configure(48_000, 1)

        val block = AudioBlock(1, 64)
        block.reset(64)
        block.samples[0] = Float.NaN
        block.samples[1] = Float.POSITIVE_INFINITY
        block.samples[2] = Float.NEGATIVE_INFINITY
        block.samples[3] = Float.MIN_VALUE
        block.samples[4] = 1e-40f
        for (i in 5 until 64) block.samples[i] = 0.25f

        proc.process(block)
        for (i in 0 until 64) {
            assertTrue("Non-finite sample at $i: ${block.samples[i]}", block.samples[i].isFinite())
        }
    }

    @Test
    fun flushClearsStateWhileGaplessBoundaryKeepsState() {
        val settings = snap(true, listOf(band(FilterType.Peak, 1_000f, 12f, 12f)))
        val chain = DspChain()
        chain.parametricEq.snapSettings(settings)
        chain.configure(48_000, 1)

        val impulse = AudioBlock(1, 32)
        impulse.reset(32)
        impulse.samples[0] = 1.0f
        chain.process(impulse)

        // Gapless track boundary must preserve ringing state.
        chain.onStreamBoundary()
        val afterBoundary = AudioBlock(1, 32)
        afterBoundary.reset(32)
        chain.process(afterBoundary)
        val boundaryEnergy = (0 until 32).sumOf { afterBoundary.samples[it].toDouble().pow(2) }
        assertTrue("Gapless boundary must preserve PEQ ringing state", boundaryEnergy > 1e-5)

        // Flush must clear state immediately.
        chain.flush()
        val afterFlush = AudioBlock(1, 32)
        afterFlush.reset(32)
        chain.process(afterFlush)
        for (i in 0 until 32) {
            assertEquals(0.0f, afterFlush.samples[i], 0.0f)
        }
    }

    @Test
    fun bothPlayerSinksMatchAndRebuiltSinkGetsSettingsImmediately() {
        val shared = snap(true, listOf(band(FilterType.Peak, 2_500f, -8f, 6f)))
        val procA = ParametricEqProcessor().apply { snapSettings(shared) }
        val procB = ParametricEqProcessor().apply { snapSettings(shared) }
        procA.configure(48_000, 2)
        procB.configure(48_000, 2)

        val blockA = AudioBlock(2, 256).apply {
            reset(256)
            for (i in 0 until sampleCount) samples[i] = sin(i * 0.13).toFloat() * 0.6f
        }
        val blockB = AudioBlock(2, 256).apply { copyFrom(blockA) }
        procA.process(blockA)
        procB.process(blockB)
        for (i in 0 until blockA.sampleCount) {
            assertEquals(blockA.samples[i], blockB.samples[i], 0.0f)
        }

        // Rebuilt sink starts snapped to latest settings (no fade from bypass).
        val rebuilt = ParametricEqProcessor().apply { snapSettings(shared) }
        rebuilt.configure(48_000, 2)
        val blockR = AudioBlock(2, 256).apply {
            reset(256)
            for (i in 0 until sampleCount) samples[i] = sin(i * 0.13).toFloat() * 0.6f
        }
        rebuilt.process(blockR)
        for (i in 0 until blockA.sampleCount) {
            assertEquals(blockA.samples[i], blockR.samples[i], 0.0f)
        }
    }

    @Test
    fun dspChainRunsInCanonicalOrderSpatialPeqTransitionLoudness() {
        val chain = DspChain()
        val refSpatial = SpatialAudioProcessor()
        val refPeq = ParametricEqProcessor()
        val refTransition = TransitionFilterProcessor()
        val refLoudness = LoudnessProcessor()

        val eqSnap = snap(true, listOf(band(FilterType.Peak, 1_500f, 6f, 2f)))
        chain.spatial.enabled = true; refSpatial.enabled = true
        chain.parametricEq.snapSettings(eqSnap); refPeq.snapSettings(eqSnap)
        chain.transition.setCutoffs(8_000f, 120f); refTransition.setCutoffs(8_000f, 120f)
        chain.loudness.gainFor = { 1.4f }; refLoudness.gainFor = { 1.4f }
        chain.loudness.track("t1", null); refLoudness.track("t1", null)

        chain.configure(48_000, 2)
        refSpatial.configure(48_000, 2)
        refPeq.configure(48_000, 2)
        refTransition.configure(48_000, 2)
        refLoudness.configure(48_000, 2)

        val actual = AudioBlock(2, 256).apply {
            reset(256)
            for (i in 0 until sampleCount) samples[i] = sin(i * 0.11).toFloat() * 0.8f
        }
        val expected = AudioBlock(2, 256).apply { copyFrom(actual) }

        chain.process(actual)
        refSpatial.process(expected)
        refPeq.process(expected)
        refTransition.process(expected)
        refLoudness.process(expected)

        for (i in 0 until actual.sampleCount) {
            assertEquals(
                java.lang.Float.floatToRawIntBits(expected.samples[i]),
                java.lang.Float.floatToRawIntBits(actual.samples[i]),
            )
        }
    }

    @Test
    fun peqAbsentFromDynamicsProcessingGainsButPresentInDisplayedCurveAndActivationRules() {
        val manager = JadooDspManager(createFakeDspContext())
        assertFalse(manager.currentPeqSnapshot.hasActiveBand)

        manager.setPeqEnabled(true)
        manager.setPeqBand(0, FilterBand(enabled = true, type = FilterType.Peak, frequencyHz = 3_200f, gainDb = -12f, q = 12f))

        // Master EQ off -> PEQ snapshot inactive.
        assertFalse(manager.currentPeqSnapshot.hasActiveBand)

        // Master EQ on -> PEQ active even though DynamicsProcessing is NOT attached!
        manager.setMasterEnabled(true)
        assertFalse(manager.isAttached.value)
        assertTrue(manager.currentPeqSnapshot.hasActiveBand)

        val hardwareGains = manager.computeHardwarePreEqGains()
        val displayCurve = manager.computeDisplayPreEqCurveDb()
        assertEquals(EqBands.count, hardwareGains.size)
        assertEquals(EqBands.count, displayCurve.size)
        assertTrue(
            "Displayed curve must include the -12dB PEQ notch around 3.2 kHz",
            displayCurve[11] < hardwareGains[11] - 8f,
        )
        assertTrue("Hardware PreEQ gains must NOT include PEQ", hardwareGains[11] > -5f)

        // Bit-Perfect bypass disables PEQ snapshot.
        manager.setBitPerfectBypass(true)
        assertFalse(manager.currentPeqSnapshot.hasActiveBand)
        manager.setBitPerfectBypass(false)
        assertTrue(manager.currentPeqSnapshot.hasActiveBand)
    }

    @Test
    fun zeroCopyPassthroughDisabledWhilePeqActiveOrFadingAndRestoredWhenOff() {
        val fakeSink = FakeAudioSink()
        val chain = DspChain()
        val sink = PrecisionAudioSink(
            delegate = fakeSink,
            dspChain = chain,
            enableFloatOutput = false,
            preferredOutputEncodingProvider = { PcmEncoding.PCM_16BIT },
            isBitPerfectEnabled = { true },
        )
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .setChannelCount(2)
            .setSampleRate(48_000)
            .build()
        sink.configure(format, 0, null)

        fun makeBuffer(): ByteBuffer = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(8) { putShort((1000 * (it + 1)).toShort()) }
            flip()
        }

        // Initially off: zero-copy forwards the exact ByteBuffer instance.
        val bufOff = makeBuffer()
        assertTrue(sink.handleBuffer(bufOff, 0L, 1))
        assertSame(bufOff, fakeSink.lastHandledBuffer)

        // Turn PEQ on: zero-copy must be disabled.
        chain.parametricEq.updateSettings(snap(true, listOf(band(FilterType.Peak, 1_000f, 6f, 2f))))
        val bufOn = makeBuffer()
        assertTrue(sink.handleBuffer(bufOn, 1_000L, 1))
        assertNotSame(bufOn, fakeSink.lastHandledBuffer)

        // Turn PEQ off: still fading (20 ms = 960 frames at 48 kHz), so zero-copy remains disabled.
        chain.parametricEq.updateSettings(ParametricEqSnapshot.BYPASS)
        val bufFading = makeBuffer()
        assertTrue(sink.handleBuffer(bufFading, 2_000L, 1))
        assertNotSame(bufFading, fakeSink.lastHandledBuffer)

        // Drain >20 ms so the fade completes.
        val drain = ByteBuffer.allocate(4096 * 4).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue(sink.handleBuffer(drain, 3_000L, 1))

        // Fade finished and off: zero-copy passthrough returns.
        val bufRestored = makeBuffer()
        assertTrue(sink.handleBuffer(bufRestored, 100_000L, 1))
        assertSame(bufRestored, fakeSink.lastHandledBuffer)
    }

    @Test
    fun existingPresetsAndBackupsDecodeUnchanged() {
        val legacy8 = (0 until 8).joinToString("|") { idx ->
            "Peak,${100 * (idx + 1)},${idx - 3},1.5,${idx % 2 == 0}"
        }
        val decodedLegacy = PeqBandCodec.decode(legacy8)
        assertEquals(DigitalFilterEngine.MAX_BANDS, decodedLegacy.size)
        assertEquals(100f, decodedLegacy[0].frequencyHz, 0.001f)
        assertTrue(decodedLegacy[0].enabled)
        assertFalse(decodedLegacy[8].enabled)

        val roundTrip = PeqBandCodec.decode(PeqBandCodec.encode(decodedLegacy))
        assertEquals(decodedLegacy, roundTrip)

        val state = SessionState(
            masterEnabled = true,
            peqEnabled = true,
            peqBands = PeqBandCodec.encode(decodedLegacy),
            bandGains = FloatArray(EqBands.count) { 1.5f },
        )
        val json = BackupCodec.encode(state, listOf(SavedEqPreset("Test", FloatArray(EqBands.count) { 1.0f })))
        val backup = BackupCodec.decode(json)!!
        assertEquals(state.peqEnabled, backup.sessionState.peqEnabled)
        assertEquals(state.peqBands, backup.sessionState.peqBands)
        assertEquals(1, backup.eqPresets.size)
        assertEquals("Test", backup.eqPresets[0].name)
    }

    @Test
    fun benchmarkSixteenBandsStereoAt48kAnd192k() {
        val bands16 = List(DigitalFilterEngine.MAX_BANDS) { idx ->
            val f = DigitalFilterEngine.DEFAULT_FREQUENCIES_HZ[idx]
            band(FilterType.Peak, f, if (idx % 2 == 0) 3f else -3f, 2.0f)
        }
        val settings = snap(true, bands16)
        val blockSize = 512

        for (sr in intArrayOf(48_000, 192_000)) {
            val proc = ParametricEqProcessor().apply { snapSettings(settings) }
            proc.configure(sr, 2)
            val block = AudioBlock(2, blockSize)
            val warmupFrames = sr
            val benchFrames = sr * 10 // 10 seconds of stereo audio

            val sourceSamples = FloatArray(blockSize * 2) { i ->
                (0.3 * sin(2.0 * PI * 997.0 * (i / 2) / sr) + 0.2 * sin(2.0 * PI * 3_137.0 * (i / 2) / sr)).toFloat()
            }
            var processed = 0
            while (processed < warmupFrames) {
                block.reset(blockSize)
                System.arraycopy(sourceSamples, 0, block.samples, 0, blockSize * 2)
                proc.process(block)
                processed += blockSize
            }

            processed = 0
            val startNs = System.nanoTime()
            while (processed < benchFrames) {
                val n = minOf(blockSize, benchFrames - processed)
                block.reset(n)
                System.arraycopy(sourceSamples, 0, block.samples, 0, n * 2)
                proc.process(block)
                processed += n
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
            val realTimeMs = (benchFrames.toDouble() / sr) * 1_000.0
            val sharePct = (elapsedMs / realTimeMs) * 100.0
            println("PEQ_JVM_BENCHMARK(PC_ONLY) 16-band stereo @ ${sr}Hz: ${"%.2f".format(elapsedMs)}ms for ${"%.0f".format(realTimeMs)}ms audio (${"%.3f".format(sharePct)}% of real time)")
            assertTrue(elapsedMs.isFinite() && elapsedMs >= 0.0)
        }
    }

    @Test
    fun gaplessSameFormatReconfigureThroughPrecisionAudioSinkMatchesUninterrupted() {
        val sr = 48_000
        val testFreqHz = 63.0
        val toneAmplitude = 0.25
        val blockFrames = 256
        val totalFrames = 4_096
        val reconfigureAtFrame = 2_048 // mid-cycle

        val cases = listOf(
            "Peak 60Hz Q2 +6dB" to snap(true, listOf(band(FilterType.Peak, 60f, 6f, 2f))),
            "Peak 60Hz Q2 -9dB" to snap(true, listOf(band(FilterType.Peak, 60f, -9f, 2f))),
            "LowShelf 100Hz +6dB" to snap(true, listOf(band(FilterType.LowShelf, 100f, 6f, 0.707f))),
        )

        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setPcmEncoding(C.ENCODING_PCM_FLOAT)
            .setChannelCount(2)
            .setSampleRate(sr)
            .build()

        fun runSink(settings: ParametricEqSnapshot, reconfigureMidCycle: Boolean): FloatArray {
            val captured = ArrayList<Float>(totalFrames * 2)
            val delegate = CapturingAudioSink(captured)
            val chain = DspChain()
            chain.parametricEq.snapSettings(settings)
            val sink = PrecisionAudioSink(
                delegate = delegate,
                dspChain = chain,
                enableFloatOutput = true,
                preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
                isBitPerfectEnabled = { false },
            )
            sink.configure(format, 0, null)

            var offset = 0
            while (offset < totalFrames) {
                if (reconfigureMidCycle && offset == reconfigureAtFrame) {
                    sink.configure(format, 0, null)
                }
                val n = minOf(blockFrames, totalFrames - offset)
                val buf = ByteBuffer.allocateDirect(n * 2 * 4).order(ByteOrder.nativeOrder())
                for (f in 0 until n) {
                    val s = (toneAmplitude * sin(2.0 * PI * testFreqHz * (offset + f) / sr)).toFloat()
                    buf.putFloat(s)
                    buf.putFloat(s)
                }
                buf.flip()
                assertTrue(sink.handleBuffer(buf, (offset * 1_000_000L) / sr, 1))
                offset += n
            }
            return captured.toFloatArray()
        }

        for ((label, settings) in cases) {
            val uninterrupted = runSink(settings, reconfigureMidCycle = false)
            val reconfigured = runSink(settings, reconfigureMidCycle = true)
            assertEquals(uninterrupted.size, reconfigured.size)
            var maxDiff = 0f
            for (i in uninterrupted.indices) {
                val diff = abs(uninterrupted[i] - reconfigured[i])
                if (diff > maxDiff) maxDiff = diff
            }
            assertTrue(
                "$label: same-format configure() cleared PEQ state (maxDiff=$maxDiff > 1e-6)",
                maxDiff <= 1e-6f,
            )
        }
    }

    @Test
    fun formatChangeFlushAndFallbackClearPeqState() {
        val sr = 48_000
        val peqSnap = snap(true, listOf(band(FilterType.Peak, 60f, 12f, 12f)))
        val format48Stereo = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setPcmEncoding(C.ENCODING_PCM_FLOAT)
            .setChannelCount(2)
            .setSampleRate(sr)
            .build()
        val format96Stereo = format48Stereo.buildUpon().setSampleRate(96_000).build()
        val format48Mono = format48Stereo.buildUpon().setChannelCount(1).build()
        val encodedFormat = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setChannelCount(2)
            .setSampleRate(sr)
            .build()

        fun makeSink(): Pair<PrecisionAudioSink, ArrayList<Float>> {
            val out = ArrayList<Float>()
            val chain = DspChain()
            chain.parametricEq.snapSettings(peqSnap)
            val sink = PrecisionAudioSink(
                delegate = CapturingAudioSink(out),
                dspChain = chain,
                enableFloatOutput = true,
                preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
                isBitPerfectEnabled = { false },
            )
            return sink to out
        }

        fun sendImpulse(sink: PrecisionAudioSink, channels: Int, frames: Int = 32) {
            val buf = ByteBuffer.allocateDirect(frames * channels * 4).order(ByteOrder.nativeOrder())
            for (f in 0 until frames) {
                for (ch in 0 until channels) buf.putFloat(if (f == 0) 0.5f else 0f)
            }
            buf.flip()
            sink.handleBuffer(buf, 0L, 1)
        }

        fun sendSilence(sink: PrecisionAudioSink, out: ArrayList<Float>, channels: Int, frames: Int = 64): Float {
            out.clear()
            val buf = ByteBuffer.allocateDirect(frames * channels * 4).order(ByteOrder.nativeOrder())
            buf.limit(frames * channels * 4)
            sink.handleBuffer(buf, 10_000L, 1)
            return out.maxOfOrNull { abs(it) } ?: 0f
        }

        // Changed sample rate starts with clean state.
        run {
            val (sink, out) = makeSink()
            sink.configure(format48Stereo, 0, null)
            sendImpulse(sink, 2)
            sink.configure(format96Stereo, 0, null)
            assertEquals(0f, sendSilence(sink, out, 2), 0f)
        }

        // Changed channel count starts with clean state.
        run {
            val (sink, out) = makeSink()
            sink.configure(format48Stereo, 0, null)
            sendImpulse(sink, 2)
            sink.configure(format48Mono, 0, null)
            assertEquals(0f, sendSilence(sink, out, 1), 0f)
        }

        // flush() still clears state after a same-format configure().
        run {
            val (sink, out) = makeSink()
            sink.configure(format48Stereo, 0, null)
            sendImpulse(sink, 2)
            sink.configure(format48Stereo, 0, null)
            sink.flush()
            assertEquals(0f, sendSilence(sink, out, 2), 0f)
        }

        // handleDiscontinuity() still clears state after a same-format configure().
        run {
            val (sink, out) = makeSink()
            sink.configure(format48Stereo, 0, null)
            sendImpulse(sink, 2)
            sink.configure(format48Stereo, 0, null)
            sink.handleDiscontinuity()
            assertEquals(0f, sendSilence(sink, out, 2), 0f)
        }

        // Falling back to non-precision and returning leaves no old state.
        run {
            val (sink, out) = makeSink()
            sink.configure(format48Stereo, 0, null)
            sendImpulse(sink, 2)
            sink.configure(encodedFormat, 0, null)
            assertFalse(sink.isPrecisionActive)
            sink.configure(format48Stereo, 0, null)
            assertTrue(sink.isPrecisionActive)
            assertEquals(0f, sendSilence(sink, out, 2), 0f)
        }
    }

    @Test
    fun draggingLowFrequencyPeakStaysWithin0_5DbPerCycle() {
        val sr = 48_000
        val testFreqHz = 60.0
        val framesPerCycle = sr / 60 // 800 frames per 60 Hz cycle
        val dragIntervalFrames = (sr * 20) / 1000 // 960 frames = 20 ms
        val totalFrames = sr // 1 second

        val configs = listOf(
            Triple(2f, 9f, "Q2 +9dB"),
            Triple(2f, -9f, "Q2 -9dB"),
            Triple(6f, 9f, "Q6 +9dB"),
            Triple(6f, -9f, "Q6 -9dB"),
        )

        for ((q, baseGainDb, label) in configs) {
            val proc = ParametricEqProcessor()
            proc.snapSettings(snap(true, listOf(band(FilterType.Peak, 60f, baseGainDb, q))))
            proc.configure(sr, 1)

            val block = AudioBlock(1, 128)
            var frameIdx = 0
            // Settle for 1 second first so initial steady-state level is exact.
            while (frameIdx < sr) {
                val n = minOf(128, sr - frameIdx)
                block.reset(n)
                for (i in 0 until n) {
                    block.samples[i] = (0.25 * sin(2.0 * PI * testFreqHz * (frameIdx + i) / sr)).toFloat()
                }
                proc.process(block)
                frameIdx += n
            }

            // Measure baseline one-cycle RMS.
            val baseBlock = AudioBlock(1, framesPerCycle).apply { reset(framesPerCycle) }
            for (i in 0 until framesPerCycle) {
                baseBlock.samples[i] = (0.25 * sin(2.0 * PI * testFreqHz * (frameIdx + i) / sr)).toFloat()
            }
            proc.process(baseBlock)
            val baseRms = sqrt((0 until framesPerCycle).sumOf { baseBlock.samples[it].toDouble().pow(2) } / framesPerCycle)
            val baseDb = 20.0 * log10(baseRms)
            frameIdx += framesPerCycle

            // Alternate gain by 0.25 dB every 20 ms for 1 second.
            var nextToggleFrame = frameIdx
            var step = 0
            val ring = DoubleArray(framesPerCycle)
            var ringPos = 0
            var ringCount = 0
            var sumSq = 0.0
            var maxDriftDb = 0.0
            val endFrame = frameIdx + totalFrames

            while (frameIdx < endFrame) {
                if (frameIdx >= nextToggleFrame) {
                    val g = baseGainDb + if (step % 2 == 0) 0.25f else 0f
                    proc.updateSettings(snap(true, listOf(band(FilterType.Peak, 60f, g, q))))
                    step++
                    nextToggleFrame += dragIntervalFrames
                }
                val n = minOf(128, nextToggleFrame - frameIdx, endFrame - frameIdx)
                block.reset(n)
                for (i in 0 until n) {
                    block.samples[i] = (0.25 * sin(2.0 * PI * testFreqHz * (frameIdx + i) / sr)).toFloat()
                }
                proc.process(block)
                for (i in 0 until n) {
                    val s = block.samples[i].toDouble()
                    val sq = s * s
                    if (ringCount == framesPerCycle) {
                        sumSq -= ring[ringPos]
                    } else {
                        ringCount++
                    }
                    ring[ringPos] = sq
                    sumSq += sq
                    ringPos = (ringPos + 1) % framesPerCycle
                    if (ringCount == framesPerCycle) {
                        val rms = sqrt((sumSq / framesPerCycle).coerceAtLeast(1e-24))
                        val db = 20.0 * log10(rms)
                        val drift = abs(db - baseDb)
                        if (drift > maxDriftDb) maxDriftDb = drift
                    }
                }
                frameIdx += n
            }

            println("PEQ_DRAG_SWING $label maxDriftDb=${"%.4f".format(maxDriftDb)}")
            assertTrue(
                "$label: one-cycle level drifted by ${"%.4f".format(maxDriftDb)} dB (> 0.5 dB)",
                maxDriftDb <= 0.5,
            )
        }
    }

    @Test
    fun togglingLowerBandPreservesStateOnOtherBandsByOriginalIndexAndType() {
        val sr = 48_000
        val testFreqHz = 60.0
        val framesPerCycle = sr / 60
        val block = AudioBlock(1, 256)

        // Start with only band 2 enabled (Peak 60 Hz Q6 +9 dB), band 0 disabled.
        val band0Off = band(FilterType.Peak, 1_000f, 0f, 1f, enabled = false)
        val band0On = band(FilterType.Peak, 1_000f, 0f, 1f, enabled = true)
        val band2 = band(FilterType.Peak, 60f, 9f, 6f, enabled = true)

        val proc = ParametricEqProcessor()
        proc.snapSettings(snap(true, listOf(band0Off, band(FilterType.Peak, 250f, 0f, 1f, enabled = false), band2)))
        proc.configure(sr, 1)

        var frameIdx = 0
        while (frameIdx < sr) {
            val n = minOf(256, sr - frameIdx)
            block.reset(n)
            for (i in 0 until n) block.samples[i] = (0.25 * sin(2.0 * PI * testFreqHz * (frameIdx + i) / sr)).toFloat()
            proc.process(block)
            frameIdx += n
        }

        val refBlock = AudioBlock(1, framesPerCycle).apply { reset(framesPerCycle) }
        for (i in 0 until framesPerCycle) refBlock.samples[i] = (0.25 * sin(2.0 * PI * testFreqHz * (frameIdx + i) / sr)).toFloat()
        proc.process(refBlock)
        val baseDb = 20.0 * log10(sqrt((0 until framesPerCycle).sumOf { refBlock.samples[it].toDouble().pow(2) } / framesPerCycle))
        frameIdx += framesPerCycle

        fun checkNoSwingAfterUpdate(nextSnap: ParametricEqSnapshot, label: String) {
            proc.updateSettings(nextSnap)
            val ring = DoubleArray(framesPerCycle)
            var ringPos = 0
            var ringCount = 0
            var sumSq = 0.0
            var maxDriftDb = 0.0
            val runFrames = sr / 2
            val end = frameIdx + runFrames
            while (frameIdx < end) {
                val n = minOf(128, end - frameIdx)
                block.reset(n)
                for (i in 0 until n) block.samples[i] = (0.25 * sin(2.0 * PI * testFreqHz * (frameIdx + i) / sr)).toFloat()
                proc.process(block)
                for (i in 0 until n) {
                    val s = block.samples[i].toDouble()
                    val sq = s * s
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
            assertTrue("$label: shifted band lost state (maxDriftDb=$maxDriftDb > 0.25 dB)", maxDriftDb <= 0.25)
        }

        // Enable band 0 (shifts band 2 from compact slot 0 -> slot 1).
        checkNoSwingAfterUpdate(
            snap(true, listOf(band0On, band(FilterType.Peak, 250f, 0f, 1f, enabled = false), band2)),
            "enable band 0",
        )
        // Disable band 0 again (shifts band 2 from compact slot 1 -> slot 0).
        checkNoSwingAfterUpdate(
            snap(true, listOf(band0Off, band(FilterType.Peak, 250f, 0f, 1f, enabled = false), band2)),
            "disable band 0",
        )
    }

    private class CapturingAudioSink(private val captured: ArrayList<Float>) : AudioSink {
        override fun setListener(listener: AudioSink.Listener) {}
        override fun supportsFormat(format: Format): Boolean = true
        override fun getFormatSupport(format: Format): Int = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = 0L
        override fun getAudioTrackBufferSizeUs(): Long = C.TIME_UNSET
        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {}
        override fun play() {}
        override fun handleDiscontinuity() {}
        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            val dup = buffer.duplicate().order(ByteOrder.nativeOrder())
            while (dup.remaining() >= 4) {
                captured.add(dup.float)
            }
            buffer.position(buffer.limit())
            return true
        }
        override fun playToEndOfStream() {}
        override fun isEnded(): Boolean = false
        override fun hasPendingData(): Boolean = false
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {}
        override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {}
        override fun getSkipSilenceEnabled(): Boolean = false
        override fun setAudioAttributes(audioAttributes: AudioAttributes) {}
        override fun getAudioAttributes(): AudioAttributes? = null
        override fun setAudioSessionId(audioSessionId: Int) {}
        override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) {}
        override fun setPreferredDevice(audioDeviceInfo: android.media.AudioDeviceInfo?) {}
        override fun enableTunnelingV21() {}
        override fun disableTunneling() {}
        override fun setVolume(volume: Float) {}
        override fun pause() {}
        override fun flush() {}
        override fun reset() {}
        override fun release() {}
    }

    private class FakeAudioSink : AudioSink {
        var lastHandledBuffer: ByteBuffer? = null
        override fun setListener(listener: AudioSink.Listener) {}
        override fun supportsFormat(format: Format): Boolean = true
        override fun getFormatSupport(format: Format): Int = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = 0L
        override fun getAudioTrackBufferSizeUs(): Long = C.TIME_UNSET
        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {}
        override fun play() {}
        override fun handleDiscontinuity() {}
        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            lastHandledBuffer = buffer
            buffer.position(buffer.limit())
            return true
        }
        override fun playToEndOfStream() {}
        override fun isEnded(): Boolean = false
        override fun hasPendingData(): Boolean = false
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {}
        override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {}
        override fun getSkipSilenceEnabled(): Boolean = false
        override fun setAudioAttributes(audioAttributes: AudioAttributes) {}
        override fun getAudioAttributes(): AudioAttributes? = null
        override fun setAudioSessionId(audioSessionId: Int) {}
        override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) {}
        override fun setPreferredDevice(audioDeviceInfo: android.media.AudioDeviceInfo?) {}
        override fun enableTunnelingV21() {}
        override fun disableTunneling() {}
        override fun setVolume(volume: Float) {}
        override fun pause() {}
        override fun flush() {}
        override fun reset() {}
        override fun release() {}
    }

    private fun createFakeDspContext(): Context {
        val memory = mutableMapOf<String, Any>()
        var editorProxy: SharedPreferences.Editor? = null
        editorProxy = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { _, method, args ->
            when (method.name) {
                "putBoolean" -> { memory[args[0] as String] = args[1] as Boolean; editorProxy }
                "putString" -> { memory[args[0] as String] = args[1] as String; editorProxy }
                "putInt" -> { memory[args[0] as String] = args[1] as Int; editorProxy }
                "putFloat" -> { memory[args[0] as String] = args[1] as Float; editorProxy }
                "apply", "commit" -> true
                else -> editorProxy
            }
        } as SharedPreferences.Editor

        val prefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getBoolean" -> memory[args[0] as String] as? Boolean ?: (args[1] as Boolean)
                "getString" -> memory[args[0] as String] as? String ?: (args[1] as? String)
                "getInt" -> memory[args[0] as String] as? Int ?: (args[1] as Int)
                "getFloat" -> memory[args[0] as String] as? Float ?: (args[1] as Float)
                "edit" -> editorProxy
                else -> null
            }
        } as SharedPreferences

        return object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }
}
