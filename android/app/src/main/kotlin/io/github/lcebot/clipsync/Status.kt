package io.github.lcebot.clipsync

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets

/**
 * Service state shared with the UI across processes (the service lives in ":sync"):
 * files/status.json, rewritten by the service on every change and refreshed by the heartbeat. The UI
 * is told about a rewrite by a watch on the directory rather than looking for one, since inotify is
 * the one channel both processes already share, and keeps a slow poll only for the things no write
 * can announce.
 *
 * **It carries a list of peers, not a single connection**, because a device can reach more than
 * one peer at once and no flat tuple could describe that. Two lists, because the interesting question
 * is not "am I connected" but "which of the things I was told to reach am I reaching": [Snapshot.peers]
 * is what is up, and [Snapshot.targets] is what is configured and is not, each with the reason.
 */
object Status {
    /** Shared by [write]: the one monitor every writer of the status file takes. */
    private val classLock = Any()

    /**
     * A live link, as the UI needs to show it. [session] is its run, which everything that routes
     * keys on; [device] is its installation, as its handshake proved it.
     */
    class Peer internal constructor(
        val session: String?,
        val device: String?,
        val name: String?,
        val type: String?,
        val via: String?,
        val addr: String?,
        val lan: Boolean,
        /** The file limit on the link, the smaller of the two ends' own. */
        val limit: Long = 0,
        /** Its relay priority, as its HELLO declared it. */
        val persistent: Boolean = false,
        val battery: String = "medium",
        /** The links it reported in its roster: who it reaches, on its LAN or not, and how large. */
        val links: List<Leg> = emptyList(),
    )

    /** One link a peer reported, by the session at its far end. */
    class Leg internal constructor(val session: String, val lan: Boolean, val limit: Long)

    /**
     * What the device as a whole is doing. Each one answers "what do I do now" differently, which is
     * the only reason they are distinct: *Stopped* needs a button pressed, *No network* needs the
     * network fixed, *Idle* needs nothing at all.
     */
    enum class State(private val wire: String) {
        STOPPED("stopped"),
        NO_NETWORK("no network"),
        IDLE("idle"),
        CONNECTING("connecting"),
        CONNECTED("connected"),
        /** Connected, and fetching files on a peer's behalf. */
        RELAY("relay");

        /** The name in the status file, the one [of] reads back in the other process. */
        override fun toString(): String = wire

        companion object {
            internal fun of(wire: String?): State = entries.firstOrNull { it.wire == wire } ?: STOPPED
        }
    }

    /**
     * What kind of thing a not-connected reason is, namely the four answers to "so what do I do?".
     *
     * Most of what lands in the not-connected section is not an error at all, and the section's
     * real job is to account for every configured target, whatever the account says. Grading it needs
     * a vocabulary rather than a boolean, and the grades are chosen so that each one answers that
     * question differently, since a colour that does not change what the reader does next is decoration.
     *
     * The order below is the order of visual weight, loudest first.
     */
    enum class Why {
        /**
         * Something is wrong and you can act on it: a timeout, a refusal, a name that will not
         * resolve. `colorError`, and the only thing that gets it.
         */
        FAULT,
        /**
         * The peer **told us** it was going idle. The one row in the section carrying positive
         * knowledge rather than the absence of it, so it takes an accent, `colorTertiary`,
         * which this app already uses for the chip's *Connecting…*: a state the system is passing
         * through on purpose. Nothing to do; it will dial back when its screen comes on.
         */
        ASLEEP,
        /**
         * Not connected, no explanation offered, and expected to be connected again, such as
         * *Disconnected* or a discovery browse that has found nothing yet. The default, at plain
         * `colorOnSurface`. Wait.
         */
        WAITING,
        /**
         * A fact about the setup rather than about a connection, such as *Same device as …*. Nothing
         * will change it but the configuration, and there is nothing to be done about it now, so it
         * is the quietest, `colorOnSurfaceVariant`. These are footnotes explaining why a row exists
         * at all.
         */
        NOTED,
        /**
         * The target reached this device itself, most often its own mDNS advertisement found on the
         * LAN it browses. Written to the file for the log's sake but never drawn: a row for it tells
         * the reader nothing about any other device, which is all the sheet is opened for.
         */
        SELF;

        companion object {
            internal fun of(name: String?): Why {
                for (w in values()) if (w.name == name) return w
                return WAITING
            }
        }
    }

