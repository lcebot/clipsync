// ModalBottomSheet, SheetState and rememberBottomSheetState are experimental Material 3 APIs.
@file:OptIn(ExperimentalMaterial3Api::class)

package io.github.lcebot.clipsync.ui.common

import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * How a [ModalSheet] closes. Closed from its content, the sheet slides away as when dismissed rather
 * than vanishing, and [onClosed] follows once it has. Covered by another app, the activity stops and
 * draws no frames, so the slide would only end on return; once stopped, the closing follows at once
 * instead. It follows only once, whichever of the slide, the stop and the dismissal comes first.
 */
@Stable
internal class SheetCloser(
    val state: SheetState,
    private val scope: CoroutineScope,
    private val onClosed: State<() -> Unit>,
) {
    private var closing = false
    private var finished = false

    /** Slides the sheet away. */
    fun close() {
        if (closing || finished) return
        closing = true
        // A drag that catches the sheet as it goes keeps it open, and the next close slides it again.
        val _ = scope.launch { state.hide() }.invokeOnCompletion {
            if (state.isVisible) closing = false else finish()
        }
    }

    /** The sheet was dismissed by a swipe, a tap on the scrim or Back. */
    fun dismissed() = finish()

    /** The activity stopped, which ends a slide at once. */
    fun stopped() {
        if (closing) finish()
    }

    private fun finish() {
        if (finished) return
        finished = true
        onClosed.value()
    }
}

/**
 * The closing of a sheet that opens fully or not at all: a sheet resting half open would cut its
 * content short however little of it there is. [onClosed] follows once it has closed.
 */
@Composable
internal fun rememberSheetCloser(onClosed: () -> Unit): SheetCloser {
    val state = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val scope = rememberCoroutineScope()
    val closed = rememberUpdatedState(onClosed)
    val closer = remember(state, scope) { SheetCloser(state, scope, closed) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { closer.stopped() }
    return closer
}

/**
 * A modal bottom sheet that stops below the status bar, closing through [closer]. Reaching the top
 * of the window, Material's sheet pads its content by as much of the status bar as it still covers,
 * so a tall sheet would change height while it is dragged and shake under the finger. Padded
 * outside, the sheet keeps one height and its content needs no padding at the top.
 *
 * The sheet has a window of its own, whose bars are toned as [ProvideBarTone] tones every window:
 * the status bar by the window's backdrop under the sheet's scrim, which is what shows above the
 * sheet, and the navigation bar by the sheet itself, which runs under it. A window opened over the
 * sheet, as a dialog from its content, sees the same under its bars.
 *
 * The content is drawn into a texture of its own, which the sheet moves and scales as one picture. A
 * back gesture scales the sheet a little further with each move of the finger, and text drawn
 * straight to the screen at each of those scales has every baseline rounded to a whole pixel, so the
 * lines would jump up and down against each other. The system scales a whole activity's picture
 * under the gesture in the same way. At rest the texture lies pixel on pixel and looks the same as
 * content drawn directly. It holds [SHEET_RUN_ON] below the content as well, for a scrolling area
 * that runs on there; whatever is drawn further out is cut off.
 */
@Composable
internal fun ModalSheet(closer: SheetCloser, content: @Composable ColumnScope.() -> Unit) {
    val backdrop = LocalBarBackdrop.current
    val scrim = BottomSheetDefaults.ScrimColor
    val sheet = BottomSheetDefaults.ContainerColor.brightness()
    UnderBars(SHEET_LEVEL, statusBar = { it.through(scrim) }, navigationBar = { sheet })
    // The scrim is drawn in the sheet's own window and laid over the backdrop here, so the layer
    // above, which is there for the windows over the sheet, is left out rather than counted twice.
    val darkStatus by rememberDarkIcons { backdrop.statusBar(below = SHEET_LEVEL).through(scrim) }
    val darkNavigation by rememberDarkIcons { sheet }
    ModalBottomSheet(
        onDismissRequest = closer::dismissed,
        sheetState = closer.state,
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
        // Applied to the sheet's window whenever it changes, as Material sets the bars from these on every recomposition.
        properties = ModalBottomSheetProperties(
            isAppearanceLightStatusBars = darkStatus,
            isAppearanceLightNavigationBars = darkNavigation,
        ),
    ) {
        // Inside every scale the sheet applies, including the one Material puts on its content.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .runOn()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .padding(bottom = SHEET_RUN_ON),
            content = content,
        )
    }
}

