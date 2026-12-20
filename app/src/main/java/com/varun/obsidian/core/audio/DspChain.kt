package com.varun.obsidian.core.audio

import android.util.Log
import com.varun.obsidian.BuildConfig

/**
 * Composite DSP chain executing custom audio processors in their canonical sequence:
 *
 * AudioBlock(Float32) -> SpatialAudioProcessor -> EQ (Minimum OR Linear) -> TransitionFilterProcessor -> LoudnessProcessor -> AudioBlock(Float32)
 *
 * Operates purely on in-place Float32 audio blocks without intermediate fixed-point quantization,
 * preserving full dynamic range and headroom.
 */
class DspChain(
    val spatial: SpatialAudioProcessor = SpatialAudioProcessor(),
    val parametricEq: ParametricEqProcessor = ParametricEqProcessor(),
    val linearEq: PartitionedConvolver = PartitionedConvolver(),
    val transition: TransitionFilterProcessor = TransitionFilterProcessor(),
    val loudness: LoudnessProcessor = LoudnessProcessor(),
) : FloatAudioProcessor {

    private var currentSampleRate: Int = 0
    private var processCounter: Long = 0L

    override fun configure(sampleRate: Int, channelCount: Int) {
        this.currentSampleRate = sampleRate
        spatial.configure(sampleRate, channelCount)
        parametricEq.configure(sampleRate, channelCount)
        linearEq.configure(sampleRate, channelCount)
        transition.configure(sampleRate, channelCount)
        loudness.configure(sampleRate, channelCount)
    }

    /** Configures non-linear processors so Minimum-mode playback never builds linear FFT state. */
    fun configureWithoutLinear(sampleRate: Int, channelCount: Int) {
        this.currentSampleRate = sampleRate
        spatial.configure(sampleRate, channelCount)
        parametricEq.configure(sampleRate, channelCount)
        transition.configure(sampleRate, channelCount)
        loudness.configure(sampleRate, channelCount)
    }

    /** A new track has begun gaplessly on this sink. */
    fun onStreamBoundary() {
        loudness.onStreamBoundary()
    }

    /** A new track has begun gaplessly with a captured media id (does not alter `loudness.nextMediaId`). */
    fun onStreamBoundary(mediaId: String?) {
        loudness.onStreamBoundary(mediaId)
    }

    fun processSpatial(block: AudioBlock) {
        if (block.frameCount == 0) return
        spatial.process(block)
    }

    fun processEq(block: AudioBlock, useLinear: Boolean) {
        if (block.frameCount == 0) return
        if (useLinear) {
            linearEq.process(block)
        } else {
            parametricEq.process(block)
        }
    }

    fun processPostEq(block: AudioBlock) {
        if (block.frameCount == 0) return
        transition.process(block)
        loudness.process(block)
    }

    override fun process(block: AudioBlock) {
        if (block.frameCount == 0) return

        if (BuildConfig.DEBUG) {
            processCounter++
            if (processCounter == 1L || processCounter % 500L == 0L) {
                try {
                    val count = processCounter
                    val frames = block.frameCount
                    val sr = currentSampleRate
                    val spatialOn = spatial.enabled
                    val peqOn = parametricEq.isActiveOrFading
                    val transitionOn = transition.isFiltering
                    Log.d(
                        TAG,
                        "process() #$count frames=$frames sr=$sr spatial=$spatialOn peq=$peqOn transition=$transitionOn",
                    )
                } catch (_: Throwable) {
                }
            }
        }

        spatial.process(block)
        parametricEq.process(block)
        transition.process(block)
        loudness.process(block)
    }

    override fun flush() {
        spatial.flush()
        parametricEq.flush()
        linearEq.flush()
        transition.flush()
        loudness.flush()
    }

    /** Flushes non-EQ processors during sink reconfigure so gapless same-format changes keep EQ state. */
    fun flushForReconfigure() {
        spatial.flush()
        transition.flush()
        loudness.flush()
    }

    override fun reset() {
        processCounter = 0L
        spatial.reset()
        parametricEq.reset()
        linearEq.reset()
        transition.reset()
        loudness.reset()
    }

    companion object {
        private const val TAG = "DspChain"
    }
}
