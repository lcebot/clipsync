@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.settings

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.config.ConfigProblem
import io.github.lcebot.clipsync.security.Crypto
import io.github.lcebot.clipsync.ui.common.ContentRow
import io.github.lcebot.clipsync.ui.common.KeyboardAway
import io.github.lcebot.clipsync.ui.common.LIST_TEXT_INSET
import io.github.lcebot.clipsync.ui.common.PAGE_BOTTOM
import io.github.lcebot.clipsync.ui.common.PAGE_SIDE
import io.github.lcebot.clipsync.ui.common.PAGE_TOP
import io.github.lcebot.clipsync.ui.common.PAIR_ICON
import io.github.lcebot.clipsync.ui.common.ROW_PADDING
import io.github.lcebot.clipsync.ui.common.Reveal
import io.github.lcebot.clipsync.ui.common.SECTION_GAP
import io.github.lcebot.clipsync.ui.common.SECTION_TOP
import io.github.lcebot.clipsync.ui.common.SETUP_ICON
import io.github.lcebot.clipsync.ui.common.Section
import io.github.lcebot.clipsync.ui.common.SwitchRow
import io.github.lcebot.clipsync.ui.common.TonedAlertDialog
import io.github.lcebot.clipsync.ui.common.readableWidth
import io.github.lcebot.clipsync.ui.common.rememberHaptics
import io.github.lcebot.clipsync.ui.common.segmentShape
import io.github.lcebot.clipsync.ui.status.StatusUi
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
                    PathField(state = settings.path, name = name, problem = error?.let { e -> problemText(e) })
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
