"""
ClipSync - how the bytes of a file move, in both directions.

One object stands for each transfer. A `Fetch` is one file on its way in, from the WANT that asks for
it until the file is here or is not coming; a `Push` is one file on its way out to one peer. `Transfers`
holds both tables and drives them: it opens the data connections when this end of a link does so,
answers the ones a peer opens, asks again for what went missing, and puts a finished file in the
cache. `Offer` is the OFFER frame, read and written, and `Partial` is the file on disk while it is
incomplete.

What a file is *for* is decided elsewhere. Which peer to fetch from, what goes onto the clipboard and
who a finished file is passed on to are SyncState's business (clipsync.py), which `Transfers` knows
as its host and calls for five things: `is_live(link)`, `relaying(sha)`,
`early_offer_to_waiters(sha, fetch)`, `fetch_ended(sha, how, source)` and `file_arrived(fetch, path)`.

The states of a Fetch:

    live        `over` is None. Bytes come over data connections the peer opens (`streams`), or over
                ones this end opens, under the thread of a pull (`pulls`). With neither, the fetch
                waits, for the peer to start or for the re-ask timer. When the last one leaves with
                every chunk here, the file is verified (`finishing`); when it leaves with chunks
                missing, the re-ask asks for them, or the pull, which has asked again itself, gives up.
    over        `over` says how, and is set once. The relay waiters have been told and the connections
                hung up, but the fetch stays in the table until the last of them has let go, because
                each may still hold the Partial open. A WANT in that time makes a new Fetch around
                the same Partial, so there are never two for one file.
    gone        Out of the table, with whatever arrived parked in the cache for the next WANT.

A Push is live until it has sent everything, or is `stopped`: by the peer's ABORT, by a newer clip
here, or by the peer's link closing. One that a peer pulls from stays in the table while it is
stopped, so that the peer's other data connections are refused too, until its next WANT.

Free of side effects on import, like clipsync_proto.
"""
import dataclasses
import hashlib
import json
import logging
import mimetypes
import os
import re
import socket
import struct
import threading
import time

from clipsync_config import CHUNK
from clipsync_node import device, identity, node_name, session_id
from clipsync_proto import (HANDSHAKE_READ_TIMEOUT, PROTOCOL_VERSION, READ_TIMEOUT, T_ABORT, T_CHUNK, T_END,
                            T_HAVE, T_HELLO, T_PING, T_PONG, T_PULL, T_SKIP, T_WANT, SecureChannel)

log = logging.getLogger("clipsync")

MAP_SAVE_EVERY = 8         # persist the received-chunk bitmap every N chunks
WANT_RETRIES = 3           # how often the receiver re-asks for missing chunks in one session
REASK_DEBOUNCE_S = 2.0     # see Transfers._schedule_reask
RELAY_CHUNK_TIMEOUT_S = 60  # how long a waiter's pull waits for one chunk that is still on its way here
# Parallel data connections this end opens for one file, matching Android's `threads` default. Not
# a configuration key here on purpose: there is no settings window field for it and the number that
# matters is the one the *opener* picks, which on a link between a PC and a phone is usually the phone.
DATA_STREAMS = 8

# How a fetch ends. The first two are also what a relay waiter is told in RELAY_NO, and it acts on
# them. "aborted" means the source the file was fetched from called it off, which ends the waiter's
# wait as well, since its origin would only serve a file that has been superseded. "failed" is every
# other ending (the transport, the hash, this device superseding the file, the re-ask giving up),
# after which the waiter walks on and in the end fetches from the origin itself.
FAILED = "failed"
ABORTED = "aborted"
DONE = "done"
REPLACED = "replaced"      # another source takes over, and the waiters go on waiting


# ----------------------------------------------------------------------------- names and digests
_MIME = {".png": "image/png", ".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".gif": "image/gif", ".webp": "image/webp",
         ".bmp": "image/bmp", ".pdf": "application/pdf", ".txt": "text/plain", ".zip": "application/zip",
         ".mp4": "video/mp4", ".mp3": "audio/mpeg", ".apk": "application/vnd.android.package-archive"}


def guess_mime(name: str) -> str:
    ext = os.path.splitext(name)[1].lower()
    return _MIME.get(ext) or mimetypes.guess_type(name)[0] or "application/octet-stream"


def safe_name(name: str) -> str:
    """A peer's file name reduced to something that can only land inside files_dir.

    `\\` is folded to `/` first because the name came from another platform, where it may not be a
    separator at all; basename then drops every directory part. The character filter is the set
    Windows refuses, and the length cap is well under MAX_PATH's share for a name.

    `.` and `..` survive all of that: basename returns them unchanged, they contain no filtered
    character and they are short, and joining `..` to files_dir writes to its *parent*. They are
    the one pair that has to be named. Android's safeName() applies the same rules to the same
    inputs; the two are meant to produce the same string for any name.
    """
    name = os.path.basename(name.replace("\\", "/")).strip() or "clip"
    if name in (".", ".."):
        name = "clip"
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", name)
    return name[:150]


def unique_path(folder: str, name: str, ignore_part: str = None) -> str:
    """A free path for `name` in `folder`, treating a reserved `.part` as taken.

    `ignore_part` is the transfer's *own* part file. Without it finalize() would ask whether
    `clip.png.part` exists, find the very file it is about to rename, decide the name is taken and
    save as `clip (1).png`, for every received file.
    """
    os.makedirs(folder, exist_ok=True)
    base, ext = os.path.splitext(name)
    p = os.path.join(folder, name)
    i = 1
    while os.path.exists(p) or (os.path.exists(p + ".part") and p + ".part" != ignore_part):
        p = os.path.join(folder, f"{base} ({i}){ext}")
        i += 1
    return p


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


