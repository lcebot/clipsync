"""
ClipSync - a clip: its content, and the version that says which of two is newer.
"""
import dataclasses
import hashlib
import os

from clipsync.config.checks import Amount
from clipsync.files.offer import guess_mime, sha256_file


def _group_id(shas) -> str:
    """
    The identity of a group of files: SHA-256 over the members' own SHA-256 hex digests, in order,
    joined by newlines. Content only, never names, because a receiver may save a member under a
    different name (`photo (1).jpg`) and must still recognise the group as the one it received when
    it reads its own clipboard back. Android's FileGroup.idOf computes exactly the same.
    """
    return hashlib.sha256('\n'.join(shas).encode('ascii')).hexdigest()


def whole_characters(text: str) -> str:
    """`text` with half a surrogate pair replaced. A program that cuts by UTF-16 unit leaves one behind, a
    file name may hold one as well, and UTF-8 has no bytes for it, so nothing around it could travel."""
    return text.encode('utf-16-le', 'surrogatepass').decode('utf-16-le', 'replace')


class Item:
    """
    One clipboard content.  kind 'text': text.  kind 'file': name, mime, size, sha256, path;
    files always live on disk (a screenshot is written to files_dir first), never in memory.
    kind 'files': a group of two or more files copied together, in `members` (each a 'file'),
    with `size` their total and `name` the first one's, for the log.

    `limit_waived` is the originator lifting the limits for this one clip, which Android's
    share sheet can ask for. It travels with the clip, so a device that connects later, or one a
    clip is forwarded to, is treated the same way.

    `sensitive` is a text whose source marked it as something not to show or keep, and travels likewise.
    """

    def __init__(self, kind, text=None, name=None, mime=None, path=None, size=0, sha256=None,
                 members=None, limit_waived=False, sensitive=False, stamp=None):
        self.kind, self.text, self.name, self.mime, self.path, self.size = kind, text, name, mime, path, size
        self.members = members or []
        self.limit_waived = limit_waived
        self.sensitive = sensitive
        self.stamp = stamp           # (size, mtime_ns) of a file as it was found, see FileCache.put
        self._sha = sha256

    @property
    def sha256(self) -> str:
        if self._sha is None:
            if self.kind == 'text':
                self._sha = hashlib.sha256(self.text.replace('\r\n', '\n').encode('utf-8')).hexdigest()
            elif self.kind == 'files':
                self._sha = _group_id([m.sha256 for m in self.members])
            else:
                self._sha = sha256_file(self.path)
        return self._sha

    @staticmethod
    def group(members: list, limit_waived=False):
        return Item('files', name=members[0].name, mime=members[0].mime,
                    size=sum(m.size for m in members), members=list(members), limit_waived=limit_waived)

    def files(self) -> list:
        """The files this clip consists of: the members of a group, or the file itself."""
        return self.members if self.kind == 'files' else [self] if self.kind == 'file' else []

    @property
    def amount(self) -> Amount:
        """What the limits are checked against."""
        return Amount(self.size, len(self.files()))

    @staticmethod
    def from_path(path: str, mime=None, sha=None, digest_of=None):
        """The file at `path`. Its digest is `sha`, or what `digest_of(path, stamp)` knows, or is computed when
        it is first asked for."""
        st = os.stat(path)
        stamp = st.st_size, st.st_mtime_ns
        if sha is None and digest_of is not None:
            sha = digest_of(path, stamp)
        return Item('file', name=whole_characters(os.path.basename(path)), mime=mime or guess_mime(path), path=path,
                    size=st.st_size, sha256=sha, stamp=stamp)

    def __str__(self):
        # What the log shows, and so never a word of a text: it may be a password, marked or not.
        if self.kind == 'text':
            return f'text {len(self.text)} chars'
        if self.kind == 'files':
            return f'{len(self.members)} files, {self.name} first, {self.size} bytes'
        return f'{self.mime} {self.name} {self.size} bytes'


@dataclasses.dataclass(frozen=True)
class Clip:
    """
    A clip: its content, and the version that says which of two is newer.

    The version is `(wall-clock ms, device it was copied on)`, compared
    lexicographically, last writer wins. There is no hub and no monotonic sequence number, so this is
    the only answer to "which clip is newer", and it has to be one every node computes the same way.
    `ts` is in this node's clock: an incoming version is normalised by the link's clock offset before
    it is compared or kept.

    Immutable, and content and version together, so that no path can send one with the other's.
    """
    content: Item
    ts: int
    author: str

    @property
    def sha(self) -> str:
        return self.content.sha256

    @property
    def version(self) -> tuple:
        return self.ts, self.author
