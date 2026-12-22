package io.github.lcebot.clipsync.network

import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire

import org.json.JSONObject

import java.util.Collections
import java.util.LinkedHashSet
import java.util.TreeSet

/**
 * The first frame of every connection after its handshake: what a node declares about itself, in
 * both directions.
 *
 * Kept separate from [SecureChannel] because the two are different things: SecureChannel is the
 * transport (a socket, a handshake, a frame codec) and HELLO is the protocol's vocabulary.
 * Keeping the semantics here, off the live socket, is what lets a field like `lan` be read
 * and written against one typed object instead of an `optString` at each call site. It also
 * keeps Android's `Context` out of the semantic layer: building a declaration needs one to
 * ask `Node` for the device type and battery, and a data connection has no Context to give.
 * Hello takes values, not a Context; the caller that has a Context looks the values up.
 *
 * ## Field ‖ JSON key: this is the protocol document
 *
 * The Windows side (windows/clipsync) sends and reads the same keys, and there is no other written
 * record of them, so this table is the one both ends are kept in step by.
 *
 * ```
 *   v           "v"            int      protocol version; both ends must match exactly
 *   device      "device"       string   who this is: the fingerprint of the identity key the handshake
 *                                       proved, which the receiver checks against it. It is also what
 *                                       `from`, `to` and rosters name
 *   name        "name"         string   the name a human sees
 *   type        "type"         string   "pc" | "tablet" | "phone"
 *   persistent  "persistent"   bool     can this node hold a connection while idle
 *   battery     "battery"      string   "mains" | "high" | "medium" | "low"
 *   clipTs      "clip_ts"      long     this node's clipboard timestamp, for catch-up
 *   clipSha     "clip_sha"     string   digest of that clipboard; OPTIONAL (absent when empty)
 *   lan         "lan"          bool     dialler's verdict on whether the two are on one LAN;
 *                                       OPTIONAL: only the end that dialled sends it
 *   port        "port"         int      where this node LISTENS (an accepted socket's remote port
 *                                       is an ephemeral one and reaches nothing)
 *   dataOut     "data_out"     bool     can this node open data connections of its own
 *   role        "role"         string   OPTIONAL: absent on an ordinary peer link, "data" on a
 *                                       file-transfer connection, "pair" on a pairing one
 *   sha256      "sha256"       string   on a "data" connection, which transfer it belongs to
 *   clock       "clock"        long     this node's wall clock in ms as it builds the HELLO, so the
 *                                       link's clock offset is known before any clip is compared
 *   maxText     "max_text"     long     the largest text this node takes, in bytes; a sender keeps a
 *                                       larger one to itself
 *   maxFile     "max_file"     long     the file limit this node keeps for links over the internet
 *   maxFileLocal "max_file_local" long  ... and for links on the LAN; each end of a link takes the
 *                                       smaller of its own and the peer's for that kind of link
 *   maxFiles    "max_files"    int      how many files this node takes in one clip; likewise
 * ```
 *
 * Immutable, and parsed with `opt*` throughout: a HELLO arrives from the network, so a
 * missing or mistyped field is a peer bug, not an exception path. The one field whose absence is
 * fatal (`device`, on every connection but a pairing one) is checked by [readHello], because what to
 * do about it is a connection decision.
 */
