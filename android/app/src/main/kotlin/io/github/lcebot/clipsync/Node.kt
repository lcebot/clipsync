package io.github.lcebot.clipsync

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.util.UUID

/**
 * This device's identity on the network: an id, a type, and what it can promise about staying
 * connected. Every one of these is declared in HELLO and believed by peers; none of them is
 * inferred from an address or a name.
 *
 * **The id is generated once per process and never stored.** It identifies a *session*,
 * not an installation, and every use of it is within one session: link dedup, the self-connection
 * guard, the recipient list in an OFFER, the priority tie-break. All of those compare ids that
 * arrived in a HELLO on a connection that is currently open. Nothing compares an id against one from
 * last week.
 *
 * Persisting the id would only buy one thing, a restart being recognised as the same node, at
 * the cost of atomic writes, a half-written-id failure mode, and, worst, a value people could edit
 * into a collision. Two nodes sharing one id breaks dedup and relay selection in ways that are very
 * hard to trace back to their cause. A fresh UUID per start cannot collide at all.
 *
 * What that costs, accepted deliberately: after an *unclean* restart, a peer that has not
 * yet noticed the old TCP connection is dead sees the returning node as a new one, so for up to one
 * read timeout it holds a live link and a stale one and cannot collapse them by id. That is bounded,
 * self-healing, and costs duplicate delivery rather than lost delivery.
 */
object Node {
    /**
     * Generated when this class is first touched, which is once per process; the sync service and
     * the UI run in separate processes and therefore have separate ids, which is correct: only the
     * service opens connections, and only its id is ever declared.
     */
    private val ID: String = UUID.randomUUID().toString()

    internal fun id(): String {
        return ID
    }

    /**
     * The two file limits this node keeps, as HELLO declares them: set from the configuration like
     * [freeze], because a connection builds its HELLO with no configuration in hand.
     */
    @Volatile internal var maxFile: Long = 0
        private set
    @Volatile internal var maxFileLocal: Long = 0
        private set

    internal fun setFileLimits(internet: Long, lan: Long) {
        maxFile = internet
        maxFileLocal = lan
    }

    /** The first 8 characters, which is what logs and the peer list show beside the friendly name. */
    fun shortId(id: String?): String {
        return if (id == null) "?" else id.substring(0, Math.min(8, id.length))
    }

    /** The first 8 hex characters of a key, for logs that must not print the whole thing. */
    internal fun shortKey(hex: String?): String {
        return if (hex == null || hex.isEmpty()) "(none)" else hex.substring(0, Math.min(8, hex.length)) + "…"
    }

    /** The name a peer shows for this device. */
    internal fun name(): String {
        return Build.MODEL
    }

    /**
     * `tablet` or `phone`, from the smallest screen width. The intent is for the user to
     * be able to override it with the heuristic as the default; until that control exists the
     * heuristic is the value.
     */
    internal fun type(ctx: Context): String {
        val c = ctx.resources.configuration
        return if (c.smallestScreenWidthDp >= 600) "tablet" else "phone"
    }

    /**
     * `mains` | `high` | `medium` | `low`: four buckets and not a percentage, because peers show
     * it, and what this device acts on is one bucket: at `low` it refuses to relay.
     */
    internal fun battery(ctx: Context): String {
        if (charging(ctx)) return "mains"
        val bm: BatteryManager? = ctx.getSystemService(BatteryManager::class.java)
        val pct = if (bm == null) -1 else bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (pct < 0) return "medium"           // unknown: neither promise nor penalise
        if (pct >= 60) return "high"
        if (pct >= 25) return "medium"
        return "low"
    }

    /**
     * The two HELLO fields the relay election rates a node by.
     *
     * @property persistent can this device hold a connection while idle? **A declaration of
     *   capability, not an inference from type**: true only when the relay opt-out is off and the
     *   device is charging *and* has the exemptions it needs to survive being idle, because a
     *   non-rooted phone on charge still gets frozen, and electing it as the LAN's relay would
     *   elect a node that silently stops relaying. Saying "yes" here when the answer is "no" is
     *   worse than saying "no": the network would route through it and lose the traffic.
     */
    internal class Election(val persistent: Boolean, val type: String)

    /**
     * This device's [Election] fields, frozen by [freeze].
     *
     * Every peer rates this device by what its HELLO declared and keeps that for the life of the
     * link, while both inputs can change under a running process: `persistent` with the charger,
     * [type] when a foldable opens out past 600 dp. So both are read once, at service start and at
     * every reload, and every HELLO declares the frozen values and the election here rates this
     * device by them as well. That way every node's order agrees, which is the one thing the shared
     * order exists for: with a live value, a charger plugged in mid-session would make this end
     * pick a different relay from everyone else. A reload drops every link, so the next HELLOs
     * carry what it froze. A change in charge in between waits for that; RELAY_ASK still refuses
     * on the live battery reading.
     */
    @Volatile private var frozen: Election? = null

    /** Read [Election]'s inputs now and keep them; `relay_opt_out` from the configuration. */
    internal fun freeze(ctx: Context, relayOptOut: Boolean) {
        frozen = Election(!relayOptOut && charging(ctx) && exempt(ctx), type(ctx))
    }

    /**
     * See [frozen]. Before the first [freeze] it claims no persistence, the safe direction for the
     * reason given at [Election.persistent].
     */
    internal fun election(ctx: Context): Election {
        return frozen ?: Election(false, type(ctx))
    }

    private fun charging(ctx: Context): Boolean {
        val bm: BatteryManager? = ctx.getSystemService(BatteryManager::class.java)
        return bm != null && bm.isCharging
    }

    private fun exempt(ctx: Context): Boolean {
        val pm: PowerManager? = ctx.getSystemService(PowerManager::class.java)
        return pm != null && pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }
}
