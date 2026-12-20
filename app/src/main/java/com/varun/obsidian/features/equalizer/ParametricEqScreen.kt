package com.varun.obsidian.features.equalizer

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.varun.obsidian.core.audio.LinearPhaseQuality
import com.varun.obsidian.core.audio.PeqPhaseMode
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.FilterBand
import com.varun.obsidian.core.audio.dsp.DigitalFilterEngine.FilterType
import com.varun.obsidian.core.audio.dsp.JadooDspManager
import com.varun.obsidian.core.audio.dsp.PeqSlot
import com.varun.obsidian.core.components.ObsidianSwitch
import com.varun.obsidian.core.components.pressableScale
import com.varun.obsidian.core.components.tapHapticClickable
import com.varun.obsidian.core.data.local.UserPreferencesManager
import com.varun.obsidian.core.utils.PerformanceMode
import com.varun.obsidian.core.utils.animatedStatusBarsPadding
import com.varun.obsidian.core.utils.landscapeSafeHorizontalPadding
import com.varun.obsidian.theme.ObsidianMotion
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

internal const val PEQ_CURVE_TAG = "peq_curve"
private val ScreenPadding = 20.dp
private val CardPadding = 16.dp

@Composable
fun ParametricEqScreen(
    onNavigateBack: () -> Unit,
    dspManager: JadooDspManager,
    userPreferencesManager: UserPreferencesManager? = null,
) {
    val bitPerfect by (userPreferencesManager?.bitPerfectModeFlow ?: remember { MutableStateFlow(false) })
        .collectAsStateWithLifecycle()
    val masterEnabled by dspManager.masterEnabled.collectAsStateWithLifecycle()
    val peqEnabled by dspManager.peqEnabled.collectAsStateWithLifecycle()
    val routeContext by dspManager.routeContext.collectAsStateWithLifecycle()
    // Passed on as State: only the parts that show a band's values recompose during a drag.
    val bands = dspManager.peqBandStates.collectAsStateWithLifecycle()

    val availability = peqAvailability(bitPerfect, masterEnabled, peqEnabled)
    val enabled = availability == PeqAvailability.READY
    var selectedIndex by rememberSaveable {
        mutableIntStateOf(bands.value.indexOfFirst { it.isEnabled }.coerceAtLeast(0))
    }
    var isLiveEdit by remember { mutableStateOf(false) }
    val editBand: PeqBandEdit = remember(dspManager) {
        { index, band, isFinal, epoch ->
            dspManager.setPeqBand(index, band, isFinal, epoch).also { isLiveEdit = it && !isFinal }
        }
    }
    val curveState = rememberPeqCurveState(bands, selectedIndex, routeContext.sampleRateHz) { isLiveEdit }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .animatedStatusBarsPadding()
            .landscapeSafeHorizontalPadding(),
    ) {
        PeqHeader(
            availability = availability,
            bands = bands,
            peqEnabled = peqEnabled,
            onNavigateBack = onNavigateBack,
            onEnabledChange = dspManager::setPeqEnabled,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(top = 4.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PeqNotice(
                availability = availability,
                onTurnOffBitPerfect = {
                    userPreferencesManager?.bitPerfectMode = false
                    dspManager.setMasterEnabled(true)
                    dspManager.setPeqEnabled(true)
                },
                onTurnOnEqualizer = { dspManager.setMasterEnabled(true) },
            )

            val contentAlpha = animateFloatAsState(
                targetValue = if (enabled) 1f else 0.42f,
                animationSpec = ObsidianMotion.TweenMedium,
                label = "peqContentAlpha",
            )
            Column(
                modifier = Modifier.graphicsLayer { alpha = contentAlpha.value },
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PeqToolbar(dspManager, enabled)
                PeqCurveCard(
                    state = curveState,
                    bands = bands,
                    bandsNow = { dspManager.peqBandStates.value },
                    epochNow = { dspManager.peqEditState.value.epoch },
                    selectedIndex = selectedIndex,
                    sampleRateHz = routeContext.sampleRateHz,
                    enabled = enabled,
                    onSelect = { selectedIndex = it },
                    onEdit = editBand,
                )
                PeqBandChips(bands, selectedIndex, enabled, onSelect = { selectedIndex = it })
                PeqBandCard(dspManager, bands, selectedIndex, enabled, editBand)
                PeqPhaseCard(dspManager, bands, enabled, isLiveEdit = { isLiveEdit })
                PeqTextButton(
                    text = "Reset all bands",
                    enabled = enabled,
                    onClick = dspManager::flattenPeqBands,
                    modifier = Modifier.padding(horizontal = ScreenPadding).fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(12.dp))
            Spacer(Modifier.navigationBarsPadding())
        }
    }
}

@Composable
private fun rememberBandsOn(bands: State<List<PeqBand>>): State<Int> =
    remember(bands) { derivedStateOf { bands.value.count { it.isEnabled } } }

private fun statusColor(availability: PeqAvailability) = when (availability) {
    PeqAvailability.READY -> PeqColors.Active
    PeqAvailability.BIT_PERFECT -> PeqColors.AmberStatus
    else -> PeqColors.Secondary
}

@Composable
private fun PeqHeader(
    availability: PeqAvailability,
    bands: State<List<PeqBand>>,
    peqEnabled: Boolean,
    onNavigateBack: () -> Unit,
    onEnabledChange: (Boolean) -> Unit,
) {
    val bandsOn by rememberBandsOn(bands)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ScreenPadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PeqIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", enabled = true, onClick = onNavigateBack)
        Column(Modifier.weight(1f)) {
            Text(
                text = "Parametric EQ",
                modifier = Modifier.semantics { heading() },
                color = Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.3).sp,
            )
            Text(
                text = peqStatusText(availability, bandsOn),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = statusColor(availability),
                fontSize = 12.5.sp,
            )
        }
        PeqPowerSwitch(availability, peqEnabled, onEnabledChange)

    }
}

