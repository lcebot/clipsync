package io.github.lcebot.clipsync.sync

import io.github.lcebot.clipsync.base.Clip

/**
 * A clip waiting to go out.
 *
 * @param since when it **first** went into the slot, by the clock that runs from boot, for
 *              [ClipboardBridge.worthWaking].
 *              First, not last, and that distinction is what makes the wake window a bound at all. A
 *              file is released from the slot as soon as every link has been *offered* it, and put
 *              back by [ClipboardBridge.requeue] when the transfer that followed died with the file
 *              unanswered, so a file too large for the link it is crossing cycles through the slot
 *              indefinitely. Stamping each re-entry with the current time would restart the window on
 *              every cycle, letting a clip that can never be delivered keep the radio awake.
 */
internal class Pending(val clip: Clip, val since: Long)
