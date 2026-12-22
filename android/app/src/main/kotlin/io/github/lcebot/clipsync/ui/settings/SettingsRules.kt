package io.github.lcebot.clipsync.ui.settings

import androidx.compose.runtime.Immutable
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.config.ConfigProblem
import io.github.lcebot.clipsync.config.Setting
import java.util.Properties

/**
 * Everything the form holds, as plain values: what [SettingsRules] reads and writes. The two address
 * lists are the rows as shown, blanks included, because validation speaks about rows.
 */
@Immutable
data class SettingsValues(
    val discovery: Boolean,
    val direct: Boolean,
    val peers: List<String>,
    val ownAddresses: List<String>,
    val port: String,
    val psk: String,
    val pskRotate: Boolean,
    val relayOptOut: Boolean,
    val textKb: String,
    val fileMb: String,
    val fileMbLocal: String,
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
        "peers=${peers.size}, own=${ownAddresses.size}, port=$port, psk=<${psk.length} chars>)"
}

/** Why one row of an address list is refused. Resolved to text by the UI. */
sealed interface RowProblem {
    /** Blank, and the list needs an entry. [lastRow]: this is the only row, so removing it is no answer. */
    data class Required(val lastRow: Boolean) : RowProblem
    data class Invalid(val problem: ConfigProblem) : RowProblem
    data object Duplicate : RowProblem
    data object IsSelf : RowProblem
}

/** The outcome of one validation pass over the whole form. */
@Immutable
data class Validation(
    val port: ConfigProblem? = null,
    val psk: ConfigProblem? = null,
    val textKb: ConfigProblem? = null,
    val fileMb: ConfigProblem? = null,
    val fileMbLocal: ConfigProblem? = null,
    val path: ConfigProblem? = null,
    val keepHours: ConfigProblem? = null,
    val keepMb: ConfigProblem? = null,
    val peers: List<RowProblem?> = emptyList(),
    val ownAddresses: List<RowProblem?> = emptyList(),
    /**
     * Both path switches off. Config.from refuses that config, so Apply must refuse it first, and it
     * has no field of its own: with both switches off, both group cards are hidden.
     */
    val noPath: Boolean = false,
) {
    val ok: Boolean
        get() = !noPath && port == null && psk == null && textKb == null && fileMb == null &&
            fileMbLocal == null && path == null && keepHours == null && keepMb == null &&
            peers.all { it == null } && ownAddresses.all { it == null }
}

/**
 * What the settings fields mean in the config file, and whether they are valid.
 *
 * The file format on one side, plain values on the other. Nothing here saves: the caller decides
 * what to do with [toProperties], which is also why a save that fails comes back to the caller.
 */
object SettingsRules {
    fun load(p: Properties): SettingsValues {
        val threads = Config.snapThreads(Setting.THREADS.of(p))
        val browse = Config.snapBrowse(Setting.MDNS_TIMEOUT_MS.of(p))
        return SettingsValues(
            discovery = Setting.DISCOVERY.of(p),
            direct = Setting.DIRECT.of(p),
            peers = Setting.PEERS.of(p),
            ownAddresses = Setting.OWN_ADDRESSES.of(p),
            port = Setting.PORT.text(p),
            psk = Setting.PSK.text(p),
            pskRotate = Setting.PSK_ROTATE.of(p),
            relayOptOut = Setting.RELAY_OPT_OUT.of(p),
            textKb = (Setting.MAX_BYTES.of(p) / 1024).toString(),
            fileMb = (Setting.MAX_FILE_BYTES.of(p) / MIB).toString(),
            fileMbLocal = (Setting.MAX_FILE_BYTES_LOCAL.of(p) / MIB).toString(),
            path = Setting.FILES_DIR.text(p),
            keepHours = unlimitedAsBlank(Setting.KEEP_HOURS.of(p)),
            keepMb = unlimitedAsBlank(Setting.KEEP_MAX_MB.of(p)),
            threadsIndex = indexOf(Config.THREAD_STEPS, threads),
            browseIndex = indexOf(Config.BROWSE_STEPS_MS, browse),
        )
    }

    /**
     * The values as config properties, for [Config.save] to merge over the file.
     *
     * The key and its rotation state are written only when the key differs from [loadedPsk], the key
     * the form was loaded with or last saved. Otherwise they are left out, and the merge keeps the
     * file's: the service rotates the key on its own, and a form loaded before a rotation would
     * write the retired key back and empty the ring of keys its peers still use. A key typed or
     * generated here is a new key, written through [Config.freshKey] with a rotation state of its own.
     */
    fun toProperties(v: SettingsValues, loadedPsk: String): Properties {
        val p = Properties()
        p.setProperty(Setting.DISCOVERY.key, v.discovery.toString())
        p.setProperty(Setting.DIRECT.key, v.direct.toString())
        p.setProperty(Setting.PEERS.key, Config.storePeers(AddressRules.values(v.peers)))
        p.setProperty(Setting.OWN_ADDRESSES.key, Config.storePeers(AddressRules.values(v.ownAddresses)))
        p.setProperty(Setting.PORT.key, v.port)
        p.setProperty(Setting.PSK_ROTATE.key, v.pskRotate.toString())
        p.setProperty(Setting.RELAY_OPT_OUT.key, v.relayOptOut.toString())
        if (keyEdited(v.psk, loadedPsk)) Config.freshKey(p, v.psk)
        p.setProperty(Setting.MDNS_TIMEOUT_MS.key, snap(Config.BROWSE_STEPS_MS, v.browseIndex).toString())
        p.setProperty(Setting.THREADS.key, snap(Config.THREAD_STEPS, v.threadsIndex).toString())
        p.setProperty(Setting.MAX_BYTES.key, scaled(v.textKb, 1024))
        p.setProperty(Setting.MAX_FILE_BYTES.key, scaled(v.fileMb, MIB))
        p.setProperty(Setting.MAX_FILE_BYTES_LOCAL.key, scaled(v.fileMbLocal, MIB))
        p.setProperty(Setting.FILES_DIR.key, v.path)
        p.setProperty(Setting.KEEP_HOURS.key, blankAsUnlimited(v.keepHours))
        p.setProperty(Setting.KEEP_MAX_MB.key, blankAsUnlimited(v.keepMb))
        return p
    }

