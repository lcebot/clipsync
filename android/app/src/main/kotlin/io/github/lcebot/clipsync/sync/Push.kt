package io.github.lcebot.clipsync.sync

import android.content.Context
import io.github.lcebot.clipsync.base.FileRef
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.files.Transfer
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Frames
import io.github.lcebot.clipsync.network.LinkConnection
import io.github.lcebot.clipsync.network.SecureChannel
import java.io.IOException

/** One file on its way to one peer: a [Push] or a [Pull], by which end opened the data connections. */
internal sealed interface Outgoing {
    val sha: String

    /** The file, or null while this device is still receiving it itself. */
    val ref: FileRef?

    /** The control connection it was asked for over, where an ABORT for it has to go. */
    val c: LinkConnection

    fun stop()
}

/**
 * One file this device pushes to one peer over data connections it opens: what the peer's WANT asked
 * for, and the [Transfer] once it is running.
 */
internal class Push(override val ref: FileRef, val ranges: List<IntArray>, override val c: LinkConnection) : Outgoing {
    override val sha: String get() = ref.sha256

    @Volatile private var stopped = false
    @Volatile private var transfer: Transfer? = null

    /** The same file to the same device, which can be over two links while one replaces the other. */
    fun sameAs(o: Push): Boolean = sha == o.sha && c.peerDevice == o.c.peerDevice

    /** Run `t` for this push, unless it has been stopped by now. */
    fun run(t: Transfer) {
        transfer = t
        // Read after the write above and in [stop] the other way round, so one of the two sees the other.
        if (stopped) t.abort() else t.start()
    }

    override fun stop() {
        stopped = true
        transfer?.abort()
    }
}

/**
 * One data connection a peer opened to pull a file from this device; a peer opens several for one file.
 *
 * @param c      the peer's link when the connection came in
 * @param stream the connection itself, which [Serving] writes to from a thread of its own
 */
internal class Pull(
    override val sha: String,
    override val ref: FileRef?,
    override val c: LinkConnection,
    private val stream: SecureChannel,
) : Outgoing {
    @Volatile var stopped = false
        private set

    /** Nothing more is sent after the chunk on its way, but an ABORT, so that the peer does not try again. */
    override fun stop() {
        stopped = true
    }

    /** The peer is out of reach. Closing ends a write that would otherwise wait until TCP gives up on it. */
    fun cut() {
        stopped = true
        stream.close()
    }
}

/**
 * The files on their way out of this device. Those it pushes go one at a time, the others waiting for
 * their turn; those a peer pulls go at the pace that peer sets, beside them.
 *
 * **The states of a push.** *Queued*, at most one per file and peer, then *running*, then over. It
 * is over when its transfer is, whether or not every byte went through; a peer that is still missing
 * something asks again, which is a new push. [end] cuts it short in either state: for a newer local
 * clip, for the peer's ABORT, and when the link it was asked for over closes.
 *
 * Two peers fetching the same clip ask for its files at their own pace, and the second waits rather
 * than stopping the first. A file of the current clip does not wait for one that is not: that push is
 * stopped, and its peer asks again and waits in turn.
 *
 * A pull is over when its connection has got what it asked for, and [end] cuts it short for the same
 * reasons.
 *
 * **Locking.** One monitor, this object's, guards [running], [queue] and [pulls]. Transfers are started
 * and stopped, and frames sent, outside it.
 */
