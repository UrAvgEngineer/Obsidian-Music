package com.varun.obsidian.features.equalizer

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine
import com.varun.obsidian.core.utils.PerformanceMode
import com.varun.obsidian.theme.AnimationTokens
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.hypot

internal object PeqColors {
    val Card = Color(0xFF161820)
    val Graph = Color(0xFF0D0E12)
    val Chip = Color(0xFF22242B)
    val Curve = Color(0xFF60A5FA)
    val CurveOff = Color(0xFF6B7280)
    val Secondary = Color(0xFF9E9EA7)
    val Label = Color(0xFFD1D5DB)
    val Active = Color(0xFF6EE7B7)
    val AmberText = Color(0xFFFDE68A)
    val Amber = Color(0xFFF59E0B)
    val AmberStatus = Color(0xFFFBBF24)
    val DotOn = Color(0xFF34D399)
    val DotOnSelected = Color(0xFF059669)
}

private const val BANDS = DigitalFilterEngine.MAX_BANDS
private const val SAMPLES = 720
private val SAMPLE_HZ = FloatArray(SAMPLES) { PeqScale.fractionToFrequency(it / (SAMPLES - 1f)) }

/**
 * What the graph is showing right now.
 *
 * Kept outside composition: a drag rewrites these arrays and invalidates only the drawing.
 * Each band has its own cached response, so moving one band never recalculates the other 15.
 */
@Stable
internal class PeqCurveState {
    private class Frame {
        val combined = FloatArray(SAMPLES)
        val selected = FloatArray(SAMPLES)
        val dotPosition = FloatArray(BANDS)
        val dotGain = FloatArray(BANDS)
        val dotAlpha = FloatArray(BANDS)

        fun lerpFrom(a: Frame, b: Frame, t: Float) {
            mix(combined, a.combined, b.combined, t)
            mix(selected, a.selected, b.selected, t)
            mix(dotPosition, a.dotPosition, b.dotPosition, t)
            mix(dotGain, a.dotGain, b.dotGain, t)
            mix(dotAlpha, a.dotAlpha, b.dotAlpha, t)
        }

        private fun mix(out: FloatArray, a: FloatArray, b: FloatArray, t: Float) {
            for (i in out.indices) out[i] = a[i] + (b[i] - a[i]) * t
        }
    }

    private val shown = Frame()
    private val from = Frame()
    private val target = Frame()
    private val responses = Array(BANDS) { FloatArray(SAMPLES) }
    private val responseBands = arrayOfNulls<PeqBand>(BANDS)
    private var responseRate = 0f
    private var selectedIndex = -1
    private var glideId = 0

    /** Changes whenever the shown curve changes. Read it while drawing. */
    var version by mutableIntStateOf(0)
        private set

    val combinedDb: FloatArray get() = shown.combined
    val selectedDb: FloatArray get() = shown.selected
    fun dotFrequency(index: Int): Float = PeqScale.fractionToFrequency(shown.dotPosition[index])
    fun dotGain(index: Int): Float = shown.dotGain[index]
    fun dotAlpha(index: Int): Float = shown.dotAlpha[index].coerceIn(0f, 1f)

    /** @return true when the shown curve has to move to reach the new target. */
    fun setTarget(bands: List<PeqBand>, selected: Int, sampleRateHz: Float): Boolean {
        val rateChanged = responseRate != sampleRateHz
        responseRate = sampleRateHz
        var changed = rateChanged
        for (i in 0 until BANDS) {
            val band = bands.getOrNull(i) ?: continue
            if (!rateChanged && responseBands[i] == band) continue
            changed = true
            responseBands[i] = band
            updateResponse(i, band, sampleRateHz)
            target.dotPosition[i] = PeqScale.frequencyToFraction(band.frequency)
            target.dotGain[i] = band.dotGain
            target.dotAlpha[i] = if (band.isEnabled) 1f else 0f
            // A hidden dot appears in place instead of flying in from an old position.
            if (shown.dotAlpha[i] <= 0f) {
                shown.dotPosition[i] = target.dotPosition[i]
                shown.dotGain[i] = target.dotGain[i]
            }
        }
        if (changed) {
            for (s in 0 until SAMPLES) {
                var sum = 0f
                for (i in 0 until BANDS) sum += responses[i][s]
                target.combined[s] = sum
            }
        }
        val selectionChanged = selectedIndex != selected
        selectedIndex = selected
        responses.getOrNull(selected)?.copyInto(target.selected)
        if (selectionChanged) {
            target.selected.copyInto(shown.selected)
            version++
        }
        return changed
    }

