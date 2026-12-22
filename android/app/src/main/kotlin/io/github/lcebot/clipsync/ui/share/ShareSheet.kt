@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)

package io.github.lcebot.clipsync.ui.share

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.WavyProgressIndicatorDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.base.Amount
import io.github.lcebot.clipsync.ui.common.CONTROL_GAP
import io.github.lcebot.clipsync.ui.common.CrossfadeLabel
import io.github.lcebot.clipsync.ui.common.LINE_PADDING
import io.github.lcebot.clipsync.ui.common.LIST_TEXT_INSET
import io.github.lcebot.clipsync.ui.common.ModalSheet
import io.github.lcebot.clipsync.ui.common.PAGE_BOTTOM
import io.github.lcebot.clipsync.ui.common.PAGE_SIDE
import io.github.lcebot.clipsync.ui.common.Reveal
import io.github.lcebot.clipsync.ui.common.SECTION_GAP
import io.github.lcebot.clipsync.ui.common.rememberHaptics
import io.github.lcebot.clipsync.ui.common.rememberSheetCloser
import io.github.lcebot.clipsync.ui.common.segmentColors
import io.github.lcebot.clipsync.ui.common.segmentShape
import io.github.lcebot.clipsync.ui.share.ShareJob.Choice
import io.github.lcebot.clipsync.ui.share.ShareJob.Ui
import io.github.lcebot.clipsync.ui.theme.withTabularFigures
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * The share sheet: one sheet that moves through the copy, filling one bar while the files are copied
 * here and go out, and ending on where they went. It asks about the limits as soon as the copy is known
 * to be over some of them: at the start, or after the copying when an app did not say how large its
 * files are.
 *
 * Its parts come and go in place as the copy moves on, so the sheet changes rather than being
 * replaced: the title and the line under it cross-fade, the bar and the device list open and close
 * beneath them, and the buttons follow at the bottom.
 */
