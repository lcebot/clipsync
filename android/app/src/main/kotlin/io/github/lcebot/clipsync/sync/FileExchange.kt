package io.github.lcebot.clipsync.sync

import android.content.Context
import android.net.Uri
import io.github.lcebot.clipsync.base.Amount
import io.github.lcebot.clipsync.base.Clip
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Content
import io.github.lcebot.clipsync.base.FileGroup
import io.github.lcebot.clipsync.base.FileRef
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.files.CopyProgress
import io.github.lcebot.clipsync.files.FileCache
import io.github.lcebot.clipsync.files.FileTimer
import io.github.lcebot.clipsync.files.Offer
import io.github.lcebot.clipsync.files.Partial
import io.github.lcebot.clipsync.files.Ranges
import io.github.lcebot.clipsync.network.ActivityClock
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Frames
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.LinkConnection
import io.github.lcebot.clipsync.network.PeerRegistry
import io.github.lcebot.clipsync.security.Node
import org.json.JSONObject

import java.util.concurrent.atomic.AtomicBoolean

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
 * What lives here is the policy at the two ends of that: which files can still be served (`offered`,
 * `sent`), what to answer to an OFFER, a WANT and the peer's own answers, and what becomes of a file
 * that has arrived. The transfers themselves are objects of their own: a file on its way here is a
 * [Fetch], one on its way out a [Push], and [Fetches] and [Pushes] hold every way each of them starts
 * and ends. [Groups] puts the files of a group together, [Serving] answers the data connections a peer
 * opens, and [RelayWaits] and [RelayServing] are the two sides of one device fetching a file for another.
 *
 * **What it does not do.** It never reads or writes the system clipboard and never decides
 * what this device "holds": a file that finishes downloading is handed to [ClipboardBridge],
 * which decides whether it is news. It does not know about dialling, back-off or status. It does not
 * own the peer map; it asks [PeerRegistry] for links, so that "which peers exist" has one answer in
 * one place.
 *
 * **Locking.** It does *not* take the device lock, and that is the whole point of
 * routing every clip-state question through [ClipboardBridge] (`agrees`, `newer`, `receive`,
 * `requeue`, `seen`): those methods take the lock themselves, so the
 * one invariant that spans the two classes, that "what this device holds" is consistent with "what it
 * last put on the clipboard", is enforced by one monitor rather than by two that have to be
 * taken in the right order. Inside here, `offered` and `sent` share one monitor, [Groups],
 * [Fetches] and [Pushes] each have their own, and no two of them are ever held at once.
 */
