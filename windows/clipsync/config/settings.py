"""
ClipSync - the settings: defaults, reading and writing config.json, and the service's view of it.

**JSON, and the settings window is the documentation.** The file underneath a settings window should be
the one that is cheapest to read and write correctly, using native types instead of strings-that-mean-
numbers, a real list instead of a comma-joined one, a parser from the standard library. A key written
twice, a BOM, a value containing a comma, an in-place rewrite that has to preserve comments: none of
it is a problem for a file that is not pretending to be prose.

**Nothing here migrates anything**; see the note below read_config. Keys it does not know are not
read, and the release notes say to set the devices up again.

**Importing this module must stay free of side effects.** No logging setup, no sockets, no
directories created, no named objects opened; nothing but constants, functions and classes. Two
processes import it.
"""
import contextlib
import glob
import json
import os

from clipsync.config.checks import as_bool, as_list, check_all, check_psk, own_set
from clipsync.config.paths import CONFIG_PATH, ROOT
from clipsync.config.private_file import exclusive, retry_denied, write_private
from clipsync.config.schedule import Schedule, schedule_from_raw, schedule_to_raw


# Chunk size for file transfer. It lives here because Cfg.max_frame is derived from it.
CHUNK = 512 * 1024

# Every key the service reads, with the value used when the file does not name it, in the type it is
# stored as. A missing key falls back to the value here, so a config.json that names only some keys
# still works. (No template is carried in the repository: config.json holds a real PSK and is
# ignored by git.)
DEFAULTS = {
    'port': 47521,
    'psk': '',
    # The key rotation schedule, persisted so it survives a restart: when the current key became
    # active, the successor that has been announced but not yet promoted, the ring of superseded
    # keys still accepted, the promotion deadline, and whether a peer has acknowledged the
    # successor. Read whether or not rotate is on, because the ring still applies: a device that
    # rotated and then had rotation turned off must go on accepting the keys it has already
    # superseded.
    'psk_rotate': True,
    'psk_since': 0,
    'psk_next': '',
    'psk_old': [],
    'psk_retire': 0,
    'psk_agreed': 0,
    'max_bytes': 1024 * 1024,
    'max_file_bytes': 10 * 1024 * 1024,
    'max_file_bytes_local': 100 * 1024 * 1024,
    'files_dir': 'received',
    'keep_hours': 2,
    'keep_max_mb': 256,
    'discovery': True,
    'direct': False,
    'peers': [],
    # The names and literals that point at THIS machine, typically a domain a dynamic DNS client here
    # keeps pointed at it, but a static address or a LAN name serves as well. Two things read it:
    # validation refuses an entry typed into `peers` that matches one, and the dialler skips such a
    # target without opening a socket. Both are the cheap half of the self-connection guard, since
    # the authority is still the session exchanged in HELLO, because a second name for this host, or
    # a LAN address that happens to be this machine today, is not in the list and still reaches the
    # handshake. Matching is a string comparison on the normalised form (lower-cased, brackets
    # stripped) and never a DNS lookup, because validation runs on every keystroke.
    #
    # No switch of its own: empty already means "this device has no name of its own", and turning
    # such a list off could only cause the mistakes it exists to prevent.
    'own_addresses': [],
    'start_delay': 0,
    # Relay opt-out: do not be the LAN's relay for other devices. It is the power-saving control,
    # and it works by forcing this node's declared `persistent` to false, which takes it out of
    # everyone else's relay election, plus a refusal for any RELAY_ASK that arrives anyway. See
    # clipsync.security.identity.declaration() and RelayServing.on_ask.
    'relay_opt_out': False,
}

# The order keys are written in. json.dump preserves insertion order, so this is also the order
# someone opening the file sees, which is worth keeping deliberate even though nothing parses by
# position.
_KEY_ORDER = list(DEFAULTS)


