package io.github.lcebot.clipsync.files

import io.github.lcebot.clipsync.base.Amount
import io.github.lcebot.clipsync.base.Clip
import io.github.lcebot.clipsync.base.Hex
import io.github.lcebot.clipsync.network.Link

import org.json.JSONArray
import org.json.JSONObject

/**
 * The header of an OFFER frame: one file a peer can have, as every path sends it, whether it is this
 * device's own clip, a forward, or a relay's offer to its waiters. Written and read here only.
 *
 * @param size      -1 when the sender gave none
 * @param seq       with [from], the seen-set key. A forwarder passes on the originator's pair and
 *                  never restamps it, because a file that reaches a device by two routes has to carry
 *                  the same pair both times or the second copy looks new and lands on the clipboard.
 * @param ts        the version of the clip the file belongs to, in this device's clock on both sides
 *                  of the wire: [parse] reads a received one into it, so a forward re-normalises the
 *                  version for the next hop simply by passing it on. Kept apart from [seq] because the
 *                  version has to follow each hop's clock and the seen-set key must not change at all.
 * @param from      the `device` the file is offered from, or for a forward, the
 *                  originator's. It is where a relay fetches the file.
 * @param to        the devices that have the clip or are sent it: the sender's direct peers, and for a
 *                  forward also those the received OFFER named. A direct peer that the file is over the
 *                  limit of is among them although it is sent nothing, so that nobody passes on to it
 *                  what the sender left it out of
 * @param forwarded false when the sender is passing on a clip of its own, true for a file it
 *                  received. The flag caps forwarding at one hop, exactly as the CLIP frame's does:
 *                  without it a file in a network that is not a tree comes back to a device that has
 *                  moved on, and lands on the clipboard over what the user copied since. A hop count
 *                  would say more; a boolean is what the text path already uses, and two mechanisms
 *                  for one rule is how they drift apart.
 * @param relayed   a relay's answer to the RELAY_ASK of the device it goes to, and to nobody else. It
 *                  is not news of a clip, which that device had from the originator, so its [seq], [ts]
 *                  and [from] say nothing, and without an ask still waiting for it, it is ignored. See
 *                  `FileExchange.onOffer`.
 * @param waived    the originator lifted the limits for this clip
 * @param place     where in a group of files this one belongs, or null for a single file
 */
