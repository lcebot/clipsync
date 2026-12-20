@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SecureTextField
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.lcebot.clipsync.Config
import io.github.lcebot.clipsync.Crypto
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.ui.common.CONTROL_GAP
import io.github.lcebot.clipsync.ui.common.ContentRow
import io.github.lcebot.clipsync.ui.common.CrossfadeLabel
import io.github.lcebot.clipsync.ui.common.Haptics
import io.github.lcebot.clipsync.ui.common.LIST_TEXT_INSET
import io.github.lcebot.clipsync.ui.common.NoLineBreaks
import io.github.lcebot.clipsync.ui.common.PAGE_BOTTOM
import io.github.lcebot.clipsync.ui.common.PAGE_SIDE
import io.github.lcebot.clipsync.ui.common.PAGE_TOP
import io.github.lcebot.clipsync.ui.common.ROW_PADDING
import io.github.lcebot.clipsync.ui.common.SECTION_GAP
import io.github.lcebot.clipsync.ui.common.SECTION_TOP
import io.github.lcebot.clipsync.ui.common.Section
import io.github.lcebot.clipsync.ui.common.SliderGrabHaptics
import io.github.lcebot.clipsync.ui.common.SwitchRow
import io.github.lcebot.clipsync.ui.common.TonedAlertDialog
import io.github.lcebot.clipsync.ui.common.rememberHaptics
import io.github.lcebot.clipsync.ui.common.segmentColors
import io.github.lcebot.clipsync.ui.common.segmentShape
import io.github.lcebot.clipsync.ui.status.StatusUi
import kotlinx.coroutines.flow.drop
import kotlin.math.roundToInt

/**
 * The Settings page and the app's home: every field of the config file, validated on every
 * keystroke. ClipSync is set up once and then runs in the background, so what keeps it from syncing
 * comes first, as notices with their fix, and the sections follow in the order a setup goes: how
 * this device is reached and trusted, how it finds the others, what it moves and where it keeps it.
 */