    /** Shows the target at once and ends any glide. */
    fun snapToTarget() {
        glideId++
        shown.lerpFrom(target, target, 0f)
        version++
    }

    fun startGlide(): Int {
        from.lerpFrom(shown, shown, 0f)
        return ++glideId
    }

    /** Ignored once another glide or a finger has taken over. */
    fun glide(id: Int, progress: Float) {
        if (id != glideId) return
        shown.lerpFrom(from, target, progress)
        version++
    }

    /** The bands as drawn right now, which differs from [bands] while gliding. */
    fun asShown(bands: List<PeqBand>): List<PeqBand> =
        bands.map { it.copy(frequency = dotFrequency(it.index), gain = dotGain(it.index)) }

    private fun updateResponse(index: Int, band: PeqBand, sampleRateHz: Float) {
        val out = responses[index]
        if (!band.isEnabled) {
            out.fill(0f)
            return
        }
        val rate = DigitalFilterEngine.sanitizeSampleRate(sampleRateHz.toDouble())
        val c = DigitalFilterEngine.coefficientsFor(band.toFilterBand(), rate)
        for (s in 0 until SAMPLES) {
            out[s] = DigitalFilterEngine.evaluateMagnitudeResponseDb(
                c.b0, c.b1, c.b2, c.a1, c.a2, SAMPLE_HZ[s].toDouble(), rate,
            ).toFloat()
        }
    }
}

/**
 * Keeps a [PeqCurveState] in step with the bands. Finger movements are shown at once; undo, reset,
 * A/B and on/off glide with the app's slider spring.
 */
@Composable
internal fun rememberPeqCurveState(
    bands: State<List<PeqBand>>,
    selectedIndex: Int,
    sampleRateHz: Float,
    isLiveEdit: () -> Boolean,
): PeqCurveState {
    val state = remember {
        PeqCurveState().apply {
            setTarget(bands.value, selectedIndex, sampleRateHz)
            snapToTarget()
        }
    }
    val currentSelected by rememberUpdatedState(selectedIndex)
    val currentRate by rememberUpdatedState(sampleRateHz)
    val currentIsLive by rememberUpdatedState(isLiveEdit)
    LaunchedEffect(state) {
        snapshotFlow { Triple(bands.value, currentSelected, currentRate) }
            .collectLatest { (newBands, selected, rate) ->
                val moved = state.setTarget(newBands, selected, rate)
                if (!moved || currentIsLive() || PerformanceMode.isReducedEffects()) {
                    state.snapToTarget()
                } else {
                    val glide = state.startGlide()
                    animate(0f, 1f, animationSpec = AnimationTokens.SnappySpring) { value, _ -> state.glide(glide, value) }
                    state.snapToTarget()
                }
            }
    }
    return state
}

private fun Density.plotFor(width: Float, height: Float) = PeqPlot(
    left = 16.dp.toPx(),
    top = 12.dp.toPx(),
    right = width - 16.dp.toPx(),
    bottom = height - 28.dp.toPx(),
)

/** Returns false when the edit came from a gesture that no longer applies. */
internal typealias PeqBandEdit =
    (index: Int, band: DigitalFilterEngine.FilterBand, isFinal: Boolean, epoch: Int?) -> Boolean