    /** Whether [field] names another key than [loaded], as the file compares keys: trimmed, in any case. */
    private fun keyEdited(field: String, loaded: String): Boolean = !field.trim().equals(loaded.trim(), ignoreCase = true)

    fun validate(v: SettingsValues): Validation {
        // The own list first: the peer list is checked against it. Both follow the direct switch.
        val own = AddressRules.validate(v.ownAddresses, allowEmpty = true, enabled = v.direct, forbidden = emptySet())
        val peers = AddressRules.validate(
            v.peers, allowEmpty = false, enabled = v.direct, forbidden = AddressRules.normalised(v.ownAddresses),
        )
        return Validation(
            port = Config.checkPort(v.port),
            psk = Config.checkPsk(v.psk),
            textKb = Config.checkRange(v.textKb, 1, 65_536, "KB"),
            fileMb = Config.checkRange(v.fileMb, 1, 4096, "MB"),
            fileMbLocal = Config.checkRange(v.fileMbLocal, 1, 4096, "MB") ?: lanBelowInternet(v),
            path = Config.checkPath(v.path),
            keepHours = checkOptionalLimit(v.keepHours, 8760, "h"),
            keepMb = checkOptionalLimit(v.keepMb, 1024L * 1024L, "MB"),
            peers = peers,
            ownAddresses = own,
            noPath = !v.discovery && !v.direct,
        )
    }

    /** The LAN limit under the internet one, once both are numbers in range. */
    private fun lanBelowInternet(v: SettingsValues): ConfigProblem? {
        if (Config.checkRange(v.fileMb, 1, 4096, "MB") != null) return null
        val internet = v.fileMb.trim { it <= ' ' }.toLong()
        val lan = v.fileMbLocal.trim { it <= ' ' }.toLong()
        return if (lan < internet) ConfigProblem.BelowFileLimit(internet) else null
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

    private const val MIB = 1024L * 1024L

    /** A count of units in bytes; anything that is not a number is passed through for the check to name. */
    private fun scaled(s: String, unit: Long): String =
        s.trim().toLongOrNull()?.let { (it * unit).toString() } ?: s

    /**
     * The retention limits have no limit at 0 in the file, which the form shows as an empty field: a
     * 0 typed into "maximum size" reads as keeping nothing just as well as keeping everything, and an
     * empty field has only the one reading. The file keeps its 0, which every other reader of it
     * understands.
     */
    private fun unlimitedAsBlank(v: Int): String = if (v == 0) "" else v.toString()

    private fun blankAsUnlimited(s: String): String = if (s.isBlank()) "0" else s

    /** Empty for no limit, or a limit of at least 1, so no limit has one way to be written. */
    private fun checkOptionalLimit(s: String, max: Long, unit: String): ConfigProblem? =
        if (s.isBlank()) null else Config.checkRange(s, 1, max, unit)
}

/**
 * The rules one address list follows. Used for both lists, which is the point: peers and own
 * addresses accept exactly the same things and must not drift apart. They differ in two parameters:
 * the peer list needs an entry while Direct connections is on, and a peer is refused when it names
 * this device.
 */
object AddressRules {
    /** Trimmed, non-blank entries: what gets stored. */
    fun values(rows: List<String>): List<String> = rows.map { it.trim() }.filter { it.isNotEmpty() }

    fun normalised(rows: List<String>): Set<String> = values(rows).mapTo(LinkedHashSet()) { Config.normalisePeer(it) }

    /**
     * One problem per row, in row order. A disabled list reports none: its rows are kept for when
     * it is enabled again, and errors on something the user switched off are noise.
     */
    fun validate(
        rows: List<String>,
        allowEmpty: Boolean,
        enabled: Boolean,
        forbidden: Set<String>,
    ): List<RowProblem?> {
        if (!enabled) return rows.map { null }
        val seen = HashSet<String>()
        return rows.map { row ->
            val raw = row.trim()
            if (raw.isEmpty()) {
                if (allowEmpty) null else RowProblem.Required(lastRow = rows.size == 1)
            } else {
                val invalid = Config.checkPeer(raw)
                val normal = Config.normalisePeer(raw)
                when {
                    invalid != null -> RowProblem.Invalid(invalid)
                    normal in seen -> RowProblem.Duplicate
                    normal in forbidden -> RowProblem.IsSelf
                    else -> {
                        seen.add(normal)
                        null
                    }
                }
            }
        }
    }
}
