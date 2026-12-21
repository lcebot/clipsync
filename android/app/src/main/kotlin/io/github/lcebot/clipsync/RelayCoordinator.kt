package io.github.lcebot.clipsync

import android.content.Context

import org.json.JSONArray
import org.json.JSONObject

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Who fetches a file for whom, when several nodes on one LAN all want the same thing from one node
 * that is not on it.
 *
 * The problem it exists for: a PC on the internet offers a file to a phone and a tablet that sit
 * beside each other on Wi-Fi. Without this, both pull the whole file over the slow link and the PC
 * uploads it twice. With it, both ends of the LAN compute the *same* priority order from
 * fields that were already in HELLO: a node that can hold a connection while idle beats one that
 * cannot, a PC beats a tablet beats a phone, and the session breaks ties, so the winner pulls from
 * the origin and the losers ask the winner to pass it on. The order is
 * total and computed identically everywhere, which is what lets them agree without an election
 * message.
 *
 * Three things follow, and this class owns all three:
 *
 * - **asking** (`relayWaits`): a walk down the candidate list, one RELAY_ASK at a time,
 *   with a timeout per step and one retry for a candidate that says "busy", falling back to the
 *   origin when the list runs out, unless the file was called off at its source;
 * - **accepting** (`relayAccepted`): a set of waiting links per hash, which this device
 *   will OFFER the file to, as soon as the *first chunk* lands, not when the file is
 *   complete, so a relayed file moves through rather than being stored and forwarded, and will
 *   tell with RELAY_NO when its own fetch ends without the file, and whether its source called
 *   the file off;
 * - **saying so**: [relayingCount] is what the UI shows as "Relay (n)", and
 *   [busy] is what stops a screen-off disconnect dropping a relay mid-flight.
 *
 * **What it does not do.** It never touches a chunk, a Partial or the cache directly, it never
 * decides whether a file is wanted, and it does not own the pull that streams a relayed file out;
 * all of that is [FileExchange], which it reaches through [Host]. It also holds no clip
 * state at all: a relay is about bytes, and whether those bytes end up on the clipboard is somebody
 * else's decision.
 *
 * **Locking.** It does not take the device lock and must not: every map here is a concurrent
 * one, and nothing in here is part of an invariant that spans another class. A [RelayWait] is
 * stepped from several threads (the control-frame thread of each link that answers, and the
 * `clipsync-relay` timer thread), so its fields are read and written only while holding the wait
 * itself. That lock never spans a call back into [Host] that could take another class's lock: the
 * fallback to the origin runs after it is released. The one invariant that does span, that a hash with an
 * empty waiter set is a finished relay and not a busy one, is stated in [busy] and in
 * [onLinkGone] and is maintained entirely inside this file.
 */
internal class RelayCoordinator internal constructor(private val ctx: Context, private val host: Host) {

    /** What the relay needs from the file exchange it is part of. */
    internal interface Host {
        fun config(): Config

        /** Every live link. */
        fun links(): Iterable<Link>

        /** The live link to one peer session, or null. */
        fun linkTo(peerSession: String?): Link?

        /** A file we can serve, wherever it is: still offered, recently sent, or in the cache. */
        fun refFor(sha: String): Files.Ref?

        /** Remember this file as offered, so a WANT for it can be answered. */
        fun rememberOffered(sha: String, f: Files.Ref)

        /**
         * The OFFER header this file arrived with, or null, for its originator's seq and from and
         * its version, whose ts is already in this device's clock.
         */
        fun inboundOffer(sha: String): JSONObject?

        /** Is the complete file already in the cache? */
        fun cached(sha: String): Boolean

        /** The in-progress download of this hash, or null. */
        fun partial(sha: String): Files.Partial?

        /** Finalise a complete Partial: it lands in the cache and the waiters are offered it. */
        fun finishDownload(l: Link?, p: Files.Partial)

        /** The ordinary WANT path, for when the walk gives up and falls back to the origin. */
        fun wantFromPeer(l: Link, sha: String, name: String, hdr: JSONObject, size: Long)

        /** Was this file last WANTed over [l]? */
        fun wantedOver(sha: String, l: Link): Boolean

        /**
         * The limit of `via`'s link to `to`, from the roster `via` reported, or null when it
         * reported no such link: then it cannot fetch from `to` at all.
         */
        fun leg(via: String, to: String): Long?

        /** Refuse a file over this link's limit that no relay could take either. */
        fun skipOverLimit(l: Link, sha: String, name: String, size: Long)

