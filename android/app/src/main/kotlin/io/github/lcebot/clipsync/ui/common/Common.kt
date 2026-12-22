package io.github.lcebot.clipsync.ui.common

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MotionScheme

/**
 * M3's shared X axis, for steps in a sequence such as the welcome pages. [forward] decides which way
 * the pages travel; layout direction is applied by the slide itself. The pages move a fifth of the
 * width and the fade does the rest, so the eye follows the direction without watching a whole page
 * slide past. The slide is on the slow spatial spring, the scheme's tier for a full window. As in
 * [fadeThrough], the new page fades in on the slow effects spring, close in pace to the slide, and the
 * old one leaves on the fast one, so the two are never both seen half drawn.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun sharedAxisX(forward: Boolean, motion: MotionScheme): ContentTransform {
    val sign = if (forward) 1 else -1
    val enter = slideInHorizontally(motion.slowSpatialSpec()) { width -> sign * width / SHARED_AXIS_TRAVEL } +
        fadeIn(motion.slowEffectsSpec())
    val exit = slideOutHorizontally(motion.slowSpatialSpec()) { width -> -sign * width / SHARED_AXIS_TRAVEL } +
        fadeOut(motion.fastEffectsSpec())
    return enter togetherWith exit
}

private const val SHARED_AXIS_TRAVEL = 5

/**
 * Keeps a wrapping text field to one logical value: a line break typed or pasted into it is
 * dropped, so a field that shows several lines still stores a single line.
 */
internal object NoLineBreaks : InputTransformation {
    override fun TextFieldBuffer.transformInput() {
        val text = asCharSequence()
        if (text.any { it == '\n' || it == '\r' }) {
            replace(0, length, text.filterNot { it == '\n' || it == '\r' })
        }
    }
}
