"""
ClipSync - the files on their way here.

A `Fetch` is one file on its way in, from the WANT that asks for it until the file is here or is not
coming. `Fetches` holds the table of them and drives them: it opens the data connections when this end
of a link does so, asks again for what went missing, and puts a finished file in the cache. The
connections a peer opens are answered in clipsync.files.serving, and the files on their way out are in
clipsync.files.pushes.

What a file is *for* is decided elsewhere. Which peer to fetch from and what goes onto the clipboard
are FileExchange's business, which `Fetches` knows as its host and tells two things:
`fetch_ended(sha, how, source, why)` and `file_arrived(fetch, path)`. Who a file is passed on to is
RelayServing's, which `Fetches` asks `relaying(sha)` and calls `early_offer_to_waiters(sha, fetch)`
on as the first chunk comes in.

The states of a Fetch:

    live        `over` is None. Bytes come over data connections the peer opens (`streams`), or over
                ones this end opens, under the thread of a pull (`pulls`). With neither, the fetch
                waits, for the peer to start or for the re-ask timer. When the last one leaves with
                every chunk here, the file is verified (`finishing`); when it leaves with chunks
                missing, the re-ask asks for them, or the pull, which has asked again itself, gives up.
    over        `over` says how, and is set once. The relay waiters have been told and the connections
                hung up, but the fetch stays in the table until the last of them has let go, because
                each may still hold the Partial open. A WANT in that time makes a new Fetch around
                the same Partial, so there are never two for one file.
    gone        Out of the table, with whatever arrived parked in the cache for the next WANT.
"""
import json
import logging
import socket
import struct
import threading

from clipsync.config.settings import Cfg
from clipsync.files.cache import FileCache
from clipsync.files.offer import Offer
from clipsync.files.partial import Partial, expand, ranges_of, stripes
from clipsync.network.channel import (T_ABORT, T_CHUNK, T_END, T_HAVE, T_PING, T_PONG, T_PULL, T_SKIP, T_WANT,
                                      SecureChannel, close_quietly)
from clipsync.network.key_rotation import KeyRotation
from clipsync.network.link import LinkConnection, data_connection, same_peer
from clipsync.network.links import Links

log = logging.getLogger('clipsync')


_WANT_RETRIES = 3           # how often the receiver re-asks for missing chunks over one link
_REASK_DEBOUNCE_S = 2.0     # see Fetches.schedule_reask
# How a fetch ends. The first two are also what a relay waiter is told in RELAY_NO, and it acts on
# them. "aborted" means the source the file was fetched from called it off, which ends the waiter's
# wait as well, since its origin would only serve a file that has been superseded. "failed" is every
# other ending (the transport, the hash, this device superseding the file, the re-ask giving up),
# after which the waiter walks on and in the end fetches from the origin itself.
FAILED = 'failed'
ABORTED = 'aborted'
_DONE = 'done'
_REPLACED = 'replaced'      # another source takes over, and the waiters go on waiting


class Fetch:
    """One file on its way in. The module notes give its states; Fetches.lock guards the fields."""

    __slots__ = ('sha', 'partial', 'offer', 'origin', 'streams', 'pulls', 'tries', 'reask_armed', 'finishing',
                 'over')

    def __init__(self, partial: Partial, offer: Offer, origin: LinkConnection):
        self.sha = offer.sha
        self.partial = partial
        self.offer = offer                    # what the file is, and where it goes once it is here
        self.origin = origin                  # the control link it was WANTed over
        self.streams = set()                  # data connections feeding it
        self.pulls = 0                        # threads opening such connections from this end
        self.tries = 0                        # rounds pulled, or re-asks sent, since the last WANT
        self.reask_armed = False
        self.finishing = False
        self.over = None

    @property
    def running(self) -> bool:
        """Is something still holding the Partial, or about to open it?"""
        return bool(self.streams) or self.pulls > 0

    def take_offer(self, offer: Offer):
        """The same file offered again. The newer version is the one that counts once the file is
        here: the user may have copied something else in between, and then this file again."""
        if offer.ts >= self.offer.ts:
            self.offer = offer


def _hang_up(streams: list):
    """End data connections from outside the threads that own them, which see the peer closing and
    clean up after themselves."""
    for ch in streams:
        try:
            ch.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass


