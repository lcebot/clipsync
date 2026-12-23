"""
ClipSync - the files this PC waits on a LAN peer for, and the walk through the peers it may ask.
"""
import logging
import os
import struct
import threading
import time

from clipsync.config.settings import Cfg
from clipsync.files.offer import Offer
from clipsync.files.fetches import ABORTED
from clipsync.network.channel import T_ABORT, T_RELAY_ASK, T_SKIP
from clipsync.network.link import LinkConnection, same_peer
from clipsync.network.links import Links
from clipsync.security.identity import device, short_id

log = logging.getLogger('clipsync')

# The two clocks on one step of the relay fallback walk. "Will not do it" comes back at once as
# RELAY_NO and a relay that dies closes its connection, so these only catch one that is alive but
# stuck. The first covers the answer to RELAY_ASK, which a live link gives within a fraction of a
# second. The second starts when the relay accepts and covers its starting to pass the file on: its
# OFFER goes out with the first chunk it receives, which takes its own WANT to the origin first.
# Once that OFFER is here the transfer is an ordinary one and neither clock runs.
_RELAY_ASK_TIMEOUT_S = 5
_RELAY_START_TIMEOUT_S = 15


def _priority_key(persistent: bool, node_type: str) -> tuple:
    """Comparable priority tuple for relay election: lower is higher priority.

    One total order, compared left to right: `(persistent, type, device)`, where pc beats tablet
    beats phone. The caller appends the `device` as the last component, and that is what makes the order
    **total**: every node computes the same answer from the same declarations, so the relay is
    derived rather than elected and not one message is exchanged to decide it.

    `persistent` and `type` are what each node declared in its HELLO, never a live reading, and a
    node rates itself by its own declaration. A PC declares `persistent` from relay_opt_out, which
    holds for the life of the process because Apply restarts the service; a phone freezes the value
    it declares for each service start or reload. So the order every node computes agrees for as
    long as the links it is computed over last.

    Battery is left out on purpose, because it changes while a link is up. A relay low on battery
    refuses RELAY_ASK on its live battery level and the walk moves on to the next candidate, so the
    order does not need it.
    """
    type_rank = {'pc': 2, 'tablet': 1}.get(node_type, 0)
    return (0 if persistent else 1, -type_rank)


class RelayWait:
    """State for a file we are waiting on a relay to provide.

    `candidates` is fixed at the moment the OFFER arrived and is walked strictly downward, never
    revisited and never recomputed: recomputing it as LAN membership changes could send the walk
    back up and loop, while a fixed descending walk over a finite totally-ordered list terminates at
    the origin by construction. `failed` is the set that has already refused or died for this sha,
    skipped for the rest of the transfer.

    A wait is in force for as long as it is the one in RelayWaits.waits. It leaves when the file
    is here, when the walk hands over to the origin, and when the origin or this device calls the file
    off, and a walk under way on another thread stops at the next step once it has.
    """
    __slots__ = ('sha', 'offer', 'origin', 'source', 'candidates', 'next_idx',
                 'ask_time', 'timeout', 'failed', 'retried', 'fetching')

    def __init__(self, offer: Offer, origin, candidates: list):
        self.sha = offer.sha
        self.offer = offer             # the newest one, see RelayWaits.renew
        self.origin = origin           # LinkConnection of the originator
        self.source = offer.author     # whom a relay fetches from, which is what `candidates` is for
        self.candidates = candidates   # their devices, best first
        self.fetching = False          # the current relay has offered it and it is on its way
        self.next_idx = 0
        self.ask_time = 0.0            # monotonic time the current step of the walk started
        self.timeout = _RELAY_ASK_TIMEOUT_S   # how long that step may take
        self.failed = set()
        self.retried = False


