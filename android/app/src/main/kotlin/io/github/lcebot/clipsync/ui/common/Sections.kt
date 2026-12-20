package io.github.lcebot.clipsync.ui.common

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/**
 * The rows of a [Section] in their order, each drawn by its content in the shape of its place among
 * the rows shown.
 */
internal class SectionRows {
    internal class RowSpec(val visible: Boolean, val conditional: Boolean, val content: @Composable (Shape) -> Unit)

    internal val specs = mutableListOf<RowSpec>()

    /** A row that is always shown. */
    fun row(content: @Composable (shape: Shape) -> Unit) {
        specs += RowSpec(visible = true, conditional = false, content)
    }

    /**
     * A row shown while [visible], which comes and goes with the gap above it, so it follows another
     * row of the section.
     */
    fun conditionalRow(visible: Boolean, content: @Composable (shape: Shape) -> Unit) {
        require(specs.isNotEmpty()) { "A conditional row brings the gap above it, so it never comes first" }
        specs += RowSpec(visible, conditional = true, content)
    }
}

/**
 * A group of rows under its [title], with an optional [intro] between them, and the [rows] a
 * segmented list apart. Each row takes the corners of its place among the rows shown, which follow
 * it as rows come and go. A [first] section has nothing above it to keep apart from.
 *
 * A conditional row and the gap above it open and close together on the section's own springs, so
 * the gap never stays behind, doubled around nothing, until the row has left. It keeps the shape it
 * has while shown as it comes and goes, rather than rounding as the last row while it leaves.
 */
@Composable
internal fun Section(
    title: String?,
    modifier: Modifier = Modifier,
    intro: String? = null,
    first: Boolean = false,
    rows: SectionRows.() -> Unit,
) {
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
    val built = SectionRows().apply(rows).specs
    val shown = built.count { it.visible }
    Column(modifier) {
        if (title != null) SectionHeader(title, top = if (first) 0.dp else SECTION_TOP)
        else if (!first) Spacer(Modifier.height(SECTION_TOP))
        if (intro != null) {
            SectionNote(intro, Modifier.padding(start = LIST_TEXT_INSET, end = LIST_TEXT_INSET, bottom = SECTION_GAP))
        }
        var place = 0
        built.forEachIndexed { index, row ->
            // A hidden row is counted among the rows shown, so it has the shape it will have, or had.
            val shape = segmentShape(place, if (row.visible) shown else shown + 1)
            if (row.conditional) {
                AnimatedVisibility(
                    visible = row.visible,
                    enter = fadeIn(effects) + expandVertically(spatial),
                    exit = fadeOut(effects) + shrinkVertically(spatial),
                ) {
                    Column {
                        Spacer(Modifier.height(ListItemDefaults.SegmentedGap))
                        row.content(shape)
                    }
                }
            } else {
                if (index > 0) Spacer(Modifier.height(ListItemDefaults.SegmentedGap))
                row.content(shape)
            }
            if (row.visible) place++
        }
    }
}

/** A setting that is on or off; the whole row toggles it, the way the system's own settings do. */
@Composable
internal fun SwitchRow(
    title: String,
    checked: Boolean,
    shape: Shape,
    onChange: (Boolean) -> Unit,
    supporting: String? = null,
) {
    val haptics = rememberHaptics()
    // The click overload rather than the checked one: that one would colour a row that is on as
    // selected, and read it as a checkbox.
    SegmentedListItem(
        onClick = {
            haptics.toggle(!checked)
            onChange(!checked)
        },
        shapes = ListItemDefaults.shapes(shape = shape),
        colors = segmentColors(),
        contentPadding = if (supporting != null) ROW_PADDING else LINE_PADDING,
        // Deliberately centred, against the list's rule that top-aligns the switch of a row three
        // lines tall: there it floats at the top of the row, away from the text it belongs to.
        verticalAlignment = Alignment.CenterVertically,
        trailingContent = { Switch(checked = checked, onCheckedChange = null) },
        supportingContent = supporting?.let { { Text(it) } },
        modifier = Modifier.semantics {
            role = Role.Switch
            toggleableState = ToggleableState(checked)
        },
    ) {
        Text(title)
    }
}

/**
 * A row holding controls of its own, such as text fields or a slider, rather than a headline. It
 * takes no clicks; its content handles its own input.
 */
@Composable
internal fun ContentRow(
    shape: Shape,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = ROW_PADDING,
    content: @Composable () -> Unit,
) {
    SegmentedListItem(
        shapes = ListItemDefaults.shapes(shape = shape),
        colors = segmentColors(),
        contentPadding = contentPadding,
        modifier = modifier,
        content = content,
    )
}

/** The space between two controls inside one row, the same as between a row's text and its controls. */
internal val CONTROL_GAP = 12.dp
