package com.varun.obsidian.core.audio

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.varun.obsidian.BuildConfig
import com.varun.obsidian.core.utils.ObsidianLog
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Precision audio sink intercepting decoder PCM buffers before Media3's internal
 * processing pipeline can bypass custom DSP or cause buffer underruns/timestamp drift.
 *
 * Architecture:
 * - In Precision Mode (for all supported linear PCM sources):
 *   decoder PCM -> PcmBoundary.decode -> AudioBlock (Float32) -> DspChain (Spatial)
 *   -> PcmBoundary.encode -> delegate [DefaultAudioSink].
 *   Internal DSP precision and AudioTrack output precision are independent:
 *   - Float-capable route ([enableFloatOutput] is true and the delegate opens float natively):
 *     encodes to Float32 PCM -> delegate [DefaultAudioSink] (configured for Float32).
 *   - PCM16-only route ([enableFloatOutput] is false or unsupported by route/hardware):
 *     encodes to PCM16 -> delegate [DefaultAudioSink] (configured for PCM16).
 *
 *   Downstream, custom processors are excluded from [DefaultAudioSink]'s internal processor chain,
 *   guaranteeing ZERO duplicate processing, while SilenceSkipping and Sonic processors remain functional.
 *
 * - In Fallback/Legacy Mode (for non-linear PCM sources): decoder buffers pass straight through.
 *
 * Threading & Buffer Contract:
 * - Steady-state execution avoids heap allocations by reusing an audio-thread-owned [AudioBlock]
 *   and a native-order [outputByteBuffer].
 * - Partial delegate consumption is fully supported: when [delegate] returns false, the exact same
 *   [outputByteBuffer] instance is retained and drained on subsequent ticks before accepting new input.
 * - Sub-block timestamps are advanced proportionally so Media3's clock check never drifts.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PrecisionAudioSink(
    private val delegate: AudioSink,
    val dspChain: DspChain,
    private val enableFloatOutput: Boolean,
    private val preferredOutputEncodingProvider: ((Format) -> PcmEncoding?)? = null,
    /**
     * Whether this sink is the one the listener can currently hear.
     * Only the audible one writes telemetry to prevent idle standby resets from clobbering active stats.
     */
    private val isAudible: () -> Boolean = { true },
    private val isBitPerfectEnabled: () -> Boolean = { false },
    private val onTargetConfigured: ((Format, PcmEncoding) -> Unit)? = null,
    private val phaseModeProvider: () -> PeqPhaseMode = { PeqPhaseMode.MINIMUM },
    private val linearQualityProvider: () -> LinearPhaseQuality = { dspChain.linearEq.quality },
    private val linearKernelProvider: ((sampleRateHz: Int, quality: LinearPhaseQuality) -> LinearPhaseKernel?)? = null,
    private val monotonicClockNs: () -> Long = { System.nanoTime() },
    private val onProcessDurationNs: ((Long) -> Unit)? = null,
) : ForwardingAudioSink(delegate) {

    /** Whether the precision Float32 DSP path is currently active for the configured format. */
    var isPrecisionActive: Boolean = false
        private set

    /** The PCM encoding format of the incoming decoder buffers when precision mode is active. */
    var inputPcmEncoding: PcmEncoding? = null
        private set

    /** The target PCM encoding format written to [delegate] when precision mode is active. */
    var targetOutputEncoding: PcmEncoding? = null
        private set

    /** The format passed to the most recent [configure] invocation. */
    var activeFormat: Format? = null
        private set

    private var processCounter: Long = 0L

    /** Sample rate of the configured format, for timestamping split sub-blocks. */
    private var configuredSampleRate: Int = 0

    private var audioBlock: AudioBlock = AudioBlock(
        channelCount = AudioBlock.DEFAULT_CHANNELS,
        capacityFrames = DEFAULT_CAPACITY_FRAMES,
    )

    private var outputByteBuffer: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())

    private var pendingPresentationTimeUs: Long = C.TIME_UNSET
    private var pendingAccessUnitCount: Int = 0
    private var pendingZeroCopyBuffer: ByteBuffer? = null

    /**
     * Frames already emitted from the decoder buffer currently being drained,
     * and the timestamp that identifies it.
     */
    private var timestampedInputTimeUs: Long = C.TIME_UNSET
    private var framesEmittedForInput: Long = 0L

    /** Whether audio has flowed since the last flush. */
    private var streaming = false

    /** End of the last block the DSP chain processed, in the renderer's timebase. */
    private var processedEndUs: Long = C.TIME_UNSET

    // ── Linear-phase EQ timing, tail drain & pending reconfigure state ─────────
    private data class PendingReconfigure(
        val inputFormat: Format,
        val specifiedBufferSize: Int,
        val outputChannels: IntArray?,
    )

    private class FrameTimeline(initialCapacity: Int = 128) {
        private var startFrames = LongArray(initialCapacity)
        private var lengths = IntArray(initialCapacity)
        private var startTimesUs = LongArray(initialCapacity)
        private var accessUnits = IntArray(initialCapacity)
        private var head = 0
        private var tail = 0
        private var size = 0

        fun clear() {
            head = 0
            tail = 0
            size = 0
        }

        fun isEmpty(): Boolean = size == 0

        fun append(startFrame: Long, lengthFrames: Int, startTimeUs: Long, auCount: Int) {
            if (lengthFrames <= 0) return
            if (size == startFrames.size) grow()
            startFrames[tail] = startFrame
            lengths[tail] = lengthFrames
            startTimesUs[tail] = startTimeUs
            accessUnits[tail] = auCount
            tail = (tail + 1) % startFrames.size
            size++
        }

        fun headStartFrame(): Long = startFrames[head]
        fun headLength(): Int = lengths[head]
        fun headStartTimeUs(): Long = startTimesUs[head]
        fun headAccessUnits(): Int = accessUnits[head]

        fun consumeWithRate(frames: Int, sampleRate: Int) {
            var remaining = frames
            while (remaining > 0 && size > 0) {
                val avail = lengths[head]
                if (remaining < avail) {
                    val baseTime = startTimesUs[head]
                    if (baseTime != C.TIME_UNSET && sampleRate > 0) {
                        startTimesUs[head] = baseTime + Util.sampleCountToDurationUs(remaining.toLong(), sampleRate)
                    }
                    startFrames[head] += remaining.toLong()
                    lengths[head] = avail - remaining
                    accessUnits[head] = 0
                    remaining = 0
                } else {
                    remaining -= avail
                    head = (head + 1) % startFrames.size
                    size--
                }
            }
        }

        private fun grow() {
            val oldCap = startFrames.size
            val newCap = oldCap * 2
            val nsf = LongArray(newCap)
            val nl = IntArray(newCap)
            val nst = LongArray(newCap)
            val nau = IntArray(newCap)
            for (i in 0 until size) {
                val idx = (head + i) % oldCap
                nsf[i] = startFrames[idx]
                nl[i] = lengths[idx]
                nst[i] = startTimesUs[idx]
                nau[i] = accessUnits[idx]
            }
            startFrames = nsf
            lengths = nl
            startTimesUs = nst
            accessUnits = nau
            head = 0
            tail = size
        }
    }

    private class BoundaryQueue(initialCapacity: Int = 32) {
        private var frames = LongArray(initialCapacity)
        private var mediaIds = arrayOfNulls<String>(initialCapacity)
        private var head = 0
        private var tail = 0
        private var size = 0

        fun clear() {
            mediaIds.fill(null)
            head = 0
            tail = 0
            size = 0
        }

        fun isEmpty(): Boolean = size == 0

        fun push(frameIndex: Long, nextMediaId: String?) {
            if (size == frames.size) {
                val newFrames = LongArray(frames.size * 2)
                val newMediaIds = arrayOfNulls<String>(frames.size * 2)
                for (i in 0 until size) {
                    val idx = (head + i) % frames.size
                    newFrames[i] = frames[idx]
                    newMediaIds[i] = mediaIds[idx]
                }
                frames = newFrames
                mediaIds = newMediaIds
                head = 0
                tail = size
            }
            frames[tail] = frameIndex
            mediaIds[tail] = nextMediaId
            tail = (tail + 1) % frames.size
            size++
        }

        fun peekFrame(): Long = frames[head]

        fun peekMediaId(): String? = mediaIds[head]

        fun pop() {
            mediaIds[head] = null
            head = (head + 1) % frames.size
            size--
        }
    }

    private class FormatBoundaryQueue(initialCapacity: Int = 16) {
        private var frames = LongArray(initialCapacity)
        private var formats = arrayOfNulls<Format>(initialCapacity)
        private var bufferSizes = IntArray(initialCapacity)
        private var outputChannels = arrayOfNulls<IntArray>(initialCapacity)
        private var head = 0
        private var tail = 0
        private var size = 0

        fun clear() {
            formats.fill(null)
            outputChannels.fill(null)
            head = 0
            tail = 0
            size = 0
        }

        fun isEmpty(): Boolean = size == 0

        fun push(frameIndex: Long, format: Format, specifiedBufferSize: Int, channels: IntArray?) {
            if (size == frames.size) {
                val newCap = frames.size * 2
                val nf = LongArray(newCap)
                val nfmt = arrayOfNulls<Format>(newCap)
                val nbs = IntArray(newCap)
                val noc = arrayOfNulls<IntArray>(newCap)
                for (i in 0 until size) {
                    val idx = (head + i) % frames.size
                    nf[i] = frames[idx]
                    nfmt[i] = formats[idx]
                    nbs[i] = bufferSizes[idx]
                    noc[i] = outputChannels[idx]
                }
                frames = nf
                formats = nfmt
                bufferSizes = nbs
                outputChannels = noc
                head = 0
                tail = size
            }
            frames[tail] = frameIndex
            formats[tail] = format
            bufferSizes[tail] = specifiedBufferSize
            outputChannels[tail] = channels?.copyOf()
            tail = (tail + 1) % frames.size
            size++
        }

        fun peekFrame(): Long = frames[head]
        fun peekFormat(): Format = formats[head]!!
        fun peekBufferSize(): Int = bufferSizes[head]
        fun peekOutputChannels(): IntArray? = outputChannels[head]

        fun pop() {
            formats[head] = null
            outputChannels[head] = null
            head = (head + 1) % frames.size
            size--
        }
    }

    private var emitBlock: AudioBlock = AudioBlock(
        channelCount = AudioBlock.DEFAULT_CHANNELS,
        capacityFrames = DEFAULT_CAPACITY_FRAMES,
    )
    private var sliceBlock: AudioBlock = AudioBlock(
        channelCount = AudioBlock.DEFAULT_CHANNELS,
        capacityFrames = DEFAULT_CAPACITY_FRAMES,
    )
    private var emitOffset: Int = 0
    private var emitCount: Int = 0
    private val timeline = FrameTimeline()
    private val boundaryQueue = BoundaryQueue()
    private val formatBoundaryQueue = FormatBoundaryQueue()
    private var inputFrameCursor: Long = 0L
    private var outputFrameCursor: Long = 0L
    private var trimRemaining: Int = 0
    private var linearStreamStarted: Boolean = false
    private var linearWaitingForKernel: Boolean = false
    private var linearWaitStartNs: Long = 0L
    private var usingMinimumFallback: Boolean = false
    private var latchedPhaseMode: PeqPhaseMode = PeqPhaseMode.MINIMUM
    private var latchedLinearQuality: LinearPhaseQuality = LinearPhaseQuality.BALANCED
    private var tailFramesRemaining: Int = 0
    private var tailDrainStarted: Boolean = false
    private var tailDrainComplete: Boolean = false
    private var pendingReconfigure: PendingReconfigure? = null

    private fun isLinearConfigured(): Boolean =
        !isBitPerfectEnabled() &&
            latchedPhaseMode == PeqPhaseMode.LINEAR &&
            linearKernelProvider != null &&
            !usingMinimumFallback

    private fun isLinearHoldingAudio(): Boolean =
        linearStreamStarted &&
            (emitCount > 0 || tailFramesRemaining > 0 || pendingReconfigure != null ||
                trimRemaining > 0 || !formatBoundaryQueue.isEmpty() || outputFrameCursor < inputFrameCursor)

    /**
     * Delivers a newly prepared linear-phase kernel from the background worker.
     * Applies only when this sink is actively playing Linear at the exact matching rate and latched quality.
     */
    fun onLinearKernelReady(sampleRateHz: Int, quality: LinearPhaseQuality, kernel: LinearPhaseKernel) {
        if (linearStreamStarted &&
            !usingMinimumFallback &&
            latchedPhaseMode == PeqPhaseMode.LINEAR &&
            configuredSampleRate == sampleRateHz &&
            latchedLinearQuality == quality
        ) {
            dspChain.linearEq.updateKernel(kernel)
        }
    }

    override fun configure(
        inputFormat: Format,
        specifiedBufferSize: Int,
        outputChannels: IntArray?,
    ) {
        // D5 + Dispatch 10 #6: Same-format configure() in active linear mode keeps EQ history, delay,
        // and timeline intact, but queues the Format so delegate.configure() fires at the exact output
        // boundary (preserving encoderDelay/encoderPadding) after all old frames are accepted.
        val prevFormat = activeFormat
        val isSameLinearFormat = isPrecisionActive &&
            linearStreamStarted &&
            !usingMinimumFallback &&
            !tailDrainStarted &&
            pendingReconfigure == null &&
            prevFormat != null &&
            prevFormat.sampleRate == inputFormat.sampleRate &&
            prevFormat.channelCount == inputFormat.channelCount &&
            prevFormat.pcmEncoding == inputFormat.pcmEncoding &&
            prevFormat.sampleMimeType == inputFormat.sampleMimeType &&
            shouldActivatePrecision(inputFormat)
        if (isSameLinearFormat) {
            formatBoundaryQueue.push(inputFrameCursor, inputFormat, specifiedBufferSize, outputChannels)
            return
        }

        // D6: Different-format configure() drains the old linear tail in the OLD format first.
        if (isPrecisionActive && streaming && linearStreamStarted && !usingMinimumFallback && !tailDrainComplete) {
            pendingReconfigure = PendingReconfigure(inputFormat, specifiedBufferSize, outputChannels)
            if (!tailDrainStarted) {
                tailFramesRemaining = dspChain.linearEq.latencyFrames
                tailDrainStarted = true
                tailDrainComplete = false
            }
            return
        }

        applyConfigureNow(inputFormat, specifiedBufferSize, outputChannels, flushPendingBoundaries = false)
    }

    private fun applyConfigureNow(
        inputFormat: Format,
        specifiedBufferSize: Int,
        outputChannels: IntArray?,
        flushPendingBoundaries: Boolean,
    ) {
        if (flushPendingBoundaries) {
            // Dispatch 10 #5: Fire any loudness boundaries queued at the end of the old stream
            // exactly once after the last old frame and before the first new frame.
            while (!boundaryQueue.isEmpty()) {
                val boundaryMediaId = boundaryQueue.peekMediaId()
                boundaryQueue.pop()
                dspChain.onStreamBoundary(boundaryMediaId)
            }
        }
        activeFormat = inputFormat
        processedEndUs = C.TIME_UNSET
        pendingPresentationTimeUs = C.TIME_UNSET
        pendingAccessUnitCount = 0
        pendingZeroCopyBuffer = null
        timestampedInputTimeUs = C.TIME_UNSET
        framesEmittedForInput = 0L
        streaming = false
        clearLinearTimingState()
        // Dispatch 10 #4: Latch phase mode and quality once per stream at reconfigure time.
        latchedPhaseMode = phaseModeProvider()
        latchedLinearQuality = linearQualityProvider()
        outputByteBuffer.clear()
        outputByteBuffer.flip()
        audioBlock.clear()
        if (isPrecisionActive) {
            dspChain.flushForReconfigure()
        }

        if (shouldActivatePrecision(inputFormat)) {
            val encoding = mapToPcmEncoding(inputFormat.pcmEncoding)
            if (encoding != null) {
                val sampleRate = inputFormat.sampleRate
                val channelCount = inputFormat.channelCount

                // 1. Configure the Float32 DSP chain (skip linear FFT setup when in Minimum mode).
                if (latchedPhaseMode == PeqPhaseMode.LINEAR) {
                    dspChain.configureWithoutLinear(sampleRate, channelCount)
                    dspChain.linearEq.configure(sampleRate, channelCount, latchedLinearQuality)
                } else {
                    dspChain.configureWithoutLinear(sampleRate, channelCount)
                }

                // 2. Ensure internal buffers are sized for max frames and channel count
                ensureBuffers(channelCount)
                configuredSampleRate = sampleRate

                // 3. Determine target output encoding and configure delegate sink with safe fallback
                val floatFormat = inputFormat.buildUpon()
                    .setPcmEncoding(C.ENCODING_PCM_FLOAT)
                    .build()
                val pcm16Format = inputFormat.buildUpon()
                    .setPcmEncoding(C.ENCODING_PCM_16BIT)
                    .build()

                val targetEncoding = resolveTargetEncoding(
                    preferred = preferredOutputEncodingProvider?.invoke(inputFormat),
                    inputFormat = inputFormat,
                    floatFormat = floatFormat,
                )

                val fallbackOrder = buildList {
                    add(targetEncoding)
                    if (targetEncoding == PcmEncoding.PCM_24BIT_PACKED && floatIsNative(floatFormat)) {
                        add(PcmEncoding.PCM_FLOAT)
                    }
                    if (targetEncoding != PcmEncoding.PCM_16BIT) {
                        add(PcmEncoding.PCM_16BIT)
                    }
                }
                for (candidate in fallbackOrder) {
                    val candidateFormat = when (candidate) {
                        PcmEncoding.PCM_16BIT -> pcm16Format
                        PcmEncoding.PCM_FLOAT -> floatFormat
                        else -> inputFormat.buildUpon().setPcmEncoding(candidate.toMedia3PcmEncoding()).build()
                    }
                    if (tryConfigureDelegate(candidateFormat, encoding, candidate, specifiedBufferSize, outputChannels)) {
                        return
                    }
                }
                isPrecisionActive = false
                inputPcmEncoding = null
                targetOutputEncoding = null
            }
        }

        // Fallback / legacy mode: forward configuration unchanged.
        dspChain.parametricEq.flush()
        isPrecisionActive = false
        inputPcmEncoding = null
        targetOutputEncoding = null
        if (isAudible()) {
            com.varun.obsidian.core.sources.NerdStats.recordDecodedPcmFormat(
                inputFormat.sampleRate,
                inputFormat.channelCount,
            )
            AudioOutputStatus.publishOutputExactness(exact = false, detail = null)
            AudioOutputStatus.publishDsp(
                decoderOutputEncoding = inputFormat.pcmEncoding.takeIf { Util.isEncodingLinearPcm(it) }?.let { encodingLabel(it) },
                dspFormat = "None (Passthrough)",
                dspAvailable = false,
            )
        }
        delegate.configure(inputFormat, specifiedBufferSize, outputChannels)
        logConfig(
            precisionActive = false,
            inputEncoding = inputFormat.pcmEncoding.toString(),
            sampleRate = inputFormat.sampleRate,
            channelCount = inputFormat.channelCount,
            targetOutputEncoding = "NONE",
            enableFloatOutput = enableFloatOutput,
            delegateEncoding = inputFormat.pcmEncoding,
        )
    }

    override fun handleBuffer(
        inputBuffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        if (!isPrecisionActive) {
            return delegate.handleBuffer(inputBuffer, presentationTimeUs, encodedAccessUnitCount)
        }

        val inEncoding = inputPcmEncoding ?: return delegate.handleBuffer(
            inputBuffer,
            presentationTimeUs,
            encodedAccessUnitCount,
        )
        val outEncoding = targetOutputEncoding ?: return delegate.handleBuffer(
            inputBuffer,
            presentationTimeUs,
            encodedAccessUnitCount,
        )

        val channelCount = audioBlock.channelCount
        val bytesPerFrame = inEncoding.bytesPerFrame(channelCount)
        if (bytesPerFrame <= 0) return true
        streaming = true

        // 1. Drain pending output from previous cycle if delegate had backpressure
        if (!drainPendingOutputByteBuffer()) {
            return false
        }

        // 1b. Drain any pending post-convolver slice, due format boundaries, or old-format tail / reconfigure.
        if (!applyDueFormatBoundaries(outEncoding, inEos = false)) return false
        if (emitCount > 0 && !drainEmitBlock(outEncoding, inEos = false)) {
            return false
        }
        if (tailDrainStarted && !tailDrainComplete) {
            if (!drainLinearTail(outEncoding, inEos = false)) {
                return false
            }
            if (!applyDueFormatBoundaries(outEncoding, inEos = false)) return false
            tailDrainComplete = true
            val pending = pendingReconfigure
            if (pending != null) {
                pendingReconfigure = null
                runDeferredConfigure(inEos = false) {
                    applyConfigureNow(
                        pending.inputFormat,
                        pending.specifiedBufferSize,
                        pending.outputChannels,
                        flushPendingBoundaries = true,
                    )
                }
                return handleBuffer(inputBuffer, presentationTimeUs, encodedAccessUnitCount)
            }
        }

        // 2. Output buffer is drained; process available input in blocks.
        //    A decoder buffer larger than the block capacity is split, and each
        //    sub-block carries its own timestamp: handing the delegate the same
        //    presentation time for every piece makes its expected-position check
        //    drift by one block each time, and past 200ms of accumulated drift it
        //    raises UnexpectedDiscontinuityException and resyncs the clock.
        if (presentationTimeUs != timestampedInputTimeUs) {
            timestampedInputTimeUs = presentationTimeUs
            framesEmittedForInput = 0L
        }
        val activeZeroCopyBuffer = pendingZeroCopyBuffer
        if (activeZeroCopyBuffer != null && activeZeroCopyBuffer !== inputBuffer) {
            pendingZeroCopyBuffer = null
        }

        if (activeZeroCopyBuffer === inputBuffer || canZeroCopyPassthrough(inEncoding, outEncoding)) {
            if (inputBuffer.remaining() < bytesPerFrame) {
                inputBuffer.position(inputBuffer.limit())
                pendingZeroCopyBuffer = null
                return true
            }
            val startPos = inputBuffer.position()
            val blockTimeUs = advanceTimestamp(presentationTimeUs, framesEmittedForInput)
            val blockAccessUnits = if (framesEmittedForInput == 0L) encodedAccessUnitCount else 0
            val consumed = delegate.handleBuffer(
                inputBuffer,
                blockTimeUs,
                blockAccessUnits,
            )
            val consumedFrames = ((inputBuffer.position() - startPos).coerceAtLeast(0) / bytesPerFrame).toLong()
            if (consumedFrames > 0L) {
                framesEmittedForInput += consumedFrames
                if (blockTimeUs != C.TIME_UNSET && configuredSampleRate > 0) {
                    processedEndUs = blockTimeUs + Util.sampleCountToDurationUs(consumedFrames, configuredSampleRate)
                }
            }
            if (!consumed) {
                if (inputBuffer.hasRemaining()) {
                    pendingZeroCopyBuffer = inputBuffer
                } else {
                    pendingZeroCopyBuffer = null
                }
                return false
            }
            if (inputBuffer.remaining() in 1 until bytesPerFrame) {
                inputBuffer.position(inputBuffer.limit())
            }
            val fullyDrained = !inputBuffer.hasRemaining()
            pendingZeroCopyBuffer = if (fullyDrained) null else inputBuffer
            return fullyDrained
        }

        // B4 + Dispatch 10 #2: In linear mode, hold input ONLY before the first kernel of a stream.
        // After linearStreamStarted, a missing kernel keeps playing the current kernel and crossfades
        // when the new one arrives. Use an explicit boolean flag for waiting (never clock == 0L).
        if (isLinearConfigured()) {
            val kernel = linearKernelProvider?.invoke(configuredSampleRate, latchedLinearQuality)
            if (!linearStreamStarted) {
                if (kernel == null) {
                    val nowNs = monotonicClockNs()
                    if (!linearWaitingForKernel) {
                        linearWaitingForKernel = true
                        linearWaitStartNs = nowNs
                    }
                    if (nowNs - linearWaitStartNs >= LINEAR_KERNEL_TIMEOUT_NS) {
                        usingMinimumFallback = true
                        linearWaitingForKernel = false
                        ObsidianLog.w(
                            TAG,
                            "Linear-phase EQ kernel timed out after 1s at ${configuredSampleRate}Hz; falling back to minimum-phase EQ for this stream",
                        )
                    } else {
                        return false
                    }
                } else {
                    linearWaitingForKernel = false
                    dspChain.linearEq.snapKernel(kernel)
                    trimRemaining = dspChain.linearEq.latencyFrames
                    linearStreamStarted = true
                }
            } else if (kernel != null) {
                dspChain.linearEq.updateKernel(kernel)
            }
        }

        val useLinear = isLinearConfigured() && linearStreamStarted

        while (inputBuffer.remaining() >= bytesPerFrame) {
            val availableFrames = inputBuffer.remaining() / bytesPerFrame
            if (availableFrames <= 0) break

            val framesToRead = minOf(availableFrames, audioBlock.capacityFrames)
            val decodedFrames = PcmBoundary.decode(
                inputBuffer = inputBuffer,
                encoding = inEncoding,
                destinationBlock = audioBlock,
                maxFrames = framesToRead,
            )
            if (decodedFrames <= 0) break

            if (BuildConfig.DEBUG) {
                processCounter++
                if (processCounter == 1L || processCounter % 500L == 0L) {
                    try {
                        val count = processCounter
                        val active = isPrecisionActive
                        val inEnc = inEncoding.name
                        val outEnc = outEncoding.name
                        val frames = decodedFrames
                        Log.d(
                            TAG,
                            "handleBuffer() #$count precisionActive=$active linear=$useLinear inEnc=$inEnc outEnc=$outEnc frames=$frames",
                        )
                    } catch (_: Throwable) {
                    }
                }
            }

            val blockTimeUs = advanceTimestamp(presentationTimeUs, framesEmittedForInput)
            val blockAccessUnits = if (framesEmittedForInput == 0L) encodedAccessUnitCount else 0
            framesEmittedForInput += decodedFrames

            if (useLinear) {
                timeline.append(inputFrameCursor, decodedFrames, blockTimeUs, blockAccessUnits)
                inputFrameCursor += decodedFrames.toLong()

                dspChain.processSpatial(audioBlock)
                val t0 = if (onProcessDurationNs != null) System.nanoTime() else 0L
                dspChain.processEq(audioBlock, useLinear = true)
                if (onProcessDurationNs != null) onProcessDurationNs.invoke(System.nanoTime() - t0)

                val keptFrames = stageLinearOutput(audioBlock, decodedFrames)
                if (keptFrames > 0 && !drainEmitBlock(outEncoding, inEos = false)) {
                    return false
                }
            } else {
                // Minimum-phase path (unchanged timing).
                dspChain.processSpatial(audioBlock)
                val t0 = if (onProcessDurationNs != null) System.nanoTime() else 0L
                dspChain.processEq(audioBlock, useLinear = false)
                if (onProcessDurationNs != null) onProcessDurationNs.invoke(System.nanoTime() - t0)
                dspChain.processPostEq(audioBlock)

                outputByteBuffer.clear()
                PcmBoundary.encode(
                    sourceBlock = audioBlock,
                    encoding = outEncoding,
                    outputBuffer = outputByteBuffer,
                )
                outputByteBuffer.flip()

                if (blockTimeUs != C.TIME_UNSET && configuredSampleRate > 0) {
                    processedEndUs = blockTimeUs + Util.sampleCountToDurationUs(decodedFrames.toLong(), configuredSampleRate)
                }
                pendingPresentationTimeUs = blockTimeUs
                pendingAccessUnitCount = blockAccessUnits

                val consumed = delegate.handleBuffer(
                    outputByteBuffer,
                    blockTimeUs,
                    blockAccessUnits,
                )

                if (!consumed || outputByteBuffer.hasRemaining()) {
                    // Delegate could not accept all output frames in this cycle
                    return false
                }
            }
        }

        // Drop any incomplete trailing frame bytes so we don't stall
        if (inputBuffer.remaining() in 1 until bytesPerFrame) {
            inputBuffer.position(inputBuffer.limit())
        }

        return !inputBuffer.hasRemaining() && !outputByteBuffer.hasRemaining()
    }

    /** [presentationTimeUs] moved on by [frames], or left alone when the rate is unknown. */
    private fun advanceTimestamp(presentationTimeUs: Long, frames: Long): Long {
        if (frames <= 0L || configuredSampleRate <= 0 || presentationTimeUs == C.TIME_UNSET) {
            return presentationTimeUs
        }
        return presentationTimeUs + Util.sampleCountToDurationUs(frames, configuredSampleRate)
    }

    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        if (streaming) {
            if (linearStreamStarted && !usingMinimumFallback) {
                boundaryQueue.push(inputFrameCursor, dspChain.loudness.nextMediaId)
            } else {
                dspChain.onStreamBoundary()
            }
        }
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val position = super.getCurrentPositionUs(sourceEnded)
        val processed = processedEndUs
        if (position != AudioSink.CURRENT_POSITION_NOT_SET && processed != C.TIME_UNSET) {
            dspChain.transition.leadUs = (processed - position).coerceAtLeast(0L)
        }
        return position
    }

    override fun flush() {
        processedEndUs = C.TIME_UNSET
        dspChain.transition.leadUs = 0L
        streaming = false
        clearLinearTimingState()
        latchedPhaseMode = phaseModeProvider()
        latchedLinearQuality = linearQualityProvider()
        outputByteBuffer.clear()
        outputByteBuffer.flip()
        audioBlock.clear()
        pendingPresentationTimeUs = C.TIME_UNSET
        pendingAccessUnitCount = 0
        pendingZeroCopyBuffer = null
        timestampedInputTimeUs = C.TIME_UNSET
        framesEmittedForInput = 0L
        if (isPrecisionActive) {
            dspChain.flush()
        }
        delegate.flush()
    }

    override fun reset() {
        processedEndUs = C.TIME_UNSET
        dspChain.transition.leadUs = 0L
        streaming = false
        processCounter = 0L
        clearLinearTimingState()
        latchedPhaseMode = phaseModeProvider()
        latchedLinearQuality = linearQualityProvider()
        outputByteBuffer.clear()
        outputByteBuffer.flip()
        audioBlock.clear()
        pendingPresentationTimeUs = C.TIME_UNSET
        pendingAccessUnitCount = 0
        pendingZeroCopyBuffer = null
        timestampedInputTimeUs = C.TIME_UNSET
        framesEmittedForInput = 0L
        if (isPrecisionActive) {
            dspChain.reset()
        }
        isPrecisionActive = false
        inputPcmEncoding = null
        targetOutputEncoding = null
        activeFormat = null
        configuredSampleRate = 0
        if (isAudible()) {
            AudioOutputStatus.publishOutputExactness(exact = false, detail = null)
            AudioOutputStatus.publishDsp(
                decoderOutputEncoding = null,
                dspFormat = "Float32",
                dspAvailable = true,
            )
        }
        delegate.reset()
    }

    override fun handleDiscontinuity() {
        processedEndUs = C.TIME_UNSET
        pendingPresentationTimeUs = C.TIME_UNSET
        pendingAccessUnitCount = 0
        pendingZeroCopyBuffer = null
        timestampedInputTimeUs = C.TIME_UNSET
        framesEmittedForInput = 0L
        streaming = false
        clearLinearTimingState()
        outputByteBuffer.clear()
        outputByteBuffer.flip()
        audioBlock.clear()
        if (isPrecisionActive) {
            dspChain.flush()
        }
        delegate.handleDiscontinuity()
    }

    /**
     * Re-publishes telemetry to [AudioOutputStatus] for the currently active format and encoding.
     * Called when a player transitions to audible/active role to ensure the UI badge and DSP status
     * reflect the active format without waiting for a re-configure.
     */
    fun refreshTelemetry() {
        if (!isAudible()) return
        val inEncoding = inputPcmEncoding
        val outEncoding = targetOutputEncoding
        if (isPrecisionActive && inEncoding != null && outEncoding != null) {
            publishTelemetry(inEncoding, outEncoding)
        } else {
            val format = activeFormat
            AudioOutputStatus.publishOutputExactness(exact = false, detail = null)
            AudioOutputStatus.publishDsp(
                decoderOutputEncoding = format?.pcmEncoding?.takeIf { Util.isEncodingLinearPcm(it) }?.let { encodingLabel(it) },
                dspFormat = "None (Passthrough)",
                dspAvailable = false,
            )
        }
    }

    override fun playToEndOfStream() {
        if (isPrecisionActive) {
            if (!drainPendingOutputByteBuffer()) return
            val outEncoding = targetOutputEncoding
            if (outEncoding != null) {
                if (!applyDueFormatBoundaries(outEncoding, inEos = true)) return
                if (emitCount > 0 && !drainEmitBlock(outEncoding, inEos = true)) return
                if (linearStreamStarted && !usingMinimumFallback && !tailDrainComplete) {
                    if (!tailDrainStarted) {
                        tailFramesRemaining = dspChain.linearEq.latencyFrames
                        tailDrainStarted = true
                    }
                    if (!drainLinearTail(outEncoding, inEos = true)) return
                    if (!applyDueFormatBoundaries(outEncoding, inEos = true)) return
                    tailDrainComplete = true
                    val pending = pendingReconfigure
                    if (pending != null) {
                        pendingReconfigure = null
                        runDeferredConfigure(inEos = true) {
                            applyConfigureNow(
                                pending.inputFormat,
                                pending.specifiedBufferSize,
                                pending.outputChannels,
                                flushPendingBoundaries = true,
                            )
                        }
                        return
                    }
                }
            }
        }
        // Dispatch 10 #1: Forward EVERY playToEndOfStream() call once our own tail is out.
        delegate.playToEndOfStream()
    }

    override fun isEnded(): Boolean {
        if (isPrecisionActive &&
            (outputByteBuffer.hasRemaining() || emitCount > 0 || tailFramesRemaining > 0 || pendingReconfigure != null ||
                (linearStreamStarted && !usingMinimumFallback && tailDrainStarted && !tailDrainComplete))
        ) {
            return false
        }
        return delegate.isEnded()
    }

    override fun hasPendingData(): Boolean {
        if (isPrecisionActive &&
            (outputByteBuffer.hasRemaining() || emitCount > 0 || tailFramesRemaining > 0 || pendingReconfigure != null ||
                (linearStreamStarted && !usingMinimumFallback && tailDrainStarted && !tailDrainComplete))
        ) {
            return true
        }
        return delegate.hasPendingData()
    }

    private fun clearLinearTimingState() {
        emitOffset = 0
        emitCount = 0
        timeline.clear()
        boundaryQueue.clear()
        formatBoundaryQueue.clear()
        inputFrameCursor = 0L
        outputFrameCursor = 0L
        trimRemaining = 0
        linearStreamStarted = false
        linearWaitingForKernel = false
        linearWaitStartNs = 0L
        usingMinimumFallback = false
        tailFramesRemaining = 0
        tailDrainStarted = false
        tailDrainComplete = false
        pendingReconfigure = null
    }

    private fun runDeferredConfigure(inEos: Boolean, block: () -> Unit) {
        try {
            block()
        } catch (e: AudioSink.ConfigurationException) {
            if (inEos) {
                throw AudioSink.WriteException(
                    PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
                    e.format,
                    /* isRecoverable = */ false,
                ).apply { initCause(e) }
            } else {
                throw AudioSink.InitializationException(
                    e.message ?: "Deferred audio sink configuration failed",
                    0,
                    e.format,
                    /* isRecoverable = */ false,
                    e,
                )
            }
        }
    }

    private fun applyDueFormatBoundaries(outEncoding: PcmEncoding, inEos: Boolean): Boolean {
        if (outputByteBuffer.hasRemaining()) return false
        while (!formatBoundaryQueue.isEmpty() && formatBoundaryQueue.peekFrame() <= outputFrameCursor) {
            val fmt = formatBoundaryQueue.peekFormat()
            val bufSize = formatBoundaryQueue.peekBufferSize()
            val outCh = formatBoundaryQueue.peekOutputChannels()
            formatBoundaryQueue.pop()
            val delegateFormat = fmt.buildUpon()
                .setPcmEncoding(outEncoding.toMedia3PcmEncoding())
                .build()
            runDeferredConfigure(inEos) {
                delegate.configure(delegateFormat, bufSize, outCh)
            }
            activeFormat = fmt
        }
        return true
    }

    private fun drainPendingOutputByteBuffer(): Boolean {
        if (!outputByteBuffer.hasRemaining()) return true
        val consumed = delegate.handleBuffer(
            outputByteBuffer,
            pendingPresentationTimeUs,
            pendingAccessUnitCount,
        )
        return consumed && !outputByteBuffer.hasRemaining()
    }

    private fun stageLinearOutput(sourceBlock: AudioBlock, frameCount: Int): Int {
        val trim = minOf(trimRemaining, frameCount)
        trimRemaining -= trim
        val kept = frameCount - trim
        if (kept <= 0) return 0
        emitBlock.reset(0)
        emitBlock.copyFrom(
            source = sourceBlock,
            sourceStartFrame = trim,
            destStartFrame = 0,
            frames = kept,
        )
        emitOffset = 0
        emitCount = kept
        return kept
    }

    private fun drainEmitBlock(outEncoding: PcmEncoding, inEos: Boolean): Boolean {
        while (emitCount > 0) {
            // Apply queued same-format configure() boundaries strictly after all old frames are accepted.
            if (!applyDueFormatBoundaries(outEncoding, inEos)) return false

            // D8 + Dispatch 10 #5: Fire LoudnessProcessor.onStreamBoundary(mediaId) at the exact boundary
            // frame without overwriting a newer loudness.nextMediaId.
            while (!boundaryQueue.isEmpty() && boundaryQueue.peekFrame() <= outputFrameCursor) {
                val boundaryMediaId = boundaryQueue.peekMediaId()
                boundaryQueue.pop()
                dspChain.onStreamBoundary(boundaryMediaId)
            }

            var sliceFrames = emitCount
            if (!formatBoundaryQueue.isEmpty()) {
                val untilFmtBoundary = formatBoundaryQueue.peekFrame() - outputFrameCursor
                if (untilFmtBoundary in 1 until sliceFrames.toLong()) {
                    sliceFrames = untilFmtBoundary.toInt()
                }
            }
            if (!boundaryQueue.isEmpty()) {
                val untilBoundary = boundaryQueue.peekFrame() - outputFrameCursor
                if (untilBoundary in 1 until sliceFrames.toLong()) {
                    sliceFrames = untilBoundary.toInt()
                }
            }

            val sliceTimeUs: Long
            val sliceAccessUnits: Int
            if (!timeline.isEmpty()) {
                val segAvail = timeline.headLength()
                if (segAvail in 1 until sliceFrames) {
                    sliceFrames = segAvail
                }
                sliceTimeUs = timeline.headStartTimeUs()
                sliceAccessUnits = timeline.headAccessUnits()
            } else {
                sliceTimeUs = C.TIME_UNSET
                sliceAccessUnits = 0
            }

            sliceBlock.reset(0)
            sliceBlock.copyFrom(
                source = emitBlock,
                sourceStartFrame = emitOffset,
                destStartFrame = 0,
                frames = sliceFrames,
            )
            dspChain.processPostEq(sliceBlock)

            outputByteBuffer.clear()
            PcmBoundary.encode(
                sourceBlock = sliceBlock,
                encoding = outEncoding,
                outputBuffer = outputByteBuffer,
            )
            outputByteBuffer.flip()

            if (!timeline.isEmpty()) {
                timeline.consumeWithRate(sliceFrames, configuredSampleRate)
            }
            emitOffset += sliceFrames
            emitCount -= sliceFrames
            outputFrameCursor += sliceFrames.toLong()

            if (sliceTimeUs != C.TIME_UNSET && configuredSampleRate > 0) {
                processedEndUs = sliceTimeUs + Util.sampleCountToDurationUs(sliceFrames.toLong(), configuredSampleRate)
            }
            pendingPresentationTimeUs = sliceTimeUs
            pendingAccessUnitCount = sliceAccessUnits

            val consumed = delegate.handleBuffer(
                outputByteBuffer,
                sliceTimeUs,
                sliceAccessUnits,
            )
            if (!consumed || outputByteBuffer.hasRemaining()) {
                return false
            }
        }
        emitOffset = 0
        return applyDueFormatBoundaries(outEncoding, inEos)
    }

    private fun drainLinearTail(outEncoding: PcmEncoding, inEos: Boolean): Boolean {
        while (tailFramesRemaining > 0) {
            val chunkFrames = minOf(tailFramesRemaining, audioBlock.capacityFrames)
            audioBlock.reset(chunkFrames)
            audioBlock.samples.fill(0f, 0, chunkFrames * audioBlock.channelCount)
            val t0 = if (onProcessDurationNs != null) System.nanoTime() else 0L
            dspChain.processEq(audioBlock, useLinear = true)
            if (onProcessDurationNs != null) onProcessDurationNs.invoke(System.nanoTime() - t0)
            tailFramesRemaining -= chunkFrames

            val kept = stageLinearOutput(audioBlock, chunkFrames)
            if (kept > 0 && !drainEmitBlock(outEncoding, inEos)) {
                return false
            }
        }
        return !outputByteBuffer.hasRemaining() && emitCount == 0
    }

    override fun supportsFormat(format: Format): Boolean =
        getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    /**
     * How well this sink can carry [format].
     */
    override fun getFormatSupport(format: Format): Int {
        if (shouldActivatePrecision(format)) {
            val pcm16Format = format.buildUpon()
                .setPcmEncoding(C.ENCODING_PCM_16BIT)
                .build()
            val floatFormat = format.buildUpon()
                .setPcmEncoding(C.ENCODING_PCM_FLOAT)
                .build()
            val pcm16Playable =
                delegate.getFormatSupport(pcm16Format) != AudioSink.SINK_FORMAT_UNSUPPORTED
            val floatIsNative = floatIsNative(floatFormat)

            if (format.pcmEncoding == C.ENCODING_PCM_FLOAT) {
                return when {
                    floatIsNative -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                    pcm16Playable -> AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING
                    else -> AudioSink.SINK_FORMAT_UNSUPPORTED
                }
            }
            if (floatIsNative || pcm16Playable) {
                // PrecisionAudioSink natively consumes every supported linear PCM input
                // encoding (Float32, PCM16, PCM24, PCM32) straight into its canonical
                // Float32 AudioBlock, without requiring Media3 to transcode first.
                return AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
            }
        }
        return delegate.getFormatSupport(format)
    }

    private fun tryConfigureDelegate(
        delegateFormat: Format,
        inEncoding: PcmEncoding,
        targetEncoding: PcmEncoding,
        specifiedBufferSize: Int,
        outputChannels: IntArray?,
    ): Boolean {
        return try {
            delegate.configure(delegateFormat, specifiedBufferSize, outputChannels)
            if (isAudible()) {
                onTargetConfigured?.invoke(delegateFormat, targetEncoding)
            }
            inputPcmEncoding = inEncoding
            targetOutputEncoding = targetEncoding
            isPrecisionActive = true
            publishTelemetry(inEncoding, targetEncoding)
            logConfig(
                precisionActive = true,
                inputEncoding = inEncoding.name,
                sampleRate = delegateFormat.sampleRate,
                channelCount = delegateFormat.channelCount,
                targetOutputEncoding = targetEncoding.name,
                enableFloatOutput = enableFloatOutput,
                delegateEncoding = delegateFormat.pcmEncoding,
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun canZeroCopyPassthrough(inEncoding: PcmEncoding, outEncoding: PcmEncoding): Boolean =
        isBitPerfectEnabled() &&
            inEncoding == outEncoding &&
            !dspChain.spatial.enabled &&
            !dspChain.parametricEq.isActiveOrFading &&
            !isLinearHoldingAudio() &&
            !dspChain.transition.isFiltering &&
            dspChain.loudness.isZeroGainParked()

    private fun floatIsNative(floatFormat: Format): Boolean =
        enableFloatOutput &&
            delegate.getFormatSupport(floatFormat) == AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY

    private fun resolveTargetEncoding(
        preferred: PcmEncoding?,
        inputFormat: Format,
        floatFormat: Format,
    ): PcmEncoding {
        val wantsAbove16Bit = when (preferred) {
            PcmEncoding.PCM_16BIT -> return PcmEncoding.PCM_16BIT
            PcmEncoding.PCM_24BIT_PACKED -> {
                val pcm24Format = inputFormat.buildUpon()
                    .setPcmEncoding(C.ENCODING_PCM_24BIT)
                    .build()
                if (delegate.getFormatSupport(pcm24Format) == AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY) {
                    return PcmEncoding.PCM_24BIT_PACKED
                }
                true
            }
            PcmEncoding.PCM_FLOAT, PcmEncoding.PCM_32BIT -> true
            null -> enableFloatOutput
        }
        return if (wantsAbove16Bit && floatIsNative(floatFormat)) {
            PcmEncoding.PCM_FLOAT
        } else {
            PcmEncoding.PCM_16BIT
        }
    }

    private fun shouldActivatePrecision(format: Format): Boolean {
        val sampleMimeType = format.sampleMimeType
        if (sampleMimeType != null && sampleMimeType != MimeTypes.AUDIO_RAW) return false
        if (!Util.isEncodingLinearPcm(format.pcmEncoding)) return false
        if (mapToPcmEncoding(format.pcmEncoding) == null) return false
        if (format.channelCount !in 1..MAX_CHANNELS) return false
        if (format.sampleRate <= 0) return false
        return true
    }

    private fun ensureBuffers(channelCount: Int) {
        if (audioBlock.channelCount != channelCount) {
            audioBlock = AudioBlock(channelCount = channelCount, capacityFrames = DEFAULT_CAPACITY_FRAMES)
            emitBlock = AudioBlock(channelCount = channelCount, capacityFrames = DEFAULT_CAPACITY_FRAMES)
            sliceBlock = AudioBlock(channelCount = channelCount, capacityFrames = DEFAULT_CAPACITY_FRAMES)
        } else {
            audioBlock.reset(0)
            emitBlock.reset(0)
            sliceBlock.reset(0)
        }

        val requiredCapacity = audioBlock.capacityFrames * channelCount * PcmEncoding.PCM_FLOAT.bytesPerSample
        if (outputByteBuffer.capacity() < requiredCapacity) {
            outputByteBuffer = ByteBuffer.allocateDirect(requiredCapacity).order(ByteOrder.nativeOrder())
        }
        outputByteBuffer.clear()
        outputByteBuffer.flip()
    }

    private fun publishOutputExactness(source: PcmEncoding, target: PcmEncoding) {
        val exact = when (source) {
            PcmEncoding.PCM_16BIT -> target == PcmEncoding.PCM_16BIT
            PcmEncoding.PCM_24BIT_PACKED -> target == PcmEncoding.PCM_24BIT_PACKED || target == PcmEncoding.PCM_FLOAT
            PcmEncoding.PCM_FLOAT -> target == PcmEncoding.PCM_FLOAT
            PcmEncoding.PCM_32BIT -> false
        }
        val sourceLabel = encodingLabel(mapFromPcmEncoding(source))
        val detail = when {
            exact && canZeroCopyPassthrough(source, target) ->
                "$sourceLabel → ${encodingLabel(mapFromPcmEncoding(target))} (Bit-Exact)"
            exact -> "$sourceLabel → ${encodingLabel(mapFromPcmEncoding(target))}"
            source == PcmEncoding.PCM_32BIT ->
                "32-bit PCM exceeds what AudioTrack can carry; 8 bits lost"
            else -> "$sourceLabel → 16-bit; this route cannot open a float track"
        }
        AudioOutputStatus.publishOutputExactness(exact = exact, detail = detail)
    }

    private fun publishTelemetry(inEncoding: PcmEncoding, outEncoding: PcmEncoding) {
        if (!isAudible()) return
        val fmt = activeFormat
        if (fmt != null) {
            com.varun.obsidian.core.sources.NerdStats.recordDecodedPcmFormat(
                fmt.sampleRate,
                fmt.channelCount,
            )
        }
        publishOutputExactness(inEncoding, outEncoding)
        val isBitExactBypass = canZeroCopyPassthrough(inEncoding, outEncoding)
        AudioOutputStatus.publishDsp(
            decoderOutputEncoding = encodingLabel(mapFromPcmEncoding(inEncoding)),
            dspFormat = if (isBitExactBypass) "Bit-Exact Bypass" else "Float32",
            dspAvailable = true,
        )
    }

    private fun logConfig(
        precisionActive: Boolean,
        inputEncoding: String,
        sampleRate: Int,
        channelCount: Int,
        targetOutputEncoding: String,
        enableFloatOutput: Boolean,
        delegateEncoding: Int,
    ) {
        if (BuildConfig.DEBUG) {
            try {
                Log.d(
                    TAG,
                    "configure() precisionActive=$precisionActive inputEncoding=$inputEncoding sr=$sampleRate ch=$channelCount targetOutputEncoding=$targetOutputEncoding enableFloatOutput=$enableFloatOutput delegateEncoding=$delegateEncoding",
                )
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "PrecisionAudioSink"
        const val DEFAULT_CAPACITY_FRAMES: Int = 4096
        const val MAX_CHANNELS: Int = 8
        private const val LINEAR_KERNEL_TIMEOUT_NS: Long = 1_000_000_000L

        fun encodingLabel(pcmEncoding: Int): String = when (pcmEncoding) {
            C.ENCODING_PCM_16BIT -> "16-bit PCM"
            C.ENCODING_PCM_24BIT -> "24-bit PCM"
            C.ENCODING_PCM_32BIT -> "32-bit PCM"
            C.ENCODING_PCM_FLOAT -> "Float32"
            else -> "Non-PCM"
        }

        fun mapToPcmEncoding(pcmEncoding: Int): PcmEncoding? = when (pcmEncoding) {
            C.ENCODING_PCM_16BIT -> PcmEncoding.PCM_16BIT
            C.ENCODING_PCM_24BIT -> PcmEncoding.PCM_24BIT_PACKED
            C.ENCODING_PCM_32BIT -> PcmEncoding.PCM_32BIT
            C.ENCODING_PCM_FLOAT -> PcmEncoding.PCM_FLOAT
            else -> null
        }

        fun mapFromPcmEncoding(pcmEncoding: PcmEncoding): Int = when (pcmEncoding) {
            PcmEncoding.PCM_16BIT -> C.ENCODING_PCM_16BIT
            PcmEncoding.PCM_24BIT_PACKED -> C.ENCODING_PCM_24BIT
            PcmEncoding.PCM_32BIT -> C.ENCODING_PCM_32BIT
            PcmEncoding.PCM_FLOAT -> C.ENCODING_PCM_FLOAT
        }

        fun PcmEncoding.toMedia3PcmEncoding(): Int = mapFromPcmEncoding(this)
    }
}