        /** Has the transfer of this file been called off here, by either end? */
        fun isAborted(sha: String): Boolean

        /** A new fetch of this file starts: whatever was called off before does not apply to it. */
        fun clearAbort(sha: String)

        /** The file's source called it off: note it, and end the fetch if nothing else will. */
        fun sourceAborted(sha: String)
    }

    /** What to do with an offered file, as [route] decides it. */
    internal enum class Route { RELAY, DIRECT, SKIP }

    companion object {
        // ------------------------------------------------------------------ election

        /**
         * Priority key for relay election.  Lower array = higher priority; elements are compared
         * left to right, and the session breaks ties (lower session wins).  The order is total, so every
         * node computes the same answer from the same HELLO fields without exchanging an election
         * message.
         *
         * Battery is not in it. A relay on low battery refuses RELAY_ASK on its live reading and the
         * walk moves on, so the order does not need it, and leaving it out keeps the order the same
         * on every node however batteries move between one HELLO and the next.
         */
        internal fun priorityKey(persistent: Boolean, type: String): IntArray {
            val typeRank = if ("pc" == type) 2 else if ("tablet" == type) 1 else 0
            return intArrayOf(if (persistent) 0 else 1, -typeRank)
        }

        internal fun comparePriority(a: IntArray, sessionA: String, b: IntArray, sessionB: String): Int {
            for (i in 0 until Math.min(a.size, b.size)) {
                val c = Integer.compare(a[i], b[i])
                if (c != 0) return c
            }
            return sessionA.compareTo(sessionB)
        }

        /**
         * The two clocks on one step of the relay fallback walk. "Will not do it" comes back at once
         * as RELAY_NO and a relay that dies closes its link, so these only catch one that is alive
         * but stuck. The first covers the answer to RELAY_ASK, which a live link gives within a
         * fraction of a second. The second starts when the relay accepts and covers its starting to
         * pass the file on: its OFFER goes out with the first chunk it receives, which takes its own
         * WANT to the origin first. Once that OFFER is here neither clock runs: a relay that drives
         * the link holds a waiter's WANT until it has the whole file, so a long silence then is
         * normal, and a relay whose own fetch ends without the file says so with RELAY_NO (see
         * [fetchEnded]).
         */
        private const val RELAY_ASK_TIMEOUT_MS = 5_000L
        private const val RELAY_START_TIMEOUT_MS = 15_000L

        /**
         * A RELAY_ASK: the hash, and how big the thing is.
         *
         * The size is what lets a candidate say no *now*. Without it a relay that could never
         * accept the file, because it is over its own limit, has nothing to answer until it has
         * seen the file, so the asker waits out [RELAY_ASK_TIMEOUT_MS] at every candidate, all of
         * it avoidable by sending a number that is already in the OFFER header.
         */
        private fun relayAsk(rw: RelayWait): JSONObject {
            // `from` is the originator the relay has to fetch from, so it can check its own link to
            // it; the waiver, when the originator lifted the limits, lifts them for the relay too.
            val m = Frames.shaMsg(rw.sha256).put("size", rw.size).put("from", rw.offerHdr.optString("from", ""))
            if (rw.waived) m.put("limit_waived", true)
            return m
        }
    }

    /**
     * Compute the candidate list for relay election, sorted by priority (best first).
     *
     * Only nodes that can carry the file are in it: this device and the origin when our own link to
     * the origin takes `size`, and a LAN peer when its link to the origin, as its roster reports it,
     * and its link to us both do. A peer whose roster names no link to the origin cannot fetch from
     * it, so it is no candidate at all. With the limits lifted, every one of them can.
     */
    internal fun buildCandidateList(offerFrom: String, originConn: Connection, recipients: Set<String>,
                                    size: Long, waived: Boolean): List<String> {
        val cfg = host.config()
        val direct = waived || size <= FileExchange.limitFor(cfg, originConn)
        // Each candidate: [session, persistent, type].
        val cands = ArrayList<Array<String>>()
        // Me, by the frozen values every HELLO of mine declares: that is how every peer rates
        // this device (see Node.frozen).
        if (direct) {
            val me = Node.election(ctx)
            cands.add(arrayOf(Node.session(), me.persistent.toString(), me.type))
        }
        // Origin, if on LAN.
        if (originConn.lanPeer && direct) {
            cands.add(arrayOf(offerFrom, originConn.peerPersistent.toString(), originConn.peerType))
        }
        // LAN peers that are in the recipient list.
        for (peer in host.links()) {
            val peerSession = peer.peerSession()
            if (!peer.isOpen() || peerSession == null || peerSession == offerFrom) continue
            val pc = peer.connection()
            if (!pc.lanPeer || !recipients.contains(peerSession)) continue
            val leg = host.leg(peerSession, offerFrom) ?: continue
            val mine = FileExchange.limitFor(cfg, pc)
            val cap = if (leg > 0) Math.min(mine, leg) else mine
            if (waived || size <= cap) {
                cands.add(arrayOf(peerSession, pc.peerPersistent.toString(), pc.peerType))
            }
        }
        cands.sortWith { a, b ->
            comparePriority(
                priorityKey(java.lang.Boolean.parseBoolean(a[1]), a[2]), a[0],
                priorityKey(java.lang.Boolean.parseBoolean(b[1]), b[2]), b[0])
        }
        val sessions = ArrayList<String>()
        for (c in cands) sessions.add(c[0])
        return sessions
    }

