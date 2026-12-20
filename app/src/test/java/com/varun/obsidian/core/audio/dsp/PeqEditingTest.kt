package com.varun.obsidian.core.audio.dsp

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.varun.obsidian.core.audio.LinearPhaseAccuracy
import com.varun.obsidian.core.audio.LinearPhaseKernelManager
import com.varun.obsidian.core.audio.LinearPhaseQuality
import com.varun.obsidian.core.audio.ParametricEqBand
import com.varun.obsidian.core.audio.ParametricEqSnapshot
import com.varun.obsidian.core.audio.PeqPhaseMode
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.FilterBand
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.FilterType
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

class PeqEditingTest {

    private var now = 10_000L
    private val managers = ArrayList<JadooDspManager>()

    private fun editor() = PeqEditor(emptyList(), emptyList(), clockMs = { now })

    private fun peak(gain: Float, freq: Float = 1_000f, q: Float = 1f) = FilterBand(true, FilterType.Peak, freq, gain, q)

    @After
    fun tearDown() = managers.forEach { it.linearKernelManager.shutdown() }

    // ── Editor ──

    @Test
    fun oneDragIsOneUndoStepHoweverLongItLasts() {
        val e = editor()
        for (i in 1..40) {
            e.editBand(3, peak(i / 10f, freq = 500f + i), isFinal = false)
            now += 200
        }
        assertTrue(e.isDragOpen)
        e.editBand(3, peak(4f, freq = 540f), isFinal = true)
        assertFalse(e.isDragOpen)
        assertEquals(4f, e.bands()[3].gainDb, 0f)

        assertTrue(e.undo())
        assertEquals(DigitalFilterEngine.defaultBand(3), e.bands()[3])
        assertFalse(e.canUndo)
        assertTrue(e.redo())
        assertEquals(peak(4f, freq = 540f), e.bands()[3])
    }

    @Test
    fun aDragFinishedWithoutAFurtherMoveStillCloses() {
        val e = editor()
        e.editBand(0, peak(2f), isFinal = false)
        assertFalse("same value, so nothing changed", e.editBand(0, peak(2f), isFinal = true))
        assertFalse(e.isDragOpen)
        e.editBand(0, peak(3f), isFinal = false)
        e.undo()
        assertEquals(2f, e.bands()[0].gainDb, 0f)
    }

    @Test
    fun quickChangesToOneControlAreGroupedAndSlowOrOtherChangesAreNot() {
        val e = editor()
        e.editBand(0, peak(0f), isFinal = true)
        now += 5_000
        e.editBand(0, peak(1f), isFinal = true); now += 700
        e.editBand(0, peak(2f), isFinal = true); now += 701
        e.editBand(0, peak(3f), isFinal = true); now += 10
        e.editBand(0, peak(3f, q = 2f), isFinal = true); now += 10
        e.editBand(1, peak(3f, q = 2f), isFinal = true)

        val seen = ArrayList<FilterBand>()
        while (e.undo()) seen += e.bands()[0]
        assertEquals(
            listOf(peak(3f, q = 2f), peak(3f), peak(2f), peak(0f), DigitalFilterEngine.defaultBand(0)),
            seen,
        )
    }

    @Test
    fun historyKeepsSixtyStepsAndANewEditClearsRedo() {
        val e = editor()
        for (i in 1..80) {
            e.editBand(0, peak(i / 10f), isFinal = true)
            now += 1_000
        }
        var steps = 0
        while (e.undo()) steps++
        assertEquals(60, steps)
        assertEquals(2f, e.bands()[0].gainDb, 1e-6f)
        assertTrue(e.canRedo)
        e.editBand(0, peak(-5f), isFinal = true)
        assertFalse(e.canRedo)
    }

    @Test
    fun versionsStayApartAndCopyCanBeUndoneAtOnce() {
        val e = editor()
        e.editBand(0, peak(6f), isFinal = true)
        assertEquals(0f, e.bands(PeqSlot.B)[0].gainDb, 0f)
        assertTrue(e.copyActiveToOther())
        assertEquals(6f, e.bands(PeqSlot.B)[0].gainDb, 0f)
        assertFalse("already equal", e.copyActiveToOther())
        e.undo()
        assertEquals(0f, e.bands(PeqSlot.B)[0].gainDb, 0f)

        e.switchTo(PeqSlot.B)
        now += 5_000
        e.editBand(0, peak(-3f), isFinal = true)
        e.switchTo(PeqSlot.A)
        assertEquals(6f, e.bands()[0].gainDb, 0f)
        e.undo()
        assertEquals("undo shows the version it changed", PeqSlot.B, e.activeSlot)
        assertFalse(e.bands()[0].enabled)
    }