@Composable
private fun PeqPowerSwitch(availability: PeqAvailability, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val usable = availability == PeqAvailability.READY || availability == PeqAvailability.SWITCHED_OFF
    ObsidianSwitch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = Modifier
            .graphicsLayer { alpha = if (usable) 1f else 0.42f }
            .semantics { contentDescription = "Parametric EQ" },
        enabled = usable,
        activeColor = Color.White,
    )
}

@Composable
private fun PeqNotice(
    availability: PeqAvailability,
    onTurnOffBitPerfect: () -> Unit,
    onTurnOnEqualizer: () -> Unit,
) {
    val isBitPerfect = availability == PeqAvailability.BIT_PERFECT
    if (!isBitPerfect && availability != PeqAvailability.EQUALIZER_OFF) return
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier = Modifier
            .padding(horizontal = ScreenPadding)
            .fillMaxWidth()
            .clip(shape)
            .background(PeqColors.Amber.copy(alpha = 0.12f))
            .border(1.dp, PeqColors.Amber.copy(alpha = 0.35f), shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = if (isBitPerfect) {
                "Bit-Perfect sends your music out unchanged, so every EQ setting is off while it is on."
            } else {
                "The main Equalizer is off, so these settings are not heard."
            },
            color = PeqColors.AmberText,
            fontSize = 14.sp,
            lineHeight = 20.sp,
        )
        PeqTextButton(
            text = if (isBitPerfect) "Turn off Bit-Perfect and use EQ" else "Turn on Equalizer",
            enabled = true,
            onClick = if (isBitPerfect) onTurnOffBitPerfect else onTurnOnEqualizer,
            modifier = Modifier.fillMaxWidth(),
            filled = true,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PeqToolbar(dspManager: JadooDspManager, enabled: Boolean) {
    val edit by dspManager.peqEditState.collectAsStateWithLifecycle()
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = ScreenPadding),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PeqSlidingSelector(
                options = PeqSlot.entries.map { it.name },
                selectedIndex = edit.slot.ordinal,
                enabled = enabled,
                onSelect = { dspManager.selectPeqSlot(PeqSlot.entries[it]) },
                modifier = Modifier.width(100.dp),
                trackColor = PeqColors.Card,
                describe = { "Version ${PeqSlot.entries[it].name}" },
            )
            PeqTextButton(
                text = "Copy ${edit.slot.name} to ${edit.slot.other.name}",
                enabled = enabled,
                onClick = dspManager::copyPeqToOtherSlot,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PeqIconButton(Icons.AutoMirrored.Rounded.Undo, "Undo", enabled && edit.canUndo, dspManager::undoPeqEdit)
            PeqIconButton(Icons.AutoMirrored.Rounded.Redo, "Redo", enabled && edit.canRedo, dspManager::redoPeqEdit)
        }
    }
}

