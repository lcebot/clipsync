package io.github.lcebot.clipsync.sync

import android.content.Context
import android.net.Uri
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.files.FileTimer
import io.github.lcebot.clipsync.files.Offer
import io.github.lcebot.clipsync.files.Partial
import io.github.lcebot.clipsync.files.Ranges
import io.github.lcebot.clipsync.files.Transfer
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Frames
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.LinkConnection
import io.github.lcebot.clipsync.network.PeerInfo
import io.github.lcebot.clipsync.network.SecureChannel
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * One file on its way to this device: everything that is true of that transfer, in one place.
 *
 * It starts when the file is WANTed and is over when it leaves [Fetches], which happens exactly once,
 * either because the file is here or through `Fetches.end`. In between it is carried by any mix of
 * [streams], data connections a peer opened to push chunks, and [transfers], pulls this device
 * drives, or by nothing yet, while the peer is about to open its streams.
 *
 * The state is guarded by the monitor of the [Fetches] it belongs to. What is volatile is also read
 * outside it, by streams between two chunks above all.
 *
 * @param partial the bytes so far. One per hash for the whole device, which is why a fetch that
 *                replaces another takes it over.
 * @param offer   the OFFER that is being answered, the newest version when it was offered again
 * @param origin  the link it was WANTed over, where a re-ask and an ABORT have to go
 * @param before  the called-off fetch this one replaced, while something of that one still winds
 *                down. It writes to the same [partial], so this fetch is not over before it is.
 */
internal class Fetch(val partial: Partial, offer: Offer, origin: Link, private val before: Fetch?) {
    /**
     * How a fetch ends without the file, weakest first: a fetch called off for two reasons ends as
     * the stronger, because a source that withdrew the file says more than this device having moved on
     * from it.
     *
     * @param relayNo the reason a relay gives its waiters in RELAY_NO. Only [ABORTED] is final for
     *                them; after the others the file still exists, and a waiter walks on to another
     *                source and in the end to the origin.
     */
    internal enum class End(val relayNo: String) {
        /** Transport, storage or hash failure, the re-asks running out, or no way to carry it. */
        FAILED("failed"),

        /** This device called it off: a newer clip or offer here, or a reload. */
        SUPERSEDED("failed"),

        /** The peer it was fetched from called it off. */
        ABORTED("aborted"),
    }

    val sha: String get() = partial.sha256

    @Volatile var offer: Offer = offer
        private set

    @Volatile var origin: Link = origin
        private set

    /** Set the moment it is called off, while what carries it is still winding down. */
    @Volatile var calledOff: End? = null
        private set

    /**
     * The data connections currently pushing this file at us: counted to tell the last stream out,
     * and held so that calling the file off here can close them.
     *
     * Counted from a connection's first **CHUNK**, not from the moment it opens. A data
     * connection does not declare which way it runs, so at open time a stream a waiter opened to
     * *pull* a file we are relaying looks exactly like one pushing it at us. Counting only
     * from the first CHUNK keeps a pull stream that will never send a byte out of the count, so the
     * "last stream out" that re-asks for the file is decided only by streams that are actually
     * pushing.
     *
     * The tradeoff worth naming: a stream that has opened but not yet sent anything is not
     * counted, so a fast stream finishing first can still look like "every stream closed, file
     * incomplete". Nothing is lost when that happens: it is answered with `partial.keep()`, which only
     * flushes the chunk map, and the next chunk on another stream reopens the channel, and the window
     * is one disk read on the pushing side, between opening the stream and sending the chunk it opened
     * for. The re-ask that is armed is debounced by two seconds and looks at this set again before it
     * sends anything, so a false "last stream out" costs nothing at all.
     *
     * A connection that opens to push and dies *before* that disk read is not in here
     * either, and nothing would ever have noticed it: that is what [Fetches.streamGone] is for.
     */
    val streams: MutableSet<SecureChannel> = HashSet()

    /** The pulls of ours not wound down yet. At most one of them is not aborted. */
    val transfers: MutableSet<Transfer> = LinkedHashSet()

    /** A pull is about to start, so having nothing in [transfers] does not mean there is nothing. */
    var opening = false

