@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.common

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color

/**
 * How small content is as it grows in or shrinks away while swapping with other content: Material's
 * fade through value, enough to read as depth without looking like a zoom.
 */
internal const val SWAP_SCALE = 0.92f

/**
 * One piece of content giving way to another in place, as Material's fade through on the expressive
 * springs. [scale] is the default tier, for a part of the screen; what fills the window passes the slow
 * one. Opacity that goes with a size change moves on the slow effects spring, the closest in pace to
 * either: on the default effects spring a fade is over well before the scale, and the swap reads as a
 * cut followed by a jump in size. The old content leaves on the fast effects spring, so the two are
 * never both seen half drawn over each other.
 */
internal fun fadeThrough(
    motion: MotionScheme,
    scale: FiniteAnimationSpec<Float> = motion.defaultSpatialSpec(),
): ContentTransform =
    fadeIn(motion.slowEffectsSpec()) + scaleIn(scale, initialScale = SWAP_SCALE) togetherWith
        fadeOut(motion.fastEffectsSpec()) + scaleOut(scale, targetScale = SWAP_SCALE)

/**
 * [colors] for a button that looks [enabled] or not, fading between the two. Material's buttons take their
 * disabled colours in one frame, and give them back in another. [colors] are the ones to end at: colours
 * already animated would trail behind.
 */
@Composable
internal fun fading(colors: ButtonColors, enabled: Boolean): ButtonColors {
    val container = fading(if (enabled) colors.containerColor else colors.disabledContainerColor)
    val content = fading(if (enabled) colors.contentColor else colors.disabledContentColor)
    return ButtonColors(container, content, disabledContainerColor = container, disabledContentColor = content)
}

/** The same for an icon button. */
@Composable
internal fun fading(colors: IconButtonColors, enabled: Boolean): IconButtonColors {
    val container = fading(if (enabled) colors.containerColor else colors.disabledContainerColor)
    val content = fading(if (enabled) colors.contentColor else colors.disabledContentColor)
    return IconButtonColors(container, content, disabledContainerColor = container, disabledContentColor = content)
}

@Composable
private fun fading(color: Color): Color {
    val shown by animateColorAsState(color, MaterialTheme.motionScheme.fastEffectsSpec(), label = "button-color")
    return shown
}
