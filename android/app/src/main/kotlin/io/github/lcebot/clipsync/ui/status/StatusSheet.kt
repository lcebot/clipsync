@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.status

import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LookaheadScope
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.security.Node
import io.github.lcebot.clipsync.service.Status
import io.github.lcebot.clipsync.ui.common.BringIntoSight
import io.github.lcebot.clipsync.ui.common.CrossfadeLabel
import io.github.lcebot.clipsync.ui.common.LIST_TEXT_INSET
import io.github.lcebot.clipsync.ui.common.ModalSheet
import io.github.lcebot.clipsync.ui.common.PAGE_BOTTOM
import io.github.lcebot.clipsync.ui.common.PAGE_SIDE
import io.github.lcebot.clipsync.ui.common.ROW_PADDING
import io.github.lcebot.clipsync.ui.common.SECTION_GAP
import io.github.lcebot.clipsync.ui.common.SECTION_TOP
import io.github.lcebot.clipsync.ui.common.SHEET_RUN_ON
import io.github.lcebot.clipsync.ui.common.SectionHeader
import io.github.lcebot.clipsync.ui.common.SectionNote
import io.github.lcebot.clipsync.ui.common.animateSize
import io.github.lcebot.clipsync.ui.common.rememberHaptics
import io.github.lcebot.clipsync.ui.common.rememberSheetCloser
import io.github.lcebot.clipsync.ui.common.runOn
import io.github.lcebot.clipsync.ui.common.segmentColors
import io.github.lcebot.clipsync.ui.common.segmentShape

/**
 * The devices behind the status chip, shown when it is tapped. A sheet rather than a page or a
 * dialog: it is supplementary content to glance at and dismiss, mostly while finding out why a
 * device has not connected. It renders the same [StatusUi] the chip does, so "Connected (2)" can
 * never sit above a sheet that lists one device. It opens in full, so a short list is never cut off
 * by a sheet resting half open.
 */
