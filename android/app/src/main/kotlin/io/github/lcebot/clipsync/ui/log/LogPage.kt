@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.log

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.ui.common.CLEAR_ICON
import io.github.lcebot.clipsync.ui.common.COPY_ICON
import io.github.lcebot.clipsync.ui.common.Labeled
import io.github.lcebot.clipsync.ui.common.fadeThrough
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Log page: selectable text, because a log is only useful in a bug report if it can be selected
 * and copied by hand.
 *
 * One entry per item, so appending never disturbs a selection on the lines already there; only a
 * full rebuild of the buffer replaces them. The buffer is capped (Logger.MAX_ENTRIES), which keeps
 * the list short enough that a selection spanning it stays cheap.
 *
 * Polled only while this page is composed and the screen is resumed: reading the log files while
 * Settings is in front is work whose result nothing displays. Lines from this process arrive as soon
 * as they are on the disk, through the listener; lines from :sync arrive with the poll, which
 * re-reads the file that process writes.
 *
 * [contentPadding] keeps the text clear of the bars and a display cutout; the page adds its own
 * gutter and the room its last line needs to scroll clear of the toolbar.
 *
 * Clear and Copy act on the whole log, so they float over it in one toolbar at the bottom, the
 * page's own, rather than beside the connection status in the app bar, which is about something
 * else. Icon only, each named in a tooltip and to screen readers. With no lines there is nothing for
 * either to act on, and a copy would replace what is on the clipboard with nothing.
 */
@Composable
fun LogPage(
    state: LogState,
    listState: LazyListState,
    contentPadding: PaddingValues,
    onClear: () -> Unit,
    onCopy: () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    LaunchedEffect(state, listState, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val wake = Channel<Unit>(Channel.CONFLATED)
            val listener = Logger.Listener { val _ = wake.trySend(Unit) }
            Logger.addListener(listener)
            try {
                launch {
                    while (true) {
                        val _ = wake.trySend(Unit)
                        delay(POLL_MS)
                    }
                }
                for (ignored in wake) {
                    // Every line reaches the buffer through the files, this process's own included.
                    withContext(Dispatchers.IO) { Logger.refresh() }
                    // Sampled before the append: a reader at the bottom keeps following, a reader
                    // who scrolled up to read something is left where they are, also when they went to
                    // another page or app in between.
                    // An empty log is at its end by definition: a page opened for the first time
                    // starts at the newest line, and a cleared log follows the first that arrives.
                    val atEnd = state.lines.isEmpty() || !listState.canScrollForward
                    if (state.pull() && atEnd && state.lines.isNotEmpty()) {
                        // To the end of the last entry, which with a stack trace can be taller than the
                        // page: at its top the list could still scroll on, and would stop following.
                        listState.scrollToItem(state.lines.lastIndex, PAST_THE_END)
                    }
                }
            } finally {
                Logger.removeListener(listener)
            }
        }
    }

    val layoutDirection = LocalLayoutDirection.current
    val textPadding = PaddingValues(
        start = contentPadding.calculateStartPadding(layoutDirection) + LOG_GUTTER,
        top = contentPadding.calculateTopPadding() + LOG_GUTTER,
        end = contentPadding.calculateEndPadding(layoutDirection) + LOG_GUTTER,
        bottom = contentPadding.calculateBottomPadding() + TOOLBAR_CLEARANCE,
    )
    val motion = MaterialTheme.motionScheme
    // The pane recedes behind its text: one step below the navigation bar's container. It is the
    // page's own rather than the list's, so it stays while the list and the label trade places.
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
        AnimatedContent(
            targetState = state.content,
            transitionSpec = { fadeThrough(motion) },
            label = "log",
        ) { content ->
            when (content) {
                // The page's first moment: the lines fade in like any change, once they have been read.
                LogState.Content.UNREAD -> Box(Modifier.fillMaxSize())
                LogState.Content.EMPTY -> Box(Modifier.fillMaxSize().padding(textPadding), contentAlignment = Alignment.Center) {
                    Text(
                        stringResource(R.string.log_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LogState.Content.LINES -> SelectionContainer {
                    LazyColumn(
                        state = listState,
                        contentPadding = textPadding,
                        // Two entries sit further apart than two wrapped lines of one entry, so where
                        // one entry ends is visible at a glance without a timestamp hunt.
                        verticalArrangement = Arrangement.spacedBy(ENTRY_GAP),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        // A cleared log fades out with the lines it had.
                        val shown = state.lines.toList().ifEmpty { state.emptied }
                        // By entry and not by place, so that dropping the oldest ones, or sorting one
                        // in, does not move the text under a reader who scrolled up.
                        items(count = shown.size, key = { shown[it].id }) { i ->
                            // 12 sp and a stated monospace family rather than a type-scale role: a log
                            // wants density and aligned columns, a role would bring its own family and
                            // tracking, and 12 sp is the floor below which the text stops being legible
                            // to those who need it. sp, so it still follows the system font size.
                            // Wrapped lines of one entry sit at close to single spacing; the gap
                            // between entries comes from the list.
                            Text(
                                text = shown[i].text,
                                style = LogLine,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }
        HorizontalFloatingToolbar(
            expanded = true,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = contentPadding.calculateBottomPadding() + FloatingToolbarDefaults.ScreenOffset),
        ) {
            val hasLines = state.lines.isNotEmpty()
            // A button changes to its disabled colour in one frame, while the page fades. Greyed only once
            // the log is known to be empty, so opening the page does not flash.
            val colors = IconButtonDefaults.iconButtonColors()
            val tint by animateColorAsState(
                if (state.content == LogState.Content.EMPTY) colors.disabledContentColor else colors.contentColor,
                motion.fastEffectsSpec(),
                label = "log-action-tint",
            )
            val fading = colors.copy(contentColor = tint, disabledContentColor = tint)
            Labeled(R.string.log_clear) {
                IconButton(onClick = onClear, enabled = hasLines, colors = fading, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_clear), stringResource(R.string.log_clear), Modifier.size(CLEAR_ICON))
                }
            }
            Labeled(R.string.log_copy) {
                IconButton(onClick = onCopy, enabled = hasLines, colors = fading, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_copy), stringResource(R.string.log_copy), Modifier.size(COPY_ICON))
                }
            }
        }
    }
}

private const val POLL_MS = 1_000L

/** More pixels than an entry has, and few enough that the list can still add to them. */
private const val PAST_THE_END = 1_000_000

private val LogLine = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 12.sp,
    lineHeight = 14.sp,
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
)

/** Most of a line: entries read as clearly separate while wrapped lines stay tight. */
private val ENTRY_GAP = 9.dp

/**
 * The text's inset, narrower than a page's 16dp sides: a monospace log is wanted wide, and it has no
 * row edges to line up with.
 */
private val LOG_GUTTER = 12.dp

/** The toolbar's height and its distance from the page's bottom, which the last line scrolls clear of, and a snackbar stays above. */
internal val TOOLBAR_CLEARANCE = FloatingToolbarDefaults.ContainerSize + FloatingToolbarDefaults.ScreenOffset
