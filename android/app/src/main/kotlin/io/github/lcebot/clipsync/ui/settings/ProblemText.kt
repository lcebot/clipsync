@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.clipsync.ui.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.config.ConfigProblem
import io.github.lcebot.clipsync.ui.common.CrossfadeLabel
import io.github.lcebot.clipsync.ui.common.Reveal

/**
 * What is wrong with the text field above, folding open under it and closed again. The field's own
 * supporting slot would either add its line in one frame or hold it open while nothing is wrong. The
 * text is set as in that slot.
 *
 * @param kind what sort of problem it is, where its text also counts what is being typed
 */
@Composable
internal fun FieldError(problem: String?, kind: Any? = problem) {
    Reveal(problem?.let { it to kind }) { shown ->
        NoteExchange(shown, kind = { it.second }) { (text, _) ->
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(SUPPORTING_PADDING),
            )
        }
    }
}

/**
 * The line under a field or beside one, in which one [note] takes the place of another: they fade over
 * each other while the line takes the new one's height, at the pace of the [Reveal] that folds it open
 * and closed. A note of the same [kind] as the one before changes in place: a count in it goes with every
 * key pressed, and a fade each time would be a flicker.
 */
@Composable
internal fun <T> NoteExchange(note: T, kind: (T) -> Any? = { it }, content: @Composable (T) -> Unit) {
    CrossfadeLabel(
        targetState = note,
        resize = MaterialTheme.motionScheme.defaultSpatialSpec(),
        alignment = Alignment.TopStart,
        label = "note",
        // A text field asks for this slot's height at its full width before it measures it. Filling that
        // width keeps the two the same size, so neither starts the resize over.
        modifier = Modifier.fillMaxWidth(),
        contentKey = kind,
        content = content,
    )
}

/** The insets of a Material text field's supporting text. */
private val SUPPORTING_PADDING = PaddingValues(start = 16.dp, top = 4.dp, end = 16.dp)

/**
 * What a field says about a refused value. The unit of a range is left out because the field's label
 * already names it. The address problems that also reach a row from live validation share that row's
 * wording, so a save the file refuses reads the same as the form's own check.
 */
@Composable
fun problemText(problem: ConfigProblem): String = when (problem) {
    ConfigProblem.Required -> stringResource(R.string.problem_required)
    ConfigProblem.NotWholeNumber -> stringResource(R.string.problem_whole_number)
    is ConfigProblem.OutOfRange -> stringResource(R.string.problem_range, problem.min, problem.max)
    is ConfigProblem.PskLength -> stringResource(R.string.problem_psk_length, problem.given)
    ConfigProblem.PskNotHex -> stringResource(R.string.problem_psk_hex)
    ConfigProblem.WithScheme -> stringResource(R.string.problem_scheme)
    ConfigProblem.InterfaceName -> stringResource(R.string.problem_interface)
    ConfigProblem.PortInAddress -> stringResource(R.string.problem_port_in_address)
    ConfigProblem.HostTooLong -> stringResource(R.string.problem_host_too_long)
    ConfigProblem.BadHostName -> stringResource(R.string.problem_bad_host)
    is ConfigProblem.ListedTwice -> stringResource(R.string.peer_duplicate)
    ConfigProblem.NeedsAddress -> stringResource(R.string.peer_empty_last, stringResource(R.string.switch_direct))
    ConfigProblem.NoPath -> stringResource(R.string.paths_none)
    is ConfigProblem.NotInternalStorage -> stringResource(R.string.problem_internal_storage, problem.root)
    ConfigProblem.NotAFolder -> stringResource(R.string.problem_not_folder)
    ConfigProblem.NotDownloadOrDocuments -> stringResource(R.string.problem_download_documents)
    is ConfigProblem.BelowFileLimit -> stringResource(R.string.problem_lan_below_internet, "${problem.mb} MB")
}
