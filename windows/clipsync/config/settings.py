"""
ClipSync - the settings: defaults, reading and writing config.json, and the service's view of it.

**JSON, and the settings window is the documentation.** The file underneath a settings window should be
the one that is cheapest to read and write correctly, using native types instead of strings-that-mean-
numbers, a real list instead of a comma-joined one, a parser from the standard library. A key written
twice, a value containing a comma, an in-place rewrite that has to preserve comments: none of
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

from clipsync.config.checks import Amount, as_bool, as_list, check_all, check_psk
from clipsync.config.paths import CONFIG_PATH, ROOT
from clipsync.config.private_file import exclusive, retry_denied, write_private
from clipsync.config.schedule import Schedule, now_ms, schedule_from_raw, schedule_to_raw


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
    'max_files': 10,
    'files_dir': 'received',
    'keep_hours': 2,
    'keep_max_mb': 256,
    'discovery': True,
    'direct': False,
    'peers': [],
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
    a far worse hour to spend than reading one parse error. So is one in another encoding than UTF-8, or
    with a byte order mark, which nothing here writes.
    """
    raw = dict(DEFAULTS)
    try:
        with retry_denied(open, path, encoding='utf-8') as f:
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

    A file that is not valid JSON is set aside as config.json.bad, and `values` go over the defaults.

    :param check: called with the settings as they are in the file, under the lock and before anything
                  is written; what it raises goes to the caller and leaves the file alone
    :return: "" or why the file could not be locked down, as write_private
    :raises OSError: when the file cannot be read or written
    :raises ValueError: when the file there is not valid JSON and `check` is given
    """
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with exclusive(path):
        # A writer ended before its replace leaves its temporary file, keys included. Whoever holds the
        # lock is the only writer, so none of these belongs to a write under way.
        for left in glob.glob(glob.escape(path) + '.*.tmp'):
            with contextlib.suppress(OSError):
                os.remove(left)
        try:
            merged = read_config(path)
        except ValueError:
            # Nothing in it can be read, so there is nothing to merge with. Whoever asks for a check is
            # after what the file holds, and has nothing to say about one that holds nothing.
            if check is not None:
                raise
            retry_denied(os.replace, path, path + '.bad')
            merged = dict(DEFAULTS)
        if check is not None:
            check(merged)
        merged.update(values)
        ordered = {k: merged[k] for k in _KEY_ORDER if k in merged}
        ordered.update({k: v for k, v in merged.items() if k not in ordered})   # nothing silently lost
        return write_private(path, json.dumps(ordered, indent=2, ensure_ascii=False) + '\n')


def key_text(psk) -> str:
    """A key as it is compared and stored: hex is case-blind, and the field strips its edges."""
    return str(psk or '').strip().lower()


def save_schedule(sched: Schedule, computed_from: str, path: str = CONFIG_PATH) -> str:
    """Write a new key schedule, leaving every other setting alone.

    The equivalent of ConfigFile.saveIf() on Android. The PSK field itself changes when a promotion
    swaps the key, so it is included. Does NOT raise on a missing file; every field has a default.

    `computed_from` is the key the caller was on when it worked the schedule out. Between Apply in the
    settings window and the restart that follows, the service still holds the key that Apply has just
    replaced, and a rotation computed from it would write that key back.

    :raises KeyReplaced: when the file holds another key, in which case nothing is written
    :return: as write_config
    """

    def check(stored: dict):
        if key_text(stored.get('psk')) != computed_from:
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


def _written_at(path: str) -> int:
    """When a file was last written, in ms, or now when there is none."""
    try:
        return int(os.path.getmtime(path) * 1000)
    except OSError:
        return now_ms()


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
        self.keys = schedule_from_raw(raw, _written_at(path))
        self.port = int(raw['port'])
        self.max_bytes = int(raw['max_bytes'])
        self.max_file_bytes = int(raw['max_file_bytes'])
        self.max_file_bytes_local = int(raw['max_file_bytes_local'])
        self.max_files = int(raw['max_files'])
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
        self.start_delay = int(raw['start_delay'])
        self.relay_opt_out = as_bool(raw.get('relay_opt_out', False))
        self.max_frame = frame_limit(self.max_bytes)

    def file_limit(self, lan: bool) -> Amount:
        """What this node takes and sends at once over a link of either kind. The one for the LAN is the
        larger, as check_all makes sure, so a clip over it goes nowhere."""
        return Amount(self.max_file_bytes_local if lan else self.max_file_bytes, self.max_files)


def stored_key() -> str:
    """The valid key the file on disk holds, or "" when it holds none."""
    try:
        psk = key_text(read_config().get('psk', ''))
    except (ValueError, OSError):
        return ''
    return psk if check_psk(psk) is None else ''


def stored_discovery() -> bool:
    """Whether the file on disk, and so the service, has local network discovery on. True for one that
    cannot be read, which nothing here is to write over."""
    try:
        return as_bool(read_config().get('discovery', True))
    except (ValueError, OSError):
        return True


def stored_port():
    """The port in the file on disk, or None if it cannot be read, which is not an error here:
    a first Apply has no old port, and nothing that follows from one applies."""
    try:
        value = read_config().get('port')
        return int(str(value).strip())
    except (ValueError, TypeError, OSError, AttributeError):
        return None
