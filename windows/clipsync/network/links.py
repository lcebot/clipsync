"""
ClipSync - whom this PC is connected to.
"""
import logging
import threading
import time

from clipsync.config.checks import Amount
from clipsync.network.channel import BYE_IDLE, T_PEERS
from clipsync.network.link import LinkConnection
from clipsync.security.identity import device, short_id

log = logging.getLogger('clipsync')

# How long the link that holds a peer has to answer a PING before a newer link to that peer takes its
# place, matching Android's PROBE_MS. Several round trips on a slow mobile link, and short enough
# that a peer coming back from another network is not kept waiting.
_PROBE_TIMEOUT_S = 2


def _limit_in(entry: dict) -> Amount:
    """The limit of the link that an entry of a roster is about."""
    return Amount(int(entry.get('limit', 0)), int(entry.get('limit_files', 0)))


class Links:
    """
    The registry of live links, and what each peer reported about its own.

    `lock` is shared: the current clip, the groups on their way, the relay waits and the waiters this
    PC relays for are guarded by it too, because one decision often reads several of them together,
    such as making a copy the current clip and noting whom it goes to. It is never held across a
    socket write.
    """

    def __init__(self):
        self.lock = threading.Lock()
        self.clients: set[LinkConnection] = set()
        # The live links, keyed by the peer's `device`. By that and not by address because
        # that is what makes a duplicate visible: two names can be two names for one machine, and the
        # only moment that becomes knowable is when a second handshake proves a device already held.
        self.by_peer: dict[str, LinkConnection] = {}
        # What each direct peer told us about *its* direct peers, so this node knows the two-hop
        # neighbourhood, which a relay election and the choice of a relay for a file need.
        # A full snapshot, replaced entirely on each T_PEERS; dropped when the sender disconnects.
        self.indirect: dict[str, list[dict]] = {}
        # Peers that said BYE {reason: idle}, by `device`, and that is the whole reason this is a
        # set here rather than a flag on the dialler.
        #
        # Two devices that found each other over mDNS both dial, one of the two links is dropped as
        # a duplicate, and the survivor may be the *inbound* one. So when that peer goes to sleep,
        # the goodbye arrives on a link the dialler does not own and would never hear about. The
        # dialler asks this instead, and is told.
        #
        # Cleared by register(), because a peer that has just completed a handshake is by definition
        # awake whatever it said last time it left; and by a failed dial, because a device that will
        # not answer at all is not merely asleep and the real error is the better thing to show.
        # Those two are also what keeps a peer switched off while idle from reading as idle for the
        # life of the process, which is why the idle claim only stretches the back-off to its
        # maximum instead of suppressing the dial outright. Mirrors PeerRegistry.idlePeers.
        self.idle_peers: set[str] = set()

    #
    # The same node can be reachable two ways at once, a listed address *and* its mDNS
    # advertisement, or two listed names pointing at one machine, and both sides may dial each
    # other in the same moment. When a second connection to a known device appears, three rules decide
    # which one goes:
    #
    #   1. keep the one whose peer address is on-link, drop the other;
    #   2. if both are on-link or neither is, and the two were opened by *different* nodes, the node
    #      with the larger `device` closes the connection it opened;
    #   3. if both were opened by the *same* node, two names for one machine, keep the older.
    #
    # The rules choose between two working links, so an established link they favour has to prove it is
    # one: it keeps the peer only if it answers a PING. A peer that changed network leaves behind a
    # link that looks open from here and that rules 2 and 3 can both favour.
    #
    # Rule 2's asymmetry is essential: if both sides closed, the pair would disconnect entirely.
    # Rule 3 is not an afterthought: several names for one host is a supported configuration, and
    # without it the rule set is undefined for the case it creates.
    @staticmethod
    def _duplicate_loser(old: LinkConnection, new: LinkConnection) -> LinkConnection:
        """
        Which of two links to one peer has to go.

        Both ends compute this from the same three facts, whether each link is on-link, which node
        opened it, and which is older, so they reach the same verdict independently. That is the
        property the rules exist for: a tiebreak the two ends can disagree about closes *both*
        links and disconnects the pair. It is also why `lan` is the term here and not `via`: only a
        dialler knows whether it found the peer by mDNS or by name, so `via` is not a shared fact.
        """
        if old.lan != new.lan:
            return old if new.lan else new                 # 1. keep the one that is on-link
        if old.initiator != new.initiator:
            # 2. opened by different nodes: the link opened by the *larger* `device` goes. `initiator`
            # is true for the links this PC opened, so this picks a side, not a link we happen to
            # own.
            #
            # The larger node's link is the one to close; performing it from whichever end notices
            # first is the same close of the same socket, both ends name the same loser, and it
            # does not depend on the larger node having both links registered yet.
            loser_is_ours = device() > new.device
            return old if old.initiator == loser_is_ours else new
        # 3. same opener, two names for one machine. Keep the older: it is the one already carrying
        # traffic, and `new` is the newer by construction, having registered second.
        return new

    def register(self, ch: LinkConnection):
        """
        Claim the peer behind `ch`, or arbitrate against the link that already holds it.

        :return: None when `ch` is now the link for its peer, or the reason it must be closed with.
                 When the incumbent loses instead it is closed from here and `ch` takes its place.
        """
        dead = None                        # a link that did not answer, see _answers
        while True:
            with self.lock:
                # A peer that has just completed a handshake is awake, whatever it said last time it
                # left. Dropped here and not on the BYE, so it also covers the peer coming back on a
                # link some *other* thread dialled.
                self.idle_peers.discard(ch.device)
                other = self.by_peer.get(ch.device)
                if other is None or other is ch:
                    self.clients.add(ch)
                    self.by_peer[ch.device] = ch
                    return None
                if dead is other or self._duplicate_loser(other, ch) is other:
                    self.clients.discard(other)
                    self.clients.add(ch)
                    self.by_peer[ch.device] = ch
                    other.superseded = True
                    break
            # Outside the lock, because the answer arrives through a thread that needs it.
            if self._answers(other):
                return 'duplicate'
            # Round again rather than straight in: the peer may have been released, or taken by a
            # third link, during the wait.
            dead = other
        if dead is other:
            log.info('the %s link to %s [%s] does not answer, replacing it',
                     'outbound' if other.initiator else 'inbound', other.name, short_id(other.device))
            other.close()                  # no goodbye: nobody is there to read it
            return None
        log.info('two links to %s [%s], closing the %s one', other.name,
                 short_id(other.device), 'outbound' if other.initiator else 'inbound')
        other.bye('duplicate')
        return None

    def _answers(self, ch: LinkConnection) -> bool:
        """
        Does the peer at the other end of this registered link answer a PING in time?

        Only a PONG counts. Any other frame may be the last one the peer sent before it left, a BYE
        above all.
        """
        before = ch.pongs
        ch.ping()
        until = time.monotonic() + _PROBE_TIMEOUT_S
        while time.monotonic() < until:
            if ch.pongs != before:
                return True
            with self.lock:
                if self.by_peer.get(ch.device) is not ch:
                    return False           # its own thread found it gone first
            time.sleep(0.02)
        return False

    def unregister(self, ch: LinkConnection) -> bool:
        """Conditional on still being the registered link: a replacement may already have taken it.
        True when `ch` was the link that held its peer."""
        with self.lock:
            # Only the link that holds the peer counts. One that lost a duplicate race ends here as well,
            # while the peer is still connected; taking that for the peer leaving would drop its roster
            # and walk away from a relay that is still there.
            held = self.by_peer.get(ch.device) is ch
            self.clients.discard(ch)
            if held:
                del self.by_peer[ch.device]
                # Drop what this peer told us about its peers: the roster is a snapshot of one
                # node's direct links, so with that node gone there is nothing left to vouch for it.
                self.indirect.pop(ch.device, None)
        return held

    def holds(self, node: str) -> bool:
        """Is some link to that node still up?  Dial-time duplicate suppression asks this."""
        with self.lock:
            return node in self.by_peer

    def note_bye(self, ch: LinkConnection, reason):
        """Record an idle goodbye against the peer, whichever link it arrived on.

        Called from both ends of every control connection, the accepting one as well as the
        dialling one, because that is the whole point of keeping it by peer: the link that hears
        the goodbye is often not the link that would otherwise redial.
        """
        if reason == BYE_IDLE:
            with self.lock:
                self.idle_peers.add(ch.device)

    def is_idle(self, node: str) -> bool:
        with self.lock:
            return node in self.idle_peers

    def not_idle(self, node: str):
        """A dial that failed outright: whatever it is, it is not merely asleep."""
        if node:
            with self.lock:
                self.idle_peers.discard(node)

    def direct_peers(self) -> set:
        """The peers this node has a link to, which is what an OFFER or a CLIP of its own names in `to`.

        A device known only from a roster is left out: this node sends it nothing, and naming it would
        keep the peer that does reach it from passing the clip on. A relay election loses nothing by
        that, because only a node with a link to the originator can be a relay.
        """
        with self.lock:
            return {c.device for c in self.clients}

    def online(self) -> int:
        with self.lock:
            return len(self.clients)

    def is_live(self, ch: LinkConnection) -> bool:
        with self.lock:
            return ch in self.clients

    # -- rosters --
    def _roster(self, ch: LinkConnection) -> dict:
        """This node's direct-peer roster as one peer is told it, excluding that peer.

        Excluded because telling B that we are connected to B is noise, and one hop only: we report the
        peers we hold a connection to, never peers we learned about from someone else. That single rule
        is what makes this loop-free without sequence numbers or a TTL, bounds the traffic at one frame
        per peer per change, and leaves no stale transitive chain to age out: every entry is one hop
        from us, and we are one hop from the receiver.
        """
        with self.lock:
            entries = []
            for c in self.clients:
                if c.device != ch.device:
                    # `lan` and `limit` describe our link to that peer, which is what lets the
                    # receiver of this roster tell whether we could fetch a file for it, and how
                    # large.
                    entries.append({
                        'device': c.device, 'name': c.name,
                        'type': c.node_type, 'persistent': c.persistent,
                        'battery': c.battery, 'lan': c.lan, 'limit': c.limit.size, 'limit_files': c.limit.count,
                    })
        names = ', '.join(e.get('name', '?') for e in entries) if entries else '(empty)'
        log.info('roster for %s: %d peer(s) [%s]', ch.name, len(entries), names)
        return {'peers': entries}

    def broadcast_rosters(self):
        """Send an updated T_PEERS to every connected peer."""
        with self.lock:
            targets = list(self.clients)
        for c in targets:
            # Built when its turn comes, so that the last roster a peer gets is the latest one.
            c.send_json(T_PEERS, lambda c=c: self._roster(c))

    def on_roster(self, ch: LinkConnection, msg: dict):
        """A peer reported its direct-peer roster. Replace our record for that sender.

        Replaced entirely and never merged: the frame is a full snapshot, so a dropped one followed
        by a received one leaves the right state rather than a half-updated view of somebody else's
        LAN. An empty list is a legitimate value: "I have no other peers right now".
        """
        entries = msg.get('peers', [])
        if not isinstance(entries, list):
            return
        with self.lock:
            # A link that no longer holds its peer may still be handling a frame it read before. Its
            # roster would stay for good, because it is dropped only as the link that does hold it ends.
            if self.by_peer.get(ch.device) is not ch:
                return
            self.indirect[ch.device] = entries
        names = ', '.join(e.get('name', '?') for e in entries) if entries else '(none)'
        log.info('roster from %s: %d peer(s) [%s]', ch.name, len(entries), names)

    def leg(self, via: str, to: str):
        """The limit of `via`'s link to `to`, from the roster `via` reported, or None when it reported
        no such link."""
        with self.lock:
            entries = list(self.indirect.get(via, ()))
        for e in entries:
            if isinstance(e, dict) and e.get('device') == to:
                return _limit_in(e)
        return None

    def relay_route(self, ch: LinkConnection, amount: Amount):
        """
        A LAN peer of `ch` that could fetch a clip of `amount` from this node and pass it on: one of
        our own peers, on `ch`'s LAN by `ch`'s roster, whose link to us and to `ch` both take it.
        None when there is none, and "" when `ch` has not reported its roster yet: the caller cannot
        tell, so it offers anyway and leaves the decision to the receiver, whose SKIP says if it was
        wrong.
        """
        with self.lock:
            entries = self.indirect.get(ch.device)
            entries = list(entries) if entries is not None else None
            peers = dict(self.by_peer)
        if entries is None:
            return ''
        for e in entries:
            if not isinstance(e, dict) or not e.get('lan'):
                continue
            r = peers.get(str(e.get('device', '')))
            if r is None or r is ch:
                continue
            if amount.within(r.limit.both(_limit_in(e))):
                return r.device
        return None
