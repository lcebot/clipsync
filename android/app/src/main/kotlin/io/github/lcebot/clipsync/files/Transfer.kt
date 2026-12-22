package io.github.lcebot.clipsync.files

import android.content.Context
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.FileRef
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.network.Frames
import io.github.lcebot.clipsync.network.SecureChannel
import io.github.lcebot.clipsync.security.Node
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One file moving between this device and a peer over N parallel data connections, which this device opens.
 *
 * Upload: the peer's WANT names the missing chunk ranges; they are striped across N workers, each
 * opening its own data connection (HELLO role=data) and pushing CHUNK frames. Download: each worker
 * sends PULL for its stripe and writes the CHUNKs it gets into the shared [Partial]. [abort] stops
 * every worker at the next chunk; whatever was written stays on disk for a later resume.
 *
 * @param route where this transfer's bytes are going, and how to reach that peer again.
 *              [PeerRoute] exposes only the three things a transfer needs: open a data connection,
 *              name the peer, and answer "is this the transfer that link was carrying?", and nothing
 *              else, so a transfer cannot reach past its own job into a peer session.
 */
class Transfer private constructor(
    private val ctx: Context,
    private val cfg: Config,
    private val route: PeerRoute,
    private val work: Work,
    private val ranges: List<IntArray>,
    private val done: Done,
) {
    fun interface Done { fun onDone(t: Transfer, complete: Boolean) }

    /** Which way the bytes go, with what only that way needs. [verb] is what the log calls it. */
    private sealed class Work(val sha256: String, val name: String, val size: Long, val verb: String)

    private class Send(val ref: FileRef) : Work(ref.sha256, ref.name, ref.size, "upload")

    private class Receive(val partial: Partial, val onFirstChunk: () -> Unit) :
        Work(partial.sha256, partial.name, partial.size, "download")

    private val aborted = AtomicBoolean(false)
    private val alive = AtomicInteger()
    private val conns = ArrayList<SecureChannel>()
    private val t0 = Clock.sinceBoot()
    @Volatile
    private var failure: String? = null

    /** Which peer this transfer is with: the caller's handle for matching it and for aborting it. */
    internal fun route(): PeerRoute {
        return route
    }

    /** Chunk indexes named by `ranges`, dealt round-robin into at most `cfg.threads` stripes. */
    private fun stripes(): List<List<Int>> {
        val all = ArrayList<Int>()
        for (r in ranges) for (i in r[0] until r[1]) all.add(i)
        val n = Math.max(1, Math.min(cfg.threads, all.size))
        val out = ArrayList<MutableList<Int>>()
        for (k in 0 until n) out.add(ArrayList())
        for (i in 0 until all.size) out[i % n].add(all[i])
        return out
    }

    fun start() {
        val parts = stripes()
        alive.set(parts.size)
        Logger.i(work.verb + "ing " + work.name + ": " + count() +
                " chunk(s) over " + parts.size + " connection(s)")
        for (mine in parts) {
            val t = Thread({ worker(mine) }, "clipsync-xfer")
            t.isDaemon = true
            t.start()
        }
    }

    private fun count(): Int {
        var c = 0
        for (r in ranges) c += r[1] - r[0]
        return c
    }

    fun isAborted(): Boolean { return aborted.get() }

    /** Stop all workers; partial data stays on disk. */
    fun abort() {
        if (!aborted.compareAndSet(false, true)) return
        synchronized(conns) {
            for (c in conns) c.close()
        }
    }

    private fun worker(mine: List<Int>) {
        var c: SecureChannel? = null
        try {
            // Node.name(), not Build.MODEL: the same value today, but the name this device shows a
            // peer is Node's answer to give, and a second reader of the system property is a second
            // place to change when it stops being the property.
            val opened = route.data(cfg, work.sha256, Node.name())
            c = opened
            synchronized(conns) { conns.add(opened) }
            if (aborted.get()) return
            when (work) {
                is Send -> push(opened, mine, work.ref)
                is Receive -> pull(opened, mine, work)
            }
        } catch (e: Exception) {
            if (!aborted.get()) {
                failure = e.toString()
                Logger.i("transfer stream failed: $e")
            }
        } finally {
            c?.close()
            if (alive.decrementAndGet() == 0) finish()
        }
    }

    private fun push(c: SecureChannel, mine: List<Int>, ref: FileRef) {
        val buf = ByteArray(Wire.CHUNK)
        ChunkSource(ctx, ref).use { src ->
            for (idx in mine) {
                if (aborted.get()) return
                val len = src.read(idx, buf)
                c.sendChunk(idx, buf, len)
                CopyProgress.sent(route.peerDevice(), ref.sha256, len.toLong())
            }
        }
        c.sendJson(Wire.T_END, JSONObject().put("sha256", ref.sha256))
        // the PC may answer ABORT while we were pushing; a short wait drains it, EOF/timeout is fine
        c.setSoTimeout(500)
        try { c.recv() } catch (ignored: Exception) {}
    }

    private fun pull(c: SecureChannel, mine: List<Int>, work: Receive) {
        val rs = JSONArray()
        for (idx in mine) rs.put(JSONArray().put(idx).put(idx + 1))
        c.sendJson(Wire.T_PULL, JSONObject().put("sha256", work.sha256).put("ranges", rs))
        // read until the peer's END (not just until our chunks are in): closing earlier makes its
        // final send fail with a reset and log a spurious "connection forcibly closed"
        Frames.dataLoop(c, object : Frames.Data {
            /** [Transfer.abort] closes the sockets, but a worker between frames stops here. */
            override fun stopped(): Boolean {
                return this@Transfer.aborted.get()
            }

            override fun chunk(idx: Int, payload: ByteArray, off: Int, len: Int) {
                // Asked before the write, so "has anything come yet" is asked of the state the
                // write is about to change. Several workers can be here at once and all of them can
                // see that nothing has, so the question and the flag are one operation on the Partial's
                // own monitor (claimFirstChunk) rather than a read here and a compareAndSet on a
                // field of this Transfer: the push side has the same rule to enforce and no Transfer
                // to hang it on, and two implementations of one rule is how one side ends up with
                // none.
                val first = work.partial.claimFirstChunk()
                work.partial.write(idx, payload, off, len)
                if (first) work.onFirstChunk()
            }

            /**
             * The peer gave up. Recorded as well as logged: this worker is one of several, and the
             * flag is what stops the others asking for the rest of their stripes.
             */
            override fun aborted(f: SecureChannel.Frame) {
                this@Transfer.aborted.set(true)
                val why: String = try {
                    Frames.json(f).optString("reason")
                } catch (e: Exception) {
                    "no reason given"
                }
                Logger.i("peer aborted the transfer: $why")
            }

            // PING is not answered here, and cannot arrive: this end opened the stream and is
            // pulling on it, so the peer is serving chunks and never has a reason to poll a socket
            // it is actively writing to. A stream the PEER opened can sit idle and does answer;
            // see Serving.
        })
    }

    private fun finish() {
        val complete = when (work) {
            is Send -> !aborted.get() && failure == null
            is Receive -> work.partial.complete()
        }
        val ms = Math.max(1L, Clock.sinceBoot() - t0)
        if (complete) {
            Logger.i(work.verb + "ed " + work.name + " in " + ms / 1000.0 + " s (" +
                    (work.size * 1000 / ms / 1024) + " KB/s)")
        } else if (aborted.get()) {
            Logger.i(work.verb + " of " + work.name + " stopped" +
                    (if (work is Receive) " (" + work.partial + ", kept for resume)" else ""))
        } else {
            // An upload is only ever incomplete for a reason; a download can also end short of chunks.
            Logger.i(work.verb + " of " + work.name + " incomplete: " +
                    (failure ?: (work as? Receive)?.partial.toString()))
        }
        done.onDone(this, complete)
    }

    companion object {
        internal fun upload(ctx: Context, cfg: Config, route: PeerRoute, ref: FileRef, ranges: List<IntArray>,
                            done: Done): Transfer {
            return Transfer(ctx, cfg, route, Send(ref), ranges, done)
        }

        /**
         * @param onFirstChunk called once, on whichever worker writes the first chunk. It exists for the
         *   relay: a node that is forwarding a file offers it to its waiters as soon as the first chunk
         *   lands, so they pull while it is still receiving rather than after. When a peer *pushes* at
         *   us, the service performs that write itself and can see it directly; here the write happens
         *   inside `Transfer`, out of the service's sight.
         */
        internal fun download(ctx: Context, cfg: Config, route: PeerRoute, p: Partial, onFirstChunk: () -> Unit,
                              done: Done): Transfer {
            return Transfer(ctx, cfg, route, Receive(p, onFirstChunk), p.missing(), done)
        }
    }
}
