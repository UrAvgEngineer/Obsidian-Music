package com.varun.obsidian.core.audio

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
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
 * How closely the Linear filter follows the requested curve, for one exact set of settings.
 * Compare [snapshot] and [quality] with the current settings before showing it.
 */
data class LinearPhaseAccuracy(
    val snapshot: ParametricEqSnapshot,
    val sampleRateHz: Int,
    val quality: LinearPhaseQuality,
    val maxErrorDb: Double,
    val worstFrequencyHz: Double,
    /** True once [LinearPhaseQuality.PRECISE] is known to at least halve the error. */
    val preciseClearlyHelps: Boolean = false,
)

/**
 * Manages background linear-phase FIR kernel design, latest-only coalescing,
 * and a small bounded LRU cache shared by both player sinks.
 *
 * - Runs all FIR and identity designs on one dedicated background thread (never the audio thread).
 * - Coalesces rapid updates while still delivering finished intermediate kernels in order.
 * - Pre-prepares active stream sample rates plus 44.1 kHz and 48 kHz.
 * - Calculates `achievedMaxErrorDb` once settings settle on the kernel already playing
 *   (no redesign and no extra crossfade).
 */
class LinearPhaseKernelManager(
    private val maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val settleDelayMs: Long = DEFAULT_SETTLE_DELAY_MS,
    private val onStateChanged: (preparing: Boolean, achievedMaxErrorDb: Double) -> Unit = { _, _ -> },
    private val onKernelReady: (sampleRateHz: Int, quality: LinearPhaseQuality, kernel: LinearPhaseKernel) -> Unit = { _, _, _ -> },
    private val onAccuracy: (LinearPhaseAccuracy) -> Unit = {},
) {
    data class CacheKey(
        val snapshot: ParametricEqSnapshot,
        val sampleRateHz: Int,
        val quality: LinearPhaseQuality,
    )

    private data class BuildRequest(
        val snapshot: ParametricEqSnapshot,
        val primaryRates: LinkedHashSet<Int>,
        val quality: LinearPhaseQuality,
        val computeError: Boolean,
        val isIdentity: Boolean,
        val generation: Long,
    )

    private val lock = Any()
    private val generation = AtomicLong(0L)
    private val cache = object : LinkedHashMap<CacheKey, LinearPhaseKernel>(maxCacheEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, LinearPhaseKernel>?): Boolean =
            size > maxCacheEntries
    }
    private val errorCache = boundedMap<Double>()
    private val accuracyCache = boundedMap<LinearPhaseFirDesigner.AchievedError>()
    private var accuracyTarget: CacheKey? = null
    private var accuracyFuture: ScheduledFuture<*>? = null
    private val identityCache = HashMap<Pair<Int, LinearPhaseQuality>, LinearPhaseKernel>()
    private val lastDeliveredGenByTarget = HashMap<Pair<Int, LinearPhaseQuality>, Long>()
    private val requestedRatesForActive = HashSet<Int>()

    private var latestRequest: BuildRequest? = null
    private var inFlightSnapshot: ParametricEqSnapshot? = null
    private var inFlightQuality: LinearPhaseQuality? = null
    private var inFlightRates: Set<Int> = emptySet()
    private var workerScheduled: Boolean = false
    private var activeSnapshot: ParametricEqSnapshot = ParametricEqSnapshot.BYPASS
    private var activeQuality: LinearPhaseQuality = LinearPhaseQuality.BALANCED
    private var activeIsDrag: Boolean = false
    private var activeGeneration: Long = 0L
    private var settleMissedForGen: Long = 0L
    private var lastErrorDb: Double = 0.0
    private var settleFuture: ScheduledFuture<*>? = null
    private var isShutdown: Boolean = false

    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "obsidian-linear-peq").apply { isDaemon = true }
    }

    /** Runs only the Precise comparison, so a new edit never waits behind it. */
    private val comparisonExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "obsidian-linear-peq-compare").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    /** Returns an immutable identity (pure-delay) kernel for [sampleRateHz] and [quality]. */
    fun identityKernel(sampleRateHz: Int, quality: LinearPhaseQuality): LinearPhaseKernel {
        synchronized(lock) {
            identityCache[sampleRateHz to quality]?.let { return it }
        }
        val built = LinearPhaseFirDesigner.identity(sampleRateHz, quality)
        synchronized(lock) {
            identityCache[sampleRateHz to quality] = built
        }
        return built
    }

    /**
     * Pure cache lookup for [snapshot], [sampleRateHz], and [quality] (including identity kernels).
     * Returns `null` if not yet built. Never designs or builds FFT tables on the calling thread.
     */
    fun getCachedKernel(
        snapshot: ParametricEqSnapshot,
        sampleRateHz: Int,
        quality: LinearPhaseQuality,
    ): LinearPhaseKernel? {
        if (sampleRateHz <= 0) return null
        return synchronized(lock) {
            if (!snapshot.enabled || !snapshot.hasActiveBand) {
                identityCache[sampleRateHz to quality]
            } else {
                cache[CacheKey(snapshot, sampleRateHz, quality)]
            }
        }
    }

    /**
     * Requests a missing kernel for a single `(snapshot, sampleRateHz, quality)` from a playback poll.
     *
     * Idempotent: repeated calls while the same key is already queued, in flight, or settling
     * do NOT bump the generation, cancel the settle task, or turn drag builds into full-error builds.
     */
    fun requestIfNeeded(
        snapshot: ParametricEqSnapshot,
        sampleRateHz: Int,
        quality: LinearPhaseQuality,
    ) {
        if (sampleRateHz <= 0) return
        val isIdentity = !snapshot.enabled || !snapshot.hasActiveBand
        var shouldSchedule = false
        var notifyPreparing = false
        var errSnapshot = 0.0

        synchronized(lock) {
            if (isShutdown) return
            if (isIdentity) {
                if (identityCache.containsKey(sampleRateHz to quality)) return
            } else {
                if (cache.containsKey(CacheKey(snapshot, sampleRateHz, quality))) return
            }

            // Already queued or actively building for this exact (snapshot, quality, rate).
            val pending = latestRequest
            val matchesPending = pending != null &&
                pending.snapshot == snapshot &&
                pending.quality == quality &&
                pending.primaryRates.contains(sampleRateHz)
            val matchesInFlight = inFlightSnapshot == snapshot &&
                inFlightQuality == quality &&
                inFlightRates.contains(sampleRateHz)
            val matchesActive = activeSnapshot == snapshot &&
                activeQuality == quality &&
                requestedRatesForActive.contains(sampleRateHz)
            if (matchesPending || matchesInFlight || matchesActive) {
                return
            }

            if (activeSnapshot == snapshot && activeQuality == quality && !isIdentity) {
                // Additional stream rate for the exact same active snapshot/quality:
                // keep existing generation and drag/settle state untouched.
                requestedRatesForActive.add(sampleRateHz)
                val mergedRates = LinkedHashSet<Int>().apply {
                    pending?.takeIf { it.snapshot == snapshot && it.quality == quality }?.let { addAll(it.primaryRates) }
                    add(sampleRateHz)
                }
                latestRequest = BuildRequest(
                    snapshot = snapshot,
                    primaryRates = mergedRates,
                    quality = quality,
                    computeError = !activeIsDrag,
                    isIdentity = false,
                    generation = activeGeneration,
                )
            } else {
                val gen = generation.incrementAndGet()
                activeSnapshot = snapshot
                activeQuality = quality
                activeIsDrag = false
                activeGeneration = gen
                requestedRatesForActive.clear()
                requestedRatesForActive.add(sampleRateHz)
                settleFuture?.cancel(false)
                settleFuture = null
                latestRequest = BuildRequest(
                    snapshot = snapshot,
                    primaryRates = LinkedHashSet<Int>(1).apply { add(sampleRateHz) },
                    quality = quality,
                    computeError = !isIdentity,
                    isIdentity = isIdentity,
                    generation = gen,
                )
                notifyPreparing = !isIdentity
                errSnapshot = lastErrorDb
            }
            if (!workerScheduled) {
                workerScheduled = true
                shouldSchedule = true
            }
        }

        if (notifyPreparing) {
            onStateChanged(true, errSnapshot)
        }
        if (shouldSchedule) {
            executeWorker()
        }
    }

    /**
     * Requests kernels for [currentSampleRateHz] (plus 44.1 kHz and 48 kHz).
     */
    fun requestKernels(
        snapshot: ParametricEqSnapshot,
        currentSampleRateHz: Int,
        quality: LinearPhaseQuality,
        isDrag: Boolean = false,
    ) {
        val sr = if (currentSampleRateHz > 0) currentSampleRateHz else 48_000
        requestKernelsForRates(snapshot, listOf(sr), quality, isDrag)
    }

    /**
     * Requests kernels for all active [streamSampleRates] plus 44.1 kHz and 48 kHz.
     * Rapid calls overwrite the pending request slot so old drags are coalesced, while
     * finished intermediate kernels are still delivered strictly in order.
     */
    fun requestKernelsForRates(
        snapshot: ParametricEqSnapshot,
        streamSampleRates: Collection<Int>,
        quality: LinearPhaseQuality,
        isDrag: Boolean = false,
    ) {
        val primaryRates = LinkedHashSet<Int>()
        for (rate in streamSampleRates) {
            if (rate > 0) primaryRates.add(rate)
        }
        if (primaryRates.isEmpty()) primaryRates.add(48_000)

        val isIdentity = !snapshot.enabled || !snapshot.hasActiveBand
        val gen = generation.incrementAndGet()

        requestAccuracy(snapshot, primaryRates.first(), quality)

        if (isIdentity) {
            val cachedDeliveries = ArrayList<Pair<Int, LinearPhaseKernel>>()
            var needsBuild = false
            var shouldSchedule = false
            synchronized(lock) {
                if (isShutdown) return
                activeSnapshot = snapshot
                activeQuality = quality
                activeIsDrag = false
                activeGeneration = gen
                requestedRatesForActive.clear()
                requestedRatesForActive.addAll(primaryRates)
                settleFuture?.cancel(false)
                settleFuture = null
                lastErrorDb = 0.0
                for (rate in primaryRates) {
                    val cached = identityCache[rate to quality]
                    if (cached != null) {
                        val target = rate to quality
                        val prev = lastDeliveredGenByTarget[target] ?: 0L
                        if (gen > prev) {
                            lastDeliveredGenByTarget[target] = gen
                            cachedDeliveries.add(rate to cached)
                        }
                    } else {
                        needsBuild = true
                    }
                }
                if (needsBuild) {
                    latestRequest = BuildRequest(
                        snapshot = snapshot,
                        primaryRates = primaryRates,
                        quality = quality,
                        computeError = false,
                        isIdentity = true,
                        generation = gen,
                    )
                    if (!workerScheduled) {
                        workerScheduled = true
                        shouldSchedule = true
                    }
                } else {
                    latestRequest = null
                }
            }
            onStateChanged(false, 0.0)
            for ((rate, kernel) in cachedDeliveries) {
                onKernelReady(rate, quality, kernel)
            }
            if (shouldSchedule) {
                executeWorker()
            }
            return
        }

        val immediateHits = ArrayList<Pair<Int, LinearPhaseKernel>>()
        var allPrimaryCached = true
        val shouldSchedule: Boolean
        val stateError: Double
        val needsSettleForCached: Boolean
        val settleRate: Int

        synchronized(lock) {
            if (isShutdown) return
            activeSnapshot = snapshot
            activeQuality = quality
            activeIsDrag = isDrag
            activeGeneration = gen
            requestedRatesForActive.clear()
            requestedRatesForActive.addAll(primaryRates)
            settleFuture?.cancel(false)
            settleFuture = null

            for (rate in primaryRates) {
                val key = CacheKey(snapshot, rate, quality)
                val hit = cache[key]
                if (hit != null) {
                    val target = rate to quality
                    val prev = lastDeliveredGenByTarget[target] ?: 0L
                    if (gen > prev) {
                        lastDeliveredGenByTarget[target] = gen
                        immediateHits.add(rate to hit)
                    }
                } else {
                    allPrimaryCached = false
                }
            }

            settleRate = primaryRates.first()
            val firstKey = CacheKey(snapshot, settleRate, quality)
            val cachedErr = errorCache[firstKey]
            needsSettleForCached = allPrimaryCached && cachedErr == null && !isDrag

            latestRequest = BuildRequest(
                snapshot = snapshot,
                primaryRates = primaryRates,
                quality = quality,
                computeError = !isDrag,
                isIdentity = false,
                generation = gen,
            )
            shouldSchedule = !workerScheduled
            if (shouldSchedule) workerScheduled = true
            stateError = cachedErr ?: lastErrorDb
            if (cachedErr != null) lastErrorDb = cachedErr
        }

        if (immediateHits.isNotEmpty()) {
            onStateChanged(false, stateError)
            for ((rate, kernel) in immediateHits) {
                onKernelReady(rate, quality, kernel)
            }
            if (needsSettleForCached) {
                scheduleSettleError(snapshot, settleRate, quality, gen)
            }
        } else {
            onStateChanged(true, stateError)
        }

        if (isDrag) {
            scheduleSettleError(snapshot, settleRate, quality, gen)
        }
        if (shouldSchedule) {
            executeWorker()
        }
    }

    /** Stops any pending accuracy report, for example when Linear mode is turned off. */
    fun cancelAccuracy() = requestAccuracy(target = null)

    /** Reports accuracy for a stream rate without redesigning or redelivering any kernel. */
    fun requestAccuracy(snapshot: ParametricEqSnapshot, sampleRateHz: Int, quality: LinearPhaseQuality) {
        val isIdentity = !snapshot.enabled || !snapshot.hasActiveBand
        requestAccuracy(target = if (isIdentity) null else CacheKey(snapshot, sampleRateHz, quality))
    }

    /** Reports accuracy for [target] once edits settle. A newer target replaces an older one. */
    private fun requestAccuracy(target: CacheKey?) {
        synchronized(lock) {
            accuracyTarget = target
            accuracyFuture?.cancel(false)
            accuracyFuture = null
            if (target == null || isShutdown) return
            accuracyFuture = scheduleLocked(settleDelayMs) { reportAccuracy(target) }
        }
    }

    private fun reportAccuracy(target: CacheKey) {
        val kernel = synchronized(lock) {
            if (accuracyTarget != target) return
            cache[target]
        } ?: LinearPhaseFirDesigner.design(target.snapshot, target.sampleRateHz, target.quality, computeAchievedError = false)
        val error = achievedError(target, kernel)
        val report = LinearPhaseAccuracy(target.snapshot, target.sampleRateHz, target.quality, error.maxErrorDb, error.frequencyHz)
        val checkPrecise = error.maxErrorDb >= NOTICEABLE_ERROR_DB && target.quality != LinearPhaseQuality.PRECISE
        if (synchronized(lock) { accuracyTarget != target }) return
        onAccuracy(report)
        if (!checkPrecise) return
        synchronized(lock) {
            if (accuracyTarget != target) return
            accuracyFuture = scheduleLocked(PRECISE_CHECK_DELAY_MS, comparisonExecutor) {
                reportPreciseBenefit(target, report)
            }
        }
    }

    /** Designs one Precise kernel to compare. It is never delivered to playback from here. */
    private fun reportPreciseBenefit(target: CacheKey, report: LinearPhaseAccuracy) {
        val preciseKey = target.copy(quality = LinearPhaseQuality.PRECISE)
        val cached = synchronized(lock) {
            if (accuracyTarget != target) return
            cache[preciseKey]
        }
        val kernel = cached ?: LinearPhaseFirDesigner.design(
            preciseKey.snapshot,
            preciseKey.sampleRateHz,
            preciseKey.quality,
            computeAchievedError = false,
        )
        val helps = achievedError(preciseKey, kernel).maxErrorDb <= report.maxErrorDb / 2.0
        if (helps && synchronized(lock) { accuracyTarget == target }) {
            onAccuracy(report.copy(preciseClearlyHelps = true))
        }
    }

    private fun achievedError(key: CacheKey, kernel: LinearPhaseKernel): LinearPhaseFirDesigner.AchievedError {
        synchronized(lock) { accuracyCache[key] }?.let { return it }
        val error = LinearPhaseFirDesigner.computeAchievedError(key.snapshot, kernel)
        synchronized(lock) {
            accuracyCache[key] = error
            errorCache[key] = error.maxErrorDb
        }
        return error
    }

    private fun scheduleLocked(
        delayMs: Long,
        on: ScheduledExecutorService = executor,
        block: () -> Unit,
    ): ScheduledFuture<*>? = try {
        on.schedule(block, delayMs, TimeUnit.MILLISECONDS)
    } catch (_: java.util.concurrent.RejectedExecutionException) {
        null
    }

    /** Clears cached EQ kernels (retains identity kernels for zero-stall bypass). */
    fun clearCache() {
        synchronized(lock) {
            cache.clear()
            errorCache.clear()
            accuracyCache.clear()
        }
    }

    /** Releases large design FFT twiddle tables when Linear mode is disabled. */
    fun releaseLargeFftCache() {
        LinearPhaseFirDesigner.releaseLargeFftCache()
    }

    fun shutdown() {
        synchronized(lock) {
            isShutdown = true
            accuracyTarget = null
            settleFuture?.cancel(false)
            settleFuture = null
            latestRequest = null
        }
        executor.shutdownNow()
        comparisonExecutor.shutdownNow()
        LinearPhaseFirDesigner.releaseLargeFftCache()
    }

    private fun executeWorker() {
        try {
            executor.execute { drainRequests() }
        } catch (_: Throwable) {
            synchronized(lock) { workerScheduled = false }
        }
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
                val key = CacheKey(snapshot, sampleRateHz, quality)
                val kernel = synchronized(lock) {
                    errorCache[key]?.let { cachedErr ->
                        lastErrorDb = cachedErr
                        return@schedule onStateChanged(false, cachedErr)
                    }
                    cache[key] ?: run {
                        settleMissedForGen = gen
                        return@schedule
                    }
                }

                // Compute error on the kernel already playing: NO redesign and NO extra crossfade.
                val errDb = achievedError(key, kernel).maxErrorDb
                if (generation.get() != gen) return@schedule
                synchronized(lock) {
                    errorCache[key] = errDb
                    lastErrorDb = errDb
                }
                onStateChanged(false, errDb)
            }, settleDelayMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            null
        }
        synchronized(lock) {
            if (generation.get() == gen && !isShutdown) {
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
                if (r == null || isShutdown) {
                    workerScheduled = false
                    inFlightSnapshot = null
                    inFlightQuality = null
                    inFlightRates = emptySet()
                    return
                }
                latestRequest = null
                inFlightSnapshot = r.snapshot
                inFlightQuality = r.quality
                inFlightRates = r.primaryRates.toSet()
                r
            }

            // Build all active stream rates first, then pre-prepare 44.1 kHz and 48 kHz.
            val targetRates = LinkedHashSet<Int>(req.primaryRates.size + 2).apply {
                addAll(req.primaryRates)
                add(44_100)
                add(48_000)
            }

            var primaryCompleted = 0
            val totalPrimary = req.primaryRates.size
            for (rate in targetRates) {
                val isPrimary = req.primaryRates.contains(rate)
                // Only abort secondary pre-preparation when a newer request arrives.
                // Never drop the primary rate so continuous drags still deliver finished intermediate kernels.
                if (!isPrimary && generation.get() != req.generation) break
                if (synchronized(lock) { isShutdown }) return

                val built: LinearPhaseKernel
                var computedError: Double? = null

                if (req.isIdentity) {
                    built = identityKernel(rate, req.quality)
                } else {
                    val key = CacheKey(req.snapshot, rate, req.quality)
                    val existing = synchronized(lock) { cache[key] }
                    val existingErr = synchronized(lock) { errorCache[key] }
                    if (existing != null) {
                        built = existing
                        if (req.computeError && isPrimary && existingErr == null) {
                            val err = LinearPhaseFirDesigner.computeAchievedMaxErrorDb(req.snapshot, existing)
                            synchronized(lock) { errorCache[key] = err }
                            computedError = err
                        } else {
                            computedError = existingErr
                        }
                    } else {
                        val designed = LinearPhaseFirDesigner.design(
                            snapshot = req.snapshot,
                            sampleRateHz = rate,
                            quality = req.quality,
                            computeAchievedError = req.computeError && isPrimary && primaryCompleted == 0,
                        )
                        synchronized(lock) {
                            cache[key] = designed
                            if (req.computeError && isPrimary && primaryCompleted == 0) {
                                errorCache[key] = designed.achievedMaxErrorDb
                                computedError = designed.achievedMaxErrorDb
                            }
                        }
                        if (!req.computeError && isPrimary && primaryCompleted == 0 &&
                            synchronized(lock) { settleMissedForGen == req.generation && req.generation == activeGeneration }
                        ) {
                            val err = LinearPhaseFirDesigner.computeAchievedMaxErrorDb(req.snapshot, designed)
                            synchronized(lock) { errorCache[key] = err }
                            computedError = err
                        }
                        built = designed
                    }
                }

                if (isPrimary) {
                    primaryCompleted++
                    var shouldDeliver = false
                    var reportedError = 0.0
                    synchronized(lock) {
                        if (computedError != null && req.generation >= activeGeneration) {
                            lastErrorDb = computedError!!
                        }
                        reportedError = if (req.isIdentity) 0.0 else lastErrorDb
                        val target = rate to req.quality
                        val prevGen = lastDeliveredGenByTarget[target] ?: 0L
                        // Deliver finished intermediate kernels strictly in order (never older after newer).
                        if (req.generation > prevGen) {
                            lastDeliveredGenByTarget[target] = req.generation
                            shouldDeliver = true
                        }
                    }
                    if (shouldDeliver) {
                        onStateChanged(false, reportedError)
                        onKernelReady(rate, req.quality, built)
                    }
                    if (primaryCompleted >= totalPrimary && generation.get() != req.generation) {
                        break
                    }
                }
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_CACHE_ENTRIES = 12
        const val DEFAULT_SETTLE_DELAY_MS = 250L

        /** Errors below this are treated as a match. */
        const val NOTICEABLE_ERROR_DB = 0.5
        private const val PRECISE_CHECK_DELAY_MS = 500L
        private const val MAX_ERROR_ENTRIES = 32

        private fun <V> boundedMap() = object : LinkedHashMap<CacheKey, V>(MAX_ERROR_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, V>?): Boolean =
                size > MAX_ERROR_ENTRIES
        }
    }
}