    /**
     * Its source has offered it once more while a pull was moving it, so it has the file, whatever its
     * connections say meanwhile, and a pull that ends short of chunks goes again.
     */
    var offeredAgain = false

    /** Every chunk is in and the file is being verified and filed; nothing can call it off now. */
    var finishing = false

    /**
     * One re-ask timer per file at a time. Eight streams end together in the ordinary case; one timer
     * each would be eight WANTs for one file a moment later, and eight WANTs burn the whole re-ask
     * budget in one instant, so the transfer's three chances at being restarted are all spent on the
     * same stall.
     */
    var reaskArmed = false

    /**
     * Re-asks spent since it was last WANTed. A new OFFER means the peer is driving this transfer
     * again, so what stalled last time must not be held against it.
     */
    private var reasks = 0

    /** How often it was WANTed, so that a verdict reached before the newest WANT is recognised. */
    var asked = 0
        private set

    /**
     * The same file offered again. The newer version is the one that counts once the file is here: the
     * user may have copied something else in between, and then this file again.
     */
    fun renew(offer: Offer) {
        if (!offer.olderThan(this.offer)) this.offer = offer
    }

    /** It is offered again, by the same peer or another, and asked for there from here on. */
    fun wantedAgain(offer: Offer, origin: Link) {
        renew(offer)
        this.origin = origin
        offeredAgain = false
        reasks = 0
        asked++
    }

    fun callOff(how: End) {
        val had = calledOff
        calledOff = if (had == null) how else maxOf(had, how)
    }

    /** Spend one re-ask, or say that there is none left. */
    fun claimReask(limit: Int): Boolean {
        if (reasks >= limit) return false
        reasks++
        return true
    }

    /** Is a pull of ours moving it, or about to? */
    fun downloading(): Boolean = opening || transfers.any { !it.isAborted() }

    /** Does anything still carry it, winding down included? */
    fun running(): Boolean =
        opening || transfers.isNotEmpty() || streams.isNotEmpty() || before?.running() == true
}

/**
 * The files on their way to this device: one [Fetch] per hash, and every way a fetch starts, stalls
 * and ends.
 *
 * **The states of a fetch.**
 *
 * - *Live*: WANTed, and carried by streams, by a pull of ours, or by nothing while the peer opens its
 *   streams. A live fetch that runs dry with chunks missing asks again where the peer opens the
 *   streams, after a debounce and within a budget; where this device opens them, the pull has already
 *   retried itself, and the fetch ends as failed.
 * - *Called off*: by a newer clip or offer here, a reload, or an ABORT from its source. What carries
 *   it is stopped, no relay is waited on for it, and it ends once the last of that is out, at once
 *   when nothing is running. Being offered again before then replaces it with a new fetch over the
 *   same [Partial].
 * - *Finishing*: every chunk is in, whatever was called off in the meantime. It ends with the file
 *   filed, or as failed when the bytes do not match the hash.
 *
 * An ended fetch leaves its partial file on disk, and the next OFFER of the hash resumes it. A stream
 * that still turns up for it finds no transfer in progress.
 *
 * **Locking.** One monitor, this object's, guards the map and the state of every fetch in it, and it is
 * never held across a call into another class that locks, [Partial] included. The exceptions are
 * opening the partial file, which has to be a single step with looking the hash up, or two peers
 * offering the same file would each open one, and deleting an old one, which must not happen between
 * the two (see [Fetches.unlessFetching]). A decision taken outside the monitor is checked against
 * [Fetch.asked] when it is carried out, so that a WANT sent in between wins.
 */