/** The editable graph. Dots can be dragged; everywhere else still scrolls the page. */
@Composable
internal fun PeqCurveEditor(
    state: PeqCurveState,
    bandsNow: () -> List<PeqBand>,
    selectedIndex: Int,
    sampleRateHz: Float,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
    epochNow: () -> Int,
    onEdit: PeqBandEdit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    // Sized from dp so large text settings cannot push the labels over the curve.
    val labels = remember(measurer, density) {
        with(density) {
            val axis = TextStyle(fontSize = 11.dp.toSp(), color = PeqColors.Secondary)
            val number = TextStyle(fontSize = 11.dp.toSp(), fontWeight = FontWeight.Bold)
            GraphLabels(
                frequencies = listOf(50f to "50", 200f to "200", 1_000f to "1k", 5_000f to "5k", 12_000f to "12k")
                    .map { (hz, text) -> hz to measurer.measure(text, axis) },
                gains = listOf(12f to "+12", 0f to "0", -12f to "−12 dB")
                    .map { (db, text) -> db to measurer.measure(text, axis) },
                numbers = List(BANDS) { measurer.measure("${it + 1}", number) },
            )
        }
    }

    var draggedIndex by remember { mutableIntStateOf(-1) }
    val reduced = PerformanceMode.isReducedEffects()
    val halo = animateFloatAsState(
        targetValue = if (draggedIndex >= 0) 22f else 16f,
        animationSpec = if (reduced) snap() else AnimationTokens.SnappySpring,
        label = "peqHalo",
    )

    val currentSelected by rememberUpdatedState(selectedIndex)
    val currentRate by rememberUpdatedState(sampleRateHz)
    val currentOnSelect by rememberUpdatedState(onSelect)
    val currentOnEdit by rememberUpdatedState(onEdit)
    val currentBands by rememberUpdatedState(bandsNow)
    val currentEpoch by rememberUpdatedState(epochNow)
    val paths = remember { CurvePaths() }

    Canvas(
        modifier = modifier.pointerInput(enabled) {
            if (!enabled) return@pointerInput
            val slop = 4.dp.toPx()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val plot = plotFor(size.width.toFloat(), size.height.toFloat())
                val index = hitTestBand(
                    plot = plot,
                    bands = state.asShown(currentBands()),
                    selectedIndex = currentSelected,
                    x = down.position.x,
                    y = down.position.y,
                    reachPx = 22.dp.toPx(),
                    preferSelectedPx = 8.dp.toPx(),
                ) ?: return@awaitEachGesture

                down.consume()
                state.snapToTarget()
                val epoch = currentEpoch()
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                currentOnSelect(index)
                val start = currentBands()[index]
                val dot = Offset(plot.x(start.frequency), plot.y(start.dotGain))
                var origin = down.position
                var latest = start.toFilterBand()
                var dragging = false
                draggedIndex = index
                try {
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        if (change.positionChange() == Offset.Zero) continue
                        change.consume()
                        if (!dragging) {
                            val travelled = change.position - down.position
                            if (hypot(travelled.x, travelled.y) < slop) continue
                            dragging = true
                            origin = change.position
                        }
                        // Measured from where the drag began, so the dot never jumps to the finger.
                        val at = dot + (change.position - origin)
                        // Only position comes from the dot; another finger may change the rest.
                        val next = currentBands()[index].toFilterBand().copy(
                            frequencyHz = PeqScale.tidyFrequency(plot.frequency(at.x)),
                            gainDb = if (start.type.usesGain) PeqScale.tidyGain(plot.db(at.y)) else latest.gainDb,
                        )
                        if (next == latest) continue
                        if ((next.gainDb > 0f) != (latest.gainDb > 0f)) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        latest = next
                        if (!currentOnEdit(index, next, false, epoch)) break
                        state.setTarget(currentBands(), index, currentRate)
                        state.snapToTarget()
                    }
                } finally {
                    // Also runs when the gesture is cancelled, so the last value is always kept.
                    draggedIndex = -1
                    if (dragging) {
                        val last = currentBands()[index].toFilterBand()
                            .copy(frequencyHz = latest.frequencyHz, gainDb = latest.gainDb)
                        currentOnEdit(index, last, true, epoch)
                    }
                }
            }
        },
    ) {
        val plot = plotFor(size.width, size.height)
        drawGrid(plot, labels)
        drawCurves(state, plot, paths, enabled, showSelected = true)
        drawDots(state, plot, labels.numbers, selectedIndex, halo.value.dp.toPx())
    }
}

/** A small read-only picture of the curve. */
@Composable
internal fun PeqCurvePreview(state: PeqCurveState, active: Boolean, modifier: Modifier = Modifier) {
    val paths = remember { CurvePaths() }
    Canvas(modifier) {
        val plot = PeqPlot(0f, 0f, size.width, size.height)
        drawLine(
            color = Color.White.copy(alpha = 0.12f),
            start = Offset(0f, plot.y(0f)),
            end = Offset(size.width, plot.y(0f)),
            strokeWidth = 1.dp.toPx(),
        )
        drawCurves(state, plot, paths, active, showSelected = false)
    }
}

