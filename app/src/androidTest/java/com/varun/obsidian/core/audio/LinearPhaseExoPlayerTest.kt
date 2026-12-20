package com.varun.obsidian.core.audio

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine
import com.varun.obsidian.core.utils.ObsidianLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.sin

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class LinearPhaseExoPlayerTest {

    private data class Scenario(
        val label: String,
        val mode: PeqPhaseMode,
        val speed: Float,
        val skipSilence: Boolean,
        val doSeek: Boolean,
    )

    private data class RunResult(
        val scenario: String,
        val underruns: Int,
        val maxProcessMs: Double,
        val avgProcessMs: Double,
        val calls: Long,
    )

    private fun writeWav(file: File, sampleRate: Int, durationMs: Int, freqHz: Double) {
        val frames = (sampleRate.toLong() * durationMs) / 1000L
        val channels = 2
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val dataBytes = frames * blockAlign
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt((36 + dataBytes).toInt())
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes.toInt())
        }
        FileOutputStream(file).use { out ->
            out.write(header.array())
            val buf = ByteBuffer.allocate(4096 * blockAlign).order(ByteOrder.LITTLE_ENDIAN)
            var written = 0L
            while (written < frames) {
                val n = minOf(4096L, frames - written).toInt()
                buf.clear()
                for (f in 0 until n) {
                    val sample = (0.25 * sin(2.0 * PI * freqHz * (written + f) / sampleRate) * 32767.0)
                        .toInt()
                        .coerceIn(-32768, 32767)
                        .toShort()
                    buf.putShort(sample)
                    buf.putShort(sample)
                }
                out.write(buf.array(), 0, n * blockAlign)
                written += n
            }
        }
    }

    private fun runScenario(
        context: Context,
        files: List<File>,
        scenario: Scenario,
    ): RunResult {
        val quality = LinearPhaseQuality.BALANCED
        val initialSnap = ParametricEqSnapshot.of(
            enabled = true,
            bands = listOf(
                ParametricEqBand(true, DigitalFilterEngine.FilterType.Peak, 60f, 6f, 2f),
                ParametricEqBand(true, DigitalFilterEngine.FilterType.Peak, 3_200f, -12f, 12f),
                ParametricEqBand(true, DigitalFilterEngine.FilterType.HighShelf, 8_000f, 3f, 0.7f),
            ),
        )

        val sinkRef = AtomicReference<PrecisionAudioSink?>(null)
        val peqRef = AtomicReference<ParametricEqProcessor?>(null)
        val snapRef = AtomicReference(initialSnap)
        val kernelManager = LinearPhaseKernelManager(
            onKernelReady = { sr, q, kernel ->
                sinkRef.get()?.onLinearKernelReady(sr, q, kernel)
            },
        )
        if (scenario.mode == PeqPhaseMode.LINEAR) {
            kernelManager.requestKernelsForRates(initialSnap, listOf(44_100, 48_000), quality, isDrag = false)
        }

        val maxProcessNs = AtomicLong(0L)
        val totalProcessNs = AtomicLong(0L)
        val processCalls = AtomicLong(0L)
        val underruns = AtomicInteger(0)
        val playerError = AtomicReference<PlaybackException?>(null)
        val endedLatch = CountDownLatch(1)
        val mainHandler = Handler(Looper.getMainLooper())
        val playerRef = AtomicReference<ExoPlayer?>(null)
        val didSeek = AtomicInteger(0)

        try {
            mainHandler.post {
                val rf = object : DefaultRenderersFactory(context) {
                    override fun buildAudioSink(
                        ctx: Context,
                        enableFloatOutput: Boolean,
                        enableAudioTrackPlaybackParams: Boolean,
                    ): AudioSink {
                        val delegate = DefaultAudioSink.Builder(ctx)
                            .setEnableFloatOutput(enableFloatOutput)
                            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                            .build()
                        val peq = ParametricEqProcessor().apply { snapSettings(initialSnap) }
                        peqRef.set(peq)
                        val chain = DspChain(
                            parametricEq = peq,
                            linearEq = PartitionedConvolver(quality),
                        )
                        val sink = PrecisionAudioSink(
                            delegate = delegate,
                            dspChain = chain,
                            enableFloatOutput = enableFloatOutput,
                            preferredOutputEncodingProvider = { PcmEncoding.PCM_16BIT },
                            isBitPerfectEnabled = { false },
                            phaseModeProvider = { scenario.mode },
                            linearQualityProvider = { quality },
                            linearKernelProvider = { sr, q ->
                                val snap = snapRef.get()
                                val cached = kernelManager.getCachedKernel(snap, sr, q)
                                if (cached == null) {
                                    kernelManager.requestIfNeeded(snap, sr, q)
                                }
                                cached
                            },
                            onProcessDurationNs = { dtNs ->
                                processCalls.incrementAndGet()
                                totalProcessNs.addAndGet(dtNs)
                                while (true) {
                                    val prev = maxProcessNs.get()
                                    if (dtNs <= prev || maxProcessNs.compareAndSet(prev, dtNs)) break
                                }
                            },
                        )
                        sinkRef.set(sink)
                        return sink
                    }
                }
                val player = ExoPlayer.Builder(context, rf).build()
                playerRef.set(player)
                player.skipSilenceEnabled = scenario.skipSilence
                player.playbackParameters = PlaybackParameters(scenario.speed)
                player.addAnalyticsListener(object : AnalyticsListener {
                    override fun onAudioUnderrun(
                        eventTime: AnalyticsListener.EventTime,
                        bufferSize: Int,
                        bufferSizeMs: Long,
                        elapsedSinceLastFeedMs: Long,
                    ) {
                        underruns.incrementAndGet()
                    }
                })
                player.addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        playerError.set(error)
                        endedLatch.countDown()
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) {
                            endedLatch.countDown()
                        }
                    }
                })
                player.setMediaItems(files.map { MediaItem.fromUri(Uri.fromFile(it)) })
                player.prepare()
                player.play()

                // Drag a band mid-playback using LinearPhaseKernelManager.
                val dragGains = floatArrayOf(4f, 2f, 0f, -3f)
                dragGains.forEachIndexed { idx, gain ->
                    mainHandler.postDelayed({
                        val updated = ParametricEqSnapshot.of(
                            enabled = true,
                            bands = listOf(
                                ParametricEqBand(true, DigitalFilterEngine.FilterType.Peak, 60f, gain, 2f),
                                ParametricEqBand(true, DigitalFilterEngine.FilterType.Peak, 3_200f, -12f, 12f),
                                ParametricEqBand(true, DigitalFilterEngine.FilterType.HighShelf, 8_000f, 3f, 0.7f),
                            ),
                        )
                        snapRef.set(updated)
                        peqRef.get()?.updateSettings(updated)
                        if (scenario.mode == PeqPhaseMode.LINEAR) {
                            kernelManager.requestKernelsForRates(updated, listOf(44_100, 48_000), quality, isDrag = true)
                        }
                    }, 300L + idx * 150L)
                }

                if (scenario.doSeek) {
                    mainHandler.postDelayed({
                        val p = playerRef.get()
                        if (p != null && didSeek.compareAndSet(0, 1)) {
                            p.seekTo(0, 700L)
                        }
                    }, 600L)
                }
            }

            val finished = endedLatch.await(30, TimeUnit.SECONDS)
            val releaseLatch = CountDownLatch(1)
            mainHandler.post {
                playerRef.get()?.release()
                releaseLatch.countDown()
            }
            releaseLatch.await(5, TimeUnit.SECONDS)

            assertNull("${scenario.label}: ExoPlayer error: ${playerError.get()?.message}", playerError.get())
            assertTrue("${scenario.label}: did not reach STATE_ENDED within 30s", finished)
            if (scenario.doSeek) {
                assertEquals("${scenario.label}: seek not executed", 1, didSeek.get())
            }
            assertTrue("${scenario.label}: no process() calls recorded", processCalls.get() > 0L)

            val calls = processCalls.get().coerceAtLeast(1L)
            return RunResult(
                scenario = scenario.label,
                underruns = underruns.get(),
                maxProcessMs = maxProcessNs.get().toDouble() / 1_000_000.0,
                avgProcessMs = (totalProcessNs.get().toDouble() / calls) / 1_000_000.0,
                calls = processCalls.get(),
            )
        } finally {
            kernelManager.shutdown()
        }
    }

    private fun reportMetric(key: String, value: String) {
        ObsidianLog.i("LinearPhaseExoTest", "$key=$value")
        InstrumentationRegistry.getInstrumentation().sendStatus(
            0,
            Bundle().apply { putString(key, value) },
        )
    }

    @Test
    fun linearAndMinimumPlaybackMatrixWithKernelManagerAndDrag() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ObsidianLog.init(context)
        val cacheDir = context.cacheDir
        val wav44a = File(cacheDir, "lp_44a.wav")
        val wav44b = File(cacheDir, "lp_44b.wav")
        val wav48 = File(cacheDir, "lp_48.wav")
        try {
            writeWav(wav44a, 44_100, 1_200, 440.0)
            writeWav(wav44b, 44_100, 1_200, 554.37)
            writeWav(wav48, 48_000, 1_200, 659.25)
            val files = listOf(wav44a, wav44b, wav48)

            val scenarios = listOf(
                Scenario("MIN_1x", PeqPhaseMode.MINIMUM, speed = 1.0f, skipSilence = false, doSeek = true),
                Scenario("MIN_1.25x", PeqPhaseMode.MINIMUM, speed = 1.25f, skipSilence = false, doSeek = false),
                Scenario("MIN_skipSil", PeqPhaseMode.MINIMUM, speed = 1.0f, skipSilence = true, doSeek = false),
                Scenario("LIN_1x", PeqPhaseMode.LINEAR, speed = 1.0f, skipSilence = false, doSeek = true),
                Scenario("LIN_1.25x", PeqPhaseMode.LINEAR, speed = 1.25f, skipSilence = false, doSeek = false),
                Scenario("LIN_skipSil", PeqPhaseMode.LINEAR, speed = 1.0f, skipSilence = true, doSeek = false),
            )
            for (sc in scenarios) {
                val r = runScenario(context, files, sc)
                reportMetric(
                    "MATRIX_${sc.label}",
                    "calls=${r.calls} avgMs=${"%.3f".format(r.avgProcessMs)} maxMs=${"%.3f".format(r.maxProcessMs)} underruns=${r.underruns}",
                )
            }

            // 5 repeated runs each for Minimum and Linear baseline underrun counts.
            val minUnderruns = ArrayList<Int>(5)
            val linUnderruns = ArrayList<Int>(5)
            var linMaxSpikeMs = 0.0
            for (i in 1..5) {
                val rMin = runScenario(
                    context,
                    files,
                    Scenario("MIN_rep$i", PeqPhaseMode.MINIMUM, speed = 1.0f, skipSilence = false, doSeek = true),
                )
                minUnderruns.add(rMin.underruns)

                val rLin = runScenario(
                    context,
                    files,
                    Scenario("LIN_rep$i", PeqPhaseMode.LINEAR, speed = 1.0f, skipSilence = false, doSeek = true),
                )
                linUnderruns.add(rLin.underruns)
                if (rLin.maxProcessMs > linMaxSpikeMs) linMaxSpikeMs = rLin.maxProcessMs
            }

            reportMetric("BASELINE_MIN_UNDERRUNS_5X", minUnderruns.joinToString(","))
            reportMetric("BASELINE_LIN_UNDERRUNS_5X", linUnderruns.joinToString(","))
            reportMetric("BASELINE_LIN_MAX_PROCESS_MS", "%.3f".format(linMaxSpikeMs))
        } finally {
            wav44a.delete()
            wav44b.delete()
            wav48.delete()
        }
    }
}
