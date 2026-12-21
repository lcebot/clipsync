"""
ClipSync - what a setting may hold: reading the loose forms a hand-edited file can carry, and one
check per field.

The check_* functions mirror Config.kt's on the Android side one for one, including the wording of
the messages: the same rule explained two different ways is the same bug reported twice. They return
None when the value is good and a short lower-case phrase when it is not, so a caller can write
"port: " + problem.
"""
import ipaddress
import re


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


def normalise_peer(s: str) -> str:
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


def check_peer(s: str):
    """One entry of the peers list: a host name, an IPv4 literal or an IPv6 literal. Nothing here
    requires dynamic DNS; a static address, a LAN address, a .local name or a VPN address are all
    equally valid, and the service resolves them all the same way."""
    t = normalise_peer(s)
    if not t:
        return 'required'
    if '://' in t:
        return 'just the host or address, without http://'
    if '%' in t:
        return 'an interface name means nothing on another device'
    if _is_ip_literal(t):
        return None                                   # covers IPv4 and every IPv6 form
    # only now can a colon mean a port: an IPv6 literal is nothing but colons
    if re.fullmatch(r'.+:\d+', t):
        return 'the port has its own field'
    h = t[:-1] if t.endswith('.') else t              # a trailing dot is legal
    if len(h) > 253:
        return 'too long for a host name'
    for label in h.split('.'):
        if not label or len(label) > 63:
            return 'not a valid host name'
        if label.startswith('-') or label.endswith('-'):
            return 'not a valid host name'
        if not re.fullmatch(r'[a-z0-9-]+', label):
            return 'not a valid host name'
    return None


def _check_addresses(stored, *, allow_empty: bool, own=None):
    """
    A whole address list: every entry valid, no repeats, and optionally at least one entry.

    Used for both lists, which is the point: `peers` and `own_addresses` accept exactly the same
    things and must not drift into accepting different ones. They differ in two parameters only:
    the peer list needs an entry while `direct` is on, the own list never does; and a peer entry is
    additionally refused when it names this device.

    `own` is the normalised own-address list. Checking it here rather than at the call site keeps
    the rule in the same place as the rest, so the settings window and the service cannot disagree
    about it.
    """
    own = set(own or ())
    seen = []
    any_entry = False
    for s in as_list(stored):
        any_entry = True
        problem = check_peer(s)
        if problem is not None:
            return problem
        t = normalise_peer(s)
        if t in seen:
            return 'listed twice: ' + t
        if t in own:
            return 'that is this device: ' + t
        seen.append(t)
    if not any_entry and not allow_empty:
        return 'add an address, or turn direct connections off'
    return None


def check_range(s: str, low, high, unit: str = ''):
    """Integer in [low, high]; unit only decorates the message."""
    s = str(s).strip()
    if not s:
        return 'required'
    try:
        v = int(s)
    except ValueError:
        return 'must be a whole number'
    u = (' ' + unit) if unit else ''
    if v < low or v > high:
        return 'must be between {} and {}{}'.format(low, high, u)
    return None


def check_port(s: str):
    return check_range(s, 1, 65535)


def check_psk(s: str):
    s = str(s).strip()
    if not s:
        return 'required'
    if not re.fullmatch(r'[0-9a-fA-F]{64}', s):
        return 'must be 64 hex characters ({} given)'.format(len(s))
    return None


def _check_files_dir(s: str):
    """
    Unlike Android's, this is a real filesystem path: absolute, or relative to this folder.
    """
    s = str(s).strip()
    if not s:
        return 'required'
    # Only the characters Windows refuses outright, and only after a drive letter's colon has been
    # accounted for. Whether the folder exists is not checked on purpose: it is created at start-up,
    # and refusing to save a path on a drive that happens not to be mounted right now would be worse
    # than useless.
    tail = s[2:] if re.match(r'^[A-Za-z]:', s) else s
    bad = set('<>"|?*') & set(tail)
    if ':' in tail:
        bad.add(':')
    if bad:
        return 'cannot contain ' + ' '.join(sorted(bad))
    if any(ord(c) < 32 for c in s):
        return 'not a valid path'
    return None


def own_set(raw: dict) -> set:
    """This device's own addresses, normalised, as a set. The one place that spelling is decided, so
    that validation, dialling and the mDNS filter all agree on what counts as the same name."""
    return {normalise_peer(s) for s in as_list(raw.get('own_addresses', []))}


def is_self(address: str, own) -> bool:
    """Does this address name this device, as far as the declared list can tell?

    A string comparison on the normalised form, never a DNS lookup, because validation runs on every
    keystroke. It therefore catches the spellings that were declared and nothing else: a second name
    for the same host still reaches the handshake, where the session decides.
    """
    return normalise_peer(address) in (own if isinstance(own, (set, frozenset)) else set(own or ()))


def check_all(raw: dict, *, discovery: bool = None, direct: bool = None) -> dict:
    """
    Every field, as {key: problem} for the ones that fail. The two switches can be passed in by a UI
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
        'own_addresses': _check_addresses(raw.get('own_addresses', []), allow_empty=True),
        # Checked against the own list, so pasting this machine's own name into the peer list is
        # refused in the field rather than dialled, connected, handshaken and discarded. This is the
        # cheap half of the self-connection guard; the session comparison in HELLO remains the
        # authority, because a second name for the same host looks like any other name here.
        'peers': _check_addresses(peers, allow_empty=False, own=own_set(raw)) if direct else None,
    }
    if not discovery and not direct:
        # Same invariant as Config.from() on Android: with neither half enabled nothing can be
        # reached. Reported against peers because that is the half the user can act on here.
        problems['peers'] = 'add an address, or turn local network discovery on'
    return {k: v for k, v in problems.items() if v is not None}
