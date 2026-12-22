@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.main

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.NavigationItemIconPosition
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarArrangement
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.ui.common.OUTER_CORNER
import io.github.lcebot.clipsync.ui.common.PAGE_SIDE
import io.github.lcebot.clipsync.ui.common.Reveal
import io.github.lcebot.clipsync.ui.common.fadeThrough
import io.github.lcebot.clipsync.ui.common.fading
import io.github.lcebot.clipsync.ui.common.readableWidth
import io.github.lcebot.clipsync.ui.common.rememberBackTransition
import io.github.lcebot.clipsync.ui.common.rememberHaptics
import io.github.lcebot.clipsync.ui.common.rememberKeyboardAway
import io.github.lcebot.clipsync.ui.common.showLatest
import io.github.lcebot.clipsync.ui.log.LogPage
import io.github.lcebot.clipsync.ui.log.TOOLBAR_CLEARANCE
import io.github.lcebot.clipsync.ui.settings.ProblemFinder
import io.github.lcebot.clipsync.ui.settings.SettingsPage
import io.github.lcebot.clipsync.ui.status.StatusChip
import io.github.lcebot.clipsync.ui.status.StatusSheet
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

enum class Tab(val label: Int, val icon: Int) {
    SETTINGS(R.string.nav_settings, R.drawable.ic_settings),
    LOG(R.string.nav_log, R.drawable.ic_log),
}

/**
 * Two pages behind a navigation bar, under one collapsing top app bar whose only action is the
 * connection status. Settings is the home page, since the app is set up once and then runs in the
 * background, so nothing floats over it. While the form differs from the file, a bar docked above
 * the navigation bar offers to revert or apply it, and the page ends above the bar rather than under
 * it, so no field is ever behind it. The Log carries its own actions in a floating toolbar.
 *
 * The pages, the bar and the snackbars all end at the top of the soft keyboard while it is up, so
 * the field being typed in scrolls into view above the keyboard and the bar rides on it.
 *
 * From a medium window on, the bar's destinations gather at its centre with icon and label side by
 * side, as Material lays them out there, and Settings with its bar keeps to a readable width.
 *
 * The pages fade through and never slide: M3 reserves lateral motion for steps in a sequence, and
 * navigation bar destinations are peers.
 */
