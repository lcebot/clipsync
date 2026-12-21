"""
ClipSync - Windows configuration: defaults, parsing, validation, and writing config.json.

**JSON, and configurator.py is the documentation.** The file underneath a settings window should be
the one that is cheapest to read and write correctly, using native types instead of strings-that-mean-
numbers, a real list instead of a comma-joined one, a parser from the standard library. A key written
twice, a BOM, a value containing a comma, an in-place rewrite that has to preserve comments: none of
it is a problem for a file that is not pretending to be prose.

**Nothing here migrates anything**; see the note above the field checks. No migration is written,
for anything, ever: old keys are simply not read, and the release notes say to set the devices up
again.

Split out of clipsync.py so that `configurator.py` can import the rules rather than restate them.
Importing clipsync.py is not an option for a settings window: it configures logging into the
service's own log file and registers a clipboard format on load, so merely opening the settings
would start writing to the running service's log.

**Importing this module must stay free of side effects.** No logging setup, no sockets, no
directories created, no named objects opened; nothing but constants, functions and classes. Two
processes import it.

The check_* functions mirror Config.kt's on the Android side one for one, including the wording of
the messages: the same rule explained two different ways is the same bug reported twice. They return
None when the value is good and a short lower-case phrase when it is not, so a caller can write
"port: " + problem.
"""
import contextlib
import ctypes
from ctypes import wintypes as wt
import glob
import ipaddress
import json
import msvcrt
import os
import re
import subprocess
import time

# Where the program and its files live.
#
# Packaged, the folder the user sees holds only the launcher, install.ps1, uninstall.ps1 and the
# received files. The runtime sits in app/, and the files the program writes for itself (config,
# log, install record) sit in data/, out of the way of anyone looking for the program. Nuitka gives
# every compiled module a __file__ inside app/, so the layout follows from that one fact, and
# `__compiled__` is how Nuitka marks a compiled module. From source, everything stays in app/,
# beside this file.
#
# realpath rather than abspath, because a packaged program sees its folder in 8.3 form
# (D:\Apps\#BACKG~1\...), and the long form is the one the log should show and the one Windows
# reports for running processes.
PACKAGED = "__compiled__" in globals()
CODE_DIR = os.path.dirname(os.path.realpath(__file__))
ROOT = os.path.dirname(CODE_DIR) if PACKAGED else CODE_DIR
DATA_DIR = os.path.join(ROOT, "data") if PACKAGED else CODE_DIR
# What the packaged ClipSync.exe is started with to run the service rather than the settings window.
# Here because the launcher, the settings window and nothing else need it, and both import this module.
SERVICE_FLAG = "--service"
CONFIG_PATH = os.path.join(DATA_DIR, "config.json")
# This installation's identity: an X25519 private key as 64 hex digits, created by clipsync_node on
# first need and never sent anywhere. Secret, so it is written like config.json (see write_private).
IDENTITY_PATH = os.path.join(DATA_DIR, "identity.key")
# Which devices have connected with which key (clipsync_trust). Holds key ids, not keys, so it is not
# secret.
TRUST_PATH = os.path.join(DATA_DIR, "trust.json")
LOG_PATH = os.path.join(DATA_DIR, "clipsync.log")
# Written by install.ps1 and read by uninstall.ps1; the settings window renames firewall rules in it,
# and write_private takes the service's account from it.
STATE_PATH = os.path.join(DATA_DIR, "install-state.json")

# Chunk size for file transfer. It lives here because Cfg.max_frame is derived from it; clipsync.py
# imports it back rather than keeping a second copy that could drift.
CHUNK = 512 * 1024

# Every key the service reads, with the value used when the file does not name it, in the type it is
# stored as. A missing key falls back to the value here, so a config.json that names only some keys
# still works. (No template is carried in the repository: config.json holds a real PSK and is
# ignored by git.)
DEFAULTS = {
    "port": 47521,
    "psk": "",
    # The key rotation schedule, persisted so it survives a restart: when the current key became
    # active, the successor that has been announced but not yet promoted, the ring of superseded
    # keys still accepted, the promotion deadline, and whether a peer has acknowledged the
    # successor. Read whether or not rotate is on, because the ring still applies: a device that
    # rotated and then had rotation turned off must go on accepting the keys it has already
    # superseded.
    "psk_rotate": True,
    "psk_since": 0,
    "psk_next": "",
    "psk_old": [],
    "psk_retire": 0,
    "psk_agreed": 0,
    "max_bytes": 1024 * 1024,
    "max_file_bytes": 10 * 1024 * 1024,
    "max_file_bytes_local": 100 * 1024 * 1024,
    "files_dir": "received",
    "keep_hours": 2,
    "keep_max_mb": 256,
    "discovery": True,
    "direct": False,
    "peers": [],
    # The names and literals that point at THIS machine, typically a domain a dynamic DNS client
    # here keeps pointed at it, but a static address or a LAN name serves as well. Two things read
    # it: validation refuses an entry typed into `peers` that matches one, and the dialler skips
    # such a target without opening a socket. Both are the cheap half of the self-connection guard,
    # since the authority is still the session exchanged in HELLO, because a second name for this host, or a
    # LAN address that happens to be this machine today, is not in the list and still reaches the
    # handshake. Matching is a string comparison on the normalised form (lower-cased, brackets
    # stripped) and never a DNS lookup, because validation runs on every keystroke.
    #
    # No switch of its own: empty already means "this device has no name of its own", and turning
    # such a list off could only cause the mistakes it exists to prevent.
    "own_addresses": [],
    "start_delay": 0,
    # Relay opt-out: do not be the LAN's relay for other devices. It is the power-saving control,
    # and it works by forcing this node's declared `persistent` to false, which takes it out of
    # everyone else's relay election, plus a refusal for any RELAY_ASK that arrives anyway. See
    # clipsync_node.declaration() and SyncState.on_relay_ask.
    "relay_opt_out": False,
}

