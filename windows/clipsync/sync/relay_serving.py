"""
ClipSync - the files this PC passes on to LAN peers that asked it to, and the peers waiting for them.
"""
import dataclasses
import logging
from typing import NamedTuple

from clipsync.clipboard.clip import Item
from clipsync.config.checks import Amount
from clipsync.config.settings import Cfg
from clipsync.files.fetches import FAILED
from clipsync.files.offer import Offer
from clipsync.network.channel import T_OFFER, T_RELAY_NO, T_RELAY_OK
from clipsync.network.link import LinkConnection, same_peer
from clipsync.network.links import Links
from clipsync.security.identity import device
from clipsync.sync.relay_waits import RelayWaits

log = logging.getLogger('clipsync')


class _Refusal(NamedTuple):
    """Why a RELAY_ASK is declined."""

    reason: str        # what the asker is told, which says whether to come back
    why: str           # what the log says


class RelayServing:
    """
    Files this PC fetches for a LAN peer whose own way to the origin is the worse one. Mirrors
    RelayServing.kt.

    The files themselves, here or arriving, are those of `files`, the FileExchange this belongs to.
    """

    def __init__(self, cfg: Cfg, links: Links, relay_waits: RelayWaits, files):
        self.cfg, self.links, self.relay_waits, self.files = cfg, links, relay_waits, files
        self.lock = links.lock
        self.accepted = {}     # maps a sha to the set of LinkConnection waiters we accepted
        self.waived = set()    # shas we relay with the limits lifted, which our offers pass on

    def relaying(self, sha: str) -> bool:
        """Is some peer waiting for us to pass this file on?"""
        return sha in self.accepted

    def _refusal(self, sha: str, msg: dict, waived: bool, origin: LinkConnection) -> _Refusal | None:
        """Why this RELAY_ASK of `origin` is declined, or None to accept it."""
        # Relay opt-out, second layer. The first is the `persistent: false` this node declares in
        # HELLO, which takes it out of everyone's election before they ask; this catches the peers
        # that handshook before the switch was set, or that computed their candidate list from a
        # roster entry someone else reported. `refused` and not `busy`: this will never change its
        # mind, so the asker must skip us at once rather than retrying.
        if self.cfg.relay_opt_out:
            return _Refusal('refused', 'opted out')
        # Over what our link to the originator or to the asker takes: say so now. The asker's walk is
        # driven by our answer, and without one it has nothing to go on but the timeout, per
        # candidate. Lifted limits are lifted here too.
        amount = Amount(int(msg.get('size', -1)), int(msg.get('files', 1)))
        src = str(msg.get('from', ''))
        with self.lock:
            src_ch = self.links.by_peer.get(src)
        if src_ch is None:
            return _Refusal('refused', 'no link to its origin')
        cap = origin.limit.both(src_ch.limit)
        if amount.size < 0 or not amount.fits(cap, waived):
            return _Refusal('refused', f'{amount}, over the limit of {cap} on the links it needs')
        # PC is on mains, so there is no low-battery refusal.
        # A node that is itself waiting declines with `busy`, and that is what caps the depth at one
        # hop by construction rather than by assumption: views are not always consistent; AP
        # isolation can let D see C but not B, so D can pick C as its relay while C is itself
        # waiting on B. Retryable, because when a relay dies its waiters notice at slightly
        # different moments and the node answering `busy` may be about to become the new relay.
        if self.relay_waits.waiting(sha) is not None:
            return _Refusal('busy', 'busy')
        return None

    def on_ask(self, msg: dict, origin: LinkConnection):
        """A peer asks us to relay a file.  Accept unless there is a reason to decline."""
        sha = str(msg.get('sha256', ''))
        waived = bool(msg.get('limit_waived', False))
        refusal = self._refusal(sha, msg, waived, origin)
        if refusal is not None:
            origin.send_json(T_RELAY_NO, {'sha256': sha, 'reason': refusal.reason})
            log.info('relay: declined %s from %s (%s)', sha[:12], origin.name, refusal.why)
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
        f = self.files.fetches.fetching(sha)
        if f is not None and f.partial.have:
            self.early_offer_to_waiters(sha, f, [origin])

    def drop_waiter(self, sha: str, ch: LinkConnection):
        """The peer behind `ch` has stopped fetching this file from us."""
        with self.lock:
            waiters = self.accepted.get(sha)
            if waiters is not None:
                waiters -= {c for c in waiters if same_peer(c, ch)}
                if not waiters:
                    del self.accepted[sha]
                    self.waived.discard(sha)

    def drop_link(self, ch: LinkConnection):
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
        ABORTED in clipsync.files.fetches."""
        with self.lock:
            waiters = self.accepted.pop(sha, None) or ()
            self.waived.discard(sha)
        self._refuse(waiters, sha, how)

    def _refuse(self, waiters, sha: str, how: str):
        for c in waiters:
            if self.links.is_live(c):
                c.send_json(T_RELAY_NO, {'sha256': sha, 'reason': how})
                log.info('relay: told %s that %s %s here', c.name, sha[:12], how)

    def offer_to_waiters(self, sha: str, offer: Offer = None):
        """Offer a file that is here to every waiter that asked for it via RELAY_ASK.

        An OFFER, deliberately: there is no READY frame, because OFFER already means "I have
        this, do you want it", the digest identifies it unambiguously, and reusing it puts the
        second half of the transfer on the path that already works: data connections, chunking,
        resume, dedup.

        `offer` is the one the file came by, and None for a file that was in the cache before anyone
        asked, whose OFFER this node may never have seen. It then goes without a version, which the
        waiter has from the originator.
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
                # Gone or changed since it was asked for. Said at once, or the waiter would only move
                # on when its start timeout has passed.
                self._refuse(waiters, sha, FAILED)
                return
            item = Item.from_path(path, sha=sha, name=self.files.cache.names.get(sha))
            offer = Offer(sha, item.name, item.mime, item.size,
                          seq=0, ts=0, author=device(), to=())
        self._offer_on(offer, waiters, waived, 'offered %s to waiter %s')

    def early_offer_to_waiters(self, sha: str, f, waiters=None):
        """Offer the file of the fetch `f` on the first chunk, so that its waiters can start pulling
        while we are still receiving, or later to the `waiters` named, who asked after that.  Does NOT
        remove from `accepted`; that stays so Pushes and Serving know to use the streaming path.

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
        Hand someone else's file on to the waiters that asked for it. `relayed`, because it answers
        their RELAY_ASK and is no clip of its own, and `forwarded`, so that they pass it no further,
        which keeps it to one hop.
        """
        for ch in waiters:
            if self.links.is_live(ch):
                ch.send_json(T_OFFER, dataclasses.replace(offer, forwarded=True, relayed=True, to=(ch.device,),
                                                          bundle='', limit_waived=waived).frame())
                log.info('relay: ' + what, offer.name, ch.name)
