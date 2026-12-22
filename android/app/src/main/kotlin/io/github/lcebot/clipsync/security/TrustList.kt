package io.github.lcebot.clipsync.security

import android.content.Context
import io.github.lcebot.clipsync.base.AtomicFile
import io.github.lcebot.clipsync.base.Hex
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.config.Keys

import org.json.JSONArray
import org.json.JSONObject

import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * The trust list: which devices have connected with which key.
 *
 * Rotation assumes a superseded key may have leaked, and the ring keeps superseded keys acceptable
 * for about a week so a device that missed some rotations can still get back in. The trust list is
 * what reconciles the two: a ring key is tried only for a device that has already completed a control
 * link with it, so a leaked old key alone gets nobody in, while one of the user's own devices that
 * was away still catches up. The current key and its successor stay open to any device, since every
 * device holding them was handed them by this network, and a link on either adds the device to that
 * key's list.
 *
 * Stored per key, under a key id ([keyId]) so the file holds no key material and needs no
 * protection. At most [MAX_DEVICES] devices per key, the least recently recorded going first. A key's
 * list goes when the key leaves the schedule.
 *
 * Only the sync service reads and writes it, so the file is read once and then followed by this
 * object's own writes. Pairing adds nothing: the key it hands over is the current one, open to any
 * device, and the paired device is recorded by the ordinary rule on its first link. Links are
 * accepted concurrently, so every operation holds [lock].
 *
 * The Windows side (`windows/clipsync/security/trust.py`) keeps the same list, in the same
 * file format, by the same rules.
 */
internal class TrustList private constructor(private val file: File) {

    private val lock = Any()

    /** Key id to devices, least recently recorded first. */
    private var lists: MutableMap<String, MutableList<String>> = HashMap()

    /** Until the first [load]. */
    private var loaded = false

    // -- the file --
    /** Read the file the first time the list is needed. Under [lock]. */
    private fun load() {
        if (loaded) return
        loaded = true
        if (!file.exists()) return
        try {
            val raw = JSONObject(String(file.readBytes(), StandardCharsets.UTF_8))
            val o = if (raw.optInt("v", 0) == 1) raw.optJSONObject("keys") else null
            if (o == null) throw IOException("not a version 1 trust list")
            val it = o.keys()
            while (it.hasNext()) {
                val k = it.next()
                val arr = o.optJSONArray(k) ?: continue
                val devices = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) devices.add(arr.optString(i))
                while (devices.size > MAX_DEVICES) devices.removeAt(0)
                lists[k] = devices
            }
        } catch (e: Exception) {
            // Starting empty costs a pairing for a device that comes back on an old key, and only
            // that; the current key and its successor need no list.
            lists = HashMap()
            Logger.w("trust: cannot read " + file.name + " (" + e + "); starting with an empty list")
        }
    }

    /** Under [lock]. */
    private fun write() {
        try {
            val o = JSONObject()
            for ((k, devices) in lists) o.put(k, JSONArray(devices))
            val s = JSONObject().put("v", 1).put("keys", o).toString(1) + "\n"
            AtomicFile.write(file) { out -> out.write(s.toByteArray(StandardCharsets.UTF_8)) }
        } catch (e: Exception) {
            Logger.w("trust: could not save " + file.name + ": " + e)
        }
    }

    // -- the rule --
    /**
     * The keys a responder tries for a link from the device with this identity, in order: the
     * current key, the successor, then each ring key whose list holds that device, newest first.
     */
    fun candidates(sched: Keys.Schedule, remoteStatic: ByteArray): List<ByteArray> {
        val device = Noise.fingerprint(remoteStatic)
        synchronized(lock) {
            load()
            val out = ArrayList<ByteArray>()
            for (h in sched.accepted()) {
                // One malformed entry must not fail the whole accept: skipping it costs one peer
                // that happens to hold that key, while failing here would refuse every inbound
                // connection this device would ever see. Hex.decode answers null rather than
                // throwing, which is what makes skipping just that entry the natural thing to do.
                val key = Hex.decode(h)
                if (key == null) {
                    Logger.w("keys: skipping a malformed key in the schedule (" + Node.shortKey(h) + ")")
                    continue
                }
                val open = h == sched.psk || h == sched.next
                if (open || lists[keyId(key)]?.contains(device) == true) out.add(key)
            }
            return out
        }
    }

    /** `device` completed a control link with `key`. Saved only when the set changed. */
    fun record(key: ByteArray, device: String) {
        val kid = keyId(key)
        synchronized(lock) {
            load()
            val devices = lists.getOrPut(kid) { ArrayList() }
            val known = devices.remove(device)
            devices.add(device)
            while (devices.size > MAX_DEVICES) devices.removeAt(0)
            if (!known) write()
        }
    }

    /** Drop the lists of keys that are not the current key, the successor or in the ring. */
    fun prune(sched: Keys.Schedule) {
        val keep = HashSet<String>()
        for (h in sched.accepted()) {
            val key = Hex.decode(h) ?: continue
            keep.add(keyId(key))
        }
        synchronized(lock) {
            load()
            if (lists.keys.retainAll(keep)) write()
        }
    }

    companion object {
        const val FILE = "trust.json"
        private const val MAX_DEVICES = 32

        private val KEY_ID_LABEL = "clipsync key id".toByteArray(StandardCharsets.US_ASCII)

        /** A key's name in the file: the first 16 bytes of SHA-256 over a label and the key, in hex. */
        fun keyId(key: ByteArray): String {
            return Hex.encode(MessageDigest.getInstance("SHA-256").digest(KEY_ID_LABEL + key).copyOfRange(0, 16))
        }

        @Volatile
        private var instance: TrustList? = null

        /** The sync service's one view of `filesDir/trust.json`. */
        fun of(ctx: Context): TrustList {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val made = TrustList(File(ctx.applicationContext.filesDir, FILE))
                instance = made
                return made
            }
        }
    }
}
