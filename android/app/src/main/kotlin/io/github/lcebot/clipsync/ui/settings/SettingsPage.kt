@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Label
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.lcebot.clipsync.Config
import io.github.lcebot.clipsync.ConfigProblem
import io.github.lcebot.clipsync.Crypto
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.ui.common.CONTROL_GAP
import io.github.lcebot.clipsync.ui.common.ContentRow
import io.github.lcebot.clipsync.ui.common.CrossfadeLabel
import io.github.lcebot.clipsync.ui.common.DICE_ICON
import io.github.lcebot.clipsync.ui.common.ERROR_ICON
import io.github.lcebot.clipsync.ui.common.HIDE_ICON
import io.github.lcebot.clipsync.ui.common.Haptics
import io.github.lcebot.clipsync.ui.common.KeyboardAway
import io.github.lcebot.clipsync.ui.common.LIST_TEXT_INSET
import io.github.lcebot.clipsync.ui.common.NoLineBreaks
import io.github.lcebot.clipsync.ui.common.PAGE_BOTTOM
import io.github.lcebot.clipsync.ui.common.PAGE_SIDE
import io.github.lcebot.clipsync.ui.common.PAGE_TOP
import io.github.lcebot.clipsync.ui.common.PAIR_ICON
import io.github.lcebot.clipsync.ui.common.ROW_PADDING
import io.github.lcebot.clipsync.ui.common.Reveal
import io.github.lcebot.clipsync.ui.common.SECTION_GAP
import io.github.lcebot.clipsync.ui.common.SECTION_TOP
import io.github.lcebot.clipsync.ui.common.SETUP_ICON
import io.github.lcebot.clipsync.ui.common.SHOW_ICON
import io.github.lcebot.clipsync.ui.common.Section
import io.github.lcebot.clipsync.ui.common.SliderGrabHaptics
import io.github.lcebot.clipsync.ui.common.SwitchRow
import io.github.lcebot.clipsync.ui.common.TonedAlertDialog
import io.github.lcebot.clipsync.ui.common.WARNING_ICON
import io.github.lcebot.clipsync.ui.common.lastNonNull
import io.github.lcebot.clipsync.ui.common.readableWidth
import io.github.lcebot.clipsync.ui.common.rememberHaptics
import io.github.lcebot.clipsync.ui.common.segmentColors
import io.github.lcebot.clipsync.ui.common.segmentShape
import io.github.lcebot.clipsync.ui.status.StatusUi
import io.github.lcebot.clipsync.ui.theme.withTabularFigures
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.drop

/**
 * The Settings page and the app's home: the service's switch, then every field of the config file,
 * validated on every keystroke. ClipSync is set up once and then runs in the background, so what
 * keeps it from syncing comes right under the switch, as notices with their fix, and the sections
 * follow in the order a setup goes: bringing devices in, how this device is reached and trusted, how
 * it finds the others, what it moves and where it keeps it.
 *
 * Everything that shows a problem is marked for [finder], so an action refused over one can lead there.
 */
