package com.varun.obsidian.features.equalizer

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.varun.obsidian.core.components.ObsidianSlider
import com.varun.obsidian.core.components.pressableScale
import com.varun.obsidian.core.components.tapHapticClickable
import com.varun.obsidian.core.utils.PerformanceMode
import com.varun.obsidian.theme.AnimationTokens

internal val PeqTouchTarget = 44.dp

@Composable
internal fun PeqCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(PeqColors.Card)
            .border(1.dp, Color.White.copy(alpha = 0.12f), shape)
            .padding(vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
internal fun PeqCardTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier = modifier, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
}

/** A segmented control whose white pill slides to the chosen option. */
@Composable
internal fun PeqSlidingSelector(
    options: List<String>,
    selectedIndex: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    trackColor: Color = PeqColors.Graph,
    describe: (Int) -> String = { options[it] },
) {
    val reduced = PerformanceMode.isReducedEffects()
    val position = animateFloatAsState(
        targetValue = selectedIndex.toFloat(),
        animationSpec = if (reduced) snap() else AnimationTokens.SnappySpring,
        label = "peqSelector",
    )
    val shape = RoundedCornerShape(24.dp)
    Box(
        modifier = modifier
            .height(IntrinsicSize.Min)
            .clip(shape)
            .background(trackColor)
            .border(1.dp, Color.White.copy(alpha = 0.12f), shape)
            .padding(2.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth(1f / options.size)
                .fillMaxHeight()
                .graphicsLayer { translationX = position.value * size.width }
                .clip(RoundedCornerShape(22.dp))
                .background(Color.White),
        )
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            options.forEachIndexed { index, label ->
                val isSelected = index == selectedIndex
                val ink by animateColorAsState(
                    targetValue = if (isSelected) Color.Black else Color.White,
                    animationSpec = if (reduced) snap() else AnimationTokens.fastTween(),
                    label = "peqSelectorInk",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = PeqTouchTarget)
                        .clip(RoundedCornerShape(22.dp))
                        .tapHapticClickable(enabled = enabled, role = Role.RadioButton) { onSelect(index) }
                        .semantics {
                            selected = isSelected
                            contentDescription = describe(index)
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        modifier = Modifier.clearAndSetSemantics { },
                        color = ink,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
internal fun PeqChip(
    selected: Boolean,
    enabled: Boolean,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (ink: Color) -> Unit,
) {
    Box(
        modifier = modifier
            .pressableScale(enabled = enabled, hapticsEnabled = false)
            .widthIn(min = PeqTouchTarget)
            .heightIn(min = PeqTouchTarget)
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) Color.White else PeqColors.Chip)
            .tapHapticClickable(enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .semantics {
                this.selected = selected
                contentDescription = description
            }
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.clearAndSetSemantics { }, contentAlignment = Alignment.Center) {
            content(if (selected) Color.Black else Color.White)
        }
    }
}

@Composable
internal fun PeqIconButton(
    icon: ImageVector,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(PeqTouchTarget)
            .pressableScale(enabled = enabled, hapticsEnabled = false)
            .clip(CircleShape)
            .background(PeqColors.Card)
            .border(1.dp, Color.White.copy(alpha = 0.15f), CircleShape)
            .tapHapticClickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = Color.White.copy(alpha = if (enabled) 1f else 0.35f),
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
internal fun PeqTextButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
) {
    Box(
        modifier = modifier
            .pressableScale(enabled = enabled, hapticsEnabled = false)
            .heightIn(min = PeqTouchTarget)
            .clip(RoundedCornerShape(12.dp))
            .background(if (filled) PeqColors.AmberText else Color.Transparent)
            .tapHapticClickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = if (filled) Color.Black else PeqColors.Label,
            fontSize = 14.sp,
            fontWeight = if (filled) FontWeight.Bold else FontWeight.Medium,
            textAlign = TextAlign.Center,
        )
    }
}

/** A labelled slider that reports while it moves, so the sound follows the finger. */
@Composable
internal fun PeqValueSlider(
    label: String,
    valueText: String,
    fraction: Float,
    enabled: Boolean,
    steps: Int,
    onLiveChange: (Float) -> Unit,
    onFinished: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val slider: @Composable (Modifier) -> Unit = { sliderModifier ->
        ObsidianSlider(
            value = fraction,
            onValueChange = onFinished,
            onLiveValueChange = onLiveChange,
            enabled = enabled,
            restingThumbRadius = 7.dp,
            modifier = sliderModifier.semantics {
                contentDescription = label
                stateDescription = valueText
                progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f, steps)
                if (enabled) {
                    setProgress { target ->
                        onFinished(target.coerceIn(0f, 1f))
                        true
                    }
                } else {
                    disabled()
                }
            },
        )
    }
    val title: @Composable (Modifier) -> Unit = {
        Text(label, modifier = it.clearAndSetSemantics { }, color = PeqColors.Label, fontSize = 13.sp)
    }
    val value: @Composable (Modifier) -> Unit = {
        Text(
            text = valueText,
            modifier = it.clearAndSetSemantics { },
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 1,
        )
    }

    val dimmed = modifier.graphicsLayer { alpha = if (enabled) 1f else 0.5f }
    // Small screens and large text give the slider the full width, so it stays easy to aim.
    if (LocalDensity.current.fontScale > 1.15f || LocalConfiguration.current.screenWidthDp < 360) {
        Column(dimmed.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                title(Modifier.weight(1f))
                value(Modifier)
            }
            slider(Modifier.fillMaxWidth())
        }
    } else {
        Row(
            modifier = dimmed.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            title(Modifier.width(70.dp))
            slider(Modifier.weight(1f))
            value(Modifier.width(74.dp))
        }
    }
}