@Composable
fun SettingsPage(
    settings: SettingsState,
    validation: Validation,
    battery: StatusUi.Battery,
    lanBlocked: Boolean,
    scroll: ScrollState,
    contentPadding: PaddingValues,
    onBatteryFix: () -> Unit,
    onLocalNetworkFix: () -> Unit,
    onPair: () -> Unit,
    onSetup: () -> Unit,
) {
    val haptics = rememberHaptics()
    val problem = settings.saveProblem
    var confirmReplace by remember { mutableStateOf(false) }
    var explainRotation by remember { mutableStateOf(false) }

    // An edit anywhere retires a refused save: the message was about values that are gone.
    LaunchedEffect(settings) {
        snapshotFlow { settings.values() }.drop(1).collect { settings.saveProblem = null }
    }
    // An error inside a collapsed group is an error nobody can act on, so it opens the group.
    LaunchedEffect(validation.ownHasError) { settings.reveal(validation) }

    // No arranged spacing: each block carries its own gap, so a block that folds away takes its gap
    // with it inside the same animation instead of dropping it at the end.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(contentPadding)
            .padding(start = PAGE_SIDE, end = PAGE_SIDE, top = PAGE_TOP),
    ) {
        Notice(visible = lanBlocked) {
            NoticeRow(
                title = stringResource(R.string.settings_lan_title),
                detail = stringResource(R.string.settings_lan_blocked),
                look = NoticeLook.PROBLEM,
                action = R.string.settings_lan_allow,
                onAction = onLocalNetworkFix,
            )
        }
        Notice(visible = battery != StatusUi.Battery.HIDDEN) {
            // The last state shown stays while the notice leaves, so it does not change on its way out.
            val last = remember { arrayOf(battery) }
            if (battery != StatusUi.Battery.HIDDEN) last[0] = battery
            val shown = last[0]
            val frozen = shown == StatusUi.Battery.STILL_FROZEN
            NoticeRow(
                title = stringResource(R.string.settings_battery_title),
                detail = stringResource(if (frozen) R.string.battery_still_frozen else R.string.battery_on),
                // Exempt already, yet still frozen: nothing here can fix it, and the text says what
                // to change in the ROM's own settings instead.
                look = if (frozen) NoticeLook.PROBLEM else NoticeLook.ATTENTION,
                action = if (frozen) null else R.string.battery_allow,
                onAction = onBatteryFix,
            )
        }

        // How this device is reached and trusted: its port and the names others dial, then the key,
        // then the ways to hand the key to another device, which close the section.
        Section(title = stringResource(R.string.section_connection), first = true) {
            row { FieldRow(it) { NumberField(settings.port, R.string.hint_port, validation.port ?: problem.on("port")) } }
            row { OwnAddressesHeader(settings, validation, it, haptics) }
            conditionalRow(visible = settings.ownExpanded) {
                FieldRow(it) {
                    AddressListEditor(
                        state = settings.ownAddresses,
                        problems = validation.ownAddresses,
                        firstRowOverride = problem.on("own_addresses"),
                    )
                }
            }
            row {
                FieldRow(it) {
                    PskField(
                        state = settings.psk,
                        error = validation.psk ?: problem.on("psk"),
                        onGenerate = {
                            // Replacing a usable key cuts off every other device at once; a mis-tap
                            // that costs re-pairing the household is asked about first.
                            if (Config.checkPsk(settings.psk.text.toString()) != null) settings.newPsk()
                            else confirmReplace = true
                        },
                    )
                }
            }
            row {
                SwitchRow(
                    title = stringResource(R.string.psk_rotate),
                    checked = settings.pskRotate,
                    shape = it,
                    onChange = { on ->
                        settings.pskRotate = on
                        // Said once, when it is turned on: how often, who is still let in, and the
                        // one bad outcome.
                        if (on) explainRotation = true
                    },
                )
            }
            row {
                // Stacked at full width rather than side by side: two labels of this length do not
                // fit half a phone, and a label wrapped onto two lines inside a pill no longer reads
                // as a button. Pairing is the way almost everyone wants, so it carries the tone.
                FieldRow(it) {
                    Column(verticalArrangement = Arrangement.spacedBy(CONTROL_GAP), modifier = Modifier.fillMaxWidth()) {
                        FilledTonalButton(
                            onClick = { haptics.tap(); onPair() },
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                            modifier = Modifier.fillMaxWidth(),
                        ) { IconLabel(R.drawable.ic_pair, stringResource(R.string.pair_button)) }
                        OutlinedButton(
                            onClick = { haptics.tap(); onSetup() },
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                            modifier = Modifier.fillMaxWidth(),
                        ) { IconLabel(R.drawable.ic_setup, stringResource(R.string.setup_button)) }
                    }
                }
            }
        }

        // Named for HOW a peer is found, not for the route to it: a listed address is very often a
        // LAN address too. Named that way, neither switch needs a supporting line.
        Section(title = stringResource(R.string.settings_section_finding)) {
            row {
                SwitchRow(
                    title = stringResource(R.string.switch_discovery),
                    checked = settings.discovery,
                    shape = it,
                    onChange = { on -> settings.discovery = on },
                )
            }
            conditionalRow(visible = settings.discovery) { shape ->
                val ms = SettingsRules.snap(Config.BROWSE_STEPS_MS, settings.browseIndex)
                StepSlider(
                    shape = shape,
                    label = stringResource(R.string.browse_label),
                    valueText = stringResource(R.string.value_ms, ms),
                    positions = Config.BROWSE_STEPS_MS.size,
                    index = settings.browseIndex,
                    onIndex = { settings.browseIndex = it },
                    haptics = haptics,
                )
            }
            row {
                SwitchRow(
                    title = stringResource(R.string.switch_direct),
                    checked = settings.direct,
                    shape = it,
                    onChange = { on -> settings.direct = on },
                )
            }
            conditionalRow(visible = settings.direct) {
                FieldRow(it) {
                    AddressListEditor(
                        state = settings.peers,
                        problems = validation.peers,
                        firstRowOverride = problem.on("peers") ?: problem.on("discovery"),
                    )
                }
            }
        }
        // Under the two switches rather than on either, because neither is wrong on its own.
        Folding(visible = validation.noPath) {
            Text(
                text = stringResource(R.string.paths_none),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = LIST_TEXT_INSET, end = LIST_TEXT_INSET, top = SECTION_GAP),
            )
        }

        Section(title = stringResource(R.string.section_limits)) {
            row { FieldRow(it) { NumberField(settings.textKb, R.string.hint_text_kb, validation.textKb ?: problem.on("max_bytes")) } }
            row {
                FieldRow(it) {
                    Row(horizontalArrangement = Arrangement.spacedBy(CONTROL_GAP)) {
                        NumberField(
                            settings.fileMb, R.string.hint_file_mb, validation.fileMb ?: problem.on("max_file_bytes"),
                            Modifier.weight(1f),
                        )
                        NumberField(
                            settings.fileMbLocal, R.string.hint_file_mb_local,
                            validation.fileMbLocal ?: problem.on("max_file_bytes_local"),
                            Modifier.weight(1f),
                        )
                    }
                }
            }
            row { shape ->
                val threads = SettingsRules.snap(Config.THREAD_STEPS, settings.threadsIndex)
                StepSlider(
                    shape = shape,
                    label = stringResource(R.string.threads_label),
                    valueText = threads.toString(),
                    positions = Config.THREAD_STEPS.size,
                    index = settings.threadsIndex,
                    onIndex = { settings.threadsIndex = it },
                    haptics = haptics,
                )
            }
            // With the limits because relaying is bounded by the same sizes and costs the same data.
            row {
                SwitchRow(
                    title = stringResource(R.string.switch_relay_opt_out),
                    supporting = stringResource(R.string.relay_opt_out_help),
                    checked = settings.relayOptOut,
                    shape = it,
                    onChange = { on -> settings.relayOptOut = on },
                )
            }
        }

        Section(title = stringResource(R.string.section_files)) {
            row {
                FieldRow(it) {
                    SettingsField(
                        state = settings.path,
                        label = R.string.hint_path,
                        error = validation.path ?: problem.on("files_dir"),
                        helper = stringResource(R.string.helper_path),
                        keyboardType = KeyboardType.Uri,
                        wrap = true,
                    )
                }
            }
            row { FieldRow(it) { NumberField(settings.keepHours, R.string.hint_keep_hours, validation.keepHours ?: problem.on("keep_hours")) } }
            row { FieldRow(it) { NumberField(settings.keepMb, R.string.hint_keep_mb, validation.keepMb ?: problem.on("keep_max_mb")) } }
        }
        // Clears the floating actions, so the last field can be scrolled out from under them.
        Spacer(Modifier.height(FAB_CLEARANCE + PAGE_BOTTOM))
    }

    if (confirmReplace) {
        TonedAlertDialog(
            onDismissRequest = { confirmReplace = false },
            icon = R.drawable.ic_dice,
            title = stringResource(R.string.psk_replace_title),
            body = stringResource(R.string.settings_psk_replace_body),
            confirmButton = {
                TextButton(
                    onClick = {
                        haptics.tap()
                        confirmReplace = false
                        settings.newPsk()
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.psk_replace_ok)) }
            },
            dismissButton = {
                TextButton(onClick = { haptics.tap(); confirmReplace = false }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
    if (explainRotation) {
        TonedAlertDialog(
            onDismissRequest = { explainRotation = false },
            icon = R.drawable.ic_restart,
            title = stringResource(R.string.psk_rotate_title),
            body = stringResource(R.string.settings_psk_rotate_body),
            confirmButton = {
                TextButton(onClick = { haptics.tap(); explainRotation = false }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            // Nothing to decline: the switch is already on, and turning it off is the way back.
            dismissButton = {},
        )
    }
}

/** A fresh random key, straight into the field. Applied with the rest of the form, never saved here. */
private fun SettingsState.newPsk() {
    psk.setTextAndPlaceCursorAtEnd(Crypto.randomPskHex())
}

private fun SaveProblem?.on(key: String): String? = this?.takeIf { it.key == key }?.message

/** The height of the floating actions and their margin, which the page scrolls clear of. */
private val FAB_CLEARANCE = 80.dp

/** A button's content: the icon at Material's button icon size and spacing, then the label. */
@Composable
private fun IconLabel(@DrawableRes icon: Int, label: String) {
    Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
    Text(label)
}

/**
 * A row of controls, such as text fields or buttons, which carry their own text insets: the row
 * keeps the gap between controls around them rather than a headline's padding, so a field's text
 * does not sit twice as far in as a headline's.
 */
@Composable
private fun FieldRow(shape: Shape, content: @Composable () -> Unit) {
    ContentRow(shape = shape, contentPadding = PaddingValues(CONTROL_GAP)) {
        Column(Modifier.fillMaxWidth()) { content() }
    }
}

/** A block that opens and closes in place, on the same springs as a section's conditional rows. */
@Composable
private fun Folding(visible: Boolean, content: @Composable () -> Unit) {
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(effects) + expandVertically(spatial),
        exit = fadeOut(effects) + shrinkVertically(spatial),
    ) {
        content()
    }
}

/**
 * A notice above the sections, a block of its own with the section gap under it. The two come and
 * go together, so the sections below move once, by the whole of it.
 */
@Composable
private fun Notice(visible: Boolean, content: @Composable () -> Unit) {
    Folding(visible) {
        Column {
            content()
            Spacer(Modifier.height(SECTION_TOP))
        }
    }
}

/** How much a notice asks for: a look when convenient, or a fix before syncing works as set up. */
private enum class NoticeLook(@DrawableRes val icon: Int) {
    ATTENTION(R.drawable.ic_warning),
    PROBLEM(R.drawable.ic_error),
}

@Composable
private fun NoticeLook.color(): Color = when (this) {
    NoticeLook.ATTENTION -> MaterialTheme.colorScheme.tertiary
    NoticeLook.PROBLEM -> MaterialTheme.colorScheme.error
}

/**
 * What keeps syncing from working as set up, with the way to fix it where the app can help. The
 * icon and the fix share one colour, so the fix reads as part of what it fixes; the icon and the
 * text crossfade as the state changes, and the row resizes with them.
 */
@Composable
private fun NoticeRow(title: String, detail: String, look: NoticeLook, action: Int?, onAction: () -> Unit) {
    val haptics = rememberHaptics()
    val tint by animateColorAsState(look.color(), MaterialTheme.motionScheme.fastEffectsSpec(), label = "notice-tint")
    SegmentedListItem(
        shapes = ListItemDefaults.shapes(shape = segmentShape(0, 1)),
        colors = segmentColors(),
        contentPadding = ROW_PADDING,
        verticalAlignment = Alignment.CenterVertically,
        leadingContent = {
            CrossfadeLabel(look, label = "notice-icon") { shown ->
                Icon(painterResource(shown.icon), contentDescription = null, tint = tint)
            }
        },
        trailingContent = if (action == null) null else {
            {
                TextButton(
                    onClick = { haptics.tap(); onAction() },
                    colors = ButtonDefaults.textButtonColors(contentColor = tint),
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(action)) }
            }
        },
        supportingContent = {
            CrossfadeLabel(detail, alignment = Alignment.TopStart, label = "notice-detail") { Text(it) }
        },
    ) {
        Text(title)
    }
}

@Composable
private fun NumberField(state: TextFieldState, label: Int, error: String?, modifier: Modifier = Modifier.fillMaxWidth()) {
    SettingsField(state, label, error, keyboardType = KeyboardType.Number, modifier = modifier)
}

@Composable
private fun SettingsField(
    state: TextFieldState,
    label: Int,
    error: String?,
    helper: String? = null,
    keyboardType: KeyboardType,
    modifier: Modifier = Modifier.fillMaxWidth(),
    wrap: Boolean = false,
) {
    val supporting = error ?: helper
    TextField(
        state = state,
        label = { Text(stringResource(label)) },
        isError = error != null,
        // Absent when there is nothing to say, so a form that has just been fixed closes the gap
        // where the complaint was.
        supportingText = supporting?.let { { Text(it) } },
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, autoCorrectEnabled = false, imeAction = ImeAction.Next),
        // A long value (a path) wraps instead of scrolling out of sight; it is still one value, so
        // line breaks never get into it.
        lineLimits = if (wrap) TextFieldLineLimits.MultiLine(maxHeightInLines = 3) else TextFieldLineLimits.SingleLine,
        inputTransformation = if (wrap) NoLineBreaks else null,
        shape = TextFieldDefaults.roundedShape,
        colors = TextFieldDefaults.tonalColors(),
        modifier = modifier,
    )
}

/** The key, hidden by default, with its own two actions in the field's trailing slot. */
@Composable
private fun PskField(state: TextFieldState, error: String?, onGenerate: () -> Unit) {
    val haptics = rememberHaptics()
    var shown by rememberSaveable { mutableStateOf(false) }
    SecureTextField(
        state = state,
        label = { Text(stringResource(R.string.hint_psk)) },
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        textObfuscationMode = if (shown) TextObfuscationMode.Visible else TextObfuscationMode.RevealLastTyped,
        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
        // Both of the key's own actions live in the field, where the key is: a fresh random key,
        // and showing or hiding it.
        trailingIcon = {
            Row {
                IconButton(onClick = { haptics.tap(); onGenerate() }, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_dice), contentDescription = stringResource(R.string.psk_generate))
                }
                IconButton(onClick = { haptics.toggle(!shown); shown = !shown }, shapes = IconButtonDefaults.shapes()) {
                    Icon(
                        painterResource(if (shown) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                        contentDescription = stringResource(if (shown) R.string.psk_hide else R.string.psk_show),
                    )
                }
            }
        },
        shape = TextFieldDefaults.roundedShape,
        colors = TextFieldDefaults.tonalColors(),
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * The row that opens this device's own addresses: the names by which OTHER devices reach this one,
 * used to recognise a target as this device. Closed by default, since most devices have no name of
 * their own, and open whenever it has content or an error, because a setting out of sight is worse
 * than one that takes a tap. No switch: an empty list already means "no name of its own". The row
 * is the touch target, not the fields below it, so a tap between two fields never closes them.
 */
@Composable
private fun OwnAddressesHeader(settings: SettingsState, validation: Validation, shape: Shape, haptics: Haptics) {
    val open = settings.ownExpanded
    val chevron by animateFloatAsState(if (open) 180f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "chevron")
    val state = stringResource(if (open) R.string.own_state_expanded else R.string.own_state_collapsed)
    SegmentedListItem(
        onClick = {
            // Refused while the list holds an error; the reason is the red line in view.
            if (settings.setOwnExpanded(!open, validation)) haptics.tap() else haptics.reject()
        },
        shapes = ListItemDefaults.shapes(shape = shape),
        colors = segmentColors(),
        contentPadding = ROW_PADDING,
        verticalAlignment = Alignment.CenterVertically,
        supportingContent = { Text(stringResource(R.string.own_help)) },
        trailingContent = {
            Icon(
                painterResource(R.drawable.ic_expand),
                contentDescription = null,
                modifier = Modifier.size(24.dp).rotate(chevron),
            )
        },
        modifier = Modifier.semantics { stateDescription = state },
    ) {
        Text(stringResource(R.string.section_own))
    }
}

/**
 * A slider over an index into a table of unevenly spaced steps, as a row: the label names the
 * setting and shows the value, and a screen reader hears the real value ("4000 ms"), never the
 * index. Feedback on grab, on each step while dragging, and on release.
 */
@Composable
private fun StepSlider(
    shape: Shape,
    label: String,
    valueText: String,
    positions: Int,
    index: Int,
    onIndex: (Int) -> Unit,
    haptics: Haptics,
) {
    val interactions = remember { MutableInteractionSource() }
    SliderGrabHaptics(interactions, haptics)
    // The state runs over 0 to 1, with one detent per position between the ends; the index is the
    // position scaled back to the table.
    val last = (positions - 1).toFloat()
    val state = remember(positions) { SliderState(value = index / last, steps = positions - 2) }
    // A reload from the file moves the thumb; a drag already has it there.
    LaunchedEffect(index) {
        if ((state.value * last).roundToInt() != index) state.value = index / last
    }
    val current by rememberUpdatedState(index)
    ContentRow(shape = shape, contentPadding = ROW_PADDING) {
        Column(Modifier.fillMaxWidth()) {
            // The setting's name at the start, its value at the end in the accent colour, the way
            // system settings show a slider's current value.
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(label, modifier = Modifier.weight(1f))
                Text(valueText, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
            Slider(
                state = state,
                onValueChange = { v ->
                    state.value = v
                    // Once per step rather than per drag event, so the feedback matches the steps.
                    val i = (v * last).roundToInt()
                    if (i != current) {
                        haptics.step()
                        onIndex(i)
                    }
                },
                interactionSource = interactions,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = label
                        stateDescription = valueText
                    },
            )
        }
    }
}
