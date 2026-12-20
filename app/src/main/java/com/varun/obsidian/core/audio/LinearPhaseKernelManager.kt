package com.varun.obsidian.core.audio

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Phase response mode for the parametric EQ.
 * [MINIMUM] is the default (low-latency biquad cascade in [ParametricEqProcessor]).
 * [LINEAR] uses [LinearPhaseFirDesigner] + [PartitionedConvolver].
 */
enum class PeqPhaseMode {
    MINIMUM,
    LINEAR,
}

/**
 * Manages background linear-phase FIR kernel design, latest-only coalescing,
 * and a small bounded LRU cache shared by both player sinks.
 *
 * - Runs all FIR designs on one dedicated background thread (never the audio thread).
 * - Coalesces rapid updates so queued drags are never designed redundantly.
 * - Pre-prepares 44.1 kHz, 48 kHz, and the active sample rate.
 * - Calculates `achievedMaxErrorDb` once settings settle after dragging.
 */
class LinearPhaseKernelManager(
    private val maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val settleDelayMs: Long = DEFAULT_SETTLE_DELAY_MS,
    private val onStateChanged: (preparing: Boolean, achievedMaxErrorDb: Double) -> Unit = { _, _ -> },
    private val onKernelReady: (sampleRateHz: Int, quality: LinearPhaseQuality, kernel: LinearPhaseKernel) -> Unit = { _, _, _ -> },
) {
    data class CacheKey(
        val snapshot: ParametricEqSnapshot,
        val sampleRateHz: Int,
        val quality: LinearPhaseQuality,
    )

    private data class BuildRequest(
        val snapshot: ParametricEqSnapshot,
        val currentSampleRateHz: Int,
        val quality: LinearPhaseQuality,
        val computeError: Boolean,
        val generation: Long,
    )

    private val lock = Any()
    private val generation = AtomicLong(0L)
    private val cache = object : LinkedHashMap<CacheKey, LinearPhaseKernel>(maxCacheEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, LinearPhaseKernel>?): Boolean =
            size > maxCacheEntries
    }
    private val identityCache = HashMap<Pair<Int, LinearPhaseQuality>, LinearPhaseKernel>()

    private var latestRequest: BuildRequest? = null
    private var workerScheduled: Boolean = false
    private var activeSnapshot: ParametricEqSnapshot = ParametricEqSnapshot.BYPASS
    private var activeQuality: LinearPhaseQuality = LinearPhaseQuality.BALANCED
    private var activeSampleRateHz: Int = 48_000
    private var lastErrorDb: Double = 0.0
    private var settleFuture: ScheduledFuture<*>? = null

    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "obsidian-linear-peq").apply { isDaemon = true }
    }

    /** Returns an immutable identity (pure-delay) kernel for [sampleRateHz] and [quality]. */
    fun identityKernel(sampleRateHz: Int, quality: LinearPhaseQuality): LinearPhaseKernel =
        synchronized(lock) {
            val key = sampleRateHz to quality
            identityCache[key] ?: LinearPhaseFirDesigner.identity(sampleRateHz, quality).also {
                identityCache[key] = it
            }
        }

    /**
     * Returns the cached kernel matching [snapshot], [sampleRateHz], and [quality],
     * or `null` if it is not yet built. Never blocks or designs on the calling thread.
     */
    fun getCachedKernel(
        snapshot: ParametricEqSnapshot,
        sampleRateHz: Int,
        quality: LinearPhaseQuality,
    ): LinearPhaseKernel? {
        if (sampleRateHz <= 0) return null
        if (!snapshot.enabled || !snapshot.hasActiveBand) {
            return identityKernel(sampleRateHz, quality)
        }
        return synchronized(lock) {
            cache[CacheKey(snapshot, sampleRateHz, quality)]
        }
    }

    /**
     * Requests kernels for 44.1 kHz, 48 kHz, and [currentSampleRateHz].
     * Rapid calls overwrite the pending request slot so old drags are skipped.
     */
    fun requestKernels(
        snapshot: ParametricEqSnapshot,
        currentSampleRateHz: Int,
        quality: LinearPhaseQuality,
        isDrag: Boolean = false,
    ) {
        val sr = if (currentSampleRateHz > 0) currentSampleRateHz else 48_000
        val gen = generation.incrementAndGet()

        if (!snapshot.enabled || !snapshot.hasActiveBand) {
            val id = identityKernel(sr, quality)
            synchronized(lock) {
                activeSnapshot = snapshot
                activeQuality = quality
                activeSampleRateHz = sr
                latestRequest = null
                settleFuture?.cancel(false)
                settleFuture = null
                lastErrorDb = 0.0
            }
            onStateChanged(false, 0.0)
            onKernelReady(sr, quality, id)
            return
        }

        val immediateHit: LinearPhaseKernel?
        val shouldSchedule: Boolean
        synchronized(lock) {
            activeSnapshot = snapshot
            activeQuality = quality
            activeSampleRateHz = sr
            immediateHit = cache[CacheKey(snapshot, sr, quality)]
            latestRequest = BuildRequest(
                snapshot = snapshot,
                currentSampleRateHz = sr,
                quality = quality,
                computeError = !isDrag,
                generation = gen,
            )
            shouldSchedule = !workerScheduled
            if (shouldSchedule) workerScheduled = true
            settleFuture?.cancel(false)
            settleFuture = null
        }

        if (immediateHit != null) {
            val err = if (immediateHit.achievedMaxErrorDb > 0.0) immediateHit.achievedMaxErrorDb else lastErrorDb
            onStateChanged(false, err)
            onKernelReady(sr, quality, immediateHit)
            if (!isDrag && immediateHit.achievedMaxErrorDb == 0.0) {
                scheduleSettleError(snapshot, sr, quality, gen)
            }
        } else {
            onStateChanged(true, lastErrorDb)
        }

        if (isDrag) {
            scheduleSettleError(snapshot, sr, quality, gen)
        }
        if (shouldSchedule) {
            executor.execute { drainRequests() }
        }
    }

    /** Clears cached EQ kernels (retains identity kernels for zero-stall bypass). */
    fun clearCache() {
        synchronized(lock) {
            cache.clear()
        }
    }

    fun shutdown() {
        synchronized(lock) {
            settleFuture?.cancel(false)
            settleFuture = null
            latestRequest = null
        }
        executor.shutdownNow()
    }

    private fun scheduleSettleError(
        snapshot: ParametricEqSnapshot,
        sampleRateHz: Int,
        quality: LinearPhaseQuality,
        gen: Long,
    ) {
        val future = try {
            executor.schedule({
                if (generation.get() != gen) return@schedule
                val full = LinearPhaseFirDesigner.design(
                    snapshot = snapshot,
                    sampleRateHz = sampleRateHz,
                    quality = quality,
                    computeAchievedError = true,
                )
                if (generation.get() != gen) return@schedule
                synchronized(lock) {
                    cache[CacheKey(snapshot, sampleRateHz, quality)] = full
                    lastErrorDb = full.achievedMaxErrorDb
                }
                onStateChanged(false, full.achievedMaxErrorDb)
                onKernelReady(sampleRateHz, quality, full)
            }, settleDelayMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            null
        }
        synchronized(lock) {
            if (generation.get() == gen) {
                settleFuture = future
            } else {
                future?.cancel(false)
            }
        }
    }

    private fun drainRequests() {
        while (true) {
            val req: BuildRequest = synchronized(lock) {
                val r = latestRequest
                if (r == null) {
                    workerScheduled = false
                    return
                }
                latestRequest = null
                r
            }

            // Build current rate first so playback resumes as soon as possible,
            // then pre-prepare 44.1 kHz and 48 kHz.
            val targetRates = LinkedHashSet<Int>(3).apply {
                add(req.currentSampleRateHz)
                add(44_100)
                add(48_000)
            }

            for (rate in targetRates) {
                // Abort pre-preparation if a newer drag/setting arrived.
                if (generation.get() != req.generation) break
                val key = CacheKey(req.snapshot, rate, req.quality)
                val existing = synchronized(lock) { cache[key] }
                val kernel = if (existing != null && (!req.computeError || existing.achievedMaxErrorDb > 0.0)) {
                    existing
                } else {
                    val built = LinearPhaseFirDesigner.design(
                        snapshot = req.snapshot,
                        sampleRateHz = rate,
                        quality = req.quality,
                        computeAchievedError = req.computeError && rate == req.currentSampleRateHz,
                    )
                    synchronized(lock) {
                        cache[key] = built
                    }
                    built
                }

                val isCurrent = rate == req.currentSampleRateHz && generation.get() == req.generation
                if (isCurrent) {
                    synchronized(lock) {
                        if (req.computeError) lastErrorDb = kernel.achievedMaxErrorDb
                    }
                    onStateChanged(false, lastErrorDb)
                    onKernelReady(rate, req.quality, kernel)
                }
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_CACHE_ENTRIES = 12
        const val DEFAULT_SETTLE_DELAY_MS = 250L
    }
}
