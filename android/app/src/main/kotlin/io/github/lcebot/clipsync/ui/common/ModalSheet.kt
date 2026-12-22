// ModalBottomSheet, SheetState and rememberBottomSheetState are experimental Material 3 APIs.
@file:OptIn(ExperimentalMaterial3Api::class)

package io.github.lcebot.clipsync.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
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
 * content drawn directly. It ends at the content's bounds, so nothing may be drawn outside them.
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
            modifier = Modifier.fillMaxWidth().graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen),
            content = content,
        )
    }
}
