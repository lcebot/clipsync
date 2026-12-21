@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.welcome

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.ui.common.PAGE_BOTTOM
import io.github.lcebot.clipsync.ui.common.PAGE_SIDE
import io.github.lcebot.clipsync.ui.common.PAGE_TOP
import io.github.lcebot.clipsync.ui.common.SECTION_GAP
import io.github.lcebot.clipsync.ui.common.SECTION_TOP
import io.github.lcebot.clipsync.ui.common.rememberHaptics
import io.github.lcebot.clipsync.ui.common.sharedAxisX
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Setting up ClipSync, as a screen rather than a dialog: a dialog's padding is not symmetric and
 * everything inside inherits that, while here the page side ([PAGE_SIDE]) is the only horizontal
 * measurement on both pages, so text and buttons share one edge.
 */
@Composable
fun WelcomeScreen(
    onJoin: () -> Unit,
    onGenerate: () -> Unit,
    onManual: () -> Unit,
) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    // The entrance plays once per visit, not again after a rotation.
    var entered by rememberSaveable { mutableStateOf(false) }
    val haptics = rememberHaptics()
    val motion = MaterialTheme.motionScheme

    // Only the second page consumes back. On the first, back is the system's, so its predictive
    // animation shows the user where they are going.
    BackHandler(enabled = page == 1) {
        haptics.tap()
        page = 0
    }

    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = page,
            // Shared X axis: the two pages are steps in a sequence, which is what lateral motion means.
            transitionSpec = { sharedAxisX(targetState > initialState, motion) },
            label = "welcome page",
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
        ) { p ->
            if (p == 0) {
                IntroPage(animateEntrance = !entered, onEntered = { entered = true }) {
                    haptics.tap()
                    page = 1
                }
            } else {
                ChoosePage(
                    onJoin = { haptics.tap(); onJoin() },
                    onGenerate = { haptics.tap(); onGenerate() },
                    onManual = { haptics.tap(); onManual() },
                )
            }
        }
    }
}

@Composable
private fun IntroPage(animateEntrance: Boolean, onEntered: () -> Unit, onNext: () -> Unit) {
    val rise = rememberRise(count = 4, animate = animateEntrance, onDone = onEntered)
    WelcomePage(
        title = stringResource(R.string.welcome_title),
        body = stringResource(R.string.welcome_summary),
        // The hero grows as well as rises, about its own centre, which is why the illustration
        // takes the entrance itself rather than the whole width of its area.
        entrance = { i -> rise.modifier(i, scaleFrom = if (i == 0) HERO_SCALE else 1f) },
        illustration = { modifier ->
            // The hero, in a tonal container, because a bare glyph on a surface reads as an icon
            // that lost its button. One of M3 Expressive's own shapes rather than a circle: this is
            // the first thing a new install shows and the one place the app can afford a bit of
            // character. The launcher glyph, because it should look like what the user just tapped.
            // It fills the container: the adaptive-icon canvas already keeps the glyph in its middle
            // 48 of 108 units, so any size picked here would be fighting that margin.
            val heroShape = MaterialShapes.Cookie9Sided.toShape()
            Box(
                modifier
                    .size(ILLUSTRATION_HEIGHT)
                    .background(MaterialTheme.colorScheme.primaryContainer, heroShape),
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_launcher_foreground),
                    contentDescription = null,
                    colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onPrimaryContainer),
                    modifier = Modifier.fillMaxSize(),
                )
            }
        },
    ) {
        Button(
            onClick = onNext,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.fillMaxWidth().heightIn(min = BIG_BUTTON),
        ) {
            Text(stringResource(R.string.welcome_next), style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun ChoosePage(onJoin: () -> Unit, onGenerate: () -> Unit, onManual: () -> Unit) {
    WelcomePage(
        title = stringResource(R.string.welcome_choose_title),
        body = stringResource(R.string.welcome_choose_body),
        // What happens to the key from here on, under how to get one: rotation is on unless the
        // user turns it off, so they hear of it before it first happens.
        notes = listOf(stringResource(R.string.settings_psk_rotate_body), stringResource(R.string.welcome_rotate_default)),
        illustration = { modifier -> Art(modifier) },
    ) {
        // Filled, then tonal, then text: the emphasis ladder IS the recommendation. Taking the key
        // from a device that has it is what almost everyone should do, making one is what the first
        // device does once, and typing 64 hex characters is what pairing exists to avoid.
        Button(onClick = onJoin, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth().heightIn(min = BIG_BUTTON)) {
            Text(stringResource(R.string.first_run_join_existing), style = MaterialTheme.typography.titleMedium)
        }
        FilledTonalButton(
            onClick = onGenerate,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.padding(top = SECTION_GAP).fillMaxWidth().heightIn(min = BIG_BUTTON),
        ) {
            Text(stringResource(R.string.first_run_first_device), style = MaterialTheme.typography.titleMedium)
        }
        TextButton(onClick = onManual, shapes = ButtonDefaults.shapes(), modifier = Modifier.padding(top = 4.dp).fillMaxWidth()) {
            Text(stringResource(R.string.first_run_manual))
        }
    }
}

/**
 * The one layout both pages share: the illustration in an area of fixed height, then the title and
 * body, all on the page's start edge and together centred in the room above the buttons, which rest
 * on the bottom edge however many there are. Centred, the page has a middle to look at on a tall
 * screen, rather than a top half left empty over a stack piled on the buttons, and the buttons stay
 * where a phone held in one hand reaches.
 *
 * The text scrolls between the two when a short or landscape window cannot fit it, rather than
 * pushing the buttons off screen, since the buttons are the only way forward.
 *
 * [notes] follow the body in smaller type, as what to know rather than what to do.
 *
 * [entrance] gives each part its share of the staggered entrance, in reading order: the
 * illustration (0), the title (1), the body and its notes (2) and the buttons (3). The illustration applies its
 * modifier to its own drawing, so anything that scales does so about itself.
 */
@Composable
private fun WelcomePage(
    title: String,
    body: String,
    notes: List<String> = emptyList(),
    illustration: @Composable (Modifier) -> Unit,
    entrance: (Int) -> Modifier = { Modifier },
    buttons: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(start = PAGE_SIDE, end = PAGE_SIDE, top = PAGE_TOP, bottom = PAGE_BOTTOM)) {
        // At least as tall as the room above the buttons, so the text can be centred in it; taller
        // only when it has to scroll.
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    Modifier.padding(top = SECTION_TOP).fillMaxWidth().height(ILLUSTRATION_HEIGHT),
                    contentAlignment = Alignment.BottomStart,
                ) {
                    illustration(entrance(0))
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.displaySmallEmphasized,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = HERO_GAP).fillMaxWidth().then(entrance(1)),
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = SECTION_GAP).fillMaxWidth().then(entrance(2)),
                )
                for (note in notes) {
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = SECTION_GAP).fillMaxWidth().then(entrance(2)),
                    )
                }
            }
        }
        Column(Modifier.padding(top = SECTION_TOP).fillMaxWidth().then(entrance(3)), content = buttons)
    }
}

