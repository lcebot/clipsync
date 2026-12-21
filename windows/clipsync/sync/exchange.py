"""
ClipSync - the files that peers offer.
"""
import logging

from clipsync.clipboard.clip import Clip, Item
from clipsync.config.settings import Cfg
from clipsync.files.cache import FileCache
from clipsync.files.offer import Offer
from clipsync.files.transfer import ABORTED, FAILED, Fetch, GroupFetch, Transfers, same_peer
from clipsync.network.channel import T_ABORT, T_HAVE, T_SKIP, SecureChannel
from clipsync.network.key_rotation import KeyRotation
from clipsync.network.links import Links
from clipsync.security.identity import session_id, short_id
from clipsync.sync.current_clip import CurrentClip
from clipsync.sync.relay import Relay, RelayWait

log = logging.getLogger('clipsync')


class FileExchange:
    """
    The files peers offer, from the OFFER to the clip each one becomes, and calling a file off.

    An OFFER {name,mime,size,sha256,forwarded} is answered with HAVE (cached: re-used, nothing sent),
    SKIP (too big for that link) or WANT {ranges: missing chunks}. An ABORT {sha256} from either side
    stops a transfer, such as when the local clipboard changed while it ran. The bytes are Transfers'
    business, whose host this is, and fetching through a LAN peer is Relay's.
    """

    def __init__(self, cfg: Cfg, cache: FileCache, links: Links, keys: KeyRotation, current: CurrentClip):
        self.cache, self.links, self.current = cache, links, current
        self.lock = links.lock
        # Groups of files arriving, by group id. A group is fetched one member at a time, in order,
        # and goes onto the clipboard only once every member is here (see _group_next).
        self.groups: dict[str, GroupFetch] = {}
        self.transfers = Transfers(cfg, cache, keys, self)
        self.relay = Relay(cfg, links, self)

    # -- what Transfers asks of its host --
    def is_live(self, ch: SecureChannel) -> bool:
        return self.links.is_live(ch)

    def relaying(self, sha: str) -> bool:
        return self.relay.relaying(sha)

    def early_offer_to_waiters(self, sha: str, f: Fetch):
        self.relay.early_offer_to_waiters(sha, f)

    def fetch_ended(self, sha: str, how: str, source: SecureChannel):
        """Our own fetch of `sha` from `source` ended without the file. When `source` is a relay this
        device waits on, the wait goes on without it."""
        self.relay.tell_waiters(sha, how)
        rw = self.relay.waits.get(sha)
        if how == FAILED and rw is not None:
            self.relay.leg_stopped(rw, source)

    def file_arrived(self, f, path: str):
        """A file is here and in the cache, whichever way it came."""
        with self.lock:
            rw = self.relay.waits.pop(f.sha, None)
        # A newer offer of it may have reached the wait when the fetch was already over.
        offer = f.offer.at(rw.offer) if rw is not None and rw.offer.ts > f.offer.ts else f.offer
        self._receipt(f.sha, offer.author)
        # Offer it to every waiter that asked us to relay this file.
        self.relay.offer_to_waiters(f.sha, offer)
        self._member_done(f.sha, path)
        # The OFFER it was fetched for says whether it is also a clip of its own, since a group it is
        # in can be older than that clip. A file of a group is none, also when the group was superseded
        # while the file was on its way.
        if not offer.bundle:
            self._adopt_file(path, offer, f.origin)

    def _receipt(self, sha: str, origin_session: str):
        """Tell the originator a file is here, whichever way it came. A HAVE after the fact: it is
        what lets the originator count a device that got the file through a relay, or by pulling
        it, as done."""
        with self.lock:
            ch = self.links.by_peer.get(origin_session)
        if ch is None:
            return
        try:
            ch.send_json(T_HAVE, {'sha256': sha})
        except Exception as e:
            log.info('receipt for %s to %s failed: %s', sha[:12], ch.name, e)

    # -- calling a file off --
    def abort(self, sha: str, reason: str, notify=(), how: str = FAILED):
        """Stop every transfer of `sha`; what has arrived of it is kept for resume.
        Only for what this device decides, or for the peer it fetches `sha` from calling that
        fetch off (see on_abort). `how` is what our relay waiters are told."""
        # A wait would take a later offer of the same file for the one being called off, and its walk
        # would go on to fetch from the next source.
        self.relay.waits.pop(sha, None)
        self.transfers.stop(sha, how)
        for c in notify:
            try:
                c.send_json(T_ABORT, {'sha256': sha, 'reason': reason})
            except Exception:
                pass
        log.info('transfer %s aborted: %s', sha[:12], reason)
        # A waiter may have been accepted for a file no fetch was started for. One whose last chunk
        # is in and being checked is still coming.
        if self.transfers.fetching(sha) is None:
            self.relay.tell_waiters(sha, how)

    def on_abort(self, sha: str, reason: str, ch: 'SecureChannel'):
        """
        An ABORT speaks for the transfers between `ch` and this device, and for nothing else. What
        we send that peer stops. A waiter that stopped pulling leaves the waiter list while our own
        fetch and every other waiter carry on; only the peer this device fetches the file from can
        call off that fetch, which is what tells the other waiters.

        The peer that offered a file we wait on a relay for speaks for that wait too: the relay is
        fetching the same file from it and is about to be called off as well, so the wait ends here
        rather than walking on to an origin that has superseded the file. Every other peer's ABORT
        during a wait speaks for its relay leg alone.
        """
        self.transfers.stop_push(sha, ch.session)
        self.relay.drop_waiter(sha, ch)
        rw = self.relay.waits.get(sha)
        if rw is not None:
            if same_peer(rw.origin, ch):
                self.relay.end_wait(rw, f'{ch.name}: {reason}')
                return
            # A relay speaks for its own leg only: what it carries stops on its own, and whether the
            # file still exists is what its RELAY_NO says, so the walk keeps its way to the next
            # source and in the end to the origin.
            log.info('%s stopped passing on %s: %s', ch.name, sha[:12], reason)
            self.relay.leg_stopped(rw, ch)
            return
        f = self.transfers.fetching(sha)
        if f is None or f.partial.complete() or not same_peer(f.origin, ch):
            log.info('%s stopped %s: %s', ch.name, sha[:12], reason)
            return
        self.abort(sha, f'{ch.name}: {reason}', how=ABORTED)

    def supersede(self, previous: Clip | None, item: Item, targets: list):
        """`item` was copied here, so whatever is still in flight for an older clip stops, in either
        direction. `previous` is the clip it replaced, which `targets`, the peers, may be fetching."""
        mine = {m.sha256 for m in item.files()}
        if previous is not None:
            for m in previous.content.files():
                if m.sha256 not in mine:
                    self.abort(m.sha256, 'superseded by a newer clip on the PC', notify=targets)
        for f in self.transfers.live():
            if f.sha not in mine:
                self.abort(f.sha, 'superseded by a newer clip on the PC', notify=[f.origin])
        # Nor is a file worth having that a relay was only asked for so far. The relay is told, or it
        # would offer the file here all the same.
        for sha, rw in list(self.relay.waits.items()):
            if sha not in mine:
                relay = self.links.by_peer.get(self.relay.current_for(rw))
                self.abort(sha, 'superseded by a newer clip on the PC', notify=[relay] if relay else ())

    def link_gone(self, ch: SecureChannel, held: bool):
        """`ch` is no longer registered; `held` says whether it was the link of its peer."""
        self.relay.link_gone(ch, held)
        self.transfers.link_gone(ch, held, self.relay.waits)
        self.relay.drop_link(ch)

    def held_paths(self) -> set:
        """What prune must not touch: the files of the current clip, and every member already in of a
        group still arriving."""
        with self.lock:
            keep = {m.path for m in self.current.clip.content.files()} if self.current.clip else set()
            for g in self.groups.values():
                keep.update(g.paths.values())
        return keep

    # -- a peer offers a file --
    def on_offer(self, msg: dict, origin: SecureChannel):
        try:
            offer = Offer.read(msg, origin)
        except ValueError as e:
            log.warning('%s sent a %s', origin.name, e)
            origin.send_json(T_SKIP, {'sha256': str(msg.get('sha256', '')), 'reason': str(e)})
            return
        if offer.bundle:
            self._on_group_offer(offer, origin)
            return
        sha, name = offer.sha, offer.name
        # Files go through the same seen-set as text, keyed on the OFFER's `seq` where text uses its
        # `ts`. Hitting the set means we have already decided about this exact file from this
        # exact sender, so answer HAVE if we have it, and otherwise say nothing.
        #
        # The relay we asked is the exception: its OFFER carries the originator's seq and from, so it
        # has the very key the originator's OFFER put in the set, and is the answer we are waiting for.
        rw = self.relay.waits.get(sha)
        from_relay = rw is not None and origin.session == self.relay.current_for(rw)
        if from_relay:
            # The version and the place in a group are the ones the originator offered it at. A relay
            # that held the file before it was asked never saw that OFFER and has none of its own to
            # give, and a relay's OFFER never names a group.
            offer = offer.at(rw.offer)
        if self.current.seen(offer.seq, offer.author, sha) and not from_relay:
            if self.cache.get(sha) is not None:
                origin.send_json(T_HAVE, {'sha256': sha})
            log.info('offer from %s: %s already seen, ignored', origin.name, name)
            return
        path = self.cache.get(sha)
        if path is not None:
            origin.send_json(T_HAVE, {'sha256': sha})
            log.info('offer from %s: %s already cached as %s', origin.name, name, path)
            self.cache.touch(sha)
            self.relay.waits.pop(sha, None)        # it is here, whichever way it came
            # From here on the same as a file that has just finished. That these bytes are here
            # already does not say whether the user has just copied them or a reconnecting peer is
            # catching us up with something old, but the version in the OFFER does.
            if offer.bundle:
                self._member_done(sha, path)
            else:
                self._adopt_file(path, offer, origin)
            return
        if offer.size > origin.limit and offer.limit_waived:
            log.info('offer from %s: %s (%d bytes) is over the %s limit, which its sender lifted for it',
                     origin.name, name, offer.size, 'lan' if origin.lan else 'internet')
        # A single file from this device replaces any older group it was still giving us.
        with self.lock:
            self._drop_groups_locked(origin, offer.ts)

        # --- Relay election ---
        # A file offered to N peers is otherwise uploaded N times, and the origin is often the
        # phone, on the link that can least afford it. Receivers coordinate and the sender does not:
        # the OFFER says who it went to, and each receiver picks the single highest-priority node in
        # `(to ∩ my LAN peers) ∪ {me} ∪ {origin if on my LAN}`, each only if its links take the file
        # (see Relay.candidates). Us or the origin means WANT as usual; anyone else means ask
        # that one node to fetch it and wait.
        #
        # The *single highest* matters rather than merely someone who could serve: with a looser
        # rule D asks C while C is itself waiting on B, a chain forms, latency stacks and one
        # failure cascades.
        if from_relay:
            # This OFFER is from the relay we asked, so skip election and WANT directly. Its size
            # was checked against our link to it when it was chosen. The wait stays until the file
            # is here, so that a relay lost halfway, or one whose own fetch fails (its RELAY_NO
            # "failed"), still moves the walk on and in the end back to the origin, where the
            # partial file resumes; and so that the origin calling the file off (its ABORT, or the
            # relay's RELAY_NO "aborted") ends it.
            with self.lock:
                again = rw.fetching
                rw.fetching = True
            f = self.transfers.fetching(sha)
            if again and f is not None and f.streams:
                log.info('offer from relay %s: %s, already on its way', short_id(origin.session), name)
                return
            # Offered again with nothing arriving: a relay that drives the link puts off a WANT
            # for a file it is still receiving, and offers it again once it has it.
            log.info('offer from relay %s: %s, want directly', short_id(origin.session), name)
            self.want(offer, origin)
            return
        self._fetch(offer, origin, offer.size, offer.limit_waived)

    def _fetch(self, offer: Offer, origin: SecureChannel, size: int, waived: bool):
        """
        Get one offered file: from the origin, or through the relay the election names. `size` is
        what the limits are checked against, the group's total for a file of a group.

        A file over this link's limit is not refused outright when a LAN peer could fetch it for us
        over links that take it; the walk then ends in a SKIP to the origin instead of a WANT, since
        we may not fetch it ourselves. Every way a relay can fail (declining, timing out, its link
        dropping, or reporting that its own fetch failed) moves the walk on, so a stale view of who
        reaches whom costs time, never the file.
        """
        if self.relay.renew(offer, origin):
            self.transfers.renew(offer)
            return
        direct = waived or size <= origin.limit
        candidates = self.relay.candidates(offer.author, origin, set(offer.to), size, waived)
        if candidates and candidates[0] != session_id() and candidates[0] != offer.author:
            self.relay.start(RelayWait(offer, origin, candidates, size, waived, direct))
        elif direct:
            self.want(offer, origin)
        else:
            self.skip_over_limit(origin, offer, size)

    def want(self, offer: Offer, origin: SecureChannel):
        """Fetch a file from this one peer."""
        # A new offer from this device supersedes what it was still to send us, but its links also
        # carry files it relays, so the later offer need not be the newer clip.
        for f in self.transfers.live():
            if f.sha != offer.sha and f.origin is origin and f.offer.ts <= offer.ts:
                self.abort(f.sha, f'{origin.name} offered something newer', notify=[origin])
        self.transfers.want(offer, origin)

    def skip_over_limit(self, origin: SecureChannel, offer: Offer, size: int):
        link = 'lan' if origin.lan else 'internet'
        origin.send_json(T_SKIP, {'sha256': offer.sha, 'reason': f'{size} bytes > {origin.limit} ({link} link)'})
        log.info('offer from %s: %s (%d bytes) skipped, over the %s limit and no relay can take it',
                 origin.name, offer.name, size, link)
        self.relay.tell_waiters(offer.sha, FAILED)

    def _adopt_file(self, path: str, offer: Offer, origin: SecureChannel):
        item = Item.from_path(path, offer.mime, offer.sha)
        item.limit_waived = offer.limit_waived
        self._show(Clip(item, offer.ts, offer.author), origin, forwarded=offer.forwarded, to=offer.to, seq=offer.seq)

    # -- a peer offers a group of files --
    def _on_group_offer(self, offer: Offer, origin: SecureChannel):
        """
        One member of a group. The group is decided on as a whole: its total against this link's
        limit, unless its originator lifted the limit; its identity against the clip this node
        holds. Members are then fetched one at a time, in order, so a group moves through the same
        single transfer per peer that one file does, and goes onto the clipboard when the last is in.
        A member that is on disk already counts as in, so a group whose every file is here is applied,
        or dropped as old, without a byte moving.

        Each member goes through the same relay election as a single file. A relay offers the
        member it fetched as a single file, and `_member_done` files it into its group by digest.
        """
        sha, total, waived = offer.sha, offer.total, offer.limit_waived
        link = 'lan' if origin.lan else 'internet'
        # Noted for the relay's sake alone, which offers a member again once it has all of it. When
        # this node has the member by then and waits no longer, that OFFER would pass for a clip of
        # its own. The answer does not matter here, where a group is offered again to resume it.
        self.current.seen(offer.seq, offer.author, sha)
        with self.lock:
            known = self.current.clip is not None and self.current.clip.sha == offer.bundle
            if known:
                self.current.judge_locked(offer.bundle, offer.ts, offer.author)
        if known:
            origin.send_json(T_HAVE, {'sha256': sha})
            return
        if total > origin.limit and not waived and not self.relay.candidates(
                offer.author, origin, set(offer.to), total, False):
            origin.send_json(T_SKIP, {'sha256': sha,
                                      'reason': f'group of {total} bytes > {origin.limit} ({link} link)'})
            if offer.index == 0:
                log.info('group from %s: %d files, %d bytes, skipped, over the %s limit and no relay can'
                         ' take it', origin.name, offer.count, total, link)
            return
        with self.lock:
            g = self.groups.get(offer.bundle)
            if g is None:
                # A new group from this device replaces any older one it was still giving us.
                self._drop_groups_locked(origin, offer.ts)
                g = self.groups[offer.bundle] = GroupFetch(offer, origin)
                if total > origin.limit:
                    log.info('group from %s: %d files, %d bytes, over the %s limit, %s', origin.name,
                             offer.count, total, link,
                             'which its sender lifted' if waived else 'so through a relay')
            elif g.origin not in self.links.clients:
                g.origin = origin               # the same group again, over a link that is still up
            if offer.ts > g.offer.ts:
                g.offer = offer                 # copied again while it was still arriving
            g.members[offer.index] = offer
            reoffer = sha == g.active
        path = self.cache.get(sha)
        if path is not None:
            self.cache.touch(sha)
            with self.lock:
                g.paths[offer.index] = path
            origin.send_json(T_HAVE, {'sha256': sha})
        self._group_next(g, again=reoffer)

    def _group_next(self, g: GroupFetch, again: bool = False):
        """Fetch the next member of `g` that is not here yet, or apply the group when none is left.

        `again` is a member being offered a second time while it is the one being fetched, after a
        reconnect or a catch-up: it is asked for again, which resumes it from its partial file.
        """
        with self.lock:
            if self.groups.get(g.id) is not g:
                return                          # superseded or already applied
            complete = len(g.paths) == g.count
            if complete:
                del self.groups[g.id]
            else:
                if g.active is not None and not again:
                    return
                waiting = sorted(i for i in g.members if i not in g.paths)
                if not waiting:
                    return                      # the next member has not been offered yet
                offer = g.members[waiting[0]]
                g.active = offer.sha
                origin = g.origin
        if complete:
            self._apply_group(g)
        else:
            self._fetch(offer, origin, g.total, g.offer.limit_waived)

    def _member_done(self, sha: str, path: str):
        """A file finished arriving. Every group it is a member of moves on."""
        with self.lock:
            waiting = [g for g in self.groups.values() if any(m.sha == sha for m in g.members.values())]
            for g in waiting:
                g.paths.update({i: path for i, m in g.members.items() if m.sha == sha})
                if g.active == sha:
                    g.active = None
        for g in waiting:
            self._group_next(g)

    def _drop_groups_locked(self, origin: SecureChannel, ts: int):
        for bid in [k for k, v in self.groups.items() if v.origin is origin and v.offer.ts <= ts]:
            del self.groups[bid]

    def _apply_group(self, g: GroupFetch):
        """Every member of a group is here: put them all on the clipboard, and forward the group
        where a single file would go."""
        members = [Item.from_path(g.paths[i], g.members[i].mime, g.members[i].sha) for i in range(g.count)]
        item = Item.group(members, limit_waived=g.offer.limit_waived)
        item._sha = g.id                        # the originator's id, which every node keys on
        self._show(Clip(item, g.offer.ts, g.offer.author), g.origin, forwarded=g.offer.forwarded,
                   to=g.offer.to, seq=g.offer.seq)

    def _show(self, clip: Clip, origin: SecureChannel, *, forwarded: bool, to, seq: int):
        """A clip of files is here in full. Once it is the current one, the folder may have files over
        its limits that were kept for the clip before."""
        if self.current.adopt(clip, origin, forwarded=forwarded, to=to, seq=seq):
            self.cache.prune(self.held_paths())
