@file:OptIn(ExperimentalLayoutApi::class)

package io.github.lcebot.clipsync.ui.common

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How long what follows the keyboard waits for it to start going down before it goes on anyway. */
private const val LEAVING_TIMEOUT_MS = 300L

/** How long the focus waits for the keyboard to be down before it lets go anyway. */
private const val DOWN_TIMEOUT_MS = 1000L

/**
 * How long a keyboard has to stay down before a field lets its focus go for it, longer than one asked
 * back as it lands, or taking the place of another, needs to start coming up.
 */
private const val SETTLED_MS = 150L

/**
 * Puts the soft keyboard away without cutting its slide short. A Compose text field letting its
 * focus go asks the keyboard to restart its input, which cuts the keyboard off as it slides down, so
 * the keyboard is hidden while the field keeps its focus, and the focus goes only once the keyboard
 * is down. Every page puts its keyboard away through this, so none lets the focus go first.
 *
 * A keyboard the user puts away, with the back gesture or the keyboard's own button, takes the focus
 * with it the same way once it is down, so no cursor is left blinking in a field nobody is typing in.
 */
@Stable
internal class KeyboardAway(
    private val keyboard: SoftwareKeyboardController?,
    private val focus: FocusManager,
    private val ime: WindowInsets,
    private val imeTarget: WindowInsets,
    private val window: WindowInfo,
    private val density: Density,
    private val scope: CoroutineScope,
) {
    private var going: Job? = null

    /** The focus about to go with a keyboard that has just come down. */
    private var settling: Job? = null

    /**
     * Hides the keyboard and lets the focus go once it is down. [then] runs as soon as the keyboard
     * is on its way, or at once with no keyboard up: a window opened then, such as a sheet or a
     * dialog, would take the focus from the page, and the keyboard would leave without the page
     * following it, while opened as the keyboard starts down, both move at once. A later call takes
     * the place of one still waiting, whose [then] is dropped.
     */
    fun putAway(then: () -> Unit = {}) {
        cancel()
        if (ime.getBottom(density) == 0) {
            then()
            focus.clearFocus()
            return
        }
        keyboard?.hide()
        going = scope.launch {
            val _ = withTimeoutOrNull(LEAVING_TIMEOUT_MS) {
                snapshotFlow { imeTarget.getBottom(density) }.first { it == 0 }
            }
            then()
            val _ = withTimeoutOrNull(DOWN_TIMEOUT_MS) {
                snapshotFlow { ime.getBottom(density) }.first { it == 0 }
            }
            focus.clearFocus()
            going = null
        }
    }

    /** Leaves the focus where it is, for a field that takes the keyboard back before it was down. */
    fun cancel() {
        going?.cancel()
        going = null
        settling?.cancel()
        settling = null
    }

    /**
     * Lets the focus go each time the keyboard has come down and stays there, however it was put
     * away. A keyboard also leaves with a window that another app or a window over it takes the place
     * of; the field keeps its focus then, so typing goes on where it was once the window is back.
     */
    suspend fun releaseFocusWhenDown() {
        snapshotFlow { ime.getBottom(density) == 0 }.drop(1).collect { down ->
            settling?.cancel()
            settling = if (down) {
                scope.launch {
                    delay(SETTLED_MS)
                    if (window.isWindowFocused) focus.clearFocus()
                }
            } else {
                null
            }
        }
    }
}

@Composable
internal fun rememberKeyboardAway(): KeyboardAway {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val ime = WindowInsets.ime
    val imeTarget = WindowInsets.imeAnimationTarget
    val window = LocalWindowInfo.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val away = remember(keyboard, focus, ime, imeTarget, window, density, scope) {
        KeyboardAway(keyboard, focus, ime, imeTarget, window, density, scope)
    }
    LaunchedEffect(away) { away.releaseFocusWhenDown() }
    return away
}
