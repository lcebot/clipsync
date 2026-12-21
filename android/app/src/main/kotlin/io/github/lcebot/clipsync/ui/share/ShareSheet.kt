@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)

package io.github.lcebot.clipsync.ui.share

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.ui.common.CONTROL_GAP
import io.github.lcebot.clipsync.ui.common.CrossfadeLabel
import io.github.lcebot.clipsync.ui.common.LINE_PADDING
import io.github.lcebot.clipsync.ui.common.LIST_TEXT_INSET
import io.github.lcebot.clipsync.ui.common.ModalSheet
import io.github.lcebot.clipsync.ui.common.PAGE_BOTTOM
import io.github.lcebot.clipsync.ui.common.PAGE_SIDE
import io.github.lcebot.clipsync.ui.common.SECTION_GAP
import io.github.lcebot.clipsync.ui.common.rememberHaptics
import io.github.lcebot.clipsync.ui.common.rememberSheetCloser
import io.github.lcebot.clipsync.ui.common.segmentShape
import io.github.lcebot.clipsync.ui.share.ShareJob.Choice
import io.github.lcebot.clipsync.ui.share.ShareJob.Ui
import io.github.lcebot.clipsync.ui.theme.withTabularFigures
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * The share sheet: one sheet that moves through the copy, asking about the limits first when the
 * copy is over some of them, then filling one bar while the files are copied here and go out, and
 * ending on where they went.
 *
 * Its parts come and go in place as the copy moves on, so the sheet changes rather than being
 * replaced: the title and the line under it cross-fade, the bar and the device list open and close
 * beneath them, and the buttons follow at the bottom.
 */
@Composable
internal fun ShareSheet(onAnswer: (Choice) -> Unit, onBackground: () -> Unit, onClosed: () -> Unit) {
    val state by ShareJob.state.collectAsStateWithLifecycle()
    // The last state held while the sheet slides away, so it leaves showing what it showed.
    val held = remember { arrayOfNulls<Ui>(1) }
    state?.let { held[0] = it }
    val ui = held[0] ?: return
    val haptics = rememberHaptics()
    val closer = rememberSheetCloser(onClosed)

    LaunchedEffect(ui is Ui.Copied, ui is Ui.Unreadable) {
        when (ui) {
            is Ui.Copied -> {
                haptics.confirm()
                // Long enough to read the count, and nothing is left to do here.
                delay(AUTO_CLOSE_MS)
                closer.close()
            }
            is Ui.Unreadable -> haptics.reject()
            else -> Unit
        }
    }

    val act: (Act) -> Unit = { a ->
        haptics.tap()
        when (a) {
            Act.CANCEL -> {
                onAnswer(Choice.CANCEL)
                closer.close()
            }
            Act.SKIP_OVER -> onAnswer(Choice.SKIP_OVER)
            Act.ANYWAY, Act.ALL -> onAnswer(Choice.ALL)
            Act.BACKGROUND -> onBackground()
            Act.CLOSE -> closer.close()
        }
    }

    ModalSheet(closer) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = PAGE_SIDE, end = PAGE_SIDE, bottom = PAGE_BOTTOM),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = LIST_TEXT_INSET, end = LIST_TEXT_INSET, bottom = SECTION_GAP)
                    .heightIn(min = ButtonDefaults.MinHeight),
            ) {
                CrossfadeLabel(
                    targetState = title(ui),
                    alignment = Alignment.CenterStart,
                    label = "share-title",
                    modifier = Modifier.weight(1f),
                ) { text ->
                    Text(text, style = MaterialTheme.typography.titleLarge)
                }
                // Beside the title for as long as something is moving, and gone once it has arrived.
                val motion = MaterialTheme.motionScheme
                AnimatedVisibility(
                    visible = ui is Ui.Reading || ui is Ui.Copying,
                    enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec()),
                    exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec()),
                ) {
                    LoadingIndicator(Modifier.padding(start = CONTROL_GAP))
                }
            }

            CrossfadeLabel(
                targetState = body(ui),
                alignment = Alignment.TopStart,
                label = "share-body",
                modifier = Modifier.fillMaxWidth().padding(horizontal = LIST_TEXT_INSET),
            ) { text ->
                Text(
                    text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            val copying = ui as? Ui.Copying
            Part(visible = copying != null) {
                val shown = remember { arrayOfNulls<Ui.Copying>(1) }
                copying?.let { shown[0] = it }
                shown[0]?.let { Progress(it) }
            }

            val devices = (ui as? Ui.SomeOver)?.devices.orEmpty()
            Part(visible = devices.isNotEmpty()) {
                val shown = remember { arrayOfNulls<List<ShareJob.Device>>(1) }
                if (devices.isNotEmpty()) shown[0] = devices
                Devices(shown[0].orEmpty())
            }

            val acts = acts(ui)
            Part(visible = acts.isNotEmpty()) {
                val shown = remember { arrayOfNulls<List<Act>>(1) }
                if (acts.isNotEmpty()) shown[0] = acts
                CrossfadeLabel(
                    targetState = shown[0].orEmpty(),
                    alignment = Alignment.CenterEnd,
                    label = "share-actions",
                    modifier = Modifier.fillMaxWidth().padding(top = SECTION_GAP),
                ) { list ->
                    // Wraps onto a second line where three labels do not fit beside each other.
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        for (a in list) ActButton(a, act)
                    }
                }
            }
        }
    }
}

