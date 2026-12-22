package io.github.lcebot.clipsync.ui.main

import androidx.compose.runtime.Immutable

/**
 * The service switch's state machine: where the switch stands, and what the screen is waiting for
 * after a flip.
 *
 * A flipped switch stands where it was flipped and takes no input until the service really reaches
 * that state, because a second flip while the first is in flight either does nothing or undoes it. A
 * state change made from anywhere else (the watchdog, a boot, another screen) moves the switch just
 * the same, since it follows the service and not the finger. If the service never arrives, [WAIT_TIMEOUT_MS] hands
 * control back rather than leaving the screen stuck.
 *
 * Pure and immutable, with time always passed in, so a transition depends on nothing but its inputs
 * and the whole machine can be read in one place.
 */
@Immutable
data class ActionState(
    val running: Boolean = false,
    val waitingForStart: Boolean = false,
    val waitingForStop: Boolean = false,
    val waitingSince: Long = 0L,
) {
    /**
     * A fresh status read. Clears the wait the service has now satisfied, then applies the timeout. By where
     * the service stands and not by its having moved, because it can get there before the wait begins.
     */
    fun onStatus(running: Boolean, now: Long): ActionState {
        var next = copy(
            running = running,
            waitingForStart = waitingForStart && !running,
            waitingForStop = waitingForStop && running,
        )
        if ((next.waitingForStart || next.waitingForStop) && now - next.waitingSince > WAIT_TIMEOUT_MS) {
            next = next.copy(waitingForStart = false, waitingForStop = false)
        }
        return next
    }

    fun onStopRequested(now: Long): ActionState = copy(waitingForStop = true, waitingSince = now)

    fun onStartRequested(now: Long): ActionState = copy(waitingForStart = true, waitingSince = now)

    /**
     * Pairing wrote a new key and started or reloaded the service. Only a service that is not up yet
     * is something to wait for; a live one reloads in place.
     */
    fun onKeyChanged(alive: Boolean, now: Long): ActionState = copy(waitingForStart = !alive, waitingSince = now)

    /** Where the switch stands: on the way to the state last asked for, else on the service's. */
    val switchOn: Boolean
        get() = when {
            waitingForStart -> true
            waitingForStop -> false
            else -> running
        }

    val switchBusy: Boolean get() = waitingForStart || waitingForStop

    companion object {
        const val WAIT_TIMEOUT_MS = 12_000L
    }
}