internal data class Offer(
    val sha: String,
    val name: String,
    val mime: String,
    val size: Long,
    val seq: Long,
    val ts: Long,
    val from: String,
    val to: Set<String>,
    val forwarded: Boolean,
    val waived: Boolean,
    val place: Place? = null,
    val relayed: Boolean = false,
) {
    /**
     * A file's place in its group: which group, where in it, and the group's total, so the receiver
     * can refuse the whole group on its first OFFER rather than part of the way through.
     */
    data class Place(val group: String, val index: Int, val count: Int, val total: Long)

    /**
     * Can this be used at all? A digest becomes the name of a file here ([Partial]), so nothing
     * but a digest passes for one. The limits are checked on a group's total, which therefore has to
     * cover each of its files.
     */
    val wellFormed: Boolean
        get() = Hex.isDigest(sha) && size >= 0 && (place == null || Hex.isDigest(place.group) &&
                size <= place.total && place.index in 0 until place.count)

    /** What the limits are checked against: the whole group for one of its files, which goes whole or not at all. */
    val amount: Amount get() = if (place == null) Amount(size, 1) else Amount(place.total, place.count)

    /** Is this an older clip than the one [other] offers? Both versions are in this device's clock. */
    fun olderThan(other: Offer): Boolean = Clip.compareVersion(ts, from, other.ts, other.from) < 0

    /** This offer at the version of another one of the same file, and in its place in a group. */
    fun at(other: Offer): Offer = copy(seq = other.seq, ts = other.ts, from = other.from, place = other.place)

    fun toJson(): JSONObject {
        val hdr = JSONObject()
        hdr.put("seq", seq)
        hdr.put("ts", ts)
        hdr.put("name", name)
        hdr.put("mime", mime)
        hdr.put("size", size)
        hdr.put("sha256", sha)
        hdr.put("from", from)
        hdr.put("forwarded", forwarded)
        hdr.put("to", JSONArray(to))
        if (place != null) {
            hdr.put("bundle", place.group)
            hdr.put("index", place.index)
            hdr.put("count", place.count)
            hdr.put("total", place.total)
        }
        if (waived) hdr.put("limit_waived", true)
        if (relayed) hdr.put("relayed", true)
        return hdr
    }

    companion object {
        /**
         * Read the header [l]'s peer sent. Never throws over a field that is missing or of the wrong
         * type; the caller refuses what is not [wellFormed].
         */
        fun parse(o: JSONObject, l: Link): Offer {
            val to = LinkedHashSet<String>()
            val a = o.optJSONArray("to")
            if (a != null) for (i in 0 until a.length()) to.add(a.optString(i, ""))
            val group = o.optString("bundle")
            return Offer(
                sha = o.optString("sha256"),
                name = safeName(o.optString("name", "clip")),
                mime = o.optString("mime", "application/octet-stream"),
                size = o.optLong("size", -1),
                seq = o.optLong("seq", 0),
                ts = l.localTs(o.optLong("ts", 0)),
                from = o.optString("from", ""),
                to = to,
                forwarded = o.optBoolean("forwarded", false),
                waived = o.optBoolean("limit_waived", false),
                place = if (group.isEmpty()) null
                else Place(group, o.optInt("index", -1), o.optInt("count", 0), o.optLong("total", -1)),
                relayed = o.optBoolean("relayed", false),
            )
        }

        /**
         * A peer's suggested file name, reduced to something that can only ever name a file.
         *
         * The name in an OFFER is chosen by the sender and is the one piece of it that reaches the
         * filesystem, so it is treated as hostile. `File.getName()` alone is not enough on
         * Android: a backslash is an ordinary character here, so `"..\..\evil.so"` survives it
         * untouched and would reach MediaStore as a display name. Same rules as the Windows side's
         * `safe_name`, deliberately, because the two ends must reduce the same input to the same string,
         * or a file's name depends on which device received it.
         */
        private fun safeName(name: String): String {
            // Last segment taken by hand rather than with File.getName(), which differs from Python's
            // os.path.basename on a name ending in a separator: "a/b/" is "b" to one and "" to the
            // other, so the same OFFER would land under two different names depending on which end
            // received it. Splitting explicitly makes both cases resolve to "clip".
            val raw = name.replace('\\', '/')
            val cut = raw.lastIndexOf('/')
            // Not the spaces of other scripts, which trim() alone would take and the Windows side keeps.
            var s = (if (cut < 0) raw else raw.substring(cut + 1)).trim { it <= ' ' }
            if (s == "." || s == "..") return "clip"     // before filtering: neither has a filtered char
            s = s.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "_")
            return if (s.isEmpty()) "clip" else shorten(s)
        }

        /**
         * A long name loses the end of its stem and keeps its extension, because that is what says which
         * app opens the file. Characters are code points here, as they are to Python.
         */
        private fun shorten(name: String): String {
            val dot = name.lastIndexOf('.')
            val ext = if (dot > 0 && characters(name.substring(dot)) <= MAX_EXT) name.substring(dot) else ""
            var stem = name.substring(0, name.length - ext.length)
            val room = MAX_NAME - characters(ext)
            if (characters(stem) > room) stem = stem.substring(0, stem.offsetByCodePoints(0, room))
            while ((stem + ext).toByteArray().size > MAX_NAME_BYTES)
                stem = stem.substring(0, stem.offsetByCodePoints(stem.length, -1))
            return stem + ext
        }

        private fun characters(s: String): Int = s.codePointCount(0, s.length)

        /**
         * The longest name a received file gets, in characters and in bytes of UTF-8, of which the filesystem
         * allows 255, and the longest ending, dot included, that counts as its extension.
         */
        private const val MAX_NAME = 150
        private const val MAX_NAME_BYTES = 200
        private const val MAX_EXT = 16
    }
}

/** The chunk ranges a WANT and a PULL name, `[[from, until], ...]`. */
internal object Ranges {
    /**
     * What a frame asks for of a file of `n` chunks: all of it when it has no list, and nothing when the
     * list is empty. Ranges that repeat are served as often as they are named: only a paired device can ask,
     * and none does.
     */
    fun of(a: JSONArray?, n: Int): List<IntArray> {
        val out: MutableList<IntArray> = ArrayList()
        if (a == null) {
            out.add(intArrayOf(0, n))
            return out
        }
        for (i in 0 until a.length()) {
            val r: JSONArray? = a.optJSONArray(i)
            if (r != null && r.length() == 2) {
                out.add(intArrayOf(Math.max(0, r.optInt(0)), Math.min(n, r.optInt(1))))
            }
        }
        return out
    }

    fun json(rs: List<IntArray>): JSONArray {
        val a = JSONArray()
        for (r in rs) a.put(JSONArray().put(r[0]).put(r[1]))
        return a
    }
}