    // ------------------------------------------------------------------ waiting

    /**
     * State for a file we are waiting on a relay to provide.
     *
     * @param size   what the candidates were checked against: a group's total for one of its files
     * @param waived the originator lifted the limits
     * @param direct this device may fetch from the origin itself once the walk runs out; when not,
     *               the walk ends in a SKIP to the origin
     */
    private class RelayWait(
        val sha256: String,
        val offerHdr: JSONObject,           // the original OFFER header, for a later WANT to the origin
        val origin: Link?,                  // who sent the OFFER
        val candidates: List<String>,       // priority-sorted sessions (walk order)
        val size: Long,
        val waived: Boolean,
        val direct: Boolean,
    ) {
        var nextIdx = 0                     // current position in the fallback walk
        var askTime = 0L                    // SystemClock.elapsedRealtime the current step started
        var timeout = 0L                    // how long that step may take
        var fetching = false                // the current relay has offered it and it is on its way
        val failed: MutableSet<String?> = HashSet()
        var retried = false                 // whether the current busy candidate was retried once
    }

    /** Files we are waiting on a relay to provide, keyed by sha256. */
    private val relayWaits: MutableMap<String, RelayWait> = ConcurrentHashMap()

    /** Relay requests we accepted: sha mapped to the set of waiter Links that will receive the OFFER. */
    private val relayAccepted: MutableMap<String, MutableSet<Link>> = ConcurrentHashMap()

