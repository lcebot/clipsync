@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.config.ConfigProblem
import io.github.lcebot.clipsync.ui.common.CONTROL_GAP
import io.github.lcebot.clipsync.ui.common.KeyboardAway
import io.github.lcebot.clipsync.ui.common.NoLineBreaks
import io.github.lcebot.clipsync.ui.common.Reveal
import io.github.lcebot.clipsync.ui.common.SWAP_SCALE
import io.github.lcebot.clipsync.ui.common.lastNonNull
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
 * use, so the rows below move once and the gap never lingers around nothing. A row on its way out,
 * whether removed here or left over by a revert, is drawn until it has closed. A row removed while it
 * is being typed in waits for the keyboard to start down through [keyboardAway] and closes as it
 * goes: the field leaving with the focus would cut the keyboard's slide short. The keyboard goes
 * rather than moving to a neighbouring row, since removing the row ends that edit and the neighbour
 * is not one the user chose to change.
 *
 * @param problems one entry per row of the list, those on their way out left out, from the same
 *                 validation pass as the rest of the form
 * @param firstRowOverride a save the file refused, shown on the first row when it has no problem of
 *                         its own
 */
@Composable
internal fun AddressListEditor(
    state: AddressListState,
    problems: List<RowProblem?>,
    keyboardAway: KeyboardAway,
    finder: ProblemFinder,
    firstRowOverride: ConfigProblem? = null,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberHaptics()
    val motion = MaterialTheme.motionScheme
    val switchName = stringResource(R.string.switch_direct)
    // Rows shown when the editor appears are simply there; only rows added later open.
    val initial = remember(state) { state.rows.map { it.id }.toSet() }
    val removable = state.removable
    Column(modifier) {
        var place = 0
        state.rows.forEach { row ->
            key(row.id) {
                val shown = remember { MutableTransitionState(row.id in initial && !row.leaving) }
                shown.targetState = !row.leaving
                var focused by remember { mutableStateOf(false) }
                // Taken out of the list once it has closed, not before, so it can close in place.
                LaunchedEffect(shown.isIdle, shown.currentState) {
                    if (shown.isIdle && !shown.currentState) state.drop(row)
                }
                val face = lastNonNull(
                    if (row.leaving) null else {
                        val i = place++
                        val problem = problems.getOrNull(i)?.let { text(it, switchName) }
                            ?: firstRowOverride?.takeIf { i == 0 }?.let { problemText(it) }
                        RowFace(i + 1, problem)
                    },
                )
                if (face != null) Reveal(visibleState = shown) {
                    val problem = face.problem
                    Column(Modifier.problemSpot(finder, present = problem != null && !row.leaving)) {
                        OutlinedTextField(
                            state = row.field,
                            enabled = state.enabled,
                            label = { Text(stringResource(R.string.hint_peer, face.number)) },
                            isError = problem != null,
                            // The slot stays without the button, so the address keeps its line breaks as
                            // the button comes and goes.
                            trailingIcon = {
                                AnimatedVisibility(
                                    visible = removable || row.leaving,
                                    enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = SWAP_SCALE),
                                    exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = SWAP_SCALE),
                                ) {
                                    IconButton(
                                        onClick = {
                                            if (!row.leaving) {
                                                haptics.tap()
                                                if (focused) keyboardAway.putAway { state.remove(row) } else state.remove(row)
                                            }
                                        },
                                        shapes = IconButtonDefaults.shapes(),
                                    ) {
                                        Icon(painterResource(R.drawable.ic_remove), contentDescription = stringResource(R.string.peer_remove))
                                    }
                                }
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next, autoCorrectEnabled = false),
                            // A long host name wraps instead of scrolling out of sight; line breaks
                            // never get into it.
                            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 3),
                            inputTransformation = NoLineBreaks,
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { focused = it.hasFocus }
                                // The error stands outside the field, which a screen reader reads by itself.
                                .semantics { if (problem != null) error(problem) },
                        )
                        FieldError(problem)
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

/** What a row shows besides its address. A row on its way out keeps the last one it had as a row of the list. */
private class RowFace(val number: Int, val problem: String?)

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
