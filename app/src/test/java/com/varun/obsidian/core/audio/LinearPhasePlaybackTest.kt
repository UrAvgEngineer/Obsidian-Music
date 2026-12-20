package com.varun.obsidian.core.audio

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine
import com.varun.obsidian.core.audio.dsp.DspEngine
import com.varun.obsidian.core.audio.dsp.JadooDspManager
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
import kotlin.math.sin
import kotlin.math.sqrt

@androidx.annotation.OptIn(UnstableApi::class)
class LinearPhasePlaybackTest {

    @Before
    @After
    fun resetDspState() {
        DspEngine.latestAttachedState = null
        DspEngine.lastDetachReason = null
    }

    private data class CapturedChunk(
        val sampleRate: Int,
        val timeUs: Long,
        val frames: FloatArray,
    )

    private class RecordingAudioSink(
        var maxBytesPerCall: Int = Int.MAX_VALUE,
        var rejectNextCalls: Int = 0,
        var reportedPositionUs: Long = 0L,
        var throwOnConfigureRate: Int = -1,
    ) : AudioSink {
        var currentSampleRate: Int = 0
        var eosCalls: Int = 0
        val chunks = ArrayList<CapturedChunk>()
        val configureHistory = ArrayList<Int>()
        var lastBufferRef: ByteBuffer? = null

        override fun setListener(listener: AudioSink.Listener) {}
        override fun supportsFormat(format: Format): Boolean = true
        override fun getFormatSupport(format: Format): Int = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = reportedPositionUs
        override fun getAudioTrackBufferSizeUs(): Long = C.TIME_UNSET
        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
            if (inputFormat.sampleRate == throwOnConfigureRate) {
                throw AudioSink.ConfigurationException("Simulated failure", inputFormat)
            }
            currentSampleRate = inputFormat.sampleRate
            configureHistory.add(inputFormat.sampleRate)
        }
        override fun play() {}
        override fun handleDiscontinuity() {}
        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            lastBufferRef = buffer
            if (rejectNextCalls > 0) {
                rejectNextCalls--
                return false
            }
            val take = minOf(buffer.remaining(), maxBytesPerCall)
            val alignedTake = take - (take % 4)
            if (alignedTake <= 0) return !buffer.hasRemaining()
            val dup = buffer.duplicate().order(ByteOrder.nativeOrder())
            dup.limit(dup.position() + alignedTake)
            val samples = FloatArray(alignedTake / 4)
            for (i in samples.indices) samples[i] = dup.float
            chunks.add(CapturedChunk(currentSampleRate, presentationTimeUs, samples))
            buffer.position(buffer.position() + alignedTake)
            return !buffer.hasRemaining()
        }
        override fun playToEndOfStream() {
            eosCalls++
        }
        override fun isEnded(): Boolean = eosCalls > 0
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

        fun allSamplesForRate(rate: Int): FloatArray {
            val total = chunks.filter { it.sampleRate == rate }.sumOf { it.frames.size }
            val out = FloatArray(total)
            var off = 0
            for (c in chunks) {
                if (c.sampleRate != rate) continue
                System.arraycopy(c.frames, 0, out, off, c.frames.size)
                off += c.frames.size
            }
            return out
        }
    }

    private fun floatFormat(sampleRate: Int, channels: Int = 1): Format = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setPcmEncoding(C.ENCODING_PCM_FLOAT)
        .setChannelCount(channels)
        .setSampleRate(sampleRate)
        .build()

    private fun feedFloatBuffer(sink: PrecisionAudioSink, samples: FloatArray, timeUs: Long, accessUnits: Int = 1) {
        val buf = ByteBuffer.allocateDirect(samples.size * 4).order(ByteOrder.nativeOrder())
        for (s in samples) buf.putFloat(s)
        buf.flip()
        var guard = 0
        while (!sink.handleBuffer(buf, timeUs, accessUnits)) {
            guard++
            assertTrue("handleBuffer stalled forever", guard < 200)
        }
    }

    private fun drainEos(sink: PrecisionAudioSink) {
        var guard = 0
        while (guard < 200) {
            sink.playToEndOfStream()
            if (sink.isEnded()) return
            guard++
        }
        assertTrue("EOS did not complete within 200 calls", sink.isEnded())
    }

    private fun makeSnap(vararg bands: ParametricEqBand) =
        ParametricEqSnapshot.of(true, bands.toList())

    @Test
    fun impulseTimestampAlignedWithinOneSampleAcrossRatesAndQualities() {
        val sampleRates = intArrayOf(44_100, 48_000, 192_000)
        val inputTimeUs = 500_000L
        val impulseOffsetFrames = 321

        for (sr in sampleRates) {
            for (quality in LinearPhaseQuality.entries) {
                val kernel = LinearPhaseFirDesigner.identity(sr, quality)
                val delegate = RecordingAudioSink()
                val chain = DspChain(linearEq = PartitionedConvolver(quality))
                val sink = PrecisionAudioSink(
                    delegate = delegate,
                    dspChain = chain,
                    enableFloatOutput = true,
                    preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
                    phaseModeProvider = { PeqPhaseMode.LINEAR },
                    linearKernelProvider = { _, _ -> kernel },
                )
                sink.configure(floatFormat(sr, 1), 0, null)

                val input = FloatArray(2_048)
                input[impulseOffsetFrames] = 0.75f
                feedFloatBuffer(sink, input, inputTimeUs)
                drainEos(sink)

                val expectedTimeUs = inputTimeUs + Util.sampleCountToDurationUs(impulseOffsetFrames.toLong(), sr)
                var peakTimeUs = -1L
                var peakVal = 0f
                for (chunk in delegate.chunks) {
                    for (i in chunk.frames.indices) {
                        val v = abs(chunk.frames[i])
                        if (v > peakVal) {
                            peakVal = v
                            peakTimeUs = chunk.timeUs + Util.sampleCountToDurationUs(i.toLong(), sr)
                        }
                    }
                }
                val oneSampleUs = maxOf(1L, 1_000_000L / sr)
                assertTrue(
                    "sr=$sr $quality: expected peak at ${expectedTimeUs}us got ${peakTimeUs}us (val=$peakVal)",
                    abs(peakTimeUs - expectedTimeUs) <= oneSampleUs,
                )
            }
        }
    }

    @Test
    fun frameCountsMatchOverFullAndShortTracks() {
        val sr = 48_000
        val quality = LinearPhaseQuality.EFFICIENT
        val kernel = LinearPhaseFirDesigner.design(
            makeSnap(ParametricEqBand(true, DigitalFilterEngine.FilterType.Peak, 1_000f, 3f, 2f)),
            sr,
            quality,
        )
        for (totalFrames in intArrayOf(17, 100, kernel.length - 10, kernel.length * 2 + 37)) {
            val delegate = RecordingAudioSink()
            val chain = DspChain(linearEq = PartitionedConvolver(quality))
            val sink = PrecisionAudioSink(
                delegate = delegate,
                dspChain = chain,
                enableFloatOutput = true,
                preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
                phaseModeProvider = { PeqPhaseMode.LINEAR },
                linearKernelProvider = { _, _ -> kernel },
            )
            sink.configure(floatFormat(sr, 1), 0, null)
            val input = FloatArray(totalFrames) { i -> (0.25 * sin(2.0 * PI * 1_000.0 * i / sr)).toFloat() }
            feedFloatBuffer(sink, input, 0L)
            drainEos(sink)
            val out = delegate.allSamplesForRate(sr)
            assertEquals("Frame count mismatch for track length $totalFrames", totalFrames, out.size)
        }
    }

    @Test
    fun tailDrainHandlesBackpressureDrainsTailOnceAndForwardsAllEosCalls() {
        val sr = 48_000
        val quality = LinearPhaseQuality.EFFICIENT
        val kernel = LinearPhaseFirDesigner.identity(sr, quality)
        val delegate = RecordingAudioSink(maxBytesPerCall = 1024, rejectNextCalls = 2)
        val chain = DspChain(linearEq = PartitionedConvolver(quality))
        val sink = PrecisionAudioSink(
            delegate = delegate,
            dspChain = chain,
            enableFloatOutput = true,
            preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
            phaseModeProvider = { PeqPhaseMode.LINEAR },
            linearQualityProvider = { quality },
            linearKernelProvider = { _, _ -> kernel },
        )
        sink.configure(floatFormat(sr, 1), 0, null)

        val totalFrames = 5_000
        feedFloatBuffer(sink, FloatArray(totalFrames) { 0.25f }, 0L)

        // First call cannot finish tail drain because of backpressure.
        sink.playToEndOfStream()
        assertFalse(sink.isEnded())
        assertTrue(sink.hasPendingData())
        assertEquals(0, delegate.eosCalls)

        // Repeated calls finish draining our tail once and reach ended.
        drainEos(sink)
        assertEquals(1, delegate.eosCalls)
        assertEquals(totalFrames, delegate.allSamplesForRate(sr).size)

        // Subsequent playToEndOfStream() calls MUST forward to delegate (without re-draining our tail).
        sink.playToEndOfStream()
        sink.playToEndOfStream()
        assertEquals(3, delegate.eosCalls)
        assertEquals(totalFrames, delegate.allSamplesForRate(sr).size)
    }

    @Test
    fun gaplessSameFormatMatchesUninterruptedWithin1eMinus6() {
        val sr = 48_000
        val quality = LinearPhaseQuality.EFFICIENT
        val kernel = LinearPhaseFirDesigner.design(
            makeSnap(ParametricEqBand(true, DigitalFilterEngine.FilterType.Peak, 60f, 6f, 2f)),
            sr,
            quality,
        )
        val total = 8_000
        val signal = FloatArray(total) { i -> (0.25 * sin(2.0 * PI * 63.0 * i / sr)).toFloat() }

        fun run(splitAt: Int?): FloatArray {
            val delegate = RecordingAudioSink()
            val chain = DspChain(linearEq = PartitionedConvolver(quality))
            val sink = PrecisionAudioSink(
                delegate = delegate,
                dspChain = chain,
                enableFloatOutput = true,
                preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
                phaseModeProvider = { PeqPhaseMode.LINEAR },
                linearKernelProvider = { _, _ -> kernel },
            )
            val fmt = floatFormat(sr, 1)
            sink.configure(fmt, 0, null)
            if (splitAt == null) {
                feedFloatBuffer(sink, signal, 0L)
            } else {
                feedFloatBuffer(sink, signal.copyOfRange(0, splitAt), 0L)
                sink.setOutputStreamOffsetUs(Util.sampleCountToDurationUs(splitAt.toLong(), sr))
                sink.configure(fmt, 0, null)
                feedFloatBuffer(sink, signal.copyOfRange(splitAt, total), Util.sampleCountToDurationUs(splitAt.toLong(), sr))
            }
            drainEos(sink)
            return delegate.allSamplesForRate(sr)
        }

        val uninterrupted = run(null)
        val gapless = run(4_000)
        assertEquals(uninterrupted.size, gapless.size)
        var maxDiff = 0f
        for (i in uninterrupted.indices) {
            val d = abs(uninterrupted[i] - gapless[i])
            if (d > maxDiff) maxDiff = d
        }
        assertTrue("Gapless diff=$maxDiff > 1e-6", maxDiff <= 1e-6f)
    }

    @Test
    fun sampleRateChange44kTo48kDrainsOldTailInOldFormatThenStartsNewWithEqActive() {
        val quality = LinearPhaseQuality.EFFICIENT
        val eq = makeSnap(ParametricEqBand(true, DigitalFilterEngine.FilterType.Peak, 1_000f, -9f, 2f))
        val k44 = LinearPhaseFirDesigner.design(eq, 44_100, quality)
        val k48 = LinearPhaseFirDesigner.design(eq, 48_000, quality)
        val delegate = RecordingAudioSink()
        val chain = DspChain(linearEq = PartitionedConvolver(quality))
        val sink = PrecisionAudioSink(
            delegate = delegate,
            dspChain = chain,
            enableFloatOutput = true,
            preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
            phaseModeProvider = { PeqPhaseMode.LINEAR },
            linearKernelProvider = { sr, _ -> if (sr == 44_100) k44 else k48 },
        )

        val frames44 = 6_000
        val frames48 = 12_000
        sink.configure(floatFormat(44_100, 1), 0, null)
        feedFloatBuffer(sink, FloatArray(frames44) { i -> (0.25 * sin(2.0 * PI * 1_000.0 * i / 44_100)).toFloat() }, 0L)

        // Different format configure holds reconfigure until 44.1 kHz tail finishes draining.
        sink.configure(floatFormat(48_000, 1), 0, null)
        assertEquals(listOf(44_100), delegate.configureHistory)

        feedFloatBuffer(sink, FloatArray(frames48) { i -> (0.25 * sin(2.0 * PI * 1_000.0 * i / 48_000)).toFloat() }, 0L)
        drainEos(sink)

        assertEquals(listOf(44_100, 48_000), delegate.configureHistory)
        val out44 = delegate.allSamplesForRate(44_100)
        val out48 = delegate.allSamplesForRate(48_000)
        assertEquals(frames44, out44.size)
        assertEquals(frames48, out48.size)

        // Verify 48 kHz stream started with EQ active (-9 dB at 1 kHz).
        val tail48 = out48.copyOfRange(frames48 - 4_800, frames48)
        val rms48 = sqrt(tail48.sumOf { it.toDouble() * it.toDouble() } / tail48.size)
        val inRms = 0.25 / sqrt(2.0)
        assertEquals(-9.0, 20.0 * log10(rms48 / inRms), 0.15)
    }

    @Test
    fun seekAndFlushDropTailPendingReconfigureAndOldAudio() {
        val sr = 48_000
        val quality = LinearPhaseQuality.EFFICIENT
        val kernel = LinearPhaseFirDesigner.identity(sr, quality)
        val delegate = RecordingAudioSink()
        val chain = DspChain(linearEq = PartitionedConvolver(quality))
        val sink = PrecisionAudioSink(
            delegate = delegate,
            dspChain = chain,
            enableFloatOutput = true,
            preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
            phaseModeProvider = { PeqPhaseMode.LINEAR },
            linearKernelProvider = { _, _ -> kernel },
        )
        sink.configure(floatFormat(sr, 1), 0, null)
        feedFloatBuffer(sink, FloatArray(1_000) { 0.8f }, 0L) // still inside trimming window
        sink.configure(floatFormat(44_100, 1), 0, null) // pending reconfigure + tail drain

        // Flush / seek drops everything immediately.
        sink.flush()
        assertFalse(sink.hasPendingData())
        delegate.chunks.clear()
        sink.configure(floatFormat(sr, 1), 0, null)
        feedFloatBuffer(sink, FloatArray(6_000) { 0f }, 100_000L)
        drainEos(sink)
        val out = delegate.allSamplesForRate(sr)
        for (s in out) assertEquals(0f, s, 0f)
    }

    @Test
    fun loudnessGainSwitchesAtExactTrackBoundaryInsideLatencyWindow() {
        val sr = 48_000
        val quality = LinearPhaseQuality.EFFICIENT
        val kernel = LinearPhaseFirDesigner.identity(sr, quality)
        val delegate = RecordingAudioSink()
        val chain = DspChain(linearEq = PartitionedConvolver(quality))
        val gains = mapOf("t1" to 0.5f, "t2" to 1.0f, "t3" to 0.25f)
        chain.loudness.gainFor = { id -> gains[id] ?: 1f }
        chain.loudness.track("t1", "t2")

        val sink = PrecisionAudioSink(
            delegate = delegate,
            dspChain = chain,
            enableFloatOutput = true,
            preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
            phaseModeProvider = { PeqPhaseMode.LINEAR },
            linearKernelProvider = { _, _ -> kernel },
        )
        val fmt = floatFormat(sr, 1)
        sink.configure(fmt, 0, null)

        // All 3 tracks fit inside a single 3071-frame latency window.
        val n1 = 500
        val n2 = 700
        val n3 = 800
        feedFloatBuffer(sink, FloatArray(n1) { 0.4f }, 0L)
        sink.setOutputStreamOffsetUs(100_000L)
        feedFloatBuffer(sink, FloatArray(n2) { 0.4f }, 100_000L)
        chain.loudness.nextMediaId = "t3"
        // Update track 2->3 boundary after track 2 queued:
        sink.setOutputStreamOffsetUs(200_000L)
        feedFloatBuffer(sink, FloatArray(n3) { 0.4f }, 200_000L)
        drainEos(sink)

        val out = delegate.allSamplesForRate(sr)
        assertEquals(n1 + n2 + n3, out.size)
        // Last frame of t1 (0.2), first frame of t2 (0.4), last frame of t2 (0.4), first frame of t3 (0.1)
        assertEquals(0.2f, out[n1 - 1], 0.02f)
        assertEquals(0.4f, out[n1], 0.02f)
        assertEquals(0.4f, out[n1 + n2 - 1], 0.02f)
        assertEquals(0.1f, out[n1 + n2], 0.02f)
    }

    @Test
    fun slowKernelHoldsInputThenFallsBackToMinimumPhaseAfterOneSecond() {
        val sr = 48_000
        val quality = LinearPhaseQuality.EFFICIENT
        var fakeNowNs = 1_000_000L
        val delegate = RecordingAudioSink()
        val chain = DspChain(linearEq = PartitionedConvolver(quality))
        chain.parametricEq.snapSettings(
            makeSnap(ParametricEqBand(true, DigitalFilterEngine.FilterType.Peak, 1_000f, -6f, 2f)),
        )
        val sink = PrecisionAudioSink(
            delegate = delegate,
            dspChain = chain,
            enableFloatOutput = true,
            preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
            phaseModeProvider = { PeqPhaseMode.LINEAR },
            linearKernelProvider = { _, _ -> null }, // kernel never ready
            monotonicClockNs = { fakeNowNs },
        )
        sink.configure(floatFormat(sr, 1), 0, null)

        val buf = ByteBuffer.allocateDirect(256 * 4).order(ByteOrder.nativeOrder()).apply {
            repeat(256) { putFloat(0.25f) }
            flip()
        }
        // Before 1s: input held with backpressure, zero bytes sent to delegate.
        assertFalse(sink.handleBuffer(buf, 0L, 1))
        assertTrue(delegate.chunks.isEmpty())

        fakeNowNs += 900_000_000L
        assertFalse(sink.handleBuffer(buf, 0L, 1))
        assertTrue(delegate.chunks.isEmpty())

        // At 1s: falls back to Minimum-phase EQ and emits audio.
        fakeNowNs += 200_000_000L
        assertTrue(sink.handleBuffer(buf, 0L, 1))
        assertFalse(delegate.chunks.isEmpty())
    }

    @Test
    fun leadUsReflectsOutputAudioOnlyAndLinearSettingsPersistSafely() {
        val sr = 48_000
        val quality = LinearPhaseQuality.EFFICIENT
        val kernel = LinearPhaseFirDesigner.identity(sr, quality)
        val delegate = RecordingAudioSink(reportedPositionUs = 10_000L)
        val chain = DspChain(linearEq = PartitionedConvolver(quality))
        val sink = PrecisionAudioSink(
            delegate = delegate,
            dspChain = chain,
            enableFloatOutput = true,
            preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
            phaseModeProvider = { PeqPhaseMode.LINEAR },
            linearKernelProvider = { _, _ -> kernel },
        )
        sink.configure(floatFormat(sr, 1), 0, null)

        // Feed fewer frames than latencyFrames -> nothing emitted yet -> leadUs must be 0.
        feedFloatBuffer(sink, FloatArray(1_000) { 0.1f }, 0L)
        sink.getCurrentPositionUs(false)
        assertEquals(0L, chain.transition.leadUs)

        // Feed past latencyFrames -> leadUs advances based on emitted audio timestamp only.
        feedFloatBuffer(sink, FloatArray(4_000) { 0.1f }, Util.sampleCountToDurationUs(1_000L, sr))
        sink.getCurrentPositionUs(false)
        assertTrue("Expected positive leadUs after audio emitted", chain.transition.leadUs > 0L)

        // Settings default and invalid stored value fallback.
        val memory = mutableMapOf<String, Any>(
            "peq_phase_mode" to "INVALID_MODE",
            "peq_linear_quality" to "INVALID_QUALITY",
        )
        val mgr = JadooDspManager(createFakeDspContext(memory))
        assertEquals(PeqPhaseMode.MINIMUM, mgr.peqPhaseMode.value)
        assertEquals(LinearPhaseQuality.BALANCED, mgr.peqLinearQuality.value)
        mgr.setPeqPhaseMode(PeqPhaseMode.LINEAR)
        mgr.setPeqLinearQuality(LinearPhaseQuality.PRECISE)
        assertEquals(PeqPhaseMode.LINEAR, mgr.peqPhaseMode.value)
        assertEquals(LinearPhaseQuality.PRECISE, mgr.peqLinearQuality.value)
        mgr.linearKernelManager.shutdown()
    }

    @Test
    fun zeroCopyStaysOffWhileConvolverHoldsAudioAndBitPerfectBypassesLinear() {
        val sr = 48_000
        val quality = LinearPhaseQuality.EFFICIENT
        val kernel = LinearPhaseFirDesigner.identity(sr, quality)
        var bitPerfect = false
        val delegate = RecordingAudioSink()
        val chain = DspChain(linearEq = PartitionedConvolver(quality))
        val sink = PrecisionAudioSink(
            delegate = delegate,
            dspChain = chain,
            enableFloatOutput = true,
            preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
            isBitPerfectEnabled = { bitPerfect },
            phaseModeProvider = { PeqPhaseMode.LINEAR },
            linearKernelProvider = { _, _ -> kernel },
        )
        sink.configure(floatFormat(sr, 1), 0, null)

        val buf1 = ByteBuffer.allocateDirect(512 * 4).order(ByteOrder.nativeOrder()).apply {
            repeat(512) { putFloat(0.25f) }
            flip()
        }
        assertTrue(sink.handleBuffer(buf1, 0L, 1))
        // Even if Bit-Perfect turns on while convolver holds buffered audio, zero-copy stays off.
        bitPerfect = true
        val buf2 = ByteBuffer.allocateDirect(64 * 4).order(ByteOrder.nativeOrder()).apply {
            repeat(64) { putFloat(0.25f) }
            flip()
        }
        assertTrue(sink.handleBuffer(buf2, 10_000L, 1))
        assertNotSame(buf2, delegate.lastBufferRef)

        // After flush + reconfigure in Bit-Perfect mode, zero-copy passes straight through.
        sink.flush()
        sink.configure(floatFormat(sr, 1), 0, null)
        val buf3 = ByteBuffer.allocateDirect(64 * 4).order(ByteOrder.nativeOrder()).apply {
            repeat(64) { putFloat(0.25f) }
            flip()
        }
        assertTrue(sink.handleBuffer(buf3, 20_000L, 1))
        assertSame(buf3, delegate.lastBufferRef)
    }

    private fun createFakeDspContext(memory: MutableMap<String, Any> = mutableMapOf()): Context {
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
