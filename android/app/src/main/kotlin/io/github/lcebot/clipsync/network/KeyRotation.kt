package io.github.lcebot.clipsync.network

import android.content.Context
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.config.ConfigChecks
import io.github.lcebot.clipsync.config.ConfigFile
import io.github.lcebot.clipsync.config.Keys
import io.github.lcebot.clipsync.config.Setting
import io.github.lcebot.clipsync.security.Crypto
import io.github.lcebot.clipsync.security.Node
import io.github.lcebot.clipsync.security.TrustList

import org.json.JSONObject

/**
 * The key schedule: when this device's PSK ages out, what replaces it, and agreeing on both with
 * every peer.
 *
 * One schedule per device, held in the configuration, which is why this class reads the
 * configuration through [Host] and hands back the one a schedule change saved, rather than keeping
 * a copy of its own: the schedule and every other setting are one file, and one reload of it.
 *
 * **Locking.** Every change to the schedule reads the configuration, works out the new schedule
 * and persists it under [scheduleLock]. Link threads reconcile and the heartbeat rotates, and two
 * of them starting from the same configuration would each persist a result missing the other's
 * change, such as a rotation computed from the older list dropping a key just accepted from a
 * peer. Announcing happens after the lock is released, because it needs none of what the lock guards.
 * The announcement throttle is two volatiles whose worst race is one announcement more than
 * needed, which the peer answers without changing anything.
 */
internal class KeyRotation(private val ctx: Context, private val device: DeviceState, private val host: Host) {

    /** What the key schedule needs from the device, besides its [DeviceState]. */
    internal interface Host {
        /** Run on this configuration from here on. */
        fun adopt(cfg: Config)

        /** Every registered link, for announcing a changed schedule. */
        fun links(): Iterable<Link>
    }

    companion object {
        /**
         * Shortest gap between two key announcements.
         *
         * A backstop, not a scheduler. Announcing is the response to a schedule that changed, and
         * with an idempotent `agreed()` a settled pair changes nothing and says nothing, so in
         * ordinary running this limit is never reached. It is here because the failure it bounds is
         * expensive and self-feeding: an announcement provokes a reply, a reply that looks like a change
         * provokes another announcement, and every turn of that loop rewrites the file holding the PSK.
         * Five seconds keeps a real change prompt and makes the loop, if one is ever reintroduced,
         * merely noisy instead of destructive.
         */
        private const val ANNOUNCE_MIN_GAP_MS = 5_000L

        /**
         * What the fallback is, for the one log line that has to explain it.
         *
         * Named rather than inlined because it is the answer to "then how does the key ever age?":
         * [Keys.Schedule.from] anchors an unwritten activation time to the configuration file's
         * modification time, so even with this write failing forever the key still ages, just from the
         * file rather than from the field. What it cannot do is age from a clock that restarts with the
         * process.
         */
        private const val FILE_AGE_NOTE = "the configuration file's modification time"

        /** What the file itself says about when the key started; 0 means "it does not say". */
        private fun storedKeyAge(ctx: Context): Long = Setting.PSK_SINCE.of(ConfigFile.raw(ctx))

        /** Is `secret` the key this hex names? */
        private fun matches(secret: ByteArray, hex: String?): Boolean {
            if (hex == null || hex.length != secret.size * 2) return false
            for (i in secret.indices) {
                val b = (Character.digit(hex[2 * i], 16) shl 4) or Character.digit(hex[2 * i + 1], 16)
                if ((secret[i].toInt() and 0xff) != b) return false
            }
            return true
        }
    }

    /** Serialises every read, reconcile and persist of the schedule; see the class KDoc. */
    private val scheduleLock = Any()

    /** When the last announcement went out, for [announceKeys]. */
    @Volatile
    private var lastAnnounceMs: Long = 0

    /** The schedule the last announcement carried, so a repeat of it can be recognised. */
    @Volatile
    private var lastAnnounced: Keys.Schedule? = null

    /**
     * Write down when the key started, if the file does not say.
     *
     * "I do not know when this key started" is read as NOW (see Keys.Schedule.from), which is the
     * safe reading but is not a durable one: it is re-decided at every launch, so a key whose
     * psk_since was never written, whether typed in by hand or edited into the file, is zero days
     * old at every launch and never reaches the rotation deadline at all. Recording the answer
     * once turns the guess into a fact, and the check costs one property read.
     */
    fun recordKeyAge() {
        synchronized(scheduleLock) {
            val sched = device.config().keys
            if (sched.psk.isEmpty() || storedKeyAge(ctx) != 0L) return
            persistSchedule(sched, sched)      // its `since` is already the anchor
        }
        // Read back, and the read-back is not belt-and-braces. If the write silently does not
        // land, this branch runs again at every launch, and the log line below has to say
        // that plainly, rather than reporting the same "recorded it" every time, so a stuck
        // write shows up in the log instead of quietly failing to reach a rotation that never
        // happens.
        val stored = storedKeyAge(ctx)
        if (stored == 0L) {
            Logger.w("key age: psk_since is still unset after writing it, so rotation cannot" +
                    " measure this key's age from the file. Falling back to " + FILE_AGE_NOTE)
        } else {
            Logger.i("key age was unknown; recorded it as " + java.util.Date(stored))
        }
    }

