"""
ClipSync - an incoming file on disk while it is incomplete, and the chunks it is counted in.
"""
import contextlib
import json
import os
import threading

from clipsync.config.private_file import retry_denied
from clipsync.config.settings import CHUNK
from clipsync.files.offer import PART_SUFFIX, Offer, sha256_file, unique_path


_MAP_SAVE_EVERY = 8         # persist the received-chunk bitmap every N chunks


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
    """The chunk indexes a peer's ranges name in a file of `count` chunks: every one when the frame has no
    list, and none when the list is empty. Clamped before anything is built, because the bounds are the
    peer's and a list of their size need not fit in memory. Ranges that repeat are served as often as they
    are named: only a paired device can ask, and none does."""
    if ranges is None:
        return list(range(count))
    return [i for a, b in ranges for i in range(max(0, int(a)), min(count, int(b)))]


# Parallel data connections this end opens for one file, matching Android's `threads` default. Not
# a configuration key here on purpose: there is no settings window field for it and the number that
# matters is the one the *opener* picks, which on a link between a PC and a phone is usually the phone.
_DATA_STREAMS = 8


def stripes(idxs: list) -> list:
    """Deal chunk indexes round-robin into at most _DATA_STREAMS stripes, as Android's Transfer
    does."""
    n = max(1, min(_DATA_STREAMS, len(idxs)))
    return [idxs[k::n] for k in range(n)]