    /**
     * A peer this device knows about only because a direct peer listed it in its roster (T_PEERS),
     * so it is two hops away rather than connected. [device] is its installation as the reporter gave it.
     */
    class IndirectPeer internal constructor(
        val session: String?,
        val device: String?,
        val name: String?,
        val type: String?,
        val via: String?,
    )

    /**
     * A configured target that is not connected, and why. [peerSession] is the session it reached
     * last time, when it has reached one, so the sheet can show the row as that device moving between
     * groups rather than as one row leaving and another arriving.
     */
    class Target internal constructor(target: String?, reason: String?, why: Why?, peerSession: String?) {
        val target: String? = target
        val reason: String? = reason
        val why: Why = why ?: Why.WAITING
        val peerSession: String? = peerSession
    }

    class Snapshot internal constructor(
        /** This installation's `device`, from its identity key; null when the service has not said. */
        val device: String?,
        /** The service process's session, which the UI process cannot know from its own. */
        val session: String?,
        /** This device's name and type as its peers see them. */
        val name: String?,
        val type: String?,
        val state: State,
        /** Free text for the states that have somewhere to go but nowhere to be. */
        val detail: String?,
        val ts: Long,           // wall-clock ms of the last write
        // the heartbeat caught the process being frozen at least once WHILE THE DEVICE WAS AWAKE.
        // Being suspended along with the device is the intended outcome, not a fault, because the
        // service drops its links and idles with the screen off on purpose, so counting that would
        // advise the user against a power saving that is working.
        val suspended: Boolean,
        val peers: List<Peer>,
        val indirectPeers: List<IndirectPeer>,
        val targets: List<Target>,
        /** Number of files this device is currently fetching on a LAN peer's behalf. */
        val relayCount: Int,
    ) {
        /** The service process wrote recently and is not stopped. */
        fun alive(): Boolean {
            return state != State.STOPPED && System.currentTimeMillis() - ts < 120_000
        }

        /**
         * Directly connected peers, which is what the status chip counts.
         *
         * Indirect peers are deliberately left out. They are devices this one has only heard
         * about from a neighbour, so counting them would make the chip claim connections that do
         * not exist; they get their own group in the details sheet instead, where the distinction
         * can be stated rather than implied by a number.
         */
        fun count(): Int {
            return peers.size
        }
    }

    // Factories rather than public constructors: the service builds these, the UI only reads them.
    fun peer(session: String?, device: String?, name: String?, type: String?, via: String?, addr: String?,
             lan: Boolean, limit: Long, persistent: Boolean, battery: String, links: List<Leg>): Peer {
        return Peer(session, device, name, type, via, addr, lan, limit, persistent, battery, links)
    }

    fun leg(session: String, lan: Boolean, limit: Long): Leg {
        return Leg(session, lan, limit)
    }

    fun indirectPeer(session: String?, device: String?, name: String?, type: String?, via: String?): IndirectPeer {
        return IndirectPeer(session, device, name, type, via)
    }

    fun target(target: String?, reason: String?, why: Why?, peerSession: String? = null): Target {
        return Target(target, reason, why, peerSession)
    }

    /**
     * The status file's name in the app's files directory. The UI watches that directory for it,
     * because [write] renames a temporary file over the old one.
     */
    internal const val FILE = "status.json"

    private fun file(ctx: Context): File {
        return File(ctx.applicationContext.filesDir, FILE)
    }

