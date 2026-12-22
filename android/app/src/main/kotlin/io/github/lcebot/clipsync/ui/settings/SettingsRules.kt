package io.github.lcebot.clipsync.ui.settings

import androidx.compose.runtime.Immutable
import io.github.lcebot.clipsync.config.ConfigChecks
import io.github.lcebot.clipsync.config.ConfigFile
import io.github.lcebot.clipsync.config.ConfigProblem
import io.github.lcebot.clipsync.config.Keys
import io.github.lcebot.clipsync.config.Setting
import io.github.lcebot.clipsync.config.SettingRange
import java.util.Properties

/**
 * Everything the form holds, as plain values: what [SettingsRules] reads and writes. The address
 * list is the rows as shown, blanks included, because validation speaks about rows.
 */
@Immutable
data class SettingsValues(
    val discovery: Boolean,
    val direct: Boolean,
    val peers: List<String>,
    val port: String,
    val psk: String,
    val pskRotate: Boolean,
    val relayOptOut: Boolean,
    val textKb: String,
    val fileMb: String,
    val fileMbLocal: String,
    val files: String,
    val path: String,
    val keepHours: String,
    val keepMb: String,
    val threadsIndex: Int,
    val browseIndex: Int,
) {
    /**
     * Never prints the key. A data class's generated toString would, and one log line or crash
     * report with it is a leaked pairing.
     */
    override fun toString(): String = "SettingsValues(discovery=$discovery, direct=$direct, " +
        "peers=${peers.size}, port=$port, psk=<${psk.length} chars>)"
}

/** Why one row of an address list is refused. Resolved to text by the UI. */
sealed interface RowProblem {
    /** Blank, and the list needs an entry. [lastRow]: this is the only row, so removing it is no answer. */
    data class Required(val lastRow: Boolean) : RowProblem
    data class Invalid(val problem: ConfigProblem) : RowProblem
    data object Duplicate : RowProblem
}

/** The outcome of one validation pass over the whole form. */
@Immutable
data class Validation(
    val port: ConfigProblem? = null,
    val psk: ConfigProblem? = null,
    val textKb: ConfigProblem? = null,
    val fileMb: ConfigProblem? = null,
    val fileMbLocal: ConfigProblem? = null,
    val files: ConfigProblem? = null,
    val path: ConfigProblem? = null,
    val keepHours: ConfigProblem? = null,
    val keepMb: ConfigProblem? = null,
    val peers: List<RowProblem?> = emptyList(),
    /**
     * Both path switches off. Config.from refuses that config, so Apply must refuse it first, and it
     * has no field of its own: with both switches off, both group cards are hidden.
     */
    val noPath: Boolean = false,
) {
    val ok: Boolean
        get() = !noPath && port == null && psk == null && textKb == null && fileMb == null &&
            fileMbLocal == null && files == null && path == null && keepHours == null && keepMb == null &&
            peers.all { it == null }
}

/**
 * What the settings fields mean in the config file, and whether they are valid.
 *
 * The file format on one side, plain values on the other. Nothing here saves: the caller decides
 * what to do with [toProperties], which is also why a save that fails comes back to the caller.
 */
object SettingsRules {
    fun load(p: Properties): SettingsValues {
        val threads = ConfigChecks.snapThreads(Setting.THREADS.of(p))
        val browse = ConfigChecks.snapBrowse(Setting.MDNS_TIMEOUT_MS.of(p))
        return SettingsValues(
            discovery = Setting.DISCOVERY.of(p),
            direct = Setting.DIRECT.of(p),
            peers = Setting.PEERS.of(p),
            port = Setting.PORT.text(p),
            psk = Setting.PSK.text(p),
            pskRotate = Setting.PSK_ROTATE.of(p),
            relayOptOut = Setting.RELAY_OPT_OUT.of(p),
            textKb = shown(Setting.MAX_BYTES, Setting.MAX_BYTES.of(p).toLong()),
            fileMb = shown(Setting.MAX_FILE_BYTES, Setting.MAX_FILE_BYTES.of(p)),
            fileMbLocal = shown(Setting.MAX_FILE_BYTES_LOCAL, Setting.MAX_FILE_BYTES_LOCAL.of(p)),
            files = Setting.MAX_FILES.text(p),
            path = Setting.FILES_DIR.text(p),
            keepHours = unlimitedAsBlank(Setting.KEEP_HOURS.of(p)),
            keepMb = unlimitedAsBlank(Setting.KEEP_MAX_MB.of(p)),
            threadsIndex = indexOf(ConfigChecks.THREAD_STEPS, threads),
            browseIndex = indexOf(ConfigChecks.BROWSE_STEPS_MS, browse),
        )
    }

