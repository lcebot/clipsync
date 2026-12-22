"""
ClipSync - what a setting may hold: reading the loose forms a hand-edited file can carry, and one
check per field.

The check_* functions mirror ConfigChecks.kt's on the Android side one for one. They return None when
the value is good and a Problem when it is not, which the log prints as it is and the settings window
words for itself (clipsync.ui.problems).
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


@dataclasses.dataclass(frozen=True)
class Amount:
    """How much a clip of files is, or how much one may be: bytes in total, and a number of files. It is
    within a limit when it is over neither. Android's Amount is the same."""
    size: int
    count: int

    def within(self, limit: 'Amount') -> bool:
        return self.size <= limit.size and self.count <= limit.count

    def fits(self, limit: 'Amount', lifted: bool) -> bool:
        """`within`, for a clip whose limits the user may have lifted, which MOST is not one of."""
        return self.within(MOST if lifted else limit)

    def both(self, other: 'Amount') -> 'Amount':
        """The limit where both this one and `other` apply."""
        return Amount(min(self.size, other.size), min(self.count, other.count))

    def __str__(self):
        return f'{self.count} file(s), {self.size} bytes'


# What no clip of files exceeds, whatever the settings say and whoever lifts them. It bounds everything
# that is done once per file of a clip, so that code can be written for a few hundred of them and need not
# be made ready for more.
MOST = Amount(4096 * 1024 * 1024, 256)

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
    ConfigChecks.normalisePeer so that the two sides agree on what counts as the same entry."""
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


def check_addresses(entries) -> list:
    """
    The peer list, as one Problem or None for each entry, in order.

    A blank entry is a problem, because the settings window keeps one row of the list while `direct` is
    on. A repeat is reported on the second entry: the first is not wrong, and marking both would leave no
    clue which to change. An address of this device is no problem: it cannot be told by its spelling, and
    the dialler finds out by the `device` the handshake proves.
    """
    out, seen = [], set()
    for s in entries:
        t = _normalise_peer(s)
        problem = _check_peer(s)
        if problem is None and t in seen:
            problem = Problem(ProblemKind.LISTED_TWICE, (t,))
        if problem is None:
            seen.add(t)
        out.append(problem)
    return out


def _check_list(stored):
    """The whole peer list as config.json holds it: the first problem in it, or that it is empty."""
    entries = as_list(stored)
    if not entries:
        return Problem(ProblemKind.NO_ADDRESS)
    return next((p for p in check_addresses(entries) if p is not None), None)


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


# What each number in the file may be: the least, the most and the unit. The settings window checks
# against the same table.
RANGES = {
    'max_bytes': (1024, 64 * 1024 * 1024, 'bytes'),
    'max_file_bytes': (1024 * 1024, MOST.size, 'bytes'),
    'max_file_bytes_local': (1024 * 1024, MOST.size, 'bytes'),
    'max_files': (1, MOST.count, ''),
    'keep_hours': (0, 8760, 'h'),
    'keep_max_mb': (0, 1024 * 1024, 'MB'),
    'start_delay': (0, 3600, 's'),
}


# The ports after the one ClipSync listens on that the provider of a pairing searches. A bounded search,
# and bounded is the point: install.ps1 opens exactly this range, so a port outside it would be found
# free, bound, advertised, and then silently unreachable behind the firewall, which is the worst of the
# three possible failures. Android has no such problem and simply asks the OS for any free port, which is
# why the two ends are asymmetric here and the asymmetry is not a bug: the port is advertised in the TXT
# record, so the joiner never needs to guess it.
PAIR_PORT_SPAN = 8


def check_port(s: str):
    # Room for the ports after it. The same on Android, because the port travels with the key.
    return check_range(s, 1, 65535 - PAIR_PORT_SPAN)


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
    # refusing to save a path on a drive that happens not to be mounted right now would be worse than
    # useless, and another folder stands in for it meanwhile, see clipsync.files.cache.
    tail = s[2:] if re.match(r'^[A-Za-z]:', s) else s
    bad = set('<>"|?*') & set(tail)
    if ':' in tail:
        bad.add(':')
    if bad:
        return Problem(ProblemKind.BAD_CHARACTERS, (' '.join(sorted(bad)),))
    if any(ord(c) < 32 for c in s):
        return Problem(ProblemKind.BAD_FOLDER)
    return None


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
        **{key: check_range(raw.get(key, ''), *limits) for key, limits in RANGES.items()},
        'files_dir': _check_files_dir(raw.get('files_dir', '')),
        # The list is not used while direct connections are off, and a form that hides it then could not
        # show what is wrong in it.
        'peers': _check_list(peers) if direct else None,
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