    /**
     * Synchronized, because [StatusPublisher] orders the writes of one service instance only. A
     * service being destroyed can still have link threads publishing their teardown while the
     * instance that replaces it publishes its start.
     *
     * Every writer shares one temporary file and one rename, and two writers truncating that file at
     * the same time interleave their bytes. The reader's catch-all then yields a stopped snapshot,
     * so the chip blinks *Stopped*, the button blinks *Start*, and pressing it in that window starts
     * the service instead of reloading it. A per-thread tmp name would also work; serialising is
     * cheaper to be sure of. Only the service's process writes this file, so [Files.locked] has
     * nothing to add.
     */
    fun write(ctx: Context, device: String?, session: String?, name: String?, type: String?,
              state: State, detail: String?, suspended: Boolean,
              peers: List<Peer>, indirectPeers: List<IndirectPeer>,
              targets: List<Target>, relayCount: Int) {
        synchronized(classLock) {
            try {
                val ps = JSONArray()
                for (p in peers) {
                    val links = JSONArray()
                    for (k in p.links) links.put(JSONObject().put("session", k.session).put("lan", k.lan).put("limit", k.limit))
                    ps.put(JSONObject().put("session", str(p.session)).put("device", str(p.device))
                            .put("name", str(p.name)).put("type", str(p.type))
                            .put("via", str(p.via)).put("addr", str(p.addr)).put("lan", p.lan)
                            .put("limit", p.limit).put("persistent", p.persistent).put("battery", p.battery)
                            .put("links", links))
                }
                val ips = JSONArray()
                for (ip in indirectPeers) {
                    ips.put(JSONObject().put("session", str(ip.session)).put("device", str(ip.device)).put("name", str(ip.name))
                            .put("type", str(ip.type)).put("via", str(ip.via)))
                }
                val ts = JSONArray()
                for (t in targets) {
                    ts.put(JSONObject().put("target", str(t.target)).put("reason", str(t.reason))
                            .put("why", t.why.name).put("peer", str(t.peerSession)))
                }
                val s = JSONObject().put("device", str(device)).put("session", str(session)).put("name", str(name))
                        .put("type", str(type)).put("state", state.toString()).put("detail", str(detail))
                        .put("ts", System.currentTimeMillis()).put("suspended", suspended)
                        .put("peers", ps).put("indirect_peers", ips)
                        .put("targets", ts).put("relay_count", relayCount).toString()
                Files.atomicWrite(file(ctx)) { out -> out.write(s.toByteArray(StandardCharsets.UTF_8)) }
            } catch (ignored: Exception) {
            }
        }
    }

    private fun str(s: String?): Any {
        return s ?: JSONObject.NULL
    }

    private fun get(o: JSONObject, k: String): String? {
        return if (o.isNull(k)) null else o.optString(k)
    }

    fun read(ctx: Context): Snapshot {
        try {
            FileInputStream(file(ctx)).use { input ->
                val o = JSONObject(String(input.readAllBytes(), StandardCharsets.UTF_8))
                val peers = ArrayList<Peer>()
                val ps = o.optJSONArray("peers")
                var i = 0
                while (ps != null && i < ps.length()) {
                    val p = ps.optJSONObject(i)
                    if (p != null) {
                        val links = ArrayList<Leg>()
                        val ks = p.optJSONArray("links")
                        for (k in 0 until (ks?.length() ?: 0)) {
                            val e = ks!!.optJSONObject(k) ?: continue
                            links.add(Leg(e.optString("session"), e.optBoolean("lan"), e.optLong("limit")))
                        }
                        peers.add(Peer(get(p, "session"), get(p, "device"), get(p, "name"), get(p, "type"),
                                get(p, "via"), get(p, "addr"), p.optBoolean("lan"), p.optLong("limit"),
                                p.optBoolean("persistent"), p.optString("battery", "medium"), links))
                    }
                    i++
                }
                val indirectPeers = ArrayList<IndirectPeer>()
                val ips = o.optJSONArray("indirect_peers")
                i = 0
                while (ips != null && i < ips.length()) {
                    val ip = ips.optJSONObject(i)
                    if (ip != null) {
                        indirectPeers.add(IndirectPeer(get(ip, "session"), get(ip, "device"), get(ip, "name"),
                                get(ip, "type"), get(ip, "via")))
                    }
                    i++
                }
                val targets = ArrayList<Target>()
                val ts = o.optJSONArray("targets")
                i = 0
                while (ts != null && i < ts.length()) {
                    val t = ts.optJSONObject(i)
                    if (t != null) {
                        targets.add(Target(get(t, "target"), get(t, "reason"), Why.of(t.optString("why")), get(t, "peer")))
                    }
                    i++
                }
                return Snapshot(get(o, "device"), get(o, "session"), get(o, "name"), get(o, "type"),
                        State.of(get(o, "state")), get(o, "detail"),
                        o.optLong("ts", 0), o.optBoolean("suspended"), peers, indirectPeers, targets,
                        o.optInt("relay_count", 0))
            }
        } catch (e: Exception) {
            return Snapshot(null, null, null, null, State.STOPPED, null, 0, false, ArrayList(), ArrayList(), ArrayList(), 0)
        }
    }
}