    /**
     * The values as config properties, for [ConfigFile.save] to merge over the file.
     *
     * The key and its rotation state are written only when the key differs from [loadedPsk], the key
     * the form was loaded with or last saved. Otherwise they are left out, and the merge keeps the
     * file's: the service rotates the key on its own, and a form loaded before a rotation would
     * write the retired key back and empty the ring of keys its peers still use. A key typed or
     * generated here is a new key, written through [Keys.freshKey] with a rotation state of its own.
     */
    fun toProperties(v: SettingsValues, loadedPsk: String): Properties {
        val p = Properties()
        p.setProperty(Setting.DISCOVERY.key, v.discovery.toString())
        p.setProperty(Setting.DIRECT.key, v.direct.toString())
        p.setProperty(Setting.PEERS.key, ConfigChecks.storePeers(AddressRules.values(v.peers)))
        p.setProperty(Setting.PORT.key, v.port)
        p.setProperty(Setting.PSK_ROTATE.key, v.pskRotate.toString())
        p.setProperty(Setting.RELAY_OPT_OUT.key, v.relayOptOut.toString())
        if (keyEdited(v.psk, loadedPsk)) Keys.freshKey(p, v.psk)
        p.setProperty(Setting.MDNS_TIMEOUT_MS.key, snap(ConfigChecks.BROWSE_STEPS_MS, v.browseIndex).toString())
        p.setProperty(Setting.THREADS.key, snap(ConfigChecks.THREAD_STEPS, v.threadsIndex).toString())
        p.setProperty(Setting.MAX_BYTES.key, stored(Setting.MAX_BYTES, v.textKb))
        p.setProperty(Setting.MAX_FILE_BYTES.key, stored(Setting.MAX_FILE_BYTES, v.fileMb))
        p.setProperty(Setting.MAX_FILE_BYTES_LOCAL.key, stored(Setting.MAX_FILE_BYTES_LOCAL, v.fileMbLocal))
        p.setProperty(Setting.MAX_FILES.key, v.files)
        p.setProperty(Setting.FILES_DIR.key, v.path)
        p.setProperty(Setting.KEEP_HOURS.key, blankAsUnlimited(v.keepHours))
        p.setProperty(Setting.KEEP_MAX_MB.key, blankAsUnlimited(v.keepMb))
        return p
    }

    /** Whether [field] names another key than [loaded], as the file compares keys: trimmed, in any case. */
    private fun keyEdited(field: String, loaded: String): Boolean = !field.trim().equals(loaded.trim(), ignoreCase = true)

    fun validate(v: SettingsValues): Validation {
        return Validation(
            port = ConfigChecks.checkPort(v.port),
            psk = ConfigChecks.checkPsk(v.psk),
            textKb = check(Setting.MAX_BYTES, v.textKb),
            fileMb = check(Setting.MAX_FILE_BYTES, v.fileMb),
            fileMbLocal = check(Setting.MAX_FILE_BYTES_LOCAL, v.fileMbLocal) ?: lanBelowInternet(v),
            files = check(Setting.MAX_FILES, v.files),
            path = ConfigChecks.checkPath(v.path),
            keepHours = checkOptionalLimit(Setting.KEEP_HOURS, v.keepHours),
            keepMb = checkOptionalLimit(Setting.KEEP_MAX_MB, v.keepMb),
            peers = AddressRules.validate(v.peers, enabled = v.direct),
            noPath = !v.discovery && !v.direct,
        )
    }

