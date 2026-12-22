"""
ClipSync - what a setting may hold: reading the loose forms a hand-edited file can carry, and one
check per field.

The check_* functions mirror Config.kt's on the Android side one for one. They return None when the
value is good and a Problem when it is not, which the log prints as it is and the settings window words
for itself (clipsync.ui.problems).
"""
import dataclasses
import enum
import ipaddress
import re


class ProblemKind(enum.Enum):
    """What can be wrong with a setting. The value is the sentence the log prints, a lower-case phrase
    that can follow "port: ", with a place for each of the problem's values."""
    REQUIRED = 'required'
    NOT_WHOLE_NUMBER = 'must be a whole number'
    OUT_OF_RANGE = 'must be between {} and {}{}'                  # low, high, the unit with a space before it
    BELOW_INTERNET = 'must be at least max_file_bytes, which is {} bytes'
    BAD_PSK = 'must be 64 hex characters ({} given)'
    WITH_SCHEME = 'just the host or address, without http://'
    INTERFACE_NAME = 'an interface name means nothing on another device'
    PORT_IN_ADDRESS = 'the port has its own field'
    HOST_TOO_LONG = 'too long for a host name'
    BAD_HOST_NAME = 'not a valid host name'
    LISTED_TWICE = 'listed twice: {}'
    OWN_ADDRESS = 'that is this device: {}'
    NO_ADDRESS = 'add an address, or turn direct connections off'
    NO_PATH = 'add an address, or turn local network discovery on'
    BAD_CHARACTERS = 'cannot contain {}'
    BAD_FOLDER = 'not a valid path'


@dataclasses.dataclass(frozen=True)
class Problem:
    """Why a value is refused: the kind, and what its sentence names."""
    kind: ProblemKind
    values: tuple = ()

    def __str__(self):
        return self.kind.value.format(*self.values)


_TRUE_WORDS = ('1', 'true', 'yes', 'on')


def as_hex_list(v) -> list:
    """The old-key ring: a JSON array of hex strings, or a comma-joined string."""
    if isinstance(v, (list, tuple)):
        return [str(x).strip().lower() for x in v if str(x).strip()]
    return [p.strip().lower() for p in str(v).split(',') if p.strip()]


def as_bool(v) -> bool:
    """Tolerant on purpose: the value is a real bool in config.json, but a hand-edit can hand this a
    string, and "0" is not falsey."""
    if isinstance(v, bool):
        return v
    return str(v).strip().lower() in _TRUE_WORDS


def as_list(v) -> list:
    """The address lists are JSON arrays. A comma-joined string is still accepted, because someone
    editing the file by hand will write one sooner or later."""
    if isinstance(v, (list, tuple)):
        return [str(x).strip() for x in v if str(x).strip()]
    return [p.strip() for p in str(v).split(',') if p.strip()]


def _normalise_peer(s: str) -> str:
    """Trim, strip the brackets an IPv6 literal is often pasted in, lower-case. Matches
    Config.normalisePeer so that the two sides agree on what counts as the same entry."""
    t = s.strip().lower()
    if t.startswith('[') and t.endswith(']'):
        t = t[1:-1]
    return t


def _is_ip_literal(s: str) -> bool:
    try:
        ipaddress.ip_address(s)
        return True
    except ValueError:
        return False


def _check_peer(s: str):
    """One entry of the peers list: a host name, an IPv4 literal or an IPv6 literal. Nothing here
    requires dynamic DNS; a static address, a LAN address, a .local name or a VPN address are all
    equally valid, and the service resolves them all the same way."""
    t = _normalise_peer(s)
    if not t:
        return Problem(ProblemKind.REQUIRED)
    if '://' in t:
        return Problem(ProblemKind.WITH_SCHEME)
    if '%' in t:
        return Problem(ProblemKind.INTERFACE_NAME)
    if _is_ip_literal(t):
        return None                                   # covers IPv4 and every IPv6 form
    # only now can a colon mean a port: an IPv6 literal is nothing but colons
    if re.fullmatch(r'.+:\d+', t):
        return Problem(ProblemKind.PORT_IN_ADDRESS)
    h = t[:-1] if t.endswith('.') else t              # a trailing dot is legal
    if len(h) > 253:
        return Problem(ProblemKind.HOST_TOO_LONG)
    for label in h.split('.'):
        if not re.fullmatch(r'[a-z0-9-]{1,63}', label) or label.startswith('-') or label.endswith('-'):
            return Problem(ProblemKind.BAD_HOST_NAME)
    return None


def check_addresses(entries, *, allow_empty: bool, own=()) -> list:
    """
    A list of addresses, as one Problem or None for each entry, in order.

    Used for both lists, which is the point: `peers` and `own_addresses` accept exactly the same
    things and must not drift into accepting different ones. They differ in two parameters only:
    a blank entry is a problem in the peer list, which the settings window keeps one row of while
    `direct` is on, and not in the own list, which may be empty; and a peer entry is additionally
    refused when it names this device.

    A repeat is reported on the second entry: the first is not wrong, and marking both would leave no
    clue which to change. `own` is the normalised own-address list.
    """
    out, seen = [], set()
    for s in entries:
        t = _normalise_peer(s)
        problem = None if allow_empty and not t else _check_peer(s)
        if problem is None and t in seen:
            problem = Problem(ProblemKind.LISTED_TWICE, (t,))
        elif problem is None and t in own:
            problem = Problem(ProblemKind.OWN_ADDRESS, (t,))
        if problem is None and t:
            seen.add(t)
        out.append(problem)
    return out