    @Test
    fun callersCannotChangeStoredBandsThroughReturnedObjects() {
        val e = editor()
        e.bands()[0].gainDb = 9f
        assertEquals(0f, e.bands()[0].gainDb, 0f)
    }

    @Test
    fun redoShowsTheVersionItChanged() {
        val e = editor()
        e.switchTo(PeqSlot.B)
        e.editBand(0, peak(4f), isFinal = true)
        e.switchTo(PeqSlot.A)
        e.undo()
        assertEquals(PeqSlot.B, e.activeSlot)
        e.switchTo(PeqSlot.A)
        e.redo()
        assertEquals(PeqSlot.B, e.activeSlot)
        assertEquals(4f, e.bands()[0].gainDb, 0f)
        e.undo()
        assertEquals(PeqSlot.B, e.activeSlot)
        assertFalse(e.bands()[0].enabled)
    }

    // ── Manager ──

    @Test
    fun aDragCannotWriteAfterTheBandsWereReplaced() {
        val prefs = FakePrefs()
        val mgr = manager(prefs)
        mgr.setPeqBand(1, peak(1f))
        val json = mgr.exportBackupJson()
        val replacements = listOf<Pair<String, () -> Unit>>(
            "switch" to { mgr.selectPeqSlot(mgr.peqEditState.value.slot.other) },
            "undo" to { mgr.undoPeqEdit() },
            "copy" to { mgr.copyPeqToOtherSlot() },
            "flatten" to { mgr.flattenPeqBands() },
            "import" to { assertTrue(mgr.importBackupJson(json)) },
            "reset" to { mgr.resetAllSettings() },
        )
        for ((i, case) in replacements.withIndex()) {
            val (name, replace) = case
            mgr.setPeqBand(1, peak(1f))
            val epoch = mgr.peqEditState.value.epoch
            assertTrue(name, mgr.setPeqBand(0, peak(9f + i), isFinal = false, epoch = epoch))
            replace()
            val bands = mgr.peqBandStates.value
            val history = mgr.peqEditState.value
            assertFalse(name, mgr.setPeqBand(0, peak(8f), isFinal = false, epoch = epoch))
            assertFalse(name, mgr.setPeqBand(0, peak(8f), isFinal = true, epoch = epoch))
            assertEquals(name, bands, mgr.peqBandStates.value)
            assertEquals("$name keeps redo", history, mgr.peqEditState.value)
            assertEquals(name, bands[0].gain, PeqBandCodec.decode(prefs.memory["peq_bands"] as String)[0].gainDb, 0f)
        }
    }

    @Test
    fun switchingMidDragKeepsTheDragInTheVersionItBeganOn() {
        val mgr = manager()
        val epoch = mgr.peqEditState.value.epoch
        mgr.setPeqBand(0, peak(5f), isFinal = false, epoch = epoch)
        mgr.selectPeqSlot(PeqSlot.B)
        mgr.setPeqBand(0, peak(6f), isFinal = true, epoch = epoch)
        assertFalse(mgr.peqBandStates.value[0].isEnabled)
        mgr.selectPeqSlot(PeqSlot.A)
        assertEquals(5f, mgr.peqBandStates.value[0].gain, 0f)
    }

    @Test
    fun draggingSavesOnlyOnceWhenItEnds() {
        val prefs = FakePrefs()
        val mgr = manager(prefs)
        prefs.writes.clear()
        repeat(20) { mgr.setPeqBand(2, peak(it / 4f), isFinal = false) }
        assertTrue("nothing saved during a drag: ${prefs.writes}", prefs.writes.isEmpty())
        assertEquals(4.75f, mgr.peqBandStates.value[2].gain, 0f)
        mgr.setPeqBand(2, peak(4.75f), isFinal = true)
        assertEquals(1, prefs.writes.count { it == "peq_bands" })
        assertEquals(4.75f, PeqBandCodec.decode(prefs.memory["peq_bands"] as String)[2].gainDb, 0f)

        prefs.writes.clear()
        mgr.setPeqBand(2, peak(4.75f), isFinal = true)
        assertTrue("an unchanged value is not saved again", prefs.writes.isEmpty())
    }

    @Test
    fun bulkChangesPublishOneSnapshot() {
        val mgr = manager()
        val snapshots = ArrayList<ParametricEqSnapshot>()
        mgr.setPeqSnapshotListener { snapshots += it }
        snapshots.clear()
        mgr.setPeqBands(List(16) { peak(it - 8f, freq = 100f * (it + 1)) })
        assertEquals(1, snapshots.size)
        assertEquals(16, mgr.peqBandStates.value.count { it.isEnabled })
        mgr.undoPeqEdit()
        assertEquals(2, snapshots.size)
        assertEquals(0, mgr.peqBandStates.value.count { it.isEnabled })
    }