internal class Fetches internal constructor(
    private val ctx: Context,
    private val device: DeviceState,
    private val relayWaits: RelayWaits,
    private val relayServing: RelayServing,
    private val timer: FileTimer,
    private val host: Host,
) {
    internal interface Host {
        /** The whole file is here and verified: file it, and tell whoever waits for it. */
        fun store(f: Fetch, uri: Uri)

        /** The file is filed and its fetch is over: put it to the use it was fetched for. */
        fun arrived(f: Fetch, uri: Uri)

        /** This device gave up on `sha`, for the reason its source was given. */
        fun lost(sha: String, reason: String)
    }

    /** Concurrent, so that looking a hash up needs no monitor; every change is made under it. */
    private val fetches: MutableMap<String, Fetch> = ConcurrentHashMap()

    internal operator fun get(sha: String): Fetch? = fetches[sha]

    /** The hashes being received, which retention must leave alone. */
    internal fun shas(): Set<String> = HashSet(fetches.keys)

    /**
     * Run `drop`, which deletes what is left of an earlier transfer of `sha`, unless a fetch is at work on
     * it. Under the monitor, where a fetch takes it up again, so that none does in between.
     */
    internal fun unlessFetching(sha: String, drop: () -> Unit) {
        synchronized(this) { if (fetches[sha] == null) drop() }
    }

    internal fun busy(): Boolean = !fetches.isEmpty()

    /** Is a file asked for that nothing carries yet? */
    internal fun awaited(): Boolean {
        synchronized(this) {
            return fetches.values.any { it.calledOff == null && !it.finishing && !it.running() }
        }
    }

    /** The link `sha` is fetched over, while a live fetch does. Takes no lock, because its caller holds one. */
    internal fun fetchedOver(sha: String): Link? = fetches[sha]?.takeIf { it.calledOff == null }?.origin

    /** The source of `sha` offers it once more. Is this device pulling it right now? See [Fetch.offeredAgain]. */
    internal fun offeredAgain(sha: String): Boolean {
        synchronized(this) {
            val f = fetches[sha]?.takeIf { it.downloading() } ?: return false
            f.offeredAgain = true
            return true
        }
    }

    /**
     * The partial file of `sha` while a live fetch is filling it: from its first chunk on, so that it
     * can be read from, and until its last, from which on the complete file is what counts.
     */
    internal fun arriving(sha: String): Partial? {
        val f = synchronized(this) { fetches[sha]?.takeIf { !it.finishing && it.calledOff == null } }
        return f?.partial?.takeIf { it.haveCount() > 0 && !it.complete() }
    }

    // ------------------------------------------------------------------ starting

    /** `offer` offers a file again that comes by itself, through a relay: only its version is news. */
    internal fun renew(offer: Offer) {
        synchronized(this) { fetches[offer.sha]?.renew(offer) }
    }

    /**
     * The common WANT path: prepare the partial file, send WANT for what is missing, and start the
     * data connections if this end drives.
     *
     * It stops the fetches of older clips, which nobody will need once this one is here, whichever end moves
     * them. A peer that waits for one of them through this device is told, and walks on to its next
     * source. A newer clip that is being fetched goes on beside it, since an older one can be offered late by a peer that
     * is catching this device up; which of them ends up on the clipboard is for their versions to say
     * when they are here.
     */
    internal fun want(l: Link, offer: Offer) {
        val c = l.connection()
        val sha = offer.sha
        val drives = c.drivesTransfer()
        var superseded = emptyList<CalledOff>()
        val f: Fetch? = synchronized(this) {
            superseded = markOlderLocked { it.sha != sha && !offer.olderThan(it) }
            fetchFor(l, offer)?.also { if (drives && !it.finishing) it.opening = true }
        }
        stopAll(superseded, "something newer was offered")
        if (f == null) {
            val why = "cannot open a file for it"
            c.sendJson(Wire.T_SKIP, Frames.shaMsg(sha).put("reason", why))
            refused(sha, why)
            return
        }
        val p = f.partial
        val missing = p.missing()
        if (missing.isEmpty()) {
            // Already complete on disk, so there is nothing to ask for, and the answer is whether it is here.
            timer.verify {
                val here = finish(f)
                synchronized(this) { f.opening = false }
                // Over the link it is wanted from by now, because the peer may have connected again meanwhile.
                if (here == true) f.origin.connection().sendJson(Wire.T_HAVE, Frames.shaMsg(sha))
            }
            return
        }
        try {
            c.sendJson(Wire.T_WANT, Frames.shaMsg(sha).put("ranges", Ranges.json(missing)))
        } catch (e: Exception) {
            synchronized(this) { f.opening = false }
            wound(f)
            throw e
        }
        Logger.i("offer: " + p.name + " (" + p.size + " bytes), want " +
                (if (p.haveCount() == 0) "all" else (p.n - p.haveCount()).toString() + "/" + p.n + " chunks (resume)"))
        // Only one end opens the data connections (LinkConnection.drivesTransfer). When it is not this
        // one, the WANT above is not quite the whole of our part: the peer pushes the chunks over
        // connections it opens and Serving receives them, and if those end with the
        // file still incomplete, the debounced re-ask asks for the rest.
        if (drives) pull(f, l, 0)
    }

    /**
     * The fetch an OFFER is answered with, under the monitor: the live one, now answering this offer,
     * or a new one.
     *
     * One Partial per hash for the whole device, because the file is: `files/partial/<sha>.json` is
     * the chunk map's path. Two peers offering the same file is the normal way a relayed clip
     * arrives, and two Partials would be two pending MediaStore rows, and two instances writing the
     * same chunk map over each other until whichever finalises second fails its hash check.
     *
     * @return null when no file can be opened, for example because the MediaStore insert fails when
     *         the configured folder is gone or storage is full. The failure is caught here rather than
     *         thrown, because the caller can answer SKIP and keep the link: letting it out of the
     *         control loop would tear down a working session over one undeliverable file, and the
     *         peer would learn nothing about why. The reason goes to the log; the peer gets a refusal
     *         it can act on.
     */
    private fun fetchFor(l: Link, offer: Offer): Fetch? {
        val had = fetches[offer.sha]
        if (had != null && (had.calledOff == null || had.finishing)) {
            had.wantedAgain(offer, l)
            return had
        }
        val path = device.config().relativePath
        val p: Partial = had?.partial ?: Partial.resume(ctx, offer.sha) ?: try {
            Partial.create(ctx, path, offer.name, offer.mime, offer.size, offer.sha)
        } catch (e: Exception) {
            Logger.w("cannot open a file for " + offer.name + " under " + path + ": " + e)
            return null
        }
        val f = Fetch(p, offer, l, had?.takeIf { it.running() })
        fetches[offer.sha] = f
        return f
    }

    /**
     * Pull what is missing over connections this device opens, trying again a few times.
     *
     * One at a time for one file: this one stops an earlier pull of the same file, so none is left
     * running that nobody tracks.
     */
    private fun pull(f: Fetch, l: Link, attempt: Int) {
        val t = Transfer.download(ctx, device.config(), l.connection(), f.partial,
                onFirstChunk = { offerEarly(f) },
                done = { over, complete -> pulled(f, l, over, complete, attempt) })
        val old = ArrayList<Transfer>()
        val go = synchronized(this) {
            f.opening = false
            // It may have been called off since the WANT went out.
            val wanted = f.calledOff == null && !f.finishing && fetches[f.sha] === f
            if (wanted) {
                old.addAll(f.transfers)
                f.transfers.add(t)
            }
            wanted
        }
        if (!go) {
            wound(f)
            return
        }
        for (o in old) o.abort()
        t.start()
    }

    /** The last connection of the pull `t` is closed. */
    private fun pulled(f: Fetch, l: Link, t: Transfer, complete: Boolean, attempt: Int) {
        // The number of the next try, or null when there is none.
        val next: Int? = synchronized(this) {
            f.transfers.remove(t)
            val goes = !complete && l.isOpen() && f.calledOff == null && f.transfers.isEmpty() && fetches[f.sha] === f
            val n = when {
                !goes -> null
                f.offeredAgain -> 0
                !t.isAborted() && attempt < DOWNLOAD_RETRIES -> attempt + 1
                else -> null
            }
            if (n != null) {
                f.offeredAgain = false
                f.opening = true
            }
            n
        }
        if (next == null) {
            wound(f)
            return
        }
        Logger.i("retrying " + f.partial + " (" + next + "/" + DOWNLOAD_RETRIES + ")")
        pull(f, l, next)
    }

    // ---------------------------------------------- inbound data connections: a peer pushes to us

    /**
     * The first chunk of a stream a peer opened: it is one of the streams that carry `sha`.
     *
     * Asked at the first chunk rather than when the connection opened: the peer may open its streams a
     * moment before our WANT path has a fetch for them, and by the first chunk there always is one.
     *
     * @throws IOException when the file is not being fetched, or this device has called it off
     */
    internal fun join(sha: String, c: SecureChannel): Fetch {
        synchronized(this) {
            val f = fetches[sha]
            if (f == null || f.finishing) throw IOException("no transfer in progress for " + Frames.shortSha(sha))
            if (f.calledOff != null) throw IOException("transfer of " + Frames.shortSha(sha) + " called off")
            f.streams.add(c)
            return f
        }
    }

    /** One chunk of `f` a peer pushed. */
    internal fun write(f: Fetch, idx: Int, payload: ByteArray, off: Int, len: Int) {
        // claimFirstChunk, not "haveCount() == 0": the test and the flag are one operation, so the
        // early OFFER below goes out once however many streams reach their first write together. Same
        // rule, same method, as the pull side (Transfer.pull's chunk callback).
        val first = f.partial.claimFirstChunk()
        f.partial.write(idx, payload, off, len)
        if (first) offerEarly(f)
    }

    /** The first chunk is here: the peers waiting on us to relay this file can start pulling it. */
    private fun offerEarly(f: Fetch) {
        if (relayServing.relaying(f.sha)) relayServing.earlyOfferToWaiters(f.sha, f.partial)
    }

    /** A stream that pushed chunks of `f` ended, cleanly or not. */
    internal fun leave(f: Fetch, c: SecureChannel) {
        synchronized(this) { f.streams.remove(c) }
        wound(f)
    }

    /**
     * A data connection we accepted closed without ever having pushed a chunk, and without ever
     * having said it was pulling.
     *
     * Counting a push stream at its first CHUNK rather than at open is right, because until a frame
     * arrives, a pusher and a relay waiter's puller are indistinguishable, but it means a connection
     * that opens *to push* and dies before its first byte is counted by nobody, so [leave] never runs
     * and the one thing that restarts a stalled transfer is never armed. This method covers exactly
     * that case: if all the streams for a file fail that way (a peer whose storage read fails, a link
     * that drops the moment it is used), this is what still arms the re-ask instead of leaving the
     * file waiting for the peer's next OFFER.
     *
     * Deliberately **not** counted into [Fetch.streams]: this connection pushed nothing, and
     * putting it into the count is the exact bug the late counting exists to avoid. All it does is
     * arm the same debounced re-ask, which re-checks everything before it sends anything.
     *
     * A connection that died before saying anything at all is ambiguous by construction, and this
     * resolves it by re-asking: a stray WANT to a peer that is already pushing costs one log line,
     * while not asking costs the transfer.
     */
    internal fun streamGone(sha: String, from: PeerInfo) {
        val f = synchronized(this) {
            fetches[sha]?.takeIf { !it.running() && !it.finishing && it.calledOff == null }
        }
        if (f == null || f.partial.complete()) return
        Logger.i(from.label + " opened a data connection for " + Frames.shortSha(sha) +
                " and closed it before the first chunk; re-asking")
        f.partial.keep()
        scheduleReask(f)
    }

    // ------------------------------------------------------------------ running dry

    /** Something that carried `f` is out: the file may be complete now, or have nothing left to move it. */
    private fun wound(f: Fetch) {
        // The fetch in the map, which may have replaced `f` and then speaks for the partial file.
        val now = fetches[f.sha] ?: return
        if (now.partial !== f.partial) return
        if (now.partial.complete()) {
            finish(now)
            return
        }
        // The count of WANTs this verdict is based on, or null when it is too early for one.
        val asked: Int? = synchronized(this) {
            if (now.running() || now.finishing) return
            if (now === f || now.calledOff != null) now.asked else null
        }
        if (asked == null) {
            // One that replaced `f` may be waiting for its first stream, or may have run dry while `f`
            // was still winding down and could reach no verdict for it. The debounce tells them apart.
            scheduleReask(now)
            return
        }
        if (now.calledOff != null || now.origin.connection().drivesTransfer()) {
            end(now, Fetch.End.FAILED, asked)
            return
        }
        // Whatever arrived stays on disk. A peer's next OFFER would eventually resume it, but that
        // OFFER may be a long way off, so it is only the backstop: the debounced re-ask asks for the
        // missing chunks directly, and the OFFER still resumes whatever the re-ask could not finish.
        now.partial.keep()
        scheduleReask(now)
    }

    /**
     * Arm the debounced re-ask for this file, at most one timer per fetch.
     */
    private fun scheduleReask(f: Fetch) {
        synchronized(this) {
            if (f.reaskArmed) return
            f.reaskArmed = true
        }
        if (timer.schedule(REASK_DEBOUNCE_MS) { reask(f) }) return
        synchronized(this) { f.reaskArmed = false }
    }

    /**
     * The debounce has elapsed: ask the peer again for what is still missing, if it is still worth
     * asking.
     *
     * Everything is read here rather than captured two seconds ago, because two seconds is
     * long enough for the transfer to have finished, been aborted, been superseded by a newer offer
     * or simply resumed on streams the peer opened in the meantime. Past the first check, every
     * return that does not send a WANT ends the fetch.
     */
    private fun reask(f: Fetch) {
        val asked = synchronized(this) {
            // Released first thing, so a stream that ends while this one is deciding can arm the next
            // timer rather than being swallowed by a flag that outlives its timer.
            f.reaskArmed = false
            if (fetches[f.sha] !== f || f.running() || f.finishing) return
            f.asked
        }
        val p = f.partial
        if (p.complete()) {
            timer.verify { finish(f) }
            return
        }
        val l = f.origin
        val c = l.connection()
        if (f.calledOff != null || !l.isOpen()) {
            Logger.i(p.name + " incomplete; kept for resume")
            end(f, Fetch.End.FAILED, asked)
            return
        }
        // WANT is our lever only where the peer opens the data connections; where this device does, a
        // pull that ran out of retries has nothing more to try.
        if (c.drivesTransfer()) {
            end(f, Fetch.End.FAILED, asked)
            return
        }
        if (!synchronized(this) { f.claimReask(WANT_RETRIES) }) {
            Logger.i(p.name + " incomplete; out of re-asks, kept for resume")
            end(f, Fetch.End.FAILED, asked)
            return
        }
        val missing = p.missing()
        var n = 0
        for (r in missing) n += r[1] - r[0]
        Logger.i(p.name + " incomplete, asking " + c.peerInfo.label + " again for " + n + " chunk(s)")
        try {
            c.sendJson(Wire.T_WANT, Frames.shaMsg(f.sha).put("ranges", Ranges.json(missing)))
        } catch (e: Exception) {
            Logger.i("re-ask for " + Frames.shortSha(f.sha) + " failed: " + e)
            end(f, Fetch.End.FAILED, asked)
        }
    }

    // ------------------------------------------------------------------ ending

    /** Finish `sha` if every chunk of it is here and only the last step is missing. */
    internal fun finishIfComplete(sha: String) {
        val f = fetches[sha] ?: return
        if (f.partial.complete()) timer.verify { finish(f) }
    }

    /**
     * Every chunk is here: verify the file, file it, and put it to use. Whoever sees the last chunk
     * first does it, and only one does.
     *
     * The fetch stays in the map until the file is filed, so that an OFFER arriving while a large file
     * is being hashed finds either the fetch or the file, and never opens a second partial file.
     *
     * @return whether the file is here, or null when that is another thread's to say, or the fetch is over.
     *         A peer must not be told of the file then: the check can still fail, and the peer would not offer
     *         the file again. The originator hears of it as the file is filed.
     */
    private fun finish(f: Fetch): Boolean? {
        synchronized(this) {
            if (f.finishing || fetches[f.sha] !== f) return null
            f.finishing = true
        }
        val uri: Uri = try {
            f.partial.finalizeFile().also { host.store(f, it) }
        } catch (e: Exception) {
            Logger.w("receive file failed: " + e.message)
            synchronized(this) { fetches.remove(f.sha, f) }
            without(f, f.calledOff ?: Fetch.End.FAILED)
            return false
        }
        relayWaits.stopWaiting(f.sha)
        synchronized(this) { fetches.remove(f.sha, f) }
        try {
            host.arrived(f, uri)
        } catch (e: Exception) {
            Logger.w("received " + f.partial.name + ", but could not use it: " + e)
        }
        return true
    }

    /**
     * `f` is over without the file, and nothing of this device's own will try again: the one place a
     * fetch ends that way while it could still have gone on, and where the relay waiters hear of it,
     * once, with the reason that decides whether they may still fetch the file from elsewhere. A
     * call-off noted while it was winding down outranks `how`.
     *
     * Does nothing while something still carries the file, or once it was WANTed again after the caller
     * looked at it, see [Fetch.asked].
     */
    private fun end(f: Fetch, how: Fetch.End, asked: Int) {
        // Before it leaves the map, after which the next OFFER opens the partial file anew from disk.
        f.partial.keep()
        synchronized(this) {
            if (f.running() || f.finishing || f.asked != asked) return
            if (!fetches.remove(f.sha, f)) return
        }
        without(f, maxOf(f.calledOff ?: how, how))
    }

    /**
     * `f` ended without the file: tell the peers that wait for this device to relay it. When it failed
     * while coming from a relay, tell the wait this device has on that one, which nothing else would move
     * on. When it failed otherwise, its source is told, which cannot know that nothing more is asked of it
     * and would count the file as on its way.
     */
    private fun without(f: Fetch, how: Fetch.End) {
        relayServing.fetchEnded(f.sha, how)
        if (how != Fetch.End.FAILED) return
        if (relayWaits.isWaiting(f.sha)) {
            relayWaits.legStopped(f.sha, f.origin)
            return
        }
        // When the link is what failed, its end tells the peer, which offers the file again over the next one.
        if (!f.origin.isOpen()) return
        val why = "it could not be received"
        Frames.skip(f.origin, f.sha, why)
        host.lost(f.sha, why)
    }

    /**
     * This device will not fetch `sha` at all: over every limit, or nowhere to put it. The relay
     * waiters are told, and no relay is waited on for it, which its origin is told, unless it is already coming from elsewhere.
     */
    internal fun refused(sha: String, reason: String) {
        if (fetches[sha] != null) return
        val origin = relayWaits.originOf(sha)
        relayWaits.stopWaiting(sha)
        if (origin != null) Frames.skip(origin, sha, reason)
        relayServing.fetchEnded(sha, Fetch.End.FAILED)
        host.lost(sha, reason)
    }

    /**
     * The source of `sha` called it off. Whatever of ours still fetches it stops, over whichever
     * link it runs, because a relay can no more bring a withdrawn file than its origin can. Without a
     * fetch there may still be relay waiters, who are told all the same.
     */
    internal fun sourceAborted(sha: String) {
        val f = fetches[sha]
        if (f == null) relayServing.fetchEnded(sha, Fetch.End.ABORTED)
        else if (callOff(f, Fetch.End.ABORTED)) Logger.i("the source of " + f.partial.name + " called it off")
    }

    /**
     * One peer stopped passing `sha` on to us, which says nothing about whether the file still exists:
     * only the pull over its link stops, and the fetch goes on where it can.
     */
    internal fun stopOver(sha: String, c: LinkConnection) {
        val f = fetches[sha] ?: return
        val cut = synchronized(this) { f.transfers.filter { !it.isAborted() && it.route() === c } }
        for (t in cut) {
            t.abort()
            Logger.i("peer aborted download of " + f.partial.name)
        }
    }

    /**
     * Call `f` off: nothing of it moves from here on, and it ends when the last of it is out, at once
     * when nothing is running.
     *
     * Its streams are closed, so their reads fail now rather than once the pusher has heard; the mark
     * stops any that is between two reads.
     *
     * @return false when it cannot be: every chunk is in, or it is over
     */
    private fun callOff(f: Fetch, how: Fetch.End): Boolean {
        stop(synchronized(this) { markLocked(f, how) } ?: return false)
        return true
    }

    /** A fetch marked as called off, with what carried it at that moment. */
    private class CalledOff(val f: Fetch, val how: Fetch.End, val asked: Int, val pulls: List<Transfer>,
                            val streams: List<SecureChannel>)

    /** The half of [callOff] that needs the monitor, which the caller holds. Null when it cannot be called off. */
    private fun markLocked(f: Fetch, how: Fetch.End): CalledOff? {
        if (f.finishing || fetches[f.sha] !== f) return null
        f.callOff(how)
        return CalledOff(f, how, f.asked, ArrayList(f.transfers), ArrayList(f.streams))
    }

    /** [markLocked] for every fetch whose offer `older` picks. */
    private fun markOlderLocked(older: (Offer) -> Boolean): List<CalledOff> =
        fetches.values.filter { it.calledOff == null && older(it.offer) }
            .mapNotNull { markLocked(it, Fetch.End.SUPERSEDED) }

    /** Stop the fetches that `older` picks by their offers: a newer clip is here. */
    internal fun stopOlder(reason: String, older: (Offer) -> Boolean) {
        stopAll(synchronized(this) { markOlderLocked(older) }, reason)
    }

    private fun stopAll(superseded: List<CalledOff>, reason: String) {
        for (gone in superseded) {
            val origin = relayWaits.originOf(gone.f.sha)
            stop(gone)
            sayStopped(gone.f, origin, reason)
        }
    }

    /** The other half, without the monitor. */
    private fun stop(gone: CalledOff) {
        relayWaits.stopWaiting(gone.f.sha)
        for (t in gone.pulls) t.abort()
        for (s in gone.streams) s.close()
        end(gone.f, gone.how, gone.asked)
    }

    /**
     * Call off every fetch and tell the peers they were WANTed from.
     *
     * @param except hashes to leave alone: the files of the clip that is causing the abort, in the
     *               case where the new clip *is* the file already moving.
     */
    internal fun abort(reason: String, except: Set<String>) {
        for (f in fetches.values) {
            if (f.sha in except || f.calledOff != null) continue
            val origin = relayWaits.originOf(f.sha)
            if (!callOff(f, Fetch.End.SUPERSEDED)) continue
            Logger.i("aborting download of " + f.partial.name + ": " + reason)
            sayStopped(f, origin, reason)
        }
    }

    /**
     * Tell the source of `f` that this device called it off, or it would count the file as on its way. When
     * that is a relay, so does `origin`, which offered the file.
     */
    private fun sayStopped(f: Fetch, origin: Link?, reason: String) {
        try {
            f.origin.connection().sendJson(Wire.T_ABORT, Frames.shaMsg(f.sha).put("reason", reason))
        } catch (ignored: Exception) {
            // The link is gone, and its end tells the peer.
        }
        if (origin != null && origin.peerDevice() != f.origin.peerDevice()) Frames.skip(origin, f.sha, reason)
    }

    /**
     * `l` has ended. A pull of ours that rode it stops, and only that one, because with several links
     * a closing one must not abort a transfer another is running. A file asked for over it that nothing
     * carries has nothing left to end it, so the re-ask runs, finds the link gone and ends the fetch,
     * unless the peer has offered the file over another link by then.
     */
    internal fun linkGone(l: Link) {
        val c = l.connection()
        val cut = ArrayList<Pair<Transfer, Partial>>()
        val idle = ArrayList<Fetch>()
        synchronized(this) {
            for (f in fetches.values) {
                for (t in f.transfers) if (t.route() === c) cut.add(Pair(t, f.partial))
                if (f.origin === l && !f.running() && !f.finishing) idle.add(f)
            }
        }
        for ((t, partial) in cut) {
            t.abort()
            partial.keep()
        }
        for (f in idle) scheduleReask(f)
    }

    internal companion object {
        private const val DOWNLOAD_RETRIES = 3

        /**
         * How often this device re-asks a peer for the chunks it is still missing, per OFFER.
         *
         * Same name and same value as Python's `WANT_RETRIES`, and it has to be: the budget is
         * per receiver, so a phone that gave itself more tries than the PC would simply be the noisier
         * of the two ends of the same protocol. Spent through [Fetch.claimReask].
         */
        private const val WANT_RETRIES = 3

        /**
         * How long a re-ask waits before it goes out, the same as the PC's, to the millisecond.
         *
         * The debounce is the reason the ordinary case produces no WANT at all: eight streams carry
         * one file, one of them finishes its stripe early, and for a moment it looks like "every stream
         * is out and the file is incomplete". Two seconds later the peer has opened the rest and
         * [reask] sees a busy transfer and says nothing.
         */
        private const val REASK_DEBOUNCE_MS: Long = 2000
    }
}