def read_config(path: str = CONFIG_PATH) -> dict:
    """
    DEFAULTS overlaid with whatever the file names.

    A missing file is not an error: it means every default, which is what a first run should see. A
    file that is not valid JSON *is* an error and is raised, because the alternative, starting on
    defaults, would quietly ignore a PSK the user believes is set and then fail to connect, which is
    a far worse hour to spend than reading one parse error.

    utf-8-sig, because Notepad and PowerShell's Set-Content both write a BOM and json.loads chokes
    on one.
    """
    raw = dict(DEFAULTS)
    try:
        with retry_denied(open, path, encoding='utf-8-sig') as f:
            stored = json.load(f)
    except FileNotFoundError:
        stored = {}
    if not isinstance(stored, dict):
        raise ValueError('{}: expected a JSON object at the top level'.format(path))
    raw.update(stored)
    return raw


# No migration is written, for anything, ever. This file reads what it finds and nothing else, and
# a key it does not recognise is a log line rather than a compatibility path. Every device needs
# updating together anyway when the protocol version changes, so the cost of a one-time
# reconfiguration is a few minutes, while migration code is a second, rarely exercised way to be
# wrong about a file whose cost is permanent.


class KeyReplaced(Exception):
    """The key in the file is not the one a new schedule was computed from."""


def write_config(values: dict, path: str = CONFIG_PATH, check=None) -> str:
    """
    Write some settings, keeping the rest of the file as it is.

    **`values` is a patch, not a document.** The function reads the existing file and merges
    `values` over it before writing, so a caller may pass only the fields it owns, which means the
    settings window need not know about fields it does not display, such as the key rotation state
    (`psk_since`, `psk_next`, `psk_old`, `psk_retire`, `psk_agreed`). Keeping the merge here, inside
    the one function every writer goes through, means the invariant holds regardless of what any
    given caller remembers to do; an invariant kept by one function is kept, an invariant kept by
    every caller is kept only until the next caller.

    Whole-file rewrite rather than an in-place edit because there is nothing that needs preserving
    beyond the values themselves; the settings window documents the keys, not this file.

    :param check: called with the settings as they are in the file, under the lock and before anything
                  is written; what it raises goes to the caller and leaves the file alone
    :return: "" or why the file could not be locked down, as write_private
    :raises OSError: when the file cannot be read or written
    :raises ValueError: when the file there is not valid JSON
    """
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with exclusive(path):
        # A writer ended before its replace leaves its temporary file, keys included. Whoever holds the
        # lock is the only writer, so none of these belongs to a write under way.
        for left in glob.glob(glob.escape(path) + '.*.tmp'):
            with contextlib.suppress(OSError):
                os.remove(left)
        merged = read_config(path)
        if check is not None:
            check(merged)
        merged.update(values)
        ordered = {k: merged[k] for k in _KEY_ORDER if k in merged}
        ordered.update({k: v for k, v in merged.items() if k not in ordered})   # nothing silently lost
        return write_private(path, json.dumps(ordered, indent=2, ensure_ascii=False) + '\n')


def save_schedule(sched: Schedule, computed_from: str, path: str = CONFIG_PATH) -> str:
    """Write a new key schedule, leaving every other setting alone.

    The equivalent of Config.save() on Android. The PSK field itself changes when a promotion swaps
    the key, so it is included. Does NOT raise on a missing file; every field has a default.

    `computed_from` is the key the caller was on when it worked the schedule out. Between Apply in the
    settings window and the restart that follows, the service still holds the key that Apply has just
    replaced, and a rotation computed from it would write that key back.

    :raises KeyReplaced: when the file holds another key, in which case nothing is written
    :return: as write_config
    """

    def check(stored: dict):
        if schedule_from_raw(stored).psk != computed_from:
            raise KeyReplaced('the stored key was changed by another program')

    return write_config(schedule_to_raw(sched), path, check)


class ConfigError(Exception):
    """The settings are ones the service cannot run with. The message says which and why."""


