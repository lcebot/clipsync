@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.pair

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.insert
import androidx.compose.foundation.text.input.maxLengthTrim
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.then
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.lcebot.clipsync.Mdns
import io.github.lcebot.clipsync.Pairing
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.ui.common.CONTROL_GAP
import io.github.lcebot.clipsync.ui.common.CrossfadeLabel
import io.github.lcebot.clipsync.ui.common.LINE_PADDING
import io.github.lcebot.clipsync.ui.common.LIST_TEXT_INSET
import io.github.lcebot.clipsync.ui.common.ModalSheet
import io.github.lcebot.clipsync.ui.common.PAGE_BOTTOM
import io.github.lcebot.clipsync.ui.common.PAGE_SIDE
import io.github.lcebot.clipsync.ui.common.SECTION_GAP
import io.github.lcebot.clipsync.ui.common.TonedAlertDialog
import io.github.lcebot.clipsync.ui.common.animateSize
import io.github.lcebot.clipsync.ui.common.rememberHaptics
import io.github.lcebot.clipsync.ui.common.rememberSheetCloser
import io.github.lcebot.clipsync.ui.common.segmentColors
import io.github.lcebot.clipsync.ui.common.segmentShape
import io.github.lcebot.clipsync.ui.common.showLatest
import kotlinx.coroutines.delay

/**
 * The pairing sheet, both sides of it. Shown while [PairViewModel.session] holds a session;
 * dismissing it in any way ends the session.
 *
 * A bottom sheet, like the peer sheet, so the two read as one app and predictive back comes with
 * the surface.
 */
@Composable
fun PairSheetHost(vm: PairViewModel) {
    val session by vm.session.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    // Leaving the screen ends the session: an offering window must not keep handing out the key
    // behind the home screen or a locked phone. A rotation also stops the activity, and is the one
    // stop that does not count, because the same sheet comes straight back.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (activity?.isChangingConfigurations != true) vm.dismiss()
    }
    val c = session ?: return
    // Keyed on the session so a new one starts from a fresh sheet, code field included.
    key(c) { PairSheet(c, onDismiss = vm::dismiss) }
}

@Composable
private fun PairSheet(c: PairController, onDismiss: () -> Unit) {
    val ui by c.ui.collectAsStateWithLifecycle()
    val ask by c.ask.collectAsStateWithLifecycle()
    val haptics = rememberHaptics()
    // The session ends once the sheet has slid away, whether a button or a dismissal closed it.
    val closer = rememberSheetCloser(onDismiss)
    // The sheet's own snackbar: it is a window over the page, so the page's would show under it.
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    LaunchedEffect(c) { c.takeNotice()?.let { snackbar.showLatest(context.getString(it)) } }

    PairOutcomeHaptics(ui)

    ModalSheet(closer) {
        Box(Modifier.fillMaxWidth()) {
            PairContent(
                ui = ui,
                onClose = closer::close,
                onBrowse = c::browse,
                onPick = c::pick,
                onConnect = c::connect,
            )
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        }
    }

    ask?.let { a ->
        // The device's own name and kind are the whole content: knowing the code got the caller
        // this far, and the one question a person can still answer is whether it is a known device.
        TonedAlertDialog(
            onDismissRequest = { c.answer(a, yes = false) },
            icon = R.drawable.ic_pair,
            title = { Text(stringResource(R.string.pair_ask_give_title, a.device)) },
            text = { Text(stringResource(R.string.pair_ask_detail, a.device, a.type)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        haptics.tap()
                        c.answer(a, yes = true)
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.pair_ask_yes)) }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        haptics.tap()
                        c.answer(a, yes = false)
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.pair_ask_refuse)) }
            },
        )
    }
}

/**
 * Feedback for the outcomes nobody pressed a button for: a device taking the key confirms, as does
 * a finished join, while a wrong code, an empty search or a window that closed with nobody joined
 * rejects. A window that closes after handing out the key has already confirmed each device, so its
 * end is quiet.
 */
@Composable
private fun PairOutcomeHaptics(ui: PairUi) {
    val haptics = rememberHaptics()
    val before = remember { Held<PairUi>() }
    LaunchedEffect(ui) {
        val previous = before.value
        before.value = ui
        if (previous == null) return@LaunchedEffect
        when (ui) {
            is PairUi.Offering -> if (ui.given.size > ((previous as? PairUi.Offering)?.given?.size ?: 0)) haptics.confirm()
            is PairUi.EnteringCode -> if (ui.error != null) haptics.reject()
            is PairUi.NoneFound -> haptics.reject()
            is PairUi.Finished -> when {
                !ui.offering -> haptics.confirm()
                (previous as? PairUi.Offering)?.given.isNullOrEmpty() -> haptics.reject()
                else -> Unit
            }
            else -> Unit
        }
    }
}

