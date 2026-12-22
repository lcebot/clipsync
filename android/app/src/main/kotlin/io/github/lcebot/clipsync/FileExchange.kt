package io.github.lcebot.clipsync

import android.content.Context
import android.net.Uri
import android.os.SystemClock

import org.json.JSONObject
import java.io.IOException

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
 * What lives here is the two ends of that: which files can still be served (`offered`, `sent`), what
 * to answer to an OFFER, a WANT and the peer's own answers, the groups of files being put together,
 * what becomes of a file that has arrived, and the loops on a data connection a peer opened. The
 * transfers themselves are objects of their own: a file on its way here is a [Fetch], one on its way
 * out a [Push], and [Fetches] and [Pushes] hold every way each of them starts and ends. It also owns
 * [RelayCoordinator], because a relay is a file transfer seen from one side.
 *
 * **What it does not do.** It never reads or writes the system clipboard and never decides
 * what this device "holds": a file that finishes downloading is handed to [ClipboardBridge],
 * which decides whether it is news. It does not know about dialling, back-off or status. It does not
 * own the peer map; it asks [Host] for links, so that "which peers exist" has one answer in
 * one place.
 *
 * **Locking.** It does *not* take the device lock, and that is the whole point of
 * routing every clip-state question through [ClipboardBridge] (`agrees`, `newer`, `receive`,
 * `requeue`, `seen`): those methods take the lock themselves, so the
 * one invariant that spans the two classes, that "what this device holds" is consistent with "what it
 * last put on the clipboard", is enforced by one monitor rather than by two that have to be
 * taken in the right order. Inside here, `offered` and `sent` share one monitor and `groups` has its
 * own, [Fetches] and [Pushes] each have theirs, and no two of them are ever held at once.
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
        fetches.refused(sha)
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

    private val relay = RelayCoordinator(ctx, this)

    /** The files on their way here. */
    private val fetches = Fetches(ctx, relay, object : Fetches.Host {
        override fun config(): Config = this@FileExchange.config()

        override fun store(f: Fetch, uri: Uri) = this@FileExchange.store(f, uri)

        override fun arrived(f: Fetch, uri: Uri) = this@FileExchange.arrived(f, uri)
    })

    /** The files on their way out over connections this device opens. */
    private val pushes = Pushes(ctx, object : Pushes.Host {
        override fun config(): Config = this@FileExchange.config()

        override fun currentShas(): Set<String> = clip.currentShas()

        // Done from our side, so it is unfinished no more, but still servable should the peer ask again
        // for a lost stream.
        override fun delivered(ref: Files.Ref, c: Connection) {
            retire(ref)
            CopyProgress.settled(c.peerSession, ref.sha256)
        }
    })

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

    // A group of files is several entries at once, and every one of them has to stay answerable
    // until each peer has fetched it, so the bound is sized for groups rather than for one file.
    override fun rememberOffered(sha: String, f: Files.Ref) {
        synchronized(offered) {
            offered[sha] = f
            while (offered.size > OFFER_MEMORY) offered.remove(offered.keys.iterator().next())
        }
    }

    override fun cached(sha: String): Boolean {
        return cache.get(sha) != null
    }

    override fun arriving(sha: String): Files.Partial? = fetches.arriving(sha)

    override fun finishIfComplete(sha: String) {
        fetches.finishIfComplete(sha)
    }

    override fun want(l: Link, offer: Offer) {
        fetches.want(l, offer)
    }

    override fun sourceAborted(sha: String) {
        fetches.sourceAborted(sha)
    }

    // ------------------------------------------------------------------ offering a file

    /**
     * Announce the files of one clip on one link: the file half of "put this clip on that peer".
     *
     * Two-step: the hash goes out first and the bytes only follow if the peer answers WANT.
     */
    internal fun offer(link: Link, c: Clip) {
        announce(link, c.content, System.currentTimeMillis(), c.ts, Node.session(), host.knownPeerSessions(),
                forwarded = false)
    }

    /**
     * One OFFER per file of `content`. The files of a group go out together, under one seq: the
     * receiver fetches them one at a time, in order, itself, so the offers only have to tell it what
     * the group holds. The limit is the total, and a group goes whole or not at all.
     *
     * The parameters are the fields of [Offer].
     */
    private fun announce(link: Link, content: Content, seq: Long, ts: Long, from: String, to: Set<String>,
                         forwarded: Boolean) {
        val c = link.connection()
        val files = content.files
        val size = files.sumOf { it.size }
        if (files.any { SharedFiles.isGone(ctx, it.uri) }) {
            Logger.i("not offering " + content + " to " + c.peerLabel + ": its copy was cleared from the cache")
            return
        }
        if (!reaches(link, size, content.limitWaived)) {
            Logger.i("not offering " + content + " to " + c.peerLabel + ": over the " +
                    (if (c.lanPeer) "LAN" else "internet") + " limit (" + limitFor(config(), c) / (1024 * 1024) +
                    " MB), and no relay can take it")
            return
        }
        for ((i, f) in files.withIndex()) {
            rememberOffered(f.sha256, f)
            val place = if (content is Content.Group) Offer.Place(content.sha, i, files.size, size) else null
            c.sendJson(Connection.T_OFFER, Offer(f.sha256, f.name, f.mime, f.size, seq, ts, from, to, forwarded,
                    content.limitWaived, place).toJson())
        }
        steppedAt = SystemClock.elapsedRealtime()
        Logger.i("offered " + content + " to " + c.peerLabel + (if (forwarded) " (forwarded)" else ""))
    }

    // ------------------------------------------------------------------ receiving a file

    /**
     * A peer offers a file: re-use the copy we have (HAVE), refuse (SKIP), let a better-placed LAN
     * peer fetch it for us, or ask for the chunks we miss (WANT) and pull them.
     */
    internal fun onOffer(l: Link, msg: JSONObject) {
        // The file's version arrives in the sender's clock and is read into this device's here,
        // once, through the link that delivered it, as a CLIP's ts is. Every later reader of this
        // offer (applying the file, forwarding it) then sees this device's clock.
        val sent = Offer.parse(msg, l)
        val place = sent.place
        if (place != null) {
            onGroupOffer(l, sent, place)
            return
        }
        val c = l.connection()
        val sha = sent.sha
        val original = if (sent.relayed) relay.originalOf(l, sent) else null
        if (sent.relayed) {
            // A relay's OFFER answers this device's RELAY_ASK and is never a clip of its own, so one that
            // comes when nobody waits for it, because the file came another way or the walk moved on, is
            // at most told that the file is here. A relay offers a file twice, as it starts arriving
            // there and once it is complete, so the second one often finds the wait over.
            if (original == null) {
                if (cached(sha)) have(c, sha)
                Logger.i("offer: " + sent.name + " from a relay this device is not waiting for, ignored")
                return
            }
        } else if (clip.seen(sent.seq, sent.from, sha)) {
            // A file's place in the seen-set, keyed by the sender's seq the way a clip is keyed by its
            // ts. An OFFER that has already been dealt with is dropped outright: not answered, not
            // written to the clipboard, not passed on, which is what stops a device coming back from a
            // week offline and re-offering last week's file into a network that has moved on.
            Logger.i("offer: " + sent.name + " already seen, ignored")
            return
        }
        val o = if (original == null) sent else sent.at(original)
        // A file of a group, which only a relay offers by itself. It is no clip of its own.
        val member = o.place != null
        if (o.forwarded) Logger.i("offer: " + o.name + " (forwarded)")
        if (!member && clip.agrees(sha, o.ts, o.from)) {
            have(c, sha)
            return
        }
        val cached = cache.get(sha)
        if (cached != null) {
            // The bytes are here, and whether the clip is news is for its version to say, exactly as
            // for a file that has just finished downloading: an offer can arrive long after the fact,
            // from a peer catching up or a file coming back round a network that is not a tree, and an
            // old one stays off the clipboard, while one the user has copied again goes onto it.
            have(c, sha)
            Logger.i("offer: " + o.name + " already cached, re-used " + cached.uri)
            if (member) memberDone(sha, cached.uri) else adopt(l, o, cached)
            prune(sha)
            return
        }
        // A file of another app that this device has sent can answer a peer that is behind, but it
        // cannot be put on the clipboard again: the permission to read it was granted once. So a newer
        // clip with the same bytes is fetched like any other file.
        if (!clip.newer(o.ts, o.from) && ownFile(sha) != null) {
            have(c, sha)
            return
        }
        if (o.size < 0) {
            c.sendJson(Connection.T_SKIP, Frames.shaMsg(sha).put("reason", "no size"))
            return
        }
        if (o.size > limitFor(config(), c) && o.waived)
            Logger.i("offer: " + o.name + " (" + o.size + " bytes) is over the limit, which its sender lifted for it")
        // A single file from this peer replaces any group it was still giving us.
        synchronized(groups) { dropGroupsLocked(l, o) }
        if (original != null) {
            // The relay we asked: WANT it from there. Its size was checked against our link to it
            // when it was chosen.
            if (!relay.relayAnswered(l, sha, fetches.downloading(sha))) {
                Logger.i("offer: " + o.name + " from relay " + Node.shortId(l.peerSession()) + ", already on its way")
                return
            }
            // Offered again with nothing arriving: a relay that drives the link holds a WANT for a
            // file it is still receiving, and offers it again once it has it.
            Logger.i("offer: " + o.name + " from relay " + Node.shortId(l.peerSession()) + ", want directly")
            fetches.want(l, o)
            return
        }
        fetch(l, o, o.size)
    }

    /** Answer an OFFER of a file that is here, which no relay has to bring then either. */
    private fun have(c: Connection, sha: String) {
        relay.stopWaiting(sha)
        c.sendJson(Connection.T_HAVE, Frames.shaMsg(sha))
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
    private fun fetch(l: Link, o: Offer, size: Long) {
        when (relay.route(l, o, size)) {
            RelayCoordinator.Route.RELAY -> fetches.renew(o)
            RelayCoordinator.Route.SKIP -> skipOverLimit(l, o.sha, o.name, size)
            RelayCoordinator.Route.DIRECT -> fetches.want(l, o)
        }
    }

    /** A whole file is here: file it, and tell the originator and the peers this device relays it to. */
    private fun store(f: Fetch, uri: Uri) {
        val p = f.partial
        cache.put(f.sha, uri, p.name, p.mime, p.size)
        receipt(f)
        // Offer it to any waiters that asked us to relay it.
        relay.offerToWaiters(f.sha)
        steppedAt = SystemClock.elapsedRealtime()
    }

    /** A file has been filed: it completes a group, or it is a clip of its own. */
    private fun arrived(f: Fetch, uri: Uri) {
        memberDone(f.sha, uri)
        // The OFFER it was fetched for says whether it is also a clip of its own, since a group it is
        // in can be older than that clip. A file of a group is none, also when the group has been
        // replaced since, and then stays in the folder.
        if (f.offer.place != null) return
        val p = f.partial
        adopt(f.origin, f.offer, Files.Ref(uri, p.name, p.mime, p.size, p.sha256))
        prune(f.sha)
    }

    /**
     * Hand a file this device has the bytes of to the clipboard, as the clip `o` offered, and pass it
     * on when it became this device's clip, as a received text is.
     *
     * The waiver stays with the file, so that this device passing it on, now or on a later catch-up,
     * passes the waiver on too.
     */
    private fun adopt(from: Link, o: Offer, ref: Files.Ref) {
        ref.limitWaived = o.waived
        val content = Content.File(ref)
        if (clip.receive(Clip(content, o.ts, o.from))) forward(from, o, content)
    }

    /**
     * Tell the originator a file is here, whichever way it came: a HAVE after the fact. It is what
     * lets the originator count a device that got the file through a relay, or by pulling it, as
     * done.
     */
    private fun receipt(f: Fetch) {
        val l = host.linkTo(f.offer.from) ?: return
        try {
            l.connection().sendJson(Connection.T_HAVE, Frames.shaMsg(f.sha))
        } catch (e: Exception) {
            Logger.i("receipt for " + Frames.shortSha(f.sha) + " failed: " + e)
        }
    }

    /**
     * Apply the retention settings, for the service's own clock: a device that only sends, or only
     * syncs text, would otherwise keep what it once received for good. Not before the current clip is
     * known, since until then the clipboard may still hold one of these files.
     */
    internal fun prune() {
        if (clip.current() != null) prune(null)
    }

    /**
     * Apply the retention settings, sparing what a transfer is still using, the files of the current
     * clip, every member already in of a group still arriving, and `just`, the file that caused this.
     */
    private fun prune(just: String?) {
        val keep: MutableSet<String> = java.util.HashSet(fetches.shas())
        pushes.files().mapTo(keep) { it.sha256 }
        keep.addAll(clip.currentShas())
        synchronized(groups) {
            for (g in groups.values) for (i in g.uris.keys) g.members[i]?.let { keep.add(it.sha) }
        }
        if (just != null) keep.add(just)
        val cfg = config()
        cache.prune(cfg.keepHours, cfg.keepMaxBytes, keep)
    }

    // ------------------------------------------------------------------ receiving a group of files

    /** A group of files being received: what its OFFERs said, and which members are here. */
    private class GroupFetch(var offer: Offer, val id: String, val count: Int, val total: Long, var origin: Link) {
        val members = HashMap<Int, Offer>()           // index: the member's OFFER
        val uris = HashMap<Int, Uri>()                // index: where the member is, once it is here
        var active: String? = null                    // the member being fetched now

        /**
         * Another OFFER of a member, of this round of them or a later one. [offer] is the newest: it
         * speaks for the group, whose members' OFFERs say all alike but which member they are.
         */
        fun offered(index: Int, o: Offer) {
            members[index] = o
            if (!o.olderThan(offer)) offer = o
        }
    }

    /** Groups being received, by group id. Its monitor also guards every GroupFetch. */
    private val groups = java.util.LinkedHashMap<String, GroupFetch>()

    /** The newest group a file belongs to, under the monitor of [groups]. */
    private fun groupOfLocked(sha: String): GroupFetch? {
        return groups.values.lastOrNull { g -> g.members.values.any { it.sha == sha } }
    }

    /**
     * One member of a group. The group is decided on as a whole: its total against this link's
     * limit, unless its originator lifted the limit, and its identity against what this device
     * already holds. Members are then fetched one at a time, in order, and the group goes onto the
     * clipboard when the last is in.
     *
     * Each member goes through the same relay election as a single file. A relay offers the member
     * it fetched as a single file, and [memberDone] files it into its group by digest.
     */
    private fun onGroupOffer(l: Link, o: Offer, place: Offer.Place) {
        val c = l.connection()
        val sha = o.sha
        val id = place.group
        val total = place.total
        if (sha.isEmpty() || place.count < 1 || place.index !in 0 until place.count || total < 0) {
            c.sendJson(Connection.T_SKIP, Frames.shaMsg(sha).put("reason", "malformed group offer"))
            return
        }
        // Already on our clipboard: nothing to fetch, and the clipboard must not be written again.
        if (clip.agrees(id, o.ts, o.from)) {
            have(c, sha)
            return
        }
        val limit = limitFor(config(), c)
        if (total > limit && !o.waived && relay.buildCandidateList(o.from, c, o.to, total, false).isEmpty()) {
            val why = "group of " + total + " bytes > " + limit + " (" + (if (c.lanPeer) "LAN" else "internet") + " limit)"
            c.sendJson(Connection.T_SKIP, Frames.shaMsg(sha).put("reason", why))
            if (place.index == 0) Logger.i("offer: " + place.count + " files skipped, $why")
            return
        }
        val (g, again) = synchronized(groups) {
            var x = groups[id]
            if (x == null) {
                // A new group from this peer replaces anything it was still giving us.
                dropGroupsLocked(l, o)
                x = GroupFetch(o, id, place.count, total, l)
                groups[id] = x
                while (groups.size > 8) groups.remove(groups.keys.iterator().next())
                Logger.i("offer: " + place.count + " files, " + total + " bytes" + when {
                    total <= limit -> ""
                    o.waived -> ", over the limit, which its sender lifted"
                    else -> ", over the limit, so through a relay"
                })
            } else if (!x.origin.isOpen()) {
                x.origin = l                  // the same group again, over a link that is still up
            }
            x.offered(place.index, o)
            Pair(x, sha == x.active)
        }
        // As for a single file: a copy of this device's own answers for a group that is not going onto
        // the clipboard, and one that is needs files this device can put there.
        val here: Uri? = cache.get(sha)?.uri
            ?: if (clip.newer(o.ts, o.from)) null else ownFile(sha)?.uri
        if (here != null) {
            synchronized(groups) { g.uris[place.index] = here }
            have(c, sha)
        }
        groupNext(g, again)
    }

    /**
     * Fetch the next member of `g` that is not here yet, or apply the group when none is left.
     *
     * `again` is a member being offered a second time while it is the one being fetched, after a
     * reconnect or a catch-up: it is asked for again, which resumes it from its partial file.
     */
    private fun groupNext(g: GroupFetch, again: Boolean) {
        var next: Offer? = null
        var origin: Link? = null
        synchronized(groups) {
            if (groups[g.id] !== g) return                 // superseded or already applied
            if (g.uris.size == g.count) {
                groups.remove(g.id)
            } else {
                if (g.active != null && !again) return
                val index = g.members.keys.filter { it !in g.uris }.minOrNull() ?: return
                next = g.members.getValue(index).also { g.active = it.sha }
                origin = g.origin
            }
        }
        val o = next
        val l = origin
        if (o == null || l == null) {
            applyGroup(g)
            return
        }
        fetch(l, o, g.total)
    }

    /** A file finished arriving. When it is a member of a group, that one moves on. */
    private fun memberDone(sha: String, uri: Uri) {
        val g = synchronized(groups) {
            val x = groupOfLocked(sha) ?: return
            for ((i, m) in x.members) if (m.sha == sha) x.uris[i] = uri
            if (x.active == sha) x.active = null
            x
        }
        groupNext(g, false)
    }

    /** Drop the groups [l] was still giving us, but for any that is a newer clip than [o]. */
    private fun dropGroupsLocked(l: Link, o: Offer) {
        groups.values.removeIf { it.origin === l && !o.olderThan(it.offer) }
    }

    /**
     * Every member of a group is here: put them all on the clipboard, and pass the group on where a
     * single file would go, under the originator's seq and session.
     */
    private fun applyGroup(g: GroupFetch) {
        val members = (0 until g.count).map { i ->
            val m = g.members.getValue(i)
            Files.Ref(g.uris.getValue(i), m.name, m.mime, m.size, m.sha)
        }
        val content = Content.Group(Files.Group(members, g.offer.waived))
        if (content.sha != g.id) {
            Logger.w("group " + Frames.shortSha(g.id) + " does not match its members, dropped")
            return
        }
        if (clip.receive(Clip(content, g.offer.ts, g.offer.from))) forward(g.origin, g.offer, content)
        prune(null)
    }

    /**
     * Pass a received file or group on to the peers the sender could not reach.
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
    private fun forward(from: Link, o: Offer, content: Content) {
        if (o.forwarded) return
        val has = o.to + o.from + Node.session()
        val to = host.knownPeerSessions() + has
        for (peer in host.links()) {
            val peerSession = peer.peerSession()
            if (!peer.isOpen() || peerSession == null) continue
            if (peer === from || has.contains(peerSession)) continue
            try {
                announce(peer, content, o.seq, o.ts, o.from, to, forwarded = true)
            } catch (e: Exception) {
                Logger.i("forwarding " + content + " to " + peer.connection().peer + " failed: " + e)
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
        if (pushes.carries(sha, c)) {
            Logger.i("want: " + Frames.shortSha(sha) + " already uploading, ignored")
            return
        }
        val f = refFor(sha)
        if (f == null) {
            if (fetches[sha] != null && relay.hasWaiters(sha)) {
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
        pushes.want(Push(f, Ranges.of(msg.optJSONArray("ranges"), Connection.chunks(f.size)), c))
    }

    /**
     * A file no peer is waiting on any more from this offer: out of `offered`, which counts as
     * [unfinished], and into `sent`, which keeps it servable for a late re-WANT.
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
     * offer, not an upload that is running or waiting. Called whenever one of those lets go of a file.
     * `sent` does not count, since every file in it has reached a peer and it remembers hundreds.
     */
    internal fun sweepShares() {
        SharedFiles.sweep(ctx) {
            if (clip.current() == null) null
            else {
                val used = clip.heldFiles().mapTo(HashSet()) { it.uri }
                synchronized(offered) { for (f in offered.values) used.add(f.uri) }
                pushes.files().mapTo(used) { it.uri }
                used
            }
        }
    }

    /** A file of this device's own that can be read right now: still offered, recently sent, or in the clip it holds. */
    private fun ownFile(sha: String): Files.Ref? {
        val f = synchronized(offered) { offered[sha] ?: sent[sha] }
            ?: clip.heldFiles().firstOrNull { it.sha256 == sha }
        return f?.takeIf { !SharedFiles.isGone(ctx, it.uri) }
    }

    /**
     * A file we can serve, wherever it is: one of our own, or in the cache.
     *
     * Neither is a fallback for the other. An offer stays
     * answerable until HAVE/SKIP/ABORT because a lost stream is re-asked for; a sent file stays
     * answerable because the far end may have lost its last chunk; and the cache answers a peer that
     * asks for something this device received rather than originated, which is how a file reaches a
     * third device at all.
     */
    override fun refFor(sha: String): Files.Ref? {
        ownFile(sha)?.let { return it }
        return cache.intact(sha)
    }

    // ---- inbound data connections: the peer opened the link, so the peer drives the transfer ----
    internal fun serveData(c: Connection, hello: Hello) {
        Inbound(c, hello.sha256).serve()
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
    private inner class Inbound(private val c: Connection, private val sha: String) : Frames.Data {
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
                else if (!wasPull) fetches.streamGone(sha, c)
            }
        }

        override fun chunk(idx: Int, payload: ByteArray, off: Int, len: Int) {
            val f = pushed ?: fetches.join(sha, c).also { pushed = it }
            fetches.write(f, idx, payload, off, len)
        }

        /**
         * A push this device called off stops before its next frame, even while the pusher
         * keeps sending. Only a push: a puller of a file we hold is no transfer of ours.
         */
        override fun stopped(): Boolean {
            return pushed?.calledOff != null
        }

        /** This end accepted the connection, so the peer is entitled to ask us for chunks. */
        override fun pull(c: Connection, msg: JSONObject) {
            wasPull = true
            serving.incrementAndGet()
            try {
                servePull(c, sha, msg)
            } finally {
                serving.decrementAndGet()
            }
        }

        /**
         * A bare PONG, not the three-timestamp one a control connection sends: this stream
         * carries no clip and compares no versions, so the stamps would be measured and
         * thrown away. Answered at all because a push stream can sit idle between chunks
         * while the sender reads from slow storage, and silence would cost it its socket.
         */
        override fun ping(c: Connection) {
            c.send(Connection.T_PONG)
        }
    }

    /** Stream the chunks a peer asked for, then END: the far side of Transfer's pull worker. */
    private fun servePull(c: Connection, sha: String, msg: JSONObject) {
        // Streaming relay: while the file is still arriving, serve chunks as they become available
        // rather than waiting for the complete file.
        val arriving = fetches[sha]?.partial
        if (arriving != null && !arriving.complete() && relay.hasWaiters(sha)) {
            serveRelayPull(c, sha, msg, arriving)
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
            for (r in Ranges.of(msg.optJSONArray("ranges"), Connection.chunks(f.size)))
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
        for (r in Ranges.of(msg.optJSONArray("ranges"), n)) {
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
                        // This device's own fetch was called off or gave up, so the chunk is never
                        // coming. One that finished is over as well, but then no chunk is missing.
                        if (fetches[sha].let { it == null || it.partial !== p || it.calledOff != null }) {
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
        pushes.peerAborted(sha, c, reason)
        relay.dropWaiter(sha, l)
        val waitEnded = relay.originAborted(sha, l)
        // Any relay of a live wait speaks for its own leg only: whether the file still exists is
        // what its RELAY_NO says, so its ABORT stops what it carries and nothing else, and the
        // walk keeps its way to the next source. So does a peer the fetch has moved away from, such
        // as a relay whose RELAY_NO came first and sent the walk back to the origin, because calling
        // the fetch off for its leg would stop the origin's push too.
        if (waitEnded || (!relay.isWaiting(sha) && fetches[sha]?.origin === l)) {
            fetches.sourceAborted(sha)
        } else {
            relay.legStopped(sha, l)
            fetches.stopOver(sha, c)
        }
    }

    // ------------------------------------------------------------------ stopping

    /** Everything in flight has to stop, `except` these files. A reload spares none. */
    internal fun abortAll(reason: String, except: Set<String> = emptySet()) {
        pushes.abort(reason, except)
        fetches.abort(reason, except)
        relay.abortWaits(reason, except)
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
        abortAll("superseded by a newer clip on the phone", keep)
        synchronized(offered) { offered.clear() }
        synchronized(groups) { groups.clear() }
    }

    /** Data connections a peer opened to pull a file from this device, and has not got all of yet. */
    private val serving = java.util.concurrent.atomic.AtomicInteger()

    /**
     * When this device last offered a file or filed one, on [SystemClock.elapsedRealtime]. Either is
     * followed by a next step, an answer or the next file of a group, and hashing a large file can take
     * long enough that nothing has moved for a while by then.
     */
    @Volatile
    private var steppedAt = 0L

    /**
     * Has a file still to come or to go, in whatever way: a transfer in either direction, a stream a
     * peer pulls from here, an offer nobody has answered, or a relay this device is or waits for?
     *
     * This is what keeps the links of a device whose screen is off, for as long as something moves; see
     * [movedAt]. It says yes for longer than there is anything to wait for, because an offer whose peer
     * has left is never answered, so by itself it is no reason to stay awake.
     */
    internal fun unfinished(): Boolean {
        if (fetches.busy() || pushes.busy() || relay.busy() || serving.get() > 0) return true
        synchronized(offered) { return !offered.isEmpty() }
    }

    /**
     * Is a file asked for that others have to get ready first? A relay may have to fetch all of it before
     * it passes on any, and a peer sends what it was asked for one file after another, so silence is
     * normal here for longer than it is in a transfer under way.
     */
    internal fun awaited(): Boolean = relay.waiting() || fetches.awaited()

    /** When anything last moved, or a file was last offered or filed, on [SystemClock.elapsedRealtime]. */
    internal fun movedAt(): Long = Math.max(Connection.movedAt, steppedAt)

    /**
     * A link is going: stop whatever *it* was carrying, and put the clip it never got an answer about
     * back in the pending slot.
     *
     * `offered` is deliberately NOT cleared. It is what answers a WANT, it is keyed by hash
     * rather than by peer, and the same file is offered to every link, so clearing it when one link
     * dies would make the others' offers unanswerable. It is bounded and emptied by
     * HAVE / SKIP / ABORT, or wholesale by [supersede].
     */
    internal fun linkGone(l: Link) {
        for (sha in pushes.linkGone(l.connection())) clip.requeue(sha)
        fetches.linkGone(l)
    }

    internal companion object {
        /** How many offered or sent files are remembered: a few groups' worth. */
        private const val OFFER_MEMORY = 256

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
            return if (c.lanPeer) Math.min(cfg.maxFileBytesLocal, c.peerMaxFileLocal)
            else Math.min(cfg.maxFileBytes, c.peerMaxFile)
        }
    }
}
