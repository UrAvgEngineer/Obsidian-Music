package com.varun.obsidian.core.audio.dsp

import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.FilterBand

/** The two parametric EQ versions a listener can compare. */
enum class PeqSlot {
    A,
    B;

    val other: PeqSlot get() = if (this == A) B else A
}

/**
 * Editing state for the parametric EQ: two band sets (A and B) and one shared undo history.
 *
 * Holds no Android types, so it is fully unit-testable. Band lists are copied on the way in and
 * on the way out because [FilterBand] is mutable.
 *
 * History rules:
 * - One drag is one step, however long it lasts.
 * - Finished edits to the same control of the same band within [groupWindowMs] are one step.
 * - Switching between A and B is not a step, but undo and redo show the version they changed.
 */
class PeqEditor(
    bandsA: List<FilterBand>,
    bandsB: List<FilterBand>,
    activeSlot: PeqSlot = PeqSlot.A,
    private val historyLimit: Int = DEFAULT_HISTORY_LIMIT,
    private val groupWindowMs: Long = DEFAULT_GROUP_WINDOW_MS,
    private val clockMs: () -> Long,
) {
    private class State(val a: List<FilterBand>, val b: List<FilterBand>, val slot: PeqSlot)

    private data class EditKey(val index: Int, val control: Int)

    private var state = State(normalize(bandsA), normalize(bandsB), activeSlot)
    private val past = ArrayDeque<State>()
    private val future = ArrayDeque<State>()
    private var lastKey: EditKey? = null
    private var lastEditMs = 0L
    private var openDragIndex = NO_DRAG

    /**
     * Changes whenever something other than a band edit replaces the bands (A/B, undo, redo, copy,
     * reset, import). A drag that began under an older value must no longer write.
     */
    var epoch: Int = 0
        @Synchronized get
        private set

    val activeSlot: PeqSlot @Synchronized get() = state.slot
    val canUndo: Boolean @Synchronized get() = past.isNotEmpty()
    val canRedo: Boolean @Synchronized get() = future.isNotEmpty()

    /** True between the first live change of a drag and the call that finishes it. */
    val isDragOpen: Boolean @Synchronized get() = openDragIndex != NO_DRAG

    @Synchronized
    fun bands(slot: PeqSlot = state.slot): List<FilterBand> = copyOf(bandsIn(state, slot))

    /**
     * Applies one band edit to the active version.
     *
     * @param isFinal false while a finger is still moving the value.
     * @return true when the stored band changed.
     */
    @Synchronized
    fun editBand(index: Int, band: FilterBand, isFinal: Boolean): Boolean {
        if (index !in 0 until DigitalFilterEngine.MAX_BANDS) return false
        val current = bandsIn(state, state.slot)
        val before = current[index]
        val after = DigitalFilterEngine.sanitizeBand(band, index)
        val changed = before != after
        val continuesDrag = openDragIndex == index

        if (changed) {
            val now = clockMs()
            val key = EditKey(index, changedControls(before, after))
            val grouped = isFinal && key == lastKey && now - lastEditMs in 0..groupWindowMs && past.isNotEmpty()
            if (!continuesDrag && !grouped) pushHistory()
            future.clear()
            state = withActiveBands(current.toMutableList().also { it[index] = after })
            lastKey = if (isFinal && !continuesDrag) key else null
            lastEditMs = now
            if (!isFinal) openDragIndex = index
        }
        if (isFinal) {
            if (continuesDrag) lastKey = null
            openDragIndex = NO_DRAG
        }
        return changed
    }

    /** Replaces the whole active version as one undo step. Returns false when nothing changed. */
    @Synchronized
    fun replaceActive(bands: List<FilterBand>): Boolean {
        val clean = normalize(bands)
        if (clean == bandsIn(state, state.slot)) return false
        beginStep()
        state = withActiveBands(clean)
        return true
    }

    /** Copies the active version over the other one as one undo step. */
    @Synchronized
    fun copyActiveToOther(): Boolean {
        if (state.a == state.b) return false
        beginStep()
        val source = copyOf(bandsIn(state, state.slot))
        state = when (state.slot) {
            PeqSlot.A -> State(state.a, source, state.slot)
            PeqSlot.B -> State(source, state.b, state.slot)
        }
        return true
    }

    @Synchronized
    fun switchTo(slot: PeqSlot): Boolean {
        if (slot == state.slot) return false
        closeGroup()
        state = State(state.a, state.b, slot)
        return true
    }

    @Synchronized
    fun undo(): Boolean = travel(past, future)

    @Synchronized
    fun redo(): Boolean = travel(future, past)

    /** Loads bands from a backup into the active version. History no longer applies, so it clears. */
    @Synchronized
    fun importActive(bands: List<FilterBand>) {
        state = withActiveBands(normalize(bands))
        clearHistory()
    }

    /** Returns both versions to their defaults and clears history. */
    @Synchronized
    fun resetToDefaults() {
        state = State(normalize(emptyList()), normalize(emptyList()), PeqSlot.A)
        clearHistory()
    }

    private fun beginStep() {
        pushHistory()
        future.clear()
        closeGroup()
    }

    private fun pushHistory() {
        past.addLast(state)
        while (past.size > historyLimit) past.removeFirst()
    }

    private fun travel(from: ArrayDeque<State>, to: ArrayDeque<State>): Boolean {
        val target = from.removeLastOrNull() ?: return false
        // Both directions show the version that the step changed.
        to.addLast(State(state.a, state.b, target.slot))
        state = target
        closeGroup()
        return true
    }

    private fun clearHistory() {
        past.clear()
        future.clear()
        closeGroup()
    }

    private fun closeGroup() {
        lastKey = null
        openDragIndex = NO_DRAG
        epoch++
    }

    private fun withActiveBands(bands: List<FilterBand>): State = when (state.slot) {
        PeqSlot.A -> State(bands, state.b, state.slot)
        PeqSlot.B -> State(state.a, bands, state.slot)
    }

    companion object {
        const val DEFAULT_HISTORY_LIMIT = 60
        const val DEFAULT_GROUP_WINDOW_MS = 700L
        private const val NO_DRAG = -1

        private fun bandsIn(state: State, slot: PeqSlot) = if (slot == PeqSlot.A) state.a else state.b

        private fun copyOf(bands: List<FilterBand>): List<FilterBand> = bands.map { it.copy() }

        private fun normalize(bands: List<FilterBand>): List<FilterBand> =
            List(DigitalFilterEngine.MAX_BANDS) { index ->
                DigitalFilterEngine.sanitizeBand(
                    bands.getOrNull(index) ?: DigitalFilterEngine.defaultBand(index),
                    index,
                )
            }

        private fun changedControls(before: FilterBand, after: FilterBand): Int {
            var mask = 0
            if (before.enabled != after.enabled) mask = mask or 1
            if (before.type != after.type) mask = mask or 2
            if (before.frequencyHz != after.frequencyHz) mask = mask or 4
            if (before.gainDb != after.gainDb) mask = mask or 8
            if (before.q != after.q) mask = mask or 16
            return mask
        }
    }
}
