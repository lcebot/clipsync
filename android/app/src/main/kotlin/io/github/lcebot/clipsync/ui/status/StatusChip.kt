@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.status

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import io.github.lcebot.clipsync.ui.common.rememberHaptics

/**
 * The connection at a glance, in the top bar: a dot in the colour of the link and a word or two,
 * with the number of devices connected directly. Tapping it opens the devices behind it, which is
 * worth doing in every state, "nothing connected and here is why" most of all.
 *
 * The dot changes colour and the label crossfades as the chip springs to the new label's width; at
 * the bar's end, it grows and shrinks at its start. The chip's arrangement keeps 8dp after the label
 * for a trailing icon it has none of, so the padding at its end is 4dp less than at its start, which
 * leaves 12dp of outline on either side of what it shows.
 */
@Composable
internal fun StatusChip(status: StatusUi, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    val colors = MaterialTheme.colorScheme
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Color>()
    val chip = status.chip
    val text = if (chip.count != null) stringResource(chip.label, chip.count) else stringResource(chip.label)
    val dot by animateColorAsState(
        when (status.link) {
            StatusUi.Link.CONNECTED -> colors.primary
            StatusUi.Link.CONNECTING -> colors.tertiary
            StatusUi.Link.IDLE -> colors.outline
        },
        effects,
        label = "status-dot",
    )
    // A stopped service recedes, so the chip reads as a fact about the app rather than an alert.
    val labelColor by animateColorAsState(if (chip.dimmed) colors.onSurfaceVariant else colors.onSurface, effects, label = "status-label-color")
    AssistChip(
        onClick = {
            haptics.tap()
            onClick()
        },
        label = { StatusLabel(text) },
        leadingIcon = { Box(Modifier.size(8.dp).clip(CircleShape).background(dot)) },
        colors = AssistChipDefaults.assistChipColors(labelColor = labelColor),
        contentPadding = PaddingValues(start = 12.dp, end = 4.dp),
        // The bar keeps 4dp at its end, and an action icon sits a further 12dp in, inside its 48dp
        // button: 12dp more puts the chip's outline on the same 16dp line as the icons and the page.
        modifier = modifier.padding(end = 12.dp),
    )
}

/**
 * The chip's label on one line, in a box as wide as the label it is turning to, springing there from
 * the width it had. The chip sizes itself from its content's intrinsic width, and a box that is
 * resizing reports the width it has reached, so a label sized by its own content would wrap inside
 * a chip that has not caught up. Here the box gives the width outright and lets the label run past
 * it unbounded, cut at its edge while it grows or shrinks.
 *
 * Figures are tabular, so a count that changes keeps the words around it still.
 */
@Composable
private fun StatusLabel(text: String) {
    val style = LocalTextStyle.current.withTabularFigures()
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val target = remember(text, style, measurer, density) {
        with(density) { measurer.measure(text, style, softWrap = false, maxLines = 1).size.width.toDp() }
    }
    val width by animateDpAsState(target, MaterialTheme.motionScheme.fastSpatialSpec(), label = "status-width")
    val fade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    AnimatedContent(
        targetState = text,
        transitionSpec = { fadeIn(fade) togetherWith fadeOut(fade) using null },
        contentAlignment = Alignment.CenterStart,
        label = "status-label",
        modifier = Modifier
            .width(width)
            .clipToBounds()
            .wrapContentWidth(Alignment.Start, unbounded = true),
    ) { shown ->
        Text(shown, style = style, maxLines = 1, softWrap = false)
    }
}

/** Figures of one width, keeping the theme's typeface, where a monospace family would set them apart. */
private fun TextStyle.withTabularFigures(): TextStyle = copy(fontFeatureSettings = "tnum")
