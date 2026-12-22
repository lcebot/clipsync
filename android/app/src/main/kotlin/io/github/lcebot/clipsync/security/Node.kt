package io.github.lcebot.clipsync.security

import android.annotation.SuppressLint
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import io.github.lcebot.clipsync.base.AtomicFile
import io.github.lcebot.clipsync.base.Hex
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.config.Config
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * This device on the network: a `device`, a type, and what it can promise about staying connected.
 * Every one of these is declared in HELLO and believed by peers; none of them is inferred from an
 * address or a name, and the `device` is also proved by the handshake.
 *
 * **The `device` is the one name a node goes by**: the [Noise.fingerprint] of an X25519 identity key.
 * Links are told apart by it, OFFERs and rosters name it, it breaks ties, the trust list ([TrustList])
 * records it, and it is how a connection that leads back here is recognised. It cannot be claimed
 * without the private key, because every handshake proves that key.
 *
 * **The key is derived on each start and stored nowhere.** It is made of two parts:
 *
 * - a random seed, kept in `filesDir/identity.seed`, which nobody else knows;
 * - the id Android gives this app on this device ([hardware]), which no other device has.
 *
 * So this device has the same `device` on every start, while app data copied to another one, seed
 * included, gives that one a `device` of its own. A stored key would be copied along, and two devices
 * with one `device` take each other for themselves. Android's id alone would not do either: it is an id
 * and not a secret, and a key that can be worked out proves nothing.
 */
object Node {
    /** This installation's identity key pair and the `device` it gives. */
    internal class Identity(val privateKey: ByteArray) {
        val publicKey: ByteArray = Noise.publicKey(privateKey)
        val device: String = Noise.fingerprint(publicKey)
    }

    private const val SEED_FILE = "identity.seed"
    private const val SEED_LEN = 32

    @Volatile private var identity: Identity? = null

    /**
     * This installation's identity, derived from the seed in [SEED_FILE], which is made there on first
     * need, and from [hardware]. Worked out once per process and kept.
     *
     * The sync service loads it as it starts. The UI process reads it only to pair, because pairing
     * runs there and its handshake has to prove the same identity the links do; for display the UI
     * learns the `device` from the published status. So two processes can reach the first
     * creation together, and [loadSeed] makes the first creator win.
     */
    internal fun identity(ctx: Context): Identity {
        identity?.let { return it }
        synchronized(this) {
            identity?.let { return it }
            val hash = MessageDigest.getInstance("SHA-256")
            hash.update("clipsync identity key".toByteArray(StandardCharsets.US_ASCII))
            hash.update(loadSeed(File(ctx.applicationContext.filesDir, SEED_FILE)))
            hash.update(hardware(ctx).toByteArray(StandardCharsets.UTF_8))
            val made = Identity(hash.digest())
            identity = made
            return made
        }
    }

    /** This installation's `device`. Only after [identity] has run in this process, as the service does first. */
    internal fun device(): String {
        return (identity ?: throw IllegalStateException("identity not loaded")).device
    }

    /**
     * A text that is the same on every start of this device and another on every other one.
     *
     * ANDROID_ID differs per device, per user of it and per signing key of the app, and lasts until a
     * factory reset, so it also tells a clone in a second profile from the original. It needs no
     * permission, unlike a serial number.
     */
    @SuppressLint("HardwareIds")               // an id of the hardware is what this is for, and it stays here
    private fun hardware(ctx: Context): String {
        val id = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
        if (!id.isNullOrEmpty()) return id
        // Better than nothing, which would be the same on every device that gives none.
        Logger.w("identity: Android gives no id of this device, so its model stands in for one")
        return Build.MANUFACTURER + "|" + Build.MODEL + "|" + Build.DEVICE
    }

    /**
     * Read the seed, or make one. A file that exists and does not hold a seed is replaced, with a
     * warning: the device then looks new to its peers' trust lists, which costs at most a pairing
     * for a device that comes back on an old key. A file that cannot be read at all is an
     * error rather than a reason to replace it.
     *
     * Looking and creating are one step under [AtomicFile.locked], so a seed another process got there with
     * first is read rather than overwritten.
     */
    private fun loadSeed(file: File): ByteArray {
        return AtomicFile.locked(file) { readSeed(file) ?: makeSeed(file) }
    }

    /** A new seed, saved to `file` whatever it held. */
    private fun makeSeed(file: File): ByteArray {
        if (file.exists()) {
            Logger.w("identity: " + file.name + " does not hold a seed; making a new one," +
                    " so this device looks new to its peers' trust lists")
        }
        val seed = ByteArray(SEED_LEN)
        SecureRandom().nextBytes(seed)
        try {
            AtomicFile.write(file) { out ->
                out.write((Hex.encode(seed) + "\n").toByteArray(StandardCharsets.US_ASCII))
            }
        } catch (e: IOException) {
            Logger.w("identity: could not save " + file.name + " (" + e + "); the next start" +
                    " makes another one")
        }
        return seed
    }

    /** The seed in `file`, or null when there is no file or it does not hold one. */
    private fun readSeed(file: File): ByteArray? {
        if (!file.exists()) return null
        val seed = Hex.decode(String(file.readBytes(), StandardCharsets.US_ASCII).trim())
        return if (seed != null && seed.size == SEED_LEN) seed else null
    }

    /**
     * The limits this node keeps, as HELLO declares them: set from the configuration like
     * [freeze], because a connection builds its HELLO with no configuration in hand.
     */
    @Volatile internal var maxText: Long = 0
        private set
    @Volatile internal var maxFile: Long = 0
        private set
    @Volatile internal var maxFileLocal: Long = 0
        private set
    @Volatile internal var maxFiles: Int = 0
        private set

    internal fun setLimits(cfg: Config) {
        maxText = cfg.maxBytes.toLong()
        maxFile = cfg.maxFileBytes
        maxFileLocal = cfg.maxFileBytesLocal
        maxFiles = cfg.maxFiles
    }

    /**
     * The first 8 characters of a `device`, which is what logs and the peer list show beside the
     * friendly name.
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
     * order exists for: with a live value, a charger plugged in later would make this end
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

    /** Is ClipSync exempt from battery optimisation? */
    internal fun exempt(ctx: Context): Boolean {
        val pm: PowerManager? = ctx.getSystemService(PowerManager::class.java)
        return pm != null && pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }
}
