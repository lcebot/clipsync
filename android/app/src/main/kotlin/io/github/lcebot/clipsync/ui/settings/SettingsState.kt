package io.github.lcebot.clipsync.ui.settings

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.lcebot.clipsync.config.ConfigProblem
import kotlin.math.min

/**
 * One editable address list: the rows, and whether the list is switched on.
 *
 * Rows carry a stable id so the UI can key them: a row removed from the middle animates out as
 * itself, and the rows below keep their text fields, focus and cursor. A row on its way out stays in
 * [rows], to be drawn as it closes, but is no entry of the list: everything here that counts, reads
 * or compares entries leaves it out.
 *
 * A list that [keepsOne] always has a row to type the first address into, because it must not be
 * empty while it is switched on. One that may be empty shows no blank row for nothing: its add
 * button is the way in.
 */
@Stable
class AddressListState(initial: List<String>, val keepsOne: Boolean = true) {
    @Stable
    class Row internal constructor(val id: Long, val field: TextFieldState) {
        /** Whether the row is on its way out, until [drop] takes it away. */
        var leaving by mutableStateOf(false)
            internal set
    }

    private var nextId = 0L

    /** Every row drawn, those on their way out included. */
    val rows = mutableStateListOf<Row>()

    private fun entries(): List<Row> = rows.filterNot { it.leaving }

    private var enabledState by mutableStateOf(true)

    /** The rows the list never goes below. */
    private val minRows: Int get() = if (keepsOne) 1 else 0

    /**
     * Whether the list is switched on. Switching it off drops its blank rows, down to [minRows],
     * because a blank row in a disabled list is neither an entry nor something the user can act on.
     */
    var enabled: Boolean
        get() = enabledState
        set(on) {
            enabledState = on
            if (!on) {
                val entries = entries()
                entries.asReversed().filter { it.field.text.isBlank() }
                    .take((entries.size - minRows).coerceAtLeast(0))
                    .forEach { it.leaving = true }
            }
        }

    val removable: Boolean get() = enabled && entries().size > minRows

    init {
        setValues(initial)
    }

    /**
     * Makes the entries [values], changing no more rows than it takes, so the list opens and closes
     * only where it differs. The rows equal at either end stay; those between them take the values
     * between, the surplus rows leave, and the missing ones open in their place. An empty list that
     * [keepsOne] still shows one blank row to type into.
     */
    fun setValues(values: List<String>) {
        val wanted = values.ifEmpty { List(minRows) { "" } }
        val entries = entries()
        val shorter = min(entries.size, wanted.size)
        fun same(entry: Int, value: Int) = entries[entry].field.text.toString() == wanted[value]
        var head = 0
        while (head < shorter && same(head, head)) head++
        var tail = 0
        while (tail < shorter - head && same(entries.lastIndex - tail, wanted.lastIndex - tail)) tail++
        val between = entries.subList(head, entries.size - tail)
        val changed = wanted.subList(head, wanted.size - tail)
        between.zip(changed).forEach { (row, text) -> row.field.setTextAndPlaceCursorAtEnd(text) }
        between.drop(changed.size).forEach { it.leaving = true }
        val at = if (tail > 0) rows.indexOf(entries[entries.size - tail]) else rows.size
        val _ = rows.addAll(at, changed.drop(between.size).map { newRow(it) })
    }

    fun add() {
        rows.add(newRow(""))
    }

    /** Sends [row] on its way out, unless the list has to keep it. */
    fun remove(row: Row) {
        if (removable) row.leaving = true
    }

    /** Takes away a row that has closed. */
    fun drop(row: Row) {
        val _ = rows.remove(row)
    }

    /** The entries as typed, blanks included, in order. */
    fun texts(): List<String> = entries().map { it.field.text.toString() }

    private fun newRow(text: String) = Row(nextId++, TextFieldState(text))
}

/**
 * The settings form's state: every field, switch and slider, and the rules applied to them.
 *
 * Validation is not stored. [validate] reads snapshot state, so a caller wrapping it in
 * `derivedStateOf` gets a result that updates on every keystroke and only then; Apply's enabled
 * state, every field's error and the own-addresses rule all come from that one pass.
 *
 * Empty until the first [load]; the screen is not shown before it.
 */
@Stable
class SettingsState {
    val port = TextFieldState()
    val psk = TextFieldState()
    val textKb = TextFieldState()
    val fileMb = TextFieldState()
    val fileMbLocal = TextFieldState()
    val path = TextFieldState()
    val keepHours = TextFieldState()
    val keepMb = TextFieldState()

    val peers = AddressListState(emptyList())
    val ownAddresses = AddressListState(emptyList(), keepsOne = false)

    var discovery by mutableStateOf(true)

    private var directOn by mutableStateOf(false)

