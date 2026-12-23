"""
ClipSync - the groups of files on their way here, each of which becomes one clip.
"""
import logging
from typing import NamedTuple

from clipsync.files.offer import Offer
from clipsync.network.link import LinkConnection
from clipsync.network.links import Links

log = logging.getLogger('clipsync')

# How many groups are kept at once, against a peer that starts them without end.
_MOST_GROUPS = 8


class GroupFetch:
    """A group of files being received: what its OFFERs said, and which members are here."""

    def __init__(self, offer: Offer, origin: LinkConnection):
        self.id, self.count = offer.bundle, offer.count
        self.origin = origin
        self.offer = offer     # the newest version it was offered at
        self.members = {}      # index: the member's Offer
        self.paths = {}        # index: where the member is on disk, once it is
        self.active = None     # the index of the member being fetched
        self.refetched = set() # the digests that were here, were lost, and are fetched a second time


class Dropped(NamedTuple):
    """A group that was let go of before it was complete."""
    origin: LinkConnection
    unanswered: set        # the digests of the files `origin` has yet to hear about


class Groups:
    """
    The groups being received: which members each one has, which is fetched next, and the moment one is
    complete. Mirrors Groups.kt.

    Whether a group is taken, and what becomes of it once it is complete, are the business of `files`,
    the FileExchange this belongs to: `fetch` gets one member, `apply_group` takes a complete group.

    `lock` is the one of Links, so that what becomes the current clip and which groups that ends are
    one step. The methods whose names end in _locked are for a caller that holds it.
    """

    def __init__(self, links: Links, files):
        self.links, self.files = links, files
        self.lock = links.lock
        # By group id. A group is fetched one member at a time, in order, and goes onto the clipboard
        # only once every member is here (see advance).
        self.groups: dict[str, GroupFetch] = {}
        # The announcements let go of last, as (group id, seq, device). Every member comes in an OFFER of its
        # own, and those still to come would begin the group anew, without the members before them.
        self.over: dict[tuple, bool] = {}

    def add(self, offer: Offer, origin: LinkConnection) -> tuple[GroupFetch, bool, bool] | None:
        """
        A member of a group was offered, and the group is taken.

        :return: the group, whether it is a new one, and whether the member is the one being fetched, or None
                 when that group has been let go of
        """
        with self.lock:
            if (offer.bundle, offer.seq, origin.device) in self.over:
                return None
            g = self.groups.get(offer.bundle)
            new = g is None
            if new:
                # A new group from this device replaces any older one it was still giving us.
                self.drop_older_locked(origin, offer.ts)
                g = self.groups[offer.bundle] = GroupFetch(offer, origin)
                while len(self.groups) > _MOST_GROUPS:
                    del self.groups[next(iter(self.groups))]
            elif g.origin not in self.links.clients:
                g.origin = origin               # the same group again, over a link that is still up
            if g.offer.older_than(offer):
                g.offer = offer                 # copied again while it was still arriving
            g.members[offer.index] = offer
            # By its place and not by its content, which another member may have as well.
            return g, new, offer.index == g.active

    def on_disk(self, g: GroupFetch, index: int, path: str):
        """A member of `g` is here already and need not be fetched."""
        with self.lock:
            g.paths[index] = path

    def advance(self, g: GroupFetch, again: bool = False):
        """Fetch the next member of `g` that is not here yet, or apply the group when none is left.

        `again` is a member being offered a second time while it is the one being fetched, after a
        reconnect or a catch-up: it is asked for again, which resumes it from its partial file.
        """
        with self.lock:
            full = len(g.paths) == g.count
        if full:
            self._look_again(g)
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
                g.active = waiting[0]
                origin = g.origin
        if complete:
            self.files.apply_group(g)
        else:
            self.files.fetch(offer, origin)

    def _look_again(self, g: GroupFetch):
        """
        Every member of `g` has been here, the first perhaps long before the last, and the folder is the
        user's. A member that was edited, moved or deleted meanwhile is no longer taken for here, so that
        it is fetched like any other, once: a file that something removes each time it arrives, as a virus
        scanner does, ends the group instead of being fetched for ever.
        """
        with self.lock:
            members = dict(g.members)
        found = {i: self.files.cache.get(m.sha) for i, m in members.items()}
        with self.lock:
            if self.groups.get(g.id) is not g or len(g.paths) != g.count:
                return                          # over, or another thread has looked and fetches what is lost
            lost = {members[i].sha for i, path in found.items() if path is None}
            if lost & g.refetched:
                del self.groups[g.id]
                log.warning('group %s: a file of it is gone again right after it arrived, given up', g.id[:12])
                return
            g.refetched |= lost
            g.paths = {i: path for i, path in found.items() if path is not None}
        if lost:
            log.info('group %s: %d file(s) changed or gone since they arrived, fetching them again', g.id[:12],
                     len(lost))

    def arrived(self, sha: str, path: str):
        """A file finished arriving. Every group it is a member of moves on."""
        with self.lock:
            waiting = [g for g in self.groups.values() if any(m.sha == sha for m in g.members.values())]
            for g in waiting:
                g.paths.update({i: path for i, m in g.members.items() if m.sha == sha})
                if g.active is not None and g.members[g.active].sha == sha:
                    g.active = None
        for g in waiting:
            self.advance(g)

    def drop_older_locked(self, origin: LinkConnection, ts: int):
        """Something offered by `origin` at `ts` replaces the older groups it was still giving us. It counts
        on no answer for those."""
        for bid in [k for k, v in self.groups.items() if v.origin is origin and v.offer.ts <= ts]:
            del self.groups[bid]

    def drop_outdated(self, version: tuple) -> list[Dropped]:
        """A clip of this version is here or being fetched, which stops the fetches of older clips, whoever they
        come from. An older group would only sit here, and hold its files against the limits of the folder."""
        with self.lock:
            return self._drop_locked(lambda g: g.offer.version < version, lambda g: g.active)

    def clear_locked(self) -> list[Dropped]:
        """A clip newer than any group was copied here."""
        return self._drop_locked(lambda g: True, lambda g: g.active)

    def lost(self, sha: str) -> list[Dropped]:
        """The member with this content is not going to arrive, and no group is applied without all of its
        files."""
        with self.lock:
            return self._drop_locked(lambda g: g.active is not None and g.active not in g.paths
                                     and g.members[g.active].sha == sha)

    def called_off(self, sha: str, peer: str):
        """`peer` called off a file it had offered, which ends the groups it was giving us that still lack it."""
        with self.lock:
            self._drop_locked(lambda g: g.origin.device == peer
                              and any(m.sha == sha and i not in g.paths for i, m in g.members.items()))

    def _drop_locked(self, which, answered=lambda g: None) -> list[Dropped]:
        """Drop the groups that `which` picks. `answered` names the member of a group whose origin hears of
        it another way, as it does of the one being fetched when that fetch is called off."""
        over = [g for g in self.groups.values() if which(g)]
        dropped = []
        for g in over:
            del self.groups[g.id]
            self.over[g.id, g.offer.seq, g.origin.device] = True
            while len(self.over) > _MOST_GROUPS:
                del self.over[next(iter(self.over))]
            told = g.members.get(answered(g))
            dropped.append(Dropped(g.origin, {m.sha for i, m in g.members.items() if i not in g.paths}
                                   - ({told.sha} if told else set())))
        return dropped

    def paths_locked(self) -> set:
        """Where the members that are here are on disk, for every group still arriving."""
        return {path for g in self.groups.values() for path in g.paths.values()}