@Composable
private fun PairContent(
    ui: PairUi,
    onClose: () -> Unit,
    onBrowse: () -> Unit,
    onPick: (Mdns.Instance) -> Unit,
    onConnect: (Mdns.Instance, String) -> Unit,
) {
    val haptics = rememberHaptics()
    val codeField = rememberTextFieldState()
    val entering = ui as? PairUi.EnteringCode
    val act: (Action) -> Unit = { a ->
        haptics.tap()
        when (a) {
            Action.CANCEL, Action.DONE, Action.CLOSE -> onClose()
            Action.SEARCH_AGAIN -> onBrowse()
            Action.CONNECT -> if (entering != null) onConnect(entering.device, codeField.text.toString())
        }
    }
    val action = action(ui)

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = PAGE_SIDE, end = PAGE_SIDE, bottom = PAGE_BOTTOM),
    ) {
        // Ending the session is about the whole sheet, so its button sits beside the sheet's title,
        // inside the same insets, while the actions that move the conversation on follow the content
        // they act on. The row keeps a button's height with or without one, so the title does not
        // shift when the button comes or goes.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = LIST_TEXT_INSET, end = LIST_TEXT_INSET, bottom = SECTION_GAP)
                .heightIn(min = ButtonDefaults.MinHeight),
        ) {
            Text(
                text = stringResource(if (ui.offering) R.string.pair_offer_title else R.string.pair_join_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
            // One button changing its label and weight, Cancel becoming Done once a device has the
            // key, rather than one button leaving and another arriving in its place.
            CrossfadeLabel(
                targetState = action?.takeIf { it.closes },
                alignment = Alignment.CenterEnd,
                label = "pair-close",
                modifier = Modifier.padding(start = CONTROL_GAP),
            ) { a ->
                if (a != null) ActionButton(a, act)
            }
        }
        // Two lines reserved: this line carries several strings over the sheet's life, of different
        // lengths, and without the reservation the sheet would grow and shrink by a line each time
        // one replaces another. A reservation, not a cap: anything longer still wraps.
        CrossfadeLabel(
            targetState = body(ui),
            alignment = Alignment.TopStart,
            label = "pair-body",
            modifier = Modifier.fillMaxWidth().padding(horizontal = LIST_TEXT_INSET),
        ) { text ->
            // SectionNote's look, with the two lines reserved.
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                minLines = 2,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Part(visible = ui is PairUi.Opening || ui is PairUi.Offering) {
            Code(ui as? PairUi.Offering)
        }

        val progress = progressText(ui)
        Part(visible = progress != null) {
            val shown = latest(progress).orEmpty()
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = LIST_TEXT_INSET, end = LIST_TEXT_INSET, top = SECTION_GAP),
            ) {
                // M3 Expressive's own waiting shape. Indeterminate because nothing here knows how
                // long a multicast answer or a derivation takes.
                LoadingIndicator()
                CrossfadeLabel(
                    targetState = shown,
                    alignment = Alignment.CenterStart,
                    label = "pair-progress",
                    modifier = Modifier.padding(start = CONTROL_GAP).weight(1f),
                ) { text ->
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        val given = (ui as? PairUi.Offering)?.given.orEmpty()
        Part(visible = given.isNotEmpty()) {
            Given(latest(given.ifEmpty { null }).orEmpty())
        }

        val devices = (ui as? PairUi.Picking)?.devices
        Part(visible = devices != null) {
            // One group: the devices found are peers of one choice.
            val shown = latest(devices).orEmpty()
            Column(
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                modifier = Modifier.padding(top = SECTION_GAP),
            ) {
                shown.forEachIndexed { i, device ->
                    SegmentedListItem(
                        onClick = {
                            haptics.tap()
                            onPick(device)
                        },
                        shapes = ListItemDefaults.shapes(shape = segmentShape(i, shown.size)),
                        colors = segmentColors(),
                        contentPadding = LINE_PADDING,
                        verticalAlignment = Alignment.CenterVertically,
                        leadingContent = { Icon(painterResource(R.drawable.ic_pair), contentDescription = null) },
                        content = { Text(device.name) },
                    )
                }
            }
        }

        val checking = ui as? PairUi.Checking
        // A code typed for one device means nothing to another.
        val codeDevice = entering?.device ?: checking?.device
        LaunchedEffect(codeDevice) { if (codeDevice != null) codeField.clearText() }
        Part(visible = codeDevice != null) {
            val focus = remember { FocusRequester() }
            val keyboard = LocalSoftwareKeyboardController.current
            LaunchedEffect(codeDevice) {
                if (codeDevice != null) {
                    focus.requestFocus()
                    keyboard?.show()
                }
            }
            TextField(
                state = codeField,
                shape = TextFieldDefaults.roundedShape,
                colors = TextFieldDefaults.tonalColors(),
                label = { Text(stringResource(R.string.pair_code_hint)) },
                readOnly = checking != null,
                isError = entering?.error != null,
                // Always present, so the line is reserved once: a wrong code then adds a message
                // instead of a message and a row of height, while the user is watching for a verdict.
                supportingText = { Text(entering?.error.orEmpty()) },
                inputTransformation = CodeInput,
                outputTransformation = CodeGrouping,
                // A digits keyboard: the code is not a secret from the person holding the phone.
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                onKeyboardAction = { if (entering != null) onConnect(entering.device, codeField.text.toString()) },
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace, letterSpacing = 0.2.em),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = SECTION_GAP)
                    .focusRequester(focus),
            )
        }

        val onward = action?.takeUnless { it.closes }
        Part(visible = onward != null) {
            val shown = latest(onward)
            Row(
                horizontalArrangement = Arrangement.End,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = SECTION_GAP),
            ) {
                // One button changing its label as the conversation moves on, rather than one
                // button leaving and another arriving in its place.
                CrossfadeLabel(targetState = shown, alignment = Alignment.CenterEnd, label = "pair-action") { a ->
                    if (a != null) ActionButton(a, act)
                }
            }
        }
    }
}