    @Test
    fun flattenKeepsEverythingExceptGain() {
        val mgr = manager()
        mgr.setPeqBand(0, FilterBand(true, FilterType.LowShelf, 90f, 5f, 0.7f))
        mgr.setPeqBand(1, FilterBand(true, FilterType.Notch, 60f, 0f, 12f))
        mgr.flattenPeqBands()
        val bands = mgr.peqBandStates.value
        assertEquals(DigitalFilterEngine.BiquadBandState(0, FilterType.LowShelf, 90f, 0f, 0.7f, true), bands[0])
        assertEquals(DigitalFilterEngine.BiquadBandState(1, FilterType.Notch, 60f, 0f, 12f, true), bands[1])
        mgr.undoPeqEdit()
        assertEquals(5f, mgr.peqBandStates.value[0].gain, 0f)
    }

    @Test
    fun bothVersionsSurviveARestartAndOldInstallsStartWithTwoCopies() {
        val old = FakePrefs(mutableMapOf("peq_bands" to PeqBandCodec.encode(listOf(peak(3f)))))
        val first = manager(old)
        first.selectPeqSlot(PeqSlot.B)
        assertEquals(3f, first.peqBandStates.value[0].gain, 0f)
        first.setPeqBand(0, peak(-7f))

        val second = manager(old)
        assertEquals(PeqSlot.B, second.peqEditState.value.slot)
        assertFalse(second.peqEditState.value.canUndo)
        assertEquals(-7f, second.peqBandStates.value[0].gain, 0f)
        second.selectPeqSlot(PeqSlot.A)
        assertEquals(3f, second.peqBandStates.value[0].gain, 0f)
        assertEquals(3f, PeqBandCodec.decode(old.memory["peq_bands"] as String)[0].gainDb, 0f)
    }

    @Test
    fun backupCarriesPhaseAndQualityAndReplacesOnlyTheLiveVersion() {
        val source = manager()
        source.setPeqPhaseMode(PeqPhaseMode.LINEAR)
        source.setPeqLinearQuality(LinearPhaseQuality.PRECISE)
        source.setPeqBand(0, peak(5f))
        val json = source.exportBackupJson()

        val target = manager()
        target.setPeqBand(0, peak(1f))
        target.copyPeqToOtherSlot()
        assertTrue(target.importBackupJson(json))
        assertEquals(PeqPhaseMode.LINEAR, target.peqPhaseMode.value)
        assertEquals(LinearPhaseQuality.PRECISE, target.peqLinearQuality.value)
        assertEquals(5f, target.peqBandStates.value[0].gain, 0f)
        assertFalse(target.peqEditState.value.canUndo)
        target.selectPeqSlot(PeqSlot.B)
        assertEquals(1f, target.peqBandStates.value[0].gain, 0f)
    }

    @Test
    fun oldOrDamagedBackupsKeepTheCurrentPhase() {
        val json = manager().exportBackupJson()
        for (damage in listOf<(JSONObject) -> Unit>(
            { it.remove("peqPhaseMode"); it.remove("peqLinearQuality") },
            { it.put("peqPhaseMode", "SIDEWAYS"); it.put("peqLinearQuality", 7) },
        )) {
            val root = JSONObject(json)
            damage(root.getJSONObject("sessionState"))
            val target = manager()
            target.setPeqPhaseMode(PeqPhaseMode.LINEAR)
            target.setPeqLinearQuality(LinearPhaseQuality.EFFICIENT)
            assertTrue(target.importBackupJson(root.toString()))
            assertEquals(PeqPhaseMode.LINEAR, target.peqPhaseMode.value)
            assertEquals(LinearPhaseQuality.EFFICIENT, target.peqLinearQuality.value)
        }
    }

    @Test
    fun resetAllSettingsClearsBothVersions() {
        val mgr = manager()
        mgr.setPeqBand(0, peak(5f))
        mgr.copyPeqToOtherSlot()
        mgr.resetAllSettings()
        assertFalse(mgr.peqEditState.value.canUndo)
        mgr.selectPeqSlot(PeqSlot.B)
        assertFalse(mgr.peqBandStates.value[0].isEnabled)
    }

    // ── Accuracy ──

    private fun snapshot(vararg bands: FilterBand) = ParametricEqSnapshot.of(
        true,
        bands.map { ParametricEqBand(it.enabled, it.type, it.frequencyHz, it.gainDb, it.q) },
    )

