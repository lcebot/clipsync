package io.github.lcebot.clipsync.ui.common

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * Spaces for grouped lists, on the 4dp grid, kept on purpose instead of the M3 list insets. Pages
 * keep 16dp from the window's sides. Text outside the rows, headers and notes, runs almost as wide
 * as the rows, just 4dp in from their edges, so it does not sit flush with an edge that rounds away
 * at its corners; indented to the rows' own text it would read as a narrow column.
 * A section starts 24dp below the one before, and its header and note keep 12dp from what follows,
 * the same as a note from its controls and controls from each other.
 */
internal val PAGE_SIDE = 16.dp
internal val LIST_TEXT_INSET = 4.dp
internal val SECTION_TOP = 24.dp
internal val SECTION_GAP = 12.dp

/**
 * The space between the bars and a page's first content. The space between sections separates one
 * from the next, so the first section, with nothing above it, goes without it.
 */
internal val PAGE_TOP = 16.dp

/** The space under a page's last content, clear of the gesture bar. */
internal val PAGE_BOTTOM = 24.dp

/** The widest a row gets, so its label and the control at its end still read as one line. */
private val READABLE_WIDTH = 640.dp

/** The full width up to [READABLE_WIDTH], and centred at that width in anything wider. */
internal fun Modifier.readableWidth(): Modifier =
    fillMaxWidth().wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = READABLE_WIDTH).fillMaxWidth()

/**
 * Rows of settings-like content keep their text 16dp from every edge. A row of one line is 56dp
 * tall at least, which centres its text 16dp from the top and bottom with 12dp of padding; the list
 * tokens' 10dp would bring the text of taller rows, and of rows holding controls, closer to the
 * edges than that, and closer than the 12dp between a row's own text and controls.
 */
internal val ROW_PADDING = PaddingValues(horizontal = 16.dp, vertical = 16.dp)
internal val LINE_PADDING = PaddingValues(horizontal = 16.dp, vertical = 12.dp)

/**
 * The corners of a segmented list, as the expressive list tokens give them: the group's outer
 * corners large, 16dp, and those between its rows extra small, 4dp.
 */
internal val OUTER_CORNER = 16.dp
internal val INNER_CORNER = 4.dp

/**
 * The shape of row [index] of [count]. The corners follow a row that becomes the first or last of
 * its group, as when a neighbour is deleted or a device moves to another group, on the fast spatial
 * motion the list item morphs its own shape on, where the list item's own segmented shapes would
 * switch at once.
 *
 * It is one shape for as long as its row is composed, whose corners are read as its outline is
 * made. The list item starts its shape morph over whenever it is given a different shape, so a new
 * shape on every frame of a corner's motion would restart that morph on every frame, and the rows
 * would stutter as they move.
 */
@Composable
internal fun segmentShape(index: Int, count: Int): Shape {
    val spec = MaterialTheme.motionScheme.fastSpatialSpec<Dp>()
    val top = segmentCorner(index == 0, spec, "segment-top")
    val bottom = segmentCorner(index == count - 1, spec, "segment-bottom")
    return remember(top, bottom) { RoundedCornerShape(top, top, bottom, bottom) }
}

/** A corner as large as [size] has it when the outline is made, so the shape follows it without being made again. */
private class StateCorner(private val size: State<Dp>) : CornerSize {
    override fun toPx(shapeSize: Size, density: Density): Float = with(density) { size.value.toPx() }
}

/** One corner of [segmentShape]: large while [outer], small otherwise. */
@Composable
private fun segmentCorner(outer: Boolean, spec: AnimationSpec<Dp>, label: String): CornerSize {
    val size = animateDpAsState(if (outer) OUTER_CORNER else INNER_CORNER, spec, label = label)
    return remember(size) { StateCorner(size) }
}

/** The colours of a segment of a grouped list: its container a step up from the page. */
@Composable
internal fun segmentColors() = MaterialTheme.colorScheme.surfaceContainer.let {
    ListItemDefaults.segmentedColors(containerColor = it, disabledContainerColor = it)
}

/**
 * A section's header, in the primary colour above its rows. [top] and [bottom] are its space from
 * what comes before and after, for a list that adds a gap of its own between its items.
 */
@Composable
internal fun SectionHeader(text: String, modifier: Modifier = Modifier, top: Dp = SECTION_TOP, bottom: Dp = SECTION_GAP) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .padding(start = LIST_TEXT_INSET, end = LIST_TEXT_INSET, top = top, bottom = bottom)
            .semantics { heading() },
    )
}

/**
 * An intro or a note beside the rows of a section or inside one, in the muted body type a list
 * item's supporting text takes. Placed beside rows, it takes [LIST_TEXT_INSET] from its caller.
 */
@Composable
internal fun SectionNote(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}