@Composable
fun StatusSheet(status: StatusUi, onDismiss: () -> Unit, onCopy: (String) -> Unit) {
    val closer = rememberSheetCloser(onDismiss)
    val rows = rowsFor(status, LocalContext.current)
    ModalSheet(closer) {
        // The sheet takes the list's height, so the list springs to each new height and the sheet
        // grows and shrinks with it. Clipped where the list runs on to, below the sheet's edge, so a
        // row arriving is uncovered as the list grows; a row leaving fades out first, while the list
        // still keeps its room, and the list closes up after it.
        BringIntoSight {
            LazyColumn(
                contentPadding = PaddingValues(start = PAGE_SIDE, end = PAGE_SIDE, bottom = PAGE_BOTTOM + SHEET_RUN_ON),
                modifier = Modifier
                    .runOn()
                    .clipToBounds()
                    .animateSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
            ) {
                item(key = "intro") {
                    // The hint sits under the title, not at the foot: a sheet arrives from the bottom
                    // edge, so its last line is the one a partly drawn sheet cuts off.
                    Column(Modifier.padding(horizontal = LIST_TEXT_INSET)) {
                        Text(
                            stringResource(R.string.sheet_title),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        SectionNote(stringResource(R.string.status_copy_hint), Modifier.padding(top = 4.dp))
                    }
                }
                items(count = rows.size, key = { rows[it].key }) { i ->
                    val motion = animateRow()
                    when (val row = rows[i]) {
                        is SheetRow.Header -> SectionHeader(
                            stringResource(row.text),
                            modifier = motion,
                            // After the intro the first heading keeps the intro's 12dp, as an intro keeps
                            // from whatever follows it; later headings start a section 24dp down.
                            top = if (i == 0) SECTION_GAP else SECTION_TOP,
                        )
                        is SheetRow.Device -> DeviceRow(row, onCopy, motion, top = deviceTop(i, row, rows.getOrNull(i - 1)))
                    }
                }
            }
        }
    }
}

/**
 * Rows fade in and out and slide to their new places on the theme's default springs, the same specs
 * for the heading of a group as for its devices, so a group that appears or leaves does so as one.
 */
@Composable
private fun LazyItemScope.animateRow(): Modifier = Modifier.animateItem(
    fadeInSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
    placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
    fadeOutSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
)

/**
 * The space above a device: the segmented gap between devices of one group, none under its
 * heading, which keeps its own, the intro's 12dp for a first row, and a section's 24dp for the
 * "nothing connected" row under this device's group, which has no heading of its own.
 */
private fun deviceTop(position: Int, row: SheetRow.Device, previous: SheetRow?): Dp = when {
    row.index > 0 -> ListItemDefaults.SegmentedGap
    position == 0 -> SECTION_GAP
    previous is SheetRow.Device -> SECTION_TOP
    else -> 0.dp
}

/**
 * One row of the sheet. [key] is identity across refreshes, not a label, so a device that moves
 * between groups animates as itself.
 */
@Immutable
private sealed interface SheetRow {
    val key: String

    data class Header(override val key: String, val text: Int) : SheetRow

    data class Device(
        override val key: String,
        /** The heading the row sits under; consecutive rows of one group form one segmented run. */
        val group: String,
        val name: String,
        val fields: List<Field>,
        /** What a tap copies, or null for the "nothing connected" row, which copies nothing. */
        val copy: String?,
        /** Where the row sits in its group, which decides its corners. */
        val index: Int = 0,
        val count: Int = 1,
    ) : SheetRow
}

/**
 * A labelled value. [mono] for values that are codes rather than words, a device id, an address or a
 * device type as the device reports it, so the value column reads as one kind of text.
 */
@Immutable
private data class Field(val label: Int, val value: String, val why: Status.Why = Status.Why.WAITING, val mono: Boolean = false)

/**
 * The sheet's rows in reading order. A group without members has no heading, so an empty group
 * never announces itself. This device comes first, and relaying right after it, because that explains why
 * it is awake.
 */
private fun rowsFor(s: StatusUi, context: Context): List<SheetRow> {
    val rows = ArrayList<SheetRow>()
    s.self?.let { me ->
        val name = me.name.orUnknown()
        rows += SheetRow.Header("h:self", R.string.sheet_this_device)
        rows += SheetRow.Device(
            key = "self",
            group = "h:self",
            name = name,
            fields = listOf(
                deviceField(me.device),
                Field(R.string.field_type, me.type.orUnknown(), mono = true),
            ),
            copy = listOf(name, me.device.orEmpty()).joinToString("\n"),
        )
    }
    if (s.relayCount > 0) rows += SheetRow.Header("h:relay", R.string.sheet_relaying)
    var anyDevice = false
    fun group(key: String, header: Int, peers: List<PeerUi>) {
        if (peers.isEmpty()) return
        anyDevice = true
        rows += SheetRow.Header(key, header)
        peers.forEach { p ->
            val name = p.name.orUnknown()
            val address = p.address.orUnknown()
            rows += SheetRow.Device(
                key = deviceKey(p.device),
                group = key,
                name = name,
                fields = listOf(
                    deviceField(p.device),
                    Field(R.string.field_type, p.type.orUnknown(), mono = true),
                    Field(R.string.field_address, address, mono = true),
                ),
                copy = listOf(name, p.device.orEmpty(), address).joinToString("\n"),
            )
        }
    }
    group("h:lan", R.string.sheet_on_lan, s.peers.filter { it.lan })
    group("h:wan", R.string.sheet_over_internet, s.peers.filter { !it.lan })
    if (s.indirectPeers.isNotEmpty()) {
        anyDevice = true
        rows += SheetRow.Header("h:indirect", R.string.sheet_indirect)
        s.indirectPeers.forEach { ip ->
            val name = ip.name.orUnknown()
            rows += SheetRow.Device(
                key = deviceKey(ip.device),
                group = "h:indirect",
                name = name,
                fields = listOf(
                    deviceField(ip.device),
                    Field(R.string.field_type, ip.type.orUnknown(), mono = true),
                    Field(R.string.field_via, ip.via.orUnknown()),
                ),
                copy = listOf(name, ip.device.orEmpty()).joinToString("\n"),
            )
        }
    }
    if (s.targets.isNotEmpty()) {
        anyDevice = true
        rows += SheetRow.Header("h:down", R.string.sheet_not_connected)
        s.targets.forEach { t ->
            val target = t.target ?: context.getString(R.string.target_discovery)
            val reason = t.reason?.let { if (t.other == null) context.getString(it) else context.getString(it, t.other) }
            rows += SheetRow.Device(
                key = t.device?.let { deviceKey(it) } ?: "t:$target",
                group = "h:down",
                name = target,
                fields = listOf(Field(R.string.field_reason, reason.orUnknown(), why = t.why)),
                copy = target,
            )
        }
    }
    if (!anyDevice && s.relayCount == 0) rows += SheetRow.Device("none", "none", "", emptyList(), copy = null)
    return shaped(uniqueKeys(rows))
}

/** A device id is shown by its first 8 digits; a copied row carries it whole. */
private fun deviceField(device: String?) =
    Field(R.string.field_id, device?.let { Node.shortId(it) }.orUnknown(), mono = true)

/**
 * Each run of devices of one group becomes one segmented group: large corners on the outside of the
 * run, small ones between its rows.
 */
private fun shaped(rows: List<SheetRow>): List<SheetRow> {
    val out = rows.toMutableList()
    var start = 0
    while (start < out.size) {
        if (out[start] !is SheetRow.Device) {
            start++
            continue
        }
        val group = (out[start] as SheetRow.Device).group
        var end = start
        while (end < out.size && (out[end] as? SheetRow.Device)?.group == group) end++
        val count = end - start
        for (i in start until end) {
            out[i] = (out[i] as SheetRow.Device).copy(index = i - start, count = count)
        }
        start = end
    }
    return out
}

/**
 * Keys come from what devices report about themselves, which can repeat (a missing `device`, one
 * reached two ways); a repeated key crashes a lazy list. Later repeats get a suffix, so the first
 * keeps its identity and animation.
 */
private fun uniqueKeys(rows: List<SheetRow>): List<SheetRow> {
    val seen = HashMap<String, Int>()
    return rows.map { row ->
        val n = seen.merge(row.key, 1, Int::plus) ?: 1
        if (n == 1) row
        else when (row) {
            is SheetRow.Header -> row.copy(key = "${row.key}#$n")
            is SheetRow.Device -> row.copy(key = "${row.key}#$n")
        }
    }
}

/**
 * One key per device in every group, so a device that moves between groups keeps its row, which
 * slides to its new place. A target that has reached a device before takes that device's key, so a
 * device dropping out shows as its row moving to the "not connected" group.
 */
private fun deviceKey(device: String?): String = "d:$device"

private fun String?.orUnknown(): String = if (isNullOrEmpty()) "?" else this

/**
 * One device: a peer that is up, or a target that is not. The whole row copies its details. Labelled
 * fields in two columns, so values line up down a group and can be compared across rows.
 *
 * A device that connects or drops out takes its row to another group and shows other fields there.
 * The name and the fields cross-fade and the row springs to its new height on the specs [animateRow]
 * moves it on, so the row changes as it travels. The list is told the new height at once, from the
 * row's lookahead pass: the rows below then slide by the whole of the difference on that same
 * spring, and so keep their gap to the edge of this one, while a height reaching the list frame by
 * frame would have them trail behind it.
 */
@Composable
private fun DeviceRow(row: SheetRow.Device, onCopy: (String) -> Unit, modifier: Modifier, top: Dp) {
    val haptics = rememberHaptics()
    val copyLabel = stringResource(R.string.card_copy)
    val motion = MaterialTheme.motionScheme
    val shapes = ListItemDefaults.shapes(shape = segmentShape(row.index, row.count))
    val base = modifier.fillMaxWidth().padding(top = top)
    val copy = row.copy
    if (copy == null) {
        SegmentedListItem(
            shapes = shapes,
            colors = segmentColors(),
            contentPadding = ROW_PADDING,
            modifier = base,
        ) {
            Text(stringResource(R.string.sheet_none))
        }
        return
    }
    val copyIt = {
        // Copying is an outcome, so it gets the confirming feel rather than a press tick.
        haptics.confirm()
        onCopy(copy)
    }
    val settledHeight = rememberSettledHeight()
    Box(base) {
        LookaheadScope {
            SegmentedListItem(
                onClick = copyIt,
                shapes = shapes,
                colors = segmentColors(),
                contentPadding = ROW_PADDING,
                modifier = settledHeight
                    .fillMaxWidth()
                    .heightIn(min = DEVICE_MIN_HEIGHT)
                    // Nothing in the row's own text says what pressing it does, so the click is named.
                    .semantics {
                        onClick(label = copyLabel) {
                            copyIt()
                            true
                        }
                    },
                supportingContent = {
                    val fade = motion.defaultEffectsSpec<Float>()
                    AnimatedContent(
                        targetState = row.fields,
                        // Faded only when other fields take their place: a value that changes under
                        // its label changes where it is.
                        contentKey = { fields -> fields.map { it.label } },
                        transitionSpec = { fadeIn(fade) togetherWith fadeOut(fade) using null },
                        label = "device-fields",
                        modifier = Modifier.padding(top = 4.dp).animateSize(motion.defaultSpatialSpec()),
                    ) { fields ->
                        // A field is closer to its neighbours than the fields are to the name, which
                        // is what makes them read as one block under it.
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            fields.forEach { FieldRow(it) }
                        }
                    }
                },
            ) {
                CrossfadeLabel(
                    targetState = row.name,
                    fade = motion.defaultEffectsSpec(),
                    resize = motion.defaultSpatialSpec(),
                    alignment = Alignment.TopStart,
                    label = "device-name",
                ) { name ->
                    Text(name)
                }
            }
        }
    }
}

