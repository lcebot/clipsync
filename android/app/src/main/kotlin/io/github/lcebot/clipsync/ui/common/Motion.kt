@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.common

import androidx.compose.animation.ContentTransform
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
 * springs. Opacity that goes with a size change moves on the slow effects spring, whose pace is
 * close to the default spatial spring's: on the default effects spring a fade is over well before
 * the scale, and the swap reads as a cut followed by a jump in size. The old content leaves on the
 * fast effects spring, so the two are never both seen half drawn over each other.
 */
internal fun fadeThrough(motion: MotionScheme): ContentTransform =
    fadeIn(motion.slowEffectsSpec()) + scaleIn(motion.defaultSpatialSpec(), initialScale = SWAP_SCALE) togetherWith
        fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.defaultSpatialSpec(), targetScale = SWAP_SCALE)
