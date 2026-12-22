package io.github.lcebot.clipsync.service

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.network.ActivityClock
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.PeerRegistry
import io.github.lcebot.clipsync.sync.FileExchange.Outstanding

/**
 * When the links of a device whose screen is off are closed: as soon as nothing moves over them any
 * longer, each with a goodbye.
 *
 * What counts is whether bytes move, not how long it has taken: a file is limited in size, and one that
 * is cut off costs a new connection and the rest of the file again later. How long a silence may last
 * depends on what is still outstanding.
 */
internal class SleepKeeper(
    private val ctx: Context,
    private val device: DeviceState,
    private val peers: PeerRegistry,
    private val activity: ActivityClock,
    private val host: Host,
) {
    internal interface Host {
        fun outstanding(): Outstanding

        /** Run `work`, which writes to a socket, off this thread. False when the service is going. */
        fun send(work: () -> Unit): Boolean

        /** Close every live link, without a goodbye. */
        fun closeLinks()
    }

    private companion object {
        /** Nothing is under way: a peer that wants what it was offered says so at once. */
        private const val QUIET_MS = 1_000L

        /** A stream that has stalled for a moment is not one that has ended. */
        private const val STALLED_MS = 10_000L

        /** Enough for a relay that never starts to be given up on and the next one to be asked. */
        private const val PREPARING_MS = 60_000L

        /** How long a peer's goodbye may take to be written before its link is closed without it. */
        private const val GOODBYE_MS = 2_000L

        /** How often the links are looked at, and the CPU is held between looks. */
        private const val POLL_MS = 250L
        private const val AWAKE_MS = 15_000L
    }

    private val lock = Any()

    /** One [run] at a time, for all links. Under [lock]. */
    private var running = false

    /**
     * The screen is off: see every link to its end. Called when it goes off, and for each link that comes
     * up while it is, which this device opens to deliver a clip or a peer opens to a device it does not
     * know sleeps.
     */
    fun fallAsleep() {
        synchronized(lock) {
            if (running) return
            running = true
        }
        val t = Thread(this::run, "clipsync-sleep")
        t.isDaemon = true
        t.start()
    }

    /**
     * Ends with the last link, or when the screen comes on.
     *
     * The CPU is held meanwhile, because with the screen off nothing else keeps it running between two
     * chunks. Each look renews the hold for a few seconds, so that it lapses by itself whatever becomes of
     * this thread.
     */
    private fun run() {
        val power = ctx.getSystemService(PowerManager::class.java) ?: throw NullPointerException("PowerManager")
        val cpu = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "clipsync:transfer")
        cpu.setReferenceCounted(false)
        var goodbyeAt = 0L
        while (true) {
            // Looked at under the lock, so that a link which comes up as this ends either is seen here or
            // finds nothing running and starts it again.
            val open = synchronized(lock) {
                val all = peers.links().filter { it.isOpen() }
                val links = if (!device.isRunning() || device.isScreenOn()) emptyList<Link>() else all
                running = links.isNotEmpty()
                // One that was said goodbye to is of no more use. Its goodbye may be stuck, and the link
                // would hold off a new one to the same peer until its read timed out.
                if (links.isEmpty()) for (l in all) if (l.asleep) l.close()
                links
            }
            if (open.isEmpty()) {
                if (cpu.isHeld) cpu.release()
                return
            }
            cpu.acquire(AWAKE_MS)
            // The state before the clock: a file that is filed in between has touched the clock by the time
            // it is no longer outstanding.
            val patience = patience()
            if (activity.quietFor() >= patience) {
                val now = SystemClock.elapsedRealtime()
                if (goodbyeAt == 0L) goodbyeAt = now
                // A goodbye to a peer that has gone blocks once the link's buffer is full. Closing the link
                // is what ends that.
                if (now - goodbyeAt >= GOODBYE_MS) host.closeLinks()
                else for (l in open) if (l.startSleep()) sayGoodbye(l)
            } else {
                goodbyeAt = 0L        // a link opened since, which gets a goodbye of its own
            }
            Thread.sleep(POLL_MS)
        }
    }

    private fun patience(): Long = when (host.outstanding()) {
        Outstanding.NOTHING -> QUIET_MS
        Outstanding.TRANSFER -> STALLED_MS
        Outstanding.PREPARING -> PREPARING_MS
    }

    /**
     * The goodbye is worth its frame. A link that simply closes leaves the peer unable to tell a device
     * that went to sleep from one that crashed, for as long as its read timeout, and the two call for
     * opposite responses, redial soon versus leave it alone. A peer that has just dialled would see a
     * reset, which reads as a fault and is not one.
     */
    private fun sayGoodbye(l: Link) {
        if (!host.send { l.bye(Wire.BYE_IDLE) }) l.close()      // the close alone still ends the link
    }
}
