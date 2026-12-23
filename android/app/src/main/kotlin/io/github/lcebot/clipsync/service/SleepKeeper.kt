package io.github.lcebot.clipsync.service

import android.content.Context
import android.os.PowerManager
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

        /** The CPU may stop from here on, and with it whatever was put off for a moment. */
        fun sleeping()
    }

    private companion object {
        /** Nothing is under way: a peer that wants what it was offered says so at once. */
        private const val QUIET_MS = 1_000L

        /** A stream that has stalled for a moment is not one that has ended. */
        private const val STALLED_MS = 10_000L

        /** Enough for a relay that never starts to be given up on and the next one to be asked. */
        private const val PREPARING_MS = 60_000L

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
     * Ends with the last link, or when the screen comes on, and in either case not before the goodbyes
     * already said are out and their links closed.
     *
     * The CPU is held meanwhile, because with the screen off nothing else keeps it running between two
     * chunks, or until a goodbye is written. Each look renews the hold for a few seconds, so that it lapses
     * by itself whatever becomes of this thread.
     */
    private fun run() {
        val power = checkNotNull(ctx.getSystemService(PowerManager::class.java)) { "no PowerManager" }
        val cpu = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "clipsync:transfer")
        cpu.setReferenceCounted(false)
        // Links that were told goodbye and are not closed yet. They count as closed everywhere else.
        val leaving = ArrayList<Link>()
        while (true) {
            leaving.removeAll { it.connection().isClosed() }
            // Looked at under the lock, so that a link which comes up as this ends either is seen here or
            // finds nothing running and starts it again.
            val open = synchronized(lock) {
                val links = if (!device.isRunning() || device.isScreenOn()) emptyList<Link>()
                        else peers.links().filter { it.isOpen() }
                running = links.isNotEmpty() || leaving.isNotEmpty()
                links
            }
            if (open.isEmpty() && leaving.isEmpty()) {
                host.sleeping()
                if (cpu.isHeld) cpu.release()
                return
            }
            cpu.acquire(AWAKE_MS)
            // The state before the clock: a file that is filed in between has touched the clock by the time
            // it is no longer outstanding.
            // What is queued on a link is known to that link only, and may take a slow one a while.
            val sending = open.any { !it.connection().sendsIdle() }
            val patience = if (sending) Math.max(patience(), STALLED_MS) else patience()
            if (activity.quietFor() >= patience) {
                for (l in open) {
                    l.sleep()
                    leaving.add(l)
                }
            }
            Thread.sleep(POLL_MS)
        }
    }

    private fun patience(): Long = when (host.outstanding()) {
        Outstanding.NOTHING -> QUIET_MS
        Outstanding.TRANSFER -> STALLED_MS
        Outstanding.PREPARING -> PREPARING_MS
    }
}