internal class Pushes internal constructor(
    private val ctx: Context,
    private val device: DeviceState,
    private val host: Host,
) {
    internal interface Host {
        /** The file hashes of the current clip. Called under this class's monitor, so it takes none. */
        fun currentShas(): Set<String>

        /** Every chunk that was asked for went out. */
        fun delivered(ref: FileRef, c: LinkConnection)

        /** `sha`, which the peer at `c` asked for, cannot be given to anyone any more. */
        fun unavailable(sha: String, c: LinkConnection)
    }

    /** The push in flight. Never one that was stopped: whoever stops it moves the next one up. */
    private var running: Push? = null
    private val queue = ArrayList<Push>()
    private val pulls = ArrayList<Pull>()

    /**
     * The files going out or about to, which have to stay where they are. A stopped pull needs its file no
     * more, although it is listed until its thread has noticed: whoever stopped it may sweep right after.
     */
    internal fun files(): List<FileRef> {
        synchronized(this) {
            return listOfNotNull(running).plus(queue).map { it.ref } + pulls.filter { !it.stopped }.mapNotNull { it.ref }
        }
    }

    internal fun busy(): Boolean {
        synchronized(this) { return running != null || pulls.isNotEmpty() }
    }

    /** Count `p` among what goes out while `send` sends it. */
    internal fun serve(p: Pull, send: () -> Unit) {
        synchronized(this) { pulls.add(p) }
        try {
            // The link may have ended just before the pull was listed, too early for [linkGone] to find it.
            if (p.c.isClosed()) p.cut()
            send()
        } finally {
            synchronized(this) { pulls.remove(p) }
        }
    }

    /** Is `sha` on its way over this very link already? Then a WANT for it asks for nothing new. */
    internal fun carries(sha: String, c: LinkConnection): Boolean {
        synchronized(this) { return carriesLocked(sha, c) }
    }

    private fun carriesLocked(sha: String, c: LinkConnection): Boolean {
        val r = running ?: return false
        return r.sha == sha && r.c === c
    }

    /** A peer WANTs a file: push it now, or when its turn comes. */
    internal fun want(p: Push) {
        var cut: Push? = null
        synchronized(this) {
            if (carriesLocked(p.sha, p.c)) return
            // A repeated WANT replaces the one still waiting: it names what is missing now.
            val waiting = queue.indexOfFirst { it.sameAs(p) }
            val r = running
            if (r != null && !yields(r, p)) {
                if (waiting < 0) queue.add(p) else queue[waiting] = p
                Logger.i("want: " + Frames.shortSha(p.sha) + " queued behind " + Frames.shortSha(r.sha))
                return
            }
            if (waiting >= 0) queue.removeAt(waiting)
            cut = r
            running = p
        }
        cut?.stop()
        start(p)
    }

    /**
     * Does the running push make way for `p`? When its file is not of the current clip and `p`'s is,
     * or when it is the same push over the link the peer had before.
     */
    private fun yields(r: Push, p: Push): Boolean {
        if (r.sameAs(p)) return true
        val current = host.currentShas()
        return p.sha in current && r.sha !in current
    }

    private fun start(p: Push) {
        if (SharedFiles.isGone(ctx, p.ref.uri)) {
            Logger.w("want: " + Frames.shortSha(p.sha) + " was cleared from the cache while it waited")
            try {
                host.unavailable(p.sha, p.c)
            } catch (ignored: IOException) {
                // the link is going, and its peer finds that out by itself
            }
            next(p)
            return
        }
        p.run(Transfer.upload(ctx, device.config(), p.c, p.ref, p.ranges, Transfer.Done { _, complete ->
            next(p)
            if (complete) host.delivered(p.ref, p.c)
        }))
    }

    /** `p` is over: the oldest push waiting takes its place, unless something took it already. */
    private fun next(p: Push) {
        val n = synchronized(this) {
            if (running !== p) return
            running = queue.removeFirstOrNull()
            running
        }
        if (n != null) start(n)
    }

    /**
     * Stop everything on its way out that `which` picks, waiting pushes included, and move the next push
     * up. A pull leaves the list by itself, once the thread that serves it has noticed.
     */
    private fun end(which: (Outgoing) -> Boolean): List<Outgoing> {
        val ended = ArrayList<Outgoing>()
        val r = synchronized(this) {
            val waiting = queue.filter(which)
            queue.removeAll(waiting.toSet())
            ended.addAll(waiting)
            pulls.filterTo(ended, which)
            running?.takeIf(which)
        }
        if (r != null) ended.add(0, r)
        for (o in ended) o.stop()
        if (r != null) next(r)
        return ended
    }

    /** One of each file and link, where a file is pulled over several connections. */
    private fun List<Outgoing>.once(): List<Outgoing> = distinctBy { Pair(it.sha, it.c) }

    private fun nameOf(o: Outgoing): String = o.ref?.name ?: Frames.shortSha(o.sha)

    /**
     * End everything on its way out and tell the peers.
     *
     * Told over the connection each one was asked for on and never through one the caller supplies: a
     * caller that guessed would, with several links, risk telling the wrong peer.
     *
     * @param except hashes to leave alone, see [Fetches.abort]
     */
    internal fun abort(reason: String, except: Set<String>) {
        for (o in end { it.sha !in except }.once()) {
            Logger.i("aborting upload of " + nameOf(o) + ": " + reason)
            tell(o, reason)
        }
    }

    /** The peer at the other end of `c` wants no more of `sha`. */
    internal fun peerAborted(sha: String, c: LinkConnection, reason: String) {
        for (o in end { it.sha == sha && it.c.peerDevice == c.peerDevice }.once())
            Logger.i("peer aborted upload of " + nameOf(o) + ": " + reason)
    }

    /** The link on `c` has ended, and with it what it was carrying, and only that. */
    internal fun linkGone(c: LinkConnection) {
        for (o in end { it.c === c }) if (o is Pull) o.cut()
    }

    private fun tell(o: Outgoing, reason: String) {
        val _ = o.c.handover.takeBack(o.sha)
        try {
            o.c.sendJson(Wire.T_ABORT, Frames.shaMsg(o.sha).put("reason", reason))
        } catch (ignored: Exception) {
            // the link is going, and its peer finds that out by itself
        }
    }
}
