@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.hintText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.config.ConfigProblem
import io.github.lcebot.clipsync.ui.common.CONTROL_GAP
import io.github.lcebot.clipsync.ui.common.ContentRow
import io.github.lcebot.clipsync.ui.common.CrossfadeLabel
import io.github.lcebot.clipsync.ui.common.DICE_ICON
import io.github.lcebot.clipsync.ui.common.HIDE_ICON
import io.github.lcebot.clipsync.ui.common.NoLineBreaks
import io.github.lcebot.clipsync.ui.common.Reveal
import io.github.lcebot.clipsync.ui.common.SHOW_ICON
import io.github.lcebot.clipsync.ui.common.rememberHaptics
import io.github.lcebot.clipsync.ui.common.segmentColors
import io.github.lcebot.clipsync.ui.theme.withTabularFigures

/**
 * A short number as a row: the setting's name, and a narrow outlined field at the end holding just
 * the value, right-aligned in tabular figures so values line up down the page. A [supporting] line
 * under the name says what a special value means, and a refused value says why in its place. An
 * empty field that means something shows it as its [placeholder], so the value reads in the field
 * whether or not a number is in it.
 */
@Composable
internal fun NumberRow(
    shape: Shape,
    @StringRes title: Int,
    state: TextFieldState,
    error: ConfigProblem?,
    finder: ProblemFinder,
    @StringRes supporting: Int? = null,
    @StringRes placeholder: Int? = null,
) {
    val name = stringResource(title)
    val problem = error?.let { problemText(it) }
    // The text, its colour, and what tells one note from another.
    val note: Triple<String, Color, Any>? = error?.let { Triple(problemText(it), MaterialTheme.colorScheme.error, it.javaClass) }
        ?: supporting?.let { Triple(stringResource(it), Color.Unspecified, it) }
    val style = MaterialTheme.typography.bodyLarge.withTabularFigures().copy(textAlign = TextAlign.End)
    val valueWidth = with(LocalDensity.current) { style.fontSize.toDp() } * NUMBER_FIELD_EMS
    SegmentedListItem(
        shapes = ListItemDefaults.shapes(shape = shape),
        colors = segmentColors(),
        contentPadding = NUMBER_ROW_PADDING,
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.problemSpot(finder, present = error != null),
        // The slot stays even when empty, so the row is always laid out as one with a supporting line,
        // and the line folds in and out within the row rather than the row jumping to make room for it.
        supportingContent = {
            // A note that wraps onto one line more still raises the row at once, because a list item's
            // least height goes by the lines in it, and the component does not animate that.
            Reveal(note) { shown -> NoteExchange(shown, kind = { it.third }) { (text, color) -> Text(text, color = color) } }
        },
        trailingContent = {
            OutlinedTextField(
                state = state,
                isError = error != null,
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = style,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false, imeAction = ImeAction.Next),
                contentPadding = OutlinedTextFieldDefaults.contentPaddingWithoutLabel(
                    start = NUMBER_FIELD_SIDE, top = NUMBER_FIELD_INSET, end = NUMBER_FIELD_SIDE, bottom = NUMBER_FIELD_INSET,
                ),
                placeholder = placeholder?.let { id ->
                    { Text(stringResource(id), textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.fillMaxWidth()) }
                },
                modifier = Modifier
                    .width(valueWidth + NUMBER_FIELD_SIDE * 2)
                    .heightIn(min = NUMBER_FIELD_HEIGHT)
                    .semantics {
                        hintText = name
                        // Spoken with the field: the line that shows it belongs to the row.
                        if (problem != null) this.error(problem)
                    },
            )
        },
    ) {
        FieldName(name)
    }
}

/**
 * A long value as a row: the setting's name above a full-width outlined field, so a key or a path
 * has the whole width to wrap in rather than scrolling out of sight.
 */
@Composable
internal fun FieldBlock(
    shape: Shape,
    @StringRes title: Int,
    modifier: Modifier = Modifier,
    field: @Composable (name: String) -> Unit,
) {
    val name = stringResource(title)
    ContentRow(shape = shape, modifier = modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(CONTROL_GAP), modifier = Modifier.fillMaxWidth()) {
            FieldName(name)
            field(name)
        }
    }
}

/**
 * The visible name of a field that stands outside it. The field carries the name itself, as its hint and
 * not as a content description, which a screen reader would read in place of the value.
 */