    /**
     * Both address lists follow this switch: their rows are only editable and checked while it is
     * on. This device's own addresses only ever answer whether a listed address is this device, so
     * without listed addresses they have nothing to do.
     */
    var direct: Boolean
        get() = directOn
        set(on) {
            directOn = on
            peers.enabled = on
            ownAddresses.enabled = on
        }

    var pskRotate by mutableStateOf(true)
    var relayOptOut by mutableStateOf(false)
    var threadsIndex by mutableStateOf(0)
    var browseIndex by mutableStateOf(0)

    /**
     * A save the file refused although the form passed. Shown on its field until the next edit or
     * the next successful Apply.
     */
    var saveProblem by mutableStateOf<SaveProblem?>(null)

    /** What the file holds, as far as this form knows: the last values loaded or saved. */
    private var saved by mutableStateOf<SettingsValues?>(null)

    /**
     * Whether the form differs from the file, which is when Apply is offered. Blank address rows are
     * left out of the comparison, since they are never stored and adding one changes nothing yet.
     */
    val dirty: Boolean
        get() = saved?.let { comparable(values()) != comparable(it) } ?: false

    fun markSaved(v: SettingsValues) {
        saved = v
    }

    /** The key the form was loaded with or last saved: what Apply compares the key field against. */
    val loadedPsk: String get() = saved?.psk.orEmpty()

    /**
     * Follows a key the service rotated in the file, so the field never shows a retired key. Only
     * while the field still holds the key it was loaded with: a key the user has typed or generated
     * is theirs until they apply or revert it.
     */
    fun followStoredKey(stored: String) {
        val s = saved ?: return
        if (psk.text.toString() != s.psk || stored == s.psk) return
        psk.setTextAndPlaceCursorAtEnd(stored)
        saved = s.copy(psk = stored)
    }

    /** Fills every field from the file's values, dropping whatever was edited. */
    fun load(v: SettingsValues) {
        discovery = v.discovery
        directOn = v.direct
        peers.setValues(v.peers)
        peers.enabled = v.direct
        ownAddresses.setValues(v.ownAddresses)
        ownAddresses.enabled = v.direct
        port.setTextAndPlaceCursorAtEnd(v.port)
        psk.setTextAndPlaceCursorAtEnd(v.psk)
        pskRotate = v.pskRotate
        relayOptOut = v.relayOptOut
        textKb.setTextAndPlaceCursorAtEnd(v.textKb)
        fileMb.setTextAndPlaceCursorAtEnd(v.fileMb)
        fileMbLocal.setTextAndPlaceCursorAtEnd(v.fileMbLocal)
        path.setTextAndPlaceCursorAtEnd(v.path)
        keepHours.setTextAndPlaceCursorAtEnd(v.keepHours)
        keepMb.setTextAndPlaceCursorAtEnd(v.keepMb)
        threadsIndex = v.threadsIndex
        browseIndex = v.browseIndex
        saved = v
    }

    /**
     * Takes in what pairing wrote to the file, read back as [v], and leaves every edit that has not
     * been applied. The key always goes into the field, because pairing is the later choice of one;
     * the port and discovery go in where pairing changed them.
     */
    fun adoptPaired(v: SettingsValues) {
        val before = saved
        psk.setTextAndPlaceCursorAtEnd(v.psk)
        if (v.port != before?.port) port.setTextAndPlaceCursorAtEnd(v.port)
        if (v.discovery != before?.discovery) discovery = v.discovery
        saved = v
    }

    fun values(): SettingsValues = SettingsValues(
        discovery = discovery,
        direct = direct,
        peers = peers.texts(),
        ownAddresses = ownAddresses.texts(),
        port = port.text.toString(),
        psk = psk.text.toString(),
        pskRotate = pskRotate,
        relayOptOut = relayOptOut,
        textKb = textKb.text.toString(),
        fileMb = fileMb.text.toString(),
        fileMbLocal = fileMbLocal.text.toString(),
        path = path.text.toString(),
        keepHours = keepHours.text.toString(),
        keepMb = keepMb.text.toString(),
        threadsIndex = threadsIndex,
        browseIndex = browseIndex,
    )

    fun validate(): Validation = SettingsRules.validate(values())

    private fun comparable(v: SettingsValues): SettingsValues =
        v.copy(peers = AddressRules.values(v.peers), ownAddresses = AddressRules.values(v.ownAddresses))

    /**
     * Pairing is mDNS at both ends, so it turns discovery on in the form rather than refusing: the
     * only reading of "Pair" with discovery off is that the user wants both. The file is not
     * written; Apply writes, everywhere on this page.
     *
     * @return true when the switch had to change, so the caller can say so out loud
     */
    fun ensureDiscovery(): Boolean {
        if (discovery) return false
        discovery = true
        return true
    }
}

/** A save refused by Config.from, mapped back to the field that caused it. */
data class SaveProblem(val key: String, val problem: ConfigProblem)