class NoConfigYet(ConfigError):
    """There is no settings file, which is a first run and not a broken one."""


def frame_limit(max_text: int) -> int:
    """
    The largest frame accepted by a node that takes texts of up to `max_text` bytes: a CHUNK, or a CLIP
    whose JSON escaping doubled the text.

    Escaping can make a text of control characters six times as long. A sender therefore holds the
    finished frame against this number as well, because the receiver ends the link over a larger one.
    Config.frameLimit on Android computes the same.
    """
    return max(CHUNK, max_text * 2) + 64 * 1024


class Cfg:
    """The service's view of config.json: parsed, coerced and derived. Raises ConfigError on a config
    the service cannot run with.

    A snapshot from start-up, `keys` included. The keys in force are KeyRotation's `schedule`, which
    starts from it and moves on while the process runs.
    """

    def __init__(self, path: str = CONFIG_PATH):
        try:
            raw = read_config(path)
        except (ValueError, OSError) as e:
            raise ConfigError('{}: {}'.format(os.path.basename(path), e)) from None
        problems = check_all(raw)
        if problems:
            # No file at all is the first run, not a broken config, and it has a different answer:
            # run the settings window. Saying "psk: required" to someone who has never configured
            # anything names a field they have never seen.
            if not os.path.exists(path):
                raise NoConfigYet('No {} yet. Open ClipSync.exe'.format(os.path.basename(path)))
            first = sorted(problems)[0]
            raise ConfigError('{}: {}: {}'.format(os.path.basename(path), first, problems[first]))

        self.rotate = as_bool(raw.get('psk_rotate', True))
        self.keys = schedule_from_raw(raw)
        self.port = int(raw['port'])
        self.max_bytes = int(raw['max_bytes'])
        self.max_file_bytes = int(raw['max_file_bytes'])
        self.max_file_bytes_local = int(raw['max_file_bytes_local'])
        self.files_dir = str(raw['files_dir']).strip() or 'received'
        self.files_dir = os.path.expandvars(os.path.expanduser(self.files_dir))
        if not os.path.isabs(self.files_dir):
            self.files_dir = os.path.join(ROOT, self.files_dir)
        self.keep_hours = float(raw['keep_hours'])                            # 0 = keep forever
        self.keep_max_bytes = int(float(raw['keep_max_mb']) * 1024 * 1024)    # 0 = unlimited
        self.discovery = as_bool(raw['discovery'])
        self.direct = as_bool(raw['direct'])
        # Host names or literal addresses of peers to reach directly: this is what this PC dials,
        # and nothing else uses this list.
        # Empty when the switch is off, exactly as Config.from() does on Android: the
        # addresses stay in the file so they survive a round trip through the switch, but nothing
        # acts on them.
        self.peers = as_list(raw['peers']) if self.direct else []
        # Always read, switch or no switch: it is what the node knows itself by, and that stays true
        # whether or not it is dialling anyone.
        self.own = own_set(raw)
        self.start_delay = int(raw['start_delay'])
        self.relay_opt_out = as_bool(raw.get('relay_opt_out', False))
        self.max_frame = frame_limit(self.max_bytes)

    @property
    def max_file_any(self) -> int:
        return max(self.max_file_bytes, self.max_file_bytes_local)


def key_text(psk) -> str:
    """A key as it is compared and stored: hex is case-blind, and the field strips its edges."""
    return str(psk or '').strip().lower()


def stored_key() -> str:
    """The valid key the file on disk holds, or "" when it holds none."""
    try:
        psk = key_text(read_config().get('psk', ''))
    except (ValueError, OSError):
        return ''
    return psk if check_psk(psk) is None else ''


def stored_port():
    """The port in the file on disk, or None if it cannot be read, which is not an error here:
    a first Apply has no old port, and nothing that follows from one applies."""
    try:
        value = read_config().get('port')
        return int(str(value).strip())
    except (ValueError, TypeError, OSError, AttributeError):
        return None
