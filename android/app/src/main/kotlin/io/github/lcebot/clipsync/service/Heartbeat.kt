package io.github.lcebot.clipsync.service

import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.PeerRegistry
import java.io.IOException

/**
 * The device's periodic look at itself: a PING on every link, the end of a link whose peer takes
 * nothing any more, and whatever else [Host.beat] has to do from time to time.
 *
 * One for the device, not one per link. A phone has one radio: N pingers would wake it N times to do
 * the same job, and the frozen-process detector and the status timestamp must not run N times either.
 * The interval still depends on the transport, and every link on a phone shares one transport, so there
 * is exactly one right answer to ask for.
 */
internal class Heartbeat(
    private val device: DeviceState,
    private val peers: PeerRegistry,
    private val host: Host,
) {
    /** What the heartbeat needs from the device, besides its [DeviceState]. Called on its thread. */
    internal interface Host {
        /** Is the active network Wi-Fi or Ethernet? Chooses the interval. */
        fun onLan(): Boolean

        /** This process did not get to run while the device was awake. */
        fun frozen()

        /** Everything else that is due once per interval. Must not wait for anything. */
        fun beat()
    }

    private companion object {
        // keep-alive: a peer drops a silent client after 90 s. Cellular pings are spaced wider because
        // every one of them pulls the modem out of its idle state.
        private const val PING_WIFI_MS = 30_000L
        private const val PING_MOBILE_MS = 45_000L

        /**
         * How long the process may fail to run **while the device is awake** before that is a fault.
         *
         * Generous, because a heavily loaded phone can legitimately deschedule a background thread
         * for a while. What it measures is not lateness but prevention.
         */
        private const val FROZEN_MS = 20_000L
    }

    private var thread: Thread? = null

    fun start() {
        val t = Thread(this::run, "clipsync-ping")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun stop() {
        thread?.interrupt()
    }

    private fun run() {
        while (device.isRunning()) {
            val interval = if (host.onLan()) PING_WIFI_MS else PING_MOBILE_MS
            val before = Clock.sinceBoot()
            val awakeBefore = Clock.awake()
            try { Thread.sleep(interval) } catch (e: InterruptedException) { return }
            // Two clocks, because "we did not run for ten minutes" and "we were *prevented* from
            // running for ten minutes" are different statements and only the second is a fault.
            //
            // uptimeMillis (CLOCK_MONOTONIC) stops while the device is suspended; elapsedRealtime
            // does not. Thread.sleep waits on the monotonic clock, so a sleep that spans a deep
            // sleep returns having consumed exactly `interval` of uptime and a great deal of elapsed
            // time. That difference *is* the answer: uptime overshoot is time the device was
            // running and this process was not.
            //
            // Checking the elapsed time alone would report a fault on every lock screen, since a
            // locked screen means uptime and elapsed time drift apart by design, and that drift is the
            // power saving the service asks for by dropping its links and idling, not a problem.
            // Screen state cannot substitute for the uptime check either: the case worth catching is
            // precisely a vendor battery manager freezing us in the background with the screen off
            // and a clip still to deliver, which a screen-based test would silence along with the
            // rest.
            val late = Clock.awake() - awakeBefore - interval
            val frozen = late > FROZEN_MS
            if (frozen) {
                // Both numbers, always: the gap between them is how much of the delay was the device
                // asleep, and printing it is what makes the reasoning above checkable against a real
                // log rather than only against the documentation.
                Logger.w("process was frozen for ~" + late / 1000 + " s while the device was awake" +
                        " (" + (Clock.sinceBoot() - before - interval) / 1000 +
                        " s behind schedule in all); exempt ClipSync from" +
                        " battery optimisation / background limits (see the app)")
                host.frozen()
            }
            // A link is stuck when nothing of what it has to write got out for a whole interval. After
            // a freeze its own thread has had no chance to write either, so that says nothing yet.
            for (l in peers.links()) look(l, if (frozen) Long.MAX_VALUE else interval)
            host.beat()
        }
    }

    /**
     * One link's share of the heartbeat.
     *
     * A link whose peer takes nothing is dead, however long the socket goes on trying. Closing it is
     * what makes its owner's blocking recv() return, which is what gets a dialled one retried. It is
     * also released here rather than left looking connected until the owner is done with it.
     */
    private fun look(l: Link, patience: Long) {
        val c = l.connection()
        if (l.isOpen()) {
            if (c.stuckFor() >= patience) {
                Logger.i(c.peer + ": nothing got through for " + c.stuckFor() / 1000 + " s, closing the link")
                l.close()
            } else {
                // Frames on their way out keep the link alive as well as a PING does, and one right behind
                // them would arrive as late as they do, which would count as a difference of the clocks.
                if (!c.sendsIdle()) return
                try {
                    l.ping()
                    return
                } catch (ignored: IOException) {
                    // closed a moment ago
                }
            }
        }
        peers.release(l)
    }
}