    /**
     * Read the configuration again and run on it.
     *
     * As one step with every schedule change: one saved between the reading and the adopting would be
     * on disk and not in use, and from then on [persistSchedule] would refuse every later one, because
     * the stored key is another than the one in use.
     *
     * @throws RuntimeException when the configuration is invalid; the one in use stays
     */
    fun reload() {
        synchronized(scheduleLock) { host.adopt(Config.load(ctx)) }
    }

    /**
     * Send this device's key schedule to one peer.
     *
     * Sent right after HELLO on every control connection (both sides), and whenever the schedule
     * changes (successor generated, promoted, or reconciled). The frame is cheap and harmless if the
     * peer ignores it, so it is sent whether or not rotation is on: a device with rotation off
     * still has a [Keys.Schedule] with a possibly non-empty ring, and a peer needs to hear
     * that to align its own.
     */
    fun sendKeys(c: LinkConnection) {
        val s = device.config().keys
        if (s.psk.isEmpty()) return       // no key yet, nothing to tell
        try {
            val msg = JSONObject()
            msg.put("psk", s.psk)
            msg.put("since", s.since)
            msg.put("next", s.next)
            c.sendJson(Wire.T_KEYS, msg)
        } catch (e: Exception) {
            Logger.i("could not send key schedule: $e")
        }
    }

    /**
     * Send T_KEYS to every connected peer, unless this is the same thing said moments ago.
     *
     * Both halves of that condition matter. Rate-limiting alone would swallow a real change that
     * happened to follow a reconciliation closely: a generated successor announced nowhere waits
     * until the next phase transition, which is half a day away. Comparing alone would not bound a loop
     * that alternates between two schedules. Together they silence the repetition and nothing else.
     */
    private fun announceKeys() {
        val s = device.config().keys
        val now = System.currentTimeMillis()
        if (s == lastAnnounced && now - lastAnnounceMs < ANNOUNCE_MIN_GAP_MS) return
        lastAnnounced = s
        lastAnnounceMs = now
        for (l in host.links()) {
            if (l.isOpen()) sendKeys(l.connection())
        }
    }

    /**
     * A peer reported its key schedule. Reconcile, persist if anything changed, and reply with ours
     * so the peer can do the same.
     */
    fun onKeys(l: Link, msg: JSONObject) {
        val theirPsk = msg.optString("psk", "").trim().lowercase()
        val theirNext = msg.optString("next", "").trim().lowercase()
        if (theirPsk.isEmpty()) return
        // Refused at the door, not at the file. A peer holding the PSK could otherwise name anything
        // at all as the network's next key, and the value goes straight into the configuration,
        // where a `psk_next` that is not hex is read back on every inbound connection and makes all
        // of them fail. One malformed frame, and the device can never be reached again.
        if (ConfigChecks.checkPsk(theirPsk) != null) {
            Logger.w("keys: " + l.connection().peerInfo.label + " sent a malformed psk, ignored")
            return
        }
        if (ConfigChecks.checkPskOrEmpty(theirNext) != null) {
            Logger.w("keys: " + l.connection().peerInfo.label + " sent a malformed successor, ignored")
            return
        }
        if (reconcile(l, theirPsk, theirNext)) {
            // Tell every peer the result, including the one that triggered this, so it hears the
            // outcome of the tie-break if there was one.
            announceKeys()
        }
    }