    /** Shas we relay with the limits lifted, which our offers to the waiters pass on. */
    private val relayWaived: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Where the relay's delayed work runs. **Not the main looper.**
     *
     * Both the step timeout and the busy retry end in a socket write, and a socket write on the
     * main thread throws NetworkOnMainThreadException. Every candidate in the walk after the first,
     * and the origin fallback itself, depends on this timer running off the main looper, because a relay
     * that had to retry or fall back at all would otherwise fail silently right when the fallback
     * path is what it needs most.
     *
     * It is also the phone's only background timer for file work, which is why
     * [FileExchange]'s debounced re-ask runs on it through [schedule] rather than
     * starting a second one: one thread, one shutdown, and the same "never the main looper" rule
     * enforced in one place instead of two. Both kinds of work end in a short socket write and are
     * rare (a relay that had to fall back, a stream that ended with the file incomplete), so sharing
     * the thread costs nothing that a second thread would buy.
     */
    private val relayTimer: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            val t = Thread(r, "clipsync-relay")
            t.isDaemon = true
            t
        }

    /**
     * Run `r` on the background timer after `delayMs`.
     *
     * @return false when the timer is gone (the service is being destroyed), so a caller that keeps
     *         a "one timer armed for this file" flag can drop it again instead of leaving a flag
     *         behind that nothing will ever clear.
     */
    internal fun schedule(r: Runnable, delayMs: Long): Boolean {
        try {
            relayTimer.schedule(r, delayMs, TimeUnit.MILLISECONDS)
            return true
        } catch (e: RejectedExecutionException) {
            return false       // shutdown() ran; nothing left to re-ask on
        }
    }

    internal fun shutdown() {
        relayTimer.shutdownNow()
    }

    /** How many files this device is actually relaying: hashes that still have a waiter. */
    internal fun relayingCount(): Int {
        var n = 0
        for (w in relayAccepted.values) if (!w.isEmpty()) n++
        return n
    }

    /**
     * Is a relay this device accepted still outstanding?
     *
     * A non-empty *set*, not a non-empty map, because a key whose waiters have all gone is a
     * finished relay, not an outstanding one, and treating it as outstanding would hold the device
     * "busy" indefinitely. [onLinkGone] removes those keys; this is the belt to that pair of
     * braces.
     */
    internal fun busy(): Boolean {
        for (w in relayAccepted.values) if (!w.isEmpty()) return true
        return false
    }

    /** Are there waiters for this hash, i.e. is this device relaying it? */
    internal fun hasWaiters(sha: String): Boolean {
        return relayAccepted.containsKey(sha)
    }

    /**
     * Is this OFFER the relay we asked, answering? Its seq and from are the originator's, so it
     * carries the seen-set key the originator's OFFER already put there; the caller must not drop it
     * as seen.
     */
    internal fun isFromRelay(l: Link, sha: String): Boolean {
        val rw = relayWaits[sha] ?: return false
        val lid = l.peerSession() ?: return false
        return lid == currentRelayFor(rw)
    }

    /**
     * The relay we asked has offered the file, and the caller WANTs it from there. The wait stays
     * until the file is here, so that a relay lost halfway, or one whose own fetch failed, still
     * moves the walk on and in the end back to the origin, where the partial file resumes.
     *
     * @return false for the same relay offering it again
     */
    internal fun relayAnswered(sha: String): Boolean {
        val rw = relayWaits[sha] ?: return true
        synchronized(rw) {
            if (rw.fetching) return false
            rw.fetching = true
        }
        return true
    }

    /** The file is here, whichever way it came. */
    internal fun relayDone(sha: String) {
        relayWaits.remove(sha)
    }

    /** Is this device waiting on a relay for [sha]? */
    internal fun isWaiting(sha: String): Boolean = relayWaits.containsKey(sha)

    /**
     * [l]'s peer stopped passing [sha] on to this device while the wait goes on. When it is the
     * current relay and the file was on its way, the start clock runs again, so that a RELAY_NO
     * decides the wait if one comes and the walk moves on if none does: a relay that already had
     * the whole file has dropped this device as a waiter and sends none.
     */
    internal fun legStopped(sha: String, l: Link) {
        val rw = relayWaits[sha] ?: return
        val pid = l.peerSession() ?: return
        synchronized(rw) {
            if (pid != currentRelayFor(rw) || !rw.fetching) return
            rw.fetching = false
            armTimeout(rw, pid, RELAY_START_TIMEOUT_MS)
        }
        Logger.i("relay: " + Node.shortId(pid) + " stopped passing on " + Frames.shortSha(sha) + ", waiting for its answer")
    }

    /**
     * Decide where an offered file comes from: the origin, the relay the election names (a
     * RELAY_ASK goes out, or is already out), or nowhere, when it is over every link that could
     * carry it. `size` is what the limits are checked against, a group's total for one of its files.
     *
     * Every way a relay can fail (declining, timing out, its link dropping) moves the walk on, so a
     * stale view of who reaches whom costs time, never the file.
     */
    internal fun route(l: Link, sha: String, hdr: JSONObject, size: Long, waived: Boolean): Route {
        if (relayWaits.containsKey(sha)) return Route.RELAY
        val c = l.connection()
        val direct = waived || size <= FileExchange.limitFor(host.config(), c)
        val offerFrom: String = hdr.optString("from", "")
        val toArr: JSONArray? = hdr.optJSONArray("to")
        if (toArr == null || toArr.length() == 0 || offerFrom.isEmpty())
            return if (direct) Route.DIRECT else Route.SKIP
        val recipients = HashSet<String>()
        for (i in 0 until toArr.length()) recipients.add(toArr.optString(i))
        val candidateIds = buildCandidateList(offerFrom, c, recipients, size, waived)
        if (candidateIds.isEmpty()) return Route.SKIP
        val best = candidateIds[0]
        if (best == Node.session() || best == offerFrom) return Route.DIRECT
        // A higher-priority LAN peer should relay; ask it. A new fetch, as a WANT is: a call-off
        // noted for an earlier one must not keep this one from the origin.
        host.clearAbort(sha)
        val wait = RelayWait(sha, hdr, l, candidateIds, size, waived, direct)
        relayWaits[sha] = wait
        askRelay(wait)
        return Route.RELAY
    }

    /** @return the session of the relay we are currently asking, or null. */
    private fun currentRelayFor(rw: RelayWait): String? {
        if (rw.nextIdx < rw.candidates.size) {
            val session = rw.candidates[rw.nextIdx]
            if (session != Node.session() && (rw.origin == null || session != rw.origin.peerSession())) return session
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
            rw.askTime = android.os.SystemClock.elapsedRealtime()
            rw.timeout = ms
        }
        relayTimer.schedule(Runnable {
            val timedOut = synchronized(rw) {
                val late = relayWaits[rw.sha256] === rw && !rw.fetching && rw.askTime > 0 &&
                    rw.nextIdx < rw.candidates.size && rw.candidates[rw.nextIdx] == cid &&
                    android.os.SystemClock.elapsedRealtime() - rw.askTime >= rw.timeout
                if (late) {
                    Logger.i("relay: " + Node.shortId(cid) + " timed out for " + Frames.shortSha(rw.sha256))
                    rw.failed.add(cid)
                    rw.nextIdx++
                }
                late
            }
            if (timedOut) askRelay(rw)
        }, ms + 500, TimeUnit.MILLISECONDS)
    }

    /**
     * One step of the walk, under the wait's lock: ask the next viable candidate and return false,
     * or return true when the list is exhausted and the origin is the only source left.
     */
    private fun stepWalk(rw: RelayWait): Boolean {
        while (rw.nextIdx < rw.candidates.size) {
            val cid = rw.candidates[rw.nextIdx]
            if (cid == Node.session() || (rw.origin != null && cid == rw.origin.peerSession())) break // reached self or origin
            if (rw.failed.contains(cid)) { rw.nextIdx++; continue }
            val relay = host.linkTo(cid)
            if (relay == null || !relay.isOpen()) { rw.failed.add(cid); rw.nextIdx++; continue }
            try {
                relay.connection().sendJson(Connection.T_RELAY_ASK, relayAsk(rw))
                rw.retried = false
                rw.fetching = false
                armTimeout(rw, cid, RELAY_ASK_TIMEOUT_MS)
                Logger.i("relay: asking " + Node.shortId(cid) + " to relay " + Frames.shortSha(rw.sha256))
                return false
            } catch (e: Exception) {
                Logger.w("relay: could not ask " + Node.shortId(cid) + " for " + Frames.shortSha(rw.sha256) + ": " + e)
                rw.failed.add(cid)
                rw.nextIdx++
            }
        }
        return true
    }

    /** The candidate list is exhausted, so WANT from the origin. */
    private fun fallBackToOrigin(rw: RelayWait) {
        // Only the first thread to find the list exhausted falls back; a second one finds the wait
        // already gone and must not ask the origin twice. A wait that ended because the file was
        // called off is gone too, by the same removal, so the origin is never asked for it.
        if (!relayWaits.remove(rw.sha256, rw)) return
        if (host.isAborted(rw.sha256)) {
            Logger.i("relay: " + Frames.shortSha(rw.sha256) + " was called off, not asking its origin")
            return
        }
        if (rw.origin == null || !rw.origin.isOpen()) return
        try {
            val name = FileExchange.safeName(rw.offerHdr.optString("name", "clip"))
            if (!rw.direct) {
                // Over our own link's limit: no relay took it, and we may not fetch it ourselves.
                host.skipOverLimit(rw.origin, rw.sha256, name, rw.size)
                return
            }
            host.wantFromPeer(rw.origin, rw.sha256, name, rw.offerHdr, rw.offerHdr.optLong("size", -1))
            Logger.i("relay: fell back to origin for " + Frames.shortSha(rw.sha256))
        } catch (e: Exception) {
            Logger.w("relay: fallback to origin failed: " + e.message)
        }
    }

    // ------------------------------------------------------------------ being the relay

    /**
     * A peer asks us to relay a file.  Accept unless we are opted out, on low battery, or are
     * ourselves waiting for the same file.
     */
    internal fun onRelayAsk(l: Link, msg: JSONObject) {
        val cfg = host.config()
        val sha: String = msg.optString("sha256")
        val c = l.connection()
        // Check opt-out and low battery.
        if (cfg.relayOptOut) {
            c.sendJson(Connection.T_RELAY_NO, JSONObject().put("sha256", sha).put("reason", "refused"))
            Logger.i("relay: declined " + Frames.shortSha(sha) + " from " + l.peerSession() + " (opted out)")
            return
        }
        if ("low" == Node.battery(ctx)) {
            c.sendJson(Connection.T_RELAY_NO, JSONObject().put("sha256", sha).put("reason", "refused"))
            Logger.i("relay: declined " + Frames.shortSha(sha) + " from " + l.peerSession() + " (low battery)")
            return
        }
        // Over what our link to the originator or to the asker takes. "refused" and not "busy":
        // nothing about waiting and asking again changes a size, and the asker's walk should move on
        // at once. Lifted limits are lifted here too.
        val size = msg.optLong("size", -1)
        val waived = msg.optBoolean("limit_waived", false)
        val src = msg.optString("from", "")
        val srcLink = if (src.isEmpty()) null else host.linkTo(src)
        if (src.isNotEmpty() && (srcLink == null || !srcLink.isOpen())) {
            c.sendJson(Connection.T_RELAY_NO, JSONObject().put("sha256", sha).put("reason", "refused"))
            Logger.i("relay: declined " + Frames.shortSha(sha) + " from " + l.peerSession() + " (no link to its origin)")
            return
        }
        val toWaiter = FileExchange.limitFor(cfg, c)
        val cap = if (srcLink != null) Math.min(toWaiter, FileExchange.limitFor(cfg, srcLink.connection())) else toWaiter
        if (size > cap && !waived) {
            c.sendJson(Connection.T_RELAY_NO, JSONObject().put("sha256", sha).put("reason", "refused"))
            Logger.i("relay: declined " + Frames.shortSha(sha) + " from " + l.peerSession() +
                " (" + size + " bytes is over " + cap + " on the links it needs)")
            return
        }
        // A node that is itself waiting declines with busy (caps depth at one hop).
        if (relayWaits.containsKey(sha)) {
            c.sendJson(Connection.T_RELAY_NO, JSONObject().put("sha256", sha).put("reason", "busy"))
            Logger.i("relay: declined " + Frames.shortSha(sha) + " from " + l.peerSession() + " (busy, also waiting)")
            return
        }
        // Accept.
        c.sendJson(Connection.T_RELAY_OK, Frames.shaMsg(sha))
        relayAccepted.computeIfAbsent(sha) { ConcurrentHashMap.newKeySet<Link>() }.add(l)
        if (waived) relayWaived.add(sha)
        Logger.i("relay: accepted " + Frames.shortSha(sha) + " for " + Node.shortId(l.peerSession()))
        // If we already have the file, offer immediately.
        if (host.cached(sha)) {
            offerToWaiters(sha)
            return
        }
        // If a complete Partial exists, finalize and offer.
        val p = host.partial(sha)
        if (p != null && p.complete()) {
            host.finishDownload(null, p)
            // finishDownload calls offerToWaiters
        }
        // Otherwise, the offer will come when our own download completes (finishDownload calls offerToWaiters)
        // or via streaming relay once the first chunk arrives (earlyOfferToWaiters).
    }

    /** Relay accepted our request; wait for its OFFER. */
    internal fun onRelayOk(l: Link, msg: JSONObject) {
        val sha: String = msg.optString("sha256")
        // Only that we are still waiting on this sha matters; an OK for a wait that has since been
        // satisfied or abandoned is stale and says nothing worth logging.
        val rw = relayWaits[sha] ?: return
        val pid = l.peerSession() ?: return
        if (pid != currentRelayFor(rw)) return
        Logger.i("relay: " + Node.shortId(pid) + " accepted relay for " + Frames.shortSha(sha))
        // Its OFFER comes with the first chunk it receives; isFromRelay() recognises it and the
        // caller WANTs directly. Until then the second clock runs.
        armTimeout(rw, pid, RELAY_START_TIMEOUT_MS)
    }

    /**
     * The relay declined, or, once it had accepted, its own fetch failed: walk to the next
     * candidate. A "busy" answer to the ask gets one retry instead, and an "aborted" one, the
     * relay's source having called the file off, ends the wait with no fallback to the origin.
     */
    internal fun onRelayNo(l: Link, msg: JSONObject) {
        val sha: String = msg.optString("sha256")
        val reason: String = msg.optString("reason", "")
        val rw = relayWaits[sha] ?: return
        val pid = l.peerSession() ?: return
        if (FileExchange.FetchEnd.ABORTED.relayNo == reason) {
            // Removed under the wait's lock, where every step of the walk is taken: a walk that
            // passed this relay first leaves the answer stale, and one that would pass it later
            // finds the wait gone and cannot fall back.
            val ended = synchronized(rw) { pid == currentRelayFor(rw) && relayWaits.remove(sha, rw) }
            if (!ended) return
            Logger.i("relay: " + Node.shortId(pid) + " says " + Frames.shortSha(sha) + " was called off at its source")
            host.sourceAborted(sha)
            return
        }
        val retry = synchronized(rw) {
            // Only the relay the wait is on can move it: an answer from one the walk has already
            // passed is late and says nothing about the current step.
            if (pid != currentRelayFor(rw)) return
            Logger.i("relay: " + Node.shortId(pid) + " declined " + Frames.shortSha(sha) + ": " + reason)
            if ("busy" == reason && !rw.fetching && !rw.retried) {
                rw.retried = true
                true
            } else {
                rw.failed.add(pid)
                rw.nextIdx++
                false
            }
        }
        if (!retry) {
            askRelay(rw)
            return
        }
        // One retry after a short jittered delay (the candidate may be about to become the relay).
        val jitter = 500 + (Math.random() * 1000).toLong()
        relayTimer.schedule(Runnable {
            val walkOn = synchronized(rw) {
                val w = relayWaits[sha]
                if (w !== rw) return@Runnable
                try {
                    val relay = host.linkTo(l.peerSession())
                    if (relay != null && relay.isOpen()) {
                        relay.connection().sendJson(Connection.T_RELAY_ASK, relayAsk(rw))
                        armTimeout(rw, l.peerSession() ?: "", RELAY_ASK_TIMEOUT_MS)
                        Logger.i("relay: retrying " + Node.shortId(l.peerSession()) + " for " + Frames.shortSha(sha))
                        false
                    } else {
                        rw.failed.add(l.peerSession())
                        rw.nextIdx++
                        true
                    }
                } catch (e: Exception) {
                    Logger.w("relay: retry to " + Node.shortId(l.peerSession()) + " failed: " + e)
                    rw.failed.add(l.peerSession())
                    rw.nextIdx++
                    true
                }
            }
            if (walkOn) askRelay(rw)
        }, jitter, TimeUnit.MILLISECONDS)
    }

    /** What a relay's OFFER says about where a file came from; see [relayOrigin]. */
    private class Origin(val seq: Long, val ts: Long, val from: String)

    /**
     * The originator's `seq` and `from` for a file we are relaying, if we still know them, and the
     * file's version.
     *
     * A relay must not restamp `seq` and `from`. They are two thirds of the seen-set key, so a
     * waiter that also receives the file directly has to compute the same key from both copies or
     * it treats the second as new. The version is the opposite: it is the header's `ts`, which
     * `FileExchange.onOffer` read into this device's clock, so passing it on is what re-normalises
     * it for the waiter. Looked up rather than removed: the early offer, the completed offer and
     * `FileExchange.forwardFile` all want it, and only the last is done with it.
     *
     * @return the values from the OFFER that brought this file in, or this device's own when it
     *         did not arrive by OFFER at all.
     */
    private fun relayOrigin(sha: String): Origin {
        val now = System.currentTimeMillis()
        val `in` = host.inboundOffer(sha) ?: return Origin(now, now, Node.session())
        return Origin(`in`.optLong("seq", now), `in`.optLong("ts", 0), `in`.optString("from", Node.session()))
    }

    /**
     * Send OFFER to every waiter that asked for this file via RELAY_ASK.
     * Called from finishDownload when we have the complete file in the cache.
     */
    internal fun offerToWaiters(sha: String) {
        val waiters = relayAccepted.remove(sha)
        val waived = relayWaived.remove(sha)
        if (waiters == null || waiters.isEmpty()) return
        val f = host.refFor(sha) ?: return
        host.rememberOffered(sha, f)
        offerTo(waiters, f.name, f.mime, f.size, sha, waived, early = false)
    }

    /**
     * Streaming relay: send OFFER to waiters as soon as we have the first chunk, so they can
     * start pulling while we are still receiving.  Does NOT remove from relayAccepted; that stays
     * so the pull-serving path knows to use the streaming path, and [offerToWaiters] cleans
     * it when the file completes.
     */
    internal fun earlyOfferToWaiters(sha: String, p: Files.Partial) {
        val waiters = relayAccepted[sha]
        if (waiters == null || waiters.isEmpty()) return
        offerTo(waiters, p.name, p.mime, p.size, sha, relayWaived.contains(sha), early = true)
    }

    /**
     * One OFFER per waiter. The early offer and the completed one carry the same seq and from, so the
     * waiter does not see one file as two: both describe this transfer.
     */
    private fun offerTo(waiters: Collection<Link>, name: String, mime: String, size: Long, sha: String,
                        waived: Boolean, early: Boolean) {
        val o = relayOrigin(sha)
        for (w in waiters) {
            if (!w.isOpen()) continue
            try {
                // A relay is a forward: the waiter asked us for this file and must not pass it on
                // again, or the two of us hand it round the LAN between us.
                w.connection().sendJson(Connection.T_OFFER, FileExchange.offerHeader(name, mime, size, sha,
                    o.seq, o.ts, o.from, listOfNotNull(w.peerSession()), forwarded = true, waived = waived))
                Logger.i(if (early) "relay: early offer $name to waiter ${Node.shortId(w.peerSession())} (streaming)"
                    else "relay: offered $name to waiter ${Node.shortId(w.peerSession())}")
            } catch (e: Exception) {
                Logger.w("relay: " + (if (early) "early offer" else "offer") + " to " +
                    Node.shortId(w.peerSession()) + " failed: " + e)
            }
        }
    }

    /**
     * This device's own fetch of a file it accepted to relay ended without the file, and no attempt
     * of its own is left: tell each waiter with RELAY_NO, so its walk moves on now, or ends when the
     * source called the file off. Nothing else would: a waiter in the fetching stage runs no clock,
     * because a relay that drives the link rightly keeps it waiting until the whole file is here.
     * Called by FileExchange's `end` alone, which says [how] it ended; a sha with no waiters left
     * is a no-op, so the waiters hear it once.
     */
    internal fun fetchEnded(sha: String, how: FileExchange.FetchEnd) {
        val waiters = relayAccepted.remove(sha) ?: return
        relayWaived.remove(sha)
        for (w in waiters) {
            if (!w.isOpen()) continue
            try {
                w.connection().sendJson(Connection.T_RELAY_NO, Frames.shaMsg(sha).put("reason", how.relayNo))
                Logger.i("relay: could not fetch " + Frames.shortSha(sha) + " (" + how.relayNo + "), told " +
                    Node.shortId(w.peerSession()))
            } catch (e: Exception) {
                Logger.w("relay: telling " + Node.shortId(w.peerSession()) + " the fetch failed did not work: " + e)
            }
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
        val rw = relayWaits[sha] ?: return false
        val pid = l.peerSession() ?: return false
        if (pid != rw.origin?.peerSession() || !relayWaits.remove(sha, rw)) return false
        Logger.i("relay: origin " + Node.shortId(pid) + " called off " + Frames.shortSha(sha) + ", stopped waiting")
        return true
    }

    /** [l] stopped waiting for [sha]: it gets no OFFER and no RELAY_NO from here. */
    internal fun dropWaiter(sha: String, l: Link) {
        relayAccepted.computeIfPresent(sha) { _, w -> w.remove(l); if (w.isEmpty()) null else w }
        if (!relayAccepted.containsKey(sha)) relayWaived.remove(sha)
    }

    /**
     * A peer went away: walk past it in every relay wait that was counting on it.
     *
     * Called once per peer, by whoever let it go, so a candidate is never marked failed twice.
     */
    internal fun onPeerGone(peerSession: String) {
        for (rw in ArrayList(relayWaits.values)) {
            val walkOn = synchronized(rw) {
                val waitingOnIt = peerSession == currentRelayFor(rw)
                if (waitingOnIt) {
                    rw.failed.add(peerSession)
                    rw.nextIdx++
                }
                waitingOnIt
            }
            if (walkOn) askRelay(rw)
        }
    }

    /**
     * A link went away: ask again over another link if the file was coming over this one, and
     * stop counting it as a waiter if it was one.
     *
     * Called once per link, from its teardown. A release that let the peer go, there or earlier,
     * has walked past it with [onPeerGone], so nothing here asks it again. A relay that stays connected
     * through another link gets the same ask again over that one when the file was coming over this
     * link. It dropped this device as a waiter with the old link and this device's fetch from it
     * ended there, so nobody would send RELAY_NO, and the fetching stage runs no clock.
     *
     * Removing the empty sets is not tidiness. [busy] asks whether any hash still has a
     * waiter, so a finished relay left as an empty set would read as "busy" for the life of the
     * process, and the screen-off disconnect would never fire again, so the phone would hold its
     * links, and its radio, indefinitely.
     */
    internal fun onLinkGone(l: Link) {
        val pid = l.peerSession()
        if (pid != null) for (rw in ArrayList(relayWaits.values)) {
            val again = synchronized(rw) { pid == currentRelayFor(rw) && rw.fetching } && host.wantedOver(rw.sha256, l)
            if (again) askRelay(rw)         // stepWalk asks the same candidate, over its live link
        }
        relayAccepted.entries.removeIf { e ->
            e.value.remove(l)
            e.value.isEmpty()
        }
        relayWaived.retainAll(relayAccepted.keys)
    }
}