internal class FileExchange internal constructor(
    private val ctx: Context,
    private val cache: FileCache,
    private val clip: ClipboardBridge,
    private val device: DeviceState,
    private val peers: PeerRegistry,
    private val activity: ActivityClock,
    private val timer: FileTimer,
) {

    /** Refuse a file over this link's limit that no relay could take either. */
    private fun skipOverLimit(l: Link, o: Offer) {
        val why = overLimit(l.connection(), o.amount, o.waived)
        l.connection().sendJson(Wire.T_SKIP, Frames.shaMsg(o.sha).put("reason", why))
        Logger.i("offer: ${o.name} skipped, $why, and no relay can take it")
        fetches.refused(o.sha)
    }

    /** What is said of a clip of `amount` that does not go over the link at `c`. */
    private fun overLimit(c: LinkConnection, amount: Amount, lifted: Boolean): String =
        if (lifted) "$amount, over the most a clip can be, ${Amount.MOST}"
        else "$amount, over the ${if (c.peerInfo.lan) "LAN" else "internet"} limit of ${c.fileLimit(device.config())}"

    /**
     * May `content` go to the peer at `l` at all: within the link's limit, lifted limits, or through a
     * relay. With nothing known about the peer's own links, it goes, and the peer's SKIP
     * says if it should not have.
     */
    internal fun reaches(l: Link, content: Content): Boolean {
        val amount = content.amount
        if (amount.fits(l.connection().fileLimit(device.config()), content.limitWaived)) return true
        // With the limits lifted a relay takes no more than this link does.
        if (content.limitWaived) return false
        val via = peers.relayRoute(l, amount) ?: return false
        if (via.isNotEmpty()) Logger.i("over the limit on the link to " + l.connection().peerInfo.label +
                ", which " + Node.shortId(via) + " can relay")
        return true
    }

    /** The files a relay fetches for this device. */
    internal val relayWaits = RelayWaits(ctx, device, peers, timer, object : RelayWaits.Host {
        override fun want(l: Link, offer: Offer) = this@FileExchange.want(l, offer)

        override fun skipOverLimit(l: Link, o: Offer) = this@FileExchange.skipOverLimit(l, o)

        override fun sourceAborted(sha: String) = fetches.sourceAborted(sha)
    })

    /** The files this device fetches for its peers. */
    internal val relayServing = RelayServing(ctx, device, peers, relayWaits, object : RelayServing.Host {
        override fun refFor(sha: String): FileRef? = this@FileExchange.refFor(sha)

        override fun rememberOffered(sha: String, f: FileRef) = this@FileExchange.rememberOffered(sha, f)

        override fun cached(sha: String): Boolean = cache.intact(sha) != null

        override fun whenKnown(l: Link, sha: String, then: () -> Unit) {
            this@FileExchange.whenKnown(l.connection(), { setOf(sha) }, then = then)
        }

        override fun arriving(sha: String): Partial? = fetches.arriving(sha)

        override fun finishIfComplete(sha: String) = fetches.finishIfComplete(sha)
    })

    /** The files on their way here. */
    private val fetches: Fetches = Fetches(ctx, device, relayWaits, relayServing, timer, object : Fetches.Host {
        override fun store(f: Fetch, uri: Uri) = this@FileExchange.store(f, uri)

        override fun arrived(f: Fetch, uri: Uri) = this@FileExchange.arrived(f, uri)
    })

    /** The files on their way out over connections this device opens. */
    private val pushes = Pushes(ctx, device, object : Pushes.Host {
        override fun currentShas(): Set<String> = clip.currentShas()

        // Done from our side, so it is unfinished no more, but still servable should the peer ask again
        // for a lost stream.
        override fun delivered(ref: FileRef, c: LinkConnection) {
            retire(ref)
            CopyProgress.settled(c.peerDevice, ref.sha256)
        }
    })

    /** The groups of files on their way here. */
    private val groups = Groups(object : Groups.Host {
        override fun fetch(l: Link, o: Offer) = this@FileExchange.fetch(l, o)

        override fun onHand(o: Offer): Uri? = this@FileExchange.onHand(o)

        override fun onceRead(shas: List<String>, then: () -> Unit) {
            if (shas.all { cache.settled(it) }) then() else timer.verify(then)
        }

        override fun complete(g: GroupFetch) = applyGroup(g)
    })

    /** The data connections peers open to this device. */
    internal val serving = Serving(ctx, fetches, relayServing, this::refFor)

    // ---- files: an OFFER (hash) is answered with WANT {ranges}, HAVE, or SKIP, then chunks flow over
    // parallel data connections ----
    /** Files we have offered and may be asked for (bounded; nothing is held in memory, only URIs). */
    private val offered = java.util.LinkedHashMap<String, FileRef>()

    /** Files fully uploaded recently; a late re-WANT (lost stream on the PC side) is served from here. */
    private val sent = java.util.LinkedHashMap<String, FileRef>()

    // A group of files is several entries at once, and every one of them has to stay answerable
    // until each peer has fetched it, so the bound is sized for groups rather than for one file.
    private fun rememberOffered(sha: String, f: FileRef) {
        synchronized(offered) {
            offered[sha] = f
            while (offered.size > OFFER_MEMORY) offered.remove(offered.keys.iterator().next())
        }
    }

    // ------------------------------------------------------------------ offering a file

    /**
     * Announce the files of one clip on one link: the file half of "put this clip on that peer".
     *
     * Two-step: the hash goes out first and the bytes only follow if the peer answers WANT.
     */
    internal fun offer(link: Link, c: Clip) {
        announce(link, c.content, Clock.timeOfDay(), c.ts, Node.device(), peers.directPeers(),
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
        val amount = content.amount
        if (files.any { SharedFiles.isGone(ctx, it.uri) }) {
            Logger.i("not offering " + content + " to " + c.peerInfo.label + ": its copy was cleared from the cache")
            return
        }
        if (!reaches(link, content)) {
            Logger.i("not offering " + content + " to " + c.peerInfo.label + ": " +
                    overLimit(c, amount, content.limitWaived) + ", and no relay can take it")
            return
        }
        for ((i, f) in files.withIndex()) {
            rememberOffered(f.sha256, f)
            val place = if (content is Content.Group) Offer.Place(content.sha, i, amount.files, amount.bytes) else null
            c.sendJson(Wire.T_OFFER, Offer(f.sha256, f.name, f.mime, f.size, seq, ts, from, to, forwarded,
                    content.limitWaived, place).toJson())
        }
        activity.touch()
        Logger.i("offered " + content + " to " + c.peerInfo.label + (if (forwarded) " (forwarded)" else ""))
    }

    // ------------------------------------------------------------------ receiving a file

    /**
     * Run `then`, which a frame from `c` asks for and which depends on whether the files `about` names are
     * here: at once, or on the thread for that when one has to be read to tell, because the user may have
     * edited it. What is asked of the cache then finds the answer noted there.
     *
     * @param about asked again on that thread, because what ran there before may have settled most of it
     * @param read  whether it is known already that a file has to be read
     * @return whether it was left to that thread
     */
    private fun whenKnown(c: LinkConnection, about: () -> Collection<String>, read: Boolean = false,
                          then: () -> Unit): Boolean {
        if (!read && about().all { cache.settled(it) }) {
            then()
            return false
        }
        timer.verify {
            for (sha in about()) cache.intact(sha)
            if (!c.isClosed()) then()
        }
        return true
    }

    /** Whether the files of the current clip were all still here when it was offered again, by that announcement. */
    private class Agreement(val clip: String, val seq: Long, val from: String, val here: Boolean)

    /** The last one, because each file of a group has an OFFER of its own, and one look answers them all. */
    @Volatile private var agreement: Agreement? = null

    /**
     * The announcement of the current group, as (group, seq, author), whose [agreement] is being worked out
     * on the thread that reads files. The OFFERs of a group come in one burst, and each would ask the
     * provider about every file of it again.
     */
    @Volatile private var agreeing: Triple<String, Long, String>? = null

    private fun agreementOn(id: String, o: Offer): Agreement? =
        agreement?.takeIf { it.clip == id && it.seq == o.seq && it.from == o.from }

    /**
     * Is `id`, a file or a group that `o` offers, the content of the current clip, and are its files what
     * they were? If the user has edited one, the clipboard does not hold what is offered.
     */
    private fun agrees(id: String, o: Offer): Boolean {
        val held = clip.current()?.takeIf { it.sha == id } ?: return false
        val known = agreementOn(id, o)
            ?: Agreement(id, o.seq, o.from, held.content.files.all { asItWas(it) }).also { agreement = it }
        return known.here && clip.agrees(id, o.ts, o.from)
    }

    /**
     * A peer offers a file: re-use the copy we have (HAVE), refuse (SKIP), let a better-placed LAN
     * peer fetch it for us, or ask for the chunks we miss (WANT) and pull them.
     */
    internal fun onOffer(l: Link, msg: JSONObject) {
        val sent = Offer.parse(msg, l)
        val group = sent.place?.group
        if (group == null) {
            whenKnown(l.connection(), { setOf(sent.sha) }) { judge(l, sent) }
            return
        }
        val open = { clip.current()?.sha == group && agreementOn(group, sent) == null }
        val announcement = Triple(group, sent.seq, sent.from)
        val about = { if (open()) clip.currentShas() + sent.sha else setOf(sent.sha) }
        val left = whenKnown(l.connection(), about, read = open() && agreeing == announcement) { judge(l, sent) }
        if (left && open()) agreeing = announcement
    }

    /** [onOffer], once it is known which files are here. */
    private fun judge(l: Link, sent: Offer) {
        // The file's version arrives in the sender's clock and is read into this device's here,
        // once, through the link that delivered it, as a CLIP's ts is. Every later reader of this
        // offer (applying the file, forwarding it) then sees this device's clock.
        val c = l.connection()
        val sha = sent.sha
        if (!sent.wellFormed) {
            Logger.w("offer: malformed, from " + c.peerInfo.label + ", refused")
            c.sendJson(Wire.T_SKIP, Frames.shaMsg(sha).put("reason", "malformed offer"))
            return
        }
        val place = sent.place
        if (place != null) {
            onGroupOffer(l, sent, place)
            return
        }
        val original = if (sent.relayed) relayWaits.originalOf(l, sent) else null
        if (sent.relayed) {
            // A relay's OFFER answers this device's RELAY_ASK and is never a clip of its own, so one that
            // comes when nobody waits for it, because the file came another way or the walk moved on, is
            // at most told that the file is here. A relay offers a file twice, as it starts arriving
            // there and once it is complete, so the second one often finds the wait over.
            if (original == null) {
                if (cache.intact(sha) != null) have(c, sha)
                Logger.i("offer: " + sent.name + " from a relay this device is not waiting for, ignored")
                return
            }
        } else if (clip.seen(sent.seq, sent.from, sha)) {
            // A file's place in the seen-set, keyed by the sender's seq the way a clip is keyed by its
            // ts. An OFFER that has already been dealt with is not written to the clipboard and not
            // passed on, which is what stops a device coming back from a week offline and re-offering
            // last week's file into a network that has moved on. It is told when the file is here,
            // because whoever sent it counts the offer as open until it has an answer.
            if (cache.intact(sha) != null || ownFile(sha) != null) have(c, sha)
            Logger.i("offer: " + sent.name + " already seen, ignored")
            return
        }
        val o = if (original == null) sent else sent.at(original)
        // A file of a group, which only a relay offers by itself. It is no clip of its own.
        val member = o.place != null
        if (o.forwarded) Logger.i("offer: " + o.name + " (forwarded)")
        if (!member && agrees(sha, o)) {
            have(c, sha)
            return
        }
        val cached = cache.intact(sha)
        if (cached != null) {
            // The bytes are here, and whether the clip is news is for its version to say, exactly as
            // for a file that has just finished downloading: an offer can arrive long after the fact,
            // from a peer catching up or a file coming back round a network that is not a tree, and an
            // old one stays off the clipboard, while one the user has copied again goes onto it.
            have(c, sha)
            Logger.i("offer: " + o.name + " already cached, re-used " + cached.uri)
            if (member) groups.arrived(sha, cached.uri) else adopt(l, o, cached)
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
            c.sendJson(Wire.T_SKIP, Frames.shaMsg(sha).put("reason", "no size"))
            return
        }
        if (o.waived && !o.amount.within(c.fileLimit(device.config())))
            Logger.i("offer: " + o.name + " (" + o.size + " bytes) is over the limit, which its sender lifted for it")
        // A single file from this peer replaces any group it was still giving us.
        groups.drop(l, o)
        if (original != null) {
            // The relay we asked: WANT it from there. Its size was checked against our link to it
            // when it was chosen.
            if (!relayWaits.answered(l, sha, fetches.downloading(sha))) {
                Logger.i("offer: " + o.name + " from relay " + Node.shortId(l.peerDevice()) + ", already on its way")
                return
            }
            // Offered again with nothing arriving: a relay that drives the link holds a WANT for a
            // file it is still receiving, and offers it again once it has it.
            Logger.i("offer: " + o.name + " from relay " + Node.shortId(l.peerDevice()) + ", want directly")
            want(l, o)
            return
        }
        fetch(l, o)
    }

    /** Answer an OFFER of a file that is here, which no relay has to bring then either. */
    private fun have(c: LinkConnection, sha: String) {
        relayWaits.stopWaiting(sha)
        c.sendJson(Wire.T_HAVE, Frames.shaMsg(sha))
    }

    /**
     * Get one offered file: from the origin, or through the relay the election names, or refuse it
     * when it is over every link that could carry it.
     *
     * Relay election: an OFFER from outside the LAN that carries a recipient list is one several
     * nodes here are about to pull separately. Every node computes the same priority order over the
     * nodes that can carry the file, the best-placed one pulls from the origin and the rest ask it
     * to pass the file on; a RELAY_ASK going out is the whole of our part until the relay offers it
     * back to us.
     */
    private fun fetch(l: Link, o: Offer) {
        when (relayWaits.route(l, o)) {
            RelayWaits.Route.RELAY -> fetches.renew(o)
            RelayWaits.Route.SKIP -> skipOverLimit(l, o)
            RelayWaits.Route.DIRECT -> want(l, o)
        }
    }

    /**
     * Fetch a file from the peer at `l`, which stops the fetches of older clips. A group among those would
     * only sit there, and hold its files against the retention settings.
     */
    private fun want(l: Link, o: Offer) {
        groups.dropOlder(o)
        fetches.want(l, o)
    }

    /** A whole file is here: file it, and tell the originator and the peers this device relays it to. */
    private fun store(f: Fetch, uri: Uri) {
        val p = f.partial
        cache.put(f.sha, uri, p.name, p.mime, p.size)
        receipt(f)
        // Offer it to any waiters that asked us to relay it.
        relayServing.offerToWaiters(f.sha)
        activity.touch()
    }

    /** A file has been filed: it completes a group, or it is a clip of its own. */
    private fun arrived(f: Fetch, uri: Uri) {
        groups.arrived(f.sha, uri)
        // The OFFER it was fetched for says whether it is also a clip of its own, since a group it is
        // in can be older than that clip. A file of a group is none, also when the group has been
        // replaced since, and then stays in the folder.
        if (f.offer.place != null) return
        val p = f.partial
        adopt(f.origin, f.offer, FileRef(uri, p.name, p.mime, p.size, p.sha256))
        prune(f.sha)
    }

    /**
     * Hand a file this device has the bytes of to the clipboard, as the clip `o` offered, and pass it
     * on when it became this device's clip, as a received text is.
     *
     * The waiver stays with the file, so that this device passing it on, now or on a later catch-up,
     * passes the waiver on too.
     */
    private fun adopt(from: Link, o: Offer, ref: FileRef) {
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
        val l = peers.linkTo(f.offer.from) ?: return
        try {
            l.connection().sendJson(Wire.T_HAVE, Frames.shaMsg(f.sha))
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
        val keep = fetches.shas().toMutableSet()
        pushes.files().mapTo(keep) { it.sha256 }
        keep.addAll(clip.currentShas())
        keep.addAll(groups.memberShas())
        if (just != null) keep.add(just)
        val cfg = device.config()
        cache.prune(cfg.keepHours, cfg.keepMaxBytes, keep)
    }

    // ------------------------------------------------------------------ receiving a group of files

    /**
     * One member of a group. The group is decided on as a whole: its amount against this link's
     * limit, unless its originator lifted the limit, and its identity against what this device
     * already holds. Members are then fetched one at a time, in order, and the group goes onto the
     * clipboard when the last is in.
     *
     * Each member goes through the same relay election as a single file. A relay offers the member
     * it fetched as a single file, and [Groups.arrived] files it into its group by digest.
     */
    private fun onGroupOffer(l: Link, o: Offer, place: Offer.Place) {
        val c = l.connection()
        val sha = o.sha
        val id = place.group
        // Already on our clipboard: nothing to fetch, and the clipboard must not be written again.
        if (agrees(id, o)) {
            have(c, sha)
            return
        }
        val within = o.amount.within(c.fileLimit(device.config()))
        if (!within && relayWaits.candidates(o, c).isEmpty()) {
            val why = overLimit(c, o.amount, o.waived)
            c.sendJson(Wire.T_SKIP, Frames.shaMsg(sha).put("reason", why))
            if (place.index == 0) Logger.i("offer: a group skipped, $why")
            return
        }
        val added = groups.add(l, o, place)
        if (added.first) Logger.i("offer: a group of ${o.amount}" + when {
            within -> ""
            o.waived -> ", over the limit, which its sender lifted"
            else -> ", over the limit, so through a relay"
        })
        val here = onHand(o)
        if (here != null) {
            groups.here(added.group, place.index, here)
            have(c, sha)
        }
        groups.advance(added.group, added.again)
    }

    /**
     * Where the file of a group member's OFFER is on this device, or null. As for a single file, a copy of
     * this device's own answers for a group that is not going onto the clipboard, and one that is needs
     * files this device can put there.
     */
    private fun onHand(o: Offer): Uri? =
        cache.intact(o.sha)?.uri ?: if (clip.newer(o.ts, o.from)) null else ownFile(o.sha)?.uri

    /**
     * Every member of a group is here: put them all on the clipboard, and pass the group on where a
     * single file would go, under the originator's seq and `device`.
     */
    private fun applyGroup(g: GroupFetch) {
        val members = (0 until g.count).map { i ->
            val m = g.members.getValue(i)
            FileRef(g.uris.getValue(i), m.name, m.mime, m.size, m.sha)
        }
        val content = Content.Group(FileGroup(members, g.offer.waived))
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
        val has = o.to + o.from + Node.device()
        val to = peers.directPeers() + has
        for (peer in peers.links()) {
            if (!peer.isOpen() || peer === from || has.contains(peer.peerDevice())) continue
            try {
                announce(peer, content, o.seq, o.ts, o.from, to, forwarded = true)
            } catch (e: Exception) {
                Logger.i("forwarding " + content + " to " + peer.connection().peer + " failed: " + e)
            }
        }
    }

    // ------------------------------------------------------------------ serving a file

    /** The peer wants (part of) a file we offered, or one we still have: push the requested chunks. */
    internal fun onWant(c: LinkConnection, msg: JSONObject) {
        val sha = msg.optString("sha256")
        whenKnown(c, { setOf(sha) }) { serveWant(c, sha, msg) }
    }

    /** [onWant], once it is known whether the file is here. */
    private fun serveWant(c: LinkConnection, sha: String, msg: JSONObject) {
        if (!c.drivesTransfer()) {
            // The other end opens the streams on this link (LinkConnection.drivesTransfer), so there is
            // nothing to start: it will PULL, and Serving answers. Exactly what the PC does in
            // this position, and for the same reason.
            Logger.i("want: " + Frames.shortSha(sha) + ", waiting for " + c.peerInfo.label + "'s data connections")
            return
        }
        if (pushes.carries(sha, c)) {
            Logger.i("want: " + Frames.shortSha(sha) + " already uploading, ignored")
            return
        }
        val f = refFor(sha)
        if (f == null) {
            if (fetches[sha] != null && relayServing.relaying(sha)) {
                // A waiter's WANT for a file this device is still receiving as its relay. There is
                // nothing to push yet, and an ABORT would end the waiter's fetch; the offer that goes
                // out once the file is complete (RelayServing.offerToWaiters) brings its WANT again.
                Logger.i(c.peerInfo.label + " wants " + Frames.shortSha(sha) + ": still receiving it ourselves")
                return
            }
            Logger.w("want: " + Frames.shortSha(sha) + " not available any more")
            c.sendJson(Wire.T_ABORT, Frames.shaMsg(sha).put("reason", "not available any more"))
            return
        }
        pushes.want(Push(f, Ranges.of(msg.optJSONArray("ranges"), Wire.chunks(f.size)), c))
    }

    /**
     * A file no peer is waiting on any more from this offer: out of `offered`, which counts as
     * [outstanding], and into `sent`, which keeps it servable for a late re-WANT.
     */
    private fun retire(ref: FileRef) {
        synchronized(offered) {
            offered.remove(ref.sha256)
            sent[ref.sha256] = ref
            while (sent.size > OFFER_MEMORY) sent.remove(sent.keys.iterator().next())
        }
        // The files of a share are answered for one by one, and only the last answer can free anything.
        if (sweepDue.compareAndSet(false, true)) timer.schedule(SWEEP_MS) {
            sweepDue.set(false)
            sweepShares()
        }
    }

    /** Is a [sweepShares] on its way already? */
    private val sweepDue = AtomicBoolean()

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

    /**
     * A file this device has offered, recently sent, or holds in a clip, unless it is known to be gone or
     * changed. One of another app may still turn out not to be readable, which only opening it tells. A
     * received one gets into all three as well, by being passed on, and it counts only while it is unchanged.
     */
    private fun ownFile(sha: String): FileRef? {
        val f = synchronized(offered) { offered[sha] ?: sent[sha] }
            ?: clip.heldFiles().firstOrNull { it.sha256 == sha }
        return f?.takeIf { asItWas(it) }
    }

    /** Is this very file still what it was, whatever other copy of its content the cache may have? */
    private fun asItWas(f: FileRef): Boolean = !SharedFiles.isGone(ctx, f.uri) && !cache.outdated(f)

    /**
     * A file we can serve, wherever it is: one of our own, or in the cache.
     *
     * Neither is a fallback for the other. An offer stays
     * answerable until HAVE/SKIP/ABORT because a lost stream is re-asked for; a sent file stays
     * answerable because the far end may have lost its last chunk; and the cache answers a peer that
     * asks for something this device received rather than originated, which is how a file reaches a
     * third device at all.
     */
    private fun refFor(sha: String): FileRef? {
        // A received copy first, because this device can always read that one.
        return cache.intact(sha) ?: ownFile(sha)
    }

    // ------------------------------------------------------------------ the peer's answers

    internal fun onHave(c: LinkConnection, msg: JSONObject) {
        val sha = msg.optString("sha256")
        val f = answered(sha)
        CopyProgress.settled(c.peerDevice, sha)
        Logger.i("peer already has " + (if (f != null) f.name else Frames.shortSha(sha)) + ", nothing transferred")
    }

    internal fun onSkip(c: LinkConnection, msg: JSONObject) {
        val sha = msg.optString("sha256")
        val f = answered(sha)
        // Not coming to that device at all, so it is not one the copy is waiting for.
        CopyProgress.declined(c.peerDevice, sha)
        Logger.i("peer skipped " + (if (f != null) f.name else Frames.shortSha(sha)) + ": " + msg.optString("reason"))
    }

    /**
     * One peer answered an offer: it had the file, has it now, or will not take it. The file stays
     * servable, since the other peers fetch at their own pace and may still ask for it.
     */
    private fun answered(sha: String): FileRef? {
        val f: FileRef? = synchronized(offered) { offered[sha] }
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
        relayServing.dropWaiter(sha, l)
        val waitEnded = relayWaits.originAborted(sha, l)
        // Any relay of a live wait speaks for its own leg only: whether the file still exists is
        // what its RELAY_NO says, so its ABORT stops what it carries and nothing else, and the
        // walk keeps its way to the next source. So does a peer the fetch has moved away from, such
        // as a relay whose RELAY_NO came first and sent the walk back to the origin, because calling
        // the fetch off for its leg would stop the origin's push too.
        if (waitEnded || (!relayWaits.isWaiting(sha) && fetches[sha]?.origin === l)) {
            fetches.sourceAborted(sha)
        } else {
            relayWaits.legStopped(sha, l)
            fetches.stopOver(sha, c)
        }
    }

    // ------------------------------------------------------------------ stopping

    /** Everything in flight has to stop, `except` these files. A reload spares none. */
    internal fun abortAll(reason: String, except: Set<String> = emptySet()) {
        pushes.abort(reason, except)
        fetches.abort(reason, except)
        relayWaits.abortWaits(reason, except)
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
        groups.clear()
    }

    /** What there is still to come or to go, which decides how long a silence may last; see [outstanding]. */
    internal enum class Outstanding {
        NOTHING,

        /**
         * A transfer in either direction, a stream a peer pulls from here, an offer nobody has answered, or
         * a relay this device is. It can say so for longer than there is anything to wait for, because an
         * offer whose peer has left is never answered.
         */
        TRANSFER,

        /**
         * A file asked for that others have to get ready first. A relay may have to fetch all of it before
         * it passes on any, and a peer sends what it was asked for one file after another, so silence is
         * normal here for longer than it is in a transfer under way. So it is while this device reads a
         * file through, to tell whether it is what a peer offers.
         */
        PREPARING,
    }

    internal fun outstanding(): Outstanding = when {
        relayWaits.waiting() || fetches.awaited() || timer.verifying() -> Outstanding.PREPARING
        fetches.busy() || pushes.busy() || relayServing.busy() || serving.busy() ||
                synchronized(offered) { offered.isNotEmpty() } -> Outstanding.TRANSFER
        else -> Outstanding.NOTHING
    }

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

    private companion object {
        /** How many offered or sent files are remembered: a few groups' worth. */
        private const val OFFER_MEMORY = 256

        /** How long an answered offer waits for others before the shares are swept. */
        private const val SWEEP_MS = 1_000L
    }
}
