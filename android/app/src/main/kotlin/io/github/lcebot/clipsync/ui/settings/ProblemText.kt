package io.github.lcebot.clipsync.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.lcebot.clipsync.ConfigProblem
import io.github.lcebot.clipsync.R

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
    is ConfigProblem.IsSelf -> stringResource(R.string.peer_is_self)
    ConfigProblem.NeedsAddress -> stringResource(R.string.peer_empty_last, stringResource(R.string.switch_direct))
    ConfigProblem.NoPath -> stringResource(R.string.paths_none)
    is ConfigProblem.NotInternalStorage -> stringResource(R.string.problem_internal_storage, problem.root)
    ConfigProblem.NotAFolder -> stringResource(R.string.problem_not_folder)
    ConfigProblem.NotDownloadOrDocuments -> stringResource(R.string.problem_download_documents)
    is ConfigProblem.BelowFileLimit -> stringResource(R.string.problem_lan_below_internet, "${problem.mb} MB")
}