@Composable
private fun FieldName(name: String) {
    Text(name, Modifier.semantics { hideFromAccessibility() })
}

@Composable
internal fun PathField(state: TextFieldState, name: String, problem: String?) {
    OutlinedTextField(
        state = state,
        isError = problem != null,
        // The rule stands under the field until a value breaks it, and the complaint takes its place.
        supportingText = {
            NoteExchange(problem) { shown ->
                // Each in its own colour, since the slot's changes at once and for both of them.
                if (shown != null) Text(shown, color = MaterialTheme.colorScheme.error)
                else Text(stringResource(R.string.helper_path), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
        // A path wraps instead of scrolling out of sight; it is still one value, so line breaks
        // never get into it.
        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 3),
        inputTransformation = NoLineBreaks,
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                hintText = name
                // The error a field sets by itself says only that the value is not valid.
                if (problem != null) error(problem)
            },
    )
}

/**
 * The key, masked by default, with its own two actions in the field's trailing slot. It wraps over
 * a few lines in monospace instead of scrolling in one, so all 64 digits, or their dots, are in view
 * and none is cut in half at the edge. The mask is a display transform only: the key can still be
 * copied out to another device's settings, which is a thing people do with it.
 */
@Composable
internal fun PskField(state: TextFieldState, name: String, error: ConfigProblem?, onGenerate: () -> Unit) {
    val problem = error?.let { problemText(it) }
    val haptics = rememberHaptics()
    var shown by rememberSaveable { mutableStateOf(false) }
    Column {
        OutlinedTextField(
            state = state,
            isError = problem != null,
            outputTransformation = if (shown) null else MaskAll,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 4),
            inputTransformation = NoLineBreaks,
            // Both of the key's own actions live in the field, where the key is: a fresh random key,
            // and showing or hiding it.
            trailingIcon = {
                Row {
                    IconButton(onClick = { haptics.tap(); onGenerate() }, shapes = IconButtonDefaults.shapes()) {
                        Icon(painterResource(R.drawable.ic_dice), stringResource(R.string.psk_generate), Modifier.size(DICE_ICON))
                    }
                    // Named on the button rather than on its icons, which are both there as they crossfade.
                    val toggleName = stringResource(if (shown) R.string.psk_hide else R.string.psk_show)
                    IconButton(
                        onClick = { haptics.toggle(!shown); shown = !shown },
                        shapes = IconButtonDefaults.shapes(),
                        modifier = Modifier.semantics { contentDescription = toggleName },
                    ) {
                        CrossfadeLabel(shown, label = "psk-visibility") { hides ->
                            // One box for both, so only the drawing changes and nothing resizes.
                            Box(Modifier.size(SHOW_ICON), contentAlignment = Alignment.Center) {
                                Icon(
                                    painterResource(if (hides) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                                    contentDescription = null,
                                    modifier = Modifier.size(if (hides) HIDE_ICON else SHOW_ICON),
                                )
                            }
                        }
                    }
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .semantics {
                    hintText = name
                    // The error stands outside the field, which a screen reader reads by itself.
                    if (problem != null) this.error(problem)
                },
        )
        FieldError(problem, kind = error?.javaClass)
    }
}

/**
 * Every character drawn as a dot. Each is replaced by itself, because the field maps the cursor and the
 * selection through its replacements: within one that spans the whole key, every place would be the same.
 */
private object MaskAll : OutputTransformation {
    override fun TextFieldBuffer.transformOutput() {
        for (i in 0 until length) replace(i, i + 1, "\u2022")
    }
}

/**
 * The number field, sized so its row stays as low as a two-line row. The 56dp of a standard text
 * field, inside a row's 12dp padding, makes an 80dp row for one short value, taller than any other
 * row on the page. At 48dp with 12dp inside, the value keeps its 24dp line, and the row keeps 8dp
 * above and below, which stays within the 72dp a row of two lines has at least. Under a larger font
 * the field grows with the line. The width holds the longest value a number row takes, seven digits,
 * and is counted in ems so that it does at every font size: a fixed one, since a field as wide as
 * its value would push the name about.
 */
private const val NUMBER_FIELD_EMS = 5
private val NUMBER_FIELD_HEIGHT = 48.dp
private val NUMBER_FIELD_INSET = 12.dp
private val NUMBER_FIELD_SIDE = 16.dp
private val NUMBER_ROW_PADDING = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