    /** The LAN limit under the internet one, once both are numbers in range. */
    private fun lanBelowInternet(v: SettingsValues): ConfigProblem? {
        if (check(Setting.MAX_FILE_BYTES, v.fileMb) != null) return null
        return ConfigChecks.checkLanLimit(
            stored(Setting.MAX_FILE_BYTES_LOCAL, v.fileMbLocal).toLong(), stored(Setting.MAX_FILE_BYTES, v.fileMb).toLong(),
        )
    }

    /**
     * The step a slider position lands on.
     *
     * The sliders carry an index, not the value: the steps are not evenly spaced, so the control
     * runs from 0 to the table's last index and the table says what each position means. Clamping
     * here means the table's size is never restated as a literal elsewhere.
     */
    fun snap(steps: IntArray, index: Int): Int = steps[index.coerceIn(0, steps.lastIndex)]

    /** The slider position for a value, or the first one if no step matches. */
    fun indexOf(steps: IntArray, value: Int): Int = steps.indexOf(value).coerceAtLeast(0)

    private fun rangeOf(s: Setting<*>): SettingRange = checkNotNull(s.range) { s.key }

    /** What the page shows for a stored number. */
    private fun shown(s: Setting<*>, value: Long): String = (value / rangeOf(s).factor).toString()

    /** What the file stores for a number on the page; what is no number is passed through for the check to name. */
    private fun stored(s: Setting<*>, text: String): String =
        text.trim().toLongOrNull()?.let { (it * rangeOf(s).factor).toString() } ?: text

    /** A number on the page against the range of `s`. It is at least 1, because a 0 has no field to be typed in. */
    private fun check(s: Setting<*>, text: String): ConfigProblem? {
        val r = rangeOf(s)
        return ConfigChecks.checkRange(text, maxOf(1, r.min / r.factor), r.max / r.factor, r.shown)
    }

    /**
     * The retention limits have no limit at 0 in the file, which the form shows as an empty field: a
     * 0 typed into "maximum size" reads as keeping nothing just as well as keeping everything, and an
     * empty field has only the one reading. The file keeps its 0, which every other reader of it
     * understands.
     */
    private fun unlimitedAsBlank(v: Int): String = if (v == 0) "" else v.toString()

    private fun blankAsUnlimited(s: String): String = if (s.isBlank()) "0" else s

    /** Empty for no limit, or a limit of at least 1, so no limit has one way to be written. */
    private fun checkOptionalLimit(s: Setting<*>, text: String): ConfigProblem? = if (text.isBlank()) null else check(s, text)
}

/** The rules the address list follows, the same ones [ConfigChecks.checkAddresses] holds the file to. */
object AddressRules {
    /** Trimmed, non-blank entries: what gets stored. */
    fun values(rows: List<String>): List<String> = rows.map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * One problem per row, in row order. A disabled list reports none: its rows are kept for when
     * it is enabled again, and errors on something the user switched off are noise.
     */
    fun validate(
        rows: List<String>,
        enabled: Boolean,
    ): List<RowProblem?> {
        if (!enabled) return rows.map { null }
        val seen = HashSet<String>()
        return rows.map { row ->
            val raw = row.trim()
            if (raw.isEmpty()) {
                RowProblem.Required(lastRow = rows.size == 1)
            } else {
                val invalid = ConfigChecks.checkPeer(raw)
                val normal = ConfigChecks.normalisePeer(raw)
                when {
                    invalid != null -> RowProblem.Invalid(invalid)
                    normal in seen -> RowProblem.Duplicate
                    else -> {
                        seen.add(normal)
                        null
                    }
                }
            }
        }
    }
}