    private fun <T> await(timeoutMs: Long = 20_000, read: () -> T?): T {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            read()?.let { return it }
            Thread.sleep(10)
        }
        throw AssertionError("timed out")
    }

    @Test
    fun accuracyFindsTheNarrowBandAndWhetherPreciseHelps() {
        val reports = CopyOnWriteArrayList<LinearPhaseAccuracy>()
        val delivered = CopyOnWriteArrayList<LinearPhaseQuality>()
        val mgr = LinearPhaseKernelManager(
            settleDelayMs = 20,
            onKernelReady = { _, quality, _ -> delivered += quality },
            onAccuracy = { reports += it },
        )
        try {
            val hard = snapshot(peak(6f, freq = 4_000f), peak(12f, freq = 30f, q = 12f))
            mgr.requestKernels(hard, 48_000, LinearPhaseQuality.EFFICIENT)
            val first = await { reports.firstOrNull() }
            assertEquals(hard, first.snapshot)
            assertTrue("error ${first.maxErrorDb}", first.maxErrorDb >= 0.5)
            assertTrue("worst at ${first.worstFrequencyHz}", first.worstFrequencyHz in 20.0..60.0)
            assertFalse(first.preciseClearlyHelps)
            assertTrue(await { reports.firstOrNull { it.preciseClearlyHelps } }.maxErrorDb >= 0.5)
            assertTrue("comparison never reaches playback", delivered.none { it == LinearPhaseQuality.PRECISE })
        } finally {
            mgr.shutdown()
        }
    }

    @Test
    fun onlyTheNewestSettingsAreReported() {
        val reports = CopyOnWriteArrayList<LinearPhaseAccuracy>()
        val mgr = LinearPhaseKernelManager(settleDelayMs = 150, onAccuracy = { reports += it })
        try {
            repeat(8) { mgr.requestKernels(snapshot(peak(it + 1f)), 48_000, LinearPhaseQuality.EFFICIENT, isDrag = true) }
            val last = snapshot(peak(8f))
            assertEquals(last, await { reports.firstOrNull() }.snapshot)
            mgr.requestKernels(snapshot(peak(2.5f)), 48_000, LinearPhaseQuality.EFFICIENT)
            mgr.cancelAccuracy()
            Thread.sleep(500)
            assertEquals(1, reports.size)
        } finally {
            mgr.shutdown()
        }
    }

    @Test
    fun managerReportsAccuracyOnlyInLinearMode() {
        val mgr = manager()
        mgr.setMasterEnabled(true)
        mgr.setPeqEnabled(true)
        mgr.setPeqBand(0, peak(4f))
        assertNull(mgr.peqLinearAccuracy.value)
        mgr.setPeqPhaseMode(PeqPhaseMode.LINEAR)
        val report = await { mgr.peqLinearAccuracy.value }
        assertNotNull(report)
        assertEquals(mgr.peqSnapshot.value, report.snapshot)
        assertEquals(LinearPhaseQuality.BALANCED, report.quality)
    }

    @Test
    fun accuracyFollowsTheStreamSampleRate() {
        val mgr = manager()
        mgr.setMasterEnabled(true)
        mgr.setPeqEnabled(true)
        mgr.setPeqBand(0, peak(4f))
        mgr.setPeqPhaseMode(PeqPhaseMode.LINEAR)
        val first = await { mgr.peqLinearAccuracy.value }.sampleRateHz
        val next = if (first == 96_000) 88_200 else 96_000
        mgr.registerLinearStreamRate("A", next)
        assertNull("the old rate's result is dropped", mgr.peqLinearAccuracy.value)
        assertEquals(next, await { mgr.peqLinearAccuracy.value }.sampleRateHz)
    }

    // ── Fakes ──

    private fun manager(prefs: FakePrefs = FakePrefs()) = JadooDspManager(prefs.context).also { managers += it }

    private class FakePrefs(val memory: MutableMap<String, Any> = mutableMapOf()) {
        val writes = ArrayList<String>()

        private val editor: SharedPreferences.Editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when {
                method.name.startsWith("put") -> {
                    memory[args[0] as String] = args[1]
                    writes += args[0] as String
                    proxy
                }
                method.name == "commit" -> true
                method.name == "apply" -> null
                else -> proxy
            }
        } as SharedPreferences.Editor

        private val prefs: SharedPreferences = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when {
                method.name == "edit" -> editor
                method.name.startsWith("get") && args?.size == 2 -> memory[args[0] as String] ?: args[1]
                else -> null
            }
        } as SharedPreferences

        val context: Context = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }
}