/**
 * How far the scrolling area of a sheet runs on below the place it takes. A back gesture shrinks the
 * content by the share the sheet's width loses, 48dp at most, but the sheet's height by 24dp at
 * most, so the content needs up to about 140dp more on phones, and 170dp on ones 320dp wide, to still
 * reach the sheet's end. What is more than needed is only never seen.
 */
internal val SHEET_RUN_ON = 192.dp

/**
 * Lays a sheet's scrolling area out [SHEET_RUN_ON] taller than the place it takes, with the rest below
 * that place. Under a back gesture Material shrinks the content further than the sheet's height, so
 * an area as tall as the sheet would end in plain sight above the sheet's end and cut its rows off
 * there. Running on, it is cut by the sheet's own edge, and the gesture brings in the rows that were
 * below the window. The area ends in [SHEET_RUN_ON] of padding, so scrolled to its end it rests where
 * it would without, and it goes in [BringIntoSight].
 */
internal fun Modifier.runOn(): Modifier = layout { measurable, constraints ->
    val more = SHEET_RUN_ON.roundToPx()
    val placeable = measurable.measure(constraints.offset(vertical = more))
    layout(placeable.width, placeable.height - more) { placeable.place(0, 0) }
}

/**
 * Has the scrolling [area], which runs on as [runOn] has it, bring a row the focus moves to where it
 * shows, rather than only into the part below the sheet's end. A scrolling area inside [area] runs on
 * nowhere and keeps the usual rule, given back to it by [LocalBringIntoViewSpec]; a text field is one.
 */
@Composable
internal fun BringIntoSight(area: @Composable () -> Unit) {
    val usual = LocalBringIntoViewSpec.current
    val more = with(LocalDensity.current) { SHEET_RUN_ON.roundToPx() }
    val inSight = remember(usual, more) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
                usual.calculateScrollDistance(offset, size, containerSize - more)
        }
    }
    CompositionLocalProvider(LocalBringIntoViewSpec provides inSight, content = area)
}

/** The content of a sheet in a column within [padding], which scrolls where it is taller than the sheet. */
@Composable
internal fun SheetColumn(padding: PaddingValues, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val usual = LocalBringIntoViewSpec.current
    BringIntoSight {
        Column(
            modifier
                .fillMaxWidth()
                .runOn()
                .verticalScroll(rememberScrollState())
                .padding(bottom = SHEET_RUN_ON)
                .padding(padding),
        ) {
            CompositionLocalProvider(LocalBringIntoViewSpec provides usual) { content() }
        }
    }
}

/**
 * The page of a sheet that stays open while what it says changes: a title with what concerns the whole
 * sheet beside it, a line under it, and the content those two are about.
 *
 * Every part changes in place. The title and the line cross-fade, and the title takes over the width of
 * a [trailing] that leaves.
 *
 * @param titleHeight the height of the tallest [trailing], kept with or without one, so that the title
 *   does not shift when it comes or goes
 * @param bodyLines the lines reserved for [body], for a sheet whose texts differ in length and would
 *   otherwise make it grow and shrink. A reservation, not a cap: anything longer still wraps.
 */
@Composable
internal fun SheetPage(
    title: String,
    body: String,
    titleHeight: Dp,
    trailing: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    bodyLines: Int = 1,
    content: @Composable ColumnScope.() -> Unit,
) {
    SheetColumn(PaddingValues(start = PAGE_SIDE, end = PAGE_SIDE, bottom = PAGE_BOTTOM), modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = LIST_TEXT_INSET, end = LIST_TEXT_INSET, bottom = SECTION_GAP)
                .heightIn(min = titleHeight),
        ) {
            CrossfadeLabel(
                targetState = title,
                alignment = Alignment.CenterStart,
                label = "sheet-title",
                modifier = Modifier.weight(1f),
            ) { text ->
                Text(text, style = MaterialTheme.typography.titleLarge)
            }
            trailing()
        }
        CrossfadeLabel(
            targetState = body,
            alignment = Alignment.TopStart,
            label = "sheet-body",
            modifier = Modifier.fillMaxWidth().padding(horizontal = LIST_TEXT_INSET),
        ) { text ->
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                minLines = bodyLines,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        content()
    }
}
