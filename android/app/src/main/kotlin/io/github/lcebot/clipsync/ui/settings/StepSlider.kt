@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Label
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.lcebot.clipsync.ui.common.CONTROL_GAP
import io.github.lcebot.clipsync.ui.common.Haptics
import io.github.lcebot.clipsync.ui.common.ROW_PADDING
import io.github.lcebot.clipsync.ui.common.SliderGrabHaptics
import io.github.lcebot.clipsync.ui.common.segmentColors
import io.github.lcebot.clipsync.ui.theme.withTabularFigures
import kotlin.math.roundToInt

/**
 * A slider over an index into a table of unevenly spaced steps, as a row: the setting's name, with
 * its value at rest on the name's line as a list item's trailing supporting text, and under them the
 * slider across the row's full width. While held, the value also shows above the handle, in a pill
 * of the inverse surface colours, since Compose's slider draws no value indicator of its own and the
 * finger on the handle covers the row. A screen reader hears the real value ("4000 ms"), never the
 * index. Feedback on grab, on each step while dragging, and on release.
 */
@Composable
internal fun StepSlider(
    shape: Shape,
    label: String,
    values: List<String>,
    index: Int,
    onIndex: (Int) -> Unit,
    haptics: Haptics,
) {
    val positions = values.size
    val valueText = values[index.coerceIn(values.indices)]
    val interactions = remember { MutableInteractionSource() }
    SliderGrabHaptics(interactions, haptics)
    // The state runs over 0 to 1, with one detent per position between the ends; the index is the
    // position scaled back to the table.
    val last = (positions - 1).toFloat()
    val state = remember(positions) { SliderState(value = index / last, steps = positions - 2) }
    // A reload from the file or a revert moves the thumb; a drag already has it there. It jumps there
    // deliberately, as it does from detent to detent under the finger: a glide would be a motion this
    // slider has nowhere else.
    LaunchedEffect(index) {
        if ((state.value * last).roundToInt() != index) state.value = index / last
    }
    val current by rememberUpdatedState(index)
    SegmentedListItem(
        shapes = ListItemDefaults.shapes(shape = shape),
        colors = segmentColors(),
        contentPadding = ROW_PADDING,
        supportingContent = {
            Slider(
                state = state,
                onValueChange = { v ->
                    state.value = v
                    // Once per step rather than per drag event, so the feedback matches the steps.
                    val i = (v * last).roundToInt()
                    if (i != current) {
                        haptics.step()
                        onIndex(i)
                    }
                },
                interactionSource = interactions,
                thumb = {
                    Label(
                        label = {
                            Box(
                                modifier = Modifier
                                    .defaultMinSize(minWidth = VALUE_INDICATOR_MIN_WIDTH, minHeight = VALUE_INDICATOR_MIN_HEIGHT)
                                    .background(MaterialTheme.colorScheme.inverseSurface, CircleShape)
                                    .padding(VALUE_INDICATOR_PADDING),
                                contentAlignment = Alignment.Center,
                            ) {
                                // Every value is laid out and only the current one is drawn, so the
                                // pill is always as wide as the widest value. The label is a popup,
                                // and a popup that changes size as it moves is carried over by the
                                // window with a slide that no other step gets. The slider's state
                                // description already speaks the value, so the pill says nothing.
                                values.forEach { v ->
                                    Text(
                                        v,
                                        style = MaterialTheme.typography.labelLarge.withTabularFigures(),
                                        color = MaterialTheme.colorScheme.inverseOnSurface,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier
                                            .alpha(if (v == valueText) 1f else 0f)
                                            .clearAndSetSemantics {},
                                    )
                                }
                            }
                        },
                        interactionSource = interactions,
                    ) {
                        SliderDefaults.Thumb(interactionSource = interactions)
                    }
                },
                modifier = Modifier
                    .padding(top = CONTROL_GAP)
                    .semantics {
                        contentDescription = label
                        stateDescription = valueText
                    },
            )
        },
    ) {
        // Figures of one width keep the name still as the value changes.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, modifier = Modifier.weight(1f))
            Text(
                valueText,
                style = MaterialTheme.typography.labelSmall.withTabularFigures(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = CONTROL_GAP),
            )
        }
    }
}

/**
 * A slider's value indicator, as Material's own slider label measures it: 10dp beside the value,
 * the value indicator's 12dp above and below it, and no smaller than 28 by 32dp.
 */
private val VALUE_INDICATOR_PADDING = PaddingValues(horizontal = 10.dp, vertical = 12.dp)
private val VALUE_INDICATOR_MIN_WIDTH = 28.dp
private val VALUE_INDICATOR_MIN_HEIGHT = 32.dp
