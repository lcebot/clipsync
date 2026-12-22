package io.github.lcebot.clipsync.sync

import android.content.Context
import io.github.lcebot.clipsync.Logger
import io.github.lcebot.clipsync.files.Files
import io.github.lcebot.clipsync.files.PeerRoute
import io.github.lcebot.clipsync.files.SharedFiles
import io.github.lcebot.clipsync.files.Transfer
import io.github.lcebot.clipsync.network.Connection
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Frames
import io.github.lcebot.clipsync.network.Wire

/**
 * One file this device pushes to one peer over data connections it opens: what the peer's WANT asked
 * for, and the [Transfer] once it is running.
 *
 * @param c the control connection the WANT came over, where an ABORT for it has to go
 */
internal class Push(val ref: Files.Ref, val ranges: List<IntArray>, val c: Connection) {
    val sha: String get() = ref.sha256

    @Volatile private var stopped = false
    @Volatile private var transfer: Transfer? = null

    /** The same file to the same device, which can be over two links while one replaces the other. */
    fun sameAs(o: Push): Boolean = sha == o.sha && c.peerInfo.session == o.c.peerInfo.session

    /** Run `t` for this push, unless it has been stopped by now. */
    fun run(t: Transfer) {
        transfer = t
        // Read after the write above and in [stop] the other way round, so one of the two sees the other.
        if (stopped) t.abort() else t.start()
    }

    fun stop() {
        stopped = true
        transfer?.abort()
    }
}

/**
 * The files this device pushes: one at a time, the others waiting for their turn.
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
 * **Locking.** One monitor, this object's, guards [running] and [queue]. Transfers are started and
 * stopped, and frames sent, outside it.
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
        fun delivered(ref: Files.Ref, c: Connection)
    }

    /** The push in flight. Never one that was stopped: whoever stops it moves the next one up. */
    private var running: Push? = null
    private val queue = ArrayList<Push>()

    /** The files being pushed or about to be, which have to stay where they are. */
    internal fun files(): List<Files.Ref> {
        synchronized(this) { return listOfNotNull(running).plus(queue).map { it.ref } }
    }

    internal fun busy(): Boolean {
        synchronized(this) { return running != null }
    }

    /** Is `sha` on its way over this very link already? Then a WANT for it asks for nothing new. */
    internal fun carries(sha: String, c: Connection): Boolean {
        synchronized(this) { return carriesLocked(sha, c) }
    }

    private fun carriesLocked(sha: String, c: Connection): Boolean {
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
            tell(p, "not available any more")
            next(p)
            return
        }
        p.run(Transfer.upload(ctx, device.config(), PeerRoute.of(p.c), p.ref, p.ranges, Transfer.Done { _, complete ->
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

    /** Stop every push `which` picks, waiting ones included, and move the next one up. */
    private fun end(which: (Push) -> Boolean): List<Push> {
        val ended = ArrayList<Push>()
        val r = synchronized(this) {
            queue.filterTo(ended, which)
            queue.removeAll(ended.toSet())
            running?.takeIf(which)
        }
        if (r != null) ended.add(0, r)
        for (p in ended) p.stop()
        if (r != null) next(r)
        return ended
    }

    /**
     * End every push and tell the peers.
     *
     * Told over the connection each one was asked for on and never through one the caller supplies: a
     * caller that guessed would, with several links, risk telling the wrong peer.
     *
     * @param except hashes to leave alone, see [Fetches.abort]
     */
    internal fun abort(reason: String, except: Set<String>) {
        for (p in end { it.sha !in except }) {
            Logger.i("aborting upload of " + p.ref.name + ": " + reason)
            tell(p, reason)
        }
    }

    /** The peer at the other end of `c` wants no more of `sha`. */
    internal fun peerAborted(sha: String, c: Connection, reason: String) {
        for (p in end { it.sha == sha && it.c.peerInfo.session == c.peerInfo.session })
            Logger.i("peer aborted upload of " + p.ref.name + ": " + reason)
    }

    /**
     * The link on `c` has ended, and with it what it was carrying, and only that.
     *
     * @return the files whose push it cut short, which their peer never got an answer about
     */
    internal fun linkGone(c: Connection): List<String> {
        return end { it.c === c }.map { it.sha }
    }

    private fun tell(p: Push, reason: String) {
        try {
            p.c.sendJson(Wire.T_ABORT, Frames.shaMsg(p.sha).put("reason", reason))
        } catch (ignored: Exception) {
            // the link is going, and its peer finds that out by itself
        }
    }
}