/** The buttons, each named for what it does. */
private enum class Act(val label: Int, val primary: Boolean) {
    CANCEL(R.string.share_cancel, false),
    ANYWAY(R.string.share_anyway, true),
    SKIP_OVER(R.string.share_skip_over, false),
    ALL(R.string.share_all, true),
    BACKGROUND(R.string.share_background, false),
    CLOSE(R.string.share_close, true),
}

private fun acts(ui: Ui): List<Act> = when (ui) {
    is Ui.Reading, is Ui.Copying -> listOf(Act.BACKGROUND)
    is Ui.OverLimit -> listOf(Act.CANCEL, Act.ANYWAY)
    is Ui.SomeOver -> listOf(Act.CANCEL, Act.SKIP_OVER, Act.ALL)
    is Ui.Copied -> emptyList()
    is Ui.Local, is Ui.Unreadable -> listOf(Act.CLOSE)
}

@Composable
private fun ActButton(a: Act, onClick: (Act) -> Unit) {
    val label = stringResource(a.label)
    if (a.primary) Button(onClick = { onClick(a) }, shapes = ButtonDefaults.shapes()) { Text(label) }
    else FilledTonalButton(onClick = { onClick(a) }, shapes = ButtonDefaults.shapes()) { Text(label) }
}

@Composable
private fun title(ui: Ui): String = when (ui) {
    is Ui.Reading, is Ui.Copying -> stringResource(R.string.share_label)
    is Ui.OverLimit -> stringResource(R.string.share_over_title)
    is Ui.SomeOver -> stringResource(R.string.share_some_title)
    is Ui.Copied -> pluralStringResource(R.plurals.share_copied, ui.devices, ui.devices)
    is Ui.Local -> stringResource(R.string.share_local_title)
    is Ui.Unreadable -> stringResource(R.string.share_unreadable_title)
}

@Composable
private fun body(ui: Ui): String = when (ui) {
    is Ui.Reading -> files(ui.files)
    is Ui.Copying ->
        if (ui.devices == 0) files(ui.files)
        else stringResource(R.string.share_line, files(ui.files),
                pluralStringResource(R.plurals.share_copying_to, ui.devices, ui.devices))
    is Ui.OverLimit -> stringResource(R.string.share_over_body, size(ui.total), size(ui.limit))
    is Ui.SomeOver -> stringResource(R.string.share_total, size(ui.total))
    is Ui.Copied -> files(ui.files)
    is Ui.Local -> stringResource(R.string.share_line, files(ui.files), stringResource(R.string.share_local_after))
    is Ui.Unreadable -> stringResource(R.string.share_unreadable_body, ui.name)
}