@Composable
private fun PeqCurveCard(
    state: PeqCurveState,
    bands: State<List<PeqBand>>,
    bandsNow: () -> List<PeqBand>,
    epochNow: () -> Int,
    selectedIndex: Int,
    sampleRateHz: Float,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
    onEdit: PeqBandEdit,
) {
    val bandsOn by rememberBandsOn(bands)
    val shape = RoundedCornerShape(18.dp)
    val isShort = LocalConfiguration.current.screenHeightDp < 480
    PeqCurveEditor(
        state = state,
        bandsNow = bandsNow,
        epochNow = epochNow,
        selectedIndex = selectedIndex,
        sampleRateHz = sampleRateHz,
        enabled = enabled,
        onSelect = onSelect,
        onEdit = onEdit,
        modifier = Modifier
            .padding(horizontal = ScreenPadding)
            .fillMaxWidth()
            .height(if (isShort) 180.dp else 240.dp)
            .clip(shape)
            .background(PeqColors.Graph)
            .border(1.dp, Color.White.copy(alpha = 0.1f), shape)
            .testTag(PEQ_CURVE_TAG)
            .semantics {
                contentDescription = "Equalizer curve. Bands on: $bandsOn. Change them with the controls below."
            },
    )
}

@Composable
private fun PeqBandChips(
    bands: State<List<PeqBand>>,
    selectedIndex: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    val bandIsOn by remember(bands) { derivedStateOf { bands.value.map { it.isEnabled } } }
    val listState = rememberLazyListState()
    LaunchedEffect(selectedIndex) {
        // On opening, wait for the first layout so a visible chip is not scrolled needlessly.
        val layout = snapshotFlow { listState.layoutInfo }.first { it.visibleItemsInfo.isNotEmpty() }
        val item = layout.visibleItemsInfo.firstOrNull { it.index == selectedIndex }
        val isFullyVisible = item != null && item.offset >= layout.viewportStartOffset &&
            item.offset + item.size <= layout.viewportEndOffset
        if (!isFullyVisible) {
            val target = (selectedIndex - 2).coerceAtLeast(0)
            if (PerformanceMode.isReducedEffects()) listState.scrollToItem(target) else listState.animateScrollToItem(target)
        }
    }
    LazyRow(
        state = listState,
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        contentPadding = PaddingValues(horizontal = ScreenPadding),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(bandIsOn.size) { index ->
            val isOn = bandIsOn[index]
            val isSelected = index == selectedIndex
            PeqChip(
                selected = isSelected,
                enabled = enabled,
                description = "Band ${index + 1}, ${if (isOn) "on" else "off"}",
                onClick = { onSelect(index) },
            ) { ink ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isOn) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(if (isSelected) PeqColors.DotOnSelected else PeqColors.DotOn),
                        )
                    }
                    Text("${index + 1}", color = ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun PeqBandCard(
    dspManager: JadooDspManager,
    bands: State<List<PeqBand>>,
    selectedIndex: Int,
    enabled: Boolean,
    onEdit: PeqBandEdit,
) {
    val band by remember(bands, selectedIndex) { derivedStateOf { bands.value[selectedIndex] } }
    val phaseMode by dspManager.peqPhaseMode.collectAsStateWithLifecycle()
    // Always starts from the newest values, so one control can never undo another's change.
    val editState by dspManager.peqEditState.collectAsStateWithLifecycle()
    val epoch = editState.epoch
    val edit: (Boolean, FilterBand.() -> FilterBand) -> Unit = { isFinal, change ->
        onEdit(selectedIndex, dspManager.peqBandStates.value[selectedIndex].toFilterBand().change(), isFinal, epoch)
    }
    val bandName = "Band ${selectedIndex + 1}"

    PeqCard(Modifier.padding(horizontal = ScreenPadding)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = CardPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PeqCardTitle(bandName, Modifier.weight(1f).semantics { heading() })
            ObsidianSwitch(
                checked = band.isEnabled,
                onCheckedChange = { on -> edit(true) { copy(enabled = on) } },
                modifier = Modifier.semantics { contentDescription = bandName },
                enabled = enabled,
                activeColor = Color.White,
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .selectableGroup()
                .padding(horizontal = CardPadding),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterType.entries.forEach { type ->
                PeqChip(
                    selected = band.type == type,
                    enabled = enabled,
                    description = type.label,
                    onClick = { edit(true) { copy(type = type) } },
                ) { ink -> Text(type.label, color = ink, fontSize = 13.sp, fontWeight = FontWeight.Medium) }
            }
        }
        if (band.type == FilterType.AllPass && phaseMode == PeqPhaseMode.LINEAR) {
            Text(
                text = "All pass has no effect in Linear.",
                modifier = Modifier.padding(horizontal = CardPadding),
                color = PeqColors.Secondary,
                fontSize = 13.sp,
            )
        }
        // New bands get new sliders, so an unfinished drag ends on the band and version it began on.
        key(selectedIndex, epoch) { Column(Modifier.padding(horizontal = CardPadding)) {
            PeqValueSlider(
                label = "Frequency",
                valueText = formatFrequency(band.frequency),
                fraction = PeqScale.frequencyToFraction(band.frequency),
                enabled = enabled,
                steps = 39,
                onLiveChange = { edit(false) { copy(frequencyHz = frequencyAt(it)) } },
                onFinished = { edit(true) { copy(frequencyHz = frequencyAt(it)) } },
            )
            PeqValueSlider(
                label = "Gain",
                valueText = if (band.type.usesGain) formatGain(band.gain) else "Not used",
                fraction = PeqScale.gainToFraction(band.dotGain),
                enabled = enabled && band.type.usesGain,
                steps = 59,
                onLiveChange = { edit(false) { copy(gainDb = PeqScale.fractionToGain(it)) } },
                onFinished = { edit(true) { copy(gainDb = PeqScale.fractionToGain(it)) } },
            )
            PeqValueSlider(
                label = "Width (Q)",
                valueText = "%.2f".format(band.q),
                fraction = PeqScale.qToFraction(band.q),
                enabled = enabled,
                steps = 39,
                onLiveChange = { edit(false) { copy(q = PeqScale.fractionToQ(it)) } },
                onFinished = { edit(true) { copy(q = PeqScale.fractionToQ(it)) } },
            )
        } }
    }
}

private fun frequencyAt(fraction: Float) = PeqScale.tidyFrequency(PeqScale.fractionToFrequency(fraction))

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PeqPhaseCard(
    dspManager: JadooDspManager,
    bands: State<List<PeqBand>>,
    enabled: Boolean,
    isLiveEdit: () -> Boolean,
) {
    val mode by dspManager.peqPhaseMode.collectAsStateWithLifecycle()
    val quality by dspManager.peqLinearQuality.collectAsStateWithLifecycle()

    PeqCard(Modifier.padding(horizontal = ScreenPadding)) {
        Column(
            modifier = Modifier.padding(horizontal = CardPadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PeqCardTitle("Phase", Modifier.semantics { heading() })
            PeqSlidingSelector(
                options = listOf("Minimum", "Linear"),
                selectedIndex = if (mode == PeqPhaseMode.LINEAR) 1 else 0,
                enabled = enabled,
                onSelect = { dspManager.setPeqPhaseMode(if (it == 1) PeqPhaseMode.LINEAR else PeqPhaseMode.MINIMUM) },
                modifier = Modifier.fillMaxWidth(),
            )
            if (mode == PeqPhaseMode.MINIMUM) {
                PeqBodyText("No added delay and light on battery. Best for everyday listening.")
            } else {
                // Large text needs the full width, or the names would break in the middle of a word.
                val stacked = LocalDensity.current.fontScale > 1.3f
                FlowRow(
                    modifier = Modifier.fillMaxWidth().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    maxItemsInEachRow = if (stacked) 1 else LinearPhaseQuality.entries.size,
                ) {
                    LinearPhaseQuality.entries.forEach { option ->
                        PeqChip(
                            selected = option == quality,
                            enabled = enabled,
                            description = "${option.label}, ${option.delayMs} milliseconds",
                            onClick = { dspManager.setPeqLinearQuality(option) },
                            modifier = Modifier.weight(1f),
                        ) { ink ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = option.label,
                                    color = ink,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = "${option.delayMs} ms",
                                    color = ink.copy(alpha = 0.7f),
                                    fontSize = 12.sp,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }
                PeqBodyText(
                    "Keeps bass and treble in time. Uses more battery, and strong narrow bands can add a faint " +
                        "echo before drum hits."
                )
                if (enabled) {
                    PeqLinearStatus(dspManager, bands, quality, isLiveEdit)
                }
            }
        }
    }
}

@Composable
private fun PeqBodyText(text: String) =
    Text(text, color = PeqColors.Secondary, fontSize = 13.sp, lineHeight = 19.sp)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PeqLinearStatus(
    dspManager: JadooDspManager,
    bands: State<List<PeqBand>>,
    quality: LinearPhaseQuality,
    isLiveEdit: () -> Boolean,
) {
    val accuracy by dspManager.peqLinearAccuracy.collectAsStateWithLifecycle()
    val snapshot by dspManager.peqSnapshot.collectAsStateWithLifecycle()
    val current = accuracy?.takeIf { it.snapshot == snapshot && it.quality == quality }
    var settled by remember { mutableStateOf<PeqLinearMessage?>(null) }
    // While a finger moves, keep the last finished result instead of flickering.
    val message = settled?.takeIf { current == null && isLiveEdit() }
        ?: peqLinearMessage(bands.value, quality, current)
    LaunchedEffect(message) { settled = message }

    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = PeqTouchTarget)
            .clip(RoundedCornerShape(12.dp))
            .background(if (message.isWarning) PeqColors.Amber.copy(alpha = 0.14f) else PeqColors.Graph)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message.text,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = if (message.isWarning) PeqColors.AmberText else PeqColors.Label,
            fontSize = 13.sp,
            lineHeight = 18.sp,
        )
        if (message.offerPrecise) {
            PeqTextButton(
                text = "Use Precise",
                enabled = true,
                onClick = { dspManager.setPeqLinearQuality(LinearPhaseQuality.PRECISE) },
                filled = true,
            )
        }
    }
}

/** The entry on the Equalizer screen. It opens even while the EQ is bypassed, so the reason can be read. */
@Composable
internal fun ParametricEqSummaryCard(
    dspManager: JadooDspManager,
    bitPerfect: Boolean,
    onOpen: () -> Unit,
) {
    val masterEnabled by dspManager.masterEnabled.collectAsStateWithLifecycle()
    val peqEnabled by dspManager.peqEnabled.collectAsStateWithLifecycle()
    val routeContext by dspManager.routeContext.collectAsStateWithLifecycle()
    val bands = dspManager.peqBandStates.collectAsStateWithLifecycle()
    val bandsOn by rememberBandsOn(bands)
    val availability = peqAvailability(bitPerfect, masterEnabled, peqEnabled)
    val curveState = rememberPeqCurveState(bands, 0, routeContext.sampleRateHz) { false }
    val shape = RoundedCornerShape(20.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .pressableScale(0.98f, hapticsEnabled = false)
            .clip(shape)
            .background(PeqColors.Card)
            .border(1.dp, Color.White.copy(alpha = 0.12f), shape)
            .tapHapticClickable(onClickLabel = "Open parametric EQ", role = Role.Button, onClick = onOpen)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                PeqCardTitle("Parametric EQ")
                Text(peqStatusText(availability, bandsOn), color = statusColor(availability), fontSize = 12.5.sp)
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = PeqColors.Secondary,
                modifier = Modifier.padding(horizontal = 8.dp).size(22.dp),
            )
            PeqPowerSwitch(availability, peqEnabled, dspManager::setPeqEnabled)

        }
        PeqCurvePreview(
            state = curveState,
            active = availability == PeqAvailability.READY,
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(PeqColors.Graph)
                .clearAndSetSemantics { },
        )
    }
}
