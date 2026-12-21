"""
ClipSync - the keys this PC uses, and their rotation.
"""
import logging
import threading
import time

from clipsync.config import paths
from clipsync.config.checks import check_psk
from clipsync.config.schedule import EXTEND_MS, Schedule, random_psk_hex, short_key
from clipsync.config.settings import Cfg, KeyReplaced, save_schedule
from clipsync.network.channel import T_KEYS, SecureChannel
from clipsync.network.links import Links
from clipsync.security.identity import device, short_id
from clipsync.security.trust import TrustList

log = logging.getLogger('clipsync')


_ROTATION_CHECK_INTERVAL = 30   # seconds, same cadence as Android's heartbeat
# The shortest gap between two T_KEYS broadcasts. `agreed()`'s idempotence already keeps the
# reconciliation exchange self-limiting; this is a second line of defence, because a broadcast is
# also a full config write on every peer that reconciles, and nothing legitimate needs to announce
# twice in five seconds. The rotation clock ticks every 30 s, so it is never affected.
_ANNOUNCE_MIN_INTERVAL = 5


class KeyRotation:
    """
    The keys in force, the devices that may still use an old one, and the clock that replaces them.
    Mirrors KeyRotation.kt.
    """

    def __init__(self, cfg: Cfg, links: Links):
        self.links = links
        # Replaced as a whole, so a reader that takes it once has a consistent set of keys. A link's
        # thread takes it on every dial and every accept, because it outlives any number of rotations.
        self.schedule = cfg.keys
        self.rotate = cfg.rotate
        # Which devices may use which old key (clipsync.security.trust). Pruned to the schedule this
        # process starts with, since a key changed in the settings window takes its list with it.
        self.trust = TrustList(paths.TRUST_PATH)
        self.trust.prune(self.schedule)
        # Held across reading the schedule, computing the next one and persisting it, by on_keys on
        # every link's thread and by check on the rotation clock. Two of them starting
        # from the same schedule would each persist a result missing the other's change, such as a
        # key accepted from a peer dropped by a rotation computed from the list before it. Taken
        # outside the links' lock, and released before the announcement goes out.
        self.lock = threading.Lock()
        self.last_announce = 0.0     # monotonic time of the last T_KEYS broadcast (rate limit)
        self.last_announced = None   # (psk, since, next) of it; only exact repeats are damped

    def persist(self, sched: Schedule) -> bool:
        """Persist a new key schedule to config.json and put it in force. The caller holds `lock` since
        before it read the schedule this one was computed from. False when it could not be saved, and
        the schedule in force then stays in force."""
        try:
            problem = save_schedule(sched, computed_from=self.schedule.psk)
        except KeyReplaced as e:
            # The settings window saved a key of the user's, and the restart that follows picks it up.
            log.info('key schedule not saved: %s', e)
            return False
        except Exception as e:
            log.warning('rotation: could not save schedule: %s', e)
            return False
        if problem:
            log.warning('could not restrict who can read the settings file: %s', problem)
        self.schedule = sched
        # A key that has left the ring takes its list with it.
        self.trust.prune(sched)
        return True

    def note_link(self, ch: SecureChannel):
        """A control link's HELLO is in, its `device` matching its handshake: put it on the trust
        list of the key that handshake used, on whichever end dialled."""
        if ch.device == device():
            # Not refused, because a copied data folder is a working setup until somebody notices,
            # and the session tells the two apart everywhere it matters.
            log.warning('%s [%s] holds this PC\'s own identity key; was the data folder copied?',
                        ch.name, short_id(ch.session))
        self.trust.record(ch.matched_secret, ch.device)

    def current(self) -> bytes:
        """The key to dial with. The accepter tries its old keys for a device on their trust lists, so
        a peer that is ahead by a rotation still lets us in."""
        return bytes.fromhex(self.schedule.psk)

    def candidates(self, remote_static: bytes) -> list:
        """The keys a caller may use, once the handshake has told us who it is: the current key and the
        successor for anyone, an old key only for a device on its trust list."""
        return self.trust.candidates(self.schedule, remote_static)

    def send(self, ch: SecureChannel):
        """Send this device's key schedule to a peer."""
        s = self.schedule
        if not s.psk:
            return
        try:
            ch.send_json(T_KEYS, {'psk': s.psk, 'since': s.since, 'next': s.next})
        except Exception as e:
            log.info('could not send key schedule: %s', e)

    def announce(self):
        """Send T_KEYS to every connected peer, suppressing only *repeats* inside the window.

        A plain time window would be wrong: a real change that lands a second after the previous
        broadcast, a freshly generated successor say, would be swallowed and would not go out until
        the next phase change, possibly half a day later. So the window only suppresses an
        announcement whose content is identical to the last one. Matches KeyRotation.announceKeys().
        """
        now = time.monotonic()
        with self.links.lock:
            # The three fields the frame actually carries, not just (psk, next): the damping is meant
            # to suppress a *repeat*, and a repeat is a frame identical to the last one. `since`
            # moves on its own when a schedule is adopted from a peer that started the key earlier
            # than we thought, and a peer that never hears the corrected value keeps a key age that
            # is wrong in the direction that delays rotation. KeyRotation.announceKeys compares the
            # whole schedule for the same reason.
            what = (self.schedule.psk, self.schedule.since, self.schedule.next)
            if what == self.last_announced and now - self.last_announce < _ANNOUNCE_MIN_INTERVAL:
                return
            self.last_announce = now
            self.last_announced = what
            targets = list(self.links.clients)
        for c in targets:
            self.send(c)

    def on_keys(self, ch: SecureChannel, msg: dict):
        """A peer reported its key schedule. Reconcile, persist if changed, and reply with ours."""
        their_psk = str(msg.get('psk', '')).strip().lower()
        their_next = str(msg.get('next', '')).strip().lower()
        if not their_psk:
            return
        # Validated at the door. An authenticated peer could otherwise put anything at all in these two
        # fields, and a non-hex `psk_next` written to config.json bricks this device permanently: every
        # inbound connection builds its candidate key list from the ring, and one unparsable entry
        # makes all of them fail. Refusing the frame is cheap; recovering from the file is not.
        if check_psk(their_psk) is not None:
            log.warning('keys: %s sent a malformed psk, ignored', ch.name)
            return
        if their_next and check_psk(their_next) is not None:
            log.warning('keys: %s sent a malformed next key, ignored', ch.name)
            return
        with self.lock:
            before = self.schedule
            now = int(time.time() * 1000)
            # Which key this connection authenticated with decides whether the peer may hand us a key
            # we have never seen. A peer on a retired ring key is one we still talk to, because it is
            # on that key's trust list; the ring is what lets a device that was switched off for most
            # of a week back in, but rotation exists on the premise that a superseded key may have
            # leaked, so it does not get to name the next one.
            matched = (ch.matched_secret or b'').hex()
            trusted = bool(matched) and (matched == before.psk or (before.next and matched == before.next))
            if not trusted and before.would_adopt(their_psk):
                log.warning('keys: %s authenticated with a retired key; not adopting its psk', ch.name)
            after = before.reconcile(their_psk, their_next, now, trusted)
            # Compared field by field rather than with `!=`: Schedule equality deliberately ignores
            # `agreed_at`, and the first agreement (0 to non-zero, which moves phase() from stranded to
            # due) is a real change that must reach the file. Everything else about `agreed_at` is
            # noise that must not be treated as a change, or the two ends would keep re-announcing to
            # each other indefinitely.
            changed = (after.psk != before.psk or after.next != before.next or after.old != before.old
                       or after.since != before.since or after.retire_at != before.retire_at
                       or (before.agreed_at == 0 and after.agreed_at != 0))
            changed = changed and self.persist(after)
        if changed:
            log.info('key schedule reconciled with %s: psk=%s%s', ch.name,
                     short_key(after.psk),
                     ('' if not after.next else ' next=' + short_key(after.next)))
            self.announce()

    def check(self):
        """The rotation clock, called every ~30 s. Mirrors KeyRotation.checkRotation()."""
        if not self.rotate:
            return
        with self.lock:
            s = self.schedule
            if not s.psk:
                return
            now = int(time.time() * 1000)
            phase = s.phase(now)
            nxt = None
            if phase == 'pre_retired':
                if not s.next:
                    successor = random_psk_hex()
                    nxt = s.with_next(successor)
                    event = f'generated successor {short_key(successor)}, announcing to peers'
            elif phase == 'due':
                nxt = s.promoted(now)
                event = f'promoted successor to current key {short_key(nxt.psk)}'
            elif phase == 'stranded':
                nxt = s.extended()
                event = f'no peer agreed, extending deadline by {EXTEND_MS // 3600_000}h'
            saved = nxt is not None and self.persist(nxt)
        if saved:
            log.info('rotation: %s', event)
            self.announce()

    def run(self):
        """The thread that periodically checks whether a rotation action is due."""
        while True:
            try:
                self.check()
            except Exception as e:
                log.warning('rotation check failed: %s', e)
            time.sleep(_ROTATION_CHECK_INTERVAL)
