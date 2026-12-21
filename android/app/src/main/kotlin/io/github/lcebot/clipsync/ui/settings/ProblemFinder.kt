package io.github.lcebot.clipsync.ui.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** How long a problem that a save has just found is waited for to show on its field. */
private const val APPEAR_TIMEOUT_MS = 300L

/** How long a field is kept in view while the keyboard it asked for comes up. */
private const val KEYBOARD_TIMEOUT_MS = 1000L

/**
 * Leads to the first problem on the settings page, for an action that a problem refuses: whatever
 * says why may be far outside the part of the page in view. What shows a problem marks itself with
 * [problemSpot], and the first is the one highest on the page, so the page's order is stated nowhere
 * but in its layout.
 */
@Stable
internal class ProblemFinder(private val scroll: ScrollState) {
    private val spots = mutableStateListOf<ProblemSpot>()

    fun add(spot: ProblemSpot) {
        spots += spot
    }

    fun remove(spot: ProblemSpot) {
        spots -= spot
    }

    /**
     * Focuses the first problem's field and scrolls to it with its error, and keeps both in view as
     * the keyboard comes up: on its own the page follows only the field, and leaves an error under it
     * behind the keyboard.
     */
    suspend fun showFirst() {
        val first = withTimeoutOrNull(APPEAR_TIMEOUT_MS) {
            snapshotFlow { spots.minByOrNull { it.top } }.first { it != null }
        } ?: return
        val _ = first.focus.requestFocus()
        val _ = withTimeoutOrNull(KEYBOARD_TIMEOUT_MS) {
            snapshotFlow { scroll.viewportSize }.collect { first.view.bringIntoView() }
        }
    }
}

/** One place on the page that shows a problem, and the way to it. */
internal class ProblemSpot {
    val focus = FocusRequester()
    val view = BringIntoViewRequester()
    var coordinates: LayoutCoordinates? = null

    val top: Float get() = coordinates?.takeIf { it.isAttached }?.positionInRoot()?.y ?: Float.MAX_VALUE
}

/**
 * Marks a field together with its error as a place [finder] leads to while [present]. Around a field,
 * the focus goes to the field; around text alone, there is only the scroll.
 */
@Composable
internal fun Modifier.problemSpot(finder: ProblemFinder, present: Boolean): Modifier {
    val spot = remember { ProblemSpot() }
    if (present) {
        DisposableEffect(finder, spot) {
            finder.add(spot)
            onDispose { finder.remove(spot) }
        }
    }
    return this
        .onGloballyPositioned { spot.coordinates = it }
        .bringIntoViewRequester(spot.view)
        .focusRequester(spot.focus)
}
