@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.common

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier

/**
 * Content that fades and folds in place as it comes and goes, so the surface around it reads as one
 * thing changing, and what follows it moves once, by the whole of it.
 *
 * The fold runs on the default spatial spring. The fade that comes with it runs on the slow effects
 * spring, close in pace to the fold, so the content does not appear in full before it has room. A
 * leaving part fades on the fast one, so it is gone before the space closes over it or the part
 * replacing it is seen, and never shows half clipped by its own fold.
 */
@Composable
internal fun Reveal(visible: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(visible = visible, modifier = modifier, enter = revealIn(motion), exit = revealOut(motion)) {
        content()
    }
}

/** A [Reveal] driven by [visibleState], for content that starts shown or is removed once it has left. */
@Composable
internal fun Reveal(
    visibleState: MutableTransitionState<Boolean>,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(visibleState = visibleState, modifier = modifier, enter = revealIn(motion), exit = revealOut(motion)) {
        content()
    }
}

/**
 * A [Reveal] shown while [value] is not null, with [content] for that value. Leaving, it keeps the
 * last value it had, so it does not change on its way out.
 */
@Composable
internal fun <T : Any> Reveal(value: T?, modifier: Modifier = Modifier, content: @Composable (T) -> Unit) {
    val shown = lastNonNull(value)
    Reveal(visible = value != null, modifier = modifier) {
        if (shown != null) content(shown)
    }
}

/** [value], or while it is null the last value it had: what something on its way out keeps showing. */
@Composable
internal fun <T : Any> lastNonNull(value: T?): T? {
    val held = remember { Held<T>() }
    if (value != null) held.value = value
    return held.value
}

/** A plain holder, written during composition: the value it keeps is read in the same pass. */
private class Held<T : Any> {
    var value: T? = null
}

private fun revealIn(motion: MotionScheme): EnterTransition =
    fadeIn(motion.slowEffectsSpec()) + expandVertically(motion.defaultSpatialSpec())

private fun revealOut(motion: MotionScheme): ExitTransition =
    fadeOut(motion.fastEffectsSpec()) + shrinkVertically(motion.defaultSpatialSpec())
