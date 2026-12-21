package io.github.lcebot.clipsync

import android.content.Context
import android.net.Uri

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Everything about moving a file between this device and its peers.
 *
 * The protocol it implements, in one paragraph: a file is announced by **hash**
 * (OFFER), never by sending it. The receiver answers HAVE if it already holds those bytes, SKIP if
 * it will not take them, or WANT with the chunk ranges it is missing, which is what makes a
 * transfer resumable, because "missing" is read from a chunk map on disk and survives a dropped
 * link, a reboot and an ABORT. The bytes then cross on separate data connections, several in
 * parallel, opened by exactly one of the two ends, and the transfer finishes with END or ABORT.
 *
 * What lives here is therefore: the two small registries of what can still be served
 * (`offered`, `sent`), the one of what is being received (`partials`), the streams
 * pushing at us (`pushing`), the headers files arrived with (`inboundOffers`),
 * the at-most-one-each-way transfer slots, and the three server-side loops: serving a pull, serving
 * a relayed pull, and receiving a push. It also owns the debounced re-ask ([scheduleReask]),
 * which is what stops a peer-driven download that ran out of streams from waiting for the peer's
 * next OFFER. It also owns [RelayCoordinator], because a relay is a file transfer seen from
 * one side.
 *
 * **What it does not do.** It never reads or writes the system clipboard and never decides
 * what this device "holds": a file that finishes downloading is handed to [ClipboardBridge],
 * which decides whether it is news. It does not know about dialling, back-off or status. It does not
 * own the peer map; it asks [Host] for links, so that "which peers exist" has one answer in
 * one place.
 *
 * **Locking.** It does *not* take the device lock, and that is the whole point of
 * routing every clip-state question through [ClipboardBridge] (`isEcho`,
 * `adoptFile`, `requeue`, `seen`): those methods take the lock themselves, so the
 * one invariant that spans the two classes, that "what this device holds" is consistent with "what it
 * last put on the clipboard", is enforced by one monitor rather than by two that have to be
 * taken in the right order. Inside here, each registry keeps its own monitor
 * (`offered` and `sent` share one, `inboundOffers` and `partials` have their
 * own) and the transfer slots are atomics; no two of them are ever held at once.
 */