@Composable
private fun files(n: Int): String = pluralStringResource(R.plurals.share_files, n, n)

/**
 * The bar, then the file moving now and how much has moved. The name keeps to one line and gives
 * up its middle when long, so its start and its extension both stay in view.
 */
@Composable
private fun Progress(c: Ui.Copying) {
    val motion = MaterialTheme.motionScheme
    val fraction by animateFloatAsState(
        if (c.total > 0) (c.done.toFloat() / c.total).coerceIn(0f, 1f) else 0f,
        motion.defaultEffectsSpec(),
        label = "share-progress",
    )
    Column(Modifier.fillMaxWidth().padding(top = SECTION_GAP)) {
        LinearWavyProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = LIST_TEXT_INSET, end = LIST_TEXT_INSET, top = 8.dp),
        ) {
            Text(
                c.current.orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                pairOfSizes(c.done, c.total),
                style = MaterialTheme.typography.bodyMedium.withTabularFigures(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = CONTROL_GAP),
            )
        }
    }
}

/**
 * The connected devices, one row each, with the kind of connection and its limit in two containers
 * side by side; the limit a copy is over takes the error colours, so the rows that the choice is
 * about stand out. A device that fetches through another sits under it behind a branch arrow, and
 * its row names the relay's link and the smaller limit of the two legs.
 */
@Composable
private fun Devices(devices: List<ShareJob.Device>) {
    Column(
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
        modifier = Modifier.padding(top = SECTION_GAP),
    ) {
        devices.forEachIndexed { i, d ->
            Surface(
                shape = segmentShape(i, devices.size),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(LINE_PADDING),
                ) {
                    if (d.relayed) {
                        Icon(
                            painterResource(R.drawable.ic_subdirectory_arrow_right),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(end = CONTROL_GAP),
                        )
                    }
                    Text(
                        d.name,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Tag(
                        stringResource(if (d.lan) R.string.share_lan else R.string.share_internet),
                        MaterialTheme.colorScheme.secondaryContainer,
                        MaterialTheme.colorScheme.onSecondaryContainer,
                        Modifier.padding(start = CONTROL_GAP),
                    )
                    Tag(
                        stringResource(R.string.share_limit, size(d.limit)),
                        if (d.over) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                        if (d.over) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        Modifier.padding(start = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun Tag(text: String, container: Color, content: Color, modifier: Modifier = Modifier) {
    Surface(shape = RoundedCornerShape(8.dp), color = container, contentColor = content, modifier = modifier) {
        Text(text, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
    }
}

/** A part of the sheet that opens and closes in place as the copy moves on. */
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

/** A size in the largest unit it fills, as Settings counts: 1024 to a step. */
@Composable
private fun size(bytes: Long): String {
    val u = unitOf(bytes)
    return number(bytes, u) + " " + UNITS[u]
}

/** Two sizes in the unit of the larger, so they read alike: "12.3 / 45.6 MB". */
@Composable
private fun pairOfSizes(done: Long, total: Long): String {
    val u = unitOf(total)
    return number(done, u) + " / " + number(total, u) + " " + UNITS[u]
}

private fun unitOf(bytes: Long): Int {
    var u = 0
    var v = bytes.toDouble()
    while (v >= 1024 && u < UNITS.size - 1) {
        v /= 1024
        u++
    }
    return u
}

@Composable
private fun number(bytes: Long, unit: Int): String {
    val locale = LocalContext.current.resources.configuration.locales[0] ?: Locale.getDefault()
    var v = bytes.toDouble()
    repeat(unit) { v /= 1024 }
    // One decimal while it still says something, none for bytes or once the whole part is large.
    return if (unit == 0 || v >= 100) String.format(locale, "%.0f", v) else String.format(locale, "%.1f", v)
}

private val UNITS = arrayOf("B", "KB", "MB", "GB", "TB")

/** How long the sheet shows where the files went before it closes by itself. */
private const val AUTO_CLOSE_MS = 1_000L