class Partial:
    """
    An inbound file being assembled from CHUNK frames that may arrive on several data
    connections, in any order.  Backed by <final>.clipsync-part (pre-sized, positional writes) plus
    <final>.clipsync-part.json (header + received-chunk list), so an interrupted transfer, whether from a
    lost connection, a PC restart, or a sender abort, resumes with only the missing chunks.

    Only the file is kept here and on disk. Who sent it and what is to become of it belong to the
    Fetch, whose OFFER may be another one by the time the file resumes.
    """

    @staticmethod
    def map_path(part: str) -> str:
        return part + '.json'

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
        # finalize() is hashing the file outside the lock. Every chunk is in by then, so nothing a
        # reader looks at changes; the flag only keeps a second finalizer and keep() from acting on a
        # file whose verdict is still out.
        self.finalizing = False
        self.first_chunk_claimed = False      # see claim_first_chunk()
        self.unsaved = 0

    @staticmethod
    def create(folder: str, offer: Offer) -> 'Partial':
        pt = Partial(unique_path(folder, offer.name) + PART_SUFFIX, offer.name, offer.size, offer.sha)
        with open(pt.part, 'wb') as f:
            f.truncate(pt.size)
        pt.save_map()
        return pt

    @staticmethod
    def load(part: str) -> 'Partial':
        """An interrupted transfer from disk. Raises OSError, ValueError, KeyError or TypeError when
        there is nothing usable there."""
        with open(Partial.map_path(part), encoding='utf-8') as f:
            m = json.load(f)
        hdr = m['hdr']
        pt = Partial(part, str(hdr['name']), int(hdr['size']), str(hdr['sha256']), m['have'])
        if os.path.getsize(part) != pt.size:
            raise ValueError('partial file size changed')
        return pt

    @property
    def final(self) -> str:
        return self.part[:-len(PART_SUFFIX)]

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
        """"Nothing has come yet, and I am the one who gets to say so": true for one caller only.

        Looking here and calling `pt.write` there are two operations, and eight data connections reach
        their first write together: every one of them can see that nothing has come before any of them has
        written, and every one of them then sends the relay's early OFFER
        to the same waiter.  Testing and setting under one acquisition of the lock `write` uses
        makes that unrepresentable.

        Matches `Partial.claimFirstChunk` on the Android side.  Cleared by `keep()`, and
        asked of this transfer and not of the file: one that is resumed has chunks from before, and the
        waiters of a device that relays it would otherwise hear nothing until the last one is in, by when
        they have gone back to the origin.
        """
        with self.lock:
            if self.first_chunk_claimed:
                return False
            self.first_chunk_claimed = True
            return True

    def save_map(self):
        tmp = self.map_path(self.part) + '.tmp'
        with open(tmp, 'w', encoding='utf-8') as f:
            json.dump({'hdr': {'name': self.name, 'size': self.size, 'sha256': self.sha},
                       'have': sorted(self.have)}, f)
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
        return open(self.part, 'r+b', buffering=0)

    def write(self, f, idx: int, data: bytes):
        if idx < 0 or idx >= self.n:
            raise ValueError(f'chunk {idx} out of range')
        expect = CHUNK if idx < self.n - 1 else self.size - idx * CHUNK
        if len(data) != expect:
            raise ValueError(f'chunk {idx}: {len(data)} bytes, expected {expect}')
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
            raise OSError(f'chunk {idx}: short write')
        with self.lock:
            if idx in self.have:
                return
            self.have.add(idx)
            self.cond.notify_all()     # wake any relay serve thread waiting for this chunk
            self.unsaved += 1
            if self.unsaved >= _MAP_SAVE_EVERY:
                self.save_map()

    def finalize(self) -> str:
        """
        Verify the whole file, drop the suffix.  Raises ValueError on a hash mismatch, with the
        file discarded, and OSError when it cannot be read or renamed.

        The hash runs outside the lock, because it reads the whole file and the relay's serve threads
        take that lock for every chunk of this very file; they only need `have`, which is full and
        stays so. The decision to hash and the rename are each taken under the lock, with `finalizing`
        marking the window between.
        """
        with self.lock:
            while self.finalizing:
                self.cond.wait()
            if self.finalized:
                return self.final
            if self.discarded:
                raise ValueError('hash mismatch after reassembly')
            self.save_map()
            self.finalizing = True
        try:
            intact = sha256_file(self.part) == self.sha
            # Windows does not rename or delete a file somebody has open, and a relay waiter reading a
            # chunk or a virus scanner looking at the new file has it open for a moment. The lock stays
            # held over the retries, so that no reader opens it anew and the ones at work run out.
            with self.lock:
                if not intact:
                    self.discarded = True
                    with contextlib.suppress(OSError):
                        retry_denied(os.remove, self.part)
                    Partial.remove(self.part)         # what is left of it, which is the map
                    raise ValueError('hash mismatch after reassembly')
                final = unique_path(os.path.dirname(self.part), os.path.basename(self.final),
                                    ignore_part=self.part)
                retry_denied(os.replace, self.part, final)
                Partial.remove(self.part)             # the map, here too
                self.finalized = True
                self.part = final + PART_SUFFIX
                return final
        finally:
            with self.lock:
                self.finalizing = False
                self.cond.notify_all()                # a second finalizer, which then finds the verdict

    def keep(self):
        """Stop for now but leave the partial file and its map on disk so the transfer can resume later."""
        with self.lock:
            # Not while finalizing: the map is about to be dropped, or deleted with the file.
            if self.resumable and not self.finalizing:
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
        """Read chunk `idx` from the partial file, for forwarding it on while we are still receiving.

        A chunk in `self.have` has been fully written; chunks occupy disjoint ranges, so reading
        from a separate file handle while another connection is writing a *different* chunk is safe.
        The file is opened under the lock, because finalize() renames it there, and read outside.
        """
        with self.lock:
            if idx not in self.have:
                raise ValueError(f'chunk {idx} not received yet')
            f = open(self.final if self.finalized else self.part, 'rb')
        pos = idx * CHUNK
        want = min(CHUNK, self.size - pos)
        with f:
            f.seek(pos)
            data = f.read(want)
        if len(data) != want:
            raise ValueError(f'short read at chunk {idx}')
        return data

    def __str__(self):
        with self.lock:
            return f'{self.name} {len(self.have)}/{self.n} chunks'
