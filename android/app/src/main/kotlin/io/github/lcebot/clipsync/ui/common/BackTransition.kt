package io.github.lcebot.clipsync.ui.common

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.rememberTransition
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * The transition between the pages of a screen, which the back gesture previews. It plays by itself
 * whenever [current] changes. While [back] is not null, a back gesture seeks it toward that page as
 * the finger moves, so the preview is the transition the pages make anyway.
 *
 * [current] stays with the caller and changes only in [onBack], once the gesture is completed, or by
 * a tap. So whatever else follows the current page, such as a bar or the keyboard, takes no part in
 * a preview that may still be cancelled. A back without a gesture, as from a button, calls [onBack]
 * at once.
 *
 * It belongs right beside the content it moves, in the same composition. The transition takes its
 * length from the animations of that content, and content composed later, as inside a Scaffold, would
 * leave it with no length to play as it starts.
 */
@Composable
internal fun <S : Any> rememberBackTransition(current: S, back: S?, label: String, onBack: () -> Unit): Transition<S> {
    val state = remember { SeekableTransitionState(current) }
    val transition = rememberTransition(state, label)
    val scope = rememberCoroutineScope()
    val preview = remember(scope) { BackPreview(state, scope) }
    // Critically damped, since a fraction must not run past the page it returns to.
    val rewind = MaterialTheme.motionScheme.slowEffectsSpec<Float>()
    val latest by rememberUpdatedState(current)

    PredictiveBackHandler(enabled = back != null) { gesture ->
        try {
            gesture.collect { event -> if (back != null) preview.seek(back, event.progress) }
        } catch (e: CancellationException) {
            preview.cancel(latest, rewind)
            throw e
        }
        onBack()
    }
    // After a completed gesture this plays the rest of the transition from where the finger left it.
    LaunchedEffect(current) { preview.finish(current) }
    return transition
}

/**
 * Moves [state] as a back gesture asks. Each move takes the place of the one before, which would
 * otherwise go on seeking against it.
 */
private class BackPreview<S : Any>(private val state: SeekableTransitionState<S>, private val scope: CoroutineScope) {
    private var moving: Job? = null

    fun seek(page: S, fraction: Float) = move { state.seekTo(fraction, page) }

    /** Rewinds to [page] on [spec] from wherever the gesture had got to. */
    fun cancel(page: S, spec: FiniteAnimationSpec<Float>) = move {
        if (state.targetState == page) {
            // The gesture ended before it moved anything, perhaps during a transition to this page.
            state.animateTo(page)
        } else {
            coroutineScope {
                animate(state.fraction, 0f, animationSpec = spec) { fraction, _ ->
                    launch { state.seekTo(fraction.coerceIn(0f, 1f)) }
                }
            }
            state.snapTo(page)
        }
    }

    /** Plays the transition to [page] to its end. It does nothing when the transition rests there. */
    suspend fun finish(page: S) {
        moving?.cancel()
        state.animateTo(page)
    }

    private fun move(block: suspend CoroutineScope.() -> Unit) {
        moving?.cancel()
        moving = scope.launch(block = block)
    }
}