# ----------------------------------------------------------------------------- chunks
def nchunks(size: int) -> int:
    return max(1, (size + CHUNK - 1) // CHUNK)


def ranges_of(indexes) -> list:
    """Compress a sorted iterable of chunk indexes into [[from, to), ...]."""
    out = []
    for i in sorted(indexes):
        if out and out[-1][1] == i:
            out[-1][1] = i + 1
        else:
            out.append([i, i + 1])
    return out


def expand(ranges, count: int) -> list:
    """The chunk indexes a peer's ranges name in a file of `count` chunks, or every one when it names
    none. Clamped before anything is built, because the bounds are the peer's and a list of their
    size need not fit in memory."""
    return [i for a, b in (ranges or [[0, count]]) for i in range(max(0, int(a)), min(count, int(b)))]


def stripes(idxs: list) -> list:
    """Deal chunk indexes round-robin into at most DATA_STREAMS stripes, as Android's Transfer does."""
    n = max(1, min(DATA_STREAMS, len(idxs)))
    return [idxs[k::n] for k in range(n)]


# ----------------------------------------------------------------------------- the OFFER frame
def local_ts(ts: int, ch: SecureChannel) -> int:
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
    Every later use of it (judging the file against the current clip, forwarding it, relaying it)
    therefore restamps it for the next hop simply by passing it on.

    It is 0 in the OFFER of a relay that has the file and does not know which clip it was, which makes
    it older than anything the receiver holds.

    `seq` and `author` together with the digest are the seen-set key, so a forwarded copy of a file
    keeps the *originator's* identity rather than acquiring that of the node that passed it on.
    `forwarded` is what caps a file at one hop, exactly as it does for text: a node that receives an
    OFFER already marked forwarded passes it to nobody. Without it a file reaching a node with two
    other peers is re-offered by each of them in turn, and in a triangle it comes back to where it
    started.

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
    bundle: str = ""
    index: int = 0
    count: int = 0
    total: int = 0

    @staticmethod
    def read(msg: dict, origin: SecureChannel) -> "Offer":
        """The OFFER a peer sent. Raises ValueError when it makes no sense."""
        try:
            name = safe_name(str(msg["name"]))
            offer = Offer(sha=str(msg["sha256"]), name=name, mime=str(msg.get("mime") or guess_mime(name)),
                          size=int(msg["size"]), seq=int(msg["seq"]), ts=local_ts(int(msg["ts"]), origin),
                          author=str(msg["from"]), to=tuple(str(x) for x in msg["to"]),
                          forwarded=bool(msg.get("forwarded")), limit_waived=bool(msg.get("limit_waived")))
            if msg.get("bundle"):
                offer = dataclasses.replace(offer, bundle=str(msg["bundle"]), index=int(msg["index"]),
                                            count=int(msg["count"]), total=int(msg["total"]))
        except (KeyError, TypeError, ValueError) as e:
            raise ValueError(f"malformed offer ({type(e).__name__}: {e})") from None
        if not offer.sha or offer.size < 0:
            raise ValueError("malformed offer (no digest or no size)")
        if offer.bundle and (not 0 <= offer.index < offer.count or offer.total < 0):
            raise ValueError("malformed group offer")
        return offer

    def at(self, other: "Offer") -> "Offer":
        """This offer at the version of another one of the same file, and in its place in a group."""
        return dataclasses.replace(self, seq=other.seq, ts=other.ts, author=other.author, bundle=other.bundle,
                                   index=other.index, count=other.count, total=other.total)

    def frame(self) -> dict:
        msg = {"seq": self.seq, "ts": self.ts, "name": self.name, "mime": self.mime,
               "size": self.size, "sha256": self.sha, "forwarded": self.forwarded, "from": self.author,
               "to": list(self.to)}
        if self.bundle:
            msg.update({"bundle": self.bundle, "index": self.index, "count": self.count, "total": self.total})
        if self.limit_waived:
            msg["limit_waived"] = True
        return msg


# ----------------------------------------------------------------------------- the incomplete file
class Partial:
    """
    An inbound file being assembled from CHUNK frames that may arrive on several data
    connections, in any order.  Backed by <final>.part (pre-sized, positional writes) plus
    <final>.part.json (header + received-chunk list), so an interrupted transfer, whether from a
    lost connection, a PC restart, or a sender abort, resumes with only the missing chunks.

    Only the file is kept here and on disk. Who sent it and what is to become of it belong to the
    Fetch, whose OFFER may be another one by the time the file resumes.
    """

    @staticmethod
    def map_path(part: str) -> str:
        return part + ".json"

    def __init__(self, part: str, name: str, size: int, sha: str, have=()):
        self.part, self.name, self.size, self.sha = part, name, size, sha
        self.lock = threading.Lock()
        # Relay serve threads wait on this for a chunk that has not landed yet. A relay streams
        # rather than storing and forwarding, because waiting for a 500 MB file to arrive before
        # offering it doubles the end-to-end time and demands 500 MB of scratch space on whatever
        # device was elected, so a waiter's pull can legitimately run ahead of our own download.
        self.cond = threading.Condition(self.lock)
        self.n = nchunks(size)
        self.have = set(have)
        self.finalized = False
        self.discarded = False
        self.first_chunk_claimed = False      # see claim_first_chunk()
        self.unsaved = 0

    @staticmethod
    def create(folder: str, offer: Offer) -> "Partial":
        pt = Partial(unique_path(folder, offer.name) + ".part", offer.name, offer.size, offer.sha)
        with open(pt.part, "wb") as f:
            f.truncate(pt.size)
        pt.save_map()
        return pt

    @staticmethod
    def load(part: str) -> "Partial":
        """An interrupted transfer from disk. Raises OSError, ValueError, KeyError or TypeError when
        there is nothing usable there."""
        with open(Partial.map_path(part), encoding="utf-8") as f:
            m = json.load(f)
        hdr = m["hdr"]
        pt = Partial(part, str(hdr["name"]), int(hdr["size"]), str(hdr["sha256"]), m["have"])
        if os.path.getsize(part) != pt.size:
            raise ValueError("partial file size changed")
        return pt

    @property
    def final(self) -> str:
        return self.part[:-5]

    @property
    def resumable(self) -> bool:
        return not (self.finalized or self.discarded)

    def missing(self) -> list:
        with self.lock:
            return ranges_of(i for i in range(self.n) if i not in self.have)

    def complete(self) -> bool:
        with self.lock:
            return len(self.have) == self.n

    def claim_first_chunk(self) -> bool:
        """"Nothing had landed yet, and I am the one who gets to say so": true for one caller only.

        `len(pt.have) == 0` read here and `pt.write` called there are two operations, and eight
        data connections reach their first write together: every one of them can see an empty set
        before any of them has filled it, and every one of them then sends the relay's early OFFER
        to the same waiter.  Testing and setting under one acquisition of the lock `write` uses
        makes that unrepresentable.

        Matches `Files.Partial.claimFirstChunk` on the Android side.  Cleared by `keep()`, so a
        transfer that stopped before a single chunk landed can still announce its first one when it
        resumes (and only then: a non-empty `have` fails the claim regardless of the flag).
        """
        with self.lock:
            if self.first_chunk_claimed or self.have:
                return False
            self.first_chunk_claimed = True
            return True

    def save_map(self):
        tmp = self.map_path(self.part) + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump({"hdr": {"name": self.name, "size": self.size, "sha256": self.sha},
                       "have": sorted(self.have)}, f)
        os.replace(tmp, self.map_path(self.part))
        self.unsaved = 0

    def open_writer(self):
        """
        A file handle for one data connection to keep for its lifetime.

        Two reasons not to open the file per chunk. It is a syscall and a handle allocation for
        every 512 KiB, 200 of them for a 100 MB file, and, worse, doing it inside the lock would make
        the eight parallel streams take turns at the disk, which is the opposite of what opening
        eight of them is for. Chunks occupy disjoint ranges, so a handle each is safe.

        Unbuffered, because a chunk is marked present the moment write() returns, and from then on
        a relay serve thread reads it through its own handle and the last stream to end may hash
        the whole file. A buffered handle would keep a final chunk smaller than its buffer in
        memory until it was closed, so either reader would see zeros where that chunk belongs.
        """
        return open(self.part, "r+b", buffering=0)

    def write(self, f, idx: int, data: bytes):
        if idx < 0 or idx >= self.n:
            raise ValueError(f"chunk {idx} out of range")
        expect = CHUNK if idx < self.n - 1 else self.size - idx * CHUNK
        if len(data) != expect:
            raise ValueError(f"chunk {idx}: {len(data)} bytes, expected {expect}")
        with self.lock:
            if idx in self.have:
                return
        # outside the lock: this is the only slow part, and no two chunks share a byte. Two streams
        # racing on the same index would write identical bytes, which costs a little work and
        # nothing else.
        f.seek(idx * CHUNK)
        # A raw handle may in principle take fewer bytes than offered, and a chunk only partly on
        # disk must not be marked present.
        if f.write(data) != len(data):
            raise OSError(f"chunk {idx}: short write")
        with self.lock:
            if idx in self.have:
                return
            self.have.add(idx)
            self.cond.notify_all()     # wake any relay serve thread waiting for this chunk
            self.unsaved += 1
            if self.unsaved >= MAP_SAVE_EVERY:
                self.save_map()

    def finalize(self) -> str:
        """Verify the whole file, drop the .part suffix.  Raises ValueError on a hash mismatch, with
        the file discarded, and OSError when it cannot be read or renamed."""
        with self.lock:
            self.save_map()
            if sha256_file(self.part) != self.sha:
                self.discarded = True
                Partial.remove(self.part)
                raise ValueError("hash mismatch after reassembly")
            final = unique_path(os.path.dirname(self.part), os.path.basename(self.final),
                                ignore_part=self.part)
            # Windows does not rename a file somebody has open, and a relay waiter reading a chunk
            # or a virus scanner looking at the new file has it open for a moment.
            deadline = time.monotonic() + 1.0
            while True:
                try:
                    os.replace(self.part, final)
                    break
                except PermissionError:
                    if time.monotonic() >= deadline:
                        raise
                    time.sleep(0.02)
            Partial.remove(self.part)             # what is left of it, which is the map
            self.finalized = True
            self.part = final + ".part"
            return final

    def keep(self):
        """Stop for now but leave .part + map on disk so the transfer can resume later."""
        with self.lock:
            if self.resumable:
                self.save_map()
            # a resumed transfer may announce its first chunk again (see claim_first_chunk)
            self.first_chunk_claimed = False

    @staticmethod
    def remove(part: str):
        for p in (part, Partial.map_path(part)):
            try:
                os.remove(p)
            except OSError:
                pass

    def read_chunk(self, idx: int) -> bytes:
        """Read chunk `idx` from the .part file, for forwarding it on while we are still receiving.

        A chunk in `self.have` has been fully written; chunks occupy disjoint ranges, so reading
        from a separate file handle while another connection is writing a *different* chunk is safe.
        After finalize() the file has been renamed; use `self.final` in that case.
        """
        with self.lock:
            if idx not in self.have:
                raise ValueError(f"chunk {idx} not received yet")
            path = self.final if self.finalized else self.part
        pos = idx * CHUNK
        want = min(CHUNK, self.size - pos)
        with open(path, "rb") as f:
            f.seek(pos)
            data = f.read(want)
        if len(data) != want:
            raise ValueError(f"short read at chunk {idx}")
        return data

    def __str__(self):
        with self.lock:
            return f"{self.name} {len(self.have)}/{self.n} chunks"


# ----------------------------------------------------------------------------- one object per transfer
class Fetch:
    """One file on its way in. The module notes give its states; Transfers.lock guards the fields."""

    __slots__ = ("sha", "partial", "offer", "origin", "streams", "pulls", "tries", "reask_armed", "finishing",
                 "over")

    def __init__(self, partial: Partial, offer: Offer, origin: SecureChannel):
        self.sha = offer.sha
        self.partial = partial
        self.offer = offer                    # what the file is, and where it goes once it is here
        self.origin = origin                  # the control link it was WANTed over
        self.streams = set()                  # data connections feeding it
        self.pulls = 0                        # threads opening such connections from this end
        self.tries = 0                        # rounds pulled, or re-asks sent, since the last WANT
        self.reask_armed = False
        self.finishing = False
        self.over = None

    @property
    def running(self) -> bool:
        """Is something still holding the Partial, or about to open it?"""
        return bool(self.streams) or self.pulls > 0

    def take_offer(self, offer: Offer):
        """The same file offered again. The newer version is the one that counts once the file is
        here: the user may have copied something else in between, and then this file again."""
        if offer.ts >= self.offer.ts:
            self.offer = offer


class Push:
    """One file on its way out to one peer session. Transfers.lock guards the fields."""

    __slots__ = ("streams", "stopped")

    def __init__(self, streams: int = 0):
        self.streams = streams                # what is sending: one push thread, or each pull it answers
        self.stopped = False


class GroupFetch:
    """A group of files being received: what its OFFERs said, and which members are here."""

    def __init__(self, offer: Offer, origin: SecureChannel):
        self.id, self.count, self.total = offer.bundle, offer.count, offer.total
        self.origin = origin
        self.offer = offer     # the newest version it was offered at
        self.members = {}      # index: the member's Offer
        self.paths = {}        # index: where the member is on disk, once it is
        self.active = None     # the digest of the member being fetched


def same_peer(a, b) -> bool:
    """Whether two links reach one device. By session as well as by object, because a link
    displaced by a newer one to the same peer still names the transfers it started."""
    return a is b or (a is not None and b is not None and bool(a.session) and a.session == b.session)


def _hang_up(streams: list):
    """End data connections from outside the threads that own them, which see the peer closing and
    clean up after themselves."""
    for ch in streams:
        try:
            ch.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass


def _close(what):
    """Close a file or a socket that may not have been opened, and may be closed already."""
    if what is not None:
        try:
            what.close()
        except OSError:
            pass


class Transfers:
    """
    Every file moving between this device and its peers.

    The bytes move over data connections (HELLO role=data) opened by whichever end
    SecureChannel.drives_transfer() names; both ends can open them, so it is the dialler unless the
    other end says it cannot.  The end that opens them pushes CHUNK frames when it holds the file and
    sends PULL {ranges} when it wants them; the accepting end answers in `serve_data`.

    `lock` guards the two tables and the fields of what is in them. It is never held across a socket
    write or a call into the host. The locks taken inside it are the cache's and a Partial's, and
    neither of those is ever held while taking this one.
    """

    def __init__(self, cfg, cache, host):
        self.cfg, self.cache, self.host = cfg, cache, host
        self.lock = threading.Lock()
        self.fetches: dict[str, Fetch] = {}
        self.pushes: dict[tuple, Push] = {}          # by (sha, peer session)
        # Held while a fetch is looked up and, when there is none, its Partial opened: two links that
        # offer the same file at once must not each open one.
        self.opening = threading.Lock()

    def fetching(self, sha: str):
        """The live fetch of this file, or None."""
        with self.lock:
            f = self.fetches.get(sha)
            return f if f is not None and f.over is None else None

    def live(self) -> list:
        """Every live fetch, including one that has been asked for and has not started."""
        with self.lock:
            return [f for f in self.fetches.values() if f.over is None]

    def renew(self, offer: Offer):
        """The file of a live fetch was offered again by its originator while a relay passes it on.
        Only the version and the place in a group change, because the rest describes the relay's leg."""
        with self.lock:
            f = self.fetches.get(offer.sha)
            if f is not None and f.over is None and offer.ts > f.offer.ts:
                f.offer = f.offer.at(offer)

    # -- the life of a fetch --
    def want(self, offer: Offer, origin: SecureChannel):
        """Fetch one file from `origin`: ask it for whatever is not here yet."""
        try:
            f = self._open(offer, origin)
        except OSError as e:
            # A read-only files_dir, a full disk, a name the filesystem will not take. Letting
            # this propagate would close the *control* connection, so the peer would see a link
            # failure and reconnect into the same wall, with nothing anywhere saying why. SKIP is
            # the frame that means "not this file", and it leaves the link up.
            log.warning("cannot open a file for %s: %s", offer.name, e)
            origin.send_json(T_SKIP, {"sha256": offer.sha, "reason": "cannot open a file for it"})
            self.host.fetch_ended(offer.sha, FAILED, origin)
            return
        pt = f.partial
        missing = pt.missing()
        if not missing:
            log.info("offer from %s: %s is already complete on disk", origin.name, offer.name)
            with self.lock:
                idle = not f.running               # or else its last connection finishes it
            if idle and self._finish(f):
                origin.send_json(T_HAVE, {"sha256": f.sha})
            return
        try:
            origin.send_json(T_WANT, {"sha256": f.sha, "ranges": missing})
        except Exception:
            self.end(f, FAILED)
            raise
        log.info("offer from %s: %s (%d bytes), want %s", origin.name, offer.name, offer.size,
                 "all" if len(pt.have) == 0 else f"{sum(b - a for a, b in missing)}/{pt.n} chunks (resume)")
        # Only one end opens the data connections. When it is this one, the WANT above is not the
        # whole of our part: nothing else will happen until we go and pull the bytes.
        if origin.drives_transfer():
            with self.lock:
                if f.over is not None or f.pulls:
                    return
                f.pulls += 1
            self._start_pull(f)

    def _open(self, offer: Offer, origin: SecureChannel) -> Fetch:
        """The fetch for this WANT, in the table: the one in place when it can go on, or a new one."""
        with self.opening:
            f, dropped = None, []
            with self.lock:
                old = self.fetches.get(offer.sha)
                live = old is not None and old.over is None
                # The same peer again: over the same link, or over a new one while the peer itself
                # opens the data connections, which do not depend on the link. Connections this end
                # opened belong to the old link's address, which may be gone, so they are replaced.
                if live and (origin is old.origin or old.finishing
                             or (same_peer(origin, old.origin) and not old.pulls)):
                    old.take_offer(offer)
                    old.origin = origin
                    old.tries = 0
                    return old
                if old is not None and old.partial.resumable:
                    f = Fetch(old.partial, offer, origin)
                    if live:
                        f.take_offer(old.offer)
                        old.over = REPLACED
                        dropped = list(old.streams)
                    self.fetches[offer.sha] = f
            if f is not None:
                _hang_up(dropped)
                self._keep(f.partial)
                return f
            f = Fetch(self.cache.open_partial(offer), offer, origin)
            with self.lock:
                self.fetches[offer.sha] = f
            return f

    def end(self, f: Fetch, how: str) -> bool:
        """End a fetch, once: the first caller decides how, and the relay waiters hear it from here.
        A file whose every byte is here and being verified is past ending."""
        with self.lock:
            if f.over is not None or f.finishing:
                return False
            f.over = how
        self._wind_down(f)
        return True

    def _wind_down(self, f: Fetch):
        """What follows from `over` being set, whoever set it: everything the fetch holds is let go."""
        with self.lock:
            streams = list(f.streams)
        _hang_up(streams)
        self._release(f)
        if f.over != DONE:
            self.host.fetch_ended(f.sha, f.over, f.origin)

    def _give_up(self, f: Fetch):
        log.info("%s incomplete (%s); kept for resume", f.partial.name, f.partial)
        self._wind_down(f)

    def _release(self, f: Fetch):
        """Drop an ended fetch from the table once nothing holds its Partial. Called as it ends and
        as each connection leaves, and the last of those does it. What arrived stays on disk."""
        with self.lock:
            if f.running or self.fetches.get(f.sha) is not f:
                return
        self._keep(f.partial)
        with self.lock:
            if self.fetches.get(f.sha) is f:
                # In one step with leaving the table, or a WANT in between would find neither.
                self.cache.park(f.partial)
                del self.fetches[f.sha]

    @staticmethod
    def _keep(pt: Partial):
        """Save which chunks are here. On a full disk that fails, which costs a later start the chunks
        since the last save and must not take the transfer's next step with it."""
        try:
            pt.keep()
        except OSError as e:
            log.info("cannot save the state of %s: %s", pt.name, e)

    def _left(self, f: Fetch, ch: SecureChannel = None):
        """A data connection that fed `f`, or the pull that opened several (`ch` None), is done.
        The last one out finishes the file, or sees to the rest of it."""
        finish = give_up = reask = pull = False
        with self.lock:
            if ch is None:
                f.pulls -= 1
            else:
                f.streams.discard(ch)
            ended = f.over is not None
            if not ended and f.partial.complete():
                # Every connection has to let go of the file before it can be renamed. One that
                # lingers is hung up by the timer.
                finish, reask = not f.running, f.running
            elif not ended and not f.running:
                if ch is not None:
                    reask = True
                elif f.tries > WANT_RETRIES:
                    # It has asked again itself, as often as it may. Decided in the step that counted
                    # it out, so a WANT arriving here finds either a pull or an ended fetch.
                    f.over = FAILED
                    give_up = True
                else:
                    # A WANT found this pull still counted after its last round, and left the file to
                    # it with a fresh number of tries.
                    f.pulls += 1
                    pull = True
        if ended:
            self._release(f)
        elif finish:
            self._finish(f)
        elif give_up:
            self._give_up(f)
        elif pull:
            self._start_pull(f)
        elif reask:
            self._schedule_reask(f)
            self._keep(f.partial)

    def _finish(self, f: Fetch) -> bool:
        """Verify a complete file and hand it over. True when it is here."""
        with self.lock:
            if f.over is not None or f.finishing:
                return False
            f.finishing = True
        try:
            path = f.partial.finalize()
        except (OSError, ValueError) as e:
            log.warning("transfer from %s rejected: %s", f.origin.name, e)
            path = None
        if path is not None:
            # Before the fetch leaves the table, so that a peer asking for the file finds it in one
            # place or the other.
            self.cache.put(f.sha, path, origin="remote")
            self.cache.names[f.sha] = f.offer.name
            log.info("saved %s", path)
        with self.lock:
            f.over = FAILED if path is None else DONE
        self._wind_down(f)
        if path is not None:
            self.host.file_arrived(f, path)
        return path is not None

    def _schedule_reask(self, f: Fetch):
        """Arm the debounced re-ask for `f`, at most one timer per file.

        The debounce gives the peer a moment to open its remaining streams before we re-ask, so the
        ordinary "one stripe finished early" case never produces a WANT at all. The one-timer rule
        is what keeps eight streams ending together, or failing together before their first byte,
        from turning into eight WANTs, which would also burn the WANT_RETRIES budget in a single
        breath.

        daemon: a two-second debounce must not be a reason the process refuses to exit.
        """
        with self.lock:
            if f.reask_armed or f.over is not None:
                return
            f.reask_armed = True
        t = threading.Timer(REASK_DEBOUNCE_S, self._reask, args=(f,))
        t.daemon = True
        t.start()

    def _reask(self, f: Fetch):
        """The debounce has elapsed: ask the peer for what is still missing, if it is still worth
        asking. Everything is read again here, because two seconds is long enough for the transfer to
        have finished, ended, or simply resumed on streams the peer opened in the meantime."""
        origin = f.origin
        alive = self.host.is_live(origin)
        with self.lock:
            # Released first thing, so a stream that ends while this one is deciding can arm the next
            # timer rather than being swallowed by a flag that outlives its timer.
            f.reask_armed = False
            if f.over is not None or f.finishing:
                return
            complete, lingering, idle = f.partial.complete(), list(f.streams), not f.running
            if not complete:
                if not idle:
                    return
                give_up = not alive or f.tries >= WANT_RETRIES
                if give_up:
                    f.over = FAILED
                else:
                    f.tries += 1
        if complete:
            _hang_up(lingering)
            if idle:
                self._finish(f)
            return
        if give_up:
            self._give_up(f)
            return
        missing = f.partial.missing()
        log.info("%s incomplete (%s), asking %s again for %d chunk(s)", f.partial.name, f.partial, origin.name,
                 sum(b - a for a, b in missing))
        try:
            origin.send_json(T_WANT, {"sha256": f.sha, "ranges": missing})
        except Exception:
            pass                       # the link is going, and link_gone sees to the rest

    def link_gone(self, ch: SecureChannel, held: bool, waiting):
        """
        A control link ended. `held` says that the peer went with it, rather than being on a newer
        link; `waiting` holds the files a relay is being asked for.

        What this device was sending the peer stops: the peer keeps what it has and asks for the
        rest when it is back. A fetch from it with nothing running has nothing left to end it, so
        the re-ask does, which finds the origin gone and gives up. The one exception is a file from
        a relay that is on a newer link: the relay is asked for it again over that one.
        """
        with self.lock:
            if held:
                for key in [k for k in self.pushes if k[1] == ch.session]:
                    self.pushes.pop(key).stopped = True
            stranded = [f for f in self.fetches.values() if f.over is None and f.origin is ch and not f.running
                        and (held or f.sha not in waiting)]
        for f in stranded:
            self._schedule_reask(f)

    def stop(self, sha: str, how: str):
        """Stop every transfer of `sha`, in and out."""
        with self.lock:
            for (moving, _), p in self.pushes.items():
                if moving == sha:
                    p.stopped = True
            f = self.fetches.get(sha)
        if f is not None:
            self.end(f, how)

    def stop_push(self, sha: str, session: str):
        """A peer called off what this device sends it."""
        with self.lock:
            p = self.pushes.get((sha, session))
            if p is not None:
                p.stopped = True

    # -- data connections: the parts both ends share --
    def _take_chunk(self, f: Fetch, fh, payload: bytes):
        """
        Write one chunk. On the first one of a file others wait for here, offer it to them, so they
        can start pulling while we are still receiving: the whole difference between relaying and
        storing and forwarding is that this does not wait for the last chunk.

        One place for both ways a chunk comes in, pushed at us or pulled by us, because a path that
        forgot the offer would silently degrade to store-and-forward and double the end-to-end time
        for every file crossing it. The claim is asked *before* the write, of the state the write is
        about to change: eight streams reach their first write together, and the test-and-set under
        the Partial's own lock is what makes one of them win.
        """
        (idx,) = struct.unpack(">I", payload[:4])
        was_first = f.partial.claim_first_chunk()
        f.partial.write(fh, idx, payload[4:])
        # Only when relaying: an early OFFER means "start pulling from me", and with no waiter there
        # is nobody it could mean it to.
        if was_first and self.host.relaying(f.sha):
            self.host.early_offer_to_waiters(f.sha, f)

    def _connect(self, control: SecureChannel, sha: str) -> SecureChannel:
        """One outbound data connection to the peer behind `control`, already past HELLO.

        Aimed at the peer's **declared listening port**, not at the control socket's remote port:
        on a connection we accepted that is the peer's ephemeral source port and reaches nothing.
        The rest of the address is copied from the control socket verbatim, flow info and scope id
        included, because a link-local IPv6 peer is unreachable without its scope.
        """
        peer = control.sock.getpeername()
        addr = (peer[0], control.peer_port) + tuple(peer[2:])
        sock = socket.socket(control.sock.family, socket.SOCK_STREAM)
        try:
            sock.settimeout(10)
            sock.connect(addr)
            sock.settimeout(HANDSHAKE_READ_TIMEOUT)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            ch = SecureChannel(sock, identity(), self.cfg.max_frame, initiator=True, psk=self.cfg.psk)
            # The handshake is through. The first frame on a data connection waits for the peer to
            # read the file, so the short handshake leash ends here.
            sock.settimeout(READ_TIMEOUT)
            # A data connection's HELLO is deliberately short: it enrols nothing, so it carries only
            # what the accepter needs to route it: who we are, and which file this stream is for. The
            # session names the link it belongs to, which the accepter checks against the identity
            # this handshake proved.
            ch.send_json(T_HELLO, {"v": PROTOCOL_VERSION, "session": session_id(), "device": device(),
                                   "name": node_name(), "role": "data", "sha256": sha})
        except Exception:
            _close(sock)
            raise
        return ch

    # -- data connections this end opens (one half of drives_transfer) --
    def _start_pull(self, f: Fetch):
        """The caller has counted the pull in `f.pulls`, in the step that decided on it."""
        threading.Thread(target=self._pull_transfer, args=(f,), daemon=True, name="clipsync-pull").start()

    def _pull_transfer(self, f: Fetch):
        """Fetch the missing chunks over data connections we open, in as many rounds as it may take.

        Retried from here rather than by re-sending WANT: we are the end that opens the connections,
        so a WANT would ask the peer to do something it is not going to do.
        """
        try:
            while True:
                with self.lock:
                    if f.over is not None or f.tries > WANT_RETRIES:
                        break
                    f.tries += 1
                    again, control = f.tries > 1, f.origin
                if f.partial.complete():
                    break
                if again:
                    log.info("%s incomplete (%s), pulling the rest", f.partial.name, f.partial)
                idxs = expand(f.partial.missing(), f.partial.n)
                dealt = stripes(idxs)
                log.info("pulling %s from %s: %d chunk(s) over %d connection(s)", f.partial.name,
                         control.name, len(idxs), len(dealt))
                threads = [threading.Thread(target=self._pull_worker, args=(f, control, mine),
                                            daemon=True, name="clipsync-pull") for mine in dealt]
                for t in threads:
                    t.start()
                for t in threads:
                    t.join()
        except Exception as e:
            log.warning("pull of %s failed: %s", f.partial.name, e)
        finally:
            self._left(f)

    def _pull_worker(self, f: Fetch, control: SecureChannel, mine: list):
        ch = fh = None
        try:
            ch = self._connect(control, f.sha)
            with self.lock:
                if f.over is not None:
                    return
                # Counted from the moment it opens, unlike the connections *they* open (serve_data
                # waits for a CHUNK, because there a pusher and a relay waiter's puller look alike
                # until the first frame). There is no ambiguity here: we opened this one, to pull
                # this file, so it feeds this fetch or it fails.
                f.streams.add(ch)
            ch.send_json(T_PULL, {"sha256": f.sha, "ranges": ranges_of(mine)})
            fh = f.partial.open_writer()
            # Read until the peer's END rather than until our own chunks are in: closing earlier
            # makes its final send fail with a reset and log a fault that did not happen.
            while f.over is None:
                typ, payload = ch.recv()
                if typ == T_CHUNK:
                    self._take_chunk(f, fh, payload)
                elif typ == T_END:
                    return
                elif typ == T_ABORT:
                    reason = json.loads(payload.decode("utf-8")).get("reason", "")
                    log.info("%s aborted the transfer: %s", control.name, reason)
                    return
                elif typ == T_PING:
                    ch.send(T_PONG)
        except Exception as e:
            if f.over is None:
                log.info("pull stream for %s failed: %s", f.sha[:12], e)
        finally:
            _close(fh)
            with self.lock:
                f.streams.discard(ch)          # the pull itself, which waits for this thread, does the rest
            if ch is not None:
                _close(ch.sock)

    def wanted(self, sha: str, ranges, control: SecureChannel):
        """A peer wants a file we offered (or that we have): whoever drives the link moves the bytes."""
        path = self.cache.get(sha)
        if path is None:
            # Streaming relay: a file we accepted to relay is still arriving, so by definition it is
            # not in the cache, but we can forward it chunk by chunk as it lands, which is what
            # _serve_arriving does. An ABORT here on the control connection would end that before
            # the data connection got the chance, degrading the relay to store-and-forward and
            # doubling the end-to-end time for every relayed file.
            if not (self.host.relaying(sha) and self.fetching(sha) is not None):
                log.warning("%s wants %s but it is not in the cache any more", control.name, sha[:12])
                control.send_json(T_ABORT, {"sha256": sha, "reason": "not available any more"})
                return
        key = (sha, control.session)
        drives = control.drives_transfer()
        with self.lock:
            p = self.pushes.get(key)
            sending = p is not None and not p.stopped and p.streams > 0
            if not sending:
                # A fresh start: the WANT takes back whatever this peer called off.
                if drives and path is None:
                    self.pushes.pop(key, None)
                else:
                    p = self.pushes[key] = Push(streams=1 if drives else 0)
        if not drives:
            # The other end opens the streams on this link: it will PULL, and _serve_pull answers.
            log.info("%s wants %s: waiting for its data connections", control.name, sha[:12])
        elif sending:
            log.info("%s wants %s: already sending it", control.name, sha[:12])
        elif path is None:
            # We drive, but the bytes are not all here yet. There is nothing to push; the waiter
            # will be offered the file again by offer_to_waiters when it completes.
            log.info("%s wants %s: still receiving it ourselves", control.name, sha[:12])
        else:
            threading.Thread(target=self._push_transfer, args=(p, key, path, ranges, control),
                             daemon=True, name="clipsync-push").start()

    def _push_transfer(self, p: Push, key: tuple, path: str, ranges, control: SecureChannel):
        """Send the chunks a peer asked for over data connections we open."""
        sha = key[0]
        try:
            idxs = expand(ranges, nchunks(os.path.getsize(path)))
            if not idxs:
                return
            dealt = stripes(idxs)
            log.info("pushing %s to %s: %d chunk(s) over %d connection(s)",
                     os.path.basename(path), control.name, len(idxs), len(dealt))
            threads = [threading.Thread(target=self._push_worker, args=(p, control, sha, path, mine),
                                        daemon=True, name="clipsync-push") for mine in dealt]
            for t in threads:
                t.start()
            for t in threads:
                t.join()
        except Exception as e:
            log.warning("push of %s failed: %s", sha[:12], e)
        finally:
            with self.lock:
                p.streams = 0
                if self.pushes.get(key) is p:
                    del self.pushes[key]

    def _push_worker(self, p: Push, control: SecureChannel, sha: str, path: str, mine: list):
        ch = None
        try:
            ch = self._connect(control, sha)
            with open(path, "rb") as f:
                for idx in mine:
                    if p.stopped:
                        return
                    f.seek(idx * CHUNK)
                    ch.send(T_CHUNK, struct.pack(">I", idx) + f.read(CHUNK))
            ch.send_json(T_END, {"sha256": sha})
            # The peer may answer ABORT while we were pushing; a short wait drains it, and an
            # EOF or a timeout here is the ordinary ending.
            ch.sock.settimeout(0.5)
            try:
                ch.recv()
            except Exception:
                pass
        except Exception as e:
            if not p.stopped:
                log.info("push stream for %s failed: %s", sha[:12], e)
        finally:
            if ch is not None:
                _close(ch.sock)

    # -- data connections a peer opens (the other half) --
    def serve_data(self, ch: SecureChannel, sha: str):
        """
        One data connection we accepted (HELLO role=data, sha256=<file>).  Two modes:
          push : the peer sends CHUNK frames of a file we WANTed, then END
          pull : the peer sends PULL {ranges}; we stream CHUNKs of a file we have, then END
        Several of these run in parallel for one file, and the end that opened them decides how many.
        """
        # `f` is set by the first CHUNK and by nothing else, so it is both "this connection turned out
        # to be a pusher" and the fetch it is counted into. Deliberately not looked up (and counted)
        # at open, before either mode is known: a waiter opening a connection to PULL a file we are
        # relaying has no bearing on any push, and counting at open would let such a connection
        # confuse "the last push stream is out", which decides the re-ask, with an unrelated pull.
        #
        # A stream that has opened but not yet sent is therefore not counted, so a fast stream
        # finishing first can still look like "all streams closed, file incomplete". Nothing is lost
        # when it does, because the re-ask is debounced and checks again, and the window is one disk
        # read on the pushing side. The phone's FileExchange.serveData is the same shape.
        f = None
        # What this connection turned out to be, when it turned out to be nothing. A PULL identifies a
        # puller for good: it is a relay waiter fetching from us and it has no bearing on a transfer
        # coming *in*. Everything else that closes without a single CHUNK, including a connection that
        # said nothing at all, may have been a push that died before its first byte, and that case has
        # to reach _stream_gone or the transfer stalls until the peer's next OFFER.
        was_pull = False
        clean = False
        fh = None                                    # this connection's own handle on the .part file
        try:
            while f is None or f.over is None:
                typ, payload = ch.recv()
                if typ == T_PULL:
                    was_pull = True                  # a puller, and never a push stream that failed
                    self._serve_pull(sha, json.loads(payload.decode("utf-8")).get("ranges"), ch)
                    clean = True                     # our END went out; the peer closing after it is normal
                elif typ == T_CHUNK:
                    if f is None:
                        f = self._count_in(sha, ch)
                        fh = f.partial.open_writer()
                    self._take_chunk(f, fh, payload)
                elif typ == T_END:
                    clean = True
                    break
                elif typ == T_ABORT:
                    break
                elif typ == T_PING:
                    ch.send(T_PONG)
                else:
                    log.warning("data connection: unexpected frame %d", typ)
        except Exception as e:
            if not clean and (f is None or f.over is None):
                log.info("data connection from %s (%s) dropped: %s", ch.name, sha[:12], e)
        finally:
            _close(fh)                               # before _left, which may finish the file
            if f is not None:
                self._left(f, ch)
            elif not was_pull:
                self._stream_gone(sha, ch)
            _close(ch.sock)

    def _count_in(self, sha: str, ch: SecureChannel) -> Fetch:
        """This data connection has shown itself to be a pusher: count it in, and hand back the
        fetch it feeds.  Called from the first CHUNK, never at open, because until a frame arrives
        a pusher and a relay waiter's puller are indistinguishable (see serve_data)."""
        with self.lock:
            f = self.fetches.get(sha)
            if f is None or f.over is not None or f.finishing:
                raise ConnectionError(f"no transfer in progress for {sha[:12]}")
            f.streams.add(ch)
            return f

    def _stream_gone(self, sha: str, ch: SecureChannel):
        """A data connection we accepted closed without ever having been counted as a push stream.

        Counting a push stream at its first CHUNK rather than at open is right, because until a frame
        arrives, a pusher and a relay waiter's puller are indistinguishable. But it leaves a hole: a
        connection that opens *to push* and dies before its first byte is counted by nobody, so
        `_left` never runs and the one thing that restarts a stalled transfer, the debounced WANT, is
        never armed. With all eight streams failing before their first byte (a peer whose storage
        read fails, a link that drops the moment it is used) the transfer would wait for the peer's
        next OFFER, which may be a reconnect or a catch-up away.

        Deliberately *not* a stream for counting purposes: this connection pushed nothing, and
        counting it would be exactly what the late counting is designed to avoid. It only arms the
        same debounced re-ask, which re-checks everything before it sends anything.

        The caller filters out connections that identified themselves as pullers (a PULL arrived),
        so what reaches here is "pushed nothing and never said it was pulling". A connection that
        died before saying anything at all is ambiguous by construction; re-asking is the safe way
        to resolve it, because a stray WANT to a peer that drives the transfer costs one log line
        and nothing else, while not asking costs the transfer.
        """
        with self.lock:
            f = self.fetches.get(sha)
            if f is None or f.over is not None or f.finishing or f.running or f.partial.complete():
                return
            # Only where WANT is our lever at all: when the peer drives, it opens the data connections
            # and a WANT asks it to do what it is already doing. When *we* drive there is no stall to
            # clear either, since _pull_transfer retries its own stripes.
            if f.origin.drives_transfer():
                return
        log.info("%s opened a data connection for %s and closed it before the first chunk; re-asking",
                 ch.name, sha[:12])
        self._schedule_reask(f)

    def _serve_pull(self, sha: str, ranges, ch: SecureChannel):
        """Stream the chunks a peer asked for, then END."""
        key = (sha, ch.session)
        with self.lock:
            p = self.pushes.get(key)
            if p is None:
                p = self.pushes[key] = Push()
            p.streams += 1
        try:
            # A file somebody here waits for is served chunk by chunk as it arrives rather than once
            # it is complete. Only possible because chunks are addressed by index: they may arrive
            # here over eight connections in any order, be forwarded in that order, and still be
            # written positionally at the far end.
            f = self.fetching(sha) if self.host.relaying(sha) else None
            path = self.cache.get(sha) if f is None else None
            if f is not None:
                self._serve_arriving(p, f.partial, ranges, ch)
            elif path is not None:
                self._serve_held(p, sha, path, ranges, ch)
            else:
                ch.send_json(T_ABORT, {"sha256": sha, "reason": "not available any more"})
        finally:
            with self.lock:
                p.streams -= 1
                if not p.streams and not p.stopped and self.pushes.get(key) is p:
                    del self.pushes[key]

    @staticmethod
    def _serve_held(p: Push, sha: str, path: str, ranges, ch: SecureChannel):
        sent = 0
        with open(path, "rb") as f:
            for idx in expand(ranges, nchunks(os.path.getsize(path))):
                if p.stopped:
                    ch.send_json(T_ABORT, {"sha256": sha, "reason": "aborted"})
                    return
                f.seek(idx * CHUNK)
                ch.send(T_CHUNK, struct.pack(">I", idx) + f.read(CHUNK))
                sent += 1
        ch.send_json(T_END, {"sha256": sha})
        log.info("streamed %d chunk(s) of %s to %s", sent, os.path.basename(path), ch.name)

    def _coming(self, pt: Partial) -> bool:
        """Is this file here, or some fetch still filling it? Read without the lock, because the
        caller holds the Partial's, which is only ever taken inside it. Asked of the table and not of
        the fetch the pull began with, because another source may have taken the file over since."""
        f = self.fetches.get(pt.sha)
        return pt.finalized or (f is not None and f.partial is pt and f.over is None)

    def _serve_arriving(self, p: Push, pt: Partial, ranges, ch: SecureChannel):
        """Forward chunks from an in-progress Partial as they arrive.
        Waits on the Partial's condition for each missing chunk, for up to RELAY_CHUNK_TIMEOUT_S.

        A relay that dies mid-transfer costs the waiter nothing new: it is left holding a .part and
        its chunk map, and falls back to asking the origin for the ranges it is missing, the
        ordinary resume path, unchanged.
        """
        sent = 0
        for idx in expand(ranges, pt.n):
            deadline = time.monotonic() + RELAY_CHUNK_TIMEOUT_S
            why = None
            with pt.cond:
                while True:
                    if p.stopped or not self._coming(pt):
                        why = "aborted"            # called off, by this waiter or as a whole
                        break
                    if idx in pt.have:
                        break
                    remain = deadline - time.monotonic()
                    if remain <= 0:
                        log.warning("relay pull: timed out waiting for chunk %d of %s", idx, pt.sha[:12])
                        why = "relay timeout"
                        break
                    pt.cond.wait(min(remain, 0.5))
            if why is not None:
                ch.send_json(T_ABORT, {"sha256": pt.sha, "reason": why})
                return
            ch.send(T_CHUNK, struct.pack(">I", idx) + pt.read_chunk(idx))
            sent += 1
        ch.send_json(T_END, {"sha256": pt.sha})
        log.info("relay: streamed %d chunk(s) of %s to %s", sent, pt.sha[:12], ch.name)
