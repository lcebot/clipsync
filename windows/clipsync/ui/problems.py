"""
ClipSync - what went wrong, in the words the Android app uses for the same thing.
"""
import re

from clipsync.ui.text import t


def failure_text(error) -> str:
    """clipsync.network.pairing's failures in the words the Android app uses for the same outcomes."""
    text = str(error)
    if text.startswith('wrong code'):
        return t('pair_wrong_code')
    if text.startswith('could not reach'):
        return t('pair_unreachable')
    return t('pair_cannot_open', text)


# The checks in clipsync.config.checks speak the service's log language. These turn each into the
# sentence the Android app shows for the same problem; anything not listed passes through unchanged.
_PROBLEMS = [
    (r'required', lambda m, u: t('problem_required')),
    (r'must be a whole number', lambda m, u: t('problem_whole_number')),
    (r'must be between (\d+) and (\d+)\b.*',
     lambda m, u: t('problem_range', int(m.group(1)) // u, int(m.group(2)) // u)),
    (r'must be 64 hex characters \((\d+) given\)',
     lambda m, u: t('problem_psk_length', m.group(1)) if m.group(1) != '64' else t('problem_psk_hex')),
    (r'just the host or address, without http://', lambda m, u: t('problem_scheme')),
    (r'an interface name means nothing on another device', lambda m, u: t('problem_interface')),
    (r'the port has its own field', lambda m, u: t('problem_port_in_address')),
    (r'too long for a host name', lambda m, u: t('problem_host_too_long')),
    (r'not a valid host name', lambda m, u: t('problem_bad_host')),
    (r'cannot contain (.+)', lambda m, u: t('problem_path_chars', m.group(1))),
    (r'not a valid path', lambda m, u: t('problem_path_invalid')),
]


def problem_text(problem, unit: int = 1):
    """`problem` from clipsync.config.checks in the window's words, with a byte range re-expressed in
    the unit its field is typed in, since a byte count under a box labelled MB names numbers the
    user cannot see."""
    if problem is None:
        return None
    for pattern, render in _PROBLEMS:
        match = re.fullmatch(pattern, problem)
        if match:
            return render(match, unit)
    return problem
