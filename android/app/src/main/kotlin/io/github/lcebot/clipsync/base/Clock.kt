package io.github.lcebot.clipsync.base

import android.os.SystemClock

/**
 * What time it is, each kind under the name of what it is for. The only place that asks the system, so
 * that nothing measures an interval by a clock that the user, or the network, can set.
 */
object Clock {
    /**
     * The time of day, in ms since 1970: for a moment that goes into a file or onto the wire, or is
     * compared with one that came from there. It can jump either way at any time.
     */
    fun timeOfDay(): Long = System.currentTimeMillis()

    /** The ms since the device was started, asleep or not: for how long ago something was, and for deadlines. */
    fun sinceBoot(): Long = SystemClock.elapsedRealtime()

    /** Like [sinceBoot], but it stands still while the device is asleep, as threads do. */
    fun awake(): Long = SystemClock.uptimeMillis()
}