/**
 * The least height of a device's row, which is the list tokens' for a row of two lines. Given here
 * because the list item otherwise picks one by counting the lines of its supporting text, where it
 * would count fields still fading out and hold the row tall until they have gone.
 */
private val DEVICE_MIN_HEIGHT = 72.dp

/**
 * In a lookahead scope, reports the height that what it holds is changing to, while that is drawn at
 * the height it has reached. The height is kept from the lookahead pass, which comes first.
 */
@Composable
private fun rememberSettledHeight(): Modifier = remember {
    var settled = 0
    Modifier.layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        if (isLookingAhead) settled = placeable.height
        layout(placeable.width, settled) { placeable.place(0, 0) }
    }
}

/**
 * The label column has a minimum width, not a fixed one: at a large font scale a fixed column clips
 * the label, and a label pushing its value right is a smaller problem than one that cannot be read.
 */
@Composable
private fun FieldRow(field: Field) {
    Row {
        Text(
            text = stringResource(field.label),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .widthIn(min = 84.dp)
                .padding(end = 8.dp)
                .alignByBaseline(),
        )
        Text(
            text = field.value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (field.mono) FontFamily.Monospace else null,
            color = whyColor(field.why),
            modifier = Modifier.weight(1f).alignByBaseline(),
        )
    }
}

/**
 * Red means there is something to fix; tertiary is a device that announced it is asleep, an accent
 * and not an alarm; a note (such as "same device as") recedes; everything else reads as ordinary.
 */
@Composable
private fun whyColor(why: Status.Why): Color = when (why) {
    Status.Why.FAULT -> MaterialTheme.colorScheme.error
    Status.Why.ASLEEP -> MaterialTheme.colorScheme.tertiary
    Status.Why.NOTED -> MaterialTheme.colorScheme.onSurfaceVariant
    Status.Why.WAITING -> MaterialTheme.colorScheme.onSurface
}