/**
 * The pairing illustration, filling the illustration area's height and kept to the start edge like
 * the text under it. art_pair and not the 24 dp ic_pair, whose strokes would come out about 20 dp
 * thick at this size.
 */
@Composable
private fun Art(modifier: Modifier) {
    Image(
        painter = painterResource(R.drawable.art_pair),
        contentDescription = null,
        contentScale = ContentScale.Fit,
        alignment = Alignment.BottomStart,
        colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.primary),
        modifier = modifier.fillMaxSize(),
    )
}

/**
 * The staggered entrance: each item rises a short way while it fades in, a sixth of the motion
 * after the one before, so the page assembles top to bottom instead of appearing at once. The rise
 * and the growth move on the slow spatial spring and the fade on the slow effects spring, so the
 * movement may overshoot while the opacity never does, and both run at the pace of a full window.
 */
private class Rise(private val items: List<RiseItem>, private val risePx: Float) {
    fun modifier(index: Int, scaleFrom: Float = 1f): Modifier = Modifier.graphicsLayer {
        val item = items[index]
        alpha = item.fade.value
        val t = item.move.value
        translationY = (1f - t) * risePx
        val s = scaleFrom + (1f - scaleFrom) * t
        scaleX = s
        scaleY = s
    }
}

/** One item's share of the entrance: its opacity and its movement, each from 0 to 1. */
private class RiseItem(start: Float) {
    val fade = Animatable(start)
    val move = Animatable(start)
}

@Composable
private fun rememberRise(count: Int, animate: Boolean, onDone: () -> Unit): Rise {
    val items = remember { List(count) { RiseItem(if (animate) 0f else 1f) } }
    val risePx = with(LocalDensity.current) { RISE.toPx() }
    val fade = MaterialTheme.motionScheme.slowEffectsSpec<Float>()
    val move = MaterialTheme.motionScheme.slowSpatialSpec<Float>()
    LaunchedEffect(Unit) {
        if (!animate) return@LaunchedEffect
        items.forEachIndexed { i, item ->
            launch {
                delay(i * STAGGER_MS)
                launch { item.fade.animateTo(1f, fade) }
                item.move.animateTo(1f, move)
            }
        }
        // Marked as soon as it starts, not when it ends: a rotation partway through shows the page
        // in place rather than playing the entrance again.
        onDone()
    }
    return remember(items, risePx) { Rise(items, risePx) }
}

private val RISE = 32.dp

/**
 * The height every page gives its illustration, so the title under it starts at the same place on
 * each page.
 */
private val ILLUSTRATION_HEIGHT = 160.dp

/** Between the illustration and the title: more than a section's gap, since it heads the whole page. */
private val HERO_GAP = 40.dp

/** The expressive medium button height: the choices on this screen are the whole screen's point. */
private val BIG_BUTTON = 56.dp
private const val STAGGER_MS = 75L
private const val HERO_SCALE = 0.8f

