"""
ClipSync - the current clip: what becomes it, and whom it is sent to.
"""
import dataclasses
import json
import logging

from clipsync.clipboard.clip import Clip, Item
from clipsync.clipboard.local import LocalClipboard
from clipsync.config.schedule import now_ms
from clipsync.config.settings import frame_limit
from clipsync.files.offer import Offer, local_ts
from clipsync.network.channel import FRAME_OVERHEAD, T_CLIP, T_OFFER
from clipsync.network.link import LinkConnection
from clipsync.network.links import Links
from clipsync.security.identity import device

log = logging.getLogger('clipsync')

# What becomes of a received clip, see CurrentClip.judge_locked.
_OLDER, _SAME, _NEWER = 'older', 'same', 'newer'


class CurrentClip:
    """
    The clip this PC holds, and the one rule for what replaces it: the newer version wins, whatever
    way a clip came and whatever it holds.
    """

    def __init__(self, links: Links, clipboard: LocalClipboard):
        self.links, self.clipboard = links, clipboard
        self.lock = links.lock
        # The clip this node holds, or None. Replaced as a whole, under the lock.
        self.clip: Clip | None = None
        # Last 64 "stamp:author:sha" keys, for dedup across any topology. The sha is part of the key
        # because two different clips can share a millisecond and a sender, and because files join
        # this set too, keyed on the OFFER's `seq`, where the digest is the whole identity.
        self.seen_set = {}

    def announce(self, clip: Clip, targets, *, forwarded=False, to=(), seq=0):
        """Push text, or offer a file or a group, at the clip's own version.

        `to` names those who have it already, beyond the peers this node has a link to. A forwarded file
        keeps its originator's `seq` and author; one this node offers itself, a copy of its own or a
        catch-up, names this node, because that is whom a relay would have to fetch it from.
        """
        item = clip.content
        covered = tuple(self.links.direct_peers() | set(to))
        text_size, frame, offers = 0, b'', []
        if item.kind == 'text':
            text_size = len(item.text.encode('utf-8'))
            msg = {
                'ts': clip.ts,
                'from': clip.author,
                'to': list(covered),
                'forwarded': forwarded,
                'mime': 'text/plain',
                'sha256': clip.sha,
                'data': item.text,
            }
            if item.sensitive:
                msg['sensitive'] = True
            frame = json.dumps(msg, ensure_ascii=False).encode('utf-8')
        else:
            # Every member of a group at once, under one seq: the receiver fetches them in order
            # itself, so the offers only have to tell it what the group holds.
            seq = seq or now_ms()
            author = clip.author if forwarded else device()
            offers = [Offer(m.sha256, m.name, m.mime, m.size, seq, clip.ts, author, covered, forwarded,
                            item.limit_waived) for m in item.files()]
            if item.kind == 'files':
                offers = [dataclasses.replace(o, bundle=item.sha256, index=i, count=len(offers), total=item.size)
                          for i, o in enumerate(offers)]

        for c in targets:
            if item.kind == 'text':
                if text_size > c.peer_max_text:
                    log.info('not sending %s to %s: %d bytes > %d, the largest text it takes', item, c.name,
                             text_size, c.peer_max_text)
                    continue
                if len(frame) + FRAME_OVERHEAD > frame_limit(c.peer_max_text):
                    log.info('not sending %s to %s: %d bytes once encoded > %d, the largest frame it takes',
                             item, c.name, len(frame), frame_limit(c.peer_max_text))
                    continue
                c.send(T_CLIP, frame)
                if forwarded:
                    log.info('forwarded clip to %s', c.name)
            elif not item.amount.fits(c.limit, item.limit_waived) and (
                    item.limit_waived or self.links.relay_route(c, item.amount) is None):
                # With the limits lifted a relay takes no more than this link does.
                log.info('not offering %s to %s: %s, over its limit of %s (%s link), and no relay can take it',
                         item.name, c.name, item.amount, c.limit, 'lan' if c.lan else 'internet')
            else:
                # In place of what an older clip left: a peer fetches the newest one, and says nothing of the
                # files of another that it had not come to.
                c.unanswered = {o.sha for o in offers}
                for o in offers:
                    c.send_json(T_OFFER, o.frame())
                log.info('offered %s to %s%s', item if item.kind == 'files' else item.name, c.name,
                         ' (forwarded)' if forwarded else '')

    def catch_up(self, ch: LinkConnection, peer_clip_ts: int, peer_clip_sha: str):
        """Send our clip if it is newer than the peer's.

        There is no hub: each side states its `(version, sha256)` in HELLO and the one holding the
        newer content sends it. Both evaluate independently, only the newer one acts, and no request
        frame is needed, so catching a device back up does not depend on any one particular machine
        having been awake. A peer that holds no clip says so with a version of 0 and may leave the
        digest out.

        Files take part too, same as Android's catchUp(). announce() sends them as an OFFER, and
        a peer that already has the bytes answers HAVE, so the cost of offering something it
        does not need is one frame, while *not* offering would leave a device that went offline
        before the transfer finished unable to get the file without a fresh copy.
        """
        clip = self.clip
        if clip is None or peer_clip_sha == clip.sha:
            return
        # HELLO does not carry the author of the peer's clip, so ch.device is an approximation, which
        # is wrong when that clip was originated by a third node.  The sha check above handles the
        # common case; the author is a tiebreak. A `clip_ts` of 0 says that the peer holds nothing.
        theirs = local_ts(peer_clip_ts, ch)
        if theirs > 0 and clip.version <= (theirs, ch.device):
            return
        self.announce(clip, [ch])

    def is_current(self, item: Item) -> bool:
        clip = self.clip
        return clip is not None and clip.content is item

    def seen(self, stamp: int, author: str, sha: str) -> bool:
        """Has this exact clip been dealt with already? Notes it for the next time, up to 64 of them.

        The digest is part of the key: two different clips from one sender can land in the same
        millisecond, and a key without it would drop the second one without trace. `stamp` is the
        `seq` its originator gave a file, or the `ts` of a text. A text that is passed on has the `ts`
        of the clock it was passed on by, so a copy that comes by another route is new here, and
        judge_locked is what stops it.
        """
        key = f'{stamp}:{author}:{sha}'
        with self.lock:
            seen = key in self.seen_set
            self.seen_set[key] = True
            while len(self.seen_set) > 64:
                self.seen_set.pop(next(iter(self.seen_set)))
        return seen

    def judge_locked(self, sha: str, ts: int, author: str, item: Item = None) -> str:
        """
        How a received clip compares with the one this node holds; the caller holds the lock. The one
        comparison for text, files and groups alike, and it is by version alone.

        That a content was sent or received before says nothing: a copy of A after B is a new clip,
        and an old one coming round again carries its old version. Newer content that is already the
        current clip's brings nothing but its version, which is taken over here, so that all nodes
        go on agreeing about what is current. Unless the `item` received has something that the clipboard
        lacks, see _adds_locked.
        """
        if self.clip is None:
            return _NEWER
        if (ts, author) <= self.clip.version:
            return _OLDER
        if sha != self.clip.sha or (item is not None and self._adds_locked(item)):
            return _NEWER
        self.clip = dataclasses.replace(self.clip, ts=ts, author=author)
        return _SAME

    def _adds_locked(self, item: Item) -> bool:
        """Has this item, of the current clip's content, something that the clipboard lacks? A text may be
        marked sensitive while the one held is not, which the other nodes have to hear of as well. And
        files that had to be fetched are here under other paths, because those the clipboard names have been
        changed or deleted since."""
        held = self.clip.content
        return (item.sensitive and not held.sensitive
                or [f.path for f in item.files()] != [f.path for f in held.files()])

    def adopt(self, clip: Clip, origin: LinkConnection, *, forwarded: bool, to, seq: int = 0) -> bool:
        """Apply a received clip whose content is here in full, and forward it, if it is newer than
        the current one.

        Forward to exactly `my peers ∖ to`: the ones the origin could not reach itself. One hop
        only: a frame we forward is marked so and nobody forwards it again, which bounds the
        depth at two without a TTL, and it never goes back down the link it arrived on. Forwarding
        to every other connected device would re-offer a file to a peer that already had it and
        bounce it back and forth on a node with two peers. It goes at its version in this node's
        clock, because the next hop has no offset to the origin, and keeps the originator's author
        and `seq`, so that everyone's seen-set agrees about which clip this is.

        :return: whether it became the current clip
        """
        item = clip.content
        with self.lock:
            verdict = self.judge_locked(clip.sha, clip.ts, clip.author, item)
            if verdict == _NEWER:
                self.clip = clip
            others = [c for c in self.links.clients if c is not origin]
        if verdict != _NEWER:
            # A large file can finish after a newer clip has arrived. It stays in the cache, but the
            # clipboard keeps the newer clip, and like older text it goes no further.
            log.info('remote(%s) clip %s is %s; not applied', origin.name, item,
                     'older than the current clip' if verdict == _OLDER else 'the current clip already')
            return False
        origin.unanswered.clear()       # it holds this clip, and fetches none of an older one
        log.info('applied remote(%s) clip locally (%s%s)', origin.name, item,
                 ', forwarded' if forwarded else '')
        self.clipboard.put(item)
        covered = {*to, clip.author, device()}
        targets = [c for c in others if c.device not in covered]
        if targets and not forwarded:
            self.announce(clip, targets, forwarded=True, to=covered, seq=seq)
        return True

    def on_remote_text(self, item: Item, origin: LinkConnection, msg: dict) -> Clip | None:
        """Apply a received text. Returns the clip when it became the current one."""
        if self.seen(msg['ts'], msg['from'], item.sha256):
            return None
        clip = Clip(item, local_ts(msg['ts'], origin), msg['from'])
        applied = self.adopt(clip, origin, forwarded=bool(msg.get('forwarded')), to=msg['to'])
        return clip if applied else None