/**
 * Cancel leaves before anything came of the window and is the quiet button; everything else
 * finishes or moves the conversation on.
 */
@Composable
private fun ActionButton(action: Action, onClick: (Action) -> Unit) {
    val label = stringResource(action.label)
    if (action == Action.CANCEL) {
        FilledTonalButton(onClick = { onClick(action) }, shapes = ButtonDefaults.shapes()) { Text(label) }
    } else {
        Button(onClick = { onClick(action) }, shapes = ButtonDefaults.shapes()) { Text(label) }
    }
}

/**
 * The code, grouped "123 456 789" for reading aloud and typing on another phone; only the nine
 * digits are ever compared or derived from.
 *
 * Before the code exists this shows a placeholder of the same eleven characters in the outline
 * colour, so the sheet measures itself with this line from the start and does not grow when the
 * real code arrives; the digits fade in where the placeholder was and the colour follows. Eleven
 * monospace characters in headlineLarge, without tracking, fit a narrow phone inside the sheet's
 * sides, and it is still display type that follows the font scale.
 */
@Composable
private fun Code(offering: PairUi.Offering?) {
    val text = offering?.let { Pairing.grouped(it.code) } ?: stringResource(R.string.pair_code_placeholder)
    val motion = MaterialTheme.motionScheme
    val color by animateColorAsState(
        if (offering != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        motion.defaultEffectsSpec(),
        label = "pair-code-color",
    )
    CrossfadeLabel(
        targetState = text,
        fade = motion.defaultEffectsSpec(),
        label = "pair-code",
        modifier = Modifier.fillMaxWidth().padding(top = SECTION_GAP),
    ) { shown ->
        Text(
            text = shown,
            style = MaterialTheme.typography.headlineLargeEmphasized.copy(fontFamily = FontFamily.Monospace, letterSpacing = 0.sp),
            color = color,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * One line per device that took the key. A new line fades in while the list grows to make room for
 * it, clipped so it never shows below the list before the list has reached it.
 */
@Composable
private fun Given(devices: List<String>) {
    val motion = MaterialTheme.motionScheme
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = LIST_TEXT_INSET, end = LIST_TEXT_INSET, top = SECTION_GAP)
            .clipToBounds()
            .animateSize(motion.defaultSpatialSpec(), Alignment.TopStart),
    ) {
        devices.forEachIndexed { i, device ->
            key(i, device) {
                val appear = remember { MutableTransitionState(false).apply { targetState = true } }
                AnimatedVisibility(visibleState = appear, enter = fadeIn(motion.slowEffectsSpec())) {
                    Text(
                        text = stringResource(R.string.pair_offer_gave, device),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

/**
 * Each optional part fades and folds in place, so the sheet reads as one surface changing. The
 * fade that comes with the fold runs on the slow effects spring, close in pace to the fold, so the
 * part does not appear in full before it has room; a leaving part fades on the fast one, so it is
 * gone before the part replacing it is seen.
 */
@Composable
private fun Part(visible: Boolean, content: @Composable () -> Unit) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(motion.slowEffectsSpec()) + expandVertically(motion.defaultSpatialSpec()),
        exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(motion.defaultSpatialSpec()),
    ) {
        content()
    }
}

/** A value held through the moments it goes away, so a part leaving keeps what it showed. */
private class Held<T : Any> {
    var value: T? = null
}

/** [value], or the last value it had while it is null. */
@Composable
private fun <T : Any> latest(value: T?): T? {
    val held = remember { Held<T>() }
    if (value != null) held.value = value
    return held.value
}

@Composable
private fun body(ui: PairUi): String = when (ui) {
    is PairUi.Opening, is PairUi.Offering -> stringResource(R.string.pair_offer_hint)
    is PairUi.Browsing -> stringResource(R.string.pair_join_body)
    is PairUi.NoneFound -> stringResource(R.string.pair_none_found)
    is PairUi.Picking -> stringResource(R.string.pair_pick)
    is PairUi.EnteringCode -> stringResource(R.string.pair_enter_code, ui.device.name)
    is PairUi.Checking -> stringResource(R.string.pair_enter_code, ui.device.name)
    is PairUi.Finished -> ui.message
}

/** The one line beside the loading indicator, or null when nothing is being waited on. */
@Composable
private fun progressText(ui: PairUi): String? = when (ui) {
    is PairUi.Opening -> stringResource(R.string.pair_opening)
    is PairUi.Offering -> stringResource(R.string.pair_waiting_for, secondsLeft(ui.closesAt))
    is PairUi.Browsing -> stringResource(R.string.pair_searching)
    is PairUi.Checking -> stringResource(if (ui.connecting) R.string.pair_connecting else R.string.pair_checking)
    else -> null
}

/**
 * Whole seconds until [closesAt], rounded up, and redrawn exactly when the displayed number
 * changes rather than on a fixed beat that would drift against it.
 */
@Composable
private fun secondsLeft(closesAt: Long): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(closesAt) {
        while (true) {
            now = System.currentTimeMillis()
            val left = (closesAt - now).coerceAtLeast(0)
            val secs = (left + 999) / 1000
            if (secs <= 0) break
            delay(left - (secs - 1) * 1000)
        }
    }
    return (((closesAt - now).coerceAtLeast(0)) + 999) / 1000
}

/** [closes] marks the actions that end the session, which sit beside the title. */
private enum class Action(val label: Int, val closes: Boolean) {
    CANCEL(R.string.pair_cancel, closes = true),
    DONE(R.string.pair_done, closes = true),
    CLOSE(R.string.pair_close, closes = true),
    SEARCH_AGAIN(R.string.pair_search_again, closes = false),
    CONNECT(R.string.pair_connect, closes = false),
}

private fun action(ui: PairUi): Action? = when (ui) {
    is PairUi.Opening -> Action.CANCEL
    is PairUi.Offering -> if (ui.given.isEmpty()) Action.CANCEL else Action.DONE
    is PairUi.NoneFound -> Action.SEARCH_AGAIN
    is PairUi.EnteringCode -> Action.CONNECT
    is PairUi.Finished -> Action.CLOSE
    is PairUi.Browsing, is PairUi.Picking, is PairUi.Checking -> null
}

/**
 * Digits only, at most eleven. The other device shows the code grouped, so eleven is the bound of
 * what a person copies down, not the definition of the code; the controller requires exactly nine
 * digits. Filtering here is a convenience; the controller strips again before deriving anything.
 * Trimmed rather than rejected, so an over-long paste keeps its first digits instead of vanishing.
 */
private val CodeInput: InputTransformation = DigitsOnly.then(InputTransformation.maxLengthTrim(Pairing.CODE_DIGITS + 2))

private object DigitsOnly : InputTransformation {
    override fun TextFieldBuffer.transformInput() {
        val digits = asCharSequence().filter { it in '0'..'9' }
        if (digits.length != length) replace(0, length, digits)
    }
}

/** Shows typed digits in the same three groups the other screen uses, without storing the spaces. */
private object CodeGrouping : OutputTransformation {
    override fun TextFieldBuffer.transformOutput() {
        if (length > 6) insert(6, " ")
        if (length > 3) insert(3, " ")
    }
}
