@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.common

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MotionScheme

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
