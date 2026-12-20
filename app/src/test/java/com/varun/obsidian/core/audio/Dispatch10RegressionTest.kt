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
import com.varun.obsidian.core.audio.dsp.DspRouteContext
import com.varun.obsidian.core.audio.dsp.JadooDspManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

@androidx.annotation.OptIn(UnstableApi::class)
class Dispatch10RegressionTest {

    @Before
    @After
    fun resetDspState() {
        DspEngine.latestAttachedState = null
        DspEngine.lastDetachReason = null
    }

    private data class ConfigEvent(
        val atFrame: Int,
        val format: Format,
    )

    private data class ChunkEvent(
        val sampleRate: Int,
        val timeUs: Long,
        val frames: FloatArray,
    )

    private class FakeDelegateSink(
        var eosCallsNeeded: Int = 1,
        var maxBytesPerCall: Int = Int.MAX_VALUE,
        var rejectNextCalls: Int = 0,
        var throwOnConfigureRate: Int = -1,
    ) : AudioSink {
        var currentSampleRate: Int = 0
        var eosCalls: Int = 0
        var totalFramesAccepted: Int = 0
        val chunks = ArrayList<ChunkEvent>()
        val configEvents = ArrayList<ConfigEvent>()

        override fun setListener(listener: AudioSink.Listener) {}
        override fun supportsFormat(format: Format): Boolean = true
        override fun getFormatSupport(format: Format): Int = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = 0L
        override fun getAudioTrackBufferSizeUs(): Long = C.TIME_UNSET
        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
            if (inputFormat.sampleRate == throwOnConfigureRate) {
                throw AudioSink.ConfigurationException("Simulated deferred failure", inputFormat)
            }
            currentSampleRate = inputFormat.sampleRate
            configEvents.add(ConfigEvent(totalFramesAccepted, inputFormat))
        }
        override fun play() {}
        override fun handleDiscontinuity() {}
        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            if (rejectNextCalls > 0) {
                rejectNextCalls--
                return false
            }
            val take = minOf(buffer.remaining(), maxBytesPerCall)
            val aligned = take - (take % 4)
            if (aligned <= 0) return !buffer.hasRemaining()
            val dup = buffer.duplicate().order(ByteOrder.nativeOrder())
            dup.limit(dup.position() + aligned)
            val samples = FloatArray(aligned / 4)
            for (i in samples.indices) samples[i] = dup.float
            chunks.add(ChunkEvent(currentSampleRate, presentationTimeUs, samples))
            totalFramesAccepted += samples.size
            buffer.position(buffer.position() + aligned)
            return !buffer.hasRemaining()
        }
        override fun playToEndOfStream() {
            eosCalls++
        }
        override fun isEnded(): Boolean = eosCalls >= eosCallsNeeded
        override fun hasPendingData(): Boolean = eosCalls in 1 until eosCallsNeeded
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

    private fun floatFormat(
        sampleRate: Int,
        channels: Int = 1,
        encoderDelay: Int = 0,
        encoderPadding: Int = 0,
    ): Format = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setPcmEncoding(C.ENCODING_PCM_FLOAT)
        .setChannelCount(channels)
        .setSampleRate(sampleRate)
        .setEncoderDelay(encoderDelay)
        .setEncoderPadding(encoderPadding)
        .build()

    private fun feedFloat(sink: PrecisionAudioSink, samples: FloatArray, timeUs: Long) {
        val buf = ByteBuffer.allocateDirect(samples.size * 4).order(ByteOrder.nativeOrder())
        for (s in samples) buf.putFloat(s)
        buf.flip()
        var guard = 0
        while (!sink.handleBuffer(buf, timeUs, 1)) {
            guard++
            assertTrue("handleBuffer stalled", guard < 500)
        }
    }

    private fun drainEos(sink: PrecisionAudioSink, maxCalls: Int = 400) {
        var guard = 0
        while (!sink.isEnded() && guard < maxCalls) {
            sink.playToEndOfStream()
            guard++
        }
        assertTrue("EOS did not complete within $maxCalls calls", sink.isEnded())
    }

    private fun makeSnap(freqHz: Float, gainDb: Float, q: Float = 2f) =
        ParametricEqSnapshot.of(
            enabled = true,
            bands = listOf(ParametricEqBand(true, DigitalFilterEngine.FilterType.Peak, freqHz, gainDb, q)),
        )

    private fun createFakeContext(memory: MutableMap<String, Any> = mutableMapOf()): Context {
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

    // Bug 1: EOS needing 3 delegate calls, in both Minimum and Linear modes.
    @Test
    fun eosForwardedAcrossMultipleDelegateCallsInBothModes() {
        for (mode in PeqPhaseMode.entries) {
            val sr = 48_000
            val quality = LinearPhaseQuality.EFFICIENT
            val kernel = LinearPhaseFirDesigner.identity(sr, quality)
            val delegate = FakeDelegateSink(eosCallsNeeded = 3, maxBytesPerCall = 1024, rejectNextCalls = 1)
            val chain = DspChain(linearEq = PartitionedConvolver(quality))
            val sink = PrecisionAudioSink(
                delegate = delegate,
                dspChain = chain,
                enableFloatOutput = true,
                preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
                phaseModeProvider = { mode },
                linearQualityProvider = { quality },
                linearKernelProvider = { _, _ -> kernel },
            )
            sink.configure(floatFormat(sr), 0, null)
            val frames = 2_000
            feedFloat(sink, FloatArray(frames) { 0.25f }, 0L)

            drainEos(sink, maxCalls = 30)
            assertTrue("Mode $mode: expected >=3 delegate EOS calls, got ${delegate.eosCalls}", delegate.eosCalls >= 3)
            assertEquals("Mode $mode: frame mismatch", frames, delegate.allSamplesForRate(sr).size)
        }
    }

    // Bug 2: Kernel delayed 3s after Linear has started -> never hold input, stay Linear.
    @Test
    fun missingKernelAfterLinearStartedNeverHoldsInputOrFallsBack() {
        val sr = 48_000
        val quality = LinearPhaseQuality.EFFICIENT
        val initialKernel = LinearPhaseFirDesigner.design(makeSnap(1_000f, -9f), sr, quality)
        var kernelAvailable: LinearPhaseKernel? = initialKernel
        var nowNs = 0L // exercises explicit boolean waiting flag with clock == 0L
        val delegate = FakeDelegateSink()
        val chain = DspChain(linearEq = PartitionedConvolver(quality))
        val sink = PrecisionAudioSink(
            delegate = delegate,
            dspChain = chain,
            enableFloatOutput = true,
            preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
            phaseModeProvider = { PeqPhaseMode.LINEAR },
            linearQualityProvider = { quality },
            linearKernelProvider = { _, _ -> kernelAvailable },
            monotonicClockNs = { nowNs },
        )
        sink.configure(floatFormat(sr), 0, null)

        val firstFrames = 1_024
        val buf1 = ByteBuffer.allocateDirect(firstFrames * 4).order(ByteOrder.nativeOrder()).apply {
            for (i in 0 until firstFrames) putFloat((0.25 * sin(2.0 * PI * 1_000.0 * i / sr)).toFloat())
            flip()
        }
        assertTrue(sink.handleBuffer(buf1, 0L, 1))

        // Kernel disappears for 3 full seconds after linear stream already started.
        kernelAvailable = null
        val secondFrames = 2_048
        for (i in 0 until 3) {
            nowNs += 1_000_000_000L
            val base = firstFrames + i * secondFrames
            val buf = ByteBuffer.allocateDirect(secondFrames * 4).order(ByteOrder.nativeOrder()).apply {
                for (f in 0 until secondFrames) putFloat((0.25 * sin(2.0 * PI * 1_000.0 * (base + f) / sr)).toFloat())
                flip()
            }
            assertTrue(
                "Input held at +${i + 1}s after linear started",
                sink.handleBuffer(buf, base * 1_000_000L / sr, 1),
            )
        }

        drainEos(sink)
        val expected = firstFrames + 3 * secondFrames
        val out = delegate.allSamplesForRate(sr)
        assertEquals("Frames in != frames out", expected, out.size)
        // Verify audio remained EQ'd by the linear kernel (-9 dB at 1 kHz), not bypassed to Minimum.
        val tail = out.copyOfRange(expected - 2_048, expected)
        val rms = sqrt(tail.sumOf { it.toDouble() * it.toDouble() } / tail.size)
        val inRms = 0.25 / sqrt(2.0)
        assertEquals(-9.0, 20.0 * log10(rms / inRms), 0.25)
    }

    // Bug 3: 5s continuous drag still delivers intermediate kernels in order, last setting wins.
    @Test
    fun continuous5sDragDeliversIntermediateKernelsAndEndsOnLatest() {
        val sr = 48_000
        val quality = LinearPhaseQuality.BALANCED
        val deliveredGains = Collections.synchronizedList(mutableListOf<Double>())
        val deliveredCount = AtomicInteger(0)
        val manager = LinearPhaseKernelManager(
            settleDelayMs = 200L,
            onKernelReady = { rate, _, kernel ->
                if (rate == sr) {
                    val taps = kernel.copyTaps()
                    val mag1k = LinearPhaseFirDesigner.evaluateSymmetricFirMagnitude(taps, 1_000.0, sr.toDouble()) / kernel.headroomGain
                    val db = 20.0 * log10(mag1k.coerceAtLeast(1e-12))
                    deliveredGains.add(db)
                    deliveredCount.incrementAndGet()
                }
            },
        )
        try {
            val endAtMs = System.currentTimeMillis() + 5_000L
            var step = 0
            while (System.currentTimeMillis() < endAtMs) {
                step++
                val progress = ((System.currentTimeMillis() - (endAtMs - 5_000L)).coerceIn(0L, 5_000L)) / 5_000f
                val gain = progress * 6f
                manager.requestKernels(makeSnap(1_000f, gain), sr, quality, isDrag = true)
                Thread.sleep(20L)
            }
            // Final explicit drag endpoint at +6 dB.
            manager.requestKernels(makeSnap(1_000f, 6f), sr, quality, isDrag = true)
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                val last = deliveredGains.lastOrNull()
                if (last != null && abs(last - 6.0) < 0.05) break
                Thread.sleep(25L)
            }
            assertTrue("Expected intermediate kernels during 5s drag, got ${deliveredCount.get()}", deliveredCount.get() >= 5)
            assertEquals("Latest gain must win", 6.0, deliveredGains.last(), 0.05)
            for (i in 1 until deliveredGains.size) {
                assertTrue(
                    "Out-of-order kernel: ${deliveredGains[i]} after ${deliveredGains[i - 1]}",
                    deliveredGains[i] + 0.05 >= deliveredGains[i - 1],
                )
            }
        } finally {
            manager.shutdown()
        }
    }

    // Bug 4: Switching Linear -> Minimum, and quality change, before rebuild latches per stream with no lost frames.
    @Test
    fun modeAndQualitySwitchBeforeRebuildStayLatchedWithNoLostFrames() {
        val sr = 48_000
        val initialQuality = LinearPhaseQuality.EFFICIENT
        val kernelEff = LinearPhaseFirDesigner.design(makeSnap(1_000f, -9f), sr, initialQuality)
        val requestedQualities = mutableListOf<LinearPhaseQuality>()
        var mode = PeqPhaseMode.LINEAR
        var quality = initialQuality
        val delegate = FakeDelegateSink()
        val chain = DspChain(linearEq = PartitionedConvolver(initialQuality))
        val sink = PrecisionAudioSink(
            delegate = delegate,
            dspChain = chain,
            enableFloatOutput = true,
            preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
            phaseModeProvider = { mode },
            linearQualityProvider = { quality },
            linearKernelProvider = { _, q ->
                requestedQualities.add(q)
                if (q == initialQuality) kernelEff else null
            },
        )
        sink.configure(floatFormat(sr), 0, null)
        val n1 = 1_500
        val n2 = 4_500
        feedFloat(sink, FloatArray(n1) { i -> (0.25 * sin(2.0 * PI * 1_000.0 * i / sr)).toFloat() }, 0L)
        // Flip BOTH mode and quality before any rebuild arrives.
        mode = PeqPhaseMode.MINIMUM
        quality = LinearPhaseQuality.PRECISE
        feedFloat(sink, FloatArray(n2) { i -> (0.25 * sin(2.0 * PI * 1_000.0 * (n1 + i) / sr)).toFloat() }, Util.sampleCountToDurationUs(n1.toLong(), sr))
        drainEos(sink)

        val out = delegate.allSamplesForRate(sr)
        assertEquals("Frames lost on mid-stream mode/quality switch", n1 + n2, out.size)
        assertTrue("Kernel lookup must stay on latched quality", requestedQualities.all { it == initialQuality })
        // Output stayed on latched Linear kernel (-9 dB at 1 kHz).
        val tail = out.copyOfRange(out.size - 2_048, out.size)
        val rms = sqrt(tail.sumOf { it.toDouble() * it.toDouble() } / tail.size)
        assertEquals(-9.0, 20.0 * log10(rms / (0.25 / sqrt(2.0))), 0.25)
    }

    // Bug 5: 44.1k -> 48k with loudness boundary + newer nextMediaId not overwritten.
    @Test
    fun rateChangeWithLoudnessBoundaryAppliesNewGainAndPreservesNewerNextMediaId() {
        val quality = LinearPhaseQuality.EFFICIENT
        val k44 = LinearPhaseFirDesigner.identity(44_100, quality)
        val k48 = LinearPhaseFirDesigner.identity(48_000, quality)
        val delegate = FakeDelegateSink()
        val chain = DspChain(linearEq = PartitionedConvolver(quality))
        val gains = mapOf("t1" to 0.5f, "t2" to 0.25f, "t3" to 0.8f)
        chain.loudness.gainFor = { id -> gains[id] ?: 1f }
        chain.loudness.track("t1", "t2")

        val sink = PrecisionAudioSink(
            delegate = delegate,
            dspChain = chain,
            enableFloatOutput = true,
            preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
            phaseModeProvider = { PeqPhaseMode.LINEAR },
            linearQualityProvider = { quality },
            linearKernelProvider = { sr, _ -> if (sr == 44_100) k44 else k48 },
        )
        sink.configure(floatFormat(44_100), 0, null)
        feedFloat(sink, FloatArray(5_000) { 0.8f }, 0L)
        // Boundary queued at end of 44.1 kHz track, then rate changes to 48 kHz.
        sink.setOutputStreamOffsetUs(Util.sampleCountToDurationUs(5_000L, 44_100))
        sink.configure(floatFormat(48_000), 0, null)
        // Newer nextMediaId set while the t1->t2 boundary is still queued.
        chain.loudness.nextMediaId = "t3"

        feedFloat(sink, FloatArray(5_000) { 0.8f }, 0L)
        drainEos(sink)

        val out48 = delegate.allSamplesForRate(48_000)
        assertEquals(5_000, out48.size)
        assertEquals("First 48k frame must have t2 gain (0.25 * 0.8 = 0.2)", 0.2f, out48[0], 0.02f)
        assertEquals("Newer nextMediaId must not be overwritten", "t3", chain.loudness.nextMediaId)
    }

    // Bug 6: Gapless tracks with encoder delays 1105 and 576 seen by delegate at exact output frame.
    @Test
    fun gaplessEncoderDelaysDeliveredToDelegateAtExactOutputFrame() {
        for (withBackpressure in booleanArrayOf(false, true)) {
            val sr = 48_000
            val quality = LinearPhaseQuality.EFFICIENT
            val kernel = LinearPhaseFirDesigner.identity(sr, quality)
            val delegate = FakeDelegateSink(
                maxBytesPerCall = if (withBackpressure) 512 else Int.MAX_VALUE,
                rejectNextCalls = if (withBackpressure) 1 else 0,
            )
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
            val n1 = 1_000 // shorter than latencyFrames (3071)
            val n2 = 800   // also shorter than latencyFrames
            val n3 = 4_000
            val fmt1 = floatFormat(sr, encoderDelay = 0, encoderPadding = 0)
            val fmt2 = floatFormat(sr, encoderDelay = 1105, encoderPadding = 123)
            val fmt3 = floatFormat(sr, encoderDelay = 576, encoderPadding = 45)

            sink.configure(fmt1, 0, null)
            feedFloat(sink, FloatArray(n1) { 0.1f }, 0L)
            sink.configure(fmt2, 0, null)
            feedFloat(sink, FloatArray(n2) { 0.2f }, Util.sampleCountToDurationUs(n1.toLong(), sr))
            sink.configure(fmt3, 0, null)
            feedFloat(sink, FloatArray(n3) { 0.3f }, Util.sampleCountToDurationUs((n1 + n2).toLong(), sr))

            drainEos(sink)
            assertEquals("backpressure=$withBackpressure: expected 3 configure calls", 3, delegate.configEvents.size)
            assertEquals(0, delegate.configEvents[0].atFrame)
            assertEquals(0, delegate.configEvents[0].format.encoderDelay)
            assertEquals(n1, delegate.configEvents[1].atFrame)
            assertEquals(1105, delegate.configEvents[1].format.encoderDelay)
            assertEquals(123, delegate.configEvents[1].format.encoderPadding)
            assertEquals(n1 + n2, delegate.configEvents[2].atFrame)
            assertEquals(576, delegate.configEvents[2].format.encoderDelay)
            assertEquals(45, delegate.configEvents[2].format.encoderPadding)
            assertEquals(n1 + n2 + n3, delegate.allSamplesForRate(sr).size)
        }
    }

    // Bug 7: Deferred configure failure must not escape handleBuffer() or playToEndOfStream() as ConfigurationException.
    @Test
    fun deferredConfigureFailureConvertedToHandledAudioSinkException() {
        val quality = LinearPhaseQuality.EFFICIENT
        val k44 = LinearPhaseFirDesigner.identity(44_100, quality)
        val k48 = LinearPhaseFirDesigner.identity(48_000, quality)

        // Via handleBuffer()
        run {
            val delegate = FakeDelegateSink(throwOnConfigureRate = 48_000)
            val chain = DspChain(linearEq = PartitionedConvolver(quality))
            val sink = PrecisionAudioSink(
                delegate = delegate,
                dspChain = chain,
                enableFloatOutput = true,
                preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
                phaseModeProvider = { PeqPhaseMode.LINEAR },
                linearQualityProvider = { quality },
                linearKernelProvider = { sr, _ -> if (sr == 44_100) k44 else k48 },
            )
            sink.configure(floatFormat(44_100), 0, null)
            feedFloat(sink, FloatArray(4_000) { 0.1f }, 0L)
            sink.configure(floatFormat(48_000), 0, null)
            try {
                feedFloat(sink, FloatArray(1_000) { 0.1f }, 0L)
                fail("Expected InitializationException or WriteException from handleBuffer()")
            } catch (_: AudioSink.InitializationException) {
                // OK
            } catch (_: AudioSink.WriteException) {
                // OK
            } catch (e: AudioSink.ConfigurationException) {
                fail("ConfigurationException escaped handleBuffer(): ${e.message}")
            }
        }

        // Via playToEndOfStream()
        run {
            val delegate = FakeDelegateSink(throwOnConfigureRate = 48_000)
            val chain = DspChain(linearEq = PartitionedConvolver(quality))
            val sink = PrecisionAudioSink(
                delegate = delegate,
                dspChain = chain,
                enableFloatOutput = true,
                preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
                phaseModeProvider = { PeqPhaseMode.LINEAR },
                linearQualityProvider = { quality },
                linearKernelProvider = { sr, _ -> if (sr == 44_100) k44 else k48 },
            )
            sink.configure(floatFormat(44_100), 0, null)
            feedFloat(sink, FloatArray(4_000) { 0.1f }, 0L)
            sink.configure(floatFormat(48_000), 0, null)
            try {
                sink.playToEndOfStream()
                fail("Expected WriteException from playToEndOfStream()")
            } catch (_: AudioSink.WriteException) {
                // OK
            } catch (e: AudioSink.ConfigurationException) {
                fail("ConfigurationException escaped playToEndOfStream(): ${e.message}")
            }
        }
    }

    // Bug 3 + 4: Two sinks at different rates during crossfade, with a drag and a mode change.
    @Test
    fun twoSinksAtDifferentRatesReceiveOwnRateKernelsDuringCrossfadeAndStayLatchedOnModeChange() {
        val mgr = JadooDspManager(createFakeContext())
        try {
            // Route rate is 96 kHz, while sink A plays 44.1 kHz and sink B plays 48 kHz.
            mgr.updateRouteContext(DspRouteContext(sampleRateHz = 96_000f))
            mgr.setMasterEnabled(true)
            mgr.setPeqEnabled(true)
            mgr.setPeqLinearQuality(LinearPhaseQuality.EFFICIENT)
            mgr.setPeqPhaseMode(PeqPhaseMode.LINEAR)

            val ready44 = CountDownLatch(1)
            val ready48 = CountDownLatch(1)
            val quality = LinearPhaseQuality.EFFICIENT
            val delegateA = FakeDelegateSink()
            val delegateB = FakeDelegateSink()
            val sinkA = PrecisionAudioSink(
                delegate = delegateA,
                dspChain = DspChain(linearEq = PartitionedConvolver(quality)),
                enableFloatOutput = true,
                preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
                phaseModeProvider = { mgr.peqPhaseMode.value },
                linearQualityProvider = { mgr.peqLinearQuality.value },
                linearKernelProvider = { sr, q ->
                    mgr.registerLinearStreamRate("A", sr)
                    mgr.getLinearKernelFor(sr, q)
                },
            )
            val sinkB = PrecisionAudioSink(
                delegate = delegateB,
                dspChain = DspChain(linearEq = PartitionedConvolver(quality)),
                enableFloatOutput = true,
                preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
                phaseModeProvider = { mgr.peqPhaseMode.value },
                linearQualityProvider = { mgr.peqLinearQuality.value },
                linearKernelProvider = { sr, q ->
                    mgr.registerLinearStreamRate("B", sr)
                    mgr.getLinearKernelFor(sr, q)
                },
            )
            mgr.setLinearKernelListener { sr, q, kernel ->
                sinkA.onLinearKernelReady(sr, q, kernel)
                sinkB.onLinearKernelReady(sr, q, kernel)
                if (sr == 44_100) ready44.countDown()
                if (sr == 48_000) ready48.countDown()
            }

            mgr.registerLinearStreamRate("A", 44_100)
            mgr.registerLinearStreamRate("B", 48_000)
            mgr.setPeqBand(0, DigitalFilterEngine.FilterBand(true, DigitalFilterEngine.FilterType.Peak, 1_000f, 3f, 2f))
            assertTrue("Sink A 44.1k kernel missing", ready44.await(5, TimeUnit.SECONDS))
            assertTrue("Sink B 48k kernel missing", ready48.await(5, TimeUnit.SECONDS))

            sinkA.configure(floatFormat(44_100), 0, null)
            sinkB.configure(floatFormat(48_000), 0, null)
            feedFloat(sinkA, FloatArray(4_000) { 0.2f }, 0L)
            feedFloat(sinkB, FloatArray(4_000) { 0.2f }, 0L)

            // Drag band and switch mode while both sinks are active.
            mgr.setPeqBand(0, DigitalFilterEngine.FilterBand(true, DigitalFilterEngine.FilterType.Peak, 1_000f, -6f, 2f))
            mgr.setPeqPhaseMode(PeqPhaseMode.MINIMUM)
            feedFloat(sinkA, FloatArray(2_000) { 0.2f }, Util.sampleCountToDurationUs(4_000L, 44_100))
            feedFloat(sinkB, FloatArray(2_000) { 0.2f }, Util.sampleCountToDurationUs(4_000L, 48_000))
            drainEos(sinkA)
            drainEos(sinkB)

            assertEquals(6_000, delegateA.allSamplesForRate(44_100).size)
            assertEquals(6_000, delegateB.allSamplesForRate(48_000).size)
        } finally {
            mgr.linearKernelManager.shutdown()
        }
    }

    // Bug 3 + 8: Repeated polls do not bump generation / redesign settle; settle computes error with 1 delivery.
    @Test
    fun repeatedPollsAndSettleDoNotRedesignOrExtraCrossfade() {
        val mgr = JadooDspManager(createFakeContext())
        try {
            val ready = CountDownLatch(1)
            val deliveries = AtomicInteger(0)
            mgr.setLinearKernelListener { sr, _, _ ->
                if (sr == 44_100) {
                    deliveries.incrementAndGet()
                    ready.countDown()
                }
            }
            mgr.setMasterEnabled(true)
            mgr.setPeqEnabled(true)
            mgr.setPeqPhaseMode(PeqPhaseMode.LINEAR)
            mgr.setPeqLinearQuality(LinearPhaseQuality.BALANCED)
            mgr.setPeqBand(0, DigitalFilterEngine.FilterBand(true, DigitalFilterEngine.FilterType.Peak, 1_000f, 4f, 2f))

            repeat(50) {
                mgr.getLinearKernelFor(44_100, LinearPhaseQuality.BALANCED)
            }
            assertTrue("Kernel for 44.1k did not finish", ready.await(5, TimeUnit.SECONDS))
            Thread.sleep(450L) // past 250ms settle delay
            assertEquals("Repeated polls or settle step caused extra kernel deliveries", 1, deliveries.get())
            assertTrue("Expected settled achievedMaxErrorDb > 0", mgr.peqAchievedMaxErrorDb.value > 0.0)
        } finally {
            mgr.linearKernelManager.shutdown()
        }
    }

    // Bug 3 + 8: Pure cache lookup never designs identity on calling thread; FFT cache bounded & released.
    @Test
    fun noIdentityDesignOnPlaybackPollAndLargeFftCacheBoundedAndReleased() {
        val manager = LinearPhaseKernelManager()
        try {
            assertNull(
                "getCachedKernel must not design identity on calling thread",
                manager.getCachedKernel(ParametricEqSnapshot.BYPASS, 192_000, LinearPhaseQuality.PRECISE),
            )
            // Populate 3 distinct large design FFT sizes (> 8192).
            val snap = makeSnap(1_000f, 3f)
            LinearPhaseFirDesigner.design(snap, 48_000, LinearPhaseQuality.EFFICIENT, computeAchievedError = false)
            LinearPhaseFirDesigner.design(snap, 48_000, LinearPhaseQuality.BALANCED, computeAchievedError = false)
            LinearPhaseFirDesigner.design(snap, 48_000, LinearPhaseQuality.PRECISE, computeAchievedError = false)
            assertTrue("Small partition FFTs should remain cached", LinearPhaseFirDesigner.smallFftCacheSize() >= 1)
            assertTrue("Large design FFT cache must be <= 2", LinearPhaseFirDesigner.largeFftCacheSize() <= 2)

            manager.releaseLargeFftCache()
            assertEquals("Large design FFT cache must be released when Linear is off", 0, LinearPhaseFirDesigner.largeFftCacheSize())
            assertTrue("Small partition FFTs must survive releaseLargeFftCache", LinearPhaseFirDesigner.smallFftCacheSize() >= 1)
        } finally {
            manager.shutdown()
        }
    }

    // Minimum mode output and timestamps unchanged from 566f332.
    @Test
    fun minimumModeOutputAndTimestampsUnchanged() {
        val sr = 48_000
        val delegate = FakeDelegateSink()
        val peq = ParametricEqProcessor().apply {
            snapSettings(makeSnap(1_000f, 3f))
        }
        val refPeq = ParametricEqProcessor().apply {
            snapSettings(makeSnap(1_000f, 3f))
        }
        val chain = DspChain(parametricEq = peq)
        val sink = PrecisionAudioSink(
            delegate = delegate,
            dspChain = chain,
            enableFloatOutput = true,
            preferredOutputEncodingProvider = { PcmEncoding.PCM_FLOAT },
            phaseModeProvider = { PeqPhaseMode.MINIMUM },
        )
        sink.configure(floatFormat(sr), 0, null)
        refPeq.configure(sr, 1)

        val frames = 1_024
        val input = FloatArray(frames) { i -> (0.25 * sin(2.0 * PI * 1_000.0 * i / sr)).toFloat() }
        val refBlock = AudioBlock(1, frames).apply {
            reset(frames)
            System.arraycopy(input, 0, samples, 0, frames)
        }
        refPeq.process(refBlock)

        val startTimeUs = 123_456L
        feedFloat(sink, input, startTimeUs)
        drainEos(sink)

        assertEquals(1, delegate.chunks.size)
        assertEquals(startTimeUs, delegate.chunks[0].timeUs)
        val out = delegate.allSamplesForRate(sr)
        assertEquals(frames, out.size)
        for (i in 0 until frames) {
            assertEquals(refBlock.samples[i], out[i], 0f)
        }
    }
}
