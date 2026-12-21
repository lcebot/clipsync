"""
ClipSync - fetching a file through a LAN peer, and passing one on to a LAN peer.
"""
import dataclasses
import logging
import os
import struct
import threading
import time

from clipsync.clipboard.clip import Item
from clipsync.config.settings import Cfg
from clipsync.files.offer import Offer
from clipsync.files.transfer import ABORTED, same_peer
from clipsync.network.channel import T_OFFER, T_RELAY_ASK, T_RELAY_NO, T_RELAY_OK, SecureChannel
from clipsync.network.links import Links
from clipsync.security.identity import session_id, short_id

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

    One total order, compared left to right: `(persistent, type, session)`, where pc beats tablet
    beats phone. The caller appends the session as the last component, and that is what makes the order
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

    A wait is in force for as long as it is the one in Relay.waits. It leaves when the file
    is here, when the walk hands over to the origin, and when the origin or this device calls the file
    off, and a walk under way on another thread stops at the next step once it has.
    """
    __slots__ = ('sha', 'offer', 'origin', 'source', 'candidates', 'next_idx',
                 'ask_time', 'timeout', 'failed', 'retried', 'size', 'waived', 'direct', 'fetching')

    def __init__(self, offer: Offer, origin, candidates: list, size: int, waived: bool, direct: bool):
        self.sha = offer.sha
        self.offer = offer             # the newest one, see Relay.renew
        self.origin = origin           # SecureChannel of the originator
        self.source = offer.author     # whom a relay fetches from, which is what `candidates` is for
        self.candidates = candidates   # priority-sorted sessions
        # What the candidates were chosen for: the size the limits are checked against (a group's
        # total for one of its files), whether the originator lifted the limits, and whether this
        # node may fall back to fetching from the origin itself once the walk runs out.
        self.size = size
        self.waived = waived
        self.fetching = False          # the current relay has offered it and it is on its way
        self.direct = direct
        self.next_idx = 0
        self.ask_time = 0.0            # monotonic time the current step of the walk started
        self.timeout = _RELAY_ASK_TIMEOUT_S   # how long that step may take
        self.failed = set()
        self.retried = False


class Relay:
    """
    Files that come here through a LAN peer because our own way to the origin is the worse one, and
    files this PC fetches for such a peer. Mirrors RelayCoordinator.kt.

    Whom to fetch from is decided here; fetching itself, and calling a file off, are the business of
    `files`, the FileExchange this belongs to.
    """

    def __init__(self, cfg: Cfg, links: Links, files):
        self.cfg, self.links, self.files = cfg, links, files
        self.lock = links.lock
        # Relay coordination: files we are waiting on someone else to fetch for us, and files we
        # have agreed to fetch for someone else.
        self.waits = {}        # maps a sha to its RelayWait
        self.accepted = {}     # maps a sha to the set of SecureChannel waiters we accepted
        self.waived = set()    # shas we relay with the limits lifted, which our offers pass on

    # -- waiting on a relay --
    def start(self, wait: RelayWait):
        self.waits[wait.sha] = wait
        self.ask(wait)

    def renew(self, offer: Offer, origin: SecureChannel) -> bool:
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

    def candidates(self, offer_from: str, origin_ch: SecureChannel, recipients: set,
                   size: int, waived: bool) -> list:
        """Compute the candidate list for relay election, sorted by priority (best first).

        Only nodes that can carry the file are in it: this node and the origin when our own link to
        the origin takes `size`, and a LAN peer when its link to the origin, as its roster reports
        it, and its link to us both do. A peer whose roster names no link to the origin cannot fetch
        from it, so it is no candidate at all. With the limits lifted, every one of them can.
        """
        direct = waived or size <= origin_ch.limit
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
            cands.append((session_id(), _priority_key(not self.cfg.relay_opt_out, 'pc')))
        # Origin, if on LAN.
        if origin_ch.lan and direct:
            cands.append((offer_from, _priority_key(origin_ch.persistent, origin_ch.node_type)))
        # LAN peers that are in the recipient list.
        with self.lock:
            peers = [(pid, ch) for pid, ch in self.links.by_peer.items()
                     if pid != offer_from and ch.lan and pid in recipients]
        for pid, ch in peers:
            leg = self.links.leg(pid, offer_from)
            if leg is None:
                continue
            if waived or size <= min(ch.limit, leg):
                cands.append((pid, _priority_key(ch.persistent, ch.node_type)))
        cands.sort(key=lambda x: (x[1], x[0]))
        return [c[0] for c in cands]

    def current_for(self, rw: RelayWait):
        """Return the session of the relay we are currently asking, or None."""
        if rw.next_idx < len(rw.candidates):
            cid = rw.candidates[rw.next_idx]
            if cid != session_id() and cid != rw.origin.session:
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
            if rw.next_idx >= len(rw.candidates) or rw.candidates[rw.next_idx] != cid:
                return False
            rw.failed.add(cid)
            rw.next_idx += 1
            return True

    @staticmethod
    def _relay_ask(rw: RelayWait) -> dict:
        """A RELAY_ASK: the file, the size the limits are checked against, the originator the relay
        has to fetch it from, and whether the originator lifted the limits, which the relay then
        lifts for this file too."""
        ask = {'sha256': rw.sha, 'size': rw.size, 'from': rw.source}
        if rw.waived:
            ask['limit_waived'] = True
        return ask

    def _arm(self, rw: RelayWait, cid: str, seconds: float):
        """Start the clock on the current step of the walk: `cid` has `seconds` to answer the ask,
        or once it has accepted, to start passing the file on. Each step arms its own timer, and a
        timer that finds a later step in place does nothing."""
        with self.lock:
            rw.ask_time = time.monotonic()
            rw.timeout = seconds

        def _timeout():
            with self.lock:
                late = (self.waits.get(rw.sha) is rw and not rw.fetching and rw.ask_time > 0
                        and time.monotonic() - rw.ask_time >= rw.timeout)
            if late and self._advance(rw, cid):
                log.info('relay: %s timed out for %s', short_id(cid), rw.sha[:12])
                self.ask(rw)

        t = threading.Timer(seconds + 0.5, _timeout)
        t.daemon = True
        t.start()

    def ask(self, rw: RelayWait):
        """Walk the candidate list: send RELAY_ASK to the next viable candidate, or fall back
        to the origin when the list is exhausted."""
        while True:
            with self.lock:
                if self.waits.get(rw.sha) is not rw:
                    return                         # the file is here, or was called off at its origin
                cid = rw.candidates[rw.next_idx] if rw.next_idx < len(rw.candidates) else None
                if cid is None or cid == session_id() or cid == rw.origin.session:
                    # Reached the end, this node or the origin, so the walk is over. Decided in the
                    # step that found the wait still in force: a file called off at its origin must
                    # not be asked of it.
                    del self.waits[rw.sha]
                    break
            if cid in rw.failed:
                if not self._advance(rw, cid):
                    return                         # another thread is already walking
                continue
            with self.lock:
                relay_ch = self.links.by_peer.get(cid)
            if relay_ch is None:
                if not self._advance(rw, cid):
                    return
                continue
            try:
                # `size` lets the candidate refuse immediately when the file is over its own limit,
                # rather than leaving the walk to its timeout at every step.
                relay_ch.send_json(T_RELAY_ASK, self._relay_ask(rw))
                rw.retried = False
                rw.fetching = False
                self._arm(rw, cid, _RELAY_ASK_TIMEOUT_S)
                log.info('relay: asking %s to relay %s', short_id(cid), rw.sha[:12])
                return
            except Exception:
                if not self._advance(rw, cid):
                    return

        if not self.links.is_live(rw.origin):
            return
        try:
            if not rw.direct:
                # Over our own link's limit: no relay took it, and we may not fetch it ourselves.
                self.files.skip_over_limit(rw.origin, rw.offer, rw.size)
                return
            self.files.want(rw.offer, rw.origin)
            log.info('relay: fell back to origin for %s', rw.sha[:12])
        except Exception as e:
            log.warning('relay: fallback to origin failed: %s', e)

    def leg_stopped(self, rw: RelayWait, relay: SecureChannel):
        """`relay` stopped passing a file on to this device, or our fetch from it failed, while the
        wait goes on. When it is the current relay and the file was on its way, the start clock runs
        again: a RELAY_NO decides if one comes, and the walk moves on if none does, because a relay
        that already handed the file on has none left to send."""
        with self.lock:
            stopped = rw.fetching and relay.session == self.current_for(rw)
            if stopped:
                rw.fetching = False
        if stopped:
            self._arm(rw, relay.session, _RELAY_START_TIMEOUT_S)

    def end_wait(self, rw: RelayWait, reason: str):
        """The file a relay wait is for was called off at its origin: end the wait for good, with
        no walk on and no fallback, and stop whatever part of it is already arriving."""
        with self.lock:
            if self.waits.get(rw.sha) is not rw:
                return
            del self.waits[rw.sha]
        self.files.abort(rw.sha, reason, how=ABORTED)

    def link_gone(self, ch: SecureChannel, held: bool):
        """`ch` is no longer registered; `held` says whether it was the link of its peer. Every wait
        that depended on it goes on another way."""
        if held:
            # If a relay we were waiting on disconnected, walk to the next candidate rather than
            # falling back to the origin; see _ask_relay.
            for rw in list(self.waits.values()):
                if ch.session == self.current_for(rw) and self._advance(rw, ch.session):
                    self.ask(rw)
        elif ch.superseded:
            # The peer stays, on the link that displaced this one, but the relay dropped our wait
            # with this link and stopped what it sent over it. A wait already fetching through it
            # has no clock and nobody left to say no, so it asks the same relay again. Only a wait
            # fetched over this very link: one carried by the link that won the race is still
            # running, and asking again would displace it.
            for rw in list(self.waits.values()):
                f = self.files.transfers.fetching(rw.sha)
                if ch.session == self.current_for(rw) and rw.fetching \
                        and f is not None and f.origin is ch:
                    self.ask(rw)

    def on_ok(self, msg: dict, origin: SecureChannel):
        """Relay accepted our request; wait for its OFFER."""
        sha = str(msg.get('sha256', ''))
        rw = self.waits.get(sha)
        if rw is None or origin.session != self.current_for(rw):
            return
        log.info('relay: %s accepted relay for %s', short_id(origin.session), sha[:12])
        self._arm(rw, origin.session, _RELAY_START_TIMEOUT_S)

    def on_no(self, msg: dict, origin: SecureChannel):
        """The relay we are asking declined, or its own fetch of the file failed: walk to the next
        candidate, in whatever stage the wait is. Only the current relay can move the walk; a late
        answer from one already passed over says nothing about the step in place.

        "aborted" is the one answer that ends the wait instead: the origin called the file off
        while the relay fetched it, so nobody is left to fetch it from."""
        sha = str(msg.get('sha256', ''))
        reason = str(msg.get('reason', ''))
        rw = self.waits.get(sha)
        if rw is None or origin.session != self.current_for(rw):
            return
        if reason == 'aborted':
            self.end_wait(rw, f'{origin.name}: its source called it off')
            return
        log.info('relay: %s declined %s: %s', short_id(origin.session), sha[:12], reason)
        # A busy relay may be about to take the file on, which is worth one retry; that is a
        # question only while asking, and a relay already passing the file on is not busy.
        if reason == 'busy' and not rw.fetching and not rw.retried:
            rw.retried = True
            jitter = 0.5 + struct.unpack('>H', os.urandom(2))[0] / 65535.0

            def _retry(sha_ref=sha, rw_ref=rw, pid=origin.session):
                w = self.waits.get(sha_ref)
                if w is not rw_ref:
                    return
                with self.lock:
                    relay_ch = self.links.by_peer.get(pid)
                if relay_ch is not None:
                    try:
                        # size goes on the retry too: a relay that refuses on its own file limit can
                        # only do so if it is told the size, and leaving it off here would leave the
                        # busy path to the timeout the size field exists to avoid.
                        relay_ch.send_json(T_RELAY_ASK, self._relay_ask(rw_ref))
                        self._arm(rw_ref, pid, _RELAY_ASK_TIMEOUT_S)
                        log.info('relay: retrying %s for %s', short_id(pid), sha_ref[:12])
                        return
                    except Exception:
                        pass
                if self._advance(rw_ref, pid):
                    self.ask(rw_ref)

            t = threading.Timer(jitter, _retry)
            t.daemon = True
            t.start()
        elif self._advance(rw, origin.session):
            self.ask(rw)

    # -- relaying for a peer --
    def relaying(self, sha: str) -> bool:
        """Is some peer waiting for us to pass this file on?"""
        return sha in self.accepted

    def on_ask(self, msg: dict, origin: SecureChannel):
        """A peer asks us to relay a file.  Accept unless we are ourselves waiting for it."""
        sha = str(msg.get('sha256', ''))
        # Relay opt-out, second layer. The first is the `persistent: false` this node declares in
        # HELLO, which takes it out of everyone's election before they ask; this catches the peers
        # that handshook before the switch was set, or that computed their candidate list from a
        # roster entry someone else reported. `refused` and not `busy`: this will never change its
        # mind, so the asker must skip us at once rather than retrying.
        if self.cfg.relay_opt_out:
            origin.send_json(T_RELAY_NO, {'sha256': sha, 'reason': 'refused'})
            log.info('relay: declined %s from %s (opted out)', sha[:12], origin.name)
            return
        # Over what our link to the originator or to the asker takes: say so now. The asker's walk is
        # driven by our answer, and without one it has nothing to go on but the timeout, per
        # candidate. Lifted limits are lifted here too.
        size = int(msg.get('size', -1))
        waived = bool(msg.get('limit_waived', False))
        src = str(msg.get('from', ''))
        with self.lock:
            src_ch = self.links.by_peer.get(src)
        if src_ch is None:
            origin.send_json(T_RELAY_NO, {'sha256': sha, 'reason': 'refused'})
            log.info('relay: declined %s from %s (no link to its origin)', sha[:12], origin.name)
            return
        cap = min(origin.limit, src_ch.limit)
        if not (waived or 0 <= size <= cap):
            origin.send_json(T_RELAY_NO, {'sha256': sha, 'reason': 'refused'})
            log.info('relay: declined %s from %s (%d bytes > %d on the links it needs)', sha[:12],
                     origin.name, size, cap)
            return
        # PC is on mains, so there is no low-battery refusal.
        # A node that is itself waiting declines with `busy`, and that is what caps the depth at one
        # hop by construction rather than by assumption: views are not always consistent; AP
        # isolation can let D see C but not B, so D can pick C as its relay while C is itself
        # waiting on B. Retryable, because when a relay dies its waiters notice at slightly
        # different moments and the node answering `busy` may be about to become the new relay.
        if sha in self.waits:
            origin.send_json(T_RELAY_NO, {'sha256': sha, 'reason': 'busy'})
            log.info('relay: declined %s from %s (busy)', sha[:12], origin.name)
            return
        # Accept.
        origin.send_json(T_RELAY_OK, {'sha256': sha})
        with self.lock:
            self.accepted.setdefault(sha, set()).add(origin)
            if waived:
                self.waived.add(sha)
        log.info('relay: accepted %s for %s', sha[:12], origin.name)
        # What is here already is offered at once, be it the whole file or a part. A file still
        # arriving is otherwise offered with its first chunk only, which this waiter would have
        # missed.
        if self.files.cache.get(sha) is not None:
            self.offer_to_waiters(sha)
            return
        f = self.files.transfers.fetching(sha)
        if f is not None and f.partial.have:
            self.early_offer_to_waiters(sha, f, [origin])

    def drop_waiter(self, sha: str, ch: SecureChannel):
        """The peer behind `ch` has stopped fetching this file from us."""
        with self.lock:
            waiters = self.accepted.get(sha)
            if waiters is not None:
                waiters -= {c for c in waiters if same_peer(c, ch)}
                if not waiters:
                    del self.accepted[sha]
                    self.waived.discard(sha)

    def drop_link(self, ch: SecureChannel):
        """Remove a link that is gone from every set of waiters, and a set it leaves empty with it: a
        sha in `accepted` is what sends a pull down the streaming path."""
        with self.lock:
            for sha, waiters in list(self.accepted.items()):
                waiters.discard(ch)
                if not waiters:
                    del self.accepted[sha]
            self.waived &= set(self.accepted)

    def tell_waiters(self, sha: str, how: str):
        """The file is not coming from here, so tell every waiter that asked us to relay it. A waiter
        that has our OFFER keeps its wait open until the file is here, and without this it would wait
        on us until our link dropped. What `how` means to the waiter is written beside FAILED and
        ABORTED in clipsync.files.transfer."""
        with self.lock:
            waiters = self.accepted.pop(sha, None) or ()
            self.waived.discard(sha)
            targets = [c for c in waiters if c in self.links.clients]
        for c in targets:
            try:
                c.send_json(T_RELAY_NO, {'sha256': sha, 'reason': how})
                log.info('relay: told %s that %s %s here', c.name, sha[:12], how)
            except Exception:
                pass

    def offer_to_waiters(self, sha: str, offer: Offer = None):
        """Offer a file that is here to every waiter that asked for it via RELAY_ASK.

        A normal OFFER, deliberately: there is no READY frame, because OFFER already means "I have
        this, do you want it", the digest identifies it unambiguously, and reusing it puts the
        second half of the transfer on the path that already works: data connections, chunking,
        resume, dedup.

        `offer` is the one the file came by, and None for a file that was in the cache before anyone
        asked, whose OFFER this node may never have seen. The version is then that of the current
        clip if the file belongs to it, and none otherwise: claiming the present moment would put an
        old file over whatever the waiter holds.
        """
        with self.lock:
            waiters = self.accepted.pop(sha, None)
            waived = sha in self.waived
            self.waived.discard(sha)
        if not waiters:
            return
        if offer is None:
            path = self.files.cache.get(sha)
            if path is None:
                return
            item, clip = Item.from_path(path, sha=sha), self.files.current.clip
            held = clip is not None and any(m.sha256 == sha for m in clip.content.files())
            offer = Offer(sha, self.files.cache.names.get(sha, item.name), item.mime, item.size,
                          seq=int(time.time() * 1000), ts=clip.ts if held else 0, author=session_id(), to=())
        self._offer_on(offer, waiters, waived, 'offered %s to waiter %s')

    def early_offer_to_waiters(self, sha: str, f, waiters=None):
        """Offer the file of the fetch `f` on the first chunk, so that its waiters can start pulling
        while we are still receiving, or later to the `waiters` named, who asked after that.  Does NOT
        remove from relay_accepted; that stays so Transfers knows to use the streaming path.

        This is what makes the relay a relay rather than a store-and-forward hop, and it is worth
        the extra state: waiting for the whole file first doubles the end-to-end time for every
        relayed byte.
        """
        with self.lock:
            if waiters is None:
                waiters = list(self.accepted.get(sha) or ())
            waived = sha in self.waived
        self._offer_on(f.offer, waiters, waived, 'early offer %s to waiter %s (streaming)')

    def _offer_on(self, offer: Offer, waiters, waived: bool, what: str):
        """
        Hand someone else's file on to the waiters that asked for it. `forwarded`, so that they pass
        it no further, which keeps it to one hop.

        `seq` and `author` stay the ORIGINATOR's. A relay must not restamp them: they are two thirds
        of the seen-set key, so a waiter that also gets the file by the direct route has to compute
        the same key from both copies, and the early offer and the later one have to look like the
        same file to it. The version is restamped into this node's clock, as every forwarder's is.
        """
        for ch in waiters:
            if not self.links.is_live(ch):
                continue
            try:
                ch.send_json(T_OFFER, dataclasses.replace(offer, forwarded=True, to=(ch.session,), bundle='',
                                                          limit_waived=waived).frame())
                log.info('relay: ' + what, offer.name, ch.name)
            except Exception as e:
                log.warning('relay: offer to %s failed: %s', ch.name, e)