    /** The read, reconcile and persist half of [onKeys]; true when the schedule changed. */
    private fun reconcile(l: Link, theirPsk: String, theirNext: String): Boolean {
        synchronized(scheduleLock) {
            val before = device.config().keys
            // Which key the handshake used decides whether the peer may lead. A peer on the current key
            // or on the successor is where the network is going; one that authenticated with a
            // superseded ring key is behind, and rotation exists precisely because a superseded key may
            // have leaked, so letting it nominate the next key would turn a past compromise into a
            // present takeover. Its right to *connect* is the trust list's to grant: the ring key let it
            // in only because it had connected with that key before, and the "peer is behind" branch of
            // reconcile teaches it our schedule instead.
            val trusted = matches(l.connection().matchedSecret, before.psk) ||
                    (!before.next.isEmpty() && matches(l.connection().matchedSecret, before.next))
            if (!trusted && before.wouldAdopt(theirPsk)) {
                Logger.w("keys: " + l.connection().peerInfo.label + " authenticated with a retired key" +
                        " and asked us onto " + Node.shortKey(theirPsk) + "; not adopting it")
            }
            val after = before.reconcile(theirPsk, theirNext, System.currentTimeMillis(), trusted)
            // Spelled out rather than left to identity or to equals(). Identity would call every frame a
            // change, because `agreed()` returns a new object each time; equals() ignores `agreedAt`,
            // which is right for the storm and wrong for the FIRST agreement, because that one moves the
            // phase from STRANDED to DUE and absolutely must be written down, or the promotion it unlocks
            // is forgotten at the next restart. Both facts are stated here so neither can be lost to a
            // later edit of either operator.
            // `old` and `since` are in the list although a change to either today implies a changed psk:
            // adopt() and promoted() rewrite all three together. They are here so that a future schedule
            // transition which touches only the ring cannot be silently dropped, and so that this reads
            // the same as the Windows side's check rather than being a shorter list someone has to
            // diff by eye.
            val changed = after.psk != before.psk ||
                    after.next != before.next ||
                    after.retireAt != before.retireAt ||
                    after.since != before.since ||
                    after.old != before.old ||
                    (before.agreedAt == 0L && after.agreedAt != 0L)
            if (changed) {
                Logger.i("key schedule reconciled with " + l.connection().peerInfo.label +
                        ": psk=" + Node.shortKey(after.psk) +
                        (if (after.next.isEmpty()) "" else " next=" + Node.shortKey(after.next)))
            }
            return changed && persistSchedule(before, after)
        }
    }

    /**
     * Persist the key schedule worked out from [before] to the configuration file and run on the
     * result.
     *
     * Uses [ConfigFile.saveIf], which merges and validates, so all other settings survive and
     * the PSK field changes when a promotion swaps the key. The trust list follows the schedule:
     * a key that left it takes its list along. Caller holds [scheduleLock].
     *
     * Only while the stored key is still the one of [before]. The settings and pairing screens save
     * from the other process, so a key the user has just set can be in the file before this process
     * has read it, and a schedule worked out from the key it replaced must not take its place.
     *
     * @return whether the schedule is stored and in use
     */
    private fun persistSchedule(before: Keys.Schedule, after: Keys.Schedule): Boolean {
        try {
            val saved = ConfigFile.saveIf(ctx, after.toProperties()) { Config.from(it).keys.psk == before.psk }
            if (saved == null) {
                Logger.i("rotation: another key was stored in the meantime; leaving the schedule to the reload")
                return false
            }
            host.adopt(saved)
            TrustList.of(ctx).prune(saved.keys)
            return true
        } catch (e: Exception) {
            Logger.w("rotation: could not save schedule: $e")
            return false
        }
    }

    /**
     * The rotation clock, called from the heartbeat every ~30 s.
     *
     * Pure phase-based: at each tick it asks "what phase is the key in?" and does the one thing
     * that phase calls for, or nothing if no action is due. The design is intentionally incremental
     * generating now, announcing on the next heartbeat (or sooner via onConnected), and promoting
     * later, so a process that dies between ticks loses nothing.
     */
    fun checkRotation() {
        if (rotate()) announceKeys()
    }

    /** The read, reconcile and persist half of [checkRotation]; true when the schedule changed. */
    private fun rotate(): Boolean {
        synchronized(scheduleLock) {
            val cfg = device.config()
            if (!cfg.rotate) return false
            val s = cfg.keys
            if (s.psk.isEmpty()) return false
            val now = System.currentTimeMillis()
            val phase = s.phase(now)
            var next: Keys.Schedule? = null
            when (phase) {
                Keys.Phase.PRE_RETIRED -> {
                    if (s.next.isEmpty()) {
                        val successor = Crypto.randomPskHex()
                        next = s.withNext(successor)
                        Logger.i("rotation: generated successor " + Node.shortKey(successor) +
                                ", announcing to peers")
                    }
                }
                Keys.Phase.DUE -> {
                    val promoted = s.promoted(now)
                    next = promoted
                    Logger.i("rotation: promoted successor to current key " +
                            Node.shortKey(promoted.psk))
                }
                Keys.Phase.STRANDED -> {
                    next = s.extended()
                    Logger.i("rotation: no peer agreed, extending deadline by " +
                            Keys.EXTEND_MS / 3600_000L + " h")
                }
                else -> {
                }
            }
            if (next == null) return false
            return persistSchedule(s, next)
        }
    }
}
