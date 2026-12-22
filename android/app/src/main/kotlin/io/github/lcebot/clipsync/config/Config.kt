package io.github.lcebot.clipsync.config

import android.content.Context
import io.github.lcebot.clipsync.base.Amount
import io.github.lcebot.clipsync.base.Hex
import io.github.lcebot.clipsync.base.Wire

import java.util.Properties

/**
 * Everything is configured at runtime, in files/clipsync.conf, which MainActivity writes. A released
 * APK carries no configuration, which is also why it cannot carry anybody's key; [Setting] lists what
 * the file can hold and what applies where it says nothing.
 *
 * This is what that file means, parsed once and unchanging. [ConfigFile] reads and writes it. Every
 * value is validated in [from], by the [ConfigChecks] the UI runs live.
 *
 * Peers are found two ways, and the two are independent switches rather than a mode:
 * `discovery` asks the local network (mDNS), `direct` works through the `peers` list.
 * They are named for how a peer is found, not for the route taken to it; a listed address is very
 * often a LAN address too. At least one of them has to be on.
 */
class Config private constructor(p: Properties) {
    val peers: List<String>    // host names or literal addresses, in the order entered
    val direct: Boolean        // dial the list at all
    val discovery: Boolean     // look for peers on the local network (mDNS)
    val port: Int
    val psk: ByteArray
    val pskHex: String
    val maxBytes: Int          // text limit
    val maxFileBytes: Long     // image / file limit for a peer reached over the internet
    val maxFileBytesLocal: Long// ... and for one on the LAN (mDNS, or on-link address)
    val maxFiles: Int          // how many files one clip may hold, for either
    val keepHours: Int         // received files unused for this long are deleted (0 = never)
    val keepMaxBytes: Long     // and LRU-first above this total (0 = unlimited)
    val mdnsTimeoutMs: Int     // how long one browse may take
    val threads: Int           // parallel data connections per file transfer (1,2,4,8,16)
    val filesDir: String       // absolute path on internal storage where received files go
    val relativePath: String   // the same as a MediaStore RELATIVE_PATH ("Download/ClipSync")
    /** Whether this device replaces its key on a schedule at all; [Keys] holds the schedule. */
    val rotate: Boolean
    /**
     * Opt out of relaying files for other devices on the LAN. When true,
     * this node reports `persistent=false` in HELLO regardless of its actual state, making
     * it unlikely to be elected, and directly declines any RELAY_ASK with "refused".
     */
    val relayOptOut: Boolean
    /**
     * The key's life: successor, superseded ring, and the deadlines.
     *
     * Read whether or not [rotate] is on, because the **ring still applies**: a device
     * that rotated and then had rotation turned off must go on accepting the keys it has already
     * superseded, or it would lock out the peers it rotated away from.
     */
    internal val keys: Keys.Schedule

    init {
        direct = Setting.DIRECT.of(p)
        discovery = Setting.DISCOVERY.of(p)
        peers = if (direct) Setting.PEERS.of(p) else emptyList()
        port = Setting.PORT.of(p)
        pskHex = Setting.PSK.of(p)
        // Unreachable through the ordinary path, because from() has already run checkPsk, but this
        // constructor takes a Properties and a future caller could skip that. A null key would not
        // fail here; it would fail later, inside a handshake, as an obscure NPE on a worker thread.
        psk = Hex.decode(pskHex) ?: throw IllegalArgumentException("psk: must be 64 hex characters")
        rotate = Setting.PSK_ROTATE.of(p)
        relayOptOut = Setting.RELAY_OPT_OUT.of(p)
        keys = Keys.Schedule.from(p)
        maxBytes = Setting.MAX_BYTES.of(p)
        maxFileBytes = Setting.MAX_FILE_BYTES.of(p)
        maxFileBytesLocal = Setting.MAX_FILE_BYTES_LOCAL.of(p)
        maxFiles = Setting.MAX_FILES.of(p)
        keepHours = Setting.KEEP_HOURS.of(p)
        keepMaxBytes = Setting.KEEP_MAX_MB.of(p).toLong() * 1024 * 1024
        mdnsTimeoutMs = Setting.MDNS_TIMEOUT_MS.of(p)
        threads = ConfigChecks.snapThreads(Setting.THREADS.of(p))
        filesDir = Setting.FILES_DIR.of(p)
        relativePath = ConfigChecks.relativePathOf(filesDir)
    }

