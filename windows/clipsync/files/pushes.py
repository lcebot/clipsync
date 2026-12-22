"""
ClipSync - the files on their way out.

A `Push` is one file on its way out to one peer. It is live until it has sent everything, or is
`stopped`: by the peer's ABORT, by a newer clip here, or by the peer's link closing. One that a peer
pulls from stays in the table while it is stopped, so that the peer's other data connections are refused
too, until its next WANT.

`Pushes` holds the table of them and sends the bytes over the data connections this end of a link opens.
The connections a peer opens to pull are answered in clipsync.files.serving, which counts them in here.
"""
import logging
import os
import struct
import threading

from clipsync.config.settings import CHUNK, Cfg
from clipsync.files.cache import FileCache
from clipsync.files.fetches import Fetches
from clipsync.files.partial import expand, nchunks, stripes
from clipsync.network.channel import T_ABORT, T_CHUNK, T_END, close_quietly
from clipsync.network.key_rotation import KeyRotation
from clipsync.network.link import LinkConnection, data_connection

log = logging.getLogger('clipsync')


class Push:
    """One file on its way out to one peer. Pushes.lock guards the fields."""

    __slots__ = ('over', 'streams', 'stopped')

    def __init__(self, over: LinkConnection | None = None, streams: int = 0):
        self.over = over                      # the link the peer asked for it on, where that is known
        self.streams = streams                # what is sending: one push thread, or each pull it answers
        self.stopped = False


class Pushes:
    """
    Every file on its way to a peer.

    `lock` guards the table and the fields of what is in it. It is never held across a socket write or
    a call into another object.
    """

    def __init__(self, cfg: Cfg, cache: FileCache, keys: KeyRotation, relay_serving, fetches: Fetches):
        self.cfg, self.cache, self.keys = cfg, cache, keys
        self.relay_serving, self.fetches = relay_serving, fetches
        self.lock = threading.Lock()
        self.table: dict[tuple, Push] = {}           # by (sha, the peer's device)

    def pushing(self, sha: str, peer: str) -> bool:
        """Is this file on its way out to `peer`?"""
        with self.lock:
            p = self.table.get((sha, peer))
            return p is not None and not p.stopped

    def stop_to(self, sha: str, peer: str):
        """A peer called off what this device sends it."""
        with self.lock:
            p = self.table.get((sha, peer))
            if p is not None:
                p.stopped = True

    def stop(self, sha: str):
        """Stop sending `sha`, whoever it goes to."""
        with self.lock:
            for (moving, _), p in self.table.items():
                if moving == sha:
                    p.stopped = True

    def link_gone(self, ch: LinkConnection):
        """The peer of `ch` is gone, so what goes out to it stops: it keeps what it has and asks for the
        rest when it is back."""
        with self.lock:
            for key in [k for k in self.table if k[1] == ch.device]:
                self.table.pop(key).stopped = True

    # -- data connections this end opens (one half of drives_transfer) --
    def wanted(self, sha: str, ranges, control: LinkConnection):
        """A peer wants a file we offered (or that we have): whoever drives the link moves the
        bytes."""
        # Streaming relay: a file we accepted to relay may still be arriving and not be in the cache
        # yet, but we can forward it chunk by chunk as it lands, which is what
        # Serving does. An ABORT here on the control connection would end that before the data
        # connection got the chance, degrading the relay to store-and-forward and doubling the
        # end-to-end time for every relayed file. Asked before the cache, because a finished file is in
        # there before its fetch is over, so one of the two always knows it.
        arriving = self.relay_serving.relaying(sha) and self.fetches.fetching(sha) is not None
        path = self.cache.get(sha)
        if path is None and not arriving:
            log.warning('%s wants %s but it is not in the cache any more', control.name, sha[:12])
            control.send_json(T_ABORT, {'sha256': sha, 'reason': 'not available any more'})
            return
        key = (sha, control.device)
        drives = control.drives_transfer()
        with self.lock:
            p = self.table.get(key)
            if p is not None and p.over not in (None, control):
                # The peer is on a newer link, so what was going out on the old one reaches nobody: its
                # streams can hang until TCP gives up on them.
                p.stopped = True
            sending = p is not None and not p.stopped and p.streams > 0
            if not sending:
                # A fresh start: the WANT takes back whatever this peer called off.
                if drives and path is None:
                    self.table.pop(key, None)
                else:
                    p = self.table[key] = Push(control, streams=1 if drives else 0)
        if not drives:
            # The other end opens the streams on this link: it will PULL, and Serving answers.
            log.info('%s wants %s: waiting for its data connections', control.name, sha[:12])
        elif sending:
            log.info('%s wants %s: already sending it', control.name, sha[:12])
        elif path is None:
            # We drive, but the bytes are not all here yet. There is nothing to push; the waiter
            # will be offered the file again by offer_to_waiters when it completes.
            log.info('%s wants %s: still receiving it ourselves', control.name, sha[:12])
        else:
            threading.Thread(target=self._push, args=(p, key, path, ranges, control),
                             daemon=True, name='clipsync-push').start()

    def _push(self, p: Push, key: tuple, path: str, ranges, control: LinkConnection):
        """Send the chunks a peer asked for over data connections we open."""
        sha = key[0]
        try:
            idxs = expand(ranges, nchunks(os.path.getsize(path)))
            if not idxs:
                return
            dealt = stripes(idxs)
            log.info('pushing %s to %s: %d chunk(s) over %d connection(s)',
                     os.path.basename(path), control.name, len(idxs), len(dealt))
            threads = [threading.Thread(target=self._worker, args=(p, control, sha, path, mine),
                                        daemon=True, name='clipsync-push') for mine in dealt]
            for t in threads:
                t.start()
            for t in threads:
                t.join()
        except Exception as e:
            log.warning('push of %s failed: %s', sha[:12], e)
        finally:
            with self.lock:
                p.streams = 0
                if self.table.get(key) is p:
                    del self.table[key]

    def _worker(self, p: Push, control: LinkConnection, sha: str, path: str, mine: list):
        ch = None
        try:
            ch = data_connection(control, sha, self.cfg, self.keys.current())
            with open(path, 'rb') as f:
                for idx in mine:
                    if p.stopped:
                        return
                    f.seek(idx * CHUNK)
                    ch.send(T_CHUNK, struct.pack('>I', idx) + f.read(CHUNK))
            ch.send_json(T_END, {'sha256': sha})
            # The peer may answer ABORT while we were pushing; a short wait drains it, and an
            # EOF or a timeout here is the ordinary ending.
            ch.sock.settimeout(0.5)
            try:
                ch.recv()
            except Exception:
                pass
        except Exception as e:
            if not p.stopped:
                log.info('push stream for %s failed: %s', sha[:12], e)
        finally:
            if ch is not None:
                close_quietly(ch.sock)

    # -- data connections a peer opens (the other half), which Serving answers --
    def join(self, key: tuple) -> Push:
        """One more data connection on which a peer pulls a file from here, counted into its Push."""
        with self.lock:
            p = self.table.get(key)
            if p is None:
                p = self.table[key] = Push()
            p.streams += 1
            return p

    def leave(self, key: tuple, p: Push):
        """A connection counted by `join` is done."""
        with self.lock:
            p.streams -= 1
            if not p.streams and not p.stopped and self.table.get(key) is p:
                del self.table[key]