class Fetches:
    """
    Every file on its way here.

    `lock` guards the table and the fields of what is in it. It is never held across a socket write or
    a call into the host or RelayServing. The locks taken inside it are the cache's and a Partial's,
    and neither of those is ever held while taking this one.
    """

    def __init__(self, cfg: Cfg, cache: FileCache, links: Links, keys: KeyRotation, relay_serving, host):
        self.cfg, self.cache, self.links, self.keys = cfg, cache, links, keys
        self.relay_serving, self.host = relay_serving, host
        self.lock = threading.Lock()
        self.table: dict[str, Fetch] = {}            # by sha
        # Held while a fetch is looked up and, when there is none, its Partial opened: two links that
        # offer the same file at once must not each open one.
        self.opening = threading.Lock()

    def fetching(self, sha: str):
        """The live fetch of this file, or None."""
        with self.lock:
            f = self.table.get(sha)
            return f if f is not None and f.over is None else None

    def offered_again(self, sha: str) -> bool:
        """The source of this file offers it once more. Whether it is arriving, and then the offer counts for
        what comes after: a pull that ends short of chunks goes again, because the source has just said that
        it has the file, whatever its connections said of it before or say while the offer is on its way."""
        with self.lock:
            f = self.table.get(sha)
            if f is None or f.over is not None or not f.streams:
                return False
            f.tries = 0
            return True

    def live(self) -> list:
        """Every live fetch, including one that has been asked for and has not started."""
        with self.lock:
            return [f for f in self.table.values() if f.over is None]

    def renew(self, offer: Offer):
        """The file of a live fetch was offered again by its originator while a relay passes it on.
        Only the version and the place in a group change, because the rest describes the relay's
        leg."""
        with self.lock:
            f = self.table.get(offer.sha)
            if f is not None and f.over is None and offer.ts > f.offer.ts:
                f.offer = f.offer.at(offer)

    # -- the life of a fetch --
    def want(self, offer: Offer, origin: LinkConnection):
        """Fetch one file from `origin`: ask it for whatever is not here yet."""
        try:
            f = self._open(offer, origin)
        except OSError as e:
            # A read-only files_dir, a full disk, a name the filesystem will not take. Letting
            # this propagate would close the *control* connection, so the peer would see a link
            # failure and reconnect into the same wall, with nothing anywhere saying why. SKIP is
            # the frame that means "not this file", and it leaves the link up.
            log.warning('cannot open a file for %s: %s', offer.name, e)
            origin.send_json(T_SKIP, {'sha256': offer.sha, 'reason': 'cannot open a file for it'})
            self.host.fetch_ended(offer.sha, FAILED, origin)
            return
        pt = f.partial
        missing = pt.missing()
        if not missing:
            log.info('offer from %s: %s is already complete on disk', origin.name, offer.name)
            with self.lock:
                idle = not f.running               # or else its last connection finishes it
            if idle:
                threading.Thread(target=self._finish_and_answer, args=(f,), daemon=True,
                                 name='clipsync-verify').start()
            return

        # A link that dies first has nobody left to answer, so the fetch ends there and then, and a wait
        # for a relay walks on.
        origin.send_json(T_WANT, {'sha256': f.sha, 'ranges': missing}, failed=lambda: self.end(f, FAILED, origin))
        log.info('offer from %s: %s (%d bytes), want %s', origin.name, offer.name, offer.size,
                 'all' if len(pt.have) == 0 else f'{sum(b - a for a, b in missing)}/{pt.n} chunks (resume)')
        # Only one end opens the data connections. When it is this one, the WANT above is not the
        # whole of our part: nothing else will happen until we go and pull the bytes.
        if origin.drives_transfer():
            with self.lock:
                if f.over is not None or f.pulls:
                    return
                f.pulls += 1
            self._start_pull(f)

    def _finish_and_answer(self, f: Fetch):
        """Verify a file an earlier transfer left complete, and answer the OFFER for it. On a thread of
        its own, because that reads the whole file and the link's has other frames to read, the PONG
        that keeps the link among them."""
        if self._finish(f):
            # To the link it is wanted over by now, because the peer may have connected again meanwhile.
            f.origin.send_json(T_HAVE, {'sha256': f.sha})

    def _open(self, offer: Offer, origin: LinkConnection) -> Fetch:
        """The fetch for this WANT, in the table: the one in place when it can go on, or a new one."""
        with self.opening:
            f, dropped = None, []
            with self.lock:
                old = self.table.get(offer.sha)
                live = old is not None and old.over is None
                # The same peer again: over the same link, or over a new one while the peer itself
                # opens the data connections, which do not depend on the link. Connections this end
                # opened belong to the old link's address, which may be gone, so they are replaced.
                if live and (origin is old.origin or old.finishing
                             or (same_peer(origin, old.origin) and not old.pulls)):
                    old.take_offer(offer)
                    old.origin = origin
                    old.tries = 0
                    return old
                if old is not None and old.partial.resumable:
                    f = Fetch(old.partial, offer, origin)
                    if live:
                        f.take_offer(old.offer)
                        old.over = _REPLACED
                        dropped = list(old.streams)
                    self.table[offer.sha] = f
            if f is not None:
                _hang_up(dropped)
                self._keep(f.partial)
                return f
            f = Fetch(self.cache.open_partial(offer), offer, origin)
            with self.lock:
                self.table[offer.sha] = f
            return f

    def end(self, f: Fetch, how: str, asked: LinkConnection | None = None) -> bool:
        """End a fetch, once: the first caller decides how, and the relay waiters hear it from here.
        A file whose every byte is here and being verified is past ending. `asked` is the link that
        gave the reason, which counts for nothing once the fetch has gone on over another one: a link
        that dies reports the WANT it never sent only as it closes."""
        with self.lock:
            if f.over is not None or f.finishing or (asked is not None and f.origin is not asked):
                return False
            f.over = how
        self._wind_down(f)
        return True

    def _wind_down(self, f: Fetch, why: str = None):
        """What follows from `over` being set, whoever set it: everything the fetch holds is let go. `why`
        is given when this device gave up on the file by itself, which its source cannot know."""
        with self.lock:
            streams = list(f.streams)
        _hang_up(streams)
        self._release(f)
        if f.over != _DONE:
            self.host.fetch_ended(f.sha, f.over, f.origin, why)

    def _give_up(self, f: Fetch):
        log.info('%s incomplete (%s); kept for resume', f.partial.name, f.partial)
        self._wind_down(f, 'it did not arrive in full')

    def _release(self, f: Fetch):
        """Drop an ended fetch from the table once nothing holds its Partial. Called as it ends and
        as each connection leaves, and the last of those does it. What arrived stays on disk."""
        with self.lock:
            if f.running or self.table.get(f.sha) is not f:
                return
        self._keep(f.partial)
        with self.lock:
            if self.table.get(f.sha) is f:
                # In one step with leaving the table, or a WANT in between would find neither.
                self.cache.park(f.partial)
                del self.table[f.sha]

    @staticmethod
    def _keep(pt: Partial):
        """Save which chunks are here. On a full disk that fails, which costs a later start the chunks
        since the last save and must not take the transfer's next step with it."""
        try:
            pt.keep()
        except OSError as e:
            log.info('cannot save the state of %s: %s', pt.name, e)

    def left(self, f: Fetch, ch: SecureChannel = None):
        """A data connection that fed `f`, or the pull that opened several (`ch` None), is done.
        The last one out finishes the file, or sees to the rest of it."""
        finish = give_up = reask = pull = False
        with self.lock:
            if ch is None:
                f.pulls -= 1
            else:
                f.streams.discard(ch)
            ended = f.over is not None
            if not ended and f.partial.complete():
                # Every connection has to let go of the file before it can be renamed. One that
                # lingers is hung up by the timer.
                finish, reask = not f.running, f.running
            elif not ended and not f.running:
                if ch is not None:
                    reask = True
                elif f.tries > _WANT_RETRIES:
                    # It has asked again itself, as often as it may. Decided in the step that counted
                    # it out, so a WANT arriving here finds either a pull or an ended fetch.
                    f.over = FAILED
                    give_up = True
                else:
                    # A WANT found this pull still counted after its last round, and left the file to
                    # it with a fresh number of tries.
                    f.pulls += 1
                    pull = True
        if ended:
            self._release(f)
        elif finish:
            self._finish(f)
        elif give_up:
            self._give_up(f)
        elif pull:
            self._start_pull(f)
        elif reask:
            self.schedule_reask(f)
            self._keep(f.partial)

    def _finish(self, f: Fetch) -> bool | None:
        """Verify a complete file and hand it over. Whether it is here, or None when that is another
        thread's to say, or the fetch has ended."""
        with self.lock:
            if f.over is not None or f.finishing:
                return None
            f.finishing = True
        try:
            path = f.partial.finalize()
        except (OSError, ValueError) as e:
            log.warning('transfer from %s rejected: %s', f.origin.name, e)
            path = None
        if path is not None:
            # Before the fetch leaves the table, so that a peer asking for the file finds it in one
            # place or the other.
            self.cache.put(f.sha, path, origin='remote', name=f.offer.name)
            log.info('saved %s', path)
        with self.lock:
            f.over = FAILED if path is None else _DONE
        self._wind_down(f, 'what arrived could not be verified or stored')
        if path is not None:
            self.host.file_arrived(f, path)
        return path is not None

    def schedule_reask(self, f: Fetch):
        """Arm the debounced re-ask for `f`, at most one timer per file.

        The debounce gives the peer a moment to open its remaining streams before we re-ask, so the
        ordinary "one stripe finished early" case never produces a WANT at all. The one-timer rule
        is what keeps eight streams ending together, or failing together before their first byte,
        from turning into eight WANTs, which would also burn the _WANT_RETRIES budget in a single
        breath.

        daemon: a two-second debounce must not be a reason the process refuses to exit.
        """
        with self.lock:
            if f.reask_armed or f.over is not None:
                return
            f.reask_armed = True
        t = threading.Timer(_REASK_DEBOUNCE_S, self._reask, args=(f,))
        t.daemon = True
        t.start()

    def _reask(self, f: Fetch):
        """The debounce has elapsed: ask the peer for what is still missing, if it is still worth
        asking. Everything is read again here, because two seconds is long enough for the transfer to
        have finished, ended, or simply resumed on streams the peer opened in the meantime."""
        origin = f.origin
        alive = self.links.is_live(origin)
        with self.lock:
            # Released first thing, so a stream that ends while this one is deciding can arm the next
            # timer rather than being swallowed by a flag that outlives its timer.
            f.reask_armed = False
            if f.over is not None or f.finishing:
                return
            complete, lingering, idle = f.partial.complete(), list(f.streams), not f.running
            if not complete:
                if not idle:
                    return
                give_up = not alive or f.tries >= _WANT_RETRIES
                if give_up:
                    f.over = FAILED
                else:
                    f.tries += 1
        if complete:
            _hang_up(lingering)
            if idle:
                self._finish(f)
            return
        if give_up:
            self._give_up(f)
            return
        missing = f.partial.missing()
        log.info('%s incomplete (%s), asking %s again for %d chunk(s)', f.partial.name, f.partial, origin.name,
                 sum(b - a for a, b in missing))
        origin.send_json(T_WANT, {'sha256': f.sha, 'ranges': missing}, failed=lambda: self.end(f, FAILED, origin))

    def link_gone(self, ch: LinkConnection, held: bool, waiting):
        """
        A control link ended. `held` says that the peer went with it, rather than being on a newer
        link; `waiting(sha)` is the wait of a file a relay is being asked for, or None.

        A fetch from it with nothing running has nothing left to end it, so the re-ask does, which
        finds the origin gone and gives up. The one exception is a file from a relay that is on a
        newer link: the relay is asked for it again over that one.
        """
        with self.lock:
            stranded = [f for f in self.table.values() if f.over is None and f.origin is ch and not f.running
                        and (held or waiting(f.sha) is None)]
        for f in stranded:
            self.schedule_reask(f)

    def stop(self, sha: str, how: str):
        """End the fetch of `sha`, if there is one."""
        with self.lock:
            f = self.table.get(sha)
        if f is not None:
            self.end(f, how)

    # -- data connections, whichever end opens them --
    def take_chunk(self, f: Fetch, fh, payload: bytes):
        """
        Write one chunk. On the first one of a file others wait for here, offer it to them, so they
        can start pulling while we are still receiving: the whole difference between relaying and
        storing and forwarding is that this does not wait for the last chunk.

        One place for both ways a chunk comes in, pushed at us or pulled by us, because a path that
        forgot the offer would silently degrade to store-and-forward and double the end-to-end time
        for every file crossing it. The claim is asked *before* the write, of the state the write is
        about to change: eight streams reach their first write together, and the test-and-set under
        the Partial's own lock is what makes one of them win.
        """
        (idx,) = struct.unpack('>I', payload[:4])
        was_first = f.partial.claim_first_chunk()
        f.partial.write(fh, idx, payload[4:])
        # Only when relaying: an early OFFER means "start pulling from me", and with no waiter there
        # is nobody it could mean it to.
        if was_first and self.relay_serving.relaying(f.sha):
            self.relay_serving.early_offer_to_waiters(f.sha, f)

    # -- data connections this end opens (one half of drives_transfer) --
    def _start_pull(self, f: Fetch):
        """The caller has counted the pull in `f.pulls`, in the step that decided on it."""
        threading.Thread(target=self._pull_transfer, args=(f,), daemon=True, name='clipsync-pull').start()

    def _pull_transfer(self, f: Fetch):
        """Fetch the missing chunks over data connections we open, in as many rounds as it may take.

        Retried from here rather than by re-sending WANT: we are the end that opens the connections,
        so a WANT would ask the peer to do something it is not going to do.
        """
        try:
            while True:
                with self.lock:
                    if f.over is not None or f.tries > _WANT_RETRIES:
                        break
                    f.tries += 1
                    again, control = f.tries > 1, f.origin
                if f.partial.complete():
                    break
                if again:
                    log.info('%s incomplete (%s), pulling the rest', f.partial.name, f.partial)
                idxs = expand(f.partial.missing(), f.partial.n)
                dealt = stripes(idxs)
                log.info('pulling %s from %s: %d chunk(s) over %d connection(s)', f.partial.name,
                         control.name, len(idxs), len(dealt))
                threads = [threading.Thread(target=self._pull_worker, args=(f, control, mine),
                                            daemon=True, name='clipsync-pull') for mine in dealt]
                for t in threads:
                    t.start()
                for t in threads:
                    t.join()
        except Exception as e:
            log.warning('pull of %s failed: %s', f.partial.name, e)
        finally:
            self.left(f)

    def _pull_worker(self, f: Fetch, control: LinkConnection, mine: list):
        ch = fh = None
        try:
            ch = data_connection(control, f.sha, self.cfg, self.keys.current())
            with self.lock:
                if f.over is not None:
                    return
                # Counted from the moment it opens, unlike the connections *they* open (Serving
                # waits for a CHUNK, because there a pusher and a relay waiter's puller look alike
                # until the first frame). There is no ambiguity here: we opened this one, to pull
                # this file, so it feeds this fetch or it fails.
                f.streams.add(ch)
            ch.send_json(T_PULL, {'sha256': f.sha, 'ranges': ranges_of(mine)})
            fh = f.partial.open_writer()
            # Read until the peer's END rather than until our own chunks are in: closing earlier
            # makes its final send fail with a reset and log a fault that did not happen.
            while f.over is None:
                typ, payload = ch.recv()
                if typ == T_CHUNK:
                    self.take_chunk(f, fh, payload)
                elif typ == T_END:
                    return
                elif typ == T_ABORT:
                    reason = json.loads(payload.decode('utf-8')).get('reason', '')
                    log.info('%s aborted the transfer: %s', control.name, reason)
                    with self.lock:
                        # An answer and not a fault: asked again, the peer would only give it again, a relay
                        # after another wait for the chunk. No tries yet means that it has offered the file
                        # anew, see offered_again.
                        if f.tries:
                            f.tries = _WANT_RETRIES + 1
                    return
                elif typ == T_PING:
                    ch.send(T_PONG)
        except Exception as e:
            if f.over is None:
                log.info('pull stream for %s failed: %s', f.sha[:12], e)
        finally:
            close_quietly(fh)
            with self.lock:
                f.streams.discard(ch)          # the pull itself, which waits for this thread, does the rest
            if ch is not None:
                close_quietly(ch.sock)

    # -- data connections a peer opens (the other half), which Serving answers --
    def count_in(self, sha: str, ch: SecureChannel) -> Fetch:
        """This data connection has shown itself to be a pusher: count it in, and hand back the
        fetch it feeds.  Called from the first CHUNK, never at open, because until a frame arrives
        a pusher and a relay waiter's puller are indistinguishable (see Serving.serve_data)."""
        with self.lock:
            f = self.table.get(sha)
            if f is None or f.over is not None or f.finishing:
                raise ConnectionError(f'no transfer in progress for {sha[:12]}')
            f.streams.add(ch)
            return f

    def stalled(self, sha: str):
        """The live fetch of this file when nothing is feeding it and asking its peer again is what
        would move it on, or None."""
        with self.lock:
            f = self.table.get(sha)
            if f is None or f.over is not None or f.finishing or f.running or f.partial.complete():
                return None
            # Only where WANT is our lever at all: when the peer drives, it opens the data connections
            # and a WANT asks it to do what it is already doing. When *we* drive there is no stall to
            # clear either, since _pull_transfer retries its own stripes.
            return None if f.origin.drives_transfer() else f

    def coming(self, pt: Partial) -> bool:
        """Is this file here, or some fetch still filling it? Read without the lock, because the
        caller holds the Partial's, which is only ever taken inside it. Asked of the table and not of
        the fetch the pull began with, because another source may have taken the file over since."""
        f = self.table.get(pt.sha)
        return pt.finalized or (f is not None and f.partial is pt and f.over is None)