class Hello private constructor(
    @JvmField val v: Int,
    present: Set<String>,
    /** Null when the peer sent none, which [readHello] refuses on a peer link or a data connection. */
    @JvmField val device: String? = null,
    /** "" when absent; the caller falls back to the address it dialled. */
    @JvmField val name: String = "",
    /** "?" when absent. */
    @JvmField val type: String = "?",
    /** "" when absent, which is the ordinary case on a peer link. */
    @JvmField val role: String = "",
    /** "" when the peer's clipboard is empty; it then omits the key entirely. */
    @JvmField val clipSha: String = "",
    /** "" unless [role] is [ROLE_DATA]. */
    @JvmField val sha256: String = "",
    @JvmField val persistent: Boolean = false,
    @JvmField val dataOut: Boolean = false,
    /** Meaningful only when [has]`("lan")`; the accepter never sends one back. */
    @JvmField val lan: Boolean = false,
    /** A bucket, not a percentage: "mains" | "high" | "medium" | "low". "medium" when absent. */
    @JvmField val battery: String = "medium",
    @JvmField val clipTs: Long = 0,
    /** 0 when absent; [clockOffset] is what a receiver uses. */
    @JvmField val clock: Long = 0,
    /** 0 when absent; the caller keeps whatever it already believed. */
    @JvmField val port: Int = 0,
    /** 0 when absent, and then the peer is sent no text at all. Both ends of a link always name it. */
    @JvmField val maxText: Long = 0,
    /** The two file limits likewise: 0 when absent, which makes 0 the limit of the link. */
    @JvmField val maxFile: Long = 0,
    @JvmField val maxFileLocal: Long = 0,
    /** Likewise 0 when absent. */
    @JvmField val maxFiles: Int = 0,
) {
    /**
     * Which keys this object actually carries.
     *
     * Nothing here can be answered from the field values. [audit] and [auditSent]
     * have to distinguish "the peer sent `lan=false`" from "the peer sent no `lan`", and
     * [toJson] has to reproduce the exact set a given kind of HELLO is supposed to contain:
     * a data connection's HELLO is five fields, and filling the others with defaults would be a
     * wire change dressed up as tidiness.
     */
    private val present: Set<String> = Collections.unmodifiableSet(present)

    /**
     * The peer's clock minus this device's, in ms, taken as the HELLO is parsed; 0 when the peer sent
     * no clock. It is low by the time the frame was under way, which PING and PONG correct.
     */
    @JvmField val clockOffset: Long = if (clock > 0) clock - Clock.timeOfDay() else 0

    /** Did the peer send this key at all? See [present]. */
    fun has(key: String): Boolean {
        return present.contains(key)
    }

    // ------------------------------------------------------------------ the wire
    /**
     * Back to the object that goes on the wire.
     *
     * Writes exactly [present] and nothing else, so each kind of HELLO keeps the shape its
     * factory gave it. The `if` per field is the mapping in executable form; the table in the
     * class comment is the same list in readable form, and they are meant to be checked against each
     * other.
     */
    fun toJson(): JSONObject {
        val o = JSONObject()
        if (present.contains(K_V)) o.put(K_V, v)
        if (present.contains(K_DEVICE)) o.put(K_DEVICE, device)
        if (present.contains(K_NAME)) o.put(K_NAME, name)
        if (present.contains(K_TYPE)) o.put(K_TYPE, type)
        if (present.contains(K_PERSISTENT)) o.put(K_PERSISTENT, persistent)
        if (present.contains(K_BATTERY)) o.put(K_BATTERY, battery)
        if (present.contains(K_CLIP_TS)) o.put(K_CLIP_TS, clipTs)
        if (present.contains(K_CLIP_SHA)) o.put(K_CLIP_SHA, clipSha)
        if (present.contains(K_LAN)) o.put(K_LAN, lan)
        if (present.contains(K_PORT)) o.put(K_PORT, port)
        if (present.contains(K_DATA_OUT)) o.put(K_DATA_OUT, dataOut)
        if (present.contains(K_ROLE)) o.put(K_ROLE, role)
        if (present.contains(K_SHA256)) o.put(K_SHA256, sha256)
        if (present.contains(K_CLOCK)) o.put(K_CLOCK, clock)
        if (present.contains(K_MAX_TEXT)) o.put(K_MAX_TEXT, maxText)
        if (present.contains(K_MAX_FILE)) o.put(K_MAX_FILE, maxFile)
        if (present.contains(K_MAX_FILE_LOCAL)) o.put(K_MAX_FILE_LOCAL, maxFileLocal)
        if (present.contains(K_MAX_FILES)) o.put(K_MAX_FILES, maxFiles)
        return o
    }

    // ------------------------------------------------------------------ the audit
    /**
     * Check a HELLO this end is about to send against [HELLO_SENT], once per process.
     *
     * The counterpart of [audit], and the reason `HELLO_SENT` is worth having at
     * all: the audit below is only as good as its constants, and a constant kept by hand beside the
     * method it describes is exactly the thing that drifts. This is what notices that someone added
     * a field to [control] and not to the contract; that is the same job `audit_hello_sent`
     * does on the Windows side, where it runs once at start-up for the same reason.
     *
     * Once, not per connection: the answer cannot change within a run, and a line per link
     * would be noise rather than a finding. [HELLO_OPTIONAL] applies on this side too:
     * `clip_sha` is left out by a node with an empty clipboard, and that is a state, not an
     * omission.
     */
    internal fun auditSent() {
        if (!SENT_AUDITED.compareAndSet(false, true)) return
        val undeclared: MutableSet<String> = TreeSet(present)
        undeclared.removeAll(HELLO_SENT)
        val unsent: MutableSet<String> = TreeSet(HELLO_SENT)
        unsent.removeAll(HELLO_OPTIONAL)
        unsent.removeAll(present)
        if (!undeclared.isEmpty() || !unsent.isEmpty())
            Logger.w("HELLO_SENT is out of date: we send but do not declare " + undeclared +
                "; declared but not sent " + unsent)
    }

    /**
     * One line when the two ends do not agree on what HELLO is for.
     *
     * Every asymmetry this protocol has grown looks the same from the outside: one end sends
     * a field, the other never reads it, and the feature that field exists for simply does not
     * happen: no exception, no timeout, nothing in either log. The two sets above make that
     * checkable at the one moment both halves are in hand, and the cost is a comparison of a dozen
     * strings once per link.
     *
     * Their upkeep is the honest cost: they are maintained by hand beside the methods they
     * describe, so a new field added to one and not to the set here makes this line lie in the
     * opposite direction. [auditSent] closes half of that hole: it compares a real outgoing
     * HELLO against [HELLO_SENT], but nothing can check [HELLO_READ] the same way,
     * because "which fields does this end actually consume" is not a set the code can be asked for.
     * It is still the cheaper failure: a spurious warning is read, a silent gap is not.
     *
     * @param peerLabel what to call the peer in the warning
     */
    internal fun audit(peerLabel: String?) {
        val ignored: MutableSet<String> = TreeSet(present)
        ignored.removeAll(HELLO_READ)
        val missing: MutableSet<String> = TreeSet(HELLO_READ)
        missing.removeAll(present)
        missing.removeAll(HELLO_OPTIONAL)
        if (!ignored.isEmpty() || !missing.isEmpty())
            Logger.w("hello audit with " + peerLabel + ": peer sent but we ignore " + ignored +
                "; we expect but peer omits " + missing)
    }

    companion object {
        // ---- JSON keys, named once so the table above cannot drift from the code below.
        internal const val K_V = "v"
        internal const val K_DEVICE = "device"
        internal const val K_NAME = "name"
        internal const val K_TYPE = "type"
        internal const val K_PERSISTENT = "persistent"
        internal const val K_BATTERY = "battery"
        internal const val K_CLIP_TS = "clip_ts"
        internal const val K_CLIP_SHA = "clip_sha"
        internal const val K_LAN = "lan"
        internal const val K_PORT = "port"
        internal const val K_DATA_OUT = "data_out"
        internal const val K_ROLE = "role"
        internal const val K_SHA256 = "sha256"
        internal const val K_CLOCK = "clock"
        internal const val K_MAX_TEXT = "max_text"
        internal const val K_MAX_FILE = "max_file"
        internal const val K_MAX_FILE_LOCAL = "max_file_local"
        internal const val K_MAX_FILES = "max_files"

        /** The two connections that are not peer links, and say so. */
        const val ROLE_DATA = "data"
        const val ROLE_PAIR = "pair"

        // -------------------------------------------------------------- building our own
        /**
         * This node's declaration on an ordinary peer link.
         *
         * Every argument is a value the caller looked up; nothing here touches Android. `clock` is
         * read here instead, because it has to be the moment the HELLO is built. `clipSha`
         * may be null, and so may `lan`, on the end that accepted; the key is then left out rather than
         * sent empty, see [HELLO_OPTIONAL].
         * `persistent` and `type` are the frozen `Node.election` values, which this device's own
         * election rates it by as well.
         */
        fun control(
            device: String, name: String, type: String, persistent: Boolean,
            battery: String, clipTs: Long, clipSha: String?, lan: Boolean?, port: Int,
            maxText: Long, maxFile: Long, maxFileLocal: Long, maxFiles: Int,
        ): Hello {
            val keys: MutableSet<String> = LinkedHashSet()
            Collections.addAll(keys, K_V, K_DEVICE, K_NAME, K_TYPE, K_PERSISTENT, K_BATTERY, K_CLIP_TS)
            if (clipSha != null) keys.add(K_CLIP_SHA)
            if (lan != null) keys.add(K_LAN)
            Collections.addAll(keys, K_PORT, K_DATA_OUT, K_CLOCK, K_MAX_TEXT, K_MAX_FILE, K_MAX_FILE_LOCAL,
                K_MAX_FILES)
            return Hello(
                v = Wire.PROTOCOL_VERSION, present = keys, device = device, name = name, type = type,
                clipSha = clipSha ?: "", persistent = persistent, dataOut = true, lan = lan ?: false,
                battery = battery, clipTs = clipTs, clock = Clock.timeOfDay(), port = port, maxText = maxText,
                maxFile = maxFile, maxFileLocal = maxFileLocal, maxFiles = maxFiles)
        }

        /**
         * A file-transfer connection's declaration: whose transfer, and for which file.
         *
         * Deliberately not a peer's HELLO. It carries no capability flags and no clipboard state
         * because nothing on the far side enrols a data connection as a peer; `role` is read
         * before any of that happens. The `device` says whose link these bytes belong to, and is checked
         * against the identity the handshake proved, as on a peer link.
         */
        fun data(device: String, name: String, sha256: String): Hello {
            val keys: MutableSet<String> = LinkedHashSet()
            Collections.addAll(keys, K_V, K_DEVICE, K_NAME, K_ROLE, K_SHA256)
            return Hello(
                v = Wire.PROTOCOL_VERSION, present = keys, device = device, name = name, role = ROLE_DATA,
                sha256 = sha256)
        }

        /**
         * A pairing client's declaration: who is asking, and nothing that only a configured node has.
         *
         * No `device` on purpose: the provider takes that from the identity the handshake proved, which
         * is the only place it can be trusted from. What it does send, a name and a device type, is
         * exactly what the provider puts in front of the user before handing the key over, and it is
         * authenticated by nothing but the code, which is the point: a guesser still has to appear
         * under a name the person recognises.
         */
        fun pair(name: String, type: String): Hello {
            val keys: MutableSet<String> = LinkedHashSet()
            Collections.addAll(keys, K_V, K_ROLE, K_NAME, K_TYPE)
            return Hello(v = Wire.PROTOCOL_VERSION, present = keys, name = name, type = type, role = ROLE_PAIR)
        }

        /** Parse what a peer sent. Never throws: every field is optional at this layer. */
        fun parse(o: JSONObject): Hello {
            val keys: MutableSet<String> = LinkedHashSet()
            val it = o.keys()
            while (it.hasNext()) keys.add(it.next())
            return Hello(
                v = o.optInt(K_V, -1),
                present = keys,
                device = if (o.opt(K_DEVICE) == null) null else o.optString(K_DEVICE),
                name = o.optString(K_NAME, ""),
                type = o.optString(K_TYPE, "?"),
                role = o.optString(K_ROLE, ""),
                clipSha = o.optString(K_CLIP_SHA, ""),
                sha256 = o.optString(K_SHA256, ""),
                persistent = o.optBoolean(K_PERSISTENT, false),
                dataOut = o.optBoolean(K_DATA_OUT, false),
                lan = o.optBoolean(K_LAN, false),
                battery = o.optString(K_BATTERY, "medium"),
                clipTs = o.optLong(K_CLIP_TS, 0),
                clock = o.optLong(K_CLOCK, 0),
                port = o.optInt(K_PORT, 0),
                maxText = o.optLong(K_MAX_TEXT, 0),
                maxFile = o.optLong(K_MAX_FILE, 0),
                maxFileLocal = o.optLong(K_MAX_FILE_LOCAL, 0),
                maxFiles = o.optInt(K_MAX_FILES, 0))
        }

        /**
         * Fields this end puts in a peer-link HELLO. Keep in lockstep with [control], and
         * [auditSent] says so in the log when they have drifted apart.
         */
        internal val HELLO_SENT: Set<String> = java.util.Set.of(
            K_V, K_DEVICE, K_NAME, K_TYPE, K_PERSISTENT, K_BATTERY, K_CLIP_TS, K_CLIP_SHA,
            K_LAN, K_PORT, K_DATA_OUT, K_CLOCK, K_MAX_TEXT, K_MAX_FILE, K_MAX_FILE_LOCAL, K_MAX_FILES)

        /** Fields this end actually consumes from a peer's HELLO. Keep in lockstep with [parse]. */
        internal val HELLO_READ: Set<String> = java.util.Set.of(
            K_V, K_DEVICE, K_NAME, K_TYPE, K_PERSISTENT, K_BATTERY, K_PORT, K_DATA_OUT, K_LAN,
            K_ROLE, K_CLIP_TS, K_CLIP_SHA, K_CLOCK, K_MAX_TEXT, K_MAX_FILE, K_MAX_FILE_LOCAL, K_MAX_FILES)

        /**
         * The three that may legitimately be missing, so the audits do not cry wolf over them.
         *
         * `role` marks the two non-peer connections and is absent on every ordinary one,
         * `clip_sha` is omitted by a peer with nothing on its clipboard, and `lan` is sent
         * only by the end that dialled; the accepter takes the dialler's word for it and never sends
         * one back, so the dialler never sees one.
         *
         * The Windows side's HELLO_OPTIONAL has a fourth entry, `sha256`. It needs it because
         * its HELLO_READ lists `sha256`, because the PC reads the field on a data connection through the
         * same contract, while this end's [HELLO_READ] does not: a data connection is answered
         * before the audit runs (see [readHello]), so `sha256` can never be
         * missing from anything audited here. Listing it would declare a rule this end has no use for.
         */
        internal val HELLO_OPTIONAL: Set<String> = java.util.Set.of(K_ROLE, K_CLIP_SHA, K_LAN)

        /** So the sent-side audit says its piece once per process, like the Windows side's start-up call. */
        private val SENT_AUDITED = java.util.concurrent.atomic.AtomicBoolean(false)
    }
}