@Composable
internal fun ShareSheet(onAnswer: (Choice) -> Unit, onCancel: () -> Unit, onBackground: () -> Unit, onClosed: () -> Unit) {
    val state by ShareJob.state.collectAsStateWithLifecycle()
    val ui = state ?: return
    val haptics = rememberHaptics()
    val closer = rememberSheetCloser(onClosed)

    LaunchedEffect(ui is Ui.Copied, ui is Ui.Unreadable || ui is Ui.TooMuch, ui is Ui.Copying && ui.stopped) {
        when (ui) {
            is Ui.Copying -> if (ui.stopped) closer.close()
            is Ui.Copied -> {
                haptics.confirm()
                // Long enough to read the count, and nothing is left to do here.
                delay(AUTO_CLOSE_MS)
                closer.close()
            }
            is Ui.Unreadable, is Ui.TooMuch -> haptics.reject()
            else -> Unit
        }
    }

    val act: (Act) -> Unit = { a ->
        haptics.tap()
        when (a) {
            Act.CANCEL -> {
                // Called off at the press, while the sheet still slides away as however else it closes.
                onCancel()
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
                    .heightIn(min = LOADING_SIZE),
            ) {
                CrossfadeLabel(
                    targetState = title(ui),
                    alignment = Alignment.CenterStart,
                    label = "share-title",
                    modifier = Modifier.weight(1f),
                ) { text ->
                    Text(text, style = MaterialTheme.typography.titleLarge)
                }
                // Beside the title for as long as something is moving, and gone once it has arrived. The
                // row keeps its height, and the title takes over the width as the indicator gives it up.
                val motion = MaterialTheme.motionScheme
                AnimatedVisibility(
                    visible = ui is Ui.Reading || ui is Ui.Copying,
                    enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec()) +
                            expandHorizontally(motion.fastSpatialSpec()),
                    exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec()) +
                            shrinkHorizontally(motion.fastSpatialSpec()),
                ) {
                    LoadingIndicator(Modifier.padding(start = CONTROL_GAP).size(LOADING_SIZE))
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

            Reveal(value = ui as? Ui.Copying) { copying ->
                // A copy that arrived has no last step of its own, so the bar fills as it leaves.
                Progress(if (ui is Ui.Copied) copying.copy(done = copying.total) else copying)
            }

            Reveal(value = (ui as? Ui.SomeOver)?.takeIf { it.devices.isNotEmpty() }) { question ->
                Devices(question.devices, question.total)
            }

            Reveal(value = acts(ui).ifEmpty { null }) { buttons ->
                CrossfadeLabel(
                    targetState = buttons,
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
    // Not to the background yet: the sizes may still raise a question, which only the sheet can ask.
    // Usually over before the sheet has opened, so a button of its own would only be seen changing
    // into the next one. A swipe calls the copy off here as well.
    is Ui.Reading -> emptyList()
    is Ui.Copying -> listOf(Act.BACKGROUND)
    is Ui.OverLimit -> listOf(Act.CANCEL, Act.ANYWAY)
    is Ui.SomeOver -> listOf(Act.CANCEL, Act.SKIP_OVER, Act.ALL)
    is Ui.Copied -> emptyList()
    is Ui.Local, is Ui.Unreadable, is Ui.TooMuch -> listOf(Act.CLOSE)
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
    is Ui.OverLimit -> stringResource(overTitle(ui.total, ui.limit))
    is Ui.TooMuch -> stringResource(overTitle(ui.total, Amount.MOST))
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
    is Ui.OverLimit -> over(R.string.share_over_body, ui.total, ui.limit)
    is Ui.TooMuch -> over(R.string.share_most_body, ui.total, Amount.MOST)
    is Ui.SomeOver -> stringResource(R.string.share_line, files(ui.total.files), size(ui.total.bytes))
    is Ui.Copied -> files(ui.files)
    is Ui.Local -> stringResource(R.string.share_line, files(ui.files), stringResource(R.string.share_local_after))
    is Ui.Unreadable -> stringResource(R.string.share_unreadable_body, ui.name)
}

/** What a copy of [total] is over in [limit]: the number of files, the size, or both. */
internal fun overTitle(total: Amount, limit: Amount): Int = when {
    total.files <= limit.files -> R.string.share_over_size
    total.bytes <= limit.bytes -> R.string.share_over_files
    else -> R.string.share_over_both
}

/** The [sentence] that sets [total] against [limit], naming only what the copy is over. */
@Composable
private fun over(sentence: Int, total: Amount, limit: Amount): String {
    val files = total.files > limit.files
    val size = total.bytes > limit.bytes
    val has = pluralStringResource(R.plurals.share_total_files, total.files, total.files)
    val may = limitOf(limit.files)
    return when {
        files && size -> stringResource(sentence, stringResource(R.string.share_both, has, size(total.bytes)),
                stringResource(R.string.share_both, may, size(limit.bytes)))
        files -> stringResource(sentence, has, may)
        else -> stringResource(sentence, size(total.bytes), size(limit.bytes))
    }
}

@Composable
private fun limitOf(files: Int): String = pluralStringResource(R.plurals.share_limit_files, files, files)

@Composable
private fun files(n: Int): String = pluralStringResource(R.plurals.share_files, n, n)

/**
 * The bar, then the file moving now and how much has moved. The name keeps to one line and gives
 * up its middle when long, so its start and its extension both stay in view.
 */
@Composable
private fun Progress(c: Ui.Copying) {
    val fraction by animateFloatAsState(
        if (c.total > 0) (c.done.toFloat() / c.total).coerceIn(0f, 1f) else 0f,
        WavyProgressIndicatorDefaults.ProgressAnimationSpec,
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
 * The connected devices, one row each, with the kind of connection and its limits in containers of
 * their own; a limit the copy is over takes the error colours, so the rows that the choice is about
 * stand out. Which limits are shown is the same in every row: those that the copy is over for some
 * device. A device that fetches through another sits under it behind a branch arrow, and its row names
 * the relay's link and the smaller limits of the two legs.
 */
@Composable
private fun Devices(devices: List<ShareJob.Device>, total: Amount) {
    val byFiles = devices.any { total.files > it.limit.files }
    val bySize = devices.any { total.bytes > it.limit.bytes }
    Column(
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
        modifier = Modifier.padding(top = SECTION_GAP),
    ) {
        devices.forEachIndexed { i, d ->
            SegmentedListItem(
                shapes = ListItemDefaults.shapes(shape = segmentShape(i, devices.size)),
                colors = segmentColors(),
                contentPadding = LINE_PADDING,
                verticalAlignment = Alignment.CenterVertically,
                leadingContent = if (!d.relayed) null else {
                    {
                        Icon(
                            painterResource(R.drawable.ic_subdirectory_arrow_right),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            ) {
                NameAndTags(name = { Text(d.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }) {
                    Tag(
                        stringResource(if (d.lan) R.string.share_lan else R.string.share_internet),
                        MaterialTheme.colorScheme.secondaryContainer,
                        MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    if (byFiles) LimitTag(limitOf(d.limit.files), over = total.files > d.limit.files)
                    if (bySize) LimitTag(size(d.limit.bytes), over = total.bytes > d.limit.bytes)
                }
            }
        }
    }
}

/**
 * A name with its tags at the end of the line. Where they do not all fit beside it, they go onto lines of
 * their own under it, rather than cutting the name short or splitting up between its line and the next.
 */
@Composable
private fun NameAndTags(name: @Composable () -> Unit, tags: @Composable () -> Unit) {
    Layout(contents = listOf(name, {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(TAG_GAP), verticalArrangement = Arrangement.spacedBy(TAG_GAP)) {
            tags()
        }
    })) { (names, flows), constraints ->
        val gap = CONTROL_GAP.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val wide = names[0].maxIntrinsicWidth(Constraints.Infinity) + gap + flows[0].maxIntrinsicWidth(Constraints.Infinity)
        val beside = !constraints.hasBoundedWidth || wide <= constraints.maxWidth
        val n = names[0].measure(loose)
        val t = flows[0].measure(loose)
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else n.width + gap + t.width
        if (beside) {
            val height = maxOf(n.height, t.height)
            layout(width, height) {
                n.placeRelative(0, (height - n.height) / 2)
                t.placeRelative(width - t.width, (height - t.height) / 2)
            }
        } else {
            val under = n.height + TAG_GAP.roundToPx()
            layout(width, under + t.height) {
                n.placeRelative(0, 0)
                t.placeRelative(0, under)
            }
        }
    }
}

@Composable
private fun LimitTag(limit: String, over: Boolean) {
    Tag(
        stringResource(R.string.share_limit, limit),
        if (over) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
        if (over) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Tag(text: String, container: Color, content: Color) {
    Surface(shape = MaterialTheme.shapes.small, color = container, contentColor = content) {
        Text(text, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
    }
}

/** A size in the largest unit it fills, as Settings counts: 1024 to a step. A whole number of them stays one. */
@Composable
private fun size(bytes: Long): String {
    val u = unitOf(bytes)
    val whole = bytes % (1L shl (10 * u)) == 0L
    return (if (whole) (bytes shr (10 * u)).toString() else number(bytes, u)) + " " + UNITS[u]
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

/** The size of a [LoadingIndicator] with its container, which its row keeps room for. */
private val LOADING_SIZE = 48.dp

/** Between two tags, and between a name and the tags under it. */
private val TAG_GAP = 8.dp

/** How long the sheet shows where the files went before it closes by itself. */
private const val AUTO_CLOSE_MS = 1_000L