    /**
     * What this device takes and sends at once over a link of either kind. The one for the LAN is the
     * larger, see [ConfigProblem.BelowFileLimit], so a clip over it goes nowhere.
     */
    fun fileLimit(lan: Boolean): Amount = Amount(if (lan) maxFileBytesLocal else maxFileBytes, maxFiles)

    /** The largest frame this device accepts. */
    fun maxFrame(): Int {
        return frameLimit(maxBytes.toLong()).toInt()
    }

    companion object {
        /**
         * The largest frame accepted by a node that takes texts of up to `maxText` bytes: a CHUNK, or a
         * CLIP whose JSON escaping doubled the text.
         *
         * Escaping can make a text of control characters six times as long. A sender therefore holds the
         * finished frame against this number as well, because the receiver ends the link over a larger one.
         * `frame_limit` on Windows computes the same.
         */
        internal fun frameLimit(maxText: Long): Long = Math.max(Wire.CHUNK.toLong(), maxText * 2) + 64 * 1024

        /** @throws ConfigRefused naming the key and the problem with it */
        fun load(ctx: Context): Config {
            return from(ConfigFile.raw(ctx))
        }

        fun from(p: Properties): Config {
            val direct = Setting.DIRECT.of(p)
            // discovery and direct are independent switches, so this is the one state they can jointly
            // reach that leaves no way to find any peer at all, and it is checked for exactly that reason
            if (!direct && !Setting.DISCOVERY.of(p))
                throw ConfigRefused(Setting.DISCOVERY.key, ConfigProblem.NoPath)
            // Kept in the file while direct connections are off, but neither read nor checked then.
            if (direct) check(Setting.PEERS, p) { ConfigChecks.checkAddresses(it) }
            check(Setting.PORT, p) { ConfigChecks.checkPort(it) }
            check(Setting.PSK, p) { ConfigChecks.checkPsk(it) }
            // The successor and the ring are checked here for the same reason `psk` is: all three are
            // parsed on every inbound connection, and an authenticated peer can write to psk_next and
            // psk_old through T_KEYS. TrustList skips a ring entry that fails to parse rather than
            // failing the whole accept, but this is still the point where a bad value can be refused
            // outright and the user actually told about it, instead of it being silently written and
            // only skipped later.
            check(Setting.PSK_NEXT, p) { ConfigChecks.checkPskOrEmpty(it) }
            check(Setting.PSK_OLD, p) { ring -> ConfigChecks.peerList(ring).firstNotNullOfOrNull { ConfigChecks.checkPsk(it) } }
            check(Setting.MDNS_TIMEOUT_MS, p) { ConfigChecks.checkRange(it, 500, 60000, "ms") }
            check(Setting.THREADS, p) { ConfigChecks.checkRange(it, 1, 32, "") }
            check(Setting.MAX_BYTES, p) { ConfigChecks.checkRange(it, 1024, 65536L * 1024, "bytes") }
            check(Setting.MAX_FILE_BYTES, p) { ConfigChecks.checkRange(it, 1024L * 1024, Amount.MOST.bytes, "bytes") }
            check(Setting.MAX_FILE_BYTES_LOCAL, p) {
                ConfigChecks.checkRange(it, 1024L * 1024, Amount.MOST.bytes, "bytes") ?:
                        ConfigChecks.checkLanLimit(Setting.MAX_FILE_BYTES_LOCAL.of(p), Setting.MAX_FILE_BYTES.of(p))
            }
            check(Setting.MAX_FILES, p) { ConfigChecks.checkRange(it, 1, Amount.MOST.files.toLong(), "") }
            check(Setting.FILES_DIR, p) { ConfigChecks.checkPath(it) }
            check(Setting.KEEP_HOURS, p) { ConfigChecks.checkRange(it, 0, 8760, "h") }
            check(Setting.KEEP_MAX_MB, p) { ConfigChecks.checkRange(it, 0, 1024L * 1024, "MB") }
            return Config(p)
        }

        /** Refuse the configuration if `rule` finds something wrong with the stored text of `s`. */
        private fun check(s: Setting<*>, p: Properties, rule: (String) -> ConfigProblem?) {
            val problem = rule(s.text(p))
            if (problem != null) throw ConfigRefused(s.key, problem)
        }
    }
}
