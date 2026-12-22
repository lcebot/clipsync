package io.github.lcebot.clipsync.network

import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.security.Node

import org.json.JSONArray
import org.json.JSONObject

import java.util.concurrent.ConcurrentHashMap

/**
 * Who this device is connected to, and whom each of them says it reaches.
 *
 * Three facts, kept together because they come and go together: the live link to each peer, the
 * roster each of those peers last reported in T_PEERS, which gives the device a view two hops wide,
 * and which peers said they were going idle. A peer that leaves takes its roster with it, and the
 * peers that stay are told, so every reader of the two-hop view sees one consistent picture.
 *
 * **Locking.** None of its own. Every map here is a concurrent one, and the one compound step,
 * taking a link out of the map and letting its peer go, is made to happen once by a conditional
 * remove rather than by a monitor. A roster is read and sent under a lock of the link it goes out on.
 *
 * @param config     the configuration in force, for the file limit of each link
 * @param send       runs work that writes to a socket on another thread
 * @param onPeerGone called once for each peer [release] lets go, after its roster is dropped
 */
internal class PeerRegistry(
    private val config: () -> Config,
    private val send: (() -> Unit) -> Unit,
    private val onPeerGone: (String) -> Unit,
) {
    /**
     * One peer a direct peer reported: its session and `device`, what it calls itself, and that
     * peer's link to it.
     *
     * [lan] and [limit] describe the reporter's link, not ours, which is what lets this device tell
     * whether the reporter could fetch a file for that peer, and how large. [device] is as the reporter
     * learned it from that peer's handshake; this device can only take its word for it.
     */
    internal class RosterEntry(
        val session: String,
        val device: String,
        val name: String,
        val type: String,
        val persistent: Boolean,
        val battery: String,
        val lan: Boolean,
        val limit: Long,
    ) {
        /** The entry as T_PEERS carries it. The one place the frame's fields are written. */
        fun toJson(): JSONObject {
            return JSONObject().put("session", session).put("device", device).put("name", name).put("type", type)
                    .put("persistent", persistent).put("battery", battery)
                    .put("lan", lan).put("limit", limit)
        }

        companion object {
            /** The one place the frame's fields are read. A malformed field takes a harmless default. */
            fun of(o: JSONObject): RosterEntry {
                return RosterEntry(o.optString("session", ""), o.optString("device", ""), o.optString("name", "?"),
                        o.optString("type", "?"), o.optBoolean("persistent", false),
                        o.optString("battery", "medium"), o.optBoolean("lan", false),
                        o.optLong("limit", 0))
            }
        }
    }

    companion object {
        /**
         * Which of two links to one peer has to go.
         *
         * Three rules, in order: keep the one on the LAN; if the two were opened by different nodes,
         * close the one the larger session opened; otherwise keep the older.
         *
         * Both ends compute this from the same three facts: whether each link is on-link, which node
         * opened it, and which is older; so they reach the same verdict independently, which is the
         * property the rules exist for. A tiebreak the two ends can disagree about closes *both*
         * links and disconnects the pair entirely.
         *
         * That is also why the term is `lan` and not `via`: only the dialler knows
         * whether it found the peer by mDNS or by name, so a rule phrased in terms of `via` is not
         * a shared fact. An accepted link takes its `lan` from the dialler's HELLO for exactly
         * this reason.
         *
         * @param b the newer link; it is registering second, which is what makes rule 3 decidable
         */
        private fun duplicateLoser(a: Link, b: Link): Link {
            val ca = a.connection()
            val cb = b.connection()
            if (ca.peerInfo.lan != cb.peerInfo.lan) return if (cb.peerInfo.lan) a else b     // 1. keep the on-link one
            if (ca.inbound != cb.inbound) {
                // 2. opened by different nodes: the link opened by the larger session goes. The rule gives
                // that close to the larger node; doing it from whichever end notices first closes the
                // same socket, because both ends name the same loser, and does not wait on the other end
                // having registered both links yet.
                val oursLoses = Node.session().compareTo(cb.peerInfo.session) > 0
                return if (ca.inbound != oursLoses) a else b
            }
            return b   // 3. same opener: keep the older, which is the one already carrying traffic
        }
    }

    /**
     * The live links, keyed by the peer's session.
     *
     * Keyed by session and not by target because that is what makes a duplicate visible: two
     * targets can be two names for one machine, and the only moment that becomes knowable is when the
     * second HELLO names a session the map already holds.
     */
    private val byPeer: MutableMap<String, Link> = ConcurrentHashMap()

    /**
     * What each direct peer last reported in T_PEERS, by its session. A full snapshot, replaced on
     * every frame and never merged.
     */
    private val rosters: MutableMap<String, List<RosterEntry>> = ConcurrentHashMap()

    /**
     * Peers that said they were going idle, by session.
     *
     * By **peer**, not by dialler, and that is the whole reason this set exists rather than a
     * field on the Dialer. Two devices that found each other over mDNS both dial, one of the two
     * links is dropped as a duplicate, and the survivor may be the *inbound* one, so when
     * that peer goes to sleep, the goodbye arrives on a link the dialler does not own and would
     * never hear about. The dialler asks this instead, and is told.
     *
     * Cleared by [register], because a peer that has just completed a handshake is by
     * definition awake, and by a failed dial, because a device that will not answer is not merely
     * asleep and the real error is the better thing to show.
     */
    private val idlePeers: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Every registered link, open or not yet released. A live view, safe to walk while it changes. */
    fun links(): MutableIterable<Link> {
        return byPeer.values
    }

    /** The link registered for one peer session, or null. */
    fun linkTo(peerSession: String?): Link? {
        return if (peerSession == null) null else byPeer[peerSession]
    }

    fun isEmpty(): Boolean {
        return byPeer.isEmpty()
    }

    /** Every roster the direct peers reported, by reporter. */
    fun rosters(): Map<String, List<RosterEntry>> {
        return rosters
    }

    /** The roster one direct peer reported, or null when it has not reported one. */
    fun roster(peerSession: String?): List<RosterEntry>? {
        return if (peerSession == null) null else rosters[peerSession]
    }

    /** The peer said it was going idle. Recorded against the peer, see [idlePeers]. */
    fun markIdle(peerSession: String) {
        idlePeers.add(peerSession)
    }

    fun isIdle(peerSession: String): Boolean {
        return idlePeers.contains(peerSession)
    }

    /** It did not answer a dial, so it is not merely asleep. */
    fun notIdle(peerSession: String) {
        idlePeers.remove(peerSession)
    }

    /**
     * Direct peers ∪ indirect peers: the full `to` set for OFFER and CLIP.
     *
     * Indirect ones matter because the `to` list is what stops a file being fetched twice
     * and what a relay election is computed over: a node this device cannot reach but its peer can
     * is still a node that is about to get this clip.
     */
    fun knownPeerSessions(): Set<String> {
        val result: MutableSet<String> = java.util.HashSet()
        for (peer in byPeer.values) {
            if (peer.isOpen()) result.add(peer.peerSession())
        }
        for (entries in rosters.values) {
            for (e in entries) if (e.session.isNotEmpty()) result.add(e.session)
        }
        return result
    }

    /** The limit of `via`'s link to `to`, from `via`'s roster, or null when it has no such link. */
    fun leg(via: String, to: String): Long? {
        val entries = rosters[via] ?: return null
        for (e in entries) if (e.session == to) return e.limit
        return null
    }

    /**
     * A peer that could fetch a file of `size` from this device and pass it on to the peer at
     * `l`, which its own link cannot carry: its session, null when there is none, or "" when `l`'s
     * peer has not said who it reaches yet and nobody can tell.
     */
    fun relayRoute(l: Link, size: Long): String? {
        val entries = rosters[l.peerSession()] ?: return ""
        for (e in entries) {
            if (!e.lan) continue
            val r = byPeer[e.session] ?: continue
            if (r === l || !r.isOpen()) continue
            val mine = r.connection().fileLimit(config())
            if (size <= Math.min(mine, e.limit)) return r.peerSession()
        }
        return null
    }

    /**
     * Claim this peer, or discover that we already hold it.
     *
     * @return null when this link is now the one for its peer, or the link that already holds it,
     *         which the caller keeps, so the next round can skip the dial rather than repeat it
     *
     * Two targets can be two names for one machine: a listed address and its mDNS
     * advertisement, or two listed addresses; and it is only here, with the handshake done and a
     * session in hand, that this becomes knowable.
     *
     * All three dedup rules in [duplicateLoser] apply, because the device accepts as well as
     * dials: rule 3 covers two links this device opened, and the other two need the peer to have
     * opened one of them.
     *
     * The rules choose between two working links, so an established link they favour has to prove it
     * is one: it keeps the peer only if it answers a PING. A peer that changed network leaves behind
     * a link that looks open from here and that rules 2 and 3 can both favour. Asking can take
     * [Link.PROBE_MS], which is why this must be called on the thread that owns `l`.
     */
    fun register(l: Link): Link? {
        val session = l.peerSession()
        // A peer that has just completed a handshake is awake, whatever it said last time it left.
        idlePeers.remove(session)
        while (true) {
            val other = byPeer.putIfAbsent(session, l)
            if (other == null || other === l) return null
            // It died between the handshake and now. replace() and not put(): a third link may have
            // registered in the meantime, and overwriting it unconditionally would lose it from the
            // map while it went on running, invisible to the heartbeat, the broadcast and the status.
            if (!other.isOpen()) {
                if (byPeer.replace(session, other, l)) return null
                continue                               // someone got there first; re-read and re-decide
            }
            if (duplicateLoser(other, l) === l) {
                if (!other.answers()) {
                    // Closed while it was being asked, so the branch above is the one that applies.
                    if (!other.isOpen()) continue
                    if (!byPeer.replace(session, other, l)) continue
                    Logger.i("the link to " + other.target + " [" + Node.shortId(session) +
                            "] does not answer: replacing it")
                    other.ended(Link.End.SUPERSEDED)
                    // No goodbye: nobody is there to read it, and a send can block on a link that is
                    // gone.
                    other.close()
                    return null
                }
                Logger.i(l.target + " is " + other.target + " by another name [" + Node.shortId(session) +
                        "]: closing the new link")
                l.bye("duplicate")
                return other                           // the caller defers to this link, not forever
            }
            if (!byPeer.replace(session, other, l)) continue
            Logger.i(l.target + " and " + other.target + " are one peer [" + Node.shortId(session) +
                    "]: closing the " + (if (other.connection().inbound) "inbound" else "outbound") + " link")
            other.ended(Link.End.SUPERSEDED)   // so its owner defers instead of redialling into this one
            other.bye("duplicate")
            return null
        }
    }

    /**
     * Take a closed link out of the peer map, and if it was the one holding its peer, let the peer go.
     *
     * The removal and the peer's clean-up are one step because several parties notice a link die
     * (the heartbeat, a network change, the link's own owner) and whichever comes first has to do
     * both: the conditional remove succeeds for exactly one of them, so the peer is let go exactly
     * once, by whoever took it out of the map. A link that lost a duplicate race, or was replaced
     * by a newer one, is not in the map under its peer, so the peer that stays connected through
     * the other link keeps its roster and its relay waits.
     *
     * Letting go means dropping the roster it reported and telling the remaining peers, so it stops
     * appearing in their two-hop view, and walking any relay wait that was counting on it.
     */
    fun release(l: Link) {
        val pid = l.peerSession()
        if (!byPeer.remove(pid, l)) return
        rosters.remove(pid)
        broadcastPeers()
        onPeerGone(pid)
    }

    /**
     * Send this node's direct-peer roster to one peer, excluding that peer.
     *
     * Every node telling each of its direct peers about its other direct peers is what gives the
     * whole network a view two hops wide, which is exactly what an OFFER's `to` list and a
     * relay election need and neither can work without.
     */
    private fun sendPeers(l: Link) {
        val c = l.connection()
        try {
            // Read under the lock it is sent under, so that the last roster a peer gets is the newest.
            synchronized(l.rosterLock) {
                val entries = rosterFor(c)
                val arr = JSONArray()
                for (e in entries) arr.put(e.toJson())
                c.sendJson(Wire.T_PEERS, JSONObject().put("peers", arr))
                Logger.i("sent roster to " + c.peerInfo.label + ": " + entries.size + " peer(s) [" +
                        (if (entries.isNotEmpty()) names(entries) else "empty") + "]")
            }
        } catch (e: Exception) {
            Logger.i("could not send peers to " + c.peerInfo.label + ": " + e)
        }
    }

    private fun rosterFor(c: Connection): List<RosterEntry> {
        val entries = ArrayList<RosterEntry>()
        for (peer in byPeer.values) {
            val pc = peer.connection()
            val pid = pc.peerInfo.session
            if (peer.isOpen() && pid != c.peerInfo.session) {
                // Our link to that peer, which is what lets the receiver of this roster tell
                // whether we could fetch a file for it, and how large.
                val i = pc.peerInfo
                entries.add(RosterEntry(pid, pc.peerDevice, i.label, i.type, i.persistent, i.battery, i.lan,
                        pc.fileLimit(config())))
            }
        }
        return entries
    }

    /**
     * `own` is up: send an updated T_PEERS to every connected peer, to its own first and on this thread,
     * because the clip that follows on it is judged by what the roster says.
     */
    fun announcePeers(own: Link) {
        sendPeers(own)
        broadcastPeers(own)
    }

    /**
     * Send an updated T_PEERS to every connected peer but `except`.
     *
     * Each off this thread, so that a peer that has gone without closing holds up only itself, and at most
     * one at a time for a link, so that threads do not pile up on it. One asked for meanwhile is sent by
     * the same thread, once.
     */
    private fun broadcastPeers(except: Link? = null) {
        for (l in byPeer.values) {
            if (l === except || !l.isOpen() || l.rostersAsked.getAndIncrement() > 0) continue
            send {
                do {
                    val asked = l.rostersAsked.get()
                    sendPeers(l)
                } while (!l.rostersAsked.compareAndSet(asked, 0))
            }
        }
    }

    /**
     * A peer reported its direct-peer roster. Replace our record for that sender.
     */
    fun onPeers(l: Link, msg: JSONObject) {
        val c = l.connection()
        val pid = c.peerInfo.session
        val arr = msg.optJSONArray("peers") ?: JSONArray()
        val entries = ArrayList<RosterEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            entries.add(RosterEntry.of(o))
        }
        rosters[pid] = entries
        Logger.i("roster from " + c.peerInfo.label + ": " + entries.size + " peer(s) [" +
                (if (entries.isNotEmpty()) names(entries) else "none") + "]")
    }

    private fun names(entries: List<RosterEntry>): String {
        return entries.joinToString(", ") { it.name }
    }
}
