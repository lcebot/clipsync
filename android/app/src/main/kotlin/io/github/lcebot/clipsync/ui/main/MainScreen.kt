@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.main

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animate
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.ui.common.fadeThrough
import io.github.lcebot.clipsync.ui.common.rememberHaptics
import io.github.lcebot.clipsync.ui.common.showLatest
import io.github.lcebot.clipsync.ui.log.LogPage
import io.github.lcebot.clipsync.ui.settings.SettingsPage
import io.github.lcebot.clipsync.ui.status.StatusChip
import io.github.lcebot.clipsync.ui.status.StatusSheet
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.sign

enum class Tab(val label: Int, val icon: Int) {
    SETTINGS(R.string.nav_settings, R.drawable.ic_settings),
    LOG(R.string.nav_log, R.drawable.ic_log),
}

/**
 * Two pages behind a navigation bar, under one collapsing top app bar whose only action is the
 * connection status. Settings is the home page, since the app is set up once and then runs in the
 * background, so nothing floats over it until there is something to apply. The Log carries its own
 * actions in a floating toolbar.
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
    val fabThreshold = with(LocalDensity.current) { FAB_SCROLL_THRESHOLD.toPx() }
    val fabs = remember(fabThreshold) { FabExpansion(fabThreshold) }

    // A newer message takes the place of the one showing rather than waiting behind it.
    LaunchedEffect(vm) {
        var showing: Job? = null
        vm.messages.collect { m ->
            showing?.cancel()
            showing = launch { snackbar.showLatest(context.getString(m.text, *m.args)) }
        }
    }

    // Back from the Log returns to Settings, the start destination, rather than leaving the app.
    // Only while it means something, so the system shows its own leaving-the-app preview otherwise.
    BackHandler(enabled = tab == Tab.LOG) {
        tab = Tab.SETTINGS
    }

    // The Log wants every pixel, so it arrives with the bar collapsed and, with no nested scroll
    // attached below, it stays that way. Settings reopens the bar when it is at the top, since a
    // collapsed bar over content that has not scrolled reads as broken.
    LaunchedEffect(tab) {
        fabs.reset()
        val bar = topBar.state
        // The limit is only known once the bar has been measured; before that it is a sentinel, and
        // animating to it would fling the bar out of existence.
        if (tab == Tab.LOG) {
            val _ = snapshotFlow { bar.heightOffsetLimit }.first { it > -Float.MAX_VALUE }
        }
        val target = when {
            tab == Tab.LOG -> bar.heightOffsetLimit
            settingsScroll.value == 0 -> 0f
            else -> return@LaunchedEffect
        }
        animate(bar.heightOffset, target, animationSpec = motion.defaultSpatialSpec()) { v, _ -> bar.heightOffset = v }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(fabs)
            .then(if (tab == Tab.SETTINGS) Modifier.nestedScroll(topBar.nestedScrollConnection) else Modifier),
        // Each bar takes its own inset and nothing else consumes any, so the bars' containers run to
        // the screen edges and nothing between them is displaced.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            MediumFlexibleTopAppBar(
                title = { Text(stringResource(R.string.app_name), maxLines = 1) },
                actions = {
                    StatusChip(status, onClick = { sheetOpen = true })
                },
                scrollBehavior = topBar,
            )
        },
        bottomBar = {
            ShortNavigationBar {
                Tab.entries.forEach { t ->
                    ShortNavigationBarItem(
                        selected = tab == t,
                        onClick = {
                            if (tab != t) haptics.tap()
                            tab = t
                        },
                        icon = { Icon(painterResource(t.icon), contentDescription = null) },
                        label = { Text(stringResource(t.label)) },
                    )
                }
            }
        },
        floatingActionButton = {
            ApplyFab(
                visible = tab == Tab.SETTINGS && dirty,
                enabled = validation.ok,
                expanded = fabs.expanded || !settingsScroll.canScrollBackward,
                onClick = {
                    if (vm.apply()) haptics.confirm() else haptics.reject()
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { inner ->
        // Readable content steps aside from a display cutout; the surfaces behind it do not. Compose
        // resolves start and end against the layout direction, so this holds in RTL as well. Each
        // page adds its own sides and the room its last line needs to scroll clear of the actions.
        val cutout = WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal).asPaddingValues()
        val padding = combine(inner, cutout)
        AnimatedContent(
            targetState = tab,
            transitionSpec = { fadeThrough(motion) },
            label = "page",
        ) { page ->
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
                        } else if (vm.apply(start = true)) {
                            haptics.toggle(true)
                        } else {
                            haptics.reject()
                        }
                    },
                    scroll = settingsScroll,
                    contentPadding = padding,
                    onBatteryFix = onBatteryFix,
                    onLocalNetworkFix = onLocalNetworkFix,
                    onPair = onPair,
                    onSetup = onSetup,
                )
                Tab.LOG -> LogPage(
                    state = vm.log,
                    listState = logList,
                    contentPadding = padding,
                    onClear = {
                        haptics.tap()
                        vm.log.clear()
                    },
                    onCopy = {
                        haptics.confirm()
                        onCopy(vm.log.text())
                    },
                )
            }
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
        bottom = inner.calculateBottomPadding(),
    )
}

/**
 * Apply, while the form differs from the file. It arrives and leaves on the fast springs as a small
 * part of the page, unclipped so its shadow is whole, and shrinks to its icon while the page scrolls
 * down. Disabled while a field holds an error, with M3's disabled treatment (onSurface at 12 % and
 * 38 %), no elevation, no click, and announced as disabled; the colours cross over on the fast
 * effects spring, so fixing the last error reads as the button settling rather than blinking.
 */
