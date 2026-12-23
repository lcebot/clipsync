"""
ClipSync - a file as it is described to a peer: its name, type and digest, and the OFFER frame.
"""
import dataclasses
import hashlib
import mimetypes
import os
import re

from clipsync.config.checks import Amount
from clipsync.network.link import LinkConnection


_MIME = {'.png': 'image/png', '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg', '.gif': 'image/gif', '.webp': 'image/webp',
         '.bmp': 'image/bmp', '.pdf': 'application/pdf', '.txt': 'text/plain', '.zip': 'application/zip',
         '.mp4': 'video/mp4', '.mp3': 'audio/mpeg', '.apk': 'application/vnd.android.package-archive'}

# What a transfer on its way here is called: the name it will have, and this. A name of our own, because
# files_dir may be a folder other programs work in too, and `.part` is what browsers call theirs. Whatever
# ends in it is ours to resume and to delete.
PART_SUFFIX = '.clipsync-part'

_DIGEST = re.compile('[0-9a-f]{64}')

# What is trimmed from the ends of a name: every character up to the space, as Java's trim() does.
_BLANK = ''.join(map(chr, range(33)))

# The longest name a received file gets, in characters and in bytes of UTF-8, and the longest ending,
# dot included, that counts as its extension.
_MAX_NAME, _MAX_NAME_BYTES, _MAX_EXT = 150, 200, 16


def guess_mime(name: str) -> str:
    ext = os.path.splitext(name)[1].lower()
    return _MIME.get(ext) or mimetypes.guess_type(name)[0] or 'application/octet-stream'


def _utf8_size(text: str) -> int:
    return len(text.encode('utf-8', 'surrogatepass'))


def _safe_name(name: str) -> str:
    """A peer's file name reduced to something that can only land inside files_dir.

    `\\` is folded to `/` first because the name came from another platform, where it may not be a
    separator at all; what is before the last one is then dropped. The character filter is the set
    Windows refuses.

    A long name loses the end of its stem and keeps its extension, because that is what says which
    program opens the file. The cap in characters is well under MAX_PATH's share for a name, and the one
    in bytes leaves room for PART_SUFFIX and the like in the 255 bytes Android's filesystem allows.

    `.` and `..` survive all of that: neither has a directory part, they contain no filtered
    character and they are short, and joining `..` to files_dir writes to its *parent*. They are
    the one pair that has to be named. Android's safeName() applies the same rules to the same
    inputs; the two are meant to produce the same string for any name.
    """
    # By hand, because os.path.basename also drops what looks like a drive, and strip() also takes the
    # spaces of other scripts, neither of which Android does.
    name = name.replace('\\', '/').rpartition('/')[2].strip(_BLANK) or 'clip'
    if name in ('.', '..'):
        name = 'clip'
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', '_', name)
    dot = name.rfind('.')
    ext = name[dot:] if dot > 0 and len(name) - dot <= _MAX_EXT else ''
    stem = name[:len(name) - len(ext)][:_MAX_NAME - len(ext)]
    while _utf8_size(stem + ext) > _MAX_NAME_BYTES:
        stem = stem[:-1]
    return stem + ext


def unique_path(folder: str, name: str, ignore_part: str = None) -> str:
    """A free path for `name` in `folder`, treating one a transfer has reserved as taken.

    `ignore_part` is the transfer's *own* part file. Without it finalize() would ask whether
    the partial file of `clip.png` exists, find the very file it is about to rename, decide the name is taken and
    save as `clip (1).png`, for every received file.

    A name Windows takes for something else is changed here and not in _safe_name, whose result is the same
    on both platforms. Dots and spaces at the end are dropped by Windows itself, which would leave the file
    under another name than the one the cache knows. `CON` and its like, with any extension, name devices,
    and a file of that name can neither be opened nor deleted in Explorer.
    """
    os.makedirs(folder, exist_ok=True)
    name = name.rstrip('. ') or 'clip'
    if os.path.isreserved(name):
        name = '_' + name
    base, ext = os.path.splitext(name)
    p = os.path.join(folder, name)
    i = 1
    while os.path.exists(p) or (os.path.exists(p + PART_SUFFIX) and p + PART_SUFFIX != ignore_part):
        p = os.path.join(folder, f'{base} ({i}){ext}')
        i += 1
    return p


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b''):
            h.update(chunk)
    return h.hexdigest()


