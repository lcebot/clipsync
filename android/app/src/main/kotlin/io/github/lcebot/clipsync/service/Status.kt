package io.github.lcebot.clipsync.service

import android.content.Context
import io.github.lcebot.clipsync.base.Amount
import io.github.lcebot.clipsync.base.AtomicFile
import io.github.lcebot.clipsync.base.Clock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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
     * A live link, as the UI needs to show it. [device] is who is there, as its handshake proved it.
     *
     * @param limit      the limit of a clip of files on the link, the smaller of the two ends' own
     * @param persistent its relay priority, with [type], as its HELLO declared it
     * @param links      the links it reported in its roster: who it reaches, on its LAN or not, and how large
     */
    class Peer(
        val device: String?,
        val name: String?,
        val type: String?,
        val addr: String?,
        val lan: Boolean,
        val limit: Amount,
        val persistent: Boolean,
        val links: List<Leg>,
    ) {
        fun toJson(): JSONObject = limit.put(JSONObject().put("device", device).put("name", name).put("type", type)
            .put("addr", addr).put("lan", lan).put("persistent", persistent).put("links", array(links, Leg::toJson)))

        companion object {
            fun of(o: JSONObject) = Peer(device = text(o, "device"), name = text(o, "name"), type = text(o, "type"),
                addr = text(o, "addr"), lan = o.optBoolean("lan"), limit = Amount.of(o),
                persistent = o.optBoolean("persistent"), links = list(o, "links") { Leg.of(it) })
        }
    }

    /** One link a peer reported, by the device at its far end. */
    class Leg(val device: String, val lan: Boolean, val limit: Amount) {
        fun toJson(): JSONObject = limit.put(JSONObject().put("device", device).put("lan", lan))

        companion object {
            fun of(o: JSONObject) = Leg(device = o.optString("device"), lan = o.optBoolean("lan"), limit = Amount.of(o))
        }
    }

    /**
     * What the device as a whole is doing. Each one answers "what do I do now" differently, which is
     * the only reason they are distinct: *Stopped* needs the switch turned on, *No network* needs
     * the network fixed, *Idle* needs nothing at all.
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
        NOTED
    }

    /**
     * A peer this device knows about only because a direct peer listed it in its roster (T_PEERS),
     * so it is two hops away rather than connected. [device] is as the reporter gave it, and [via] is what
     * the reporter calls itself.
     */
    class IndirectPeer(val device: String?, val name: String?, val type: String?, val via: String?) {
        fun toJson(): JSONObject = JSONObject().put("device", device).put("name", name).put("type", type).put("via", via)

        companion object {
            fun of(o: JSONObject) = IndirectPeer(device = text(o, "device"), name = text(o, "name"),
                type = text(o, "type"), via = text(o, "via"))
        }
    }

    /** Why a target is not connected. The words are the UI's, in the language it is read in. */
    enum class Reason(val why: Why) {
        /** Another target holds the link to the same device; see [Cause.other]. */
        SAME_AS(Why.NOTED),
        DISCONNECTED(Why.WAITING),
        IDLE(Why.ASLEEP),
        TIMEOUT(Why.FAULT),
        NOT_LISTENING(Why.FAULT),
        UNKNOWN_HOST(Why.FAULT),
        OTHER_KEY(Why.FAULT),
        OTHER_VERSION(Why.FAULT),
        /** Anything else, which only the log explains. */
        FAILED(Why.FAULT),
        /** Of discovery itself, which has found no device. A fact about the network, not a failure here. */
        NONE_FOUND(Why.WAITING);

        companion object {
            internal fun of(name: String?): Reason? = entries.firstOrNull { it.name == name }
        }
    }

    /** A [Reason], with the target it names when it is [Reason.SAME_AS]. */
    class Cause(val reason: Reason, val other: String? = null)

    /**
     * A configured target that is not connected, and why, once a first attempt has told. [target] is null
     * for discovery itself, which stands in for the targets it has not found. [device] is the one it
     * reached last time, when it has reached one, so the sheet can show the row as that device moving
     * between groups rather than as one row leaving and another arriving.
     */
    class Target(val target: String?, val cause: Cause?, val device: String?) {
        fun toJson(): JSONObject = JSONObject().put("target", target).put("reason", cause?.reason?.name)
            .put("other", cause?.other).put("device", device)

        companion object {
            fun of(o: JSONObject) = Target(target = text(o, "target"),
                cause = Reason.of(text(o, "reason"))?.let { Cause(it, text(o, "other")) }, device = text(o, "device"))
        }
    }

    /**
     * Everything the file says.
     *
     * @param device       this installation's `device`; null when the service has not said
     * @param name         this device's name as its peers see it, and [type] likewise
     * @param suspended    The heartbeat caught the process being frozen at least once **while the device was
     *                     awake**. Being suspended along with the device is the intended outcome, not a
     *                     fault, because the service drops its links and idles with the screen off on
     *                     purpose, so counting that would advise the user against a power saving that works.
     * @param relayCount   the number of files this device is fetching on a LAN peer's behalf
     * @param ts           wall clock in ms of the last write, which [write] stamps
     */
    class Snapshot(
        val device: String?,
        val name: String?,
        val type: String?,
        val state: State,
        val suspended: Boolean,
        val peers: List<Peer>,
        val indirectPeers: List<IndirectPeer>,
        val targets: List<Target>,
        val relayCount: Int,
        val ts: Long = 0,
    ) {
        /** The service process wrote recently and is not stopped. */
        fun alive(): Boolean {
            return state != State.STOPPED && Clock.timeOfDay() - ts < 120_000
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

        /** The file's content, but for [ts], so that two snapshots that say the same compare equal. */
        fun toJson(): JSONObject = JSONObject().put("device", device).put("name", name).put("type", type)
            .put("state", state.toString()).put("suspended", suspended).put("peers", array(peers, Peer::toJson))
            .put("indirect_peers", array(indirectPeers, IndirectPeer::toJson))
            .put("targets", array(targets, Target::toJson)).put("relay_count", relayCount)

        companion object {
            /** What stands in for a file that is missing or cannot be read. */
            val NONE = Snapshot(device = null, name = null, type = null, state = State.STOPPED, suspended = false,
                peers = emptyList(), indirectPeers = emptyList(), targets = emptyList(), relayCount = 0)

            fun of(o: JSONObject) = Snapshot(device = text(o, "device"), name = text(o, "name"),
                type = text(o, "type"), state = State.of(text(o, "state")), suspended = o.optBoolean("suspended"),
                peers = list(o, "peers") { Peer.of(it) }, indirectPeers = list(o, "indirect_peers") { IndirectPeer.of(it) },
                targets = list(o, "targets") { Target.of(it) }, relayCount = o.optInt("relay_count"), ts = o.optLong("ts"))
        }
    }

    /** The text at `key`, or null: a null is written by leaving the key out, as [JSONObject.put] does. */
    private fun text(o: JSONObject, key: String): String? = if (o.isNull(key)) null else o.optString(key)

    private fun <T> array(items: List<T>, toJson: (T) -> JSONObject): JSONArray = JSONArray(items.map(toJson))

    private fun <T : Any> list(o: JSONObject, key: String, of: (JSONObject) -> T): List<T> {
        val a = o.optJSONArray(key) ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(of) }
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
     * Write `status`, as [Snapshot.toJson] gives it, stamped with `now`.
     *
     * Synchronized, because [StatusPublisher] orders the writes of one service instance only. A
     * service being destroyed can still have link threads publishing their teardown while the
     * instance that replaces it publishes its start.
     *
     * Every writer shares one temporary file and one rename, and two writers truncating that file at
     * the same time interleave their bytes. The reader's catch-all then yields a stopped snapshot,
     * so the chip blinks *Stopped*, the switch blinks off, and turning it on in that window starts
     * the service instead of reloading it. A per-thread tmp name would also work; serialising is
     * cheaper to be sure of. Only the service's process writes this file, so [AtomicFile.locked] has
     * nothing to add.
     */
    fun write(ctx: Context, status: JSONObject, now: Long) {
        synchronized(classLock) {
            try {
                val s = status.put("ts", now).toString()
                AtomicFile.write(file(ctx)) { out -> out.write(s.toByteArray(StandardCharsets.UTF_8)) }
            } catch (ignored: Exception) {
            }
        }
    }

    fun read(ctx: Context): Snapshot {
        return try {
            Snapshot.of(JSONObject(file(ctx).readText()))
        } catch (e: Exception) {
            Snapshot.NONE
        }
    }
}
