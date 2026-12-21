"""
ClipSync - the trust list: which devices have connected with which key.

Rotation assumes a superseded key may have leaked, and the ring keeps superseded keys acceptable for
about a week so a device that missed some rotations can still get back in. The trust list is what
reconciles the two: a ring key is tried only for a device that has already completed a control link
with it, so a leaked old key alone gets nobody in, while one of the user's own devices that was away
still catches up. The current key and its successor stay open to any device, since every device
holding them was handed them by this network, and a link on either adds the device to that key's
list.

Stored per key, under a key id (`sha256(b"clipsync key id" + key)[:16]` in hex) so the file holds no
key material and needs no protection. At most _MAX_DEVICES devices per key, the least recently recorded
going first. A key's list goes when the key leaves the schedule.

The service is the only writer: it reads the file once and writes it whole, through a temporary
file and os.replace, whenever a list changes. Pairing records nothing, because a paired device holds
the current key, which is open to anyone, and its first control link puts it on the list seconds
later by the ordinary rule.

The Android side keeps the same list, in the same file format, by the same rules.
"""
import hashlib
import json
import logging
import os
import threading

from clipsync.security.noise import fingerprint

log = logging.getLogger('clipsync')


_MAX_DEVICES = 32


def _key_id(key: bytes) -> str:
    return hashlib.sha256(b'clipsync key id' + key).digest()[:16].hex()


class TrustList:
    def __init__(self, path: str):
        self.path = path
        self._lock = threading.Lock()
        self._keys = self._read()    # key id: devices, least recently recorded first

    # -- the file --
    def _read(self) -> dict:
        try:
            with open(self.path, encoding='utf-8') as f:
                raw = json.load(f)
            keys = raw.get('keys') if isinstance(raw, dict) and raw.get('v') == 1 else None
            if not isinstance(keys, dict):
                raise ValueError('not a version 1 trust list')
            return {str(k): [str(d) for d in v][-_MAX_DEVICES:]
                    for k, v in keys.items() if isinstance(v, list)}
        except FileNotFoundError:
            return {}
        except (OSError, ValueError) as e:
            # Starting empty costs a pairing for a device that comes back on an old key, and only
            # that; the current key and its successor need no list.
            log.warning('trust: cannot read %s (%s); starting with an empty list', self.path, e)
            return {}

    def _write(self):
        """Under the lock."""
        tmp = self.path + '.tmp'
        try:
            os.makedirs(os.path.dirname(self.path) or '.', exist_ok=True)
            with open(tmp, 'w', encoding='utf-8') as f:
                json.dump({'v': 1, 'keys': self._keys}, f, indent=1)
                f.write('\n')
            os.replace(tmp, self.path)
        except OSError as e:
            log.warning('trust: could not save %s: %s', self.path, e)

    # -- the rule --
    def candidates(self, sched, remote_static: bytes) -> list:
        """
        The keys a responder tries for a link from the device with this identity, in order: the
        current key, the successor, then each ring key whose list holds that device, newest first.

        :param sched: the clipsync.config.schedule.Schedule in force
        """
        device = fingerprint(remote_static)
        with self._lock:
            out = []
            for h in sched.accepted():
                try:
                    key = bytes.fromhex(h)
                except ValueError:
                    # One malformed entry must not fail the whole accept: skipping it costs one peer
                    # that happens to hold that key, while failing here would refuse every inbound
                    # connection this device would ever see.
                    log.warning('keys: skipping a malformed key in the schedule (%s...)', h[:8])
                    continue
                if h in (sched.psk, sched.next) or device in self._keys.get(_key_id(key), ()):
                    out.append(key)
            return out

    def record(self, key: bytes, device: str) -> None:
        """`device` completed a control link with `key`. Saved only when the set changed."""
        kid = _key_id(key)
        with self._lock:
            devices = self._keys.setdefault(kid, [])
            known = device in devices
            if known:
                devices.remove(device)
            devices.append(device)
            del devices[:-_MAX_DEVICES]
            if not known:
                self._write()

    def prune(self, sched) -> None:
        """Drop the lists of keys that are not the current key, the successor or in the ring."""
        keep = set()
        for h in sched.accepted():
            try:
                keep.add(_key_id(bytes.fromhex(h)))
            except ValueError:
                pass
        with self._lock:
            gone = [k for k in self._keys if k not in keep]
            for k in gone:
                del self._keys[k]
            if gone:
                self._write()
