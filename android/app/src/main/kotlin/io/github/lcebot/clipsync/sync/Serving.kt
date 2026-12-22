package io.github.lcebot.clipsync.sync

import android.content.Context
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.FileRef
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.files.ChunkSource
import io.github.lcebot.clipsync.files.CopyProgress
import io.github.lcebot.clipsync.files.Partial
import io.github.lcebot.clipsync.files.Ranges
import io.github.lcebot.clipsync.network.Frames
import io.github.lcebot.clipsync.network.Introduction
import io.github.lcebot.clipsync.network.LinkConnection
import io.github.lcebot.clipsync.network.PeerInfo
import io.github.lcebot.clipsync.network.SecureChannel
import org.json.JSONObject
import java.io.IOException

/**
 * The data connections peers open to this device: what they push goes to the [Fetch] it belongs to, and
 * what they pull is read from a file here, or from one that is still arriving when this device relays
 * it, and counted among what goes out by [Pushes].
 */
internal class Serving internal constructor(
    private val ctx: Context,
    private val fetches: Fetches,
    private val relay: RelayServing,
    private val held: HeldFiles,
    private val pushes: Pushes,
) {
    /** Serve one such connection until it ends. `over` is the link of the peer that opened it. */
    internal fun serve(c: SecureChannel, who: Introduction, over: LinkConnection) {
        Inbound(c, who.info, who.hello.sha256, over).serve()
    }

    /**
     * One data connection a peer opened to us: it will push the chunks of a file we asked for, or
     * pull the chunks of one we offered.
     *
     * Which of the two is not declared, it is whichever frame arrives first, and it does not
     * need to be: a connection that sends PULL is pulling and one that sends CHUNK is pushing, and
     * nothing else is accepted. One connection is one thread, so its state is only ever touched from
     * there.
     */
    private inner class Inbound(
        private val c: SecureChannel, private val from: PeerInfo, private val sha: String,
        private val over: LinkConnection,
    ) : Frames.Data {
        /**
         * Set by the first CHUNK and by nothing else: this connection turned out to be a pusher, and
         * this is the fetch it is one of the streams of.
         */
        private var pushed: Fetch? = null

        /**
         * A PULL identifies a puller for good, a relay waiter fetching from us, with no bearing on a
         * transfer coming in. Everything else that closes without a single CHUNK, including a
         * connection that said nothing at all, may have been a push that died before its first byte,
         * and that case has to reach [Fetches.streamGone].
         */
        private var wasPull = false

        fun serve() {
            try {
                Frames.dataLoop(c, this)
            } finally {
                // Only a connection that actually pushed is one of the streams a fetch counts; a pure
                // PULL never entered the count and must not be able to decide that the last stream is
                // out.
                val f = pushed
                if (f != null) fetches.leave(f, c)
                else if (!wasPull) fetches.streamGone(sha, from)
            }
        }

        override fun chunk(idx: Int, payload: ByteArray, off: Int, len: Int) {
            val f = pushed ?: fetches.join(sha, c).also { pushed = it }
            fetches.write(f, idx, payload, off, len)
        }

        /**
         * A push this device called off stops before its next frame, even while the pusher
         * keeps sending. Only a push: a [Pull] is stopped between the chunks it is sent.
         */
        override fun stopped(): Boolean {
            return pushed?.calledOff != null
        }

        /** This end accepted the connection, so the peer is entitled to ask us for chunks. */
        override fun pull(c: SecureChannel, msg: JSONObject) {
            wasPull = true
            servePull(c, from, over, sha, msg)
        }

        /**
         * A bare PONG, not the three-timestamp one a control connection sends: this stream
         * carries no clip and compares no versions, so the stamps would be measured and
         * thrown away. Answered at all because a push stream can sit idle between chunks
         * while the sender reads from slow storage, and silence would cost it its socket.
         */
        override fun ping(c: SecureChannel) {
            c.send(Wire.T_PONG)
        }
    }

    /** Stream the chunks a peer asked for, then END: the far side of Transfer's pull worker. */
    private fun servePull(c: SecureChannel, to: PeerInfo, over: LinkConnection, sha: String, msg: JSONObject) {
        // Streaming relay: while the file is still arriving, serve chunks as they become available
        // rather than waiting for the complete file. One whose last chunk is in counts as arriving too:
        // until it is verified and filed, the lookup below does not know it.
        val arriving = fetches[sha]?.partial
        if (arriving != null && relay.relaying(sha)) {
            val pull = Pull(sha, null, over, c)
            pushes.serve(pull) { serveRelayPull(pull, c, to, msg, arriving) }
            return
        }
        val f = held.find(sha)
        if (f == null) {
            Logger.w("pull: " + Frames.shortSha(sha) + " not available any more")
            c.sendJson(Wire.T_ABORT, Frames.shaMsg(sha).put("reason", "not available any more"))
            return
        }
        val pull = Pull(sha, f, over, c)
        pushes.serve(pull) { serveHeldPull(pull, c, msg, f) }
    }

    private fun serveHeldPull(pull: Pull, c: SecureChannel, msg: JSONObject, f: FileRef) {
        val buf = ByteArray(Wire.CHUNK)
        ChunkSource(ctx, f).use { src ->
            for (r in Ranges.of(msg.optJSONArray("ranges"), Wire.chunks(f.size)))
                for (i in r[0] until r[1]) {
                    if (pull.stopped) {
                        c.sendJson(Wire.T_ABORT, Frames.shaMsg(pull.sha).put("reason", "aborted"))
                        return
                    }
                    val len = src.read(i, buf)
                    c.sendChunk(i, buf, len)
                    CopyProgress.sent(c.peerDevice, pull.sha, len.toLong())
                }
        }
        c.sendJson(Wire.T_END, Frames.shaMsg(pull.sha))
    }

    /**
     * Streaming relay serve: forward chunks from an in-progress Partial as they arrive.
     *
     * Waits on the Partial's monitor for each chunk that has not arrived yet, with a per-chunk
     * deadline ([RELAY_CHUNK_WAIT_MS]). Every way this can fail ends in an ABORT the puller can act
     * on (ask another source, or the origin), never in a silently dropped stream: the chunk does
     * not arrive in time, the file completes without it, or it cannot be read back (the row was
     * discarded after a failed verification, or storage went away). A completed file keeps its URI
     * when it is published, so chunks are read from the same place before and after that.
     */
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun serveRelayPull(pull: Pull, c: SecureChannel, to: PeerInfo, msg: JSONObject, p: Partial) {
        val sha = pull.sha
        val n = p.n
        val buf = ByteArray(Wire.CHUNK)
        var served = 0
        for (r in Ranges.of(msg.optJSONArray("ranges"), n)) {
            for (i in r[0] until r[1]) {
                // Wait for the chunk to become available (written by the origin's push threads).
                val deadline = Clock.sinceBoot() + RELAY_CHUNK_WAIT_MS
                var timedOut = false
                var calledOffHere = false
                // Decided under the monitor, which also guards the received-chunk set: that set is
                // written by the origin's push threads, and reading it without the lock can miss a
                // chunk that has already arrived.
                val available = synchronized(p) {
                    while (!p.hasChunk(i)) {
                        // This device's own fetch was called off or gave up, so the chunk is never
                        // coming. One that finished is over as well, but then no chunk is missing.
                        if (pull.stopped || fetches[sha].let { it == null || it.partial !== p || it.calledOff != null }) {
                            calledOffHere = true
                            break
                        }
                        if (p.complete()) break // all chunks in, switch to normal read
                        val remain = deadline - Clock.sinceBoot()
                        if (remain <= 0) {
                            timedOut = true
                            break
                        }
                        (p as Object).wait(Math.min(remain, 500L)) // wake on each write via notifyAll
                    }
                    p.hasChunk(i)
                }
                // Outside the monitor on purpose. Partial.write() records every chunk under the
                // same monitor, so a send that blocks in here would stall every chunk the origin's
                // push threads are trying to store for this file, a slow reader on one relayed copy
                // holding up the download itself. Nothing below needs the lock: the decision was
                // made under it, and `calledOffHere` and `timedOut` carry it out.
                if (calledOffHere || pull.stopped) {
                    Logger.i("relay pull: " + Frames.shortSha(sha) + " was called off here, stopped serving " +
                        to.label)
                    c.sendJson(Wire.T_ABORT, Frames.shaMsg(sha).put("reason", "aborted"))
                    return
                }
                if (timedOut) {
                    Logger.w("relay pull: timed out waiting for chunk " + i + " of " + Frames.shortSha(sha))
                    c.sendJson(Wire.T_ABORT, Frames.shaMsg(sha).put("reason", "relay timeout"))
                    return
                }
                if (!available) {
                    // complete() returned true but the chunk is missing; guarded rather than assumed
                    c.sendJson(Wire.T_ABORT, Frames.shaMsg(sha).put("reason", "chunk not available"))
                    return
                }
                val len = try {
                    p.readChunk(i, buf)
                } catch (e: IOException) {
                    Logger.w("relay pull: cannot read chunk " + i + " of " + Frames.shortSha(sha) + ": " + e.message)
                    c.sendJson(Wire.T_ABORT, Frames.shaMsg(sha).put("reason", "relay source gone"))
                    return
                }
                c.sendChunk(i, buf, len)
                served++
            }
        }
        c.sendJson(Wire.T_END, Frames.shaMsg(sha))
        Logger.i("relay: streamed " + served + " chunks of " + Frames.shortSha(sha) + " to " + to.label)
    }

    private companion object {
        /**
         * How long a relayed stream waits for one chunk to reach this device. A backstop, not a
         * pace: chunks normally arrive in well under a second, and a minute of nothing means the
         * origin has gone, which the puller should hear about as an ABORT and not as silence.
         */
        private const val RELAY_CHUNK_WAIT_MS = 60_000L
    }
}