@Composable
private fun ApplyFab(visible: Boolean, enabled: Boolean, expanded: Boolean, onClick: () -> Unit) {
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val fade = motion.fastEffectsSpec<Color>()
    val container by animateColorAsState(
        if (enabled) colors.primaryContainer else colors.onSurface.copy(alpha = 0.12f), fade, label = "fab-container",
    )
    val content by animateColorAsState(
        if (enabled) colors.onPrimaryContainer else colors.onSurface.copy(alpha = 0.38f), fade, label = "fab-content",
    )
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = FAB_SCALE),
        exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = FAB_SCALE),
    ) {
        ExtendedFloatingActionButton(
            onClick = { if (enabled) onClick() },
            expanded = expanded,
            icon = { Icon(painterResource(R.drawable.ic_check), contentDescription = null) },
            text = { Text(stringResource(R.string.action_apply)) },
            containerColor = container,
            contentColor = content,
            elevation = if (enabled) FloatingActionButtonDefaults.elevation() else FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp),
            modifier = Modifier.semantics { if (!enabled) disabled() },
        )
    }
}

/**
 * Whether Apply shows its label, decided with hysteresis: it shrinks after the page has travelled
 * [thresholdPx] downwards and extends after the same distance upwards. Reacting to every scroll
 * event makes a slow drag, which alternates tiny moves in both directions, flicker the button between
 * the two widths.
 */
@Stable
private class FabExpansion(private val thresholdPx: Float) : NestedScrollConnection {
    var expanded by mutableStateOf(true)
        private set

    /** Distance travelled in the current direction; its sign is the direction. */
    private var travel = 0f

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        val dy = available.y
        if (dy == 0f) return Offset.Zero
        if (sign(dy) != sign(travel)) travel = 0f
        travel += dy
        // A negative delta moves the content up, which is scrolling towards the end of the page.
        if (travel <= -thresholdPx) expanded = false
        else if (travel >= thresholdPx) expanded = true
        return Offset.Zero
    }

    fun reset() {
        travel = 0f
        expanded = true
    }
}

private val FAB_SCROLL_THRESHOLD = 48.dp

/** How small Apply is as it scales in or away. */
private const val FAB_SCALE = 0.6f