@Composable
fun MainScreen(
    vm: MainViewModel,
    onPair: () -> Unit,
    onSetup: () -> Unit,
    onBatteryFix: () -> Unit,
    onLocalNetworkFix: () -> Unit,
    onCopy: (text: String) -> Unit,
) {
    val status by vm.status.collectAsStateWithLifecycle()
    val actionState by vm.actions.collectAsStateWithLifecycle()
    val settings = vm.settings
    // One pass per change of any field: it gates Apply and colours every field.
    val validation by remember(settings) { derivedStateOf { settings.validate() } }

    var tab by rememberSaveable { mutableStateOf(Tab.SETTINGS) }
    var sheetOpen by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val haptics = rememberHaptics()
    val motion = MaterialTheme.motionScheme
    val context = LocalContext.current

    val settingsScroll = rememberScrollState()
    val logList = rememberLazyListState()
    val dirty by remember(settings) { derivedStateOf { settings.dirty } }
    val topBar = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val keyboardAway = rememberKeyboardAway()
    val scope = rememberCoroutineScope()
    val problems = remember(settingsScroll) { ProblemFinder(settingsScroll) }
    val wide = LocalWindowInfo.current.containerDpSize.width >= MEDIUM_WINDOW

    // The buzz says no, and the field it was refused over says why.
    suspend fun refuse() {
        haptics.reject()
        keyboardAway.cancel()
        problems.showFirst()
    }

    // A newer message takes the place of the one showing rather than waiting behind it.
    LaunchedEffect(vm) {
        var showing: Job? = null
        vm.messages.collect { m ->
            showing?.cancel()
            showing = launch { snackbar.showLatest(context.getString(m.text, *m.args)) }
        }
    }

    // The Log wants every pixel, so it arrives with the bar collapsed and, with no nested scroll
    // attached below, it stays that way. Settings reopens the bar when it is at the top, since a
    // collapsed bar over content that has not scrolled reads as broken. Further down it stays as the
    // Log left it, and only a bar whose collapse was cut short by the way back finishes collapsing.
    // On the spring the bar settles on after a scroll. One that overshoots would be cut off at the end,
    // since the bar's height stays within its limits.
    val settle = topBar.snapAnimationSpec ?: motion.defaultEffectsSpec()
    LaunchedEffect(tab) {
        val bar = topBar.state
        // The limit is only known once the bar has been measured; before that it is a sentinel, and
        // animating to it would fling the bar out of existence.
        if (tab == Tab.LOG) {
            val _ = snapshotFlow { bar.heightOffsetLimit }.first { it > -Float.MAX_VALUE }
        }
        val target = when {
            tab == Tab.LOG -> bar.heightOffsetLimit
            settingsScroll.value == 0 -> 0f
            bar.heightOffset == 0f || bar.heightOffset == bar.heightOffsetLimit -> return@LaunchedEffect
            else -> bar.heightOffsetLimit
        }
        animate(bar.heightOffset, target, animationSpec = settle) { v, _ -> bar.heightOffset = v }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .then(if (tab == Tab.SETTINGS) Modifier.nestedScroll(topBar.nestedScrollConnection) else Modifier),
        // Each bar takes its own inset and nothing else consumes any, so the bars' containers run to
        // the screen edges and nothing between them is displaced.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            MediumFlexibleTopAppBar(
                title = { Text(stringResource(R.string.app_name), maxLines = 1) },
                actions = {
                    StatusChip(status, onClick = { keyboardAway.putAway { sheetOpen = true } })
                },
                scrollBehavior = topBar,
            )
        },
        bottomBar = {
            ShortNavigationBar(
                arrangement = if (wide) ShortNavigationBarArrangement.Centered else ShortNavigationBarArrangement.EqualWeight,
            ) {
                Tab.entries.forEach { t ->
                    ShortNavigationBarItem(
                        selected = tab == t,
                        onClick = {
                            if (tab != t) haptics.tap()
                            tab = t
                        },
                        icon = { Icon(painterResource(t.icon), contentDescription = null) },
                        label = { Text(stringResource(t.label)) },
                        iconPosition = if (wide) NavigationItemIconPosition.Start else NavigationItemIconPosition.Top,
                    )
                }
            }
        },
    ) { inner ->
        // Readable content steps aside from a display cutout; the surfaces behind it do not. Compose
        // resolves start and end against the layout direction, so this holds in RTL as well. Each
        // page adds its own sides and the room its last line needs to scroll clear of the actions.
        // The bottom is not the pages' to pad: they end above the bar, or the keyboard, below.
        val cutout = WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal).asPaddingValues()
        val padding = combine(inner, cutout)
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                // Back from the Log returns to Settings, the start destination, rather than leaving the
                // app. Only while it means something, so the system shows its own leaving-the-app
                // preview otherwise.
                val pages = rememberBackTransition(tab, back = if (tab == Tab.LOG) Tab.SETTINGS else null, label = "page") {
                    tab = Tab.SETTINGS
                }
                pages.AnimatedContent(transitionSpec = { fadeThrough(motion, scale = motion.slowSpatialSpec()) }) { page ->
                    when (page) {
                        Tab.SETTINGS -> SettingsPage(
                            settings = settings,
                            validation = validation,
                            battery = status.battery,
                            lanBlocked = status.lanBlocked,
                            serviceOn = actionState.switchOn,
                            serviceBusy = actionState.switchBusy,
                            onService = { on ->
                                if (!on) {
                                    haptics.toggle(false)
                                    vm.stop()
                                } else {
                                    scope.launch {
                                        if (vm.apply(start = true)) haptics.toggle(true) else refuse()
                                    }
                                }
                            },
                            scroll = settingsScroll,
                            contentPadding = padding,
                            onBatteryFix = onBatteryFix,
                            onLocalNetworkFix = onLocalNetworkFix,
                            onPair = onPair,
                            onSetup = onSetup,
                            keyboardAway = keyboardAway,
                            finder = problems,
                        )
                        Tab.LOG -> LogPage(
                            state = vm.log,
                            listState = logList,
                            contentPadding = padding,
                            onClear = {
                                haptics.tap()
                                scope.launch { vm.log.clear() }
                            },
                            onCopy = {
                                haptics.confirm()
                                onCopy(vm.log.text())
                            },
                        )
                    }
                }
                // Over the pages rather than the bar, so a message never covers Revert or Apply, and above
                // the Log's toolbar, to which it moves along when the page changes under it.
                val raised by animateDpAsState(
                    targetValue = if (tab == Tab.LOG) TOOLBAR_CLEARANCE else 0.dp,
                    animationSpec = motion.defaultSpatialSpec(),
                    label = "snackbar",
                )
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).offset { IntOffset(0, -raised.roundToPx()) })
            }
            ApplyBar(
                visible = tab == Tab.SETTINGS && dirty,
                enabled = validation.ok,
                sides = cutout,
                onRevert = {
                    haptics.tap()
                    // An address row that the revert takes away may be the one being typed in, and
                    // leaving with the focus it would cut the keyboard's slide short.
                    keyboardAway.putAway { vm.revert() }
                },
                onApply = {
                    scope.launch {
                        if (vm.apply()) {
                            haptics.confirm()
                            keyboardAway.putAway()
                        } else {
                            refuse()
                        }
                    }
                },
            )
            // The navigation bar's height, or the keyboard's while it is up, which covers the
            // navigation bar.
            Spacer(
                Modifier
                    .fillMaxWidth()
                    .windowInsetsBottomHeight(WindowInsets(bottom = inner.calculateBottomPadding()).union(WindowInsets.ime)),
            )
        }
    }

    if (sheetOpen) {
        StatusSheet(
            status = status,
            onDismiss = { sheetOpen = false },
            onCopy = onCopy,
        )
    }
}

