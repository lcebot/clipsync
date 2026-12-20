@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntSize
import io.github.lcebot.clipsync.ConfigProblem
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.ui.common.CONTROL_GAP
import io.github.lcebot.clipsync.ui.common.NoLineBreaks
import io.github.lcebot.clipsync.ui.common.rememberHaptics

/**
 * An editable list of addresses: one field per row, a remove control on each, an add button below.
 *
 * The remove control is the field's own trailing icon, because it belongs to that row and to nothing
 * else. In a list that keeps one row, the last row has none: zero addresses is what the list's
 * switch is for. A list that may be empty shows just the add button when it is. Each row's label is
 * numbered, because several identical-looking fields give a screen reader nothing else to tell them
 * apart by.
 *
 * A row and the gap under it open and close together, on the springs a section's conditional rows
 * use, so the rows below move once and the gap never lingers around nothing. A removed row stays in
 * the list until it has closed, and is no longer counted as one that may go.
 *
 * @param problems one entry per row, from the same validation pass as the rest of the form
 * @param firstRowOverride a save the file refused, shown on the first row when it has no problem of
 *                         its own
 */
@Composable
fun AddressListEditor(
    state: AddressListState,
    problems: List<RowProblem?>,
    firstRowOverride: ConfigProblem? = null,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberHaptics()
    val switchName = stringResource(R.string.switch_direct)
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
    // Rows shown when the editor appears are simply there; only rows added later open.
    val initial = remember(state) { state.rows.map { it.id }.toSet() }
    val leaving = remember(state) { mutableStateListOf<Long>() }
    val removable = state.removable && state.rows.size - leaving.size > state.minRows
    Column(modifier) {
        state.rows.forEachIndexed { i, row ->
            key(row.id) {
                val shown = remember { MutableTransitionState(row.id in initial) }
                shown.targetState = row.id !in leaving
                // Taken out of the list once it has closed, not before, so it can close in place.
                LaunchedEffect(shown.isIdle, shown.currentState) {
                    if (shown.isIdle && !shown.currentState) {
                        state.remove(row)
                        leaving.remove(row.id)
                    }
                }
                val problem = problems.getOrNull(i)?.let { text(it, switchName) }
                    ?: firstRowOverride?.takeIf { i == 0 }?.let { problemText(it) }
                AnimatedVisibility(
                    visibleState = shown,
                    enter = fadeIn(effects) + expandVertically(spatial),
                    exit = fadeOut(effects) + shrinkVertically(spatial),
                ) {
                    Column {
                        OutlinedTextField(
                            state = row.field,
                            enabled = state.enabled,
                            label = { Text(stringResource(R.string.hint_peer, i + 1)) },
                            isError = problem != null,
                            supportingText = problem?.let { { Text(it) } },
                            trailingIcon = if (removable || row.id in leaving) {
                                {
                                    IconButton(
                                        onClick = {
                                            if (row.id !in leaving) {
                                                haptics.tap()
                                                leaving.add(row.id)
                                            }
                                        },
                                        shapes = IconButtonDefaults.shapes(),
                                    ) {
                                        Icon(painterResource(R.drawable.ic_remove), contentDescription = stringResource(R.string.peer_remove))
                                    }
                                }
                            } else null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next, autoCorrectEnabled = false),
                            // A long host name wraps instead of scrolling out of sight; line breaks
                            // never get into it.
                            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 3),
                            inputTransformation = NoLineBreaks,
                            modifier = Modifier.fillMaxWidth().reportsFocus(),
                        )
                        Spacer(Modifier.height(CONTROL_GAP))
                    }
                }
            }
        }
        FilledTonalButton(
            onClick = {
                haptics.tap()
                state.add()
            },
            enabled = state.enabled,
            shapes = ButtonDefaults.shapes(),
            contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
        ) {
            Icon(painterResource(R.drawable.ic_add), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.peer_add))
        }
    }
}

/**
 * What a row's problem says. A blank row names its way out: remove it, or, for the only row, which
 * cannot be removed, turn off the switch that asks for it.
 */
@Composable
private fun text(problem: RowProblem, switchName: String): String = when (problem) {
    is RowProblem.Required ->
        if (problem.lastRow) stringResource(R.string.peer_empty_last, switchName) else stringResource(R.string.peer_empty)
    is RowProblem.Invalid -> problemText(problem.problem)
    RowProblem.Duplicate -> stringResource(R.string.peer_duplicate)
    RowProblem.IsSelf -> stringResource(R.string.peer_is_self)
}
