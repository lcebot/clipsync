package io.github.lcebot.clipsync

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.util.UUID

/**
 * This device on the network: a session, a device, a type, and what it can promise about
 * staying connected. Every one of these is declared in HELLO and believed by peers; none of them is
 * inferred from an address or a name, and the `device` is also proved by the handshake.
 *
 * **The session is generated once per process and never stored.** It identifies a run, not an
 * installation, and every use of it is within one run: link dedup, the self-connection guard, the
 * recipient list in an OFFER, the priority tie-break. All of those compare sessions that arrived in
 * a HELLO on a connection that is currently open. Nothing compares a session against one from last
 * week.
 *
 * Persisting it would only buy one thing, a restart being recognised as the same node, at the cost
 * of atomic writes, a half-written failure mode, and, worst, a value people could copy into a
 * collision. Two nodes sharing one session breaks dedup and relay selection in ways that are very
 * hard to trace back to their cause. A fresh UUID per start cannot collide at all.
 *
 * What that costs, accepted deliberately: after an *unclean* restart, a peer that has not
 * yet noticed the old TCP connection is dead sees the returning node as a new one, so for up to one
 * read timeout it holds a live link and a stale one and cannot collapse them by session. That is
 * bounded, self-healing, and costs duplicate delivery rather than lost delivery.
 *
 * **The `device` is the installation's**: the [Noise.fingerprint] of an X25519 identity key that
 * is made on first need, kept in `filesDir/identity.key`, and never sent anywhere. The handshake
 * proves it, so it cannot be claimed without the key, which is what the trust list
 * ([TrustList]) keys on. It is deliberately not the session: a copied identity file (a restored
 * backup, say) makes two devices share one `device`, and that must not break dedup or relay choice.
 */
object Node {
    /**
     * Generated when this class is first touched, which is once per process; the sync service and
     * the UI run in separate processes and therefore have separate sessions, which is correct: only
     * the service opens links, and only its session is ever declared.
     */
    private val SESSION: String = UUID.randomUUID().toString()

    internal fun session(): String {
        return SESSION
    }

    /** This installation's identity key pair and the `device` it gives. */
    internal class Identity(val privateKey: ByteArray) {
        val publicKey: ByteArray = Noise.publicKey(privateKey)
        val device: String = Noise.fingerprint(publicKey)
    }

    internal const val IDENTITY_FILE = "identity.key"

    @Volatile private var identity: Identity? = null

    /**
     * This installation's identity, read from [IDENTITY_FILE] or made there on first need, once per
     * process.
     *
     * The sync service loads it as it starts. The UI process reads it only to pair, because pairing
     * runs there and its handshake has to prove the same identity the links do; for display the UI
     * learns the `device` from the published status. So two processes can reach the first
     * creation together, and [loadIdentity] makes the first creator win.
     */
    internal fun identity(ctx: Context): Identity {
        identity?.let { return it }
        synchronized(this) {
            identity?.let { return it }
            val loaded = loadIdentity(File(ctx.applicationContext.filesDir, IDENTITY_FILE))
            identity = loaded
            return loaded
        }
    }

    /** This installation's `device`. Only after [identity] has run in this process, as the service does first. */
    internal fun device(): String {
        return (identity ?: throw IllegalStateException("identity not loaded")).device
    }

    /**
     * Read the key, or make one. A file that exists and does not hold a key is replaced, with a
     * warning: the device then looks new to its peers' trust lists, which costs at most a pairing
     * for a peer that later comes back on an old key. A file that cannot be read at all is an
     * error rather than a reason to replace it.
     *
     * A new key is written to a temporary file of this process's own and moved into place without
     * replacing anything, so a key another process got there with first is read rather than
     * overwritten. Not `ATOMIC_MOVE`: on Linux that is a plain rename, which replaces an existing
     * target. The plain move checks for the target and then renames, so creation also holds a lock
     * on a file beside the key that both processes take, which closes the gap between the two.
     */
    private fun loadIdentity(file: File): Identity {
        RandomAccessFile(File(file.path + ".lock"), "rw").use { raf ->
            val lock = raf.channel.lock()
            try {
                readIdentity(file)?.let { return it }
                if (file.exists()) {
                    Logger.w("identity: " + file.name + " does not hold a key; making a new one," +
                            " so this device looks new to its peers' trust lists")
                    file.delete()
                }
                val fresh = Noise.generatePrivate()
                val tmp = File(file.path + "." + android.os.Process.myPid() + ".tmp")
                try {
                    FileOutputStream(tmp).use { out ->
                        out.write((Crypto.toHex(fresh) + "\n").toByteArray(StandardCharsets.US_ASCII))
                        out.flush()
                        out.fd.sync()
                    }
                    java.nio.file.Files.move(tmp.toPath(), file.toPath())
                } catch (e: FileAlreadyExistsException) {
                    tmp.delete()
                    readIdentity(file)?.let { return it }
                    throw IOException(file.name + " appeared but does not hold a key", e)
                } catch (e: IOException) {
                    tmp.delete()
                    Logger.w("identity: could not save " + file.name + " (" + e + "); the next start" +
                            " makes another key")
                }
                val made = Identity(fresh)
                Logger.i("identity: made a new identity key, device " + shortId(made.device))
                return made
            } finally {
                lock.release()
            }
        }
    }

    /** The key in `file`, or null when there is no file or it does not hold one. */
    private fun readIdentity(file: File): Identity? {
        if (!file.exists()) return null
        val key = Crypto.fromHex(String(file.readBytes(), StandardCharsets.US_ASCII).trim())
        return if (key != null && key.size == Noise.DH_LEN) Identity(key) else null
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

    /**
     * The first 8 characters of a session or a `device`, which is what logs and the peer list show
     * beside the friendly name.
     */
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
