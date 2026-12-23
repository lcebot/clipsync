package io.github.lcebot.clipsync.network

import android.content.Context
import android.net.Network
import io.github.lcebot.clipsync.base.Clip
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Content
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.config.Config

/**
 * One session with one peer, from the moment a socket is opened to the moment it is torn down.
 *
 * Each concern (connecting, the handshake, the read loop, and teardown) belongs to a single Link
 * instance, so "is this session still alive" is a property of the object itself rather than an identity
 * comparison against some shared field. That also lets a device hold more than one connection at once.
 *
 * The owner (`Sessions`) supplies everything shared through [Owner]. The split is
 * the point: what a Link may decide for itself is what it holds, and what belongs to the device is
 * what it has to ask for. Three things stay with the device rather than the link:
 *
 * - **the heartbeat.** One timer for the device, not one per link, because N pingers would wake
 *   the radio N times on a phone that has exactly one radio, and the frozen-process detector and the
 *   status timestamp must not run N times either. [ping] is all this class does of it.
 * - **the retry.** It belongs to the target, which outlives any session to it.
 * - **the end when the screen is off.** Whether anything still moves is a question about all links
 *   together, since a file that one of them asked for can be on its way to another.
 *
 * Nothing that sends on a link waits for the peer: every frame goes into the [Outbox] of its [LinkConnection],
 * and one that the peer never takes ends the link, seen by the heartbeat.
 *
 * What was handed over is per link rather than shared across them ([Handover]): a clip has to reach every
 * peer, so "have I already sent this" is a question each link answers for itself.
 */
