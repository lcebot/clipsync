package io.github.lcebot.clipsync.ui.common

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback

/**
 * Compose buttons give no haptic feedback of their own; every control goes through this. Each kind
 * of event has its own feel, and an action whose outcome gets feedback does not also buzz on press.
 */
class Haptics(private val feedback: HapticFeedback) {
    /** A plain button press or navigation. */
    fun tap() = feedback.performHapticFeedback(HapticFeedbackType.ContextClick)

    fun toggle(on: Boolean) =
        feedback.performHapticFeedback(if (on) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)

    /** Something finished successfully: a copy, a save, a pairing. */
    fun confirm() = feedback.performHapticFeedback(HapticFeedbackType.Confirm)

    /** Something could not be done. */
    fun reject() = feedback.performHapticFeedback(HapticFeedbackType.Reject)

    /** The lightest feedback, for selections and for a stepped slider landing on a new step. */
    fun step() = feedback.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)

    /** A slider picked up, as a drag that has crossed the point where it takes hold. */
    fun grab() = feedback.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)

    /** A slider let go. */
    fun release() = feedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
}

@Composable
fun rememberHaptics(): Haptics {
    val feedback = LocalHapticFeedback.current
    return remember(feedback) { Haptics(feedback) }
}

/**
 * The grab and the release of a slider, from its interaction source. A tap on the track arrives as
 * a press and a drag as a drag, sometimes both for one gesture, so a flag keeps it to one grab and
 * one release per gesture. The per-step feedback is the caller's, in its value change, where it can
 * tell a move by the finger from one made in code.
 */
@Composable
fun SliderGrabHaptics(interactions: InteractionSource, haptics: Haptics) {
    LaunchedEffect(interactions, haptics) {
        var holding = false
        interactions.interactions.collect { i: Interaction ->
            when (i) {
                is PressInteraction.Press, is DragInteraction.Start -> {
                    if (!holding) haptics.grab()
                    holding = true
                }
                is PressInteraction.Release, is PressInteraction.Cancel,
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    if (holding) haptics.release()
                    holding = false
                }
            }
        }
    }
}
