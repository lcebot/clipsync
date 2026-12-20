@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.main

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animate
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.unit.IntSize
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
 * background. The floating actions are a different pair per page.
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
    onCopy: (text: String, message: Int) -> Unit,
) {
    val status by vm.status.collectAsStateWithLifecycle()
    val actionState by vm.actions.collectAsStateWithLifecycle()
    val settings = vm.settings
    // One pass per change of any field: it gates Apply, colours every field and opens the
    // own-addresses group when it holds an error.
    val validation by remember(settings) { derivedStateOf { settings.validate() } }

    var tab by rememberSaveable { mutableStateOf(Tab.SETTINGS) }
    var sheetOpen by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val haptics = rememberHaptics()
    val motion = MaterialTheme.motionScheme
    val context = LocalContext.current

    val settingsScroll = rememberScrollState()
    val logList = rememberLazyListState()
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
            ActionBar(
                tab = tab,
                actions = actionState.settingsActions(validation.ok),
                expanded = fabs.expanded || !(if (tab == Tab.SETTINGS) settingsScroll.canScrollBackward else logList.canScrollBackward),
                onApply = {
                    haptics.tap()
                    vm.apply()
                },
                onStop = {
                    haptics.tap()
                    vm.stop()
                },
                onCopyLog = {
                    haptics.confirm()
                    onCopy(vm.log.text(), R.string.snack_log_copied)
                },
                onClearLog = {
                    haptics.tap()
                    vm.log.clear()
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
                )
            }
        }
    }

    if (sheetOpen) {
        StatusSheet(
            status = status,
            onDismiss = { sheetOpen = false },
            onCopy = { onCopy(it, R.string.snack_copied) },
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
 * The page's two actions, side by side and both labelled: on Settings, Start alone while the
 * service is stopped, Stop and Apply while it runs; on Log, Clear and Copy. Deliberately not a FAB
 * menu, a floating toolbar or a split button: each of those hides one of two peer actions behind a
 * press or a collapse, and both of these must be reachable at a glance. They shrink to their icons
 * while the page scrolls down and extend again on the way up or at the top.
 *
 * The pair swaps as one when the page changes, small parts on the fast springs, and the box around
 * it resizes on the same spring the pair scales on, unclipped so the shadows are not cut off.
 */
@Composable
private fun ActionBar(
    tab: Tab,
    actions: SettingsActions,
    expanded: Boolean,
    onApply: () -> Unit,
    onStop: () -> Unit,
    onCopyLog: () -> Unit,
    onClearLog: () -> Unit,
) {
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = tab,
        transitionSpec = {
            (fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = ACTIONS_SCALE)) togetherWith
                (fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = ACTIONS_SCALE)) using
                SizeTransform(clip = false) { _, _ -> motion.fastSpatialSpec<IntSize>() }
        },
        contentAlignment = Alignment.BottomEnd,
        label = "actions",
    ) { page ->
        Row(verticalAlignment = Alignment.Bottom) {
            when (page) {
                Tab.SETTINGS -> {
                    StopSlot(visible = actions.showStop) {
                        ActionFab(R.string.action_stop, R.drawable.ic_stop, primary = false, actions.stopEnabled, expanded, onStop)
                    }
                    val start = actions.primary == SettingsActions.Primary.START
                    ActionFab(
                        text = if (start) R.string.action_start else R.string.action_apply,
                        icon = if (start) R.drawable.ic_play else R.drawable.ic_restart,
                        primary = true,
                        enabled = actions.primaryEnabled,
                        expanded = expanded,
                        onClick = onApply,
                    )
                }
                Tab.LOG -> {
                    ActionFab(R.string.log_clear, R.drawable.ic_clear, primary = false, enabled = true, expanded, onClearLog)
                    Spacer(Modifier.width(ACTION_GAP))
                    ActionFab(R.string.log_copy, R.drawable.ic_copy, primary = true, enabled = true, expanded, onCopyLog)
                }
            }
        }
    }
}

/**
 * The Stop button and the gap after it, coming and going as one, so the gap never lingers beside
 * Apply once Stop has gone: growing from the end beside Apply and fading and scaling in place, on
 * the fast springs as a small part of the page. Unclipped, so its shadow and press shape are whole
 * while it grows.
 */
@Composable
private fun StopSlot(visible: Boolean, content: @Composable () -> Unit) {
    val motion = MaterialTheme.motionScheme
    val effects = motion.fastEffectsSpec<Float>()
    val spatial = motion.fastSpatialSpec<Float>()
    val resize = motion.fastSpatialSpec<IntSize>()
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(effects) + scaleIn(spatial) + expandHorizontally(resize, expandFrom = Alignment.End, clip = false),
        exit = fadeOut(effects) + scaleOut(spatial) + shrinkHorizontally(resize, shrinkTowards = Alignment.End, clip = false),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            content()
            Spacer(Modifier.width(ACTION_GAP))
        }
    }
}

/**
 * An extended FAB that can be disabled, which the component itself cannot: a pressed Stop or Start
 * waits greyed out for the service to arrive. M3's disabled treatment (onSurface at 12 % and 38 %),
 * no elevation, no click, and announced as disabled. The colours cross over on the fast effects
 * spring, so the wait reads as the button settling rather than blinking.
 */
@Composable
private fun ActionFab(text: Int, icon: Int, primary: Boolean, enabled: Boolean, expanded: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val fade = MaterialTheme.motionScheme.fastEffectsSpec<Color>()
    val container by animateColorAsState(
        when {
            !enabled -> colors.onSurface.copy(alpha = 0.12f)
            primary -> colors.primaryContainer
            else -> colors.surfaceContainerHigh
        },
        fade,
        label = "fab-container",
    )
    val content by animateColorAsState(
        when {
            !enabled -> colors.onSurface.copy(alpha = 0.38f)
            primary -> colors.onPrimaryContainer
            else -> colors.onSurface
        },
        fade,
        label = "fab-content",
    )
    ExtendedFloatingActionButton(
        onClick = { if (enabled) onClick() },
        expanded = expanded,
        icon = { Icon(painterResource(icon), contentDescription = null) },
        text = { Text(stringResource(text)) },
        containerColor = container,
        contentColor = content,
        elevation = if (enabled) FloatingActionButtonDefaults.elevation() else FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp),
        modifier = Modifier.semantics { if (!enabled) disabled() },
    )
}

/**
 * Whether the floating actions show their labels, decided with hysteresis: they shrink after the
 * page has travelled [thresholdPx] downwards and extend after the same distance upwards. Reacting to
 * every scroll event makes a slow drag, which alternates tiny moves in both directions, flicker the
 * pair between the two widths.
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

/** The gap between the two actions of the pair. */
private val ACTION_GAP = 12.dp

/** How small the pair is as it scales in or away while the page changes. */
private const val ACTIONS_SCALE = 0.6f
