package io.github.lcebot.clipsync.sync

import android.content.Context
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.files.FileTimer
import io.github.lcebot.clipsync.files.Offer
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Frames
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.LinkConnection
import io.github.lcebot.clipsync.network.PeerRegistry
import io.github.lcebot.clipsync.security.Node
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * The files this device lets another one fetch for it, when several nodes on one LAN all want the same
 * thing from one node that is not on it.
 *
 * The problem relaying exists for: a PC on the internet offers a file to a phone and a tablet that sit
 * beside each other on Wi-Fi. Without this, both pull the whole file over the slow link and the PC
 * uploads it twice. With it, both ends of the LAN compute the *same* priority order from
 * fields that were already in HELLO: a node that can hold a connection while idle beats one that
 * cannot, a PC beats a tablet beats a phone, and `device` breaks ties, so the winner pulls from
 * the origin and the losers ask the winner to pass it on. The order is
 * total and computed identically everywhere, which is what lets them agree without an election
 * message.
 *
 * This is the loser's side: working out the order, and walking down it, one RELAY_ASK at a time, with
 * a timeout per step and one retry for a candidate that says "busy", falling back to the
 * origin when the list runs out, unless the file was called off, at its source or here. The winner's
 * side is [RelayServing].
 *
 * **What it does not do.** It never touches a chunk, a Partial or the cache, and it never
 * decides whether a file is wanted; that is [FileExchange], which it reaches through [Host]. It also
 * holds no clip state at all: a relay is about bytes, and whether those bytes end up on the clipboard
 * is somebody else's decision.
 *
 * **Locking.** It does not take the device lock and must not: the map here is a concurrent
 * one, and nothing in here is part of an invariant that spans another class. A [RelayWait] is
 * stepped from several threads (the control-frame thread of each link that answers, and the
 * [FileTimer] thread), so its fields are read and written only while holding the wait
 * itself. That lock never spans a call back into [Host] that could take another class's lock: the
 * fallback to the origin runs after it is released.
 */
