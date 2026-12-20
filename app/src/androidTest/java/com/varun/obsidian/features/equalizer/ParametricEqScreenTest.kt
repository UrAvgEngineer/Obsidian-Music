package com.varun.obsidian.features.equalizer

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.varun.obsidian.core.audio.LinearPhaseQuality
import com.varun.obsidian.core.audio.PeqPhaseMode
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.FilterBand
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.FilterType
import com.varun.obsidian.core.audio.dsp.JadooDspManager
import com.varun.obsidian.core.audio.dsp.PeqSlot
import com.varun.obsidian.core.data.local.UserPreferencesManager
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class ParametricEqScreenTest {

    // The default test dispatcher runs UI updates inline on the thread that sends them, here the
    // linear-phase worker. Queueing them keeps them on the main thread, as in the app.
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>(StandardTestDispatcher())

    private lateinit var dsp: JadooDspManager
    private lateinit var prefs: UserPreferencesManager

    /** Keeps these tests away from the app's own settings. */
    private class IsolatedContext(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            super.getSharedPreferences("peq_test_$name", mode)
    }

    @Before
    fun setUp() {
        val context = IsolatedContext(ApplicationProvider.getApplicationContext())
        for (name in listOf("obsidian_dsp_prefs", "obsidian_prefs")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        dsp = JadooDspManager(context)
        prefs = UserPreferencesManager(context)
        prefs.bitPerfectMode = false
        dsp.setMasterEnabled(true)
        dsp.setPeqEnabled(true)
        dsp.setPeqBand(4, FilterBand(true, FilterType.Peak, 600f, 0f, 1f))
    }

    @After
    fun tearDown() = dsp.linearKernelManager.shutdown()

    private fun show() = rule.setContent { ParametricEqScreen({}, dsp, prefs) }

    private fun band(index: Int = 4) = dsp.peqBandStates.value[index]

    private fun slider(label: String) = rule.onNode(
        hasContentDescription(label) and SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo)
    )

    private fun switch(label: String) = rule.onNode(hasContentDescription(label) and isToggleable())

    private fun dotPosition(width: Int, height: Int): Offset {
        val d = rule.density.density
        val plot = PeqPlot(16 * d, 12 * d, width - 16 * d, height - 28 * d)
        return Offset(plot.x(band().frequency), plot.y(band().dotGain))
    }

    @Test
    fun draggingADotIsOneUndoStepAndFollowsTheFinger() {
        show()
        val before = band()
        val d = rule.density.density
        rule.onNodeWithTag(PEQ_CURVE_TAG).performTouchInput {
            down(dotPosition(width, height))
            repeat(6) { moveBy(Offset(5 * d, -4 * d)) }
        }
        rule.waitForIdle()
        assertTrue("sound follows before the finger lifts", band().gain > 2f)
        rule.onNodeWithTag(PEQ_CURVE_TAG).performTouchInput {
            repeat(6) { moveBy(Offset(5 * d, -4 * d)) }
            up()
        }
        rule.waitForIdle()
        val after = band()
        assertTrue("frequency ${after.frequency}", after.frequency > before.frequency * 1.5f)
        // 12 moves of 4 dp, less the first one used to recognise the drag. The graph spans 36 dB.
        val graphDp = rule.onNodeWithTag(PEQ_CURVE_TAG).fetchSemanticsNode().size.height / d - 40f
        assertEquals(11 * 4 * 36f / graphDp, after.gain, 0.2f)

        rule.onNodeWithContentDescription("Undo").performClick()
        assertEquals(before, band())
        rule.onNodeWithContentDescription("Undo").assertIsEnabled()
        rule.onNodeWithContentDescription("Redo").performClick()
        assertEquals(after, band())
    }

    @Test
    fun switchingVersionMidDragLeavesTheOtherVersionAlone() {
        show()
        val d = rule.density.density
        val before = band()
        dsp.selectPeqSlot(PeqSlot.B)
        val untouched = band()
        for (target in listOf("dot", "slider")) {
            dsp.selectPeqSlot(PeqSlot.A)
            rule.waitForIdle()
            if (target == "slider") slider("Gain").performScrollTo()
            val node = if (target == "dot") rule.onNodeWithTag(PEQ_CURVE_TAG) else slider("Gain")
            node.performTouchInput {
                down(if (target == "dot") dotPosition(width, height) else center)
                val step = if (target == "dot") Offset(0f, -8 * d) else Offset(width * 0.12f, 0f)
                repeat(3) { moveBy(step) }
            }
            rule.waitForIdle()
            assertTrue("$target moved", band().gain > before.gain + 1f)
            dsp.selectPeqSlot(PeqSlot.B)
            rule.waitForIdle()
            rule.onNodeWithTag(PEQ_CURVE_TAG).performTouchInput { moveBy(Offset(20 * d, 0f)); up() }
            rule.waitForIdle()
            assertEquals("$target must not write into B", untouched, band())
            dsp.selectPeqSlot(PeqSlot.A)
            assertTrue("$target stays in A", band().gain > before.gain + 1f)
            dsp.undoPeqEdit()
        }
    }

    @Test
    fun touchingADotDoesNotMoveItAndSwipingEmptyGraphScrolls() {
        show()
        val before = band()
        rule.onNodeWithTag(PEQ_CURVE_TAG).performTouchInput {
            down(dotPosition(width, height) + Offset(6f, 6f))
            up()
        }
        assertEquals(before, band())
        val topBefore = rule.onNodeWithTag(PEQ_CURVE_TAG).fetchSemanticsNode().positionInRoot.y
        rule.onNodeWithTag(PEQ_CURVE_TAG).performTouchInput {
            down(Offset(width * 0.9f, height * 0.9f))
            repeat(10) { moveBy(Offset(0f, -height * 0.07f)) }
            up()
        }
        rule.waitForIdle()
        assertTrue(rule.onNodeWithTag(PEQ_CURVE_TAG).fetchSemanticsNode().positionInRoot.y < topBefore)
        assertEquals(before, band())
    }

    @Test
    fun slidersUpdateWhileDraggingAndThroughAccessibility() {
        show()
        slider("Gain").performScrollTo()
        slider("Gain").performTouchInput {
            down(center)
            moveBy(Offset(width * 0.1f, 0f))
            moveBy(Offset(width * 0.1f, 0f))
        }
        rule.waitForIdle()
        assertTrue("changes before the finger lifts: ${band().gain}", band().gain > 3f)
        slider("Gain").performTouchInput { up() }
        rule.waitForIdle()
        slider("Frequency").performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        assertEquals(20f, band().frequency, 0f)
        slider("Width (Q)").performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        assertEquals(18f, band().q, 0f)
    }

    @Test
    fun gainIsUnavailableForFiltersWithoutIt() {
        show()
        // performScrollTo moves only the nearest scroller, so bring the card into view first.
        slider("Frequency").performScrollTo()
        rule.onNodeWithContentDescription("Notch").performScrollTo().performClick()
        assertEquals(FilterType.Notch, band().type)
        slider("Gain").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Band 6, off").performScrollTo().performClick()
        slider("Frequency").performScrollTo()
        rule.onNodeWithContentDescription("Low shelf").performScrollTo().performClick()
        assertFalse("choosing a type does not switch the band on", band(5).isEnabled)
        switch("Band 6").performScrollTo().performClick()
        assertTrue(band(5).isEnabled)
    }

    @Test
    fun bitPerfectNoticeLocksControlsAndItsButtonMakesTheEqWork() {
        prefs.bitPerfectMode = true
        dsp.setMasterEnabled(false)
        dsp.setPeqEnabled(false)
        show()
        rule.onNodeWithText("Bypassed by Bit-Perfect").assertExists()
        switch("Parametric EQ").assertIsNotEnabled()
        slider("Gain").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Linear").assertIsNotEnabled()
        rule.onNodeWithText("Turn off Bit-Perfect and use EQ").performClick()
        rule.waitForIdle()
        assertFalse(prefs.bitPerfectMode)
        rule.onNodeWithText("Active, 1 band on").assertExists()
        slider("Gain").assertIsEnabled()
    }

    @Test
    fun equalizerOffNoticeTurnsItOn() {
        dsp.setMasterEnabled(false)
        show()
        rule.onNodeWithText("Equalizer is off").assertExists()
        rule.onNodeWithText("Turn on Equalizer").performClick()
        rule.waitForIdle()
        assertTrue(dsp.masterEnabled.value)
        rule.onNodeWithText("Turn on Equalizer").assertDoesNotExist()
    }

    @Test
    fun versionsPhaseAndSelectionSurviveRecreation() {
        val restoration = StateRestorationTester(rule)
        restoration.setContent { ParametricEqScreen({}, dsp, prefs) }
        rule.onNodeWithContentDescription("Version B").performClick()
        rule.onNodeWithContentDescription("Band 2, off").performScrollTo().performClick()
        rule.onNodeWithContentDescription("Linear").performScrollTo().performClick()
        rule.onNodeWithContentDescription("Precise, 192 milliseconds").performScrollTo().performClick()
        restoration.emulateSavedInstanceStateRestore()
        assertEquals(PeqSlot.B, dsp.peqEditState.value.slot)
        assertEquals(PeqPhaseMode.LINEAR, dsp.peqPhaseMode.value)
        assertEquals(LinearPhaseQuality.PRECISE, dsp.peqLinearQuality.value)
        rule.onNodeWithContentDescription("Version B").assertIsSelected()
        switch("Band 2").assertExists()
    }

    @Test
    fun linearReportsHowCloselyItMatches() {
        dsp.setPeqPhaseMode(PeqPhaseMode.LINEAR)
        dsp.setPeqLinearQuality(LinearPhaseQuality.EFFICIENT)
        dsp.setPeqBand(4, FilterBand(true, FilterType.Peak, 30f, 12f, 12f))
        show()
        rule.waitUntil(30_000) {
            rule.onAllNodes(androidx.compose.ui.test.hasText("Use Precise")).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Band 5 is too narrow for Efficient", substring = true).assertExists()
        rule.onNodeWithText("Use Precise").performScrollTo().performClick()
        assertEquals(LinearPhaseQuality.PRECISE, dsp.peqLinearQuality.value)
    }

    @Test
    fun summaryCardOpensEvenWhenBypassed() {
        var opened by mutableStateOf(false)
        dsp.setMasterEnabled(false)
        rule.setContent { ParametricEqSummaryCard(dsp, bitPerfect = true, onOpen = { opened = true }) }
        rule.onNodeWithText("Bypassed by Bit-Perfect").performClick()
        assertTrue(opened)
    }
}
