package com.varun.obsidian.features.equalizer

import com.varun.obsidian.core.audio.LinearPhaseAccuracy
import com.varun.obsidian.core.audio.LinearPhaseQuality
import com.varun.obsidian.core.audio.ParametricEqSnapshot
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.FilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeqModelTest {

    private val plot = PeqPlot(left = 16f, top = 12f, right = 332f, bottom = 212f)

    private fun band(
        index: Int,
        hz: Float = 1_000f,
        gain: Float = 0f,
        type: FilterType = FilterType.Peak,
        on: Boolean = true,
        q: Float = 1f,
    ) = PeqBand(index, type, hz, gain, q, on)

    private fun bands(vararg set: PeqBand): List<PeqBand> {
        val all = MutableList(16) { band(it, on = false) }
        set.forEach { all[it.index] = it }
        return all
    }

    @Test
    fun graphPositionsMapBackToTheSameValues() {
        for (hz in listOf(20f, 63f, 1_000f, 7_777f, 20_000f)) {
            assertEquals(hz, plot.frequency(plot.x(hz)), hz * 1e-3f)
        }
        for (db in listOf(-15f, -0.3f, 0f, 6f, 15f)) assertEquals(db, plot.db(plot.y(db)), 1e-3f)
        assertEquals(20f, plot.frequency(-500f), 1e-3f)
        assertEquals(20_000f, plot.frequency(5_000f), 1f)
        assertTrue("louder is higher", plot.y(6f) < plot.y(-6f))
    }

    @Test
    fun slidersReachBothEndsAndUseTidySteps() {
        assertEquals(0.1f, PeqScale.fractionToQ(0f), 0f)
        assertEquals(18f, PeqScale.fractionToQ(1f), 0f)
        assertEquals(-15f, PeqScale.fractionToGain(0f), 0f)
        assertEquals(15f, PeqScale.fractionToGain(1f), 0f)
        assertEquals(0f, PeqScale.fractionToGain(0.5f), 0f)
        assertEquals(1.41f, PeqScale.fractionToQ(PeqScale.qToFraction(1.41f)), 0.011f)
        assertEquals(33.3f, PeqScale.tidyFrequency(33.333f), 1e-4f)
        assertEquals(1_235f, PeqScale.tidyFrequency(1_234.6f), 0f)
        assertEquals(15f, PeqScale.tidyGain(40f), 0f)
    }

    @Test
    fun touchPicksTheNearestEnabledDot() {
        val set = bands(band(0, 100f), band(1, 1_000f, 6f), band(2, 110f, on = false))
        assertEquals(1, hitTestBand(plot, set, 0, plot.x(1_000f) + 10f, plot.y(6f), 22f, 8f))
        assertNull("empty graph scrolls the page", hitTestBand(plot, set, 0, plot.x(5_000f), plot.y(0f), 22f, 8f))
        assertEquals("a band that is off has no dot", 0, hitTestBand(plot, set, 2, plot.x(100f), plot.y(0f), 22f, 8f))
        assertNull(hitTestBand(plot, bands(), 0, plot.x(1_000f), plot.y(0f), 22f, 8f))
    }

    @Test
    fun selectedDotWinsOnlyWhenDotsOverlap() {
        val overlapping = bands(band(0, 1_000f), band(1, 1_050f))
        val x = plot.x(1_000f)
        assertEquals(1, hitTestBand(plot, overlapping, 1, x, plot.y(0f), 22f, 8f))
        val apart = bands(band(0, 1_000f), band(1, 1_450f))
        assertTrue(plot.x(1_450f) - x in 9f..21f)
        assertEquals(0, hitTestBand(plot, apart, 1, x, plot.y(0f), 22f, 8f))
    }

    @Test
    fun filtersWithoutGainSitOnTheZeroLine() {
        for (type in FilterType.entries) {
            val expected = if (type == FilterType.Peak || type == FilterType.LowShelf || type == FilterType.HighShelf) 9f else 0f
            assertEquals(type.name, expected, band(0, gain = 9f, type = type).dotGain, 0f)
        }
    }

    @Test
    fun statusExplainsWhyNothingIsHeard() {
        assertEquals("Bypassed by Bit-Perfect", peqStatusText(peqAvailability(true, false, false), 3))
        assertEquals("Equalizer is off", peqStatusText(peqAvailability(false, false, true), 3))
        assertEquals("Off", peqStatusText(peqAvailability(false, true, false), 3))
        assertEquals("Active, no bands on", peqStatusText(peqAvailability(false, true, true), 0))
        assertEquals("Active, 1 band on", peqStatusText(peqAvailability(false, true, true), 1))
        assertEquals("Active, 4 bands on", peqStatusText(peqAvailability(false, true, true), 4))
    }

    private fun accuracy(error: Double, hz: Double, precise: Boolean = false) =
        LinearPhaseAccuracy(ParametricEqSnapshot.BYPASS, 48_000, LinearPhaseQuality.BALANCED, error, hz, precise)

    @Test
    fun linearMessageNamesTheBandThatMisses() {
        val set = bands(band(0, 4_000f, 3f), band(2, 32f, 9f, q = 12f), band(5, 30f, type = FilterType.AllPass))
        val q = LinearPhaseQuality.BALANCED
        assertEquals("Turn on a band to hear a change.", peqLinearMessage(bands(), q, null).text)
        assertEquals("Preparing…", peqLinearMessage(set, q, null).text)
        assertEquals("Matches your curve within ${"%.1f".format(0.1)} dB.", peqLinearMessage(set, q, accuracy(0.0, 0.0)).text)

        val warning = peqLinearMessage(set, q, accuracy(1.24, 30.0))
        assertTrue(warning.isWarning)
        assertFalse("not offered until it is known to help", warning.offerPrecise)
        assertEquals(
            "Band 3 is too narrow for Balanced. The sound can be off by up to ${"%.1f".format(1.2)} dB.",
            warning.text,
        )
        assertTrue(peqLinearMessage(set, q, accuracy(1.24, 30.0, precise = true)).offerPrecise)
        val steep = bands(band(1, 25f, type = FilterType.HighPass))
        assertTrue(peqLinearMessage(steep, q, accuracy(0.9, 21.0)).text.startsWith("Band 2 is too steep"))
    }

    @Test
    fun drawnCurveMatchesTheEngineAndReachesNarrowPeaks() {
        val set = bands(band(0, 90f, 5f, FilterType.LowShelf), band(1, 3_217f, 12f, q = 18f), band(2, 700f, -4f))
        val state = PeqCurveState()
        assertTrue(state.setTarget(set, 1, 48_000f))
        state.snapToTarget()
        for (i in state.combinedDb.indices step 37) {
            val hz = PeqScale.fractionToFrequency(i / (state.combinedDb.size - 1f))
            val expected = DigitalFilterEngine.evaluateCombinedMagnitudeResponseDb(set, hz, 48_000f)
            assertEquals("$hz Hz", expected, state.combinedDb[i], 0.02f)
        }
        assertEquals(12f, state.selectedDb.max(), 0.6f)
    }

    @Test
    fun movingOneBandKeepsTheOthersAndGlideEndsOnTarget() {
        val state = PeqCurveState()
        val before = bands(band(0, 100f, 6f), band(1, 5_000f, -6f))
        state.setTarget(before, 0, 48_000f)
        state.snapToTarget()
        assertFalse("nothing moved", state.setTarget(before, 0, 48_000f))

        val after = bands(band(0, 100f, 6f), band(1, 5_000f, 6f))
        assertTrue(state.setTarget(after, 0, 48_000f))
        val glide = state.startGlide()
        state.glide(glide, 0.5f)
        assertEquals("touch finds the dot where it is drawn", 0f, state.asShown(after)[1].gain, 1e-4f)
        assertEquals(0f, state.dotGain(1), 1e-4f)
        assertEquals(6f, state.dotGain(0), 1e-4f)
        state.glide(glide, 1f)
        val fresh = PeqCurveState().apply { setTarget(after, 0, 48_000f); snapToTarget() }
        for (i in fresh.combinedDb.indices) assertEquals(fresh.combinedDb[i], state.combinedDb[i], 1e-3f)

        state.snapToTarget()
        state.glide(glide, 0f)
        assertEquals("a finished glide cannot move the curve again", 6f, state.dotGain(1), 1e-4f)
    }

    @Test
    fun valuesReadClearly() {
        assertEquals("63 Hz", formatFrequency(63f))
        assertEquals("${"%.1f".format(33.3f)} Hz", formatFrequency(33.3f))
        assertEquals("${"%.2f".format(1.25f)} kHz", formatFrequency(1_250f))
        assertEquals("0.0 dB", formatGain(-0.01f))
        assertEquals("+${"%.1f".format(3f)} dB", formatGain(3f))
        assertEquals("−${"%.1f".format(3f)} dB", formatGain(-3f))
    }
}
