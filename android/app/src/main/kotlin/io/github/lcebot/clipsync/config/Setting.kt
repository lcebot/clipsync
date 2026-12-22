package io.github.lcebot.clipsync.config

import io.github.lcebot.clipsync.base.Amount

import java.util.Properties

/**
 * What a number in the file may be, both ends included, in [unit]. The settings page counts in [shown]
 * instead, each of which is [factor] of the file's.
 */
internal class SettingRange(
    val min: Long,
    val max: Long,
    val unit: String = "",
    val factor: Long = 1,
    val shown: String = unit,
)

/**
 * One value of the configuration file: its name there, what it is when the file does not say, how its
 * text reads, and what a number may be. The one place each of these is written, for the service, the
 * settings page and the share sheet alike.
 *
 * Reading never fails. Whether a value makes sense is what [Config.from] checks, on the text, before
 * anything runs on it; until then the settings page has to show a file that holds nonsense, and shows
 * the default for it.
 */
internal class Setting<T : Any> private constructor(
    val key: String,
    val default: String,
    private val read: (String) -> T?,
    val range: SettingRange? = null,
) {
    /** The text as stored. */
    fun text(p: Properties): String = p.getProperty(key, default)

    /** The value, or the default's where the text is none. */
    fun of(p: Properties): T = read(text(p).trim()) ?: checkNotNull(read(default)) { key }

    companion object {
        private val INT: (String) -> Int? = { it.toIntOrNull() }
        private val LONG: (String) -> Long? = { it.toLongOrNull() }
        private val FLAG: (String) -> Boolean? = { it.lowercase() in setOf("true", "1", "yes", "on") }
        private val TEXT: (String) -> String? = { it }
        private val HEX: (String) -> String? = { it.lowercase() }
        // Superseded keys are a comma list like the addresses, because Properties holds strings and this
        // is the shape the file already uses for one.
        private val LIST: (String) -> List<String>? = { ConfigChecks.peerList(it) }

        private const val KIB = 1024L
        private const val MIB = 1024L * KIB
        private val FILE_SIZE = SettingRange(MIB, Amount.MOST.bytes, "bytes", MIB, "MB")

        val PEERS = Setting("peers", "", LIST)
        val DIRECT = Setting("direct", "false", FLAG)                   // nothing to dial until the user adds an address
        val DISCOVERY = Setting("discovery", "true", FLAG)              // works with no configuration at all
        val PORT = Setting("port", "47521", INT)
        val PSK = Setting("psk", "", HEX)
        /**
         * On by default, so a key that leaks stops working within days without anyone having to
         * remember to change it.
         */
        val PSK_ROTATE = Setting("psk_rotate", "true", FLAG)
        val RELAY_OPT_OUT = Setting("relay_opt_out", "false", FLAG)
        /** When the current key became active; 0 is "unknown", which [Keys.Schedule.from] reads with care. */
        val PSK_SINCE = Setting("psk_since", "0", LONG)
        val PSK_NEXT = Setting("psk_next", "", HEX)
        val PSK_RETIRE = Setting("psk_retire", "0", LONG)
        val PSK_AGREED = Setting("psk_agreed", "0", LONG)
        /** Superseded keys, newest first, still accepted. */
        val PSK_OLD = Setting("psk_old", "", LIST)
        val MDNS_TIMEOUT_MS = Setting("mdns_timeout_ms", "4000", INT, SettingRange(500, 60_000, "ms"))
        val THREADS = Setting("threads", "8", INT, SettingRange(1, 32))
        val MAX_BYTES = Setting("max_bytes", "1048576", INT, SettingRange(KIB, 64 * MIB, "bytes", KIB, "KB"))
        val MAX_FILE_BYTES = Setting("max_file_bytes", "10485760", LONG, FILE_SIZE)
        val MAX_FILE_BYTES_LOCAL = Setting("max_file_bytes_local", "104857600", LONG, FILE_SIZE)
        val MAX_FILES = Setting("max_files", "10", INT, SettingRange(1, Amount.MOST.files.toLong()))
        val FILES_DIR = Setting("files_dir", "/storage/emulated/0/Download/ClipSync", TEXT)
        /** 0 is no limit, here and in the next. */
        val KEEP_HOURS = Setting("keep_hours", "2", INT, SettingRange(0, 8760, "h"))
        val KEEP_MAX_MB = Setting("keep_max_mb", "256", INT, SettingRange(0, 1024L * 1024, "MB"))

        val ALL: List<Setting<*>> = listOf(
            PEERS, DIRECT, DISCOVERY, PORT, PSK, PSK_ROTATE, RELAY_OPT_OUT, PSK_SINCE, PSK_NEXT,
            PSK_RETIRE, PSK_AGREED, PSK_OLD, MDNS_TIMEOUT_MS, THREADS, MAX_BYTES, MAX_FILE_BYTES,
            MAX_FILE_BYTES_LOCAL, MAX_FILES, FILES_DIR, KEEP_HOURS, KEEP_MAX_MB,
        )
    }
}