internal class Link private constructor(
    private val owner: Owner,
    /** The target this link was dialled for: a listed address, or the mDNS service name. */
    internal val target: String,
    private val conn: LinkConnection,
    hello: Hello,
) : AutoCloseable {
    /** What a session needs from the service. Shared state stays on the far side of this. */
    internal interface Owner {
        /** The clipboard is one device's, however many peers there are. */
        fun onFrame(link: Link, frame: SecureChannel.Frame)

        fun onConnected(link: Link)

        /** What this device holds, for HELLO to declare, or null if nothing yet. */
        fun currentClip(): Clip?

        /** The clip copied here, unless it is delivered, or the peer at `link` has answered for it. */
        fun pendingClip(link: Link): Clip?

        /**
         * Queue one clip on one link. Throws like any send. False when nothing was sent, because the peer has
         * no use for the clip or no room for it.
         */
        fun send(link: Link, clip: Clip): Boolean

        /** The peer at `link` is being handed `content`. */
        fun handed(link: Link, content: Content)

        /** Nothing of `content` goes to the peer at `link`, which leaves nothing for it to answer for. */
        fun settled(link: Link, content: Content)

        fun isRunning(): Boolean

        fun isScreenOn(): Boolean

        /** The screen is off and this link is up: have it closed once nothing moves over it. */
        fun fallAsleep()

        fun config(): Config

        fun activity(): ActivityClock
    }

    /** Held while a roster is read and queued on this link, see `PeerRegistry`. */
    internal val rosterLock = Any()

    @Volatile
    private var open = true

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

    internal fun connection(): LinkConnection {
        return conn
    }

    /** Who is at the other end, as its handshake proved. */
    internal fun peerDevice(): String {
        return conn.peerDevice
    }

    internal fun isOpen(): Boolean {
        return this.open && !conn.isClosed()
    }

    /**
     * Whether this session is still current: the question the caller means, and one that stays
     * meaningful when there are several links.
     */
    private fun alive(): Boolean {
        return isOpen() && owner.isRunning()
    }

    override fun close() {
        this.open = false
        conn.close()
    }

    /**
     * Close once what is queued on this link has gone out, or shortly after when the peer does not
     * take it. To everyone here the link is closed as soon as this returns.
     */
    internal fun finish() {
        this.open = false
        conn.finish()
    }

    /**
     * Close deliberately, telling the peer why first.
     *
     * The BYE is the whole point: a close without one becomes a loop. The far side would see only
     * a disconnect, reconnect, and rebuild exactly the link that was discarded.
     */
    internal fun bye(reason: String) {
        try {
            conn.sendJson(Wire.T_BYE, org.json.JSONObject().put("reason", reason))
        } catch (ignored: Exception) {
            // closed already; there is nobody left to tell
        }
        finish()
    }

    /** This device closed the link because its screen is off and nothing moved. */
    @Volatile
    private var asleep = false

    /**
     * Close this link because the device sleeps.
     *
     * The goodbye is worth its frame. A link that simply closes leaves the peer unable to tell a device
     * that went to sleep from one that crashed, for as long as its read timeout, and the two call for
     * opposite responses, redial soon versus leave it alone. A peer that has just dialled would see a
     * reset, which reads as a fault and is not one.
     */
    internal fun sleep() {
        asleep = true
        bye(Wire.BYE_IDLE)
    }

    /**
     * One keep-alive frame, sent by the device's single heartbeat. Carries `t1` so the peer's
     * PONG can be turned into a clock offset; see [clockOffset].
     */
    internal fun ping() {
        conn.sendJson(Wire.T_PING) { org.json.JSONObject().put("t1", Clock.timeOfDay()) }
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
        try {
            ping()
        } catch (e: java.io.IOException) {
            return false        // closed, so no PONG will come
        }
        val until = Clock.sinceBoot() + PROBE_MS
        while (isOpen() && Clock.sinceBoot() < until) {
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
     * Send the clip copied here if it is still to be delivered and this link has not had it.
     *
     * Idempotent, because it is called on connect and whenever the device has news, and a peer must get
     * a clip exactly once however many of those fire.
     */
    @Synchronized
    internal fun deliver() {
        handOver(owner.pendingClip(this) ?: return)
    }

    /** Send `clip`, the pending one or one the peer has to catch up with, unless this link has had it. */
    internal fun handOver(clip: Clip) {
        handOver(clip.content) { owner.send(this, clip) }
    }

    /**
     * Hand the peer `content` with `send`, which queues its frames and returns whether there were any,
     * unless this link has had it. Whether it got there is for the peer to say, see [Handover].
     *
     * Only the current clip. One that is passed on or caught up with may have been replaced by the time its
     * turn comes, and would then take the place of the newer one that this link has been handed.
     */
    @Synchronized
    internal fun handOver(content: Content, send: () -> Boolean) {
        if (owner.currentClip()?.content !== content || !conn.handover.begin(content)) return
        // Before its frames, and so before any answer to them.
        owner.handed(this, content)
        if (send()) return
        conn.handover.waive(content)
        owner.settled(this, content)
    }

    /**
     * Take back the files offered that the peer has not answered for, except those in `keep`.
     * Returns them, for the peer to be told. In turn with [handOver], so never before their offers.
     */
    @Synchronized
    internal fun callOff(keep: Set<String>): List<String> =
        conn.handover.files().map { it.sha256 }.filter { it !in keep && conn.handover.takeBack(it) }

    /**
     * [deliver], on this link's own queue, so that the caller neither builds a large frame nor waits
     * for a delivery already going on. Does nothing on a link that is closed.
     */
    internal fun deliverSoon() {
        try {
            conn.afterSends {
                try {
                    deliver()
                } catch (e: Exception) {
                    if (isOpen()) throw e       // closing refuses new frames, and must not lose the goodbye over it
                }
            }
        } catch (ignored: java.io.IOException) {
        }
    }

    /**
     * Run the session to its end. Returns when the peer goes away or the link is closed from outside.
     *
     * With the screen off the session is a burst: it was opened to deliver a pending clip, or by a
     * peer that does not know this device sleeps, and lasts as long as something moves.
     *
     * @return true when the link was closed because this device sleeps. The caller must not back off on
     *         that: it is the expected outcome, not a failure.
     */
    internal fun run(): Boolean {
        owner.onConnected(this)
        deliver()
        if (!owner.isScreenOn()) owner.fallAsleep()
        try {
            while (alive()) {
                owner.onFrame(this, conn.recv())
            }
        } catch (e: Exception) {
            if (!asleep) throw e        // asleep, the read failing is only the close taking effect
        }
        return asleep
    }

    internal companion object {
        // ------------------------------------------------------------------ opening

        /** Completes the dialler's handshake, or throws having closed the socket it was given. */
        private fun dialled(ctx: Context, o: Owner, target: String, c: SecureChannel): Link {
            val who: Introduction
            val held = o.currentClip()
            try {
                who = c.hello(ctx, o.config().port, held?.ts ?: 0, held?.sha)
            } catch (e: Exception) {
                c.close()                     // the socket is ours from the moment we were handed it
                throw e
            }
            return Link(o, target, LinkConnection(c, who.info), who.hello)
        }

        fun toPeer(ctx: Context, o: Owner, peer: String, net: Network?): Link {
            return dialled(ctx, o, peer, Connections.toPeer(ctx, o.config(), o.activity(), peer, net))
        }

        /**
         * A peer dialled us and has already declared itself: `Server` reads the HELLO because it
         * has to, in order to tell a control connection from a data one. All that is left here is the
         * answer.
         *
         * The reverse order of [dialled], and it buys something. The peer names itself first, so the
         * link's target is **what the peer calls itself**, which is what the sheet and the log should
         * show for a link nobody chose an address for.
         */
        fun accepted(ctx: Context, o: Owner, c: SecureChannel, who: Introduction): Link {
            val target = who.info.label
            val held = o.currentClip()
            try {
                c.sendHello(ctx, o.config().port, held?.ts ?: 0, held?.sha)
            } catch (e: Exception) {
                c.close()
                throw e
            }
            return Link(o, target, LinkConnection(c, who.info), who.hello)
        }

        /**
         * @param target the dialer's target, not the advertised service name. Keeping them distinct
         *               matters: conflating them would alternate the log between two names for one
         *               dialer. The advertised name is still what the UI shows; it reaches it through
         *               the peer's HELLO ([PeerInfo.label]), which is where a display name belongs.
         * @param inst   the advertisement this dialer was created for, with every address it named
         */
        fun viaMdns(ctx: Context, o: Owner, target: String, inst: Mdns.Instance, net: Network?): Link {
            return dialled(ctx, o, target, Connections.toInstance(ctx, o.config(), o.activity(), inst, net))
        }

        /**
         * How long the link that holds a peer has to answer a PING before a newer link to that peer
         * takes its place, matching PROBE_TIMEOUT_S on Windows. Several round trips on a slow mobile
         * link, and short enough that a peer coming back from another network is not kept waiting.
         */
        internal const val PROBE_MS = 2_000L
        private const val PROBE_POLL_MS = 20L
    }
}