# The order keys are written in. json.dump preserves insertion order, so this is also the order
# someone opening the file sees, which is worth keeping deliberate even though nothing parses by position.
KEY_ORDER = list(DEFAULTS)

TRUE_WORDS = ("1", "true", "yes", "on")


def as_hex_list(v) -> list:
    """The old-key ring: a JSON array of hex strings, or a comma-joined string."""
    if isinstance(v, (list, tuple)):
        return [str(x).strip().lower() for x in v if str(x).strip()]
    return [p.strip().lower() for p in str(v).split(",") if p.strip()]


def as_bool(v) -> bool:
    """Tolerant on purpose: the value is a real bool in config.json, but a hand-edit can hand this a
    string, and "0" is not falsey."""
    if isinstance(v, bool):
        return v
    return str(v).strip().lower() in TRUE_WORDS


def as_list(v) -> list:
    """The address lists are JSON arrays. A comma-joined string is still accepted, because someone
    editing the file by hand will write one sooner or later."""
    if isinstance(v, (list, tuple)):
        return [str(x).strip() for x in v if str(x).strip()]
    return [p.strip() for p in str(v).split(",") if p.strip()]


# ----------------------------------------------------------------------------- key rotation
# Mirrors Keys.kt on the Android side, with the same constants, same logic, and same field names in the file.
#
# A key is current for about a day: its successor is generated and announced at 12 hours and takes
# over at 24, or 12 hours later each time nobody has agreed to it yet. The ring then keeps it for
# seven more rotations, about a week, but only for the devices on its trust list (clipsync_trust),
# so a device that has been away for most of a week still gets back in with the key it left with,
# while somebody holding only a leaked old key gets nowhere.
PRE_RETIRE_MS = 12 * 3600_000
RETIRE_MS = 24 * 3600_000
EXTEND_MS = 12 * 3600_000
KEYRING = 7


