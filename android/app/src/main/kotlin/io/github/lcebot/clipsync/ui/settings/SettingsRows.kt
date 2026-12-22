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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.ui.common.CrossfadeLabel
import io.github.lcebot.clipsync.ui.common.ERROR_ICON
import io.github.lcebot.clipsync.ui.common.ROW_PADDING
import io.github.lcebot.clipsync.ui.common.WARNING_ICON
import io.github.lcebot.clipsync.ui.common.lastNonNull
import io.github.lcebot.clipsync.ui.common.rememberHaptics
import io.github.lcebot.clipsync.ui.common.segmentColors
import io.github.lcebot.clipsync.ui.common.segmentShape

/** How much a notice asks for: a look when convenient, or a fix before syncing works as set up. */
internal enum class NoticeLook(@DrawableRes val icon: Int, val iconSize: Dp) {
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
internal fun NoticeRow(title: String, detail: String, look: NoticeLook, action: Int?, onAction: () -> Unit) {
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
 * A way into a flow of its own: a round icon, what it is and what it covers, and the arrow that says
 * a tap leaves the page.
 */
@Composable
internal fun NavRow(@DrawableRes icon: Int, iconSize: Dp, @StringRes title: Int, @StringRes summary: Int, shape: Shape, onClick: () -> Unit) {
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
 * A row that names the row under it and says what it holds, taking no clicks of its own, the way a
 * switch row heads the list it turns on.
 */
@Composable
internal fun HeaderRow(shape: Shape, title: String, supporting: String) {
    SegmentedListItem(
        shapes = ListItemDefaults.shapes(shape = shape),
        colors = segmentColors(),
        contentPadding = ROW_PADDING,
        supportingContent = { Text(supporting) },
    ) {
        Text(title)
    }
}

private val SETTING_ICON_SIZE = 40.dp
