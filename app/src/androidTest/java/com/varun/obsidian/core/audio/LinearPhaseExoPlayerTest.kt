package com.varun.obsidian.core.audio

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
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

    @Test
    fun linearPhaseGaplessPairRateChangeAndSeekCompleteCleanly() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cacheDir = context.cacheDir
        val wav44a = File(cacheDir, "lp_44a.wav")
        val wav44b = File(cacheDir, "lp_44b.wav")
        val wav48 = File(cacheDir, "lp_48.wav")
        try {
            writeWav(wav44a, 44_100, 1_500, 440.0)
            writeWav(wav44b, 44_100, 1_500, 554.37)
            writeWav(wav48, 48_000, 1_500, 659.25)

            val snapshot = ParametricEqSnapshot.of(
                enabled = true,
                bands = listOf(
                    ParametricEqBand(true, DigitalFilterEngine.FilterType.Peak, 60f, 6f, 2f),
                    ParametricEqBand(true, DigitalFilterEngine.FilterType.Peak, 3_200f, -12f, 12f),
                    ParametricEqBand(true, DigitalFilterEngine.FilterType.HighShelf, 8_000f, 3f, 0.7f),
                ),
            )
            val quality = LinearPhaseQuality.BALANCED
            val t44Start = System.nanoTime()
            val kernel44 = LinearPhaseFirDesigner.design(snapshot, 44_100, quality)
            val design44Ms = (System.nanoTime() - t44Start) / 1_000_000.0
            val t48Start = System.nanoTime()
            val kernel48 = LinearPhaseFirDesigner.design(snapshot, 48_000, quality)
            val design48Ms = (System.nanoTime() - t48Start) / 1_000_000.0

            val maxProcessNs = AtomicLong(0L)
            val totalProcessNs = AtomicLong(0L)
            val processCalls = AtomicLong(0L)
            val underruns = AtomicInteger(0)
            val playerError = AtomicReference<PlaybackException?>(null)
            val endedLatch = CountDownLatch(1)
            val mainHandler = Handler(Looper.getMainLooper())
            val playerRef = AtomicReference<ExoPlayer?>(null)
            val didSeek = AtomicInteger(0)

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
                        val chain = DspChain(linearEq = PartitionedConvolver(quality))
                        return PrecisionAudioSink(
                            delegate = delegate,
                            dspChain = chain,
                            enableFloatOutput = enableFloatOutput,
                            preferredOutputEncodingProvider = { PcmEncoding.PCM_16BIT },
                            isBitPerfectEnabled = { false },
                            phaseModeProvider = { PeqPhaseMode.LINEAR },
                            linearKernelProvider = { sr ->
                                when (sr) {
                                    44_100 -> kernel44
                                    48_000 -> kernel48
                                    else -> LinearPhaseFirDesigner.identity(sr, quality)
                                }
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
                    }
                }
                val player = ExoPlayer.Builder(context, rf).build()
                playerRef.set(player)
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
                player.setMediaItems(
                    listOf(
                        MediaItem.fromUri(Uri.fromFile(wav44a)),
                        MediaItem.fromUri(Uri.fromFile(wav44b)),
                        MediaItem.fromUri(Uri.fromFile(wav48)),
                    )
                )
                player.prepare()
                player.play()

                // Perform a seek mid-first-track to exercise seek/trim/flush under real ExoPlayer.
                mainHandler.postDelayed({
                    val p = playerRef.get()
                    if (p != null && didSeek.compareAndSet(0, 1)) {
                        p.seekTo(0, 700L)
                    }
                }, 600L)
            }

            val finished = endedLatch.await(30, TimeUnit.SECONDS)
            val releaseLatch = CountDownLatch(1)
            val finalPos = AtomicLong(0L)
            mainHandler.post {
                playerRef.get()?.let {
                    finalPos.set(it.currentPosition)
                    it.release()
                }
                releaseLatch.countDown()
            }
            releaseLatch.await(5, TimeUnit.SECONDS)

            val calls = processCalls.get().coerceAtLeast(1L)
            val avgMs = (totalProcessNs.get().toDouble() / calls) / 1_000_000.0
            val maxMs = maxProcessNs.get().toDouble() / 1_000_000.0
            Log.i(
                "LinearPhaseExoTest",
                "EMULATOR_METRICS design44=${"%.1f".format(design44Ms)}ms design48=${"%.1f".format(design48Ms)}ms " +
                    "calls=${processCalls.get()} avgProcess=${"%.3f".format(avgMs)}ms maxProcess=${"%.3f".format(maxMs)}ms " +
                    "underruns=${underruns.get()} finalPosMs=${finalPos.get()}",
            )

            assertNull("ExoPlayer error: ${playerError.get()?.message}", playerError.get())
            assertTrue("ExoPlayer did not reach STATE_ENDED within 30s", finished)
            assertEquals("Seek was not executed", 1, didSeek.get())
            assertTrue("No process() calls recorded", processCalls.get() > 0L)
            assertTrue("Underrun loop detected: ${underruns.get()}", underruns.get() <= 5)
        } finally {
            wav44a.delete()
            wav44b.delete()
            wav48.delete()
        }
    }
}