class Schedule:
    """One device's view of its own key schedule. Immutable; every mutation returns a new one."""

    __slots__ = ("psk", "next", "old", "since", "retire_at", "agreed_at")

    def __init__(self, psk="", nxt="", old=None, since=0, retire_at=0, agreed_at=0):
        self.psk = (psk or "").strip().lower()
        self.next = (nxt or "").strip().lower()
        self.old = list(old) if old else []
        self.since = int(since)
        self.retire_at = int(retire_at)
        self.agreed_at = int(agreed_at)

    def accepted(self) -> list:
        """Every key that may authenticate an inbound connection, current first."""
        keys = []
        if self.psk:
            keys.append(self.psk)
        if self.next:
            keys.append(self.next)
        keys.extend(self.old)
        return keys

    def phase(self, now: int) -> str:
        if not self.psk:
            return "active"
        if now - self.since < PRE_RETIRE_MS:
            return "active"
        if not self.next:
            return "pre_retired"
        if self.retire_at == 0 or now < self.retire_at:
            return "pre_retired"
        return "due" if self.agreed_at > self.since else "stranded"

    def with_next(self, successor: str) -> "Schedule":
        return Schedule(self.psk, successor, self.old, self.since, self.since + RETIRE_MS, self.agreed_at)

    def agreed(self, now: int) -> "Schedule":
        """Record that a peer has confirmed our successor. **Idempotent, and that is the point.**

        `phase()` only asks whether `agreed_at > since`, so recording the agreement again changes
        nothing anyone reads, but `on_keys` persists and re-announces on any inequality between
        schedules, and both ends run this, so a naive update that bumped `agreed_at` every time would
        keep producing a "new" schedule and re-triggering a config rewrite and broadcast on every
        round trip for as long as the pre-retirement window lasts. Returning `self` once there is
        already an agreement is what lets the exchange go quiet.
        """
        if self.agreed_at > self.since:
            return self
        return Schedule(self.psk, self.next, self.old, self.since, self.retire_at, now)

    def extended(self) -> "Schedule":
        return Schedule(self.psk, self.next, self.old, self.since, self.retire_at + EXTEND_MS, self.agreed_at)

    def promoted(self, now: int) -> "Schedule":
        ring = [self.psk] + self.old
        return Schedule(self.next, "", ring[:KEYRING], now, 0, 0)

    def adopt(self, key: str, now: int) -> "Schedule":
        if key == self.psk:
            return self
        ring = ([self.psk] if self.psk else []) + [k for k in self.old if k != key]
        return Schedule(key, "", ring[:KEYRING], now, 0, 0)

    def would_adopt(self, their_psk: str) -> bool:
        """Would `reconcile` take this peer's key as ours, if it were allowed to?

        Exists so the caller can say *why* it refused without restating the branch conditions.
        """
        return bool(their_psk) and not (self.next and their_psk == self.next) \
            and their_psk != self.psk and their_psk not in self.old

    def reconcile(self, their_psk: str, their_next: str, now: int, trusted: bool) -> "Schedule":
        """Merge a peer's announced schedule into ours.

        `trusted` is whether the connection this arrived on authenticated with our *current* key or
        our successor, not merely with something in the ring. Only such a peer may hand us a key we
        have never seen (`adopt`). The ring exists because rotation assumes a superseded key may
        have leaked, so letting one authenticate an adopt would turn a temporary leak into permanent
        control of every device's key. A peer on an old key is behind; our own T_KEYS teaches it.
        """
        s = self
        if s.next and their_psk == s.next:
            s = s.agreed(now)
            if s.phase(now) == "due":
                s = s.promoted(now)
        elif trusted and their_psk != s.psk and their_psk not in s.old:
            s = s.adopt(their_psk, now)
        if their_psk == s.psk and their_next:
            if not s.next:
                s = s.with_next(their_next)
            elif s.next != their_next:
                winner = better_next(s.next, their_next)
                if winner != s.next:
                    s = s.with_next(winner)
            if s.next == their_next:
                s = s.agreed(now)
        return s

    def __eq__(self, other):
        """Value equality, **excluding `agreed_at`**.

        `agreed_at` is a timestamp of when something was confirmed, not part of what was confirmed,
        so excluding it here keeps a re-confirmation from looking like a change worth persisting and
        broadcasting on its own; a cheap backstop alongside `agreed()`'s own idempotence.

        The one transition that must still be seen as a change is the *first* agreement (0 ->
        non-zero, which moves `phase()` from STRANDED to DUE). `on_keys` therefore compares the
        fields it cares about explicitly rather than relying on this.
        """
        if not isinstance(other, Schedule):
            return NotImplemented
        return (self.psk == other.psk and self.next == other.next and self.old == other.old
                and self.since == other.since and self.retire_at == other.retire_at)

    def __ne__(self, other):
        return not self.__eq__(other)


def better_next(ours: str, theirs: str) -> str:
    if not ours:
        return theirs or ""
    if not theirs:
        return ours
    return ours if ours >= theirs else theirs


def schedule_from_raw(raw: dict) -> Schedule:
    """Build a Schedule from config.json fields.

    A missing activation time is treated as **now**, matching Config.schedule() on Android.
    Otherwise an existing key looks 55 years old and triggers immediate pre-retirement the
    moment rotation is enabled.

    **Malformed key material is dropped here rather than carried.** `psk` itself is validated by
    check_all before this is ever reached, but `psk_next` and `psk_old` are not, and a single
    non-hex entry in either bricks this device: it reaches `bytes.fromhex` on the inbound path and
    every accepted connection dies there. A bad successor is treated as "no successor" and a bad ring
    entry is left out: both are recoverable states the rotation machinery already knows, whereas a
    stored value nothing can parse is not.
    """
    since = int(raw.get("psk_since", 0) or 0)
    nxt = str(raw.get("psk_next", "")).strip().lower()
    if nxt and check_psk(nxt) is not None:
        nxt = ""
    return Schedule(
        psk=str(raw.get("psk", "")).strip().lower(),
        nxt=nxt,
        old=[k for k in as_hex_list(raw.get("psk_old", [])) if check_psk(k) is None],
        since=since if since else int(time.time() * 1000),
        retire_at=int(raw.get("psk_retire", 0) or 0),
        agreed_at=int(raw.get("psk_agreed", 0) or 0),
    )


def schedule_to_raw(s: Schedule) -> dict:
    """The schedule as the fields config.json holds. Not `psk_rotate`, which is the user's switch and
    may have been changed in the file since the service read it."""
    return {
        "psk": s.psk,
        "psk_next": s.next,
        "psk_old": s.old,
        "psk_since": s.since,
        "psk_retire": s.retire_at,
        "psk_agreed": s.agreed_at,
    }