def _check_list(stored, *, allow_empty: bool, own=()):
    """A whole address list as config.json holds it: the first problem in it, or that it is empty and
    may not be."""
    entries = as_list(stored)
    if not entries and not allow_empty:
        return Problem(ProblemKind.NO_ADDRESS)
    return next((p for p in check_addresses(entries, allow_empty=allow_empty, own=own) if p is not None), None)


def check_range(s: str, low, high, unit: str = ''):
    """Integer in [low, high]; unit only decorates the log's sentence."""
    s = str(s).strip()
    if not s:
        return Problem(ProblemKind.REQUIRED)
    try:
        v = int(s)
    except ValueError:
        return Problem(ProblemKind.NOT_WHOLE_NUMBER)
    if v < low or v > high:
        return Problem(ProblemKind.OUT_OF_RANGE, (low, high, ' ' + unit if unit else ''))
    return None


def check_port(s: str):
    return check_range(s, 1, 65535)


def check_psk(s: str):
    s = str(s).strip()
    if not s:
        return Problem(ProblemKind.REQUIRED)
    if not re.fullmatch(r'[0-9a-fA-F]{64}', s):
        return Problem(ProblemKind.BAD_PSK, (len(s),))
    return None


def _check_files_dir(s: str):
    """
    Unlike Android's, this is a real filesystem path: absolute, or relative to this folder.
    """
    s = str(s).strip()
    if not s:
        return Problem(ProblemKind.REQUIRED)
    # Only the characters Windows refuses outright, and only after a drive letter's colon has been
    # accounted for. Whether the folder exists is not checked on purpose: it is created at start-up,
    # and refusing to save a path on a drive that happens not to be mounted right now would be worse
    # than useless.
    tail = s[2:] if re.match(r'^[A-Za-z]:', s) else s
    bad = set('<>"|?*') & set(tail)
    if ':' in tail:
        bad.add(':')
    if bad:
        return Problem(ProblemKind.BAD_CHARACTERS, (' '.join(sorted(bad)),))
    if any(ord(c) < 32 for c in s):
        return Problem(ProblemKind.BAD_FOLDER)
    return None


def own_set(raw: dict) -> set:
    """This device's own addresses, normalised, as a set. The one place that spelling is decided, so
    that validation, dialling and the mDNS filter all agree on what counts as the same name."""
    return {_normalise_peer(s) for s in as_list(raw.get('own_addresses', []))}


def is_self(address: str, own) -> bool:
    """Does this address name this device, as far as the declared list can tell?

    A string comparison on the normalised form, never a DNS lookup, because validation runs on every
    keystroke. It therefore catches the spellings that were declared and nothing else: a second name
    for the same host still reaches the handshake, where the session decides.
    """
    return _normalise_peer(address) in (own if isinstance(own, (set, frozenset)) else set(own or ()))


def check_all(raw: dict, *, discovery: bool = None, direct: bool = None) -> dict:
    """
    Every field, as {key: Problem} for the ones that fail. The two switches can be passed in by a UI
    that holds them as checkboxes; left out, they are read from the values.

    `direct` is a stored key here and not merely "the list is non-empty", matching Android. Without
    it there is no way to turn the list off without deleting it, and a settings window that cleared
    the addresses the moment the box was unticked would be throwing away work on a click.
    """
    if discovery is None:
        discovery = as_bool(raw.get('discovery', True))
    if direct is None:
        direct = as_bool(raw.get('direct', False))
    peers = raw.get('peers', [])

    problems = {
        'port': check_port(raw.get('port', '')),
        'psk': check_psk(raw.get('psk', '')),
        'max_bytes': check_range(raw.get('max_bytes', ''), 1024, 64 * 1024 * 1024, 'bytes'),
        'max_file_bytes': check_range(raw.get('max_file_bytes', ''), 1024 * 1024, 4096 * 1024 * 1024, 'bytes'),
        'max_file_bytes_local': check_range(raw.get('max_file_bytes_local', ''), 1024 * 1024, 4096 * 1024 * 1024,
                                            'bytes'),
        'files_dir': _check_files_dir(raw.get('files_dir', '')),
        'keep_hours': check_range(raw.get('keep_hours', ''), 0, 8760, 'h'),
        'keep_max_mb': check_range(raw.get('keep_max_mb', ''), 0, 1024 * 1024, 'MB'),
        'start_delay': check_range(raw.get('start_delay', ''), 0, 3600, 's'),
        # Neither list is used while direct connections are off, and a form that hides them then could not
        # show what is wrong in them.
        'own_addresses': _check_list(raw.get('own_addresses', []), allow_empty=True) if direct else None,
        # Checked against the own list, so pasting this machine's own name into the peer list is
        # refused in the field rather than dialled, connected, handshaken and discarded. This is the
        # cheap half of the self-connection guard; the session comparison in HELLO remains the
        # authority, because a second name for the same host looks like any other name here.
        'peers': _check_list(peers, allow_empty=False, own=own_set(raw)) if direct else None,
    }
    if not problems['max_file_bytes'] and not problems['max_file_bytes_local']:
        # As on Android: a device on the LAN is never the one a copy is too large for while one on the
        # internet can take it.
        internet = int(raw['max_file_bytes'])
        if int(raw['max_file_bytes_local']) < internet:
            problems['max_file_bytes_local'] = Problem(ProblemKind.BELOW_INTERNET, (internet,))
    if not discovery and not direct:
        # Same invariant as Config.from() on Android: with neither half enabled nothing can be
        # reached. Reported against peers because that is the half the user can act on here.
        problems['peers'] = Problem(ProblemKind.NO_PATH)
    return {k: v for k, v in problems.items() if v is not None}
