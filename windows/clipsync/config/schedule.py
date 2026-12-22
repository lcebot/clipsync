"""
ClipSync - the key schedule: which key is current, which comes next, and which old ones still count.

Mirrors Keys.kt on the Android side, with the same constants, same logic, and same field names in the
file.

A key is current for about a day: its successor is generated and announced at 12 hours and takes over
at 24, or 12 hours later each time nobody has agreed to it yet. The ring then keeps it for seven more
rotations, about a week, but only for the devices on its trust list (clipsync.security.trust), so a
device that has been away for most of a week still gets back in with the key it left with, while
somebody holding only a leaked old key gets nowhere.
"""
import os
import time

from clipsync.config.checks import as_hex_list, check_psk


PRE_RETIRE_MS = 12 * 3600_000
_RETIRE_MS = 24 * 3600_000
EXTEND_MS = 12 * 3600_000
KEYRING = 7


def now_ms() -> int:
    """The time of day in ms, as the settings, a clip's version and the frames hold it. It can be set at any
    time, so how long something takes is measured by time.monotonic() instead."""
    return int(time.time() * 1000)


def _better_next(ours: str, theirs: str) -> str:
    if not ours:
        return theirs or ''
    if not theirs:
        return ours
    return ours if ours >= theirs else theirs


class Schedule:
    """One device's view of its own key schedule. Immutable; every mutation returns a new one."""

    __slots__ = ('psk', 'next', 'old', 'since', 'retire_at', 'agreed_at')

    def __init__(self, psk='', nxt='', old=None, since=0, retire_at=0, agreed_at=0):
        self.psk = (psk or '').strip().lower()
        self.next = (nxt or '').strip().lower()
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
            return 'active'
        if now - self.since < PRE_RETIRE_MS:
            return 'active'
        if not self.next:
            return 'pre_retired'
        if self.retire_at == 0 or now < self.retire_at:
            return 'pre_retired'
        return 'due' if self.is_agreed else 'stranded'

    @property
    def is_agreed(self) -> bool:
        """Has a peer agreed to the successor of this key? An agreement older than the key was to another
        one."""
        return self.agreed_at > self.since

    def with_next(self, successor: str) -> 'Schedule':
        return Schedule(self.psk, successor, self.old, self.since, self.since + _RETIRE_MS, self.agreed_at)

    def agreed(self, now: int) -> 'Schedule':
        """Record that a peer has confirmed our successor. **Idempotent, and that is the point.**

        `phase()` only asks whether there is an agreement, so recording the agreement again changes
        nothing anyone reads, but `on_keys` persists and re-announces on any inequality between
        schedules, and both ends run this, so a naive update that bumped `agreed_at` every time would
        keep producing a "new" schedule and re-triggering a config rewrite and broadcast on every
        round trip for as long as the pre-retirement window lasts. Returning `self` once there is
        already an agreement is what lets the exchange go quiet.
        """
        if self.is_agreed:
            return self
        return Schedule(self.psk, self.next, self.old, self.since, self.retire_at, now)

    def extended(self) -> 'Schedule':
        return Schedule(self.psk, self.next, self.old, self.since, self.retire_at + EXTEND_MS, self.agreed_at)

    def promoted(self, now: int) -> 'Schedule':
        ring = [self.psk] + self.old
        return Schedule(self.next, '', ring[:KEYRING], now, 0, 0)

    def adopt(self, key: str, now: int) -> 'Schedule':
        if key == self.psk:
            return self
        ring = ([self.psk] if self.psk else []) + [k for k in self.old if k != key]
        return Schedule(key, '', ring[:KEYRING], now, 0, 0)

    def would_adopt(self, their_psk: str) -> bool:
        """Would `reconcile` take this peer's key as ours, if it were allowed to?

        Exists so the caller can say *why* it refused without restating the branch conditions.
        """
        return bool(their_psk) and not (self.next and their_psk == self.next) \
            and their_psk != self.psk and their_psk not in self.old

    def reconcile(self, their_psk: str, their_next: str, now: int, trusted: bool) -> 'Schedule':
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
            if s.phase(now) == 'due':
                s = s.promoted(now)
        elif trusted and their_psk != s.psk and their_psk not in s.old:
            s = s.adopt(their_psk, now)
        if their_psk == s.psk and their_next:
            if not s.next:
                s = s.with_next(their_next)
            elif s.next != their_next:
                winner = _better_next(s.next, their_next)
                if winner != s.next:
                    s = s.with_next(winner)
            if s.next == their_next:
                s = s.agreed(now)
        return s

    def __eq__(self, other):
        """Equal when nothing sets the two apart that is worth storing or announcing: the keys, the
        deadlines, and whether a peer has agreed.

        When a peer agreed is left out, because a second agreement says nothing the first did not. That
        one has is not: it is what lets the successor take over, and forgotten at a restart, the key would
        be extended instead.
        """
        if not isinstance(other, Schedule):
            return NotImplemented
        return (self.psk == other.psk and self.next == other.next and self.old == other.old
                and self.since == other.since and self.retire_at == other.retire_at
                and self.is_agreed == other.is_agreed)


def stored_time(raw: dict, key: str) -> int:
    """A time in config.json, in ms, or 0, which is "unknown", for one that is missing or no whole number."""
    try:
        return int(raw.get(key) or 0)
    except (TypeError, ValueError, OverflowError):
        return 0


def schedule_from_raw(raw: dict, written_at: int) -> Schedule:
    """Build a Schedule from config.json fields.

    A key with no activation time started at `written_at`, when the file was last written, as in
    Keys.Schedule.from() on Android. Without one it would look 55 years old and be pre-retired the
    moment rotation is enabled. The clock would make it new at every start of a device that cannot
    write the time down, and so never old enough to rotate, while the key is no newer than its file.

    **Malformed key material is dropped here rather than carried.** `psk` itself is validated by
    check_all before this is ever reached, but `psk_next` and `psk_old` are not, and a single
    non-hex entry in either bricks this device: it reaches `bytes.fromhex` on the inbound path and
    every accepted connection dies there. A bad successor is treated as "no successor" and a bad ring
    entry is left out: both are recoverable states the rotation machinery already knows, whereas a
    stored value nothing can parse is not. The times are unknown in that case, see stored_time.
    """
    since = stored_time(raw, 'psk_since')
    nxt = str(raw.get('psk_next', '')).strip().lower()
    if nxt and check_psk(nxt) is not None:
        nxt = ''
    return Schedule(
        psk=str(raw.get('psk', '')).strip().lower(),
        nxt=nxt,
        old=[k for k in as_hex_list(raw.get('psk_old', [])) if check_psk(k) is None],
        since=since or written_at,
        retire_at=stored_time(raw, 'psk_retire'),
        agreed_at=stored_time(raw, 'psk_agreed'),
    )


def schedule_to_raw(s: Schedule) -> dict:
    """The schedule as the fields config.json holds. Not `psk_rotate`, which is the user's switch and
    may have been changed in the file since the service read it."""
    return {
        'psk': s.psk,
        'psk_next': s.next,
        'psk_old': s.old,
        'psk_since': s.since,
        'psk_retire': s.retire_at,
        'psk_agreed': s.agreed_at,
    }


def random_psk_hex() -> str:
    return os.urandom(32).hex()


def short_key(hex_key: str) -> str:
    if not hex_key:
        return '(none)'
    return hex_key[:8] + '…'