def random_psk_hex() -> str:
    return os.urandom(32).hex()


def short_key(hex_key: str) -> str:
    if not hex_key:
        return "(none)"
    return hex_key[:8] + "…"


# ----------------------------------------------------------------------------- reading / writing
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
        with _retry_denied(open, path, encoding="utf-8-sig") as f:
            stored = json.load(f)
    except FileNotFoundError:
        stored = {}
    if not isinstance(stored, dict):
        raise ValueError("{}: expected a JSON object at the top level".format(path))
    raw.update(stored)
    return raw


# No migration is written, for anything, ever. This file reads what it finds and nothing else, and
# a key it does not recognise is a log line rather than a compatibility path. Every device needs
# updating together anyway when the protocol version changes, so the cost of a one-time
# reconfiguration is a few minutes, while migration code is a second, rarely exercised way to be
# wrong about a file whose cost is permanent.


class KeyReplaced(Exception):
    """The key in the file is not the one a new schedule was computed from."""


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
            raise KeyReplaced("the stored key was changed by another program")
    return write_config(schedule_to_raw(sched), path, check)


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
    beyond the values themselves; key documentation lives in configurator.py, not in this file.

    :param check: called with the settings as they are in the file, under the lock and before anything
                  is written; what it raises goes to the caller and leaves the file alone
    :return: "" or why the file could not be locked down, as write_private
    :raises OSError: when the file cannot be read or written
    :raises ValueError: when the file there is not valid JSON
    """
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with _exclusive(path):
        # A writer ended before its replace leaves its temporary file, keys included. Whoever holds the
        # lock is the only writer, so none of these belongs to a write under way.
        for left in glob.glob(glob.escape(path) + ".*.tmp"):
            with contextlib.suppress(OSError):
                os.remove(left)
        merged = read_config(path)
        if check is not None:
            check(merged)
        merged.update(values)
        ordered = {k: merged[k] for k in KEY_ORDER if k in merged}
        ordered.update({k: v for k, v in merged.items() if k not in ordered})   # nothing silently lost
        return write_private(path, json.dumps(ordered, indent=2, ensure_ascii=False) + "\n")


# How long a writer waits for the other process to finish its own write, which takes a fraction of a
# second.
LOCK_TIMEOUT_S = 5.0


@contextlib.contextmanager
def _exclusive(path: str):
    """
    Hold the lock on `path`, so that the settings window and the service take turns at reading,
    merging and replacing it. Without that, an Apply during a rotation could write back the schedule
    as it was before the rotation.

    The lock is on a file beside it, because every write puts a new file in the place of `path`. That
    file stays: deleting it would let one process lock the deleted file and another its successor.
    Windows releases the lock of a process that dies.

    :raises TimeoutError: when the other process keeps the lock for LOCK_TIMEOUT_S
    """
    deadline = time.monotonic() + LOCK_TIMEOUT_S
    fd = os.open(path + ".lock", os.O_RDWR | os.O_CREAT)
    try:
        while True:
            try:
                msvcrt.locking(fd, msvcrt.LK_NBLCK, 1)
                break
            except OSError:
                if time.monotonic() >= deadline:
                    raise TimeoutError("{} is in use by another process".format(os.path.basename(path)))
                time.sleep(0.02)
        try:
            yield
        finally:
            msvcrt.locking(fd, msvcrt.LK_UNLCK, 1)
    finally:
        os.close(fd)


def write_private(path: str, text: str, replace: bool = True) -> str:
    """
    Write a file that only SYSTEM, Administrators, this account and the service's account can open.

    Written to a temporary file in the same directory and moved into place, so a crash halfway
    through leaves the old file rather than half of the new one. The temporary file carries this
    process's id, so two processes never share one.

    The protection goes on while the temporary file is still empty, so the contents never sit under
    the folder's inherited ACL, and it has to go on with every write: each one makes a new file, which
    starts out with the folder's inheritable entries, and the move into place keeps them, because on
    NTFS "when you move a file or folder, the ACL is also moved and is not changed in any way"
    (https://learn.microsoft.com/en-us/troubleshoot/windows-client/windows-security/permissions-on-copying-moving-files).

    :param replace: False to leave a file that is already there alone and raise FileExistsError
    :return: "" when the file is locked down, otherwise the reason it is not. The write goes ahead
             either way: a readable file is a working file, and refusing to save a key because an ACL
             could not be tightened would trade a real problem for a theoretical one.
    """
    tmp = "{}.{}.tmp".format(path, os.getpid())
    try:
        with open(tmp, "w", encoding="utf-8") as f:
            problem = _protect(tmp)
            f.write(text)
        _retry_denied(os.replace if replace else os.rename, tmp, path)
    except BaseException:
        with contextlib.suppress(OSError):
            os.remove(tmp)
        raise
    return problem


def _retry_denied(action, *args, **kwargs):
    """
    Call a file operation, trying again for a moment while Windows denies it. A file that is open
    cannot be replaced, and one that is being replaced cannot be opened, so the settings window and
    the service each get in the way of the other for an instant.
    """
    deadline = time.monotonic() + 1.0
    while True:
        try:
            return action(*args, **kwargs)
        except PermissionError:
            if time.monotonic() >= deadline:
                raise
            time.sleep(0.02)


def install_state() -> dict:
    """
    install-state.json as install.ps1 and the settings window keep it.

    utf-8-sig, not utf-8, and this is a necessity rather than a precaution. install.ps1 writes this
    file with `Set-Content -Encoding UTF8`, and in Windows PowerShell 5.1, the PowerShell that ships
    with Windows and the one a double-clicked .ps1 gets, "any Unicode encoding, except UTF7, always
    creates a BOM"; `utf8NoBOM` does not exist before PowerShell 6
    (https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.core/about/about_character_encoding).
    So the first character is U+FEFF, which plain utf-8 would hand to json.load as a syntax error.
    utf-8-sig reads the file with or without the mark; the settings window writes plain utf-8, which
    both PowerShell scripts read back happily.

    :raises OSError: when the file is missing or unreadable
    :raises ValueError: when it does not hold a JSON object
    """
    with open(STATE_PATH, encoding="utf-8-sig") as f:
        state = json.load(f)
    if not isinstance(state, dict):
        raise ValueError("install-state.json does not hold an object")
    return state


# ----------------------------------------------------------------------------- locking a file down
# config.json holds the PSK in clear and identity.key this installation's private key, and a file
# created under %LOCALAPPDATA% or Program Files inherits an ACL that lets every account on the PC
# read it. SYSTEM is kept because services and backup software expect it, and Administrators because
# an administrator can take ownership anyway and pretending otherwise only makes the file hard to
# repair. The other accounts are the one the service runs as, which cannot start without reading these
# files, and the one writing them, which has to read them back. The two are one account except when the
# settings window runs elevated as another administrator, so the service's account comes from
# install-state.json, where install.ps1 records it as `for_user`.
#
# icacls rather than Get-Acl/Set-Acl, run directly rather than through PowerShell. Three reasons,
# and the first is the one that matters here:
#
#   * Neither the settings window nor the service runs elevated, and Set-Acl "changes the values in
#     the item's security descriptor to match the values in the AclObject parameter", the whole
#     descriptor Get-Acl returned, owner included. Writing an owner is a privileged operation that
#     these processes have no business attempting and no need for. icacls "displays or modifies
#     discretionary access control lists (DACLs)" and nothing else, and changing a DACL needs only
#     WRITE_DAC, which the file's owner, the user who created it, always has.
#     (https://learn.microsoft.com/en-us/powershell/module/microsoft.powershell.security/set-acl ,
#      https://learn.microsoft.com/en-us/windows-server/administration/windows-commands/icacls)
#   * No PowerShell means no `-Command` string to build. subprocess passes argv, so a path holding a
#     quote, a `$` or a backtick is a path.
#   * SIDs, not 'NT AUTHORITY\SYSTEM' and 'BUILTIN\Administrators'. Those are English names that have
#     to be looked up; S-1-5-18 (SYSTEM) and S-1-5-32-544 (Administrators) are the same on every
#     installation in every language. icacls documents the form: "SIDs may be in either numerical or
#     friendly name form. If you use a numerical form, affix the wildcard character * to the
#     beginning of the SID."
#
# /inheritancelevel:r is "disables inheritance and removes only inherited ACEs"; /grant:r replaces
# any explicit ACE for that principal instead of adding to it. Together they are the whole of what
# a Get-Acl / SetAccessRuleProtection / RemoveAccessRule / AddAccessRule sequence would do.
_SID_SYSTEM = "*S-1-5-18"
_SID_ADMINISTRATORS = "*S-1-5-32-544"


def current_account() -> str:
    """This user as DOMAIN\\user, which is what icacls wants and what the SID lookup will resolve.

    %USERDOMAIN% is the computer name on a workgroup PC and the domain on a joined one, the same
    two cases WindowsIdentity.Name covers, which is the form install.ps1 passes as -ForUser. The
    fallback to a bare %USERNAME% is for the case where the variable is missing: icacls resolves an
    unqualified name against the local machine, which is right far more often than it is wrong.
    """
    user = os.environ.get("USERNAME", "")
    domain = os.environ.get("USERDOMAIN") or os.environ.get("COMPUTERNAME")
    return "{}\\{}".format(domain, user) if domain and user else user


def _protect(path: str) -> str:
    """Lock `path` down to SYSTEM, Administrators, this account and the one the service runs as.
    Returns what lock_down does."""
    me = current_account()
    if not me:
        return "cannot tell which account this is"
    accounts = [me]
    try:
        owner = str(install_state().get("for_user") or "")
    except (OSError, ValueError):
        owner = ""                  # not installed by install.ps1: the service runs as this account
    if owner and owner.lower() != me.lower():
        accounts.append(owner)
    problem = lock_down(path, accounts)
    if problem and len(accounts) > 1:
        # A recorded account that has since been renamed or removed fails the whole call, which would
        # leave the file readable by everyone; this account alone still locks it down.
        lock_down(path, [me])
    return problem


def lock_down(path: str, accounts) -> str:
    """
    Let only SYSTEM, Administrators and `accounts` open `path`.

    :return: "" when it worked, otherwise icacls's reason. Never raises.
    """
    args = ["icacls", path, "/inheritancelevel:r",
            "/grant:r", _SID_SYSTEM + ":(F)", "/grant:r", _SID_ADMINISTRATORS + ":(F)"]
    for account in accounts:
        args += ["/grant:r", account + ":(F)"]
    try:
        result = subprocess.run(args, capture_output=True, text=True,
                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    except OSError as e:
        return str(e)
    if result.returncode == 0:
        return ""
    # icacls writes its failures to stderr and still prints a summary on stdout, so both are worth
    # looking at before giving up on a message.
    return (result.stderr or result.stdout).strip() or "icacls failed"


# ----------------------------------------------------------------------------- asking the service to leave
# The service waits on this event, says goodbye to its peers and exits; whoever wants it gone (the
# settings window, install.ps1, uninstall.ps1) sets the event first and ends the process by force only
# when it has not left shortly afterwards. A forced end runs no code in the service, so its peers
# would learn of it from a timeout.
#
# `Global\`, because the installer may be elevated from another account's session, and only one service
# runs on a PC, so one name is enough.
STOP_EVENT = "Global\\ClipSyncStop"
# Full access for SYSTEM, Administrators and the account that created the event. Without a descriptor
# an event gets the default one of its creator's token, which is sure to name only that account and
# SYSTEM. That covers the same user's settings window and elevated scripts, but not an administrator
# who typed a password over a standard user's shoulder, which is how install.ps1 is meant to be run
# there. No integrity label is needed: an unlabelled object counts as medium, which is the level the
# least privileged caller, the settings window, runs at.
_STOP_EVENT_SDDL = "D:(A;;GA;;;SY)(A;;GA;;;BA)(A;;GA;;;OW)"

_EVENT_MODIFY_STATE = 0x0002
_INFINITE = 0xFFFFFFFF


class _SecurityAttributes(ctypes.Structure):
    _fields_ = [("nLength", wt.DWORD), ("lpSecurityDescriptor", wt.LPVOID), ("bInheritHandle", wt.BOOL)]


_kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
_kernel32.CreateEventW.restype = wt.HANDLE
_kernel32.CreateEventW.argtypes = [ctypes.POINTER(_SecurityAttributes), wt.BOOL, wt.BOOL, wt.LPCWSTR]
_kernel32.OpenEventW.restype = wt.HANDLE
_kernel32.OpenEventW.argtypes = [wt.DWORD, wt.BOOL, wt.LPCWSTR]
_kernel32.SetEvent.argtypes = [wt.HANDLE]
_kernel32.ResetEvent.argtypes = [wt.HANDLE]
_kernel32.CloseHandle.argtypes = [wt.HANDLE]
_kernel32.LocalFree.argtypes = [wt.LPVOID]
_kernel32.WaitForSingleObject.restype = wt.DWORD
_kernel32.WaitForSingleObject.argtypes = [wt.HANDLE, wt.DWORD]


def create_stop_event():
    """
    Create STOP_EVENT, for the service. Returns its handle, to pass to wait_handle and to keep for the
    life of the process, because the scripts take the name being gone as the service being gone. None
    when Windows refuses, in which case the service can only be ended by force.
    """
    convert = ctypes.WinDLL("advapi32").ConvertStringSecurityDescriptorToSecurityDescriptorW
    convert.argtypes = [wt.LPCWSTR, wt.DWORD, ctypes.POINTER(wt.LPVOID), wt.LPVOID]
    descriptor = wt.LPVOID()
    if not convert(_STOP_EVENT_SDDL, 1, ctypes.byref(descriptor), None):    # 1 = SDDL_REVISION_1
        return None
    try:
        attributes = _SecurityAttributes(ctypes.sizeof(_SecurityAttributes), descriptor, False)
        handle = _kernel32.CreateEventW(ctypes.byref(attributes), True, False, STOP_EVENT)
    finally:
        _kernel32.LocalFree(descriptor)
    if handle:
        # The name can outlive the service that was asked to leave for as long as somebody else holds
        # it open, and then this is that same event, still set.
        _kernel32.ResetEvent(handle)
    return handle


def wait_handle(handle, timeout_s: float | None = None) -> bool:
    """Block until `handle`, an event or a process, is signalled. False when `timeout_s` runs out
    first (None waits for ever), and at once when `handle` is None."""
    timeout = _INFINITE if timeout_s is None else max(0, int(timeout_s * 1000))
    return bool(handle) and _kernel32.WaitForSingleObject(handle, timeout) == 0      # WAIT_OBJECT_0


def signal_stop() -> bool:
    """Ask the running service to leave. False when it cannot be asked: none is running, or it has no
    such event, or this account may not set it."""
    handle = _kernel32.OpenEventW(_EVENT_MODIFY_STATE, False, STOP_EVENT)
    if not handle:
        return False
    try:
        return bool(_kernel32.SetEvent(handle))
    finally:
        _kernel32.CloseHandle(handle)


# ----------------------------------------------------------------------------- field checks
def normalise_peer(s: str) -> str:
    """Trim, strip the brackets an IPv6 literal is often pasted in, lower-case. Matches
    Config.normalisePeer so that the two sides agree on what counts as the same entry."""
    t = s.strip().lower()
    if t.startswith("[") and t.endswith("]"):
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
        return "required"
    if "://" in t:
        return "just the host or address, without http://"
    if "%" in t:
        return "an interface name means nothing on another device"
    if _is_ip_literal(t):
        return None                                   # covers IPv4 and every IPv6 form
    # only now can a colon mean a port: an IPv6 literal is nothing but colons
    if re.fullmatch(r".+:\d+", t):
        return "the port has its own field"
    h = t[:-1] if t.endswith(".") else t              # a trailing dot is legal
    if len(h) > 253:
        return "too long for a host name"
    for label in h.split("."):
        if not label or len(label) > 63:
            return "not a valid host name"
        if label.startswith("-") or label.endswith("-"):
            return "not a valid host name"
        if not re.fullmatch(r"[a-z0-9-]+", label):
            return "not a valid host name"
    return None


def check_addresses(stored, *, allow_empty: bool, own=None):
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
            return "listed twice: " + t
        if t in own:
            return "that is this device: " + t
        seen.append(t)
    if not any_entry and not allow_empty:
        return "add an address, or turn direct connections off"
    return None


def check_range(s: str, low, high, unit: str = ""):
    """Integer in [low, high]; unit only decorates the message."""
    s = str(s).strip()
    if not s:
        return "required"
    try:
        v = int(s)
    except ValueError:
        return "must be a whole number"
    u = (" " + unit) if unit else ""
    if v < low or v > high:
        return "must be between {} and {}{}".format(low, high, u)
    return None


def check_port(s: str):
    return check_range(s, 1, 65535)


def check_psk(s: str):
    s = str(s).strip()
    if not s:
        return "required"
    if not re.fullmatch(r"[0-9a-fA-F]{64}", s):
        return "must be 64 hex characters ({} given)".format(len(s))
    return None


def check_files_dir(s: str):
    """
    Unlike Android's, this is a real filesystem path: absolute, or relative to this folder.
    """
    s = str(s).strip()
    if not s:
        return "required"
    # Only the characters Windows refuses outright, and only after a drive letter's colon has been
    # accounted for. Whether the folder exists is not checked on purpose: it is created at start-up,
    # and refusing to save a path on a drive that happens not to be mounted right now would be worse
    # than useless.
    tail = s[2:] if re.match(r"^[A-Za-z]:", s) else s
    bad = set('<>"|?*') & set(tail)
    if ":" in tail:
        bad.add(":")
    if bad:
        return "cannot contain " + " ".join(sorted(bad))
    if any(ord(c) < 32 for c in s):
        return "not a valid path"
    return None


def own_set(raw: dict) -> set:
    """This device's own addresses, normalised, as a set. The one place that spelling is decided, so
    that validation, dialling and the mDNS filter all agree on what counts as the same name."""
    return {normalise_peer(s) for s in as_list(raw.get("own_addresses", []))}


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
        discovery = as_bool(raw.get("discovery", True))
    if direct is None:
        direct = as_bool(raw.get("direct", False))
    peers = raw.get("peers", [])

    problems = {
        "port": check_port(raw.get("port", "")),
        "psk": check_psk(raw.get("psk", "")),
        "max_bytes": check_range(raw.get("max_bytes", ""), 1024, 64 * 1024 * 1024, "bytes"),
        "max_file_bytes": check_range(raw.get("max_file_bytes", ""), 1024 * 1024, 4096 * 1024 * 1024, "bytes"),
        "max_file_bytes_local": check_range(raw.get("max_file_bytes_local", ""), 1024 * 1024, 4096 * 1024 * 1024, "bytes"),
        "files_dir": check_files_dir(raw.get("files_dir", "")),
        "keep_hours": check_range(raw.get("keep_hours", ""), 0, 8760, "h"),
        "keep_max_mb": check_range(raw.get("keep_max_mb", ""), 0, 1024 * 1024, "MB"),
        "start_delay": check_range(raw.get("start_delay", ""), 0, 3600, "s"),
        "own_addresses": check_addresses(raw.get("own_addresses", []), allow_empty=True),
        # Checked against the own list, so pasting this machine's own name into the peer list is
        # refused in the field rather than dialled, connected, handshaken and discarded. This is the
        # cheap half of the self-connection guard; the session comparison in HELLO remains the authority,
        # because a second name for the same host looks like any other name here.
        "peers": check_addresses(peers, allow_empty=False, own=own_set(raw)) if direct else None,
    }
    if not discovery and not direct:
        # Same invariant as Config.from() on Android: with neither half enabled nothing can be
        # reached. Reported against peers because that is the half the user can act on here.
        problems["peers"] = "add an address, or turn local network discovery on"
    return {k: v for k, v in problems.items() if v is not None}


# ----------------------------------------------------------------------------- the parsed config
class Cfg:
    """The service's view of config.json: parsed, coerced and derived. Raises SystemExit on a config
    the service cannot run with, because that is exactly what should happen at start-up.

    **Three fields are mutable; everything else is a start-up snapshot.** `psk`, `psk_hex` and
    `keys` are rewritten by `SyncState.persist_schedule`, inside `state.lock` and nowhere else,
    because key rotation changes them while the process runs and the connection paths read them on
    every dial and every accept. Android reaches the same place by reloading Config after a save;
    this is the equivalent, needed so the rotation machinery's computed keys are actually the ones
    the connection paths use.

    A reader that needs a consistent pair (the accepted list *and* the current key, say) must take
    `state.lock` for the read: a rotation between the two reads hands back a mismatched combination.
    Anything else here is set once and safe to read without the lock."""

    def __init__(self, path: str = CONFIG_PATH):
        try:
            raw = read_config(path)
        except (ValueError, OSError) as e:
            raise SystemExit("{}: {}".format(os.path.basename(path), e))
        problems = check_all(raw)
        if problems:
            # No file at all is the first run, not a broken config, and it has a different answer:
            # run the settings window. Saying "psk: required" to someone who has never configured
            # anything names a field they have never seen.
            if not os.path.exists(path):
                raise SystemExit("No {} yet. Open ClipSync.exe".format(os.path.basename(path)))
            first = sorted(problems)[0]
            raise SystemExit("{}: {}: {}".format(os.path.basename(path), first, problems[first]))

        self.psk = bytes.fromhex(str(raw["psk"]).strip())
        self.psk_hex = str(raw["psk"]).strip().lower()
        self.rotate = as_bool(raw.get("psk_rotate", True))
        self.keys = schedule_from_raw(raw)
        self.port = int(raw["port"])
        self.max_bytes = int(raw["max_bytes"])
        self.max_file_bytes = int(raw["max_file_bytes"])
        self.max_file_bytes_local = int(raw["max_file_bytes_local"])
        self.files_dir = str(raw["files_dir"]).strip() or "received"
        self.files_dir = os.path.expandvars(os.path.expanduser(self.files_dir))
        if not os.path.isabs(self.files_dir):
            self.files_dir = os.path.join(ROOT, self.files_dir)
        self.keep_hours = float(raw["keep_hours"])                            # 0 = keep forever
        self.keep_max_bytes = int(float(raw["keep_max_mb"]) * 1024 * 1024)    # 0 = unlimited
        self.discovery = as_bool(raw["discovery"])
        self.direct = as_bool(raw["direct"])
        # Host names or literal addresses of peers to reach directly: this is what this PC dials,
        # and nothing else uses this list.
        # Empty when the switch is off, exactly as Config.from() does on Android: the
        # addresses stay in the file so they survive a round trip through the switch, but nothing
        # acts on them.
        self.peers = as_list(raw["peers"]) if self.direct else []
        # Always read, switch or no switch: it is what the node knows itself by, and that stays true
        # whether or not it is dialling anyone.
        self.own = own_set(raw)
        self.start_delay = int(raw["start_delay"])
        self.relay_opt_out = as_bool(raw.get("relay_opt_out", False))
        # largest frame we accept: a CHUNK, or a CLIP whose JSON escaping doubled the text
        self.max_frame = max(CHUNK, self.max_bytes * 2) + 64 * 1024

    @property
    def max_file_any(self) -> int:
        return max(self.max_file_bytes, self.max_file_bytes_local)
