package io.github.lcebot.clipsync.ui.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned

/**
 * The field that holds the focus on a page, as laid out, so the page can keep it in sight while its
 * viewport shrinks under it. A focused field scrolls itself above the keyboard as the keyboard
 * rises, but nothing moves it out from under the Apply bar, which opens on the first keystroke.
 */
internal class FocusedField {
    var coordinates: LayoutCoordinates? = null

    /** The viewport's height at its last layout, to tell a shrinking viewport from a growing one. */
    var viewportHeight = -1
}

internal val LocalFocusedField = staticCompositionLocalOf<FocusedField?> { null }

private class Tracked {
    var coordinates: LayoutCoordinates? = null
    var focused = false
}

/** Reports this field to the page's [FocusedField] while it, or anything in it, has the focus. */
@Composable
internal fun Modifier.reportsFocus(): Modifier {
    val page = LocalFocusedField.current ?: return this
    val self = remember { Tracked() }
    return this
        .onFocusChanged { state ->
            self.focused = state.hasFocus
            if (state.hasFocus) page.coordinates = self.coordinates
            else if (page.coordinates === self.coordinates) page.coordinates = null
        }
        .onGloballyPositioned { c ->
            self.coordinates = c
            if (self.focused) page.coordinates = c
        }
}

/**
 * On a scroll's viewport, before the scroll modifier: as the viewport shrinks under the focused
 * field, the page scrolls by as much as the field would go out of sight, in the same frame, so the
 * field rides up with whatever is coming up from below rather than sliding under it.
 */
internal fun Modifier.keepsFocusInView(field: FocusedField, scroll: ScrollState): Modifier =
    onGloballyPositioned { viewport ->
        val height = viewport.size.height
        val shrank = height < field.viewportHeight
        field.viewportHeight = height
        val focused = field.coordinates?.takeIf { it.isAttached } ?: return@onGloballyPositioned
        if (!shrank) return@onGloballyPositioned
        val overflow = viewport.localBoundingBoxOf(focused, clipBounds = false).bottom - height
        if (overflow > 0f) {
            val _ = scroll.dispatchRawDelta(overflow)
        }
    }