@Composable
internal fun SettingsPage(
    settings: SettingsState,
    validation: Validation,
    battery: StatusUi.Battery,
    lanBlocked: Boolean,
    serviceOn: Boolean,
    serviceBusy: Boolean,
    onService: (on: Boolean) -> Unit,
    scroll: ScrollState,
    contentPadding: PaddingValues,
    onBatteryFix: () -> Unit,
    onLocalNetworkFix: () -> Unit,
    onPair: () -> Unit,
    onSetup: () -> Unit,
    keyboardAway: KeyboardAway,
    finder: ProblemFinder,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberHaptics()
    val problem = settings.saveProblem
    // Saveable, so a question still open is still asked after a rotation or a theme change.
    var confirmReplace by rememberSaveable { mutableStateOf(false) }
    var explainRotation by rememberSaveable { mutableStateOf(false) }

    // An edit anywhere retires a refused save: the message was about values that are gone.
    LaunchedEffect(settings) {
        snapshotFlow { settings.values() }.drop(1).collect { settings.saveProblem = null }
    }

    // No arranged spacing: each block carries its own gap, so a block that folds away takes its gap
    // with it inside the same animation instead of dropping it at the end.
    Column(
        modifier = modifier
            .fillMaxSize()
            // A tap that no control takes puts the keyboard away.
            .pointerInput(keyboardAway) { detectTapGestures { keyboardAway.putAway() } }
            .verticalScroll(scroll)
            .padding(contentPadding)
            .padding(start = PAGE_SIDE, end = PAGE_SIDE, top = PAGE_TOP)
            .readableWidth(),
    ) {
        ServiceSwitch(on = serviceOn, busy = serviceBusy, onChange = onService)
        Spacer(Modifier.height(SECTION_TOP))
        Notice(value = Unit.takeIf { lanBlocked }) {
            NoticeRow(
                title = stringResource(R.string.settings_lan_title),
                detail = stringResource(R.string.settings_lan_blocked),
                look = NoticeLook.PROBLEM,
                action = R.string.notice_allow,
                onAction = onLocalNetworkFix,
            )
        }
        Notice(value = battery.takeIf { it != StatusUi.Battery.HIDDEN }) { shown ->
            val frozen = shown == StatusUi.Battery.STILL_FROZEN
            NoticeRow(
                title = stringResource(R.string.settings_battery_title),
                detail = stringResource(if (frozen) R.string.battery_still_frozen else R.string.battery_on),
                // Exempt already, yet still frozen: nothing here can fix it, and the text says what
                // to change in the ROM's own settings instead.
                look = if (frozen) NoticeLook.PROBLEM else NoticeLook.ATTENTION,
                action = if (frozen) null else R.string.notice_allow,
                onAction = onBatteryFix,
            )
        }

        // The ways to bring a device into the group come first: they are what a new device needs,
        // and each opens a flow of its own rather than editing a value here.
        Section(title = stringResource(R.string.section_quick_pair), first = true) {
            // Each opens a window of its own, which goes up as the keyboard goes down.
            row { NavRow(R.drawable.ic_pair, PAIR_ICON, R.string.pair_button, R.string.pair_summary, it) { keyboardAway.putAway(onPair) } }
            row { NavRow(R.drawable.ic_setup, SETUP_ICON, R.string.setup_button, R.string.setup_summary, it) { keyboardAway.putAway(onSetup) } }
        }

        // The service's own settings, under the switch's name: how this device is reached and
        // trusted, its port, then the key and how it changes.
        Section(title = stringResource(R.string.section_sync_service)) {
            row { NumberRow(it, R.string.setting_port, settings.port, validation.port ?: problem.on("port"), finder) }
            row {
                val error = validation.psk ?: problem.on("psk")
                FieldBlock(it, R.string.setting_key, Modifier.problemSpot(finder, present = error != null)) { name ->
                    PskField(
                        state = settings.psk,
                        name = name,
                        problem = error?.let { e -> problemText(e) },
                        onGenerate = {
                            // Replacing a usable key cuts off every other device at once; a mis-tap
                            // that costs re-pairing the household is asked about first.
                            if (Config.checkPsk(settings.psk.text.toString()) != null) settings.newPsk()
                            else keyboardAway.putAway { confirmReplace = true }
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
                        if (on) keyboardAway.putAway { explainRotation = true }
                    },
                )
            }
        }

        // The switches are named for HOW a peer is found, not for the route to it: a listed address
        // is very often a LAN address too. Both lists take the same two rows, one that names the
        // list and one that holds its fields: the direct switch heads the other devices' addresses,
        // and a plain row heads this device's own. Those come and go with direct connections, the
        // only thing they serve: they tell a listed address that points back here apart from the
        // rest, which is why their header has no switch of its own.
        Section(title = stringResource(R.string.section_connect_devices)) {
            row {
                SwitchRow(
                    title = stringResource(R.string.switch_discovery),
                    checked = settings.discovery,
                    shape = it,
                    onChange = { on -> settings.discovery = on },
                )
            }
            conditionalRow(visible = settings.discovery) { shape ->
                StepSlider(
                    shape = shape,
                    label = stringResource(R.string.browse_label),
                    values = Config.BROWSE_STEPS_MS.map { stringResource(R.string.value_ms, it) },
                    index = settings.browseIndex,
                    onIndex = { settings.browseIndex = it },
                    haptics = haptics,
                )
            }
            row {
                SwitchRow(
                    title = stringResource(R.string.switch_direct),
                    supporting = stringResource(R.string.direct_help),
                    checked = settings.direct,
                    shape = it,
                    onChange = { on -> settings.direct = on },
                )
            }
            conditionalRow(visible = settings.direct) {
                ContentRow(shape = it) {
                    AddressListEditor(
                        state = settings.peers,
                        problems = validation.peers,
                        keyboardAway = keyboardAway,
                        finder = finder,
                        firstRowOverride = problem.on("peers") ?: problem.on("discovery"),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            conditionalRow(visible = settings.direct) {
                HeaderRow(it, stringResource(R.string.section_own), stringResource(R.string.own_help))
            }
            conditionalRow(visible = settings.direct) {
                ContentRow(shape = it) {
                    AddressListEditor(
                        state = settings.ownAddresses,
                        problems = validation.ownAddresses,
                        keyboardAway = keyboardAway,
                        finder = finder,
                        firstRowOverride = problem.on("own_addresses"),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        // Under the section rather than on either switch, because neither is wrong on its own.
        Reveal(visible = validation.noPath) {
            Text(
                text = stringResource(R.string.paths_none),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .problemSpot(finder, present = validation.noPath)
                    .padding(start = LIST_TEXT_INSET, end = LIST_TEXT_INSET, top = SECTION_GAP),
            )
        }

        Section(title = stringResource(R.string.section_limits)) {
            row { NumberRow(it, R.string.setting_text_kb, settings.textKb, validation.textKb ?: problem.on("max_bytes"), finder) }
            row { NumberRow(it, R.string.setting_file_mb, settings.fileMb, validation.fileMb ?: problem.on("max_file_bytes"), finder) }
            row {
                NumberRow(
                    it, R.string.setting_file_mb_local, settings.fileMbLocal,
                    validation.fileMbLocal ?: problem.on("max_file_bytes_local"), finder,
                )
            }
            row { shape ->
                StepSlider(
                    shape = shape,
                    label = stringResource(R.string.threads_label),
                    values = Config.THREAD_STEPS.map { it.toString() },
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
                val error = validation.path ?: problem.on("files_dir")
                FieldBlock(it, R.string.setting_path, Modifier.problemSpot(finder, present = error != null)) { name ->
                    PathField(state = settings.path, name = name, error = error)
                }
            }
            row {
                NumberRow(
                    it, R.string.setting_keep_hours, settings.keepHours,
                    validation.keepHours ?: problem.on("keep_hours"), finder,
                    supporting = R.string.setting_keep_hours_help, placeholder = R.string.keep_hours_none,
                )
            }
            row {
                NumberRow(
                    it, R.string.setting_keep_mb, settings.keepMb,
                    validation.keepMb ?: problem.on("keep_max_mb"), finder,
                    supporting = R.string.setting_keep_mb_help, placeholder = R.string.keep_mb_none,
                )
            }
        }
        Spacer(Modifier.height(PAGE_BOTTOM))
    }

    if (confirmReplace) {
        TonedAlertDialog(
            onDismissRequest = { confirmReplace = false },
            icon = R.drawable.ic_dice,
            title = { Text(stringResource(R.string.psk_replace_title)) },
            text = { Text(stringResource(R.string.settings_psk_replace_body)) },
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
    // Only OK, with nothing to decline: the switch is already on, and turning it off is the way back.
    if (explainRotation) {
        TonedAlertDialog(
            onDismissRequest = { explainRotation = false },
            icon = R.drawable.ic_restart,
            title = { Text(stringResource(R.string.psk_rotate_title)) },
            text = { Text(stringResource(R.string.settings_psk_rotate_body)) },
            confirmButton = {
                TextButton(onClick = { haptics.tap(); explainRotation = false }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }
}

/** A fresh random key, straight into the field. Applied with the rest of the form, never saved here. */
private fun SettingsState.newPsk() {
    psk.setTextAndPlaceCursorAtEnd(Crypto.randomPskHex())
}

private fun SaveProblem?.on(key: String): ConfigProblem? = this?.takeIf { it.key == key }?.problem

/**
 * A notice above the sections, a block of its own with the section gap under it, shown while
 * [value] is not null. The two come and go together, so the sections below move once, by the whole
 * of it, and the notice keeps the last value it showed on its way out.
 */
@Composable
private fun <T : Any> Notice(value: T?, content: @Composable (T) -> Unit) {
    Reveal(value = value) { shown ->
        Column {
            content(shown)
            Spacer(Modifier.height(SECTION_TOP))
        }
    }
}

/** How much a notice asks for: a look when convenient, or a fix before syncing works as set up. */
private enum class NoticeLook(@DrawableRes val icon: Int, val iconSize: Dp) {
    ATTENTION(R.drawable.ic_warning, WARNING_ICON),
    PROBLEM(R.drawable.ic_error, ERROR_ICON),
}

@Composable
private fun NoticeLook.color(): Color = when (this) {
    NoticeLook.ATTENTION -> MaterialTheme.colorScheme.tertiary
    NoticeLook.PROBLEM -> MaterialTheme.colorScheme.error
}

/**
 * What keeps syncing from working as set up, with the way to fix it where the app can help. The
 * icon and the fix share one colour, so the fix reads as part of what it fixes; the icon and the
 * text crossfade as the state changes, the fix folds away toward the end when the new state has none,
 * and the row resizes with them.
 */
@Composable
private fun NoticeRow(title: String, detail: String, look: NoticeLook, action: Int?, onAction: () -> Unit) {
    val haptics = rememberHaptics()
    val motion = MaterialTheme.motionScheme
    val tint by animateColorAsState(look.color(), motion.fastEffectsSpec(), label = "notice-tint")
    // Leaving, the button keeps its label.
    val shownAction = lastNonNull(action)
    SegmentedListItem(
        shapes = ListItemDefaults.shapes(shape = segmentShape(0, 1)),
        colors = segmentColors(),
        contentPadding = ROW_PADDING,
        verticalAlignment = Alignment.CenterVertically,
        leadingContent = {
            CrossfadeLabel(look, label = "notice-icon") { shown ->
                Icon(painterResource(shown.icon), contentDescription = null, tint = tint, modifier = Modifier.size(shown.iconSize))
            }
        },
        trailingContent = {
            // On the pace the detail beside it crossfades at, which takes the room the button gives up.
            AnimatedVisibility(
                visible = action != null,
                enter = fadeIn(motion.fastEffectsSpec()) + expandHorizontally(motion.fastSpatialSpec()),
                exit = fadeOut(motion.fastEffectsSpec()) + shrinkHorizontally(motion.fastSpatialSpec()),
            ) {
                if (shownAction != null) {
                    TextButton(
                        onClick = { haptics.tap(); onAction() },
                        colors = ButtonDefaults.textButtonColors(contentColor = tint),
                        shapes = ButtonDefaults.shapes(),
                    ) { Text(stringResource(shownAction)) }
                }
            }
        },
        supportingContent = {
            CrossfadeLabel(detail, alignment = Alignment.TopStart, label = "notice-detail") { Text(it) }
        },
    ) {
        Text(title)
    }
}

/**
 * The service's own switch, above everything it governs, the way the system's settings put a main
 * switch at the top of a page. It fills with the primary container while the service runs, so the
 * state reads from across the room. A flip in flight takes no second flip; the switch already
 * stands where it was sent and the chip follows the service. It keeps its enabled colours meanwhile:
 * the switch changes to its disabled ones in one frame and back in another, which on a wait this
 * short is a flash. Screen readers do hear it is disabled.
 */
@Composable
private fun ServiceSwitch(on: Boolean, busy: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val spec = MaterialTheme.motionScheme.defaultEffectsSpec<Color>()
    val container by animateColorAsState(if (on) colors.primaryContainer else colors.surfaceContainerHighest, spec, label = "service-container")
    val content by animateColorAsState(if (on) colors.onPrimaryContainer else colors.onSurface, spec, label = "service-content")
    SegmentedListItem(
        onClick = { if (!busy) onChange(!on) },
        shapes = ListItemDefaults.shapes(shape = segmentShape(0, 1)),
        colors = ListItemDefaults.segmentedColors(containerColor = container),
        contentPadding = ROW_PADDING,
        verticalAlignment = Alignment.CenterVertically,
        trailingContent = { Switch(checked = on, onCheckedChange = null) },
        modifier = Modifier.semantics {
            role = Role.Switch
            toggleableState = ToggleableState(on)
            if (busy) disabled()
        },
    ) {
        Text(stringResource(R.string.switch_service), style = MaterialTheme.typography.titleMedium, color = content)
    }
}

/**
 * A way into a flow of its own: a round icon, what it is and what it covers, and the arrow that says
 * a tap leaves the page.
 */
@Composable
private fun NavRow(@DrawableRes icon: Int, iconSize: Dp, @StringRes title: Int, @StringRes summary: Int, shape: Shape, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    SegmentedListItem(
        onClick = {
            haptics.tap()
            onClick()
        },
        shapes = ListItemDefaults.shapes(shape = shape),
        colors = segmentColors(),
        contentPadding = ROW_PADDING,
        // Deliberately centred, as the switch rows are, against the list's rule that top-aligns the
        // icons of a row three lines tall, which a long summary or a large font makes this one.
        verticalAlignment = Alignment.CenterVertically,
        leadingContent = { SettingIcon(icon, iconSize) },
        trailingContent = { Icon(painterResource(R.drawable.ic_arrow_forward), contentDescription = null) },
        supportingContent = { Text(stringResource(summary)) },
    ) {
        Text(stringResource(title))
    }
}

@Composable
private fun SettingIcon(@DrawableRes icon: Int, iconSize: Dp) {
    Box(
        modifier = Modifier
            .size(SETTING_ICON_SIZE)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(iconSize))
    }
}

/**
 * A short number as a row: the setting's name, and a narrow outlined field at the end holding just
 * the value, right-aligned in tabular figures so values line up down the page. A [supporting] line
 * under the name says what a special value means, and a refused value says why in its place. An
 * empty field that means something shows it as its [placeholder], so the value reads in the field
 * whether or not a number is in it.
 */
@Composable
private fun NumberRow(
    shape: Shape,
    @StringRes title: Int,
    state: TextFieldState,
    error: ConfigProblem?,
    finder: ProblemFinder,
    @StringRes supporting: Int? = null,
    @StringRes placeholder: Int? = null,
) {
    val name = stringResource(title)
    val note = error?.let { problemText(it) to MaterialTheme.colorScheme.error }
        ?: supporting?.let { stringResource(it) to Color.Unspecified }
    val style = MaterialTheme.typography.bodyLarge.withTabularFigures().copy(textAlign = TextAlign.End)
    val valueWidth = with(LocalDensity.current) { style.fontSize.toDp() } * NUMBER_FIELD_EMS
    SegmentedListItem(
        shapes = ListItemDefaults.shapes(shape = shape),
        colors = segmentColors(),
        contentPadding = NUMBER_ROW_PADDING,
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.problemSpot(finder, present = error != null),
        // The slot stays even when empty, so the row is always laid out as one with a supporting line,
        // and the line folds in and out within the row rather than the row jumping to make room for it.
        supportingContent = { Reveal(note) { (text, color) -> Text(text, color = color) } },
        trailingContent = {
            OutlinedTextField(
                state = state,
                isError = error != null,
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = style,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false, imeAction = ImeAction.Next),
                contentPadding = OutlinedTextFieldDefaults.contentPaddingWithoutLabel(
                    start = NUMBER_FIELD_SIDE, top = NUMBER_FIELD_INSET, end = NUMBER_FIELD_SIDE, bottom = NUMBER_FIELD_INSET,
                ),
                placeholder = placeholder?.let { id ->
                    { Text(stringResource(id), textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.fillMaxWidth()) }
                },
                modifier = Modifier
                    .width(valueWidth + NUMBER_FIELD_SIDE * 2)
                    .heightIn(min = NUMBER_FIELD_HEIGHT)
                    .semantics { contentDescription = name },
            )
        },
    ) {
        Text(name)
    }
}

/**
 * A row that names the row under it and says what it holds, taking no clicks of its own, the way a
 * switch row heads the list it turns on.
 */
@Composable
private fun HeaderRow(shape: Shape, title: String, supporting: String) {
    SegmentedListItem(
        shapes = ListItemDefaults.shapes(shape = shape),
        colors = segmentColors(),
        contentPadding = ROW_PADDING,
        supportingContent = { Text(supporting) },
    ) {
        Text(title)
    }
}

/**
 * A long value as a row: the setting's name above a full-width outlined field, so a key or a path
 * has the whole width to wrap in rather than scrolling out of sight.
 */
@Composable
private fun FieldBlock(
    shape: Shape,
    @StringRes title: Int,
    modifier: Modifier = Modifier,
    field: @Composable (name: String) -> Unit,
) {
    val name = stringResource(title)
    ContentRow(shape = shape, modifier = modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(CONTROL_GAP), modifier = Modifier.fillMaxWidth()) {
            Text(name)
            field(name)
        }
    }
}

@Composable
private fun PathField(state: TextFieldState, name: String, error: ConfigProblem?) {
    OutlinedTextField(
        state = state,
        isError = error != null,
        // The rule stands under the field until a value breaks it, and the complaint takes its place.
        supportingText = { Text(error?.let { problemText(it) } ?: stringResource(R.string.helper_path)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
        // A path wraps instead of scrolling out of sight; it is still one value, so line breaks
        // never get into it.
        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 3),
        inputTransformation = NoLineBreaks,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = name },
    )
}

/**
 * The key, masked by default, with its own two actions in the field's trailing slot. It wraps over
 * a few lines in monospace instead of scrolling in one, so all 64 digits, or their dots, are in view
 * and none is cut in half at the edge. The mask is a display transform only: the key can still be
 * copied out to another device's settings, which is a thing people do with it.
 */
@Composable
private fun PskField(state: TextFieldState, name: String, problem: String?, onGenerate: () -> Unit) {
    val haptics = rememberHaptics()
    var shown by rememberSaveable { mutableStateOf(false) }
    Column {
        OutlinedTextField(
            state = state,
            isError = problem != null,
            outputTransformation = if (shown) null else MaskAll,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 4),
            inputTransformation = NoLineBreaks,
            // Both of the key's own actions live in the field, where the key is: a fresh random key,
            // and showing or hiding it.
            trailingIcon = {
                Row {
                    IconButton(onClick = { haptics.tap(); onGenerate() }, shapes = IconButtonDefaults.shapes()) {
                        Icon(painterResource(R.drawable.ic_dice), stringResource(R.string.psk_generate), Modifier.size(DICE_ICON))
                    }
                    IconButton(onClick = { haptics.toggle(!shown); shown = !shown }, shapes = IconButtonDefaults.shapes()) {
                        Icon(
                            painterResource(if (shown) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                            contentDescription = stringResource(if (shown) R.string.psk_hide else R.string.psk_show),
                            modifier = Modifier.size(if (shown) HIDE_ICON else SHOW_ICON),
                        )
                    }
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .semantics {
                    contentDescription = name
                    // The error stands outside the field, which a screen reader reads by itself.
                    if (problem != null) error(problem)
                },
        )
        FieldError(problem)
    }
}

/** Every character drawn as a dot, one for one, so the cursor and selection still map onto the key. */
private object MaskAll : OutputTransformation {
    override fun TextFieldBuffer.transformOutput() {
        replace(0, length, "\u2022".repeat(length))
    }
}

/**
 * The number field, sized so its row stays as low as a two-line row. The 56dp of a standard text
 * field, inside a row's 12dp padding, makes an 80dp row for one short value, taller than any other
 * row on the page. At 48dp with 12dp inside, the value keeps its 24dp line, and the row keeps 8dp
 * above and below, which comes to 64dp. Under a larger font the field grows with the line. The width
 * holds the longest value a number row takes, seven digits, and is counted in ems so that it does at
 * every font size: a fixed one, since a field as wide as its value would push the name about.
 */
private const val NUMBER_FIELD_EMS = 5
private val NUMBER_FIELD_HEIGHT = 48.dp
private val NUMBER_FIELD_INSET = 12.dp
private val NUMBER_FIELD_SIDE = 16.dp
private val NUMBER_ROW_PADDING = PaddingValues(horizontal = 16.dp, vertical = 8.dp)

private val SETTING_ICON_SIZE = 40.dp

/**
 * A slider over an index into a table of unevenly spaced steps, as a row: the setting's name, with
 * its value at rest on the name's line as a list item's trailing supporting text, and under them the
 * slider across the row's full width. While held, the value also shows above the handle, in a pill
 * of the inverse surface colours, since Compose's slider draws no value indicator of its own and the
 * finger on the handle covers the row. A screen reader hears the real value ("4000 ms"), never the
 * index. Feedback on grab, on each step while dragging, and on release.
 */
@Composable
private fun StepSlider(
    shape: Shape,
    label: String,
    values: List<String>,
    index: Int,
    onIndex: (Int) -> Unit,
    haptics: Haptics,
) {
    val positions = values.size
    val valueText = values[index.coerceIn(values.indices)]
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
    SegmentedListItem(
        shapes = ListItemDefaults.shapes(shape = shape),
        colors = segmentColors(),
        contentPadding = ROW_PADDING,
        supportingContent = {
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
                thumb = {
                    Label(
                        label = {
                            Box(
                                modifier = Modifier
                                    .defaultMinSize(minWidth = VALUE_INDICATOR_MIN_WIDTH, minHeight = VALUE_INDICATOR_MIN_HEIGHT)
                                    .background(MaterialTheme.colorScheme.inverseSurface, CircleShape)
                                    .padding(VALUE_INDICATOR_PADDING),
                                contentAlignment = Alignment.Center,
                            ) {
                                // Every value is laid out and only the current one is drawn, so the
                                // pill is always as wide as the widest value. The label is a popup,
                                // and a popup that changes size as it moves is carried over by the
                                // window with a slide that no other step gets. The slider's state
                                // description already speaks the value, so the pill says nothing.
                                values.forEach { v ->
                                    Text(
                                        v,
                                        style = MaterialTheme.typography.labelLarge.withTabularFigures(),
                                        color = MaterialTheme.colorScheme.inverseOnSurface,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier
                                            .alpha(if (v == valueText) 1f else 0f)
                                            .clearAndSetSemantics {},
                                    )
                                }
                            }
                        },
                        interactionSource = interactions,
                    ) {
                        SliderDefaults.Thumb(interactionSource = interactions)
                    }
                },
                modifier = Modifier
                    .padding(top = CONTROL_GAP)
                    .semantics {
                        contentDescription = label
                        stateDescription = valueText
                    },
            )
        },
    ) {
        // Figures of one width keep the name still as the value changes.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, modifier = Modifier.weight(1f))
            Text(
                valueText,
                style = MaterialTheme.typography.labelSmall.withTabularFigures(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = CONTROL_GAP),
            )
        }
    }
}

/**
 * A slider's value indicator, as Material's own slider label measures it: 10dp beside the value,
 * the value indicator's 12dp above and below it, and no smaller than 28 by 32dp.
 */
private val VALUE_INDICATOR_PADDING = PaddingValues(horizontal = 10.dp, vertical = 12.dp)
private val VALUE_INDICATOR_MIN_WIDTH = 28.dp
private val VALUE_INDICATOR_MIN_HEIGHT = 32.dp
