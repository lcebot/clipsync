package io.github.lcebot.clipsync

import android.content.Context
import android.net.Network
import android.os.SystemClock

/**
 * One session with one peer, from the moment a socket is opened to the moment it is torn down.
 *
 * Each concern (gating, connecting, the handshake, the screen-off burst, the heartbeat, the read
 * loop, and teardown) belongs to a single Link instance, so "is this session still alive" is a
 * property of the object itself rather than an identity comparison against some shared field. That
 * also lets a device hold more than one connection at once.
 *
 * The owner ([SyncService]) supplies everything shared through [Owner]. The split is
 * the point: what a Link may decide for itself is what it holds, and what belongs to the device is
 * what it has to ask for. Two things stay with the device rather than the link:
 *
 * - **the heartbeat.** One timer for the device, not one per link, because N pingers would wake
 *   the radio N times on a phone that has exactly one radio, and the frozen-process detector and the
 *   status timestamp must not run N times either. [ping] is all this class does of it.
 * - **the retry.** It belongs to the target, which outlives any session to it.
 *
 * [delivered] is per link rather than shared across them: a clip has to reach every peer,
 * so "have I already sent this" is a question each link answers for itself.
 */
internal class Link private constructor(
    private val owner: Owner,
    target: String,
    private val conn: Connection,
    hello: Hello,
) : AutoCloseable {
    /** What a session needs from the service. Shared state stays on the far side of this. */
    internal interface Owner {
        /** The clipboard is one device's, however many peers there are. */
        fun onFrame(link: Link, frame: Connection.Frame)

        fun onConnected(link: Link)

        /** What this device holds, for HELLO to declare, or null if nothing yet. */
        fun currentClip(): Clip?

        /** The newest local clip, or null. Not consumed; every link delivers it once. */
        fun pendingClip(): Clip?

        /**
         * Put one clip on one link. Throws like any send; the caller decides what that means. A
         * return also covers a clip the peer has no use for or no room for, which counts as delivered.
         */
        fun send(link: Link, clip: Clip)

        /** This link has now delivered that clip. */
        fun delivered(link: Link, clip: Clip)

        /** Is a transfer or an open offer still outstanding anywhere? */
        fun transferBusy(): Boolean

        fun isRunning(): Boolean

        fun isScreenOn(): Boolean

        fun config(): Config
    }

    /** The target this link was dialled for: a listed address, or the mDNS service name. */
    internal val target: String = target

    @Volatile
    private var open = true

    /**
     * The clip this link has already delivered.
     *
     * Per link, not global: a clip has to reach every peer, including one that connects a minute
     * later, so each link tracks its own delivery state rather than sharing one flag that the first
     * connection to flush would consume for the rest. The clip and not its content, because copying
     * the same thing again after something else came in between has to go out again.
     */
    @Volatile
    private var delivered: Clip? = null

    /**
     * NTP-style clock offset to this peer, in milliseconds.
     *
     * `peer_clock = my_clock + offset`. Starts from the clock in the peer's HELLO, because the
     * catch-up that follows the handshake already compares versions, and is updated on every PONG
     * round trip, so it tracks drift without extra messages. Applied by [localTs].
     */
    @Volatile
    internal var clockOffset: Long = hello.clockOffset

    /**
     * A version stamp in the peer's clock, read into this device's: two devices whose wall clocks
     * differ by a minute would otherwise decide "newer" by whose clock was fast. The one conversion
     * for a text, a file and the clip a HELLO names. 0 stays 0, which in a HELLO is a peer that
     * holds no clip yet.
     */
    internal fun localTs(ts: Long): Long {
        return if (ts > 0) ts - clockOffset else 0
    }

    /**
     * What the peer declared in its HELLO.
     *
     * Kept because two of its fields are about the *session* rather than about the peer:
     * [Hello.clipTs] and [Hello.clipSha] say what the peer's clipboard held when it
     * connected, and they are only useful once, at this moment. Both ends send them, so a device
     * that reconnects with a stale clip can be told what it missed.
     */
    private val peerHello: Hello = hello

    /** What the peer declared when this session opened. Never null. */
    internal fun peerHello(): Hello {
        return peerHello
    }

    // ------------------------------------------------------------------ how this link ends

    /**
     * Why this link stopped, when it stopped on purpose.
     *
     * A single state, because the three possibilities are mutually exclusive: a link is running,
     * or the peer said goodbye, or this end retired it in favour of another link to the same device,
     * and no two of those are ever true at once.
     *
     * What the dialler asks is one question, [endedOnPurpose], so the two non-RUNNING
     * members behave alike and the enum is, to the code, a boolean. They are still named apart
     * because they are two different reasons to answer yes, and the difference is measured in radio
     * wake-ups:
     *
     * - [RUNNING] also covers a link that ended by *failing*, such as a read that
     *   threw or a socket closed under us. That is the case where redialling is the right answer,
     *   so it is the one with no marker;
     * - [PEER_BYE] means the peer chose to close and said why. It is not coming straight
     *   back on its own account, so the dialler waits out its longest back-off instead of
     *   rebuilding the link the peer just discarded, which, with no BYE at all, would be an infinite
     *   loop between two devices that both think the other vanished;
     * - [SUPERSEDED] means *this* end closed it as a duplicate. Its owner sees
     *   nothing but a dead socket otherwise, which is indistinguishable from the peer going
     *   away, and a dialler that cannot tell those apart redials immediately into the link that
     *   just replaced this one.
     */
    internal enum class End {
        /** Still up, or ended by an error. The ordinary case, and the only one worth retrying soon. */
        RUNNING,

        /** The peer sent BYE. What it said is logged where the frame is read, not kept here. */
        PEER_BYE,

        /** This end closed it: another link to the same peer won the duplicate tiebreak. */
        SUPERSEDED,
    }

    /**
     * How this link ended.
     *
     * Only ever asked as [endedOnPurpose]; nothing needs to tell PEER_BYE from
     * SUPERSEDED, or to read back what the peer said. The reason is logged where the BYE frame is
     * read, which is where the peer and the frame are both in hand, so there is no need to keep a
     * second copy here.
     */
    @Volatile
    private var end = End.RUNNING

    /**
     * True once this link was closed deliberately by either end.
     *
     * The single question the dialler's back-off logic needs: whichever end decided, redialling
     * at once would undo the decision.
     */
    internal fun endedOnPurpose(): Boolean {
        return end != End.RUNNING
    }

    /**
     * Record how this link is ending. First writer wins: a link that the peer said goodbye to and
     * that this end then retires is still, in the only sense the dialler cares about, the first
     * thing that happened to it.
     */
    internal fun ended(how: End) {
        if (end != End.RUNNING) return
        end = how
    }

    internal fun connection(): Connection {
        return conn
    }

    /** The peer's session, known once its HELLO is read. */
    internal fun peerSession(): String? {
        return conn.peerSession
    }

    internal fun isOpen(): Boolean {
        return this.open
    }

    /**
     * Whether this session is still current: the question the caller means, and one that stays
     * meaningful when there are several links.
     */
    private fun alive(): Boolean {
        return this.open && owner.isRunning()
    }

    override fun close() {
        this.open = false
        conn.close()
    }

    /**
     * Close deliberately, telling the peer why first.
     *
     * The BYE is the whole point: a close without one becomes a loop. The far side would see only
     * a disconnect, reconnect, and rebuild exactly the link that was discarded.
     */
    internal fun bye(reason: String) {
        try {
            conn.sendJson(Connection.T_BYE, org.json.JSONObject().put("reason", reason))
        } catch (ignored: Exception) {
            // it is going away regardless; a peer that cannot hear the reason still sees the close
        }
        close()
    }

    /** A PING is on its way out. A dead link with a full buffer can hold one there for minutes. */
    private val pinging = java.util.concurrent.atomic.AtomicBoolean()

    /**
     * One keep-alive frame, sent by the device's single heartbeat. Carries `t1` so the peer's
     * PONG can be turned into a clock offset; see [clockOffset]. Does nothing while the previous one
     * is still being written, so a dead link never holds more than one of the threads that ping.
     */
    internal fun ping() {
        if (!alive() || !pinging.compareAndSet(false, true)) return
        try {
            val j = org.json.JSONObject()
            j.put("t1", System.currentTimeMillis())
            conn.sendJson(Connection.T_PING, j)
        } finally {
            pinging.set(false)
        }
    }

    /** PONGs received, which is how [answers] sees the peer reply to its PING. */
    private val pongs = java.util.concurrent.atomic.AtomicInteger()

    /** The peer answered a PING. */
    internal fun ponged() {
        pongs.incrementAndGet()
    }

    /**
     * Does the peer at the other end of this link answer a PING within [PROBE_MS]?
     *
     * Only a PONG counts. Any other frame may be the last one the peer sent before it left, a BYE
     * above all. Called from another link's thread, never this one's, whose read loop is what
     * receives the answer.
     */
    internal fun answers(): Boolean {
        val before = pongs.get()
        // On its own thread, because a send blocks once a dead link's buffer is full, or behind
        // another thread that is already blocked in one.
        Thread({
            try {
                ping()
            } catch (ignored: Exception) {
                // no PONG will come, which is the answer
            }
        }, "clipsync-probe").start()
        val until = SystemClock.elapsedRealtime() + PROBE_MS
        while (this.open && SystemClock.elapsedRealtime() < until) {
            if (pongs.get() != before) return true
            try {
                Thread.sleep(PROBE_POLL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return true        // no verdict, so the established link stays
            }
        }
        return false
    }

    /**
     * Send the current local clip if this link has not already delivered it.
     *
     * Idempotent, because it is called from three places (on connect, when a clip is captured,
     * and after a burst), and a peer must get a clip exactly once however many of those fire.
     */
    @Synchronized
    internal fun deliver() {
        val clip = owner.pendingClip() ?: return
        if (hasDelivered(clip)) return
        // Marked after the send, not before: marking first would let a link claim delivery it never
        // made if the send throws, skipping `delivered` and leaving the clip stuck pending. The cost
        // of this order is a possible duplicate if the send half-succeeds, which the peer discards
        // by version.
        owner.send(this, clip)
        delivered = clip
        owner.delivered(this, clip)
    }

    /** Has this link delivered this very clip? */
    internal fun hasDelivered(clip: Clip): Boolean {
        return clip.sameVersion(delivered)
    }

    /**
     * Run the session to its end. Returns when the peer goes away, the screen-off burst finishes, or
     * the link is closed from outside.
     *
     * @return true when this was a screen-off burst rather than a session that ended. The caller
     *         must not back off on that: a burst finishing is the expected outcome, not a failure.
     */
    internal fun run(): Boolean {
        owner.onConnected(this)
        deliver()
        if (!owner.isScreenOn()) {
            burst()
            // Say why before going. Every session that ends because *this* device is asleep ends
            // here: the one the screen-off transition interrupted, and every later one a peer
            // opens while we stay asleep. So this is the single place the fact can be told, and
            // the second kind matters just as much: a peer that dials a sleeping device and is cut
            // off without a word sees a reset, which reads as a fault and is not one.
            bye(Connection.BYE_IDLE)
            return true
        }
        while (alive()) {
            owner.onFrame(this, conn.recv())
        }
        return false
    }

    /**
     * Woken only to deliver a pending clip: give the peer a moment to answer, whether a WANT for an
     * offered file or anything newer, then let the link drop so the radio can sleep. While an offer is
     * open or a transfer is running the window stays open, with a hard cap; otherwise one second of
     * silence ends it.
     */
    private fun burst() {
        val until = System.currentTimeMillis() + BURST_CAP_MS
        try {
            while (System.currentTimeMillis() < until) {
                conn.setSoTimeout(if (owner.transferBusy()) BURST_BUSY_MS else BURST_IDLE_MS)
                owner.onFrame(this, conn.recv())
            }
        } catch (expected: java.net.SocketTimeoutException) {
            // Read timeout: the burst is over, and this is the ONE clean ending it has.
        } catch (e: Exception) {
            // Everything else, such as a frame that will not decrypt, a protocol error, or a handler
            // that threw, is a genuine failure and must be reported as one rather than folded into "the
            // burst finished": swallowing it here would hide a link that fails every time behind a
            // UI that never shows a fault.
            if (!alive()) return        // we closed it: the read failing afterwards is the consequence
            Logger.w("burst on " + conn.peerLabel + " ended in error: " + e)
            throw e
        }
    }

    internal companion object {
        // ------------------------------------------------------------------ opening

        /** Completes the dialler's handshake, or throws having closed the socket it was given. */
        private fun dialled(ctx: Context, o: Owner, target: String, c: Connection): Link {
            val hello: Hello
            val held = o.currentClip()
            try {
                hello = c.hello(ctx, held?.ts ?: 0, held?.sha)
            } catch (e: Exception) {
                c.close()                     // the socket is ours from the moment we were handed it
                throw e
            }
            return Link(o, target, c, hello)
        }

        fun toPeer(ctx: Context, o: Owner, peer: String, net: Network?): Link {
            return dialled(ctx, o, peer, Connection.toPeer(ctx, o.config(), peer, net))
        }

        /**
         * A peer dialled us and has already declared itself: [Server] reads the HELLO because it
         * has to, in order to tell a control connection from a data one. All that is left here is the
         * answer.
         *
         * The reverse order of [dialled], and it buys something. The peer names itself first, so the
         * link's target is **what the peer calls itself**, which is what the sheet and the log should
         * show for a link nobody chose an address for.
         */
        fun accepted(ctx: Context, o: Owner, c: Connection, hello: Hello): Link {
            val target = c.peerLabel
            val held = o.currentClip()
            try {
                c.sendHello(ctx, held?.ts ?: 0, held?.sha)
            } catch (e: Exception) {
                c.close()
                throw e
            }
            return Link(o, target, c, hello)
        }

        /**
         * @param target the dialer's target, not the advertised service name. Keeping them distinct
         *               matters: conflating them would alternate the log between two names for one
         *               dialer. The advertised name is still what the UI shows; it reaches it through
         *               the peer's HELLO (`Connection.peerLabel`), which is where a display name belongs.
         * @param inst   the advertisement this dialer was created for, with every address it named
         */
        fun viaMdns(ctx: Context, o: Owner, target: String, inst: Mdns.Instance, net: Network?): Link {
            return dialled(ctx, o, target, Connection.toInstance(ctx, o.config(), inst, net))
        }

        private const val BURST_CAP_MS = 120_000L

        /**
         * How long the link that holds a peer has to answer a PING before a newer link to that peer
         * takes its place, matching PROBE_TIMEOUT_S on Windows. Several round trips on a slow mobile
         * link, and short enough that a peer coming back from another network is not kept waiting.
         */
        internal const val PROBE_MS = 2_000L
        private const val PROBE_POLL_MS = 20L

        // Int, because Connection.setSoTimeout takes one.
        private const val BURST_BUSY_MS = 10_000
        private const val BURST_IDLE_MS = 1_000
    }
}
