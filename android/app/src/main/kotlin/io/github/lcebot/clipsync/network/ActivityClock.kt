package io.github.lcebot.clipsync.network

import android.os.SystemClock

/**
 * When something last moved between this device and its peers. One for the device, shared by all its
 * connections, because what it decides is whether the device may sleep.
 *
 * Bytes count in either direction, and so does a step that others follow with one of their own, such as
 * a file being offered or filed: hashing a large file can take long enough that nothing has moved for a
 * while by then.
 */
internal class ActivityClock {
    @Volatile
    private var at = 0L

    fun touch() {
        at = SystemClock.elapsedRealtime()
    }

    /** How long nothing has moved. */
    fun quietFor(): Long = SystemClock.elapsedRealtime() - at
}
