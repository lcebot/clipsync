"""
ClipSync - what to do with the files that peers offer, and with those that have arrived.
"""
import logging

from clipsync.clipboard.clip import Clip, Item
from clipsync.config.checks import MOST
from clipsync.config.settings import Cfg
from clipsync.files.cache import FileCache
from clipsync.files.fetches import ABORTED, FAILED, Fetches
from clipsync.files.offer import Offer
from clipsync.files.pushes import Pushes
from clipsync.files.serving import Serving
from clipsync.network.channel import T_ABORT, T_HAVE, T_SKIP
from clipsync.network.link import LinkConnection, same_peer
from clipsync.network.key_rotation import KeyRotation
from clipsync.network.links import Links
from clipsync.security.identity import device, short_id
from clipsync.sync.current_clip import CurrentClip
from clipsync.sync.groups import Dropped, GroupFetch, Groups
from clipsync.sync.relay_serving import RelayServing
from clipsync.sync.relay_waits import RelayWait, RelayWaits

log = logging.getLogger('clipsync')


class FileExchange:
    """
    The files peers offer, from the OFFER to the clip each one becomes, and calling a file off.

    An OFFER {name,mime,size,sha256,forwarded} is answered with HAVE (cached: re-used, nothing sent),
    SKIP (too big for that link) or WANT {ranges: missing chunks}. An ABORT {sha256} from either side
    stops a transfer, such as when the local clipboard changed while it ran. The policy is here, and
    each part it is carried out with has an object of its own: the bytes are the business of Fetches,
    Pushes and Serving, the members of a group that of Groups, fetching through a LAN peer that of
    RelayWaits, and passing files on to one that of RelayServing.
    """

    def __init__(self, cfg: Cfg, cache: FileCache, links: Links, keys: KeyRotation, current: CurrentClip):
        self.cache, self.links, self.current = cache, links, current
        self.lock = links.lock
        self.groups = Groups(links, self)
        self.relay_waits = RelayWaits(cfg, links, self)
        self.relay_serving = RelayServing(cfg, links, self.relay_waits, self)
        self.fetches = Fetches(cfg, cache, links, keys, self.relay_serving, self)
        self.pushes = Pushes(cfg, cache, keys, self.relay_serving, self.fetches)
        self.serving = Serving(cache, self.fetches, self.pushes, self.relay_serving)
        self._judged_group = None       # ((bundle, seq, author), whether it is on the clipboard), see _holds_group

    # -- how a fetch ended --
    def fetch_ended(self, sha: str, how: str, source: LinkConnection, why: str = None):
        """Our own fetch of `sha` from `source` ended without the file. When `source` is a relay this
        device waits on, the wait goes on without it. Otherwise nothing more is asked of `source`, and
        with `why`, which says that this device gave up by itself, it is told not to wait for more, and the
        groups that are not complete without the file are let go of. Not when the link is what failed: its peer
        offers the group again over the next one."""
        self.relay_serving.tell_waiters(sha, how)
        rw = self.relay_waits.waiting(sha)
        if how == FAILED and rw is not None:
            self.relay_waits.leg_stopped(rw, source)
        elif why is not None:
            source.send_json(T_SKIP, {'sha256': sha, 'reason': why})
            if self.links.is_live(source):
                self.let_go(self.groups.lost(sha), why)

    def file_arrived(self, f, path: str):
        """A file is here and in the cache, whichever way it came."""
        # Under the lock, so that a renewal of the wait under way is in the offer read below.
        with self.lock:
            rw = self.relay_waits.take(f.sha)
        # A newer offer of it may have reached the wait when the fetch was already over.
        offer = f.offer.at(rw.offer) if rw is not None and rw.offer.ts > f.offer.ts else f.offer
        self._receipt(f.sha)
        # Offer it to every waiter that asked us to relay this file.
        self.relay_serving.offer_to_waiters(f.sha, offer)
        self.groups.arrived(f.sha, path)
        # The OFFER it was fetched for says whether it is also a clip of its own, since a group it is
        # in can be older than that clip. A file of a group is none, also when the group was superseded
        # while the file was on its way.
        if not offer.bundle:
            self._adopt_file(path, offer, f.origin)

    def _receipt(self, sha: str):
        """Tell every peer a file is here, whichever way it came. A HAVE after the fact: it is what lets
        the originator count a device that got the file through a relay, or by pulling it, as done, and
        what answers whoever else has offered it meanwhile. To a peer that has not, it says nothing."""
        with self.lock:
            links = list(self.links.by_peer.values())
        for ch in links:
            ch.send_json(T_HAVE, {'sha256': sha})

    # -- calling a file off --
    def abort(self, sha: str, reason: str, notify=(), how: str = FAILED):
        """Stop every transfer of `sha`; what has arrived of it is kept for resume.
        Only for what this device decides, or for the peer it fetches `sha` from calling that
        fetch off (see on_abort). `how` is what our relay waiters are told."""
        self._stop(sha, reason, notify, how)
        log.info('transfer %s aborted: %s', sha[:12], reason)

    def _stop(self, sha: str, reason: str, notify, how: str):
        """`abort`, for a caller that says in the log itself what it stopped."""
        # A wait would take a later offer of the same file for the one being called off, and its walk
        # would go on to fetch from the next source.
        self.relay_waits.take(sha)
        self.pushes.stop(sha)
        self.fetches.stop(sha, how)
        for c in notify:
            c.send_json(T_ABORT, {'sha256': sha, 'reason': reason})
        # A waiter may have been accepted for a file no fetch was started for. One whose last chunk
        # is in and being checked is still coming.
        if self.fetches.fetching(sha) is None:
            self.relay_serving.tell_waiters(sha, how)

    @staticmethod
    def let_go(dropped: list[Dropped], why: str):
        """Answer for the files of these groups that are not going to be fetched. Each of them was offered by
        itself, and the peer counts the clip as on its way until it has heard of every one."""
        for d in dropped:
            for sha in d.unanswered:
                d.origin.send_json(T_SKIP, {'sha256': sha, 'reason': why})

    def _call_off(self, sha: str, why: str, asked: list):
        """This device wants `sha` no more: stop what brings it here, and tell the peers `asked` for it. When
        those are a relay, the origin, which offered the file, counts on an answer too."""
        rw = self.relay_waits.waiting(sha)
        self._stop(sha, why, asked, FAILED)
        if rw is not None and not any(same_peer(rw.origin, c) for c in asked):
            rw.origin.send_json(T_SKIP, {'sha256': sha, 'reason': why})

    def on_abort(self, sha: str, reason: str, ch: 'LinkConnection'):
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
        ch.unanswered.discard(sha)
        self.groups.called_off(sha, ch.device)
        self.pushes.stop_to(sha, ch.device)
        self.relay_serving.drop_waiter(sha, ch)
        rw = self.relay_waits.waiting(sha)
        if rw is not None:
            if same_peer(rw.origin, ch):
                self.relay_waits.end_wait(rw, f'{ch.name}: {reason}')
                return
            # A relay speaks for its own leg only: what it carries stops on its own, and whether the
            # file still exists is what its RELAY_NO says, so the walk keeps its way to the next
            # source and in the end to the origin.
            log.info('%s stopped passing on %s: %s', ch.name, sha[:12], reason)
            self.relay_waits.leg_stopped(rw, ch)
            return
        f = self.fetches.fetching(sha)
        if f is None or f.partial.complete() or not same_peer(f.origin, ch):
            log.info('%s stopped %s: %s', ch.name, sha[:12], reason)
            return
        self.abort(sha, f'{ch.name}: {reason}', how=ABORTED)

    def _asked(self, rw: RelayWait) -> list:
        """The relay asked for the file of a wait that is about to end, for it to be told: it would offer
        the file here all the same."""
        relay = self.links.by_peer.get(self.relay_waits.current_for(rw))
        return [relay] if relay else []

    def supersede(self, previous: Clip | None, item: Item, targets: list, dropped: list[Dropped]):
        """`item` was copied here, so whatever is still in flight for an older clip stops, in either
        direction. `previous` is the clip it replaced, `targets` the peers, and `dropped` the groups that were
        still arriving.

        A peer is told only of a file it was offered and has not answered for yet: nobody has to hear that
        the files of a clip which arrived long ago are not coming."""
        mine = {m.sha256 for m in item.files()}
        why = 'superseded by a newer clip on the PC'
        stopped = set()
        # What is on its way here first, while it is still known who sends it: the file may be one of the
        # previous clip as well, fetched again because the copy here was edited.
        for f in self.fetches.live():
            if f.sha not in mine:
                self._call_off(f.sha, why, [f.origin])
                stopped.add(f.sha)
        # Nor is a file worth having that a relay was only asked for so far.
        for rw in self.relay_waits.live():
            if rw.sha not in mine:
                self._call_off(rw.sha, why, self._asked(rw))
                stopped.add(rw.sha)
        self.let_go(dropped, why)
        waiting = {c: c.unanswered - mine for c in targets}
        old = {m.sha256 for m in previous.content.files()} - mine if previous is not None else set()
        for sha in old.union(*waiting.values()):
            notify = [c for c in targets if sha in waiting[c] or self.pushes.pushing(sha, c.device)]
            self._stop(sha, why, notify, FAILED)
            if notify:
                stopped.add(sha)
        for c, shas in waiting.items():
            c.unanswered -= shas
        if stopped:
            log.info('a newer clip was copied here, so %d file(s) under way were called off', len(stopped))

    def link_gone(self, ch: LinkConnection, held: bool):
        """`ch` is no longer registered; `held` says whether it was the link of its peer."""
        self.relay_waits.link_gone(ch, held)
        if held:
            self.pushes.link_gone(ch)
        self.fetches.link_gone(ch, held, self.relay_waits.waiting)
        self.relay_serving.drop_link(ch)

    def held_paths(self) -> set:
        """What prune must not touch: the files of the current clip, and every member already in of a
        group still arriving."""
        with self.lock:
            keep = {m.path for m in self.current.clip.content.files()} if self.current.clip else set()
            return keep | self.groups.paths_locked()

    # -- a peer offers a file --
    def on_offer(self, msg: dict, origin: LinkConnection):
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
        # A relay's OFFER answers our RELAY_ASK and is never a clip of its own. A relay offers a file
        # twice, as it starts arriving there and once it is complete, so one can come when nobody waits
        # for it, because the file is here by then or the walk moved on.
        rw = self.relay_waits.waiting(sha) if offer.relayed else None
        from_relay = rw is not None and origin.device == self.relay_waits.current_for(rw)
        if from_relay:
            # The version and the place in a group are the ones the originator offered it at. A relay
            # that held the file before it was asked never saw that OFFER and has none of its own to
            # give, and a relay's OFFER never names a group.
            offer = offer.at(rw.offer)
        # Files go through the same seen-set as text, keyed on the OFFER's `seq` where text uses its
        # `ts`. Hitting the set means we have already decided about this exact file from this
        # exact sender, so answer HAVE if we have it, and SKIP if it is not even on its way, or the
        # sender would count the offer as open. The receipt of one that is answers for it.
        elif offer.relayed or self.current.seen(offer.seq, offer.author, sha):
            if self.cache.get(sha) is not None:
                origin.send_json(T_HAVE, {'sha256': sha})
            elif not offer.relayed and self.fetches.fetching(sha) is None and self.relay_waits.waiting(sha) is None:
                origin.send_json(T_SKIP, {'sha256': sha, 'reason': 'already seen'})
            log.info('offer from %s: %s %s, ignored', origin.name, name,
                     'relayed here, but not waited for' if offer.relayed else 'already seen')
            return
        path = self.cache.get(sha)
        if path is not None:
            origin.send_json(T_HAVE, {'sha256': sha})
            log.info('offer from %s: %s already cached as %s', origin.name, name, path)
            self.cache.touch(sha)
            self.relay_waits.take(sha)             # it is here, whichever way it came
            # From here on the same as a file that has just finished. That these bytes are here
            # already does not say whether the user has just copied them or a reconnecting peer is
            # catching us up with something old, but the version in the OFFER does.
            if offer.bundle:
                self.groups.arrived(sha, path)
            else:
                self._adopt_file(path, offer, origin)
            return
        if offer.limit_waived and not offer.amount.within(origin.limit):
            log.info('offer from %s: %s (%d bytes) is over the %s limit, which its sender lifted for it',
                     origin.name, name, offer.size, 'lan' if origin.lan else 'internet')
        # A single file from this device replaces any older group it was still giving us. One it relays does not.
        if not from_relay:
            with self.lock:
                self.groups.drop_older_locked(origin, offer.ts)

        # --- Relay election ---
        # A file offered to N peers is otherwise uploaded N times, and the origin is often the
        # phone, on the link that can least afford it. Receivers coordinate and the sender does not:
        # the OFFER says who it went to, and each receiver picks the single highest-priority node in
        # `(to ∩ my LAN peers) ∪ {me} ∪ {origin if on my LAN}`, each only if its links take the file
        # (see RelayWaits.candidates). Us or the origin means WANT as usual; anyone else means ask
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
            again = self.relay_waits.offered(rw, origin)
            if again is None:
                log.info('offer from relay %s: %s, no longer waited for', short_id(origin.device), name)
                return
            if again and self.fetches.offered_again(sha):
                log.info('offer from relay %s: %s, already on its way', short_id(origin.device), name)
                return
            # Offered again with nothing arriving: a relay that drives the link puts off a WANT
            # for a file it is still receiving, and offers it again once it has it.
            log.info('offer from relay %s: %s, want directly', short_id(origin.device), name)
            self.want(offer, origin)
            return
        self.fetch(offer, origin)

    def fetch(self, offer: Offer, origin: LinkConnection):
        """
        Get one offered file: from the origin, or through the relay the election names.

        A file over this link's limit is not refused outright when a LAN peer could fetch it for us
        over links that take it; the walk then ends in a SKIP to the origin instead of a WANT, since
        we may not fetch it ourselves. Every way a relay can fail (declining, timing out, its link
        dropping, or reporting that its own fetch failed) moves the walk on, so a stale view of who
        reaches whom costs time, never the file.
        """
        if self.relay_waits.renew(offer, origin):
            self.fetches.renew(offer)
            return
        candidates = self.relay_waits.candidates(offer, origin)
        if candidates and candidates[0] != device() and candidates[0] != offer.author:
            self.relay_waits.start(RelayWait(offer, origin, candidates))
        elif offer.amount.fits(origin.limit, offer.limit_waived):
            self.want(offer, origin)
        else:
            self.skip_over_limit(origin, offer)

    def want(self, offer: Offer, origin: LinkConnection):
        """Fetch a file from this one peer."""
        self.stop_older(offer.version, f'{origin.name} offered something newer', offer.sha)
        self.fetches.want(offer, origin)

    def stop_older(self, version: tuple, why: str, keep: str = None):
        """
        A clip of this version is here or on its way, so nobody will need an older one, whoever it comes from.
        `keep` is the file that is about to be fetched for it.

        A newer clip goes on beside it, because an older one can be offered late, by a peer catching this PC
        up. An older one is stopped even when a peer waits for it through this PC: the peer is told, and walks
        on to its next source. The same goes for a file that a relay was only asked for so far.
        """
        for f in self.fetches.live():
            if f.sha != keep and f.offer.version <= version:
                self._call_off(f.sha, why, [f.origin])
                log.info('transfer %s aborted: %s', f.sha[:12], why)
        for rw in self.relay_waits.live():
            if rw.sha != keep and rw.offer.version <= version:
                self._call_off(rw.sha, why, self._asked(rw))
                log.info('transfer %s aborted: %s', rw.sha[:12], why)
        self.let_go(self.groups.drop_outdated(version), why)

    @staticmethod
    def _over_limit(origin: LinkConnection, offer: Offer) -> str:
        """What is said of an offer that does not go over the link to `origin`."""
        if offer.limit_waived:
            return f'{offer.amount}, over the most a clip can be, {MOST}'
        return f'{offer.amount}, over the {"lan" if origin.lan else "internet"} limit of {origin.limit}'

    def skip_over_limit(self, origin: LinkConnection, offer: Offer):
        why = self._over_limit(origin, offer)
        origin.send_json(T_SKIP, {'sha256': offer.sha, 'reason': why})
        log.info('offer from %s: %s skipped, %s, and no relay can take it', origin.name, offer.name, why)
        self.relay_serving.tell_waiters(offer.sha, FAILED)
        self.let_go(self.groups.lost(offer.sha), why)

    def _adopt_file(self, path: str, offer: Offer, origin: LinkConnection):
        item = Item.from_path(path, offer.mime, offer.sha, name=offer.name)
        item.limit_waived = offer.limit_waived
        self._show(Clip(item, offer.ts, offer.author), origin, forwarded=offer.forwarded, to=offer.to, seq=offer.seq)

    # -- a peer offers a group of files --
    def _on_group_offer(self, offer: Offer, origin: LinkConnection):
        """
        One member of a group. The group is decided on as a whole: its amount against this link's
        limit, unless its originator lifted the limit; its identity against the clip this node
        holds. Members are then fetched one at a time, in order, so a group moves through the same
        single transfer per peer that one file does, and goes onto the clipboard when the last is in.
        A member that is on disk already counts as in, so a group whose every file is here is applied,
        or dropped as old, without a byte moving.

        Each member goes through the same relay election as a single file. A relay offers the
        member it fetched as a single file, and Groups.arrived files it into its group by digest.
        """
        sha = offer.sha
        known = self._holds_group(offer)
        if known:
            with self.lock:
                clip = self.current.clip
                known = clip is not None and clip.sha == offer.bundle      # or it has been replaced since
                if known:
                    self.current.judge_locked(offer.bundle, offer.ts, offer.author)
        if known:
            origin.send_json(T_HAVE, {'sha256': sha})
            return
        within = offer.amount.within(origin.limit)
        if not within and not self.relay_waits.candidates(offer, origin):
            why = self._over_limit(origin, offer)
            origin.send_json(T_SKIP, {'sha256': sha, 'reason': why})
            if offer.index == 0:
                log.info('group from %s: skipped, %s, and no relay can take it', origin.name, why)
            return
        added = self.groups.add(offer, origin)
        if added is None:
            origin.send_json(T_SKIP, {'sha256': sha, 'reason': 'its group was given up'})
            return
        g, new, again = added
        if new and not within:
            log.info('group from %s: %s, over the limit, %s', origin.name, offer.amount,
                     'which its sender lifted' if offer.limit_waived else 'so through a relay')
        path = self.cache.get(sha)
        if path is not None:
            self.cache.touch(sha)
            self.groups.on_disk(g, offer.index, path)
            origin.send_json(T_HAVE, {'sha256': sha})
        self.groups.advance(g, again)

    def _holds_group(self, offer: Offer) -> bool:
        """
        Is the group of this OFFER on the clipboard, with its files as they were? If the user has edited
        one, the clipboard does not hold what is offered, also when the cache has another copy of that file.

        One answer for every OFFER of an announcement, each of which names one file of the group: the
        answer must not change half way, when a file that had to be fetched has come in, or the files named
        after that would never be added to the group.
        """
        clip = self.current.clip
        if clip is None or clip.sha != offer.bundle:
            return False
        announcement = offer.bundle, offer.seq, offer.author
        judged = self._judged_group
        if judged is None or judged[0] != announcement:
            paths = {}                          # by digest, because a group may hold one content twice
            for m in clip.content.files():
                paths.setdefault(m.sha256, set()).add(m.path)
            judged = announcement, all(self.cache.get(sha) in held for sha, held in paths.items())
            self._judged_group = judged
        return judged[1]

    def apply_group(self, g: GroupFetch):
        """Every member of a group is here: put them all on the clipboard, and forward the group
        where a single file would go."""
        try:
            members = [Item.from_path(g.paths[i], g.members[i].mime, g.members[i].sha, name=g.members[i].name)
                       for i in range(g.count)]
        except OSError as e:
            log.warning('group %s: a file of it is gone, given up: %s', g.id[:12], e)
            return
        item = Item.group(members, limit_waived=g.offer.limit_waived)
        item._sha = g.id                        # the originator's id, which every node keys on
        self._show(Clip(item, g.offer.ts, g.offer.author), g.origin, forwarded=g.offer.forwarded,
                   to=g.offer.to, seq=g.offer.seq)

    def _show(self, clip: Clip, origin: LinkConnection, *, forwarded: bool, to, seq: int):
        """A clip of files is here in full. Once it is the current one, the folder may have files over
        its limits that were kept for the clip before."""
        if self.current.adopt(clip, origin, forwarded=forwarded, to=to, seq=seq):
            self.stop_older(clip.version, f'{origin.name} sent something newer', clip.sha)
            self.cache.prune(self.held_paths())
