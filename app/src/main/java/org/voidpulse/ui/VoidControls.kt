package org.voidpulse.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.voidpulse.ui.theme.VoidTheme
import org.voidpulse.ui.theme.rememberShape

/**
 * The app's slider and switch, shaped by the corner-radius slider.
 *
 * Material's own draw both with fixed shapes -- a pill track, a circular thumb,
 * a stadium switch -- so "Corners" reshaped every card, cover and button in the
 * app and left the controls in the settings panel alone, which is exactly where
 * the slider itself lives. These take their corners from
 * [org.voidpulse.ui.theme.LocalVoidRadiusPercent] like everything else: at 0
 * they are square, at 100 they are the pills Material would have drawn.
 *
 * The thickness is a parameter for the same reason the desktop's EQ rows are
 * thinner than its settings rows: a screen with twelve sliders stacked on it
 * reads better with less ink per slider.
 */
// The thumb/track slots are the only way to reshape a Material slider, and
// they are still marked experimental; the alternative is not reshaping it.
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun VoidSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    onValueChangeFinished: (() -> Unit)? = null,
    trackHeight: Dp = 6.dp,
    thumbWidth: Dp = 8.dp,
    thumbHeight: Dp = 18.dp,
    /**
     * A slider that is still shown but cannot be moved.
     *
     * Grey rather than hidden: a setting that vanishes when another one is
     * switched on reads as a bug, where a greyed one reads as "not while
     * that". Both the fill and the thumb drop to the border colour, which is
     * the palette's own "inert" -- the same ink the empty half of the track
     * is already drawn in.
     */
    enabled: Boolean = true,
) {
    val p = VoidTheme.palette
    val interaction = remember { MutableInteractionSource() }
    val trackShape = rememberShape(trackHeight / 2)
    val thumbShape = rememberShape(thumbWidth / 2)
    val ink = if (enabled) p.accent else p.border

    Slider(
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        valueRange = valueRange,
        modifier = modifier,
        enabled = enabled,
        interactionSource = interaction,
        thumb = {
            Spacer(
                Modifier
                    .size(thumbWidth, thumbHeight)
                    .background(ink, thumbShape)
            )
        },
        track = { state ->
            val span = state.valueRange.endInclusive - state.valueRange.start
            val fraction =
                if (span <= 0f) 0f
                else ((state.value - state.valueRange.start) / span).coerceIn(0f, 1f)
            Box(Modifier.fillMaxWidth().height(trackHeight)) {
                Box(
                    Modifier.fillMaxSize()
                        .background(if (enabled) p.border else p.bg3, trackShape)
                )
                Box(
                    Modifier
                        .fillMaxWidth(fraction)
                        .fillMaxHeight()
                        .background(ink, trackShape)
                )
            }
        },
    )
}

/**
 * A switch whose track and thumb follow the corner-radius slider.
 *
 * Material3's `Switch` has no shape parameter -- its track is a stadium and its
 * thumb a circle, full stop -- so this is drawn rather than themed. It keeps
 * the toggle semantics so it still reads as a switch to accessibility services.
 */
@Composable
fun VoidSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = VoidTheme.palette
    val thumbSize = SWITCH_HEIGHT - SWITCH_PAD * 2
    val offset by animateDpAsState(
        targetValue = if (checked) SWITCH_WIDTH - thumbSize - SWITCH_PAD else SWITCH_PAD,
        label = "switch",
    )
    Box(
        modifier
            .size(SWITCH_WIDTH, SWITCH_HEIGHT)
            .clip(rememberShape(SWITCH_HEIGHT / 2))
            .background(if (checked) p.accent else p.border)
            .toggleable(
                value = checked,
                onValueChange = onCheckedChange,
                role = Role.Switch,
            ),
    ) {
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .padding(start = offset)
                .size(thumbSize)
                .background(if (checked) p.bg else p.fg2, rememberShape(thumbSize / 2))
        )
    }
}

private val SWITCH_WIDTH = 44.dp
private val SWITCH_HEIGHT = 24.dp
private val SWITCH_PAD = 3.dp
