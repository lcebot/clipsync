"""
ClipSync - the data connections a peer opened to this device, both the ones that pull a file from here
and the ones that push one here.
"""
import json
import logging
import os
import struct
import time

from clipsync.config.settings import CHUNK
from clipsync.files.cache import FileCache
from clipsync.files.fetches import Fetches
from clipsync.files.partial import Partial, expand, nchunks
from clipsync.files.pushes import Push, Pushes
from clipsync.network.channel import (T_ABORT, T_CHUNK, T_END, T_PING, T_PONG, T_PULL, SecureChannel,
                                      close_quietly)

log = logging.getLogger('clipsync')

_RELAY_CHUNK_TIMEOUT_S = 60  # how long a waiter's pull waits for one chunk that is still on its way here


class Serving:
    """
    Answers the data connections peers open. Mirrors Serving.kt.

    What moves over them is counted in the tables of Fetches and Pushes, which have the locks.
    RelayServing says whether a peer waits here for a file that is still arriving, which is then served
    as it comes in.
    """

    def __init__(self, cache: FileCache, fetches: Fetches, pushes: Pushes, relay_serving):
        self.cache, self.fetches, self.pushes, self.relay_serving = cache, fetches, pushes, relay_serving

    def serve_data(self, ch: SecureChannel, sha: str):
        """
        One data connection we accepted (HELLO role=data, sha256=<file>).  Two modes:
          push : the peer sends CHUNK frames of a file we WANTed, then END
          pull : the peer sends PULL {ranges}; we stream CHUNKs of a file we have, then END
        Several of these run in parallel for one file, and the end that opened them decides how many.
        """
        # `f` is set by the first CHUNK and by nothing else, so it is both "this connection turned out
        # to be a pusher" and the fetch it is counted into. Deliberately not looked up (and counted)
        # at open, before either mode is known: a waiter opening a connection to PULL a file we are
        # relaying has no bearing on any push, and counting at open would let such a connection
        # confuse "the last push stream is out", which decides the re-ask, with an unrelated pull.
        #
        # A stream that has opened but not yet sent is therefore not counted, so a fast stream
        # finishing first can still look like "all streams closed, file incomplete". Nothing is lost
        # when it does, because the re-ask is debounced and checks again, and the window is one disk
        # read on the pushing side. The phone's Serving is the same shape.
        f = None
        # What this connection turned out to be, when it turned out to be nothing. A PULL identifies a
        # puller for good: it is a relay waiter fetching from us and it has no bearing on a transfer
        # coming *in*. Everything else that closes without a single CHUNK, including a connection that
        # said nothing at all, may have been a push that died before its first byte, and that case has
        # to reach _stream_gone or the transfer stalls until the peer's next OFFER.
        was_pull = False
        clean = False
        fh = None                                    # this connection's own handle on the partial file
        try:
            while f is None or f.over is None:
                typ, payload = ch.recv()
                if typ == T_PULL:
                    was_pull = True                  # a puller, and never a push stream that failed
                    self._serve_pull(sha, json.loads(payload.decode('utf-8')).get('ranges'), ch)
                    clean = True                     # our END went out; the peer closing after it is normal
                elif typ == T_CHUNK:
                    if f is None:
                        f = self.fetches.count_in(sha, ch)
                        fh = f.partial.open_writer()
                    self.fetches.take_chunk(f, fh, payload)
                elif typ == T_END:
                    clean = True
                    break
                elif typ == T_ABORT:
                    break
                elif typ == T_PING:
                    ch.send(T_PONG)
                else:
                    log.warning('data connection: unexpected frame %d', typ)
        except Exception as e:
            if not clean and (f is None or f.over is None):
                log.info('data connection from %s (%s) dropped: %s', ch.name, sha[:12], e)
        finally:
            close_quietly(fh)                        # before `left`, which may finish the file
            if f is not None:
                self.fetches.left(f, ch)
            elif not was_pull:
                self._stream_gone(sha, ch)
            close_quietly(ch.sock)

    def _stream_gone(self, sha: str, ch: SecureChannel):
        """A data connection we accepted closed without ever having been counted as a push stream.

        Counting a push stream at its first CHUNK rather than at open is right, because until a frame
        arrives, a pusher and a relay waiter's puller are indistinguishable. But it leaves a hole: a
        connection that opens *to push* and dies before its first byte is counted by nobody, so
        Fetches.left never runs and the one thing that restarts a stalled transfer, the debounced
        WANT, is never armed. With all eight streams failing before their first byte (a peer whose
        storage read fails, a link that drops the moment it is used) the transfer would wait for the
        peer's next OFFER, which may be a reconnect or a catch-up away.

        Deliberately *not* a stream for counting purposes: this connection pushed nothing, and
        counting it would be exactly what the late counting is designed to avoid. It only arms the
        same debounced re-ask, which re-checks everything before it sends anything.

        The caller filters out connections that identified themselves as pullers (a PULL arrived),
        so what reaches here is "pushed nothing and never said it was pulling". A connection that
        died before saying anything at all is ambiguous by construction; re-asking is the safe way
        to resolve it, because a stray WANT to a peer that drives the transfer costs one log line
        and nothing else, while not asking costs the transfer.
        """
        f = self.fetches.stalled(sha)
        if f is None:
            return
        log.info('%s opened a data connection for %s and closed it before the first chunk; re-asking',
                 ch.name, sha[:12])
        self.fetches.schedule_reask(f)

    def _serve_pull(self, sha: str, ranges, ch: SecureChannel):
        """Stream the chunks a peer asked for, then END."""
        key = (sha, ch.device)
        p = self.pushes.join(key)
        try:
            # A file somebody here waits for is served chunk by chunk as it arrives rather than once
            # it is complete. Only possible because chunks are addressed by index: they may arrive
            # here over eight connections in any order, be forwarded in that order, and still be
            # written positionally at the far end.
            f = self.fetches.fetching(sha) if self.relay_serving.relaying(sha) else None
            path = self.cache.get(sha) if f is None else None
            if f is not None:
                self._serve_arriving(p, f.partial, ranges, ch)
            elif path is not None:
                self._serve_held(p, sha, path, ranges, ch)
            else:
                ch.send_json(T_ABORT, {'sha256': sha, 'reason': 'not available any more'})
        finally:
            self.pushes.leave(key, p)

    @staticmethod
    def _serve_held(p: Push, sha: str, path: str, ranges, ch: SecureChannel):
        sent = 0
        with open(path, 'rb') as f:
            for idx in expand(ranges, nchunks(os.path.getsize(path))):
                if p.stopped:
                    ch.send_json(T_ABORT, {'sha256': sha, 'reason': 'aborted'})
                    return
                f.seek(idx * CHUNK)
                ch.send(T_CHUNK, struct.pack('>I', idx) + f.read(CHUNK))
                sent += 1
        ch.send_json(T_END, {'sha256': sha})
        log.info('streamed %d chunk(s) of %s to %s', sent, os.path.basename(path), ch.name)

    def _serve_arriving(self, p: Push, pt: Partial, ranges, ch: SecureChannel):
        """Forward chunks from an in-progress Partial as they arrive.
        Waits on the Partial's condition for each missing chunk, for up to _RELAY_CHUNK_TIMEOUT_S.

        A relay that dies mid-transfer costs the waiter nothing new: it is left holding a partial file and
        its chunk map, and falls back to asking the origin for the ranges it is missing, the
        ordinary resume path, unchanged.
        """
        sent = 0
        for idx in expand(ranges, pt.n):
            deadline = time.monotonic() + _RELAY_CHUNK_TIMEOUT_S
            why = None
            with pt.cond:
                while True:
                    if p.stopped or not self.fetches.coming(pt):
                        why = 'aborted'            # called off, by this waiter or as a whole
                        break
                    if idx in pt.have:
                        break
                    remain = deadline - time.monotonic()
                    if remain <= 0:
                        log.warning('relay pull: timed out waiting for chunk %d of %s', idx, pt.sha[:12])
                        why = 'relay timeout'
                        break
                    pt.cond.wait(min(remain, 0.5))
            if why is not None:
                ch.send_json(T_ABORT, {'sha256': pt.sha, 'reason': why})
                return
            ch.send(T_CHUNK, struct.pack('>I', idx) + pt.read_chunk(idx))
            sent += 1
        ch.send_json(T_END, {'sha256': pt.sha})
        log.info('relay: streamed %d chunk(s) of %s to %s', sent, pt.sha[:12], ch.name)