class RelayWaits:
    """
    Files that come here through a LAN peer because our own way to the origin is the worse one.
    Mirrors RelayWaits.kt.

    Whom to fetch from is decided here; fetching itself, and calling a file off, are the business of
    `files`, the FileExchange this belongs to.
    """

    def __init__(self, cfg: Cfg, links: Links, files):
        self.cfg, self.links, self.files = cfg, links, files
        self.lock = links.lock
        self.waits: dict[str, RelayWait] = {}        # by sha

    def waiting(self, sha: str) -> RelayWait | None:
        """The wait in force for this file, or None. Takes no lock, because Fetches asks it while
        holding its own."""
        return self.waits.get(sha)

    def live(self) -> list:
        """Every wait in force."""
        return list(self.waits.values())

    def take(self, sha: str) -> RelayWait | None:
        """End the wait for this file, if there is one, and hand it back."""
        return self.waits.pop(sha, None)

    def start(self, wait: RelayWait):
        self.waits[wait.sha] = wait
        self.ask(wait)

    def renew(self, offer: Offer, origin: LinkConnection) -> bool:
        """The file was offered again by an originator. True when a relay is being asked for it
        already, and the wait then goes on at the newer of the two versions."""
        with self.lock:
            rw = self.waits.get(offer.sha)
            if rw is not None:
                newer = offer.ts > rw.offer.ts
                if same_peer(origin, rw.origin):
                    rw.origin = origin          # it may have reconnected
                elif newer and rw.origin not in self.links.clients:
                    # The origin is gone, so this wait would have nowhere to fall back to, while the
                    # device that offers the file now has it.
                    del self.waits[offer.sha]
                    rw = None
                if rw is not None and newer:
                    # Copied again while the relay is at work on it. The bytes are the same, and the
                    # version they are judged at once they are here is the newer one.
                    rw.offer = offer
        return rw is not None

    def candidates(self, offer: Offer, origin_ch: LinkConnection) -> list:
        """Compute the candidate list for relay election, sorted by priority (best first).

        Only nodes that can carry the file are in it: this node and the origin when our own link to
        the origin takes it, and a LAN peer when its link to the origin, as its roster reports
        it, and its link to us both do. A peer whose roster names no link to the origin cannot fetch
        from it, so it is no candidate at all. With the limits lifted every one of them can, up to MOST.
        """
        amount, waived = offer.amount, offer.limit_waived
        direct = amount.fits(origin_ch.limit, waived)
        cands = []
        # Me. A PC is type pc, so it wins this order against anything else on the LAN,
        # which is the intended outcome: in a normal household the relay resolves to the PC every
        # time, the difference from a hardcoded hub being that the role is derived and replaceable.
        #
        # `persistent` comes from relay_opt_out and is not hardcoded true, because this has to agree
        # with what declaration() puts in our HELLO. If it did not, a PC that has opted out would go
        # on electing *itself* while every other node had already written it out of their candidate
        # lists, so nobody would ask it to relay and it would never ask anyone else either, and the
        # file would go the expensive way round with no log line anywhere saying why.
        if direct:
            cands.append((device(), _priority_key(not self.cfg.relay_opt_out, 'pc')))
        # Origin, if on LAN.
        if origin_ch.lan and direct:
            cands.append((offer.author, _priority_key(origin_ch.persistent, origin_ch.node_type)))
        # LAN peers that are in the recipient list.
        with self.lock:
            peers = [(pid, ch) for pid, ch in self.links.by_peer.items()
                     if pid != offer.author and ch.lan and pid in offer.to]
        for pid, ch in peers:
            leg = self.links.leg(pid, offer.author)
            if leg is None:
                continue
            if amount.fits(ch.limit.both(leg), waived):
                cands.append((pid, _priority_key(ch.persistent, ch.node_type)))
        cands.sort(key=lambda x: (x[1], x[0]))
        return [c[0] for c in cands]

    def current_for(self, rw: RelayWait):
        """Return the `device` of the relay we are currently asking, or None."""
        if rw.next_idx < len(rw.candidates):
            cid = rw.candidates[rw.next_idx]
            if cid != device() and cid != rw.origin.device:
                return cid
        return None

    def _advance(self, rw: RelayWait, cid: str) -> bool:
        """Mark `cid` failed and move the walk past it, **once**.

        Several threads can reach this for the same candidate: the ask timeout fires, a RELAY_NO
        arrives, and the relay's link drops, all within the same second. Advancing `next_idx` only
        once no matter how many of them arrive is what keeps the walk from skipping a candidate that
        was never asked, or walking off the end of the candidate list. Returns False when the walk
        has already moved on, which is the caller's signal to do nothing at all.
        """
        with self.lock:
            return self._advance_locked(rw, cid)

    @staticmethod
    def _advance_locked(rw: RelayWait, cid: str) -> bool:
        if rw.next_idx >= len(rw.candidates) or rw.candidates[rw.next_idx] != cid:
            return False
        rw.failed.add(cid)
        rw.next_idx += 1
        return True

    @staticmethod
    def _relay_ask(rw: RelayWait) -> dict:
        """A RELAY_ASK: the file, what the limits are checked against, the originator the relay has to
        fetch it from, and whether the originator lifted the limits, which the relay then
        lifts for this file too."""
        amount = rw.offer.amount
        ask = {'sha256': rw.sha, 'size': amount.size, 'files': amount.count, 'from': rw.source}
        if rw.offer.limit_waived:
            ask['limit_waived'] = True
        return ask

    def _arm_locked(self, rw: RelayWait, cid: str, seconds: float):
        """Start the clock on the current step of the walk: `cid` has `seconds` to answer the ask,
        or once it has accepted, to start passing the file on. Each step arms its own timer, and a
        timer that finds a later step in place does nothing. The caller holds the lock."""
        rw.ask_time = time.monotonic()
        rw.timeout = seconds

        def _timeout():
            with self.lock:
                self._note_fetch_locked(rw, cid)
                # One step with the check, or an OFFER in between would be fetched from a relay passed over.
                late = (self.waits.get(rw.sha) is rw and not rw.fetching and rw.ask_time > 0
                        and time.monotonic() - rw.ask_time >= rw.timeout and self._advance_locked(rw, cid))
            if late:
                log.info('relay: %s timed out for %s', short_id(cid), rw.sha[:12])
                # It may have accepted, and would keep this PC as a waiter for as long as the link is up.
                relay = self.links.by_peer.get(cid)
                if relay is not None:
                    relay.send_json(T_ABORT, {'sha256': rw.sha, 'reason': 'it did not start in time'})
                self.ask(rw)

        t = threading.Timer(seconds + 0.5, _timeout)
        t.daemon = True
        t.start()

    def _note_fetch_locked(self, rw: RelayWait, cid: str):
        """The file may be on its way from the relay `cid` although its clock runs: a fetch that failed says
        so in leg_stopped, and the relay may have offered the file once more, and a new fetch begun, just
        before that. Asked as the clock runs out rather than there, where the new one may not have got as
        far as the table yet. The caller holds the lock."""
        f = self.files.fetches.fetching(rw.sha)
        if self.waits.get(rw.sha) is rw and f is not None and f.origin.device == cid == self.current_for(rw):
            rw.fetching = True

    def _put_question(self, rw: RelayWait, cid: str, relay: LinkConnection):
        """Send RELAY_ASK to the current candidate, whose clock runs already. A link that dies before the
        question is out moves the walk on at once.

        `size` and `files` let the candidate refuse immediately when they are over its own limit, rather than
        leaving the walk to its timeout at every step."""

        def unasked():
            if self._advance(rw, cid):
                self.ask(rw)

        relay.send_json(T_RELAY_ASK, self._relay_ask(rw), failed=unasked)

    def ask(self, rw: RelayWait):
        """Walk the candidate list: send RELAY_ASK to the next viable candidate, or fall back
        to the origin when the list is exhausted."""
        while True:
            with self.lock:
                if self.waits.get(rw.sha) is not rw:
                    return                         # the file is here, or was called off at its origin
                cid = rw.candidates[rw.next_idx] if rw.next_idx < len(rw.candidates) else None
                if cid is None or cid == device() or cid == rw.origin.device:
                    # Reached the end, this node or the origin, so the walk is over. Decided in the
                    # step that found the wait still in force: a file called off at its origin must
                    # not be asked of it.
                    del self.waits[rw.sha]
                    break
                relay = None if cid in rw.failed else self.links.by_peer.get(cid)
                if relay is not None:
                    # Before the question goes out, because a relay that has the file offers it so soon
                    # that these would overwrite what its answer has set.
                    rw.retried = rw.fetching = False
                    self._arm_locked(rw, cid, _RELAY_ASK_TIMEOUT_S)
            if relay is not None:
                log.info('relay: asking %s to relay %s', short_id(cid), rw.sha[:12])
                self._put_question(rw, cid, relay)
                return
            if not self._advance(rw, cid):
                return                             # another thread is already walking

        if not self.links.is_live(rw.origin):
            return
        try:
            if not rw.offer.amount.fits(rw.origin.limit, rw.offer.limit_waived):
                # Over our own link's limit: no relay took it, and we may not fetch it ourselves.
                self.files.skip_over_limit(rw.origin, rw.offer)
                return
            self.files.want(rw.offer, rw.origin)
            log.info('relay: fell back to origin for %s', rw.sha[:12])
        except Exception as e:
            log.warning('relay: fallback to origin failed: %s', e)

    def offered(self, rw: RelayWait, relay: LinkConnection) -> bool | None:
        """`relay` has offered the file, so it is on its way. True when it had offered it before, and None
        when the walk has just moved past it, having told it to stop."""
        with self.lock:
            if self.waits.get(rw.sha) is not rw or relay.device != self.current_for(rw):
                return None
            again = rw.fetching
            rw.fetching = True
        return again

    def leg_stopped(self, rw: RelayWait, relay: LinkConnection):
        """`relay` stopped passing a file on to this device, or our fetch from it failed, while the
        wait goes on. When it is the current relay and the file was on its way, the start clock runs
        again: a RELAY_NO decides if one comes, and the walk moves on if none does, because a relay
        that already handed the file on has none left to send."""
        with self.lock:
            if rw.fetching and relay.device == self.current_for(rw):
                rw.fetching = False
                self._arm_locked(rw, relay.device, _RELAY_START_TIMEOUT_S)

    def end_wait(self, rw: RelayWait, reason: str):
        """The file a relay wait is for was called off at its origin: end the wait for good, with
        no walk on and no fallback, and stop whatever part of it is already arriving."""
        with self.lock:
            if self.waits.get(rw.sha) is not rw:
                return
            del self.waits[rw.sha]
        self.files.abort(rw.sha, reason, how=ABORTED)

    def link_gone(self, ch: LinkConnection, held: bool):
        """`ch` is no longer registered; `held` says whether it was the link of its peer. Every wait
        that depended on it goes on another way."""
        if held:
            # If a relay we were waiting on disconnected, walk to the next candidate rather than
            # falling back to the origin; see `ask`.
            for rw in self.live():
                if ch.device == self.current_for(rw) and self._advance(rw, ch.device):
                    self.ask(rw)
        elif ch.superseded:
            # The peer stays, on the link that displaced this one, but the relay dropped our wait
            # with this link and stopped what it sent over it. A wait already fetching through it
            # has no clock and nobody left to say no, so it asks the same relay again. Only a wait
            # fetched over this very link: one carried by the link that won the race is still
            # running, and asking again would displace it.
            for rw in self.live():
                f = self.files.fetches.fetching(rw.sha)
                if ch.device == self.current_for(rw) and rw.fetching \
                        and f is not None and f.origin is ch:
                    self.ask(rw)

    def on_ok(self, msg: dict, origin: LinkConnection):
        """Relay accepted our request; wait for its OFFER."""
        sha = str(msg.get('sha256', ''))
        with self.lock:
            # Under the lock the clock runs out under, so that an answer which comes as it does cannot
            # take the clock from the candidate asked next.
            rw = self.waits.get(sha)
            if rw is None or origin.device != self.current_for(rw):
                return
            self._arm_locked(rw, origin.device, _RELAY_START_TIMEOUT_S)
        log.info('relay: %s accepted relay for %s', short_id(origin.device), sha[:12])

    def on_no(self, msg: dict, origin: LinkConnection):
        """The relay we are asking declined, or its own fetch of the file failed: walk to the next
        candidate, in whatever stage the wait is. Only the current relay can move the walk; a late
        answer from one already passed over says nothing about the step in place.

        "aborted" is the one answer that ends the wait instead: the origin called the file off
        while the relay fetched it, so nobody is left to fetch it from."""
        sha = str(msg.get('sha256', ''))
        reason = str(msg.get('reason', ''))
        rw = self.waits.get(sha)
        if rw is None or origin.device != self.current_for(rw):
            return
        if reason == 'aborted':
            why = f'{origin.name}: its source called it off'
            self.end_wait(rw, why)
            # The origin may have told the relay alone, and this device was offered the file as well.
            rw.origin.send_json(T_SKIP, {'sha256': sha, 'reason': why})
            self.files.let_go(self.files.groups.lost(sha), why)
            return
        log.info('relay: %s declined %s: %s', short_id(origin.device), sha[:12], reason)
        # A busy relay may be about to take the file on, which is worth one retry; that is a
        # question only while asking, and a relay already passing the file on is not busy.
        if reason == 'busy' and not rw.fetching and not rw.retried:
            rw.retried = True
            jitter = 0.5 + struct.unpack('>H', os.urandom(2))[0] / 65535.0

            def _retry(pid=origin.device):
                with self.lock:
                    # The walk may have moved on to another candidate in the meantime, or the relay may
                    # have started passing the file on after all, and either has a clock of its own.
                    if self.waits.get(sha) is not rw or self.current_for(rw) != pid or rw.fetching:
                        return
                    relay = self.links.by_peer.get(pid)
                    if relay is not None:
                        self._arm_locked(rw, pid, _RELAY_ASK_TIMEOUT_S)
                if relay is not None:
                    log.info('relay: retrying %s for %s', short_id(pid), sha[:12])
                    self._put_question(rw, pid, relay)
                elif self._advance(rw, pid):
                    self.ask(rw)

            t = threading.Timer(jitter, _retry)
            t.daemon = True
            t.start()
        elif self._advance(rw, origin.device):
            self.ask(rw)