private class GraphLabels(
    val frequencies: List<Pair<Float, TextLayoutResult>>,
    val gains: List<Pair<Float, TextLayoutResult>>,
    val numbers: List<TextLayoutResult>,
)

private class CurvePaths {
    val line = Path()
    val fill = Path()
    val selected = Path()
}

private fun DrawScope.drawGrid(plot: PeqPlot, labels: GraphLabels) {
    for ((hz, text) in labels.frequencies) {
        val x = plot.x(hz)
        drawLine(Color.White.copy(alpha = 0.06f), Offset(x, plot.top), Offset(x, plot.bottom), 1.dp.toPx())
        drawText(text, topLeft = Offset(x - text.size.width / 2f, size.height - 8.dp.toPx() - text.size.height))
    }
    for ((db, text) in labels.gains) {
        val y = plot.y(db)
        val alpha = if (db == 0f) 0.18f else 0.06f
        drawLine(Color.White.copy(alpha = alpha), Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
        drawText(text, topLeft = Offset(8.dp.toPx(), y - text.size.height - 2.dp.toPx()))
    }
}

private fun DrawScope.drawCurves(
    state: PeqCurveState,
    plot: PeqPlot,
    paths: CurvePaths,
    active: Boolean,
    showSelected: Boolean,
) {
    state.version // Redraw, without recomposing, whenever the curve moves.
    val color = if (active) PeqColors.Curve else PeqColors.CurveOff
    trace(paths.line, state.combinedDb, plot)
    paths.fill.rewind()
    paths.fill.addPath(paths.line)
    paths.fill.lineTo(size.width, plot.y(0f))
    paths.fill.lineTo(0f, plot.y(0f))
    paths.fill.close()
    clipRect {
        drawPath(
            path = paths.fill,
            brush = Brush.verticalGradient(
                0f to color.copy(alpha = 0.26f),
                0.5f to color.copy(alpha = 0.08f),
                1f to color.copy(alpha = 0.26f),
                startY = plot.top,
                endY = plot.bottom,
            ),
        )
        if (showSelected) {
            trace(paths.selected, state.selectedDb, plot)
            drawPath(
                path = paths.selected,
                color = Color.White.copy(alpha = 0.45f),
                style = Stroke(
                    width = 1.5.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx())),
                ),
            )
        }
        drawPath(
            path = paths.line,
            color = color,
            style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

/** Runs edge to edge: the first and last points continue across the side insets. */
private fun DrawScope.trace(path: Path, db: FloatArray, plot: PeqPlot) {
    // Far outside the card nothing is visible, and huge coordinates slow path rendering down.
    fun yAt(i: Int) = plot.y(db[i].coerceIn(-60f, 60f))
    path.rewind()
    path.moveTo(0f, yAt(0))
    val step = (plot.right - plot.left) / (SAMPLES - 1)
    for (i in 0 until SAMPLES) path.lineTo(plot.left + i * step, yAt(i))
    path.lineTo(size.width, yAt(SAMPLES - 1))
}

private fun DrawScope.drawDots(
    state: PeqCurveState,
    plot: PeqPlot,
    numbers: List<TextLayoutResult>,
    selectedIndex: Int,
    haloRadius: Float,
) {
    fun dot(i: Int) {
        val alpha = state.dotAlpha(i)
        if (alpha <= 0f) return
        val selected = i == selectedIndex
        val center = Offset(plot.x(state.dotFrequency(i)), plot.y(state.dotGain(i)))
        val radius = 11.dp.toPx()
        if (selected) drawCircle(Color.White.copy(alpha = 0.18f * alpha), haloRadius, center)
        drawCircle(if (selected) Color.White else PeqColors.Chip, radius, center, alpha)
        drawCircle(Color.White.copy(alpha = 0.6f * alpha), radius, center, style = Stroke(1.5.dp.toPx()))
        val number = numbers[i]
        drawText(
            textLayoutResult = number,
            color = if (selected) Color.Black else Color.White,
            topLeft = center - Offset(number.size.width / 2f, number.size.height / 2f),
            alpha = alpha,
        )
    }
    for (i in 0 until BANDS) if (i != selectedIndex) dot(i)
    if (selectedIndex in 0 until BANDS) dot(selectedIndex)
}
