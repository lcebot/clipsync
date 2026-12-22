package io.github.lcebot.clipsync.config

import java.util.Locale
import java.util.Properties

/**
 * One value of the configuration file: its name there, what it is when the file does not say, and how
 * its text reads. The one place each of the three is written, for the service, the settings page and
 * the share sheet alike.
 *
 * Reading never fails. Whether a value makes sense is what [Config.from] checks, on the text, before
 * anything runs on it; until then the settings page has to show a file that holds nonsense, and shows
 * the default for it.
 */
internal class Setting<T : Any> private constructor(
    val key: String,
    val default: String,
    private val read: (String) -> T?,
) {
    /** The text as stored. */
    fun text(p: Properties): String = p.getProperty(key, default)

    /** The value, or the default's where the text is none. */
    fun of(p: Properties): T = read(trimmed(text(p))) ?: checkNotNull(read(default)) { key }

    companion object {
        private val INT: (String) -> Int? = { it.toIntOrNull() }
        private val LONG: (String) -> Long? = { it.toLongOrNull() }
        private val FLAG: (String) -> Boolean? = { it.lowercase(Locale.ROOT) in setOf("true", "1", "yes", "on") }
        private val TEXT: (String) -> String? = { it }
        private val HEX: (String) -> String? = { it.lowercase(Locale.ROOT) }
        // Superseded keys are a comma list like the addresses, because Properties holds strings and this
        // is the shape the file already uses for one.
        private val LIST: (String) -> List<String>? = { Config.peerList(it) }

        /** As `String.trim()` in Java: every character up to and including U+0020, from both ends. */
        private fun trimmed(s: String): String = s.trim { it <= ' ' }

        val PEERS = Setting("peers", "", LIST)
        val OWN_ADDRESSES = Setting("own_addresses", "", LIST)          // most devices have no name of their own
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
        /** When the current key became active; 0 is "unknown", which [Config.schedule] reads with care. */
        val PSK_SINCE = Setting("psk_since", "0", LONG)
        val PSK_NEXT = Setting("psk_next", "", HEX)
        val PSK_RETIRE = Setting("psk_retire", "0", LONG)
        val PSK_AGREED = Setting("psk_agreed", "0", LONG)
        /** Superseded keys, newest first, still accepted. */
        val PSK_OLD = Setting("psk_old", "", LIST)
        val MDNS_TIMEOUT_MS = Setting("mdns_timeout_ms", "4000", INT)
        val THREADS = Setting("threads", "8", INT)
        val MAX_BYTES = Setting("max_bytes", "1048576", INT)
        val MAX_FILE_BYTES = Setting("max_file_bytes", "10485760", LONG)
        val MAX_FILE_BYTES_LOCAL = Setting("max_file_bytes_local", "104857600", LONG)
        val FILES_DIR = Setting("files_dir", "/storage/emulated/0/Download/ClipSync", TEXT)
        val KEEP_HOURS = Setting("keep_hours", "2", INT)
        val KEEP_MAX_MB = Setting("keep_max_mb", "256", INT)

        val ALL: List<Setting<*>> = listOf(
            PEERS, OWN_ADDRESSES, DIRECT, DISCOVERY, PORT, PSK, PSK_ROTATE, RELAY_OPT_OUT, PSK_SINCE, PSK_NEXT,
            PSK_RETIRE, PSK_AGREED, PSK_OLD, MDNS_TIMEOUT_MS, THREADS, MAX_BYTES, MAX_FILE_BYTES,
            MAX_FILE_BYTES_LOCAL, FILES_DIR, KEEP_HOURS, KEEP_MAX_MB,
        )
    }
}