@Composable
private fun combine(inner: PaddingValues, cutout: PaddingValues): PaddingValues {
    val dir = LocalLayoutDirection.current
    return PaddingValues(
        start = inner.calculateStartPadding(dir) + cutout.calculateStartPadding(dir),
        top = inner.calculateTopPadding(),
        end = inner.calculateEndPadding(dir) + cutout.calculateEndPadding(dir),
    )
}

/**
 * Revert and Apply, docked above the navigation bar while the form differs from the file, under a
 * label that names what the two act on. It opens and closes as a [Reveal], and the page above gives
 * up its height as it opens, so no field is ever behind it. Apply is disabled while a
 * field holds an error; Revert still works then, since putting the saved values back is one way out
 * of an error.
 *
 * Built from a Surface rather than one of Material's toolbars. A floating one lies over the content,
 * which would hide the last fields, and is a pill with no room for the label. A docked one is as wide as
 * the window and would stack a second bar on the navigation bar.
 */
@Composable
private fun ApplyBar(
    visible: Boolean,
    enabled: Boolean,
    sides: PaddingValues,
    onRevert: () -> Unit,
    onApply: () -> Unit,
) {
    val dir = LocalLayoutDirection.current
    Reveal(visible = visible) {
        Surface(
            shape = RoundedCornerShape(OUTER_CORNER),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            modifier = Modifier
                .padding(
                    start = PAGE_SIDE + sides.calculateStartPadding(dir),
                    end = PAGE_SIDE + sides.calculateEndPadding(dir),
                    top = BAR_MARGIN,
                    bottom = BAR_MARGIN,
                )
                .readableWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(BAR_BUTTON_GAP),
                modifier = Modifier.padding(BAR_PADDING),
            ) {
                Text(
                    stringResource(R.string.settings_unapplied),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onRevert, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.action_revert))
                }
                Button(
                    onClick = onApply,
                    enabled = enabled,
                    colors = fading(ButtonDefaults.buttonColors(), enabled),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(R.string.action_apply))
                }
            }
        }
    }
}

/** Where Material's medium window width begins. */
private val MEDIUM_WINDOW = 600.dp

/** The bar's distance from the page above it and from the navigation bar or keyboard below. */
private val BAR_MARGIN = 8.dp

/** Less at the end than at the start, where the buttons carry their own inner padding. */
private val BAR_PADDING = PaddingValues(start = 16.dp, top = 8.dp, end = 8.dp, bottom = 8.dp)

private val BAR_BUTTON_GAP = 8.dp