internal class RelayWaits internal constructor(
    private val ctx: Context,
    private val device: DeviceState,
    private val peers: PeerRegistry,
    private val timer: FileTimer,
    private val host: Host,
) {

    /** What waiting for a relay needs from the file exchange it is part of. */
    internal interface Host {
        /** The ordinary WANT path, for when the walk gives up and falls back to the origin. */
        fun want(l: Link, offer: Offer)

        /** Refuse a file over this link's limit that no relay could take either. */
        fun skipOverLimit(l: Link, o: Offer)

        /** The file's source called it off, so this device's own fetch of it ends too. */
        fun sourceAborted(sha: String)

        /** The link this device fetches the file over, while it does. */
        fun fetchedOver(sha: String): Link?
    }

    /** What to do with an offered file, as [route] decides it. */
    internal enum class Route { RELAY, DIRECT, SKIP }

    companion object {
        /**
         * The two clocks on one step of the relay fallback walk. "Will not do it" comes back at once
         * as RELAY_NO and a relay that dies closes its link, so these only catch one that is alive
         * but stuck. The first covers the answer to RELAY_ASK, which a live link gives within a
         * fraction of a second. The second starts when the relay accepts and covers its starting to
         * pass the file on: its OFFER goes out with the first chunk it receives, which takes its own
         * WANT to the origin first. Once that OFFER is here neither clock runs: a relay that drives
         * the link holds a waiter's WANT until it has the whole file, so a long silence then is
         * normal, and a relay whose own fetch ends without the file says so with RELAY_NO (see
         * [RelayServing.fetchEnded]).
         */
        private const val RELAY_ASK_TIMEOUT_MS = 5_000L
        private const val RELAY_START_TIMEOUT_MS = 15_000L

        /**
         * A RELAY_ASK: the hash, and what the limits are checked against, a group's total and number of
         * files for one of its files.
         *
         * These are what lets a candidate say no *now*. Without it a relay that could never
         * accept the file, because it is over its own limit, has nothing to answer until it has
         * seen the file, so the asker waits out [RELAY_ASK_TIMEOUT_MS] at every candidate, all of
         * it avoidable by sending what is already in the OFFER header.
         */
        private fun relayAsk(rw: RelayWait): JSONObject {
            // `from` is the originator the relay has to fetch from, so it can check its own link to
            // it; the waiver, when the originator lifted the limits, lifts them for the relay too.
            val o = rw.offer
            val m = Frames.shaMsg(rw.sha256).put("size", o.amount.bytes).put("files", o.amount.files).put("from", rw.source)
            if (o.waived) m.put("limit_waived", true)
            return m
        }
    }

    /**
     * The devices that can bring the file `o` offers here over [origin]'s link, or another way, best first,
     * see [RelayElection].
     *
     * A LAN peer counts only with a link to the origin, as its roster reports it: one that names none
     * cannot fetch from it. This device is rated by the frozen values every HELLO of its own declares,
     * because that is how every peer rates it (see [Node.election]).
     */
    internal fun candidates(o: Offer, origin: LinkConnection): List<String> {
        val cfg = device.config()
        val me = Node.election(ctx)
        val ways = ArrayList<RelayElection.Way>()
        for (peer in peers.links()) {
            val pid = peer.peerDevice()
            if (!peer.isOpen() || pid == o.from) continue
            val pc = peer.connection()
            if (!pc.peerInfo.lan || !o.to.contains(pid)) continue
            val leg = peers.leg(pid, o.from) ?: continue
            ways.add(RelayElection.Way(RelayCandidate(pid, pc.peerInfo.persistent, pc.peerInfo.type),
                    pc.fileLimit(cfg).and(leg)))
        }
        return RelayElection.order(
            fetcher = RelayCandidate(Node.device(), me.persistent, me.type),
            origin = RelayCandidate(o.from, origin.peerInfo.persistent, origin.peerInfo.type),
            sameLan = origin.peerInfo.lan, direct = origin.fileLimit(cfg),
            ways = ways, amount = o.amount, waived = o.waived,
        ).map { it.device }
    }

    // ------------------------------------------------------------------ waiting

    /**
     * State for a file we are waiting on a relay to provide.
     *
     * A wait is in force for as long as it is the one in [waits]. It leaves when the file is
     * here, when the walk hands over to the origin, and when the file is called off, by its origin or
     * by this device. A walk under way on another thread stops at its next step once it has.
     *
     * @param offer  the originator's OFFER, for the version the file is judged at once it is here and
     *               for a later WANT to the origin. The newest when the file was offered again.
     * @param origin the link to the device whose OFFER started the wait
     */
    private class RelayWait(
        @Volatile var offer: Offer,
        @Volatile var origin: Link,
        val candidates: List<String>,       // their devices, best first (walk order)
    ) {
        val sha256: String = offer.sha
        val source: String = offer.from     // whom a relay fetches from, which is what `candidates` is for
        var nextIdx = 0                     // current position in the fallback walk
        var askTime = 0L                    // Clock.sinceBoot the current step started
        var timeout = 0L                    // how long that step may take
        var over: Link? = null              // the current relay offered it over this link, and it is on its way
        val failed: MutableSet<String> = HashSet()
        var retried = false                 // whether the current busy candidate was retried once
    }

    /** Files we are waiting on a relay to provide, keyed by sha256. */
    private val waits: MutableMap<String, RelayWait> = ConcurrentHashMap()

    /** Does this device wait for a relay to pass a file on, or to say whether it will? */
    internal fun waiting(): Boolean = !waits.isEmpty()

    /**
     * When [offer] is the relay we asked, answering: the originator's OFFER of the file, else null.
     *
     * The caller takes the version, the originator and the place in a group from it, none of which a
     * relay's OFFER names: this device read them from the originator itself, while a relay that held the
     * file before it was asked may not know which clip it was of.
     *
     * Only for a [relayed][Offer.relayed] one. Any other OFFER from the same device is news of a clip,
     * which its user copied there or which it passes on.
     */
    internal fun originalOf(l: Link, offer: Offer): Offer? {
        val rw = waits[offer.sha] ?: return null
        return synchronized(rw) { if (l.peerDevice() == currentRelayFor(rw)) rw.offer else null }
    }

    /**
     * The relay we asked has offered the file over [l], and the caller WANTs it from there. The wait
     * stays until the file is here, so that a relay lost halfway, or one whose own fetch failed, still
     * moves the walk on and in the end back to the origin, where the partial file resumes.
     *
     * @param coming whether this device is pulling the file already
     * @return false when there is nothing to WANT from it: the same relay offers again what is on its way, or
     *   the walk has just moved past it, having told it to stop
     */
    internal fun answered(l: Link, sha: String, coming: Boolean): Boolean {
        val rw = waits[sha] ?: return false
        synchronized(rw) {
            if (waits[sha] !== rw || l.peerDevice() != currentRelayFor(rw)) return false
            if (rw.over != null && coming) return false
            rw.over = l
        }
        return true
    }

    /**
     * No relay has to bring [sha]: it is here, whichever way it came, or this device called it off.
     * With the wait gone the origin is not asked for it either, and a later OFFER of the same file
     * starts from the beginning.
     */
    internal fun stopWaiting(sha: String) {
        waits.remove(sha)
    }

    /**
     * The link of the device that offered [sha], while a relay is to bring it. It has offered the file here as
     * well, so it has to hear when this device calls it off.
     */
    internal fun originOf(sha: String): Link? = waits[sha]?.origin

    /**
     * A newer clip is here or on its way, or the settings are reloaded: the files that `over` picks by
     * their offers are not worth waiting for. [Fetches] ends the waits of what is already on its way;
     * these are the ones a relay has only been asked for. The relay is told, or it would offer the file
     * here all the same, and so is the origin, which counts on an answer.
     */
    internal fun abortWaits(reason: String, over: (Offer) -> Boolean) {
        for (rw in ArrayList(waits.values)) {
            if (!over(rw.offer)) continue
            val pid = synchronized(rw) {
                if (waits.remove(rw.sha256, rw)) currentRelayFor(rw) else null
            } ?: continue
            tellToStop(pid, rw.sha256, reason)
            Frames.skip(rw.origin, rw.sha256, reason)
        }
    }

    /** Tell the relay `pid` that this device waits for `sha` from it no more. */
    private fun tellToStop(pid: String, sha: String, reason: String) {
        val l = peers.linkTo(pid) ?: return
        try {
            l.connection().sendJson(Wire.T_ABORT, Frames.shaMsg(sha).put("reason", reason))
            Logger.i("relay: told " + Node.shortId(pid) + " to stop " + Frames.shortSha(sha) + ": " + reason)
        } catch (e: Exception) {
            Logger.i("relay: telling " + Node.shortId(pid) + " to stop failed: " + e)
        }
    }

    /** Is this device waiting on a relay for [sha]? */
    internal fun isWaiting(sha: String): Boolean = waits.containsKey(sha)

    /**
     * [l]'s peer stopped passing [sha] on to this device, or this device's fetch from it failed, while
     * the wait goes on. When it is the current relay and the file was on its way, the start clock runs
     * again, so that a RELAY_NO decides the wait if one comes and the walk moves on if none does: a
     * relay that already had the whole file has dropped this device as a waiter and sends none.
     *
     * A closed link is left to its teardown, which asks the same relay again over its other link when
     * there is one, see [onLinkGone].
     */
    internal fun legStopped(sha: String, l: Link) {
        if (!l.isOpen()) return
        val rw = waits[sha] ?: return
        val pid = l.peerDevice()
        synchronized(rw) {
            if (pid != currentRelayFor(rw) || rw.over == null) return
            rw.over = null
            armTimeout(rw, pid, RELAY_START_TIMEOUT_MS)
        }
        Logger.i("relay: " + Frames.shortSha(sha) + " stopped coming from " + Node.shortId(pid) + ", waiting for its answer")
    }

    /**
     * Decide where an offered file comes from: the origin, the relay the election names (a
     * RELAY_ASK goes out, or is already out), or nowhere, when it is over every link that could
     * carry it.
     *
     * A file offered again while a relay is at work on it stays with that relay. The wait takes the
     * newer version over: the user copied the same file again, possibly after something else.
     *
     * Every way a relay can fail (declining, timing out, its link dropping) moves the walk on, so a
     * stale view of who reaches whom costs time, never the file.
     */
    internal fun route(l: Link, offer: Offer): Route {
        val sha = offer.sha
        val waiting = waits[sha]
        if (waiting != null && renew(waiting, l, offer)) return Route.RELAY
        val candidateIds = candidates(offer, l.connection())
        if (candidateIds.isEmpty()) return Route.SKIP
        val best = candidateIds[0]
        if (best == Node.device() || best == offer.from) return Route.DIRECT
        // A higher-priority LAN peer should relay; ask it.
        val wait = RelayWait(offer, l, candidateIds)
        waits[sha] = wait
        askRelay(wait)
        return Route.RELAY
    }

    /**
     * The file [rw] waits for is offered again over [l].
     *
     * The origin's link is replaced only by another link to the same device, for one that has
     * reconnected: the candidates were chosen for that device. When the origin is gone and another
     * device offers the file, the wait ends, because it would have nowhere to fall back to.
     *
     * @return false when the wait has ended, so this offer needs a route of its own
     */
    private fun renew(rw: RelayWait, l: Link, offer: Offer): Boolean {
        synchronized(rw) {
            if (waits[rw.sha256] !== rw) return false
            val older = offer.olderThan(rw.offer)
            if (l.peerDevice() == rw.origin.peerDevice()) {
                rw.origin = l
            } else if (!older && !rw.origin.isOpen()) {
                waits.remove(rw.sha256, rw)
                return false
            }
            if (!older) rw.offer = offer
            return true
        }
    }

    /** @return the `device` of the relay we are currently asking, or null. */
    private fun currentRelayFor(rw: RelayWait): String? {
        if (rw.nextIdx < rw.candidates.size) {
            val pid = rw.candidates[rw.nextIdx]
            if (pid != Node.device() && pid != rw.origin.peerDevice()) return pid
        }
        return null
    }

    /**
     * Walk the candidate list: send RELAY_ASK to the next viable candidate, or fall back to the
     * origin when the list is exhausted.
     */
    private fun askRelay(rw: RelayWait) {
        val exhausted = synchronized(rw) { stepWalk(rw) }
        if (exhausted) fallBackToOrigin(rw)
    }

    /**
     * Start the clock on the current step of the walk: [cid] has [ms] to answer the ask, or once it
     * has accepted, to start passing the file on. Each step arms its own timer, and a timer that
     * finds a later step in place does nothing.
     */
    private fun armTimeout(rw: RelayWait, cid: String, ms: Long) {
        synchronized(rw) {
            rw.askTime = Clock.sinceBoot()
            rw.timeout = ms
        }
        timer.schedule(ms + 500) {
            val timedOut = synchronized(rw) {
                noteFetch(rw, cid)
                waits[rw.sha256] === rw && rw.over == null && rw.askTime > 0 &&
                    Clock.sinceBoot() - rw.askTime >= rw.timeout && pass(rw, cid)
            }
            if (!timedOut) return@schedule
            Logger.i("relay: " + Node.shortId(cid) + " timed out for " + Frames.shortSha(rw.sha256))
            // It may have accepted, and would keep this device as a waiter for as long as the link is up.
            tellToStop(cid, rw.sha256, "it did not start in time")
            askRelay(rw)
        }
    }

    /**
     * The file may be on its way from the relay [cid] although its clock runs: a fetch that failed says so in
     * [legStopped], and the relay may have offered the file once more, and a new fetch begun, just before that.
     * Asked as the clock runs out rather than there, where the new one may not be known yet. Under the wait's
     * lock.
     */
    private fun noteFetch(rw: RelayWait, cid: String) {
        if (rw.over != null || waits[rw.sha256] !== rw || cid != currentRelayFor(rw)) return
        rw.over = host.fetchedOver(rw.sha256)?.takeIf { it.peerDevice() == cid }
    }

    /**
     * One step of the walk, under the wait's lock: ask the next viable candidate and return false,
     * or return true when the list is exhausted and the origin is the only source left. A wait that is
     * over takes no step.
     */
    private fun stepWalk(rw: RelayWait): Boolean {
        while (rw.nextIdx < rw.candidates.size) {
            if (waits[rw.sha256] !== rw) return false
            val cid = rw.candidates[rw.nextIdx]
            if (cid == Node.device() || cid == rw.origin.peerDevice()) break // reached self or origin
            if (cid !in rw.failed && question(rw, cid)) {
                rw.retried = false
                return false
            }
            pass(rw, cid)
        }
        return true
    }

    /**
     * Put the file to the relay [cid] and start the clock on its answer, under the wait's lock.
     *
     * @return false when it cannot be asked, for want of an open link or because the send failed
     */
    private fun question(rw: RelayWait, cid: String): Boolean {
        val relay = peers.linkTo(cid)
        if (relay == null || !relay.isOpen()) return false
        try {
            relay.connection().sendJson(Wire.T_RELAY_ASK, relayAsk(rw))
        } catch (e: Exception) {
            Logger.w("relay: could not ask " + Node.shortId(cid) + " for " + Frames.shortSha(rw.sha256) + ": " + e)
            return false
        }
        rw.over = null
        armTimeout(rw, cid, RELAY_ASK_TIMEOUT_MS)
        Logger.i("relay: asking " + Node.shortId(cid) + " to relay " + Frames.shortSha(rw.sha256))
        return true
    }

    /**
     * Give up on the relay [cid] and move the walk past it, under the wait's lock.
     *
     * @return false when the wait is not on that relay, whose failure then says nothing about the
     *   current step
     */
    private fun pass(rw: RelayWait, cid: String): Boolean {
        if (cid != currentRelayFor(rw)) return false
        rw.failed.add(cid)
        rw.nextIdx++
        return true
    }

    /** The candidate list is exhausted, so WANT from the origin. */
    private fun fallBackToOrigin(rw: RelayWait) {
        // Only the first thread to find the list exhausted falls back; a second one finds the wait
        // already gone and must not ask the origin twice. A wait that ended because the file was
        // called off is gone too, by the same removal, so the origin is never asked for it.
        // Under the wait's lock, so that a newer offer either is in it by then or finds it gone.
        val (offer, origin) = synchronized(rw) {
            if (!waits.remove(rw.sha256, rw)) return
            Pair(rw.offer, rw.origin)
        }
        if (!origin.isOpen()) return
        try {
            if (!offer.amount.fits(origin.connection().fileLimit(device.config()), offer.waived)) {
                // Over our own link's limit: no relay took it, and we may not fetch it ourselves.
                host.skipOverLimit(origin, offer)
                return
            }
            host.want(origin, offer)
            Logger.i("relay: fell back to origin for " + Frames.shortSha(rw.sha256))
        } catch (e: Exception) {
            Logger.w("relay: fallback to origin failed: " + e.message)
        }
    }

    /** Relay accepted our request; wait for its OFFER. */
    internal fun onRelayOk(l: Link, msg: JSONObject) {
        val sha: String = msg.optString("sha256")
        // Only that we are still waiting on this sha matters; an OK for a wait that has since been
        // satisfied or abandoned is stale and says nothing worth logging.
        val rw = waits[sha] ?: return
        val pid = l.peerDevice()
        synchronized(rw) {
            // Under the wait's lock, where its steps are taken, so that an answer which comes as the
            // relay times out cannot take the clock from the candidate asked next.
            if (pid != currentRelayFor(rw)) return
            // Its OFFER comes with the first chunk it receives; originalOf() recognises it and the
            // caller WANTs directly. Until then the second clock runs.
            armTimeout(rw, pid, RELAY_START_TIMEOUT_MS)
        }
        Logger.i("relay: " + Node.shortId(pid) + " accepted relay for " + Frames.shortSha(sha))
    }

    /**
     * The relay declined, or, once it had accepted, its own fetch failed: walk to the next
     * candidate. A "busy" answer to the ask gets one retry instead, and an "aborted" one, the
     * relay's source having called the file off, ends the wait with no fallback to the origin.
     */
    internal fun onRelayNo(l: Link, msg: JSONObject) {
        val sha: String = msg.optString("sha256")
        val reason: String = msg.optString("reason", "")
        val rw = waits[sha] ?: return
        val pid = l.peerDevice()
        if (Fetch.End.ABORTED.relayNo == reason) {
            // Removed under the wait's lock, where every step of the walk is taken: a walk that
            // passed this relay first leaves the answer stale, and one that would pass it later
            // finds the wait gone and cannot fall back.
            val ended = synchronized(rw) { pid == currentRelayFor(rw) && waits.remove(sha, rw) }
            if (!ended) return
            Logger.i("relay: " + Node.shortId(pid) + " says " + Frames.shortSha(sha) + " was called off at its source")
            // The origin may have told the relay alone, and this device was offered the file as well.
            Frames.skip(rw.origin, sha, "called off at its source")
            host.sourceAborted(sha)
            return
        }
        val retry = synchronized(rw) {
            // Only the relay the wait is on can move it: an answer from one the walk has already
            // passed is late and says nothing about the current step.
            if (pid != currentRelayFor(rw)) return
            Logger.i("relay: " + Node.shortId(pid) + " declined " + Frames.shortSha(sha) + ": " + reason)
            if ("busy" == reason && rw.over == null && !rw.retried) {
                rw.retried = true
                true
            } else {
                pass(rw, pid)
                false
            }
        }
        if (!retry) {
            askRelay(rw)
            return
        }
        // One retry after a short jittered delay (the candidate may be about to become the relay).
        val jitter = 500 + (Math.random() * 1000).toLong()
        timer.schedule(jitter) {
            val walkOn = synchronized(rw) {
                // The step may have timed out in the meantime, and the walk have gone on to the next
                // candidate, whose turn this must not take. Or the relay has the file by now and is
                // passing it on, and has nothing left to be asked.
                if (waits[sha] !== rw || currentRelayFor(rw) != pid || rw.over != null) return@schedule
                !question(rw, pid) && pass(rw, pid)
            }
            if (walkOn) askRelay(rw)
        }
    }

    /**
     * [l]'s peer called [sha] off. When that peer is the origin of a wait for it, the file is
     * withdrawn at its source and no relay can bring it either: the wait ends, and the origin is
     * not asked for it again.
     *
     * @return whether a wait ended
     */
    internal fun originAborted(sha: String, l: Link): Boolean {
        val rw = waits[sha] ?: return false
        val pid = l.peerDevice()
        if (pid != rw.origin.peerDevice() || !waits.remove(sha, rw)) return false
        Logger.i("relay: origin " + Node.shortId(pid) + " called off " + Frames.shortSha(sha) + ", stopped waiting")
        return true
    }

    /**
     * A peer went away: walk past it in every relay wait that was counting on it.
     *
     * Called once per peer, by whoever let it go, so a candidate is never marked failed twice.
     */
    internal fun onPeerGone(pid: String) {
        for (rw in ArrayList(waits.values)) {
            if (synchronized(rw) { pass(rw, pid) }) askRelay(rw)
        }
    }

    /**
     * A link went away: ask again over another link if the file was coming over this one.
     *
     * Called once per link, from its teardown. A release that let the peer go, there or earlier,
     * has walked past it with [onPeerGone], so nothing here asks it again. A relay that stays connected
     * through another link gets the same ask again over that one when the file was coming over this
     * link. It dropped this device as a waiter with the old link and this device's fetch from it
     * ended there, so nobody would send RELAY_NO, and the fetching stage runs no clock.
     */
    internal fun onLinkGone(l: Link) {
        val pid = l.peerDevice()
        for (rw in ArrayList(waits.values)) {
            val again = synchronized(rw) { pid == currentRelayFor(rw) && rw.over === l }
            if (again) askRelay(rw)         // stepWalk asks the same candidate, over its live link
        }
    }
}