internal class FileExchange internal constructor(
    private val ctx: Context,
    private val cache: FileCache,
    private val clip: ClipboardBridge,
    private val host: Host,
) : RelayCoordinator.Host {

    /** What the file exchange needs from the device. */
    internal interface Host {
        fun config(): Config

        /** Every live link. */
        fun links(): Iterable<Link>

        /** The live link to one peer session, or null. */
        fun linkTo(peerSession: String?): Link?

        /** Direct ∪ indirect peer sessions: the `to` set an OFFER header carries. */
        fun knownPeerSessions(): Set<String>

        /** The limit of `via`'s link to `to`, from `via`'s roster, or null when it has no such link. */
        fun leg(via: String, to: String): Long?

        /**
         * A peer that could fetch a file of `size` from this device and pass it on to the peer at
         * `l`, which its own link cannot carry: its session, null when there is none, or "" when `l`'s
         * peer has not said who it reaches yet and nobody can tell.
         */
        fun relayRoute(l: Link, size: Long): String?
    }

    override fun leg(via: String, to: String): Long? {
        return host.leg(via, to)
    }

    override fun skipOverLimit(l: Link, sha: String, name: String, size: Long) {
        val c = l.connection()
        val limit = limitFor(config(), c)
        val why = size.toString() + " bytes > " + limit + " (" + (if (c.lanPeer) "LAN" else "internet") + " limit)"
        c.sendJson(Connection.T_SKIP, Frames.shaMsg(sha).put("reason", why))
        Logger.i("offer: $name skipped, $why, and no relay can take it")
        end(sha)
    }

    /**
     * May a clip of `size` go to the peer at `l` at all: within the link's limit, lifted limits, or
     * through a relay. With nothing known about the peer's own links, it goes, and the peer's SKIP
     * says if it should not have.
     */
    internal fun reaches(l: Link, size: Long, waived: Boolean): Boolean {
        if (waived || size <= limitFor(config(), l.connection())) return true
        val via = host.relayRoute(l, size) ?: return false
        if (via.isNotEmpty()) Logger.i("over the limit on the link to " + l.connection().peerLabel +
                ", which " + Node.shortId(via) + " can relay")
        return true
    }

    private val relay: RelayCoordinator

    internal fun relay(): RelayCoordinator {
        return relay
    }

    override fun config(): Config {
        return host.config()
    }

    override fun links(): Iterable<Link> {
        return host.links()
    }

    override fun linkTo(peerSession: String?): Link? {
        return host.linkTo(peerSession)
    }

    // ---- files: an OFFER (hash) is answered with WANT {ranges}, HAVE, or SKIP, then chunks flow over
    // parallel data connections ----
    /** Files we have offered and may be asked for (bounded; nothing is held in memory, only URIs). */
    private val offered = java.util.LinkedHashMap<String, Files.Ref>()

    /** Files fully uploaded recently; a late re-WANT (lost stream on the PC side) is served from here. */
    private val sent = java.util.LinkedHashMap<String, Files.Ref>()

    /**
     * The OFFER header a file arrived with, kept until the file is complete.
     *
     * It carries the two facts forwarding needs and nothing else has: who already has this file
     * (`to`), and whether it had already been passed on once (`forwarded`). The download
     * that answers an OFFER finishes minutes later and on another thread, so the frame cannot simply
     * be read at that point. Bounded like `offered`, for the same reason.
     */
    private val inboundOffers = java.util.LinkedHashMap<String, JSONObject>()

    /**
     * The group each file of an outgoing group was offered in, by member hash. It is what lets two
     * peers fetching the same group queue behind each other instead of each aborting the other's
     * upload, and what puts a whole group back in the pending slot when one of its uploads dies.
     */
    private val outGroups = java.util.LinkedHashMap<String, Files.Group>()

    /** WANTs for members of the group being uploaded, waiting for the upload slot. */
    private val queued = java.util.ArrayDeque<Pair<Connection, JSONObject>>()

    // A group of files is several entries at once, and every one of them has to stay answerable
    // until each peer has fetched it, so the bound is sized for groups rather than for one file.
    override fun rememberOffered(sha: String, f: Files.Ref) {
        synchronized(offered) {
            offered[sha] = f
            while (offered.size > OFFER_MEMORY) offered.remove(offered.keys.iterator().next())
        }
    }

    override fun inboundOffer(sha: String): JSONObject? {
        synchronized(inboundOffers) { inboundOffers[sha]?.let { return it } }
        // A file of a group arrives without an entry of its own there; its header is the group's.
        synchronized(groups) {
            val g = groups[memberGroup[sha] ?: return null] ?: return null
            return g.members.values.firstOrNull { it.optString("sha256") == sha }
        }
    }

    override fun cached(sha: String): Boolean {
        return cache.get(sha) != null
    }

    override fun partial(sha: String): Files.Partial? {
        return partials[sha]
    }

    /**
     * The transfers in flight: at most one each way for the whole device.
     *
     * Atomic references, and installed with `getAndSet`, because with several peers "at most one"
     * is not enforced by anything else. Two dialer threads can reach `onWant` for different
     * peers at the same moment, both pass a plain null-check, and both assign: the loser's eight
     * worker threads keep pushing bytes at a peer nobody is tracking, its completion callback never
     * matches, and neither `stopTransfersOn` nor `abortAll` can see it to stop it. A
     * volatile field makes that race visible; it does not make it safe.
     */
    private val upload = AtomicReference<Transfer?>()
    private val download = AtomicReference<Transfer?>()

    // ------------------------------------------------------------------ sending a file

    /**
     * Announce one file on one link: the file half of "put this clip on that peer".
     *
     * Two-step: the hash goes out first and the bytes only follow if the peer answers WANT. A
     * file over this link's limit is not announced at all, and is deliberately **not** marked as
     * sent: marking it would make a peer's own copy of the same file look like our echo and be
     * ignored.
     */
    internal fun offer(link: Link, f: Files.Ref, ts: Long = 0) {
        val c = link.connection()
        if (SharedFiles.isGone(ctx, f.uri)) {
            Logger.i("not offering " + f + " to " + c.peerLabel + ": its copy was cleared from the cache")
            return
        }
        if (!reaches(link, f.size, f.limitWaived)) {
            Logger.i("not offering " + f + " to " + c.peerLabel + ": over the " + (if (c.lanPeer) "LAN" else "internet") +
                    " limit (" + limitFor(config(), c) / (1024 * 1024) + " MB), and no relay can take it")
            return
        }
        clip.markSent(f.sha256)
        rememberOffered(f.sha256, f)
        val now = System.currentTimeMillis()
        c.sendJson(Connection.T_OFFER, offerHeader(f.name, f.mime, f.size, f.sha256, now, ts,
                Node.session(), host.knownPeerSessions(), forwarded = false, waived = f.limitWaived))
        Logger.i("offered local file to remote: $f")
    }

    /**
     * Announce a group of files on one link: every member at once, under one seq. The receiver
     * fetches them one at a time, in order, itself, so the offers only have to tell it what the
     * group holds. The limit is the group's total, and the group goes whole or not at all.
     */
    internal fun offerGroup(link: Link, g: Files.Group, ts: Long = 0) {
        clip.markSent(g.sha256)
        val now = System.currentTimeMillis()
        offerGroup(link, g, false, now, ts, Node.session(), host.knownPeerSessions())
    }

    private fun offerGroup(link: Link, g: Files.Group, forwarded: Boolean, seq: Long, ts: Long, fromSession: String,
                           to: Collection<String>) {
        val c = link.connection()
        if (g.members.any { SharedFiles.isGone(ctx, it.uri) }) {
            Logger.i("not offering " + g + " to " + c.peerLabel + ": its copies were cleared from the cache")
            return
        }
        if (!reaches(link, g.size, g.limitWaived)) {
            Logger.i("not offering " + g + " to " + c.peerLabel + ": over the " + (if (c.lanPeer) "LAN" else "internet") +
                    " limit (" + limitFor(config(), c) / (1024 * 1024) + " MB), and no relay can take it")
            return
        }
        synchronized(offered) {
            for (m in g.members) outGroups[m.sha256] = g
            while (outGroups.size > OFFER_MEMORY) outGroups.remove(outGroups.keys.iterator().next())
        }
        for ((i, m) in g.members.withIndex()) {
            rememberOffered(m.sha256, m)
            c.sendJson(Connection.T_OFFER, offerHeader(m.name, m.mime, m.size, m.sha256, seq, ts, fromSession, to,
                    forwarded, g.limitWaived, g, i))
        }
        Logger.i("offered " + g + " to " + c.peerLabel + (if (forwarded) " (forwarded)" else ""))
    }

    // ------------------------------------------------------------------ receiving a file

    /**
     * A peer offers a file: re-use our cached copy (HAVE), refuse (SKIP), let a better-placed LAN
     * peer fetch it for us, or ask for the chunks we miss (WANT) and pull them.
     */
    internal fun onOffer(l: Link, hdr: JSONObject) {
        // The file's version arrives in the sender's clock and is read into this device's here,
        // once, through the link that delivered it, as a CLIP's ts is. Every later reader of this
        // header (adopting the file, forwarding it, relaying it) then sees this device's clock, so
        // a forward or a relay re-normalises the version for the next hop simply by passing it on.
        // A ts of 0 means the sender gave none, and stays 0.
        val ts = hdr.optLong("ts", 0)
        if (ts > 0) hdr.put("ts", ts - l.clockOffset)
        if (hdr.optString("bundle").isNotEmpty()) {
            onGroupOffer(l, hdr)
            return
        }
        val cfg = config()
        val c = l.connection()
        val sha = hdr.optString("sha256")
        val name = safeName(hdr.optString("name", "clip"))
        val size = hdr.optLong("size", -1)
        val seq = hdr.optLong("seq", 0)
        // A file's place in the seen-set, keyed by the sender's seq the way a clip is keyed by its
        // ts. An OFFER that has already been dealt with is dropped outright: not answered, not
        // written to the clipboard, not passed on, which is what stops a device coming back from a
        // week offline and re-offering last week's file into a network that has moved on.
        //
        // The relay we asked is the exception: its OFFER carries the originator's seq and from, so it
        // has the very key the originator's OFFER put there, and is the answer we are waiting for.
        val fromRelay = relay.isFromRelay(l, sha)
        if (!fromRelay && clip.seen(seq, hdr.optString("from", ""), sha)) {
            Logger.i("offer: $name already seen, ignored")
            return
        }
        if (hdr.optBoolean("forwarded", false))
            Logger.i("offer: $name (forwarded)")
        // Remembered because the decision it feeds, whether to pass this file on and to whom,
        // is taken much later, in finishDownload, by which time the frame that carried it is gone.
        synchronized(inboundOffers) {
            inboundOffers[sha] = hdr
            while (inboundOffers.size > 8) inboundOffers.remove(inboundOffers.keys.iterator().next())
        }
        // the cursor only advances once we actually have the file (HAVE / SKIP / download done), so
        // that after a dropped connection the peer's catch-up OFFER triggers the resume
        if (clip.isEcho(sha)) {
            c.sendJson(Connection.T_HAVE, Frames.shaMsg(sha))
            return
        }
        val cached: Uri? = cache.get(sha)
        if (cached != null) {
            c.sendJson(Connection.T_HAVE, Frames.shaMsg(sha))
            clip.noteCached(sha, cached)
            // Deliberately NOT put on the clipboard. "We already have these bytes" is not "the user
            // just copied them": an offer can arrive long after the fact, from a peer reconnecting and
            // catching up, or a file coming back round a network that is not a tree, and writing
            // it here would overwrite whatever the user copied since. That is the flip-flop the
            // forwarded flag and the seen-set exist to stop, and it would walk straight past both,
            // because this branch returns before either is consulted. HAVE + touch is the whole of
            // what the peer needs. Python does the same (clipsync.py, on_offer's cache-hit arm).
            Logger.i("offer: $name already cached, re-used $cached")
            cache.prune(cfg.keepHours, cfg.keepMaxBytes, cached, inFlight())
            return
        }
        val waived = hdr.optBoolean("limit_waived", false)
        if (size < 0) {
            c.sendJson(Connection.T_SKIP, Frames.shaMsg(sha).put("reason", "no size"))
            return
        }
        if (size > limitFor(cfg, c) && waived)
            Logger.i("offer: $name ($size bytes) is over the limit, which its sender lifted for it")
        // A single file from this peer replaces any group it was still giving us.
        dropGroups(l)
        if (fromRelay) {
            // The relay we asked: WANT it from there. Its size was checked against our link to it
            // when it was chosen.
            val d = download.get()
            if (!relay.relayAnswered(sha) && d != null && d.sha256 == sha && !d.isAborted()) {
                Logger.i("offer: " + name + " from relay " + Node.shortId(l.peerSession()) + ", already on its way")
                return
            }
            // Offered again with nothing arriving: a relay that drives the link holds a WANT for a
            // file it is still receiving, and offers it again once it has it.
            Logger.i("offer: " + name + " from relay " + Node.shortId(l.peerSession()) + ", want directly")
            wantFromPeer(l, sha, name, hdr, size)
            return
        }
        fetch(l, sha, name, hdr, size, waived)
    }

    /**
     * Get one offered file: from the origin, or through the relay the election names, or refuse it
     * when it is over every link that could carry it. `size` is what the limits are checked
     * against, a group's total for one of its files.
     *
     * Relay election: an OFFER from outside the LAN that carries a recipient list is one several
     * nodes here are about to pull separately. Every node computes the same priority order over the
     * nodes that can carry the file, the best-placed one pulls from the origin and the rest ask it
     * to pass the file on; a RELAY_ASK going out is the whole of our part until the relay offers it
     * back to us.
     */
    private fun fetch(l: Link, sha: String, name: String, hdr: JSONObject, size: Long, waived: Boolean) {
        when (relay.route(l, sha, hdr, size, waived)) {
            RelayCoordinator.Route.RELAY -> Unit
            RelayCoordinator.Route.SKIP -> skipOverLimit(l, sha, name, size)
            RelayCoordinator.Route.DIRECT ->
                wantFromPeer(l, sha, name, hdr, hdr.optLong("size", -1))
        }
    }

    /** The common WANT path: prepare a Partial, send WANT, start data connections if we drive. */
    override fun wantFromPeer(l: Link, sha: String, name: String, hdr: JSONObject, size: Long) {
        val c = l.connection()
        // a newer offer supersedes a download still running (the peer already stopped serving it)
        val d = download.get()
        if (d != null && d.sha256 != sha) {
            callOff(d.sha256, FetchEnd.SUPERSEDED)    // first, so its Done callback ends it as superseded
            d.abort()
            d.partial?.keep()
        }
        clearAbort(sha)                // this hash is being transferred again, whatever happened before
        // One Partial per hash for the whole device, from a registry rather than from the disk.
        // Two peers offering the same file is the normal way a relayed clip arrives, and both would
        // otherwise create their own: two pending MediaStore rows, and two instances writing the same
        // chunk map over each other until whichever finalises second fails its hash check.
        val p = partialFor(sha, name, hdr.optString("mime", "application/octet-stream"), size)
        if (p == null) {
            c.sendJson(Connection.T_SKIP, Frames.shaMsg(sha).put("reason", "cannot open a file for it"))
            end(sha)
            return
        }
        p.ts = hdr.optLong("ts", 0)
        val missing = p.missing()
        if (missing.isEmpty()) {
            // Already complete on disk, so ask for nothing. An empty range list means "everything" to
            // the peer, so sending it would re-stream the whole file to be discarded chunk by chunk.
            finishDownload(l, p)
            c.sendJson(Connection.T_HAVE, Frames.shaMsg(sha))
            return
        }
        // Where a re-ask for this file goes, and a fresh budget of them: a new OFFER means the peer
        // is driving this transfer again, so the three it may already have spent stalling last time
        // must not be held against it. Both mirror _want_from_peer (pt.origin / pt.retries = 0).
        wantOrigin[sha] = l
        p.resetReasks()
        c.sendJson(Connection.T_WANT, Frames.shaMsg(sha).put("ranges", rangesJson(missing)))
        Logger.i("offer: " + name + " (" + size + " bytes), want " +
                (if (p.haveCount() == 0) "all" else (p.n - p.haveCount()).toString() + "/" + p.n + " chunks (resume)"))
        // Only one end opens the data connections (Connection.drivesTransfer). When it is not this
        // one, the WANT above is not quite the whole of our part: the peer pushes the chunks over
        // connections it opens and serveData() receives them, and if those end with the file still
        // incomplete, the debounced re-ask (scheduleReask) asks for the rest.
        if (c.drivesTransfer()) startDownload(l, p, 0)
    }

    /**
     * The one [Files.Partial] for this hash, created on first sight and shared after.
     *
     * Keyed by hash because the file is: `files/partial/<sha>.json` is the chunk
     * map's path, so two instances for one hash would be two writers of one file. With several
     * peers offering the same file, that is the common case.
     */
    private val partials: MutableMap<String, Files.Partial> = ConcurrentHashMap()

    /**
     * The link a file was WANTed over: where a re-ask has to go.
     *
     * Python keeps this as `Partial.origin`; here it is a map beside the Partials instead,
     * because [Files.Partial] lives in the storage layer and knows about MediaStore rows and
     * chunk maps, not about [Link]s. Same fact, same lifetime (set when the WANT goes out,
     * dropped when the file lands), different shelf.
     *
     * Overwritten rather than merged when a second peer offers the same hash, which is right: the
     * newest offer is the one whose peer is actually sending, and a WANT to a peer that has moved on
     * is a frame that will be answered with ABORT at best.
     */
    private val wantOrigin: MutableMap<String, Link> = ConcurrentHashMap()

    override fun wantedOver(sha: String, l: Link): Boolean = wantOrigin[sha] === l

    /**
     * [l] has ended. A fetch asked over it with no stream running has nothing left to end it, so the
     * re-ask runs now; it finds the link gone and tells this device's relay waiters.
     */
    internal fun fetchLinkGone(l: Link) {
        for ((sha, o) in wantOrigin) {
            if (o !== l || pushing.containsKey(sha) || !relay.hasWaiters(sha)) continue
            partials[sha]?.let { p -> if (!p.isFinalized()) scheduleReask(p) }
        }
    }

    /**
     * How a fetch of this device's ends without the file, weakest first: a fetch called off for two
     * reasons ends as the stronger, because a source that withdrew the file says more than this
     * device having moved on from it.
     *
     * @param relayNo the reason a relay gives its waiters in RELAY_NO. Only [ABORTED] is final for
     *                them; after the others the file still exists, and a waiter walks on to another
     *                source and in the end to the origin.
     */
    internal enum class FetchEnd(val relayNo: String) {
        /** Transport, storage or hash failure, the re-asks running out, or no way to carry it. */
        FAILED("failed"),

        /** This device called it off: a newer clip or offer here, or a reload. */
        SUPERSEDED("failed"),

        /** The peer it was fetched from called it off. */
        ABORTED("aborted"),
    }

    private class CallOff(val how: FetchEnd, val at: Long)

    /**
     * Hashes whose transfer has been called off, how, and when.
     *
     * The mirror of Python's `SyncState.aborted`. A [Transfer] object only exists for
     * a transfer this end is actively driving, so a peer-driven download that gets ABORTed has
     * nothing else to record the fact, and without this map, a later re-ask would go out for a
     * transfer both ends have already given up on.
     *
     * It is also the record of how a fetch ends: a call-off is noted the moment it happens, while
     * the streams or the [Transfer] carrying the file are still winding down, and [end] reads it
     * when the last of them is out. [FetchEnd.FAILED] is never kept, because a failed fetch may be
     * asked for again at once.
     *
     * Aged out after an hour, like Python's, because "aborted" is about the session and not about
     * the file: the same hash offered again tomorrow is a new transfer, and [clearAbort] says
     * so explicitly the moment a fresh fetch starts for it.
     */
    private val calledOff = java.util.LinkedHashMap<String, CallOff>()

    /** Note that `sha` has been called off, by either end, for `how`; the stronger reason stands. */
    private fun callOff(sha: String?, how: FetchEnd) {
        if (sha == null || sha.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(calledOff) {
            calledOff.values.removeIf { e -> now - e.at >= ABORT_MEMORY_MS }
            val had = calledOff[sha]?.how
            calledOff[sha] = CallOff(if (had == null) how else maxOf(had, how), now)
            while (calledOff.size > 16) calledOff.remove(calledOff.keys.iterator().next())
        }
    }

    /** How `sha` was called off, or null when it was not or the record has aged out. */
    private fun calledOffAs(sha: String): FetchEnd? {
        synchronized(calledOff) {
            val e = calledOff[sha] ?: return null
            return if (System.currentTimeMillis() - e.at < ABORT_MEMORY_MS) e.how else null
        }
    }

    /** A new fetch of this hash: whatever was called off before, this is a new transfer. */
    override fun clearAbort(sha: String) {
        synchronized(calledOff) { calledOff.remove(sha) }
    }

    override fun isAborted(sha: String): Boolean = calledOffAs(sha) != null

    /**
     * This device's fetch of `sha` is over without the file, and nothing of its own will try again.
     *
     * Every way a fetch ends comes here and only says what it saw; a call-off noted for the hash
     * while the fetch was winding down outranks a plain failure. This is the one place the relay
     * waiters hear of it, once, with the reason that decides whether they may still fetch the file
     * from elsewhere. A hash with no waiters is a no-op, so every way a fetch can end may call this.
     */
    private fun end(sha: String, how: FetchEnd = FetchEnd.FAILED) {
        if (how != FetchEnd.FAILED) callOff(sha, how)
        relay.fetchEnded(sha, calledOffAs(sha) ?: how)
    }

    /**
     * @return the shared Partial, or null when none can be made, for example because the MediaStore
     *         insert fails when the configured folder is gone or storage is full. The failure is
     *         caught here rather than thrown, because the caller can answer SKIP and keep the link:
     *         letting it out of the control loop would tear down a working session over one
     *         undeliverable file, and the peer would learn nothing about why. The reason goes to the
     *         log; the peer gets a refusal it can act on.
     */
    private fun partialFor(sha: String, name: String, mime: String, size: Long): Files.Partial? {
        val existing = partials[sha]
        if (existing != null) return existing
        return synchronized(partials) {
            val again = partials[sha]
            if (again != null) return again
            var p: Files.Partial? = Files.Partial.resume(ctx, sha)
            if (p == null) try {
                p = Files.Partial.create(ctx, config().relativePath, name, mime, size, sha)
            } catch (e: Exception) {
                Logger.w("cannot open a file for " + name + " under " + config().relativePath + ": " + e)
                return null
            }
            partials[sha] = p
            p
        }
    }

    private fun startDownload(l: Link, p: Files.Partial, attempt: Int) {
        val t = Transfer.download(ctx, config(), PeerRoute.of(l.connection()), p, Transfer.Done { tr, complete ->
            download.compareAndSet(tr, null)
            if (complete) {
                finishDownload(l, p)
                // the link that offered it is the link whose cursor moves
            } else if (!tr.isAborted() && l.isOpen() && attempt < DOWNLOAD_RETRIES) {
                Logger.i("retrying " + p + " (" + (attempt + 1) + "/" + DOWNLOAD_RETRIES + ")")
                startDownload(l, p, attempt + 1)
            } else {
                p.keep()          // resumed on the next OFFER of the same file
                // Unless a newer transfer of this very file displaced this one, nothing of ours is
                // left to fetch it: failed for good, aborted by either end, or its link gone.
                val next = download.get()
                if (next == null || next.sha256 != p.sha256 || next.isAborted()) end(p.sha256)
            }
        })
        // Streaming relay: when this end drives the download, the writes happen inside Transfer, so
        // this callback is how the service learns the first chunk has landed and can offer the file
        // to waiters immediately, rather than only once it is complete. The push direction gets the
        // same signal directly, in serveData.
        t.onFirstChunk(Runnable {
            if (relay.hasWaiters(p.sha256)) relay.earlyOfferToWaiters(p.sha256, p)
        })
        val displaced = download.getAndSet(t)
        if (displaced != null && displaced !== t) displaced.abort()   // never leave one running untracked
        t.start()
    }

    /** @param l the link the file came in on, or null when a peer pushed it over data connections */
    override fun finishDownload(l: Link?, p: Files.Partial) {
        val cfg = config()
        try {
            partials.remove(p.sha256)              // the file exists now; a later OFFER hits the cache
            val wanted = wantOrigin.remove(p.sha256)   // nothing left to re-ask for
            // The link that delivered it, credited as the author when the header names none: a
            // pushed file came over the link it was WANTed on.
            val via = l ?: wanted
            relay.relayDone(p.sha256)
            val uri = p.finalizeFile()
            cache.put(p.sha256, uri, p.name, p.mime, p.size)
            receipt(p.sha256)
            // Offer it to any waiters that asked us to relay it.
            relay.offerToWaiters(p.sha256)
            if (memberDone(p.sha256, uri)) return
            // Read before forwardFile, which consumes the header: the waiver stays with the clip, so
            // that this device passing it on, now or on a later catch-up, passes the waiver on too.
            // Its author is the originator the header names, which a relay that delivered it is not.
            // Its version came with the OFFER the download answered; see Files.Partial.ts.
            val hdr = inboundOffer(p.sha256)
            val waived = hdr?.optBoolean("limit_waived", false) ?: false
            val author = hdr?.optString("from", "") ?: ""
            val ts = p.ts
            val ref = refFor(p.sha256)        // outside the lock: it may touch the provider
            ref?.limitWaived = waived
            // Passed on only when it became this device's clip, as a received text is: an echo, a
            // repeat or an older clip goes no further than the cache.
            if (!clip.adoptFile(via, p, uri, ref, author, ts)) {
                synchronized(inboundOffers) { inboundOffers.remove(p.sha256) }
                return
            }
            forwardFile(l, p.sha256)
            cache.prune(cfg.keepHours, cfg.keepMaxBytes, uri, inFlight())
        } catch (e: Exception) {
            Logger.w("receive file failed: " + e.message)
            end(p.sha256)                  // a no-op once the waiters were offered the file
        }
    }

    /**
     * Tell the originator a file is here, whichever way it came: a HAVE after the fact. It is what
     * lets the originator count a device that got the file through a relay, or by pulling it, as
     * done.
     */
    private fun receipt(sha: String) {
        val from = inboundOffer(sha)?.optString("from", "") ?: return
        if (from.isEmpty()) return
        val l = host.linkTo(from) ?: return
        try {
            l.connection().sendJson(Connection.T_HAVE, Frames.shaMsg(sha))
        } catch (e: Exception) {
            Logger.i("receipt for " + Frames.shortSha(sha) + " failed: " + e)
        }
    }

    /**
     * Hashes `prune` must not delete: what a transfer is still using, the files of the current clip,
     * and every member already in of a group still arriving.
     */
    private fun inFlight(): MutableSet<String> {
        val s: MutableSet<String> = java.util.HashSet(partials.keys)
        s.addAll(pushing.keys)
        s.addAll(clip.currentShas())
        synchronized(groups) {
            for (g in groups.values) for (i in g.uris.keys) g.members[i]?.let { s.add(it.optString("sha256")) }
        }
        return s
    }

    // ------------------------------------------------------------------ receiving a group of files

    /** A group of files being received: what its OFFERs said, and which members are here. */
    private class GroupRx(val id: String, val count: Int, val total: Long, hdr: JSONObject, @Volatile var origin: Link) {
        val seq: Long = hdr.optLong("seq", 0)
        /** The group's version, already in this device's clock (see [onOffer]). */
        val ts: Long = hdr.optLong("ts", 0)
        val fromSession: String = hdr.optString("from", "")
        val to: List<String> = hdr.optJSONArray("to").let { a ->
            if (a == null) emptyList() else (0 until a.length()).map { a.optString(it, "") }
        }
        val forwarded: Boolean = hdr.optBoolean("forwarded", false)
        val limitWaived: Boolean = hdr.optBoolean("limit_waived", false)
        val members = HashMap<Int, JSONObject>()      // index: the member's OFFER header
        val uris = HashMap<Int, Uri>()                // index: where the member is, once it is here
        var active: String? = null                    // the member being fetched now
    }

    /** Groups being received, by group id. Its monitor also guards [memberGroup] and every GroupRx. */
    private val groups = java.util.LinkedHashMap<String, GroupRx>()
    private val memberGroup = HashMap<String, String>()

    /**
     * One member of a group. The group is decided on as a whole: its total against this link's
     * limit, unless its originator lifted the limit, and its identity against what this device
     * already holds. Members are then fetched one at a time, in order, so a group moves through the
     * same single download slot one file does, and goes onto the clipboard when the last is in.
     *
     * Each member goes through the same relay election as a single file. A relay offers the member
     * it fetched as a single file, and [memberDone] files it into its group by digest.
     */
    private fun onGroupOffer(l: Link, hdr: JSONObject) {
        val c = l.connection()
        val sha = hdr.optString("sha256")
        val bid = hdr.optString("bundle")
        val index = hdr.optInt("index", -1)
        val count = hdr.optInt("count", 0)
        val total = hdr.optLong("total", -1)
        if (sha.isEmpty() || count < 1 || index !in 0 until count || total < 0) {
            c.sendJson(Connection.T_SKIP, Frames.shaMsg(sha).put("reason", "malformed group offer"))
            return
        }
        // Already on our clipboard, or our own coming back: nothing to fetch, and the clipboard
        // must not be written again.
        if (clip.holds(bid)) {
            c.sendJson(Connection.T_HAVE, Frames.shaMsg(sha))
            return
        }
        val limit = limitFor(config(), c)
        val waived = hdr.optBoolean("limit_waived", false)
        if (total > limit && !waived && relay.buildCandidateList(hdr.optString("from", ""), c,
                        recipientsOf(hdr), total, false).isEmpty()) {
            val why = "group of " + total + " bytes > " + limit + " (" + (if (c.lanPeer) "LAN" else "internet") + " limit)"
            c.sendJson(Connection.T_SKIP, Frames.shaMsg(sha).put("reason", why))
            if (index == 0) Logger.i("offer: $count files skipped, $why")
            return
        }
        val (g, again) = synchronized(groups) {
            var x = groups[bid]
            if (x == null) {
                // A new group from this peer replaces anything it was still giving us.
                for (k in groups.filterValues { it.origin === l }.keys) forgetGroupLocked(k)
                x = GroupRx(bid, count, total, hdr, l)
                groups[bid] = x
                while (groups.size > 8) forgetGroupLocked(groups.keys.iterator().next())
                Logger.i("offer: " + count + " files, " + total + " bytes" + when {
                    total <= limit -> ""
                    waived -> ", over the limit, which its sender lifted"
                    else -> ", over the limit, so through a relay"
                })
            } else if (!x.origin.isOpen()) {
                x.origin = l                  // the same group again, over a link that is still up
            }
            x.members[index] = hdr
            memberGroup[sha] = bid
            Pair(x, sha == x.active)
        }
        val cached: Uri? = cache.get(sha)
        if (cached != null) {
            synchronized(groups) { g.uris[index] = cached }
            c.sendJson(Connection.T_HAVE, Frames.shaMsg(sha))
        }
        groupNext(g, again)
    }

    /**
     * Fetch the next member of `g` that is not here yet, or apply the group when none is left.
     *
     * `again` is a member being offered a second time while it is the one being fetched, after a
     * reconnect or a catch-up: it is asked for again, which resumes it from its partial file.
     */
    private fun groupNext(g: GroupRx, again: Boolean) {
        var hdr: JSONObject? = null
        var origin: Link? = null
        synchronized(groups) {
            if (groups[g.id] !== g) return                 // superseded or already applied
            if (g.uris.size == g.count) {
                forgetGroupLocked(g.id)
            } else {
                if (g.active != null && !again) return
                val next = g.members.keys.filter { it !in g.uris }.minOrNull() ?: return
                hdr = g.members.getValue(next).also { g.active = it.optString("sha256") }
                origin = g.origin
            }
        }
        val h = hdr
        val l = origin
        if (h == null || l == null) {
            applyGroup(g)
            return
        }
        fetch(l, h.optString("sha256"), safeName(h.optString("name", "clip")), h, g.total, g.limitWaived)
    }

    /** A file finished arriving. True when it is a member of a group, which then moves on. */
    private fun memberDone(sha: String, uri: Uri): Boolean {
        val g = synchronized(groups) {
            val bid = memberGroup[sha] ?: return false
            val x = groups[bid] ?: return false
            for ((i, m) in x.members) if (m.optString("sha256") == sha) x.uris[i] = uri
            if (x.active == sha) x.active = null
            x
        }
        groupNext(g, false)
        return true
    }

    private fun recipientsOf(hdr: JSONObject): Set<String> {
        val a = hdr.optJSONArray("to") ?: return emptySet()
        return (0 until a.length()).mapTo(HashSet()) { a.optString(it) }
    }

    private fun forgetGroupLocked(bid: String) {
        val g = groups.remove(bid) ?: return
        for (m in g.members.values) memberGroup.remove(m.optString("sha256"))
    }

    private fun dropGroups(l: Link) {
        synchronized(groups) {
            for (k in groups.filterValues { it.origin === l }.keys) forgetGroupLocked(k)
        }
    }

    /**
     * Every member of a group is here: put them all on the clipboard, and pass the group on where a
     * single file would go, under the originator's seq and session.
     */
    private fun applyGroup(g: GroupRx) {
        val cfg = config()
        val members = (0 until g.count).map { i ->
            val h = g.members.getValue(i)
            Files.Ref(g.uris.getValue(i), safeName(h.optString("name", "clip")),
                    h.optString("mime", "application/octet-stream"), h.optLong("size", 0), h.optString("sha256"))
        }
        val group = Files.Group(members, g.limitWaived)
        if (group.sha256 != g.id) {
            Logger.w("group " + Frames.shortSha(g.id) + " does not match its members, dropped")
            return
        }
        if (!clip.adoptGroup(g.origin, group, g.ts, g.fromSession)) return
        cache.prune(cfg.keepHours, cfg.keepMaxBytes, members[0].uri, inFlight())
        if (g.forwarded) return
        val has: MutableSet<String> = java.util.HashSet(g.to)
        val from = g.fromSession.ifEmpty { g.origin.peerSession() ?: "" }
        has.add(from)
        has.add(Node.session())
        val to = host.knownPeerSessions() + has
        for (peer in host.links()) {
            val peerSession = peer.peerSession()
            if (!peer.isOpen() || peerSession == null) continue
            if (peer === g.origin || has.contains(peerSession)) continue
            try {
                offerGroup(peer, group, true, g.seq, g.ts, from.ifEmpty { Node.session() }, to)
            } catch (e: Exception) {
                Logger.i("forwarding " + group + " to " + peer.connection().peer + " failed: " + e)
            }
        }
    }

    /**
     * Pass a received file on to the peers the sender could not reach.
     *
     * This is what lets a file cross a network where A reaches the phone over the internet and the
     * phone reaches C over the LAN: without it, the phone would receive the file and C would never
     * hear of it. The rules mirror the text
     * path's, for the same reasons and so that the two cannot drift:
     *
     * - only to peers not already in the OFFER's `to` list, because they have it or are getting it;
     * - never back down the link it arrived on;
     * - never at all if it arrived `forwarded`, which caps the chain at one hop. Two
     *   forwarders passing a file back and forth is not a slow network, it is a clipboard that
     *   will not stay still.
     */
    private fun forwardFile(from: Link?, sha: String) {
        val hdr: JSONObject? = synchronized(inboundOffers) { inboundOffers.remove(sha) }
        if (hdr == null || hdr.optBoolean("forwarded", false)) return
        val f = refFor(sha) ?: return
        val has: MutableSet<String> = java.util.HashSet()
        val to: JSONArray? = hdr.optJSONArray("to")
        if (to != null) for (i in 0 until to.length()) has.add(to.optString(i, ""))
        has.add(hdr.optString("from", ""))
        has.add(Node.session())
        for (peer in host.links()) {
            val peerSession = peer.peerSession()
            if (!peer.isOpen() || peerSession == null) continue
            if (peer === from || has.contains(peerSession)) continue
            try {
                rememberOffered(sha, f)
                peer.connection().sendJson(Connection.T_OFFER, offerHeader(f.name, f.mime, f.size, f.sha256,
                        hdr.optLong("seq", System.currentTimeMillis()), hdr.optLong("ts", 0),
                        hdr.optString("from", Node.session()), host.knownPeerSessions(), forwarded = true,
                        waived = hdr.optBoolean("limit_waived", false)))
                Logger.i("forwarded " + f.name + " to " + peer.connection().peer)
            } catch (e: Exception) {
                Logger.i("forwarding " + f.name + " to " + peer.connection().peer + " failed: " + e)
            }
        }
    }

    // ------------------------------------------------------------------ serving a file

    /** The peer wants (part of) a file we offered, or one we still have: push the requested chunks. */
    internal fun onWant(c: Connection, msg: JSONObject) {
        val sha = msg.optString("sha256")
        if (!c.drivesTransfer()) {
            // The other end opens the streams on this link (Connection.drivesTransfer), so there is
            // nothing to start: it will PULL, and servePull() answers. Exactly what the PC does in
            // this position, and for the same reason.
            Logger.i("want: " + Frames.shortSha(sha) + ", waiting for " + c.peerLabel + "'s data connections")
            return
        }
        val u = upload.get()
        if (u != null && u.upload && u.sha256 == sha && !u.isAborted()) {
            Logger.i("want: " + Frames.shortSha(sha) + " already uploading, ignored")
            return
        }
        val f = refFor(sha)
        if (f == null) {
            val p = partials[sha]
            if (p != null && !p.isFinalized() && relay.hasWaiters(sha)) {
                // A waiter's WANT for a file this device is still receiving as its relay. There is
                // nothing to push yet, and an ABORT would end the waiter's fetch; the offer that goes
                // out once the file is complete (offerToWaiters) brings its WANT again.
                Logger.i(c.peerLabel + " wants " + Frames.shortSha(sha) + ": still receiving it ourselves")
                return
            }
            Logger.w("want: " + Frames.shortSha(sha) + " not available any more")
            c.sendJson(Connection.T_ABORT, Frames.shaMsg(sha).put("reason", "not available any more"))
            return
        }
        if (u != null && !u.isAborted()) {
            // Two peers fetching one group ask for its members at their own pace; the second waits
            // for the slot rather than aborting the first. Anything else is newer, and wins.
            if (sameGroup(u.sha256, sha)) {
                synchronized(queued) { queued.addLast(Pair(c, msg)) }
                Logger.i("want: " + Frames.shortSha(sha) + " queued behind " + Frames.shortSha(u.sha256))
                return
            }
            synchronized(queued) { queued.clear() }
            u.abort()
        }
        val ref: Files.Ref = f
        val t = Transfer.upload(ctx, config(), PeerRoute.of(c), f,
                rangesOf(msg.optJSONArray("ranges"), Connection.chunks(f.size)), Transfer.Done { tr, complete ->
            val mine = upload.compareAndSet(tr, null)
            if (complete) {
                // done from our side: no longer "outstanding" (screen-off burst may end), but still
                // servable should the peer ask again for a lost stream
                retire(ref)
                CopyProgress.settled(c.peerSession, ref.sha256)
            }
            if (mine) nextQueued()
        })
        val displaced = upload.getAndSet(t)
        if (displaced != null && displaced !== t) displaced.abort()
        t.start()
    }

    /** Is `b` in the same outgoing group as `a`? */
    private fun sameGroup(a: String, b: String): Boolean {
        synchronized(offered) {
            val g = outGroups[a] ?: return false
            return outGroups[b] === g
        }
    }

    /** Start the oldest WANT that was waiting for the upload slot, if any. */
    private fun nextQueued() {
        val next = synchronized(queued) { queued.pollFirst() } ?: return
        try {
            onWant(next.first, next.second)
        } catch (e: Exception) {
            Logger.i("queued want for " + Frames.shortSha(next.second.optString("sha256")) + " failed: " + e)
            nextQueued()
        }
    }

    /**
     * A file no peer is waiting on any more from this offer: out of `offered`, which holds the
     * screen-off burst open, and into `sent`, which keeps it servable for a late re-WANT.
     */
    private fun retire(ref: Files.Ref) {
        synchronized(offered) {
            offered.remove(ref.sha256)
            sent[ref.sha256] = ref
            while (sent.size > OFFER_MEMORY) sent.remove(sent.keys.iterator().next())
        }
        sweepShares()
    }

    /**
     * Delete the share sheet's copies that nothing here uses: not the current clip, not an open
     * offer, not the upload that is running. Called whenever one of those lets go of a file.
     * `sent` does not count, since every file in it has reached a peer and it remembers hundreds.
     */
    internal fun sweepShares() {
        SharedFiles.sweep(ctx) {
            if (clip.clipSha() == null) null
            else {
                val used = clip.heldFiles().mapTo(HashSet()) { it.uri }
                synchronized(offered) { for (f in offered.values) used.add(f.uri) }
                upload.get()?.ref?.let { used.add(it.uri) }
                used
            }
        }
    }

    /**
     * A file we can serve, wherever it is: still offered, recently sent, or in the cache.
     *
     * All three are needed and none of them is a fallback for the others. An offer stays
     * answerable until HAVE/SKIP/ABORT because a lost stream is re-asked for; a sent file stays
     * answerable because the far end may have lost its last chunk; and the cache answers a peer that
     * asks for something this device received rather than originated, which is how a file reaches a
     * third device at all.
     */
    override fun refFor(sha: String): Files.Ref? {
        var f: Files.Ref? = synchronized(offered) {
            var o = offered[sha]
            if (o == null) o = sent[sha]
            o
        }
        // The cache below may still hold the same content, received from a peer.
        if (f != null && SharedFiles.isGone(ctx, f.uri)) f = null
        if (f == null) {
            val cached: Uri? = cache.get(sha)
            // No limit here: the cache holds only what this device accepted, waived limits included.
            if (cached != null) f = Files.stat(ctx, cached, Long.MAX_VALUE)?.let { s ->
                // Under the name it arrived with: the copy here may carry the " (1)" the folder
                // added to keep it apart from an older file of the same name.
                val original = cache.nameOf(sha)
                if (original.isNullOrEmpty() || original == s.name) s
                else Files.Ref(s.uri, original, s.mime, s.size, s.sha256)
            }
        }
        return if (f != null && f.sha256 == sha) f else null
    }

    // ---- inbound data connections: the peer opened the link, so the peer drives the transfer ----
    /**
     * The data connections currently pushing each hash at us: counted to tell the last stream out,
     * and held so that calling the file off here can close them ([abortTransfers]).
     *
     * Counted from a connection's first **CHUNK**, not from the moment it opens. A data
     * connection does not declare which way it runs, so at open time a stream a waiter opened to
     * *pull* a file we are relaying looks exactly like one pushing it at us. Counting only
     * from the first CHUNK keeps a pull stream that will never send a byte out of the count, so the
     * "last stream out" that finishes or re-asks for the file is decided only by streams that are
     * actually pushing.
     *
     * The tradeoff worth naming: a stream that has opened but not yet sent anything is not
     * counted, so a fast stream finishing first can still look like "every stream closed, file
     * incomplete". Nothing is lost when that happens: [endPush] answers it with
     * `p.keep()`, which only flushes the chunk map, and the next chunk on another stream
     * reopens the channel, and the window is one disk read on the pushing side, between opening the
     * stream and sending the chunk it opened for. The re-ask `endPush` arms is debounced by two
     * seconds and re-reads this very map before it sends anything, so a false "last stream out" costs
     * nothing at all. The PC's on_push_close is the same shape.
     *
     * A connection that opens to push and dies *before* that disk read is not in here
     * either, and nothing would ever have noticed it: that is what [streamGone] is for.
     */
    private val pushing: MutableMap<String, MutableSet<Connection>> = ConcurrentHashMap()

    /**
     * One data connection a peer opened to us: it will push the chunks of a file we asked for, or
     * pull the chunks of one we offered.
     *
     * Which of the two is not declared, it is whichever frame arrives first, and it does not
     * need to be: a connection that sends PULL is pulling and one that sends CHUNK is pushing, and
     * nothing else is accepted.
     */
    internal fun serveData(c: Connection, hello: Hello) {
        val sha: String = hello.sha256
        // Set by the first CHUNK and by nothing else: it is both "this connection turned out to be
        // a pusher" and the Partial that endPush has to be told about. One connection is one thread
        // in dataLoop, so the holder is only ever touched from here.
        val pushed = arrayOfNulls<Files.Partial>(1)
        // What this connection turned out to be, when it turned out to be nothing. A PULL identifies
        // a puller for good, a relay waiter fetching from us, with no bearing on a transfer coming
        // in. Everything else that closes without a single CHUNK, including a connection that said
        // nothing at all, may have been a push that died before its first byte, and that case has to
        // reach streamGone. Python's data_thread calls the same flag `was_pull`.
        val wasPull = booleanArrayOf(false)
        try {
            Frames.dataLoop(c, object : Frames.Data {
                override fun chunk(idx: Int, payload: ByteArray, off: Int, len: Int) {
                    var p = pushed[0]
                    if (p == null) {
                        // A push this device has called off takes no new stream.
                        if (isAborted(sha)) throw IOException("transfer of " + Frames.shortSha(sha) + " called off")
                        // Looked up now rather than when the connection opened: the peer may open
                        // its streams a moment before our WANT path has a Partial for them, and by
                        // the first chunk it always exists. The PC does the same (on_push_open from
                        // the T_CHUNK arm of data_thread).
                        p = partials[sha]
                            ?: throw IOException("no transfer in progress for " + Frames.shortSha(sha))
                        pushed[0] = p
                        // compute, so a stream ending in endPush cannot drop the set between this
                        // stream finding it and joining it.
                        pushing.compute(sha) { _, s -> (s ?: ConcurrentHashMap.newKeySet<Connection>()).apply { add(c) } }
                    }
                    // claimFirstChunk, not "haveCount() == 0": the test and the flag are one
                    // operation, so the early OFFER below goes out once however many streams reach
                    // their first write together. Same rule, same method, as the pull side
                    // (Transfer.pull's chunk callback).
                    val wasFirst = p.claimFirstChunk()
                    p.write(idx, payload, off, len)
                    // Streaming relay: on the first chunk, send OFFER to the peers waiting on us to
                    // relay this file, so they start pulling while we are still receiving.
                    if (wasFirst && relay.hasWaiters(sha)) {
                        relay.earlyOfferToWaiters(sha, p)
                    }
                }

                /**
                 * A push this device called off stops before its next frame, even while the pusher
                 * keeps sending. Only a push: a puller of a file we hold is no transfer of ours.
                 */
                override fun stopped(): Boolean {
                    return pushed[0] != null && isAborted(sha)
                }

                /** This end accepted the connection, so the peer is entitled to ask us for chunks. */
                // `c` already names the served connection in this scope.
                @Suppress("PARAMETER_NAME_CHANGED_ON_OVERRIDE")
                override fun pull(cc: Connection, msg: JSONObject) {
                    wasPull[0] = true          // a puller, and never a push stream that failed
                    servePull(cc, sha, msg)
                }

                /**
                 * A bare PONG, not the three-timestamp one a control connection sends: this stream
                 * carries no clip and compares no versions, so the stamps would be measured and
                 * thrown away. Answered at all because a push stream can sit idle between chunks
                 * while the sender reads from slow storage, and silence would cost it its socket.
                 */
                // `c` already names the served connection in this scope.
                @Suppress("PARAMETER_NAME_CHANGED_ON_OVERRIDE")
                override fun ping(cc: Connection) {
                    cc.send(Connection.T_PONG)
                }
            })
        } finally {
            // Only a connection that actually pushed is one of the streams endPush is counting; a
            // pure PULL (a relay waiter fetching from us) never entered the count and must not be
            // able to decide that the last stream is out.
            val p = pushed[0]
            if (p != null) endPush(sha, c, p)
            else if (!wasPull[0]) streamGone(sha, c)
        }
    }

    /** A push stream ended, cleanly or not. The last one out finishes the file or re-asks for the rest. */
    private fun endPush(sha: String, c: Connection, p: Files.Partial) {
        // computeIfPresent, not get-then-put: another stream for the same file may be opening at
        // this instant, and a set read and written in two steps loses one of the two.
        val last = pushing.computeIfPresent(sha) { _, s -> s.remove(c); if (s.isEmpty()) null else s } == null
        if (!last) return
        if (p.complete()) {
            finishDownload(null, p)
            return
        }
        // Whatever arrived stays on disk. A peer's next OFFER would eventually resume it, but that
        // OFFER may be a long way off, so it is only the backstop: the debounced re-ask asks for the
        // missing chunks directly, and the OFFER still resumes whatever the re-ask could not finish.
        // Python's on_push_close, same two arms, same order.
        p.keep()
        if (!isAborted(sha)) scheduleReask(p) else end(sha)
    }

    /**
     * A data connection we accepted closed without ever having pushed a chunk, and without ever
     * having said it was pulling.
     *
     * The counterpart of Python's `on_stream_gone`. Counting a push stream at its first
     * CHUNK rather than at open is right, because until a frame arrives, a pusher and a relay waiter's
     * puller are indistinguishable, but it means a connection that opens *to push* and dies
     * before its first byte is counted by nobody, so [endPush] never runs and the one thing
     * that restarts a stalled transfer is never armed. This method covers exactly that case: if all
     * the streams for a file fail that way (a peer whose storage read fails, a link that drops the
     * moment it is used), this is what still arms the re-ask instead of leaving the file waiting for
     * the peer's next OFFER.
     *
     * Deliberately **not** counted into [pushing]: this connection pushed nothing, and
     * putting it into the count is the exact bug the late counting exists to avoid. All it does is
     * arm the same debounced re-ask, which re-checks everything before it sends anything.
     *
     * A connection that died before saying anything at all is ambiguous by construction, and this
     * resolves it by re-asking: a stray WANT to a peer that is already pushing costs one log line,
     * while not asking costs the transfer.
     */
    private fun streamGone(sha: String, c: Connection) {
        val p = partials[sha]
        if (p == null || p.isFinalized() || isAborted(sha)) return
        if (pushing.containsKey(sha) || p.complete()) return
        Logger.i(c.peerLabel + " opened a data connection for " + Frames.shortSha(sha) +
                " and closed it before the first chunk; re-asking")
        p.keep()
        scheduleReask(p)
    }

    /**
     * Shas with a debounced re-ask already armed, Python's `reask_pending`, by the same name.
     *
     * One timer per file at a time, and that is the whole point of the set. Eight streams end
     * together in the ordinary case; one timer each would be eight WANTs for one file a moment
     * later, and eight WANTs burn the whole [WANT_RETRIES] budget in one instant, so the
     * transfer's three chances at being restarted are all spent on the same stall.
     */
    private val reaskPending: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Arm the debounced re-ask for this file, at most one timer per hash. Python's
     * `_schedule_reask`.
     *
     * Not a main-thread Handler, and that is not a stylistic preference: [reask] ends in a
     * socket write, and a socket write on the main looper throws NetworkOnMainThreadException, so
     * every one of its runs would die in a caught exception (see [RelayCoordinator]'s timer, which
     * exists for the same reason). It runs on that same background timer.
     */
    private fun scheduleReask(p: Files.Partial) {
        if (!reaskPending.add(p.sha256)) return
        if (!relay.schedule(Runnable { reask(p) }, REASK_DEBOUNCE_MS)) reaskPending.remove(p.sha256)
    }

    /**
     * The debounce has elapsed: ask the peer again for what is still missing, if it is still worth
     * asking. Python's `_reask`, guard for guard.
     *
     * Everything is re-read here rather than captured two seconds ago, because two seconds is
     * long enough for the transfer to have finished, been aborted, been superseded by a newer offer
     * or simply resumed on streams the peer opened in the meantime.
     */
    private fun reask(p: Files.Partial) {
        val sha = p.sha256
        // Released first thing, so a stream that ends while this one is deciding can arm the next
        // timer rather than being swallowed by a flag that outlives its timer.
        reaskPending.remove(sha)
        if (pushing.containsKey(sha)) return           // busy: the peer is pushing again
        if (p.isFinalized() || p.complete()) return
        if (partials[sha] !== p) return             // finished, or a newer Partial took over
        // From here on, every return that does not send a WANT ends this device's fetch.
        if (isAborted(sha)) {
            end(sha)
            return
        }
        val l = wantOrigin[sha]
        if (l == null || !l.isOpen()) {                 // Python: `origin in self.clients`
            Logger.i(p.name + " incomplete; kept for resume")
            end(sha)
            return
        }
        val c = l.connection()
        // Only where WANT is our lever at all. When the peer drives, it opens the data connections
        // and a WANT asks it to do what it is already doing; when we drive there is no stall to
        // clear either, because startDownload retries the transfer itself (DOWNLOAD_RETRIES), which
        // is the phone's _pull_transfer. Same test as Python's on_stream_gone.
        if (c.drivesTransfer()) return
        val missing = p.missing()
        if (missing.isEmpty()) return
        if (!p.claimReask(WANT_RETRIES)) {
            Logger.i(p.name + " incomplete; out of re-asks, kept for resume")
            end(sha)
            return
        }
        var n = 0
        for (r in missing) n += r[1] - r[0]
        Logger.i(p.name + " incomplete, asking " + c.peerLabel + " again for " + n + " chunk(s)")
        try {
            c.sendJson(Connection.T_WANT, Frames.shaMsg(sha).put("ranges", rangesJson(missing)))
        } catch (e: Exception) {
            Logger.i("re-ask for " + Frames.shortSha(sha) + " failed: " + e)
            end(sha)
        }
    }

    /** Stream the chunks a peer asked for, then END: the far side of Transfer's pull worker. */
    private fun servePull(c: Connection, sha: String, msg: JSONObject) {
        // Streaming relay: if a Partial exists and the file is not yet in the cache, serve chunks as
        // they become available rather than waiting for the complete file.
        val p = partials[sha]
        if (p != null && !p.complete() && relay.hasWaiters(sha)) {
            serveRelayPull(c, sha, msg, p)
            return
        }
        val f = refFor(sha)
        if (f == null) {
            Logger.w("pull: " + Frames.shortSha(sha) + " not available any more")
            c.sendJson(Connection.T_ABORT, Frames.shaMsg(sha).put("reason", "not available any more"))
            return
        }
        val buf = ByteArray(Connection.CHUNK)
        Files.ChunkSource(ctx, f).use { src ->
            for (r in rangesOf(msg.optJSONArray("ranges"), Connection.chunks(f.size)))
                for (i in r[0] until r[1]) {
                    val len = src.read(i, buf)
                    c.sendChunk(i, buf, len)
                    CopyProgress.sent(c.peerSession, sha, len.toLong())
                }
        }
        c.sendJson(Connection.T_END, Frames.shaMsg(sha))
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
    private fun serveRelayPull(c: Connection, sha: String, msg: JSONObject, p: Files.Partial) {
        val n = p.n
        val buf = ByteArray(Connection.CHUNK)
        var served = 0
        for (r in rangesOf(msg.optJSONArray("ranges"), n)) {
            for (i in r[0] until r[1]) {
                // Wait for the chunk to become available (written by the origin's push threads).
                val deadline = System.nanoTime() + RELAY_CHUNK_WAIT_MS * 1_000_000L
                var timedOut = false
                var calledOffHere = false
                // Decided under the monitor, which also guards the received-chunk set: that set is
                // written by the origin's push threads, and reading it without the lock can miss a
                // chunk that has already arrived.
                val available = synchronized(p) {
                    while (!p.hasChunk(i)) {
                        // This device's own fetch was called off, so the chunk is never coming.
                        if (isAborted(sha)) {
                            calledOffHere = true
                            break
                        }
                        if (p.complete()) break // all chunks in, switch to normal read
                        val remain = (deadline - System.nanoTime()) / 1_000_000
                        if (remain <= 0) {
                            timedOut = true
                            break
                        }
                        (p as Object).wait(Math.min(remain, 500L)) // wake on each write via notifyAll
                    }
                    p.hasChunk(i)
                }
                // Outside the monitor on purpose. Files.Partial.write() records every chunk under the
                // same monitor, so a send that blocks in here would stall every chunk the origin's
                // push threads are trying to store for this file, a slow reader on one relayed copy
                // holding up the download itself. Nothing below needs the lock: the decision was
                // made under it, and `calledOffHere` and `timedOut` carry it out.
                if (calledOffHere) {
                    Logger.i("relay pull: " + Frames.shortSha(sha) + " was called off here, stopped serving " + c.peerLabel)
                    c.sendJson(Connection.T_ABORT, Frames.shaMsg(sha).put("reason", "aborted"))
                    return
                }
                if (timedOut) {
                    Logger.w("relay pull: timed out waiting for chunk " + i + " of " + Frames.shortSha(sha))
                    c.sendJson(Connection.T_ABORT, Frames.shaMsg(sha).put("reason", "relay timeout"))
                    return
                }
                if (!available) {
                    // complete() returned true but the chunk is missing; guarded rather than assumed
                    c.sendJson(Connection.T_ABORT, Frames.shaMsg(sha).put("reason", "chunk not available"))
                    return
                }
                val len = try {
                    p.readChunk(i, buf)
                } catch (e: IOException) {
                    Logger.w("relay pull: cannot read chunk " + i + " of " + Frames.shortSha(sha) + ": " + e.message)
                    c.sendJson(Connection.T_ABORT, Frames.shaMsg(sha).put("reason", "relay source gone"))
                    return
                }
                c.sendChunk(i, buf, len)
                served++
            }
        }
        c.sendJson(Connection.T_END, Frames.shaMsg(sha))
        Logger.i("relay: streamed " + served + " chunks of " + Frames.shortSha(sha) + " to " + c.peerLabel)
    }

    // ------------------------------------------------------------------ the peer's answers

    internal fun onHave(c: Connection, msg: JSONObject) {
        val sha = msg.optString("sha256")
        val f = answered(sha)
        CopyProgress.settled(c.peerSession, sha)
        Logger.i("peer already has " + (if (f != null) f.name else Frames.shortSha(sha)) + ", nothing transferred")
    }

    internal fun onSkip(c: Connection, msg: JSONObject) {
        val sha = msg.optString("sha256")
        val f = answered(sha)
        // Not coming to that device at all, so it is not one the copy is waiting for.
        CopyProgress.drop(c.peerSession)
        Logger.i("peer skipped " + (if (f != null) f.name else Frames.shortSha(sha)) + ": " + msg.optString("reason"))
    }

    /**
     * One peer answered an offer: it had the file, has it now, or will not take it. The file stays
     * servable, since the other peers fetch at their own pace and may still ask for it.
     */
    private fun answered(sha: String): Files.Ref? {
        val f: Files.Ref? = synchronized(offered) { offered[sha] }
        if (f != null) retire(f)
        return f
    }

    /**
     * An ABORT speaks for the transfers between [l]'s peer and this device, and for nothing else. A
     * waiter that stopped pulling from this device leaves this device's own fetch, and every other
     * waiter, alone. Only the source can call this device's fetch off: the origin of a file this
     * device is waiting on a relay for, since the relay fetches it from there, and otherwise the
     * peer the file was last WANTed from.
     */
    internal fun onAbort(l: Link, msg: JSONObject) {
        val sha = msg.optString("sha256")
        val c = l.connection()
        val reason = msg.optString("reason")
        // That peer's answer to the offer. The file stays servable to the others, as after HAVE or SKIP.
        answered(sha)
        val u = upload.get()
        if (u != null && u.sha256 == sha && u.route().carriedBy(c)) {
            u.abort()
            Logger.i("peer aborted upload of " + u.ref?.name + ": " + reason)
        }
        relay.dropWaiter(sha, l)
        val waitEnded = relay.originAborted(sha, l)
        // Any relay of a live wait speaks for its own leg only: whether the file still exists is
        // what its RELAY_NO says, so its ABORT stops what it carries without being noted, and the
        // walk keeps its way to the next source. So does a peer the fetch has moved away from, such
        // as a relay whose RELAY_NO came first and sent the walk back to the origin, because a
        // mark set for its leg would stop the origin's push too.
        val leg = !waitEnded && (relay.isWaiting(sha) || wantOrigin[sha] !== l)
        if (leg) relay.legStopped(sha, l)
        val d = download.get()
        val mine = d != null && d.sha256 == sha && d.route().carriedBy(c)
        if (!mine && !waitEnded && wantOrigin[sha] !== l) return
        if (d != null && mine) {
            // Noted first, so its Done callback ends the fetch as aborted.
            if (!leg) callOff(sha, FetchEnd.ABORTED)
            d.abort()
            Logger.i("peer aborted download of " + d.partial?.name + ": " + reason)
        } else if (!leg) {
            sourceAborted(sha)
        }
    }

    /**
     * The source of `sha` called it off. Whatever of ours still fetches it stops, over whichever
     * link it runs, because a relay can no more bring a withdrawn file than its origin can.
     *
     * Recorded even when nothing runs: the case this most matters for is a peer-driven download,
     * where this end has no Transfer at all and the only thing that would otherwise still act on
     * this hash is the debounced re-ask, and a relay wait, which must not fall back to the origin
     * afterwards.
     */
    override fun sourceAborted(sha: String) {
        val d = download.get()
        when {
            // A Transfer looks only at its own flag, so it is stopped here. Noted first, so its
            // Done callback ends the fetch as aborted.
            d != null && d.sha256 == sha -> { callOff(sha, FetchEnd.ABORTED); d.abort() }
            // Push streams honour the mark through stopped(), and endPush ends the fetch.
            pushing.containsKey(sha) -> callOff(sha, FetchEnd.ABORTED)
            // Nothing running would end the fetch, so it ends here.
            else -> end(sha, FetchEnd.ABORTED)
        }
    }

    // ------------------------------------------------------------------ stopping

    /**
     * Stop whatever is in flight and tell the peer that was carrying it.
     *
     * Told through the transfer's own [PeerRoute] and never through a connection the caller
     * supplies: a transfer knows which link it is running on, so there is nothing for the caller to
     * guess, and with several links a caller that guessed would risk telling the wrong peer.
     *
     * A file a peer is pushing here has no Transfer of ours. Its pusher is told over the link the
     * file was WANTed on, and its streams are closed, so their reads fail now rather than once the
     * pusher has heard; the abort mark stops any that is between two reads.
     *
     * @param except hashes to leave alone: the files of the clip that is causing the abort, in the
     *               case where the new clip *is* the file already moving.
     */
    private fun abortTransfers(reason: String, except: Set<String>) {
        synchronized(queued) { queued.clear() }
        for (t in arrayOf(upload.get(), download.get())) {
            if (t == null || t.isAborted() || t.sha256 in except) continue
            // First, so a re-ask armed a moment ago does not undo this, and so the Done callback
            // ends the fetch as superseded.
            callOff(t.sha256, FetchEnd.SUPERSEDED)
            t.abort()
            Logger.i("aborting " + (if (t.upload) "upload" else "download") + " of " +
                    (if (t.upload) t.ref?.name else t.partial?.name) + ": " + reason)
            try {
                t.route().send(Connection.T_ABORT, Frames.shaMsg(t.sha256).put("reason", reason))
            } catch (ignored: Exception) {
            }
        }
        for ((sha, streams) in pushing) {
            if (sha in except || isAborted(sha)) continue
            callOff(sha, FetchEnd.SUPERSEDED)
            Logger.i("aborting push of " + (partials[sha]?.name ?: Frames.shortSha(sha)) + ": " + reason)
            try {
                wantOrigin[sha]?.connection()?.sendJson(Connection.T_ABORT, Frames.shaMsg(sha).put("reason", reason))
            } catch (ignored: Exception) {
            }
            for (s in streams) s.close()
        }
    }

    /** Everything in flight has to stop, and nothing takes its place. Used on reload. */
    internal fun abortAll(reason: String) {
        abortTransfers(reason, emptySet())
    }

    /**
     * The user copied something new: stop the transfer the new clip supersedes and withdraw every
     * open offer, which is now about content nobody is going to ask for.
     *
     * Groups still arriving are dropped too: the clip the user copied is newer than any of them.
     *
     * @param keep the new clip's file hashes, the transfers that must survive, for the case where
     *             the new clip is the file that is already moving
     */
    internal fun supersede(keep: Set<String>) {
        abortTransfers("superseded by a newer clip on the phone", keep)
        synchronized(offered) {
            offered.clear()
            outGroups.clear()
        }
        synchronized(groups) {
            groups.clear()
            memberGroup.clear()
        }
    }

    /**
     * Is a transfer or an open offer still outstanding anywhere?
     *
     * This is what holds the screen-off disconnect open. `pushing` counts too: a peer
     * streaming a file at us over connections it opened is a transfer this device is in the middle
     * of, even though no [Transfer] of ours is tracking it; without it the burst would close
     * the control link under a download in progress. A relay this device accepted counts as well:
     * the job is not ours, but dropping it mid-flight strands the peer that asked.
     */
    internal fun transferBusy(): Boolean {
        val u = upload.get()
        val d = download.get()
        if (!pushing.isEmpty()) return true
        if (relay.busy()) return true
        synchronized(offered) {
            return !offered.isEmpty() || (u != null && !u.isAborted()) || (d != null && !d.isAborted())
        }
    }

    /**
     * A link is going: stop whatever *it* was carrying, and say what has to be tried again.
     *
     * Transfers are one at a time for the whole device, so this only has to tell the one in
     * flight apart from nothing, but it does have to check whose it was, because with several links
     * a closing one must not abort a transfer another is running.
     *
     * `offered` is deliberately NOT cleared. It is what answers a WANT, it is keyed by hash
     * rather than by peer, and the same file is offered to every link, so clearing it when one link
     * dies would make the others' offers unanswerable. It is bounded and emptied by
     * HAVE / SKIP / ABORT, or wholesale by [supersede].
     *
     * @return the clip this link was uploading and never got an answer about, for the caller to put
     *         back in the pending slot, or null: the file, or the whole group when it was a member
     */
    internal fun stopTransfersOn(l: Link): Any? {
        val c = l.connection()
        var unanswered: Any? = null
        synchronized(queued) { queued.removeIf { it.first === c } }
        val u = upload.get()
        val d = download.get()
        // Only what this link was carrying. With several connections "no connection given" would
        // mean "everyone's", and a target that merely failed to connect would abort the transfer a
        // different peer was happily running.
        //
        // compareAndSet and not a bare null: between reading the slot and clearing it, another link
        // may have installed its own transfer, and clearing unconditionally would drop that one out
        // of sight while it went on running, untracked by abortTransfers, transferBusy and the next
        // teardown alike.
        if (d != null && d.route().carriedBy(c)) {
            d.abort()
            d.partial?.keep()
            download.compareAndSet(d, null)
        }
        if (u != null && u.route().carriedBy(c)) {
            if (!u.isAborted()) unanswered = synchronized(offered) { outGroups[u.sha256] } ?: u.ref
            u.abort()
            if (upload.compareAndSet(u, null)) nextQueued()
        }
        return unanswered
    }

    init {
        relay = RelayCoordinator(ctx, this)
    }

    internal companion object {
        private const val DOWNLOAD_RETRIES = 3

        /** How many offered, sent or grouped files are remembered: a few groups' worth. */
        private const val OFFER_MEMORY = 256

        /**
         * How often this device re-asks a peer for the chunks it is still missing, in one session.
         *
         * Same name and same value as Python's `WANT_RETRIES`, and it has to be: the budget is
         * per receiver, so a phone that gave itself more tries than the PC would simply be the noisier
         * of the two ends of the same protocol. Spent through [Files.Partial.claimReask].
         */
        internal const val WANT_RETRIES = 3

        /**
         * How long a re-ask waits before it goes out. Python's `threading.Timer(2.0, ...)` in
         * `_schedule_reask`, to the millisecond.
         *
         * The debounce is the reason the ordinary case produces no WANT at all: eight streams carry
         * one file, one of them finishes its stripe early, and for a moment it looks like "every stream
         * is out and the file is incomplete". Two seconds later the peer has opened the rest and
         * [reask] sees a busy transfer and says nothing.
         */
        private const val REASK_DEBOUNCE_MS: Long = 2000

        private const val ABORT_MEMORY_MS = 3600_000L

        /**
         * How long a relayed stream waits for one chunk to reach this device. A backstop, not a
         * pace: chunks normally arrive in well under a second, and a minute of nothing means the
         * origin has gone, which the puller should hear about as an ABORT and not as silence.
         */
        private const val RELAY_CHUNK_WAIT_MS = 60_000L

        /**
         * The file limit on one link: the smaller of what this device and the peer each keep for
         * that kind of link. Both ends compute the same number, so a sender only offers what the
         * receiver will take.
         */
        internal fun limitFor(cfg: Config, c: Connection): Long {
            val own = if (c.lanPeer) cfg.maxFileBytesLocal else cfg.maxFileBytes
            val theirs = if (c.lanPeer) c.peerMaxFileLocal else c.peerMaxFile
            return if (theirs > 0) Math.min(own, theirs) else own
        }

        /**
         * The OFFER header for a file going on the wire, built here for every path that sends one:
         * this device's own clip, a forward, and a relay's offers to its waiters.
         *
         * @param seq       with [fromSession], the seen-set key. A forwarder and a relay pass on the
         *                  originator's pair and never restamp it, because a file that reaches a
         *                  device by two routes has to carry the same pair both times or the second
         *                  copy looks new and lands on the clipboard.
         * @param ts        the file's version in this device's clock, which is what goes on the wire:
         *                  the origin's wall clock at the copy, or for a forward or a relay the version
         *                  [onOffer] read into this device's clock, as a forwarded CLIP's ts is. Kept
         *                  apart from [seq] because the version has to follow each hop's clock and the
         *                  seen-set key must not change at all. When it is unknown (0), [seq] goes out
         *                  in its place, as the PC sends it.
         * @param forwarded false when this device is the origin of the clip, true when it is passing
         *                  on a file it received. The flag caps forwarding at one hop, exactly as the
         *                  CLIP frame's does: without it a file in a network that is not a tree comes
         *                  back to a device that has moved on, and lands on the clipboard over what the
         *                  user copied since. A hop count would say more; a boolean is what the text
         *                  path already uses, and two mechanisms for one rule is how they drift apart.
         * @param group     the group this file is a member of, at [index], or null for a single file
         */
        internal fun offerHeader(
            name: String, mime: String, size: Long, sha: String, seq: Long, ts: Long, fromSession: String,
            to: Collection<String>, forwarded: Boolean, waived: Boolean,
            group: Files.Group? = null, index: Int = 0,
        ): JSONObject {
            val hdr = JSONObject()
            hdr.put("seq", seq)
            hdr.put("ts", if (ts > 0) ts else seq)
            hdr.put("name", name)
            hdr.put("mime", mime)
            hdr.put("size", size)
            hdr.put("sha256", sha)
            hdr.put("from", fromSession)
            hdr.put("forwarded", forwarded)
            val sessions = JSONArray()
            for (session in to) sessions.put(session)
            hdr.put("to", sessions)
            if (group != null) {
                // A member of a group: which group, where in it, and the group's total, so the receiver
                // can refuse the whole group on its first OFFER rather than part of the way through.
                hdr.put("bundle", group.sha256)
                hdr.put("index", index)
                hdr.put("count", group.members.size)
                hdr.put("total", group.size)
            }
            if (waived) hdr.put("limit_waived", true)
            return hdr
        }

        internal fun rangesOf(a: JSONArray?, n: Int): List<IntArray> {
            val out: MutableList<IntArray> = ArrayList()
            if (a == null) {
                out.add(intArrayOf(0, n))
                return out
            }
            for (i in 0 until a.length()) {
                val r: JSONArray? = a.optJSONArray(i)
                if (r != null && r.length() == 2) {
                    out.add(intArrayOf(Math.max(0, r.optInt(0)), Math.min(n, r.optInt(1))))
                }
            }
            return out
        }

        private fun rangesJson(rs: List<IntArray>): JSONArray {
            val a = JSONArray()
            for (r in rs) a.put(JSONArray().put(r[0]).put(r[1]))
            return a
        }

        /**
         * A peer's suggested file name, reduced to something that can only ever name a file.
         *
         * The name in an OFFER is chosen by the sender and is the one piece of it that reaches the
         * filesystem, so it is treated as hostile. `File.getName()` alone is not enough on
         * Android: a backslash is an ordinary character here, so `"..\..\evil.so"` survives it
         * untouched and would reach MediaStore as a display name. Same rules as the Windows side's
         * `safe_name`, deliberately, because the two ends must reduce the same input to the same string,
         * or a file's name depends on which device received it.
         */
        internal fun safeName(name: String?): String {
            if (name == null) return "clip"
            // Last segment taken by hand rather than with File.getName(), which differs from Python's
            // os.path.basename on a name ending in a separator: "a/b/" is "b" to one and "" to the
            // other, so the same OFFER would land under two different names depending on which end
            // received it. Splitting explicitly makes both cases resolve to "clip".
            val raw = name.replace('\\', '/')
            val cut = raw.lastIndexOf('/')
            // Java's String.trim(): strips every char up to and including the space
            var s = (if (cut < 0) raw else raw.substring(cut + 1)).trim { it <= ' ' }
            if (s == "." || s == "..") return "clip"     // before filtering: neither has a filtered char
            s = s.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "_")
            if (s.length > 150) s = s.substring(0, 150)
            return if (s.isEmpty()) "clip" else s
        }
    }
}
