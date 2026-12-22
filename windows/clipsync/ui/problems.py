"""
ClipSync - what went wrong, in the words the Android app uses for the same thing.
"""
from clipsync.config.checks import Problem, ProblemKind
from clipsync.ui.text import t


def failure_text(error) -> str:
    """clipsync.network.pairing's failures in the words the Android app uses for the same outcomes."""
    # Not at the top: that module loads OpenSSL, and the window must open on a PC where that fails. By
    # the time pairing has failed it is loaded.
    from clipsync.network.pairing import Unreachable, WrongCode
    if isinstance(error, WrongCode):
        return t('pair_wrong_code')
    if isinstance(error, Unreachable):
        return t('pair_unreachable')
    return t('pair_cannot_open', error)


# The sentence for each kind of problem a single field or a row of a list can have. The other kinds are
# about the peer list as a whole and the two switches, and SettingsForm words those.
_TEXT_KEYS = {
    ProblemKind.REQUIRED: 'problem_required',
    ProblemKind.NOT_WHOLE_NUMBER: 'problem_whole_number',
    ProblemKind.OUT_OF_RANGE: 'problem_range',
    ProblemKind.BELOW_INTERNET: 'problem_lan_below_internet',
    ProblemKind.LISTED_TWICE: 'peer_duplicate',
    ProblemKind.OWN_ADDRESS: 'peer_is_self',
    ProblemKind.BAD_PSK: 'problem_psk_length',
    ProblemKind.WITH_SCHEME: 'problem_scheme',
    ProblemKind.INTERFACE_NAME: 'problem_interface',
    ProblemKind.PORT_IN_ADDRESS: 'problem_port_in_address',
    ProblemKind.HOST_TOO_LONG: 'problem_host_too_long',
    ProblemKind.BAD_HOST_NAME: 'problem_bad_host',
    ProblemKind.BAD_CHARACTERS: 'problem_path_chars',
    ProblemKind.BAD_FOLDER: 'problem_path_invalid',
}


def problem_text(problem: Problem | None, unit: int = 1):
    """`problem` from clipsync.config.checks in the window's words, with a byte range re-expressed in
    the unit its field is typed in, since a byte count under a box labelled MB names numbers the
    user cannot see."""
    if problem is None:
        return None
    key, values = _TEXT_KEYS.get(problem.kind), problem.values
    if key is None:
        return str(problem)
    if problem.kind is ProblemKind.OUT_OF_RANGE:
        values = [bound // unit for bound in values[:2]]
    elif problem.kind is ProblemKind.BELOW_INTERNET:
        values = ['%d MB' % (values[0] // unit)]
    elif problem.kind is ProblemKind.BAD_PSK and values == (64,):
        key = 'problem_psk_hex'             # the length is right, so a character is wrong
    return t(key, *values)