def local_ts(ts: int, ch: LinkConnection) -> int:
    """A version stamped in the clock of the peer at the other end of `ch`, in this node's clock.

    The one conversion for text, files, groups and the version in a HELLO, so that all are compared
    in the same domain. 0 is no time but "no version", in every clock.
    """
    return ts - ch.clock_offset if ts else 0


@dataclasses.dataclass(frozen=True)
class Offer:
    """
    One OFFER: the file, who it comes from, and who already has it.

    `ts` is the file's version and is in this node's clock, converted once, as the frame is read.
    Every later use of it (judging the file against the current clip, forwarding it)
    therefore restamps it for the next hop simply by passing it on.

    `seq` and `author` together with the digest are the seen-set key, so a forwarded copy of a file
    keeps the *originator's* identity rather than acquiring that of the node that passed it on.
    `forwarded` is what caps a file at one hop, exactly as it does for text: a node that receives an
    OFFER already marked forwarded passes it to nobody. Without it a file reaching a node with two
    other peers is re-offered by each of them in turn, and in a triangle it comes back to where it
    started.

    `relayed` marks a relay's answer to the RELAY_ASK of the device it goes to, and is set on nothing
    else. It is not news of a clip, which that device had from the originator, so its version is not
    read: the device takes that from the originator's OFFER, and ignores this one when it is not
    waiting for it.

    A member of a group also says which group, where in it, and the group's total, so the receiver
    can refuse the whole group on its first OFFER rather than part of the way through.
    """
    sha: str
    name: str
    mime: str
    size: int
    seq: int
    ts: int
    author: str
    to: tuple
    forwarded: bool = False
    limit_waived: bool = False
    relayed: bool = False
    bundle: str = ''
    index: int = 0
    count: int = 0
    total: int = 0

    @staticmethod
    def read(msg: dict, origin: LinkConnection) -> 'Offer':
        """The OFFER a peer sent. Raises ValueError when it makes no sense."""
        try:
            name = _safe_name(str(msg['name']))
            offer = Offer(sha=str(msg['sha256']), name=name, mime=str(msg.get('mime') or guess_mime(name)),
                          size=int(msg['size']), seq=int(msg['seq']), ts=local_ts(int(msg['ts']), origin),
                          author=str(msg['from']), to=tuple(str(x) for x in msg['to']),
                          forwarded=bool(msg.get('forwarded')), limit_waived=bool(msg.get('limit_waived')),
                          relayed=bool(msg.get('relayed')))
            if msg.get('bundle'):
                offer = dataclasses.replace(offer, bundle=str(msg['bundle']), index=int(msg['index']),
                                            count=int(msg['count']), total=int(msg['total']))
        except (KeyError, TypeError, ValueError) as e:
            raise ValueError(f'malformed offer ({type(e).__name__}: {e})') from None
        # A digest names files and entries on the receiving side, so nothing else passes for one.
        if not _DIGEST.fullmatch(offer.sha) or offer.size < 0:
            raise ValueError('malformed offer (digest or size missing or invalid)')
        # The limits are checked on a group's total, which therefore has to cover each of its files.
        if offer.bundle and (not _DIGEST.fullmatch(offer.bundle) or offer.size > offer.total
                             or not 0 <= offer.index < offer.count):
            raise ValueError('malformed group offer')
        return offer

    @property
    def amount(self) -> Amount:
        """What the limits are checked against: the whole group for one of its files, which goes whole or
        not at all."""
        return Amount(self.total, self.count) if self.bundle else Amount(self.size, 1)

    @property
    def version(self) -> tuple:
        """The version of the clip it offers, in this node's clock. See Clip."""
        return self.ts, self.author

    def older_than(self, other: 'Offer') -> bool:
        """Is this an older clip than the one `other` offers?"""
        return self.version < other.version

    def at(self, other: 'Offer') -> 'Offer':
        """This offer at the version of another one of the same file, and in its place in a group."""
        return dataclasses.replace(self, seq=other.seq, ts=other.ts, author=other.author, bundle=other.bundle,
                                   index=other.index, count=other.count, total=other.total)

    def frame(self) -> dict:
        msg = {'seq': self.seq, 'ts': self.ts, 'name': self.name, 'mime': self.mime,
               'size': self.size, 'sha256': self.sha, 'forwarded': self.forwarded, 'from': self.author,
               'to': list(self.to)}
        if self.bundle:
            msg.update({'bundle': self.bundle, 'index': self.index, 'count': self.count, 'total': self.total})
        if self.limit_waived:
            msg['limit_waived'] = True
        if self.relayed:
            msg['relayed'] = True
        return msg
