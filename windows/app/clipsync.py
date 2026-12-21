"""
ClipSync - Windows side (server).

Listens on [::]:PORT (dual-stack), accepts clients, dials the peers it is configured with, and
mirrors the Windows clipboard both ways.  Packaged, it runs as `ClipSync.exe --service`; from
source, run it with pythonw.exe so no console window shows.

Inbound and outbound connections are the same thing once the handshake is over: the same
SecureChannel, the same registry in SyncState.clients, the same broadcast.  Only the handshake
role differs, by which end opened the socket.

Protocol (must match the Android side, see Connection.kt / SyncService.kt):
  handshake : Noise_XXpsk3_25519_ChaChaPoly_SHA256 (clipsync_noise), the dialler as initiator,
              prologue "clipsync link" ("clipsync pair" for pairing); each message is u32 BE len ||
              message, with empty payloads, so 48, 112 and 64 bytes
  keys      : Split(): the initiator sends with the first key and the responder with the second
  nonce     : 12B = 4 zero bytes || u64 big-endian counter, per direction, starts at 0
  frame     : u32 BE len || ChaCha20-Poly1305(type(1B) || payload)
  types     : 1 HELLO   2 BYE {reason}   3 PING {t1}   4 PONG {t1,t2,t3}   5 KEYS {psk,since,next}
              6 CLIP {ts,from,to,forwarded,mime,sha256,data}
              7 OFFER {seq,ts,name,mime,size,sha256,from,to,forwarded,
                       [bundle,index,count,total], [limit_waived]}  8 WANT {sha256,ranges}
              9 HAVE {sha256}  10 SKIP {sha256,reason}
             11 CHUNK u32 index||bytes  12 PULL {sha256,ranges}
             13 END {sha256}          14 ABORT {sha256,reason}
             15 PAIR_ASK  16 PAIR_KEY {psk,port,device,type}
             17 RELAY_ASK {sha256,size}  18 RELAY_OK {sha256}  19 RELAY_NO {sha256,reason}
             20 PEERS {peers: [{session,id,name,type,persistent,battery,lan,limit}]}

Text goes as CLIP (JSON, <= max_bytes; sha256 is always over the LF-normalised text, so the two
platforms agree about a clip that came from a CRLF clipboard).  Files: an OFFER is answered with
HAVE, SKIP, or WANT {ranges of missing chunks}; the bytes then move over up to N parallel data connections that
*one* of the two ends opens (HELLO role=data), whichever SecureChannel.drives_transfer() names,
which is the dialler when both ends can open them.  The opener pushes CHUNKs when it holds the
file and sends PULL {ranges} when it wants them.  Chunks
are written in place into a pre-sized .part file with a persisted chunk map, so a lost
connection, a restart or an ABORT (a newer clip superseded the transfer) leaves a resumable
partial and the next OFFER/WANT moves only what is missing.  Two size limits: max_file_bytes
for clients on the internet, max_file_bytes_local for clients on the LAN (the client says which
in HELLO: it connected via mDNS, or the peer address is on one of its own prefixes).

Received files are stored in `files_dir` (default: received/ next to config.json), which is also
the transfer cache (a file still there is never transferred again), and put on the clipboard as
a file (CF_HDROP: Ctrl+V in Explorer or any app that accepts dropped files); images additionally
as "PNG" and CF_DIB (converted through WIC, see clipsync_image) so image editors and chat apps
paste them as pictures.
Locally, copied files (Explorer) or an image (screenshot, browser) are offered; text goes as CLIP.
Several files copied together are one clip, a group: each member is offered with the group's id,
its place in it and the group's total, the receiver fetches the members one at a time and puts them
all on the clipboard once the last is in. The limits apply to the group's total, and a group or a
file whose originator lifted them (`limit_waived`) is taken whatever its size. Folders are skipped.

Discovery has two independent halves, named for how a peer is found rather than for the route
taken to it.  `peers` is a list of host names or literal addresses that devices connect to
directly, whether a dynamic DNS name, a static address, or a LAN address; all the same to the code.
`discovery` advertises this PC on the LAN as _clipsync._tcp via mDNS (python-zeroconf), so a
device can find it with nothing configured at all, and browses for other nodes to dial.
`own_addresses` is the other side of `peers`: the names that point at THIS machine, which is how
it recognises itself and refuses to dial itself.  The network side starts `start_delay` seconds
after logon, which is 0 by default.
"""
import atexit
import ctypes
import ctypes.wintypes as wt
import hashlib
import ipaddress
import json
import logging
import mimetypes
import os
import pathlib
import queue
import re
import signal
import socket
import struct
import sys
import tempfile
import threading
import time
from concurrent.futures import ThreadPoolExecutor

# ----------------------------------------------------------------------------- config
# Defaults, parsing, validation and the ini writer live in clipsync_config so that configurator.py
# can import the rules instead of restating them. That module is deliberately free of side effects;
# this one is not (it configures logging and registers a clipboard format below), which is why the
# dependency only runs one way.
from clipsync_config import (CHUNK, LOG_PATH, Cfg, is_self, Schedule,  # noqa: E402
                             save_schedule, read_config, random_psk_hex,
                             short_key, check_psk, EXTEND_MS, PRE_RETIRE_MS)
import clipsync_config   # noqa: E402
from clipsync_image import bmp_to_png, png_and_dib   # noqa: E402
from clipsync_node import declaration, device_id, identity, node_name, session_id, short_id   # noqa: E402
# Frame types, the key schedule and SecureChannel, so that clipsync_pair.py can speak the protocol
# without importing this module and its side effects.  A star import, unusually, because these are
# the protocol's vocabulary and the whole file refers to them unqualified, which is what `__all__`
# over there is there to keep honest.
from clipsync_proto import *   # noqa: E402,F403
from clipsync_trust import TrustList   # noqa: E402

MAP_SAVE_EVERY = 8         # persist the received-chunk bitmap every N chunks
WANT_RETRIES = 3           # how often the receiver re-asks for missing chunks in one session
LOG_MAX_BYTES = 128 * 1024  # roll clipsync.log over at this size; see RotatingLog
# Workaround for the Windows screenshot tool (Snipping Tool, Win+Shift+S), which writes each capture
# to the clipboard in two separate sessions about a tenth of a second apart. Identical copies closer
# together than this count as one, so a capture goes out once; a person copying something again
# because a peer missed it does so seconds later and is unaffected. See SyncState.on_local_change.
REPEAT_COPY_WINDOW_S = 1.0
# The two clocks on one step of the relay fallback walk. "Will not do it" comes back at once as
# RELAY_NO and a relay that dies closes its connection, so these only catch one that is alive but
# stuck. The first covers the answer to RELAY_ASK, which a live link gives within a fraction of a
# second. The second starts when the relay accepts and covers its starting to pass the file on: its
# OFFER goes out with the first chunk it receives, which takes its own WANT to the origin first.
# Once that OFFER is here the transfer is an ordinary one and neither clock runs.
RELAY_ASK_TIMEOUT_S = 5
RELAY_START_TIMEOUT_S = 15
# Parallel data connections this end opens for one file, matching Android's `threads` default. Not
# a configuration key here on purpose: there is no settings window field for it and the number that
# matters is the one the *opener* picks, which on a link between a PC and a phone is usually the phone.
DATA_STREAMS = 8
HEARTBEAT_INTERVAL = 30    # seconds between PINGs, matching Android's PING_WIFI_MS
# How long the link that holds a peer has to answer a PING before a newer link to that peer takes its
# place, matching Android's PROBE_MS. Several round trips on a slow mobile link, and short enough
# that a peer coming back from another network is not kept waiting.
PROBE_TIMEOUT_S = 2
# Concurrent inbound connections. Every phone fetching a file opens up to 16 data connections beside
# its control link, and the PC is the device several of them fetch from at once, so this sits well
# above what three phones at 16 each need. It only has to stop a flood of sockets, and a worker
# thread per connection is cheap on a PC.
MAX_INBOUND = 64
# Connections the system holds for us while every slot above is taken: one phone's full set of
# data connections, so a transfer starting while another runs waits rather than being turned away.
LISTEN_BACKLOG = 32
# A connection that has not finished its handshake gets a much shorter leash than READ_TIMEOUT: a
# peer that has said nothing at all is not a peer yet, and 90 seconds of silence per read is 90
# seconds of a worker held by anyone who can open a socket. The absolute deadline inside
# SecureChannel bounds the whole handshake; this bounds each read within it.
HANDSHAKE_READ_TIMEOUT = 10


def link_limit(cfg: Cfg, ch: SecureChannel) -> int:
    """The file limit on one link: the smaller of what this node and the peer each keep for that kind
    of link. Both ends compute the same number, so a sender only offers what the receiver will take."""
    own = cfg.max_file_bytes_local if ch.lan else cfg.max_file_bytes
    theirs = ch.peer_max_file_local if ch.lan else ch.peer_max_file
    return min(own, theirs) if theirs > 0 else own


def local_ts(ts, ch: SecureChannel) -> int:
    """A version stamped in the clock of the peer at the other end of `ch`, in this node's clock.

    The one conversion for text, files and groups, so that all three are compared in the same
    domain. A missing or zero stamp stays zero: the sender gave no version, which is not a very old
    one.
    """
    ts = int(ts or 0)
    return ts - getattr(ch, "clock_offset", 0) if ts > 0 else 0


def priority_key(persistent: bool, node_type: str) -> tuple:
    """Comparable priority tuple for relay election: lower is higher priority.

    One total order, compared left to right: `(persistent, type, session)`, where pc beats tablet
    beats phone. The caller appends the session as the last component, and that is what makes the order
    **total**: every node computes the same answer from the same declarations, so the relay is
    derived rather than elected and not one message is exchanged to decide it.

    `persistent` and `type` are what each node declared in its HELLO, never a live reading, and a
    node rates itself by its own declaration. A PC declares `persistent` from relay_opt_out, which
    holds for the life of the process because Apply restarts the service; a phone freezes the value
    it declares for each service start or reload. So the order every node computes agrees for as
    long as the links it is computed over last.

    Battery is left out on purpose, because it changes while a link is up. A relay low on battery
    refuses RELAY_ASK on its live battery level and the walk moves on to the next candidate, so the
    order does not need it.
    """
    type_rank = {"pc": 2, "tablet": 1}.get(node_type, 0)
    return (0 if persistent else 1, -type_rank)


class _Bounded:
    """Insertion-ordered, bounded membership set. Mirrors ClipboardBridge.sentHashes.

    Echo suppression needs more than a single remembered hash per direction, because with three or
    more nodes a clip can circulate, A's, then B's, before A's own copy comes back around, and a
    single slot would have forgotten it by then and would write it back over the clip the user just
    made. Remembering a handful (16) instead is far more than any real round trip needs and
    still bounded.

    Re-adding a hash moves it to the newest end, so something still circulating does not age out
    from underneath us.
    """

    __slots__ = ("_d", "_n")

    def __init__(self, n: int = 16):
        self._d, self._n = {}, n

    def add(self, h):
        if not h:
            return
        self._d.pop(h, None)
        self._d[h] = True
        while len(self._d) > self._n:
            self._d.pop(next(iter(self._d)))

    def __contains__(self, h):
        return h in self._d


class RelayWait:
    """State for a file we are waiting on a relay to provide.

    `candidates` is fixed at the moment the OFFER arrived and is walked strictly downward, never
    revisited and never recomputed: recomputing it as LAN membership changes could send the walk
    back up and loop, while a fixed descending walk over a finite totally-ordered list terminates at
    the origin by construction. `failed` is the set that has already refused or died for this sha,
    skipped for the rest of the transfer.
    """
    __slots__ = ("sha256", "offer_hdr", "origin", "candidates", "next_idx",
                 "ask_time", "timeout", "failed", "retried", "size", "waived", "direct", "fetching")

    def __init__(self, sha: str, hdr: dict, origin, candidates: list, size: int, waived: bool,
                 direct: bool):
        self.sha256 = sha
        self.offer_hdr = hdr
        self.origin = origin           # SecureChannel of the originator
        self.candidates = candidates   # priority-sorted sessions
        # What the candidates were chosen for: the size the limits are checked against (a group's
        # total for one of its files), whether the originator lifted the limits, and whether this
        # node may fall back to fetching from the origin itself once the walk runs out.
        self.size = size
        self.waived = waived
        self.fetching = False          # the current relay has offered it and it is on its way
        self.direct = direct
        self.next_idx = 0
        self.ask_time = 0.0            # monotonic time the current step of the walk started
        self.timeout = RELAY_ASK_TIMEOUT_S   # how long that step may take
        self.failed = set()
        self.retried = False


class RotatingLog(logging.FileHandler):
    """
    A file handler that keeps one generation: at LOG_MAX_BYTES the current log becomes
    clipsync.log.old and a fresh one starts.

    logging.handlers.RotatingFileHandler does this already, and is not used, for one reason: it
    rolls *after* writing the record that crossed the line, and it renames through a chain
    (.1 -> .2, ...). Here the size is checked before the record is emitted, so the file never
    exceeds the limit rather than exceeding it by one line, and there is exactly one .old, silently
    replaced. A crash log is worth one generation; it is not worth a directory of them.

    A failed roll is not allowed to take the service down: if the rename loses a race with a tail
    or an editor holding the file open, the handler keeps writing to the current file and tries
    again on the next record. Losing the rotation is a nuisance; losing the log is not.
    """

    def __init__(self, path, max_bytes=LOG_MAX_BYTES):
        super().__init__(path, encoding="utf-8")
        self.max_bytes = max_bytes
        # From baseFilename, which FileHandler has already made absolute, and not from `path`:
        # os.replace below uses baseFilename, so a relative path would otherwise rename the log into
        # whatever the working directory happens to be rather than next to itself.
        self.old_path = self.baseFilename + ".old"

    def emit(self, record):
        try:
            if self._should_roll(record):
                self._roll()
        except Exception:                # noqa: BLE001 - never lose a record over housekeeping
            pass
        super().emit(record)

    def _should_roll(self, record) -> bool:
        if self.stream is None:
            return False
        try:
            pos = self.stream.tell()
        except (OSError, ValueError):
            return False
        if pos == 0:
            # Never roll an empty file. Without this, a single record longer than the whole limit,
            # such as a long traceback, rolls before writing, then rolls again on the next record, and the
            # second roll overwrites .old with that one record and then throws it away too. The
            # limit is a ceiling for ordinary lines, not a promise to truncate one enormous one.
            return False
        # Counted in bytes, not characters: the stream is UTF-8, and a peer name or a received file
        # name can put the two a long way apart.
        return pos + len(self.format(record).encode("utf-8")) + 1 > self.max_bytes

    def _roll(self):
        # The stream is closed directly rather than through Handler.close(), which would also mark
        # the handler closed and drop it from logging's own bookkeeping, because this handler is
        # going straight back into service. Windows will not rename a file that is still open.
        stream, self.stream = self.stream, None
        try:
            stream.flush()
        finally:
            stream.close()
        try:
            os.replace(self.baseFilename, self.old_path)   # silently replaces an existing .old
        finally:
            self.stream = self._open()   # reopened either way: a failed rename must not stop logging


os.makedirs(os.path.dirname(LOG_PATH), exist_ok=True)    # data/ does not exist before the first run
_handlers = [RotatingLog(LOG_PATH)]
# The check is not defensive programming, it is the documented state this service normally runs in:
# "Under some conditions stdin, stdout and stderr as well as the original values __stdin__,
# __stdout__ and __stderr__ can be None. It is usually the case for Windows GUI apps that aren't
# connected to a console and Python apps started with pythonw."
# (https://docs.python.org/3/library/sys.html#sys.__stdout__). logging.StreamHandler(None) would
# fall back to sys.stderr, which is None too, and every record would then raise inside logging.
# The file handler is therefore not the *second* log, it is the only one.
if sys.stdout is not None:          # absent under pythonw.exe
    _handlers.append(logging.StreamHandler(sys.stdout))
logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s", handlers=_handlers)
log = logging.getLogger("clipsync")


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


def expand(ranges) -> list:
    return [i for a, b in ranges for i in range(int(a), int(b))]


def same_peer(a, b) -> bool:
    """Whether two links reach one device. By session as well as by object, because a link
    displaced by a newer one to the same peer still names the transfers it started."""
    return a is b or (a is not None and b is not None and bool(a.session) and a.session == b.session)


class Partial:
    """
    An inbound file being assembled from CHUNK frames that may arrive on several data
    connections, in any order.  Backed by <final>.part (pre-sized, positional writes) plus
    <final>.part.json (header + received-chunk list), so an interrupted transfer, whether from a
    lost connection, a PC restart, or a sender abort, resumes with only the missing chunks.
    """

    @staticmethod
    def map_path(part: str) -> str:
        return part + ".json"

    def __init__(self, folder: str, hdr: dict = None, part: str = None):
        self.lock = threading.Lock()
        # Relay serve threads wait on this for a chunk that has not landed yet. A relay streams
        # rather than storing and forwarding, because waiting for a 500 MB file to arrive before
        # offering it doubles the end-to-end time and demands 500 MB of scratch space on whatever
        # device was elected, so a waiter's pull can legitimately run ahead of our own download.
        self.cond = threading.Condition(self.lock)
        self.have = set()
        self.finalized = False
        self.first_chunk_claimed = False      # see claim_first_chunk()
        self.origin = None                    # control channel of the device sending it
        # The file's version in this node's clock, from the OFFER `origin` sent. Set with `origin`
        # and never persisted, because a stamp is only meaningful with the link it was converted by.
        self.ts = 0
        self.streams = 0                      # data connections that have pushed a chunk at it
        self.retries = 0
        self.unsaved = 0
        if part is not None:                  # resume from disk
            with open(self.map_path(part), encoding="utf-8") as f:
                m = json.load(f)
            hdr = m["hdr"]
            self.have = set(m.get("have", []))
            self.part = part
        self.name = safe_name(str(hdr.get("name", "clip")))
        self.mime = str(hdr.get("mime") or guess_mime(self.name))
        self.size = int(hdr.get("size", -1))
        self.sha = str(hdr.get("sha256", ""))
        self.seq = int(hdr.get("seq", 0))
        # Carried from the OFFER because the forwarding decision is made when the file is complete,
        # which may be minutes and one restart later: who it came from, who already has it, and
        # whether it had been forwarded once already.
        self.origin_session = str(hdr.get("from", ""))
        self.to = [str(x) for x in (hdr.get("to") or [])]
        self.forwarded = bool(hdr.get("forwarded", False))
        self.limit_waived = bool(hdr.get("limit_waived", False))
        self.hdr = {"seq": self.seq, "name": self.name, "mime": self.mime, "size": self.size,
                    "sha256": self.sha, "from": self.origin_session, "to": self.to,
                    "forwarded": self.forwarded, "limit_waived": self.limit_waived}
        self.n = nchunks(self.size)
        if part is None:
            self.part = unique_path(folder, self.name) + ".part"
            with open(self.part, "wb") as f:
                f.truncate(self.size)
            self.save_map()
        elif os.path.getsize(self.part) != self.size:
            raise ValueError("partial file size changed")

    @property
    def final(self) -> str:
        return self.part[:-5]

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

        One rule, one implementation, shared by both of this end's paths: `data_thread` when a peer
        pushes at us and `_pull_worker` when we drive the download, matching `Files.Partial.
        claimFirstChunk` / `Transfer.firstChunkFired` on the Android side (`serveData` and
        `Transfer.pull` there).  Cleared by `keep()`, so a transfer that
        stopped before a single chunk landed can still announce its first one when it resumes (and
        only then: a non-empty `have` fails the claim regardless of the flag).
        """
        with self.lock:
            if self.first_chunk_claimed or self.have:
                return False
            self.first_chunk_claimed = True
            return True

    def save_map(self):
        tmp = self.map_path(self.part) + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump({"hdr": self.hdr, "have": sorted(self.have)}, f)
        os.replace(tmp, self.map_path(self.part))
        self.unsaved = 0

    def open_writer(self):
        """
        A file handle for one data connection to keep for its lifetime.

        Two reasons not to open the file per chunk. It is a syscall and a handle allocation for
        every 512 KiB, 200 of them for a 100 MB file, and, worse, doing it inside the lock made
        the eight parallel streams take turns at the disk, which is the opposite of what opening
        eight of them was for. Chunks occupy disjoint ranges, so a handle each is safe.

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
        """Verify the whole file, drop the .part suffix.  Raises on hash mismatch (partial discarded)."""
        with self.lock:
            if self.finalized:
                return self.final
            self.save_map()
            if sha256_file(self.part) != self.sha:
                self.discard_locked()
                raise ValueError("hash mismatch after reassembly")
            final = unique_path(os.path.dirname(self.part), os.path.basename(self.final),
                                ignore_part=self.part)
            os.replace(self.part, final)
            os.remove(self.map_path(self.part))
            self.finalized = True
            self.part = final + ".part"
            return final

    def keep(self):
        """Stop for now but leave .part + map on disk so the transfer can resume later."""
        with self.lock:
            if not self.finalized:
                self.save_map()
            # a resumed transfer may announce its first chunk again (see claim_first_chunk)
            self.first_chunk_claimed = False

    def discard_locked(self):
        for p in (self.part, self.map_path(self.part)):
            try:
                os.remove(p)
            except OSError:
                pass

    def discard(self):
        with self.lock:
            self.discard_locked()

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


# ----------------------------------------------------------------------------- clipboard (Win32)
user32 = ctypes.WinDLL("user32", use_last_error=True)
kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
shell32 = ctypes.WinDLL("shell32", use_last_error=True)

CF_UNICODETEXT = 13
CF_DIB = 8
CF_HDROP = 15
GMEM_MOVEABLE = 0x0002
HWND_MESSAGE = wt.HWND(-3)
WM_CLIPBOARDUPDATE = 0x031D

LRESULT = ctypes.c_ssize_t
WNDPROC = ctypes.WINFUNCTYPE(LRESULT, wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM)


class WNDCLASSW(ctypes.Structure):
    _fields_ = [
        ("style", wt.UINT), ("lpfnWndProc", WNDPROC), ("cbClsExtra", ctypes.c_int),
        ("cbWndExtra", ctypes.c_int), ("hInstance", wt.HINSTANCE), ("hIcon", wt.HICON),
        ("hCursor", wt.HANDLE), ("hbrBackground", wt.HBRUSH),
        ("lpszMenuName", wt.LPCWSTR), ("lpszClassName", wt.LPCWSTR),
    ]


for fn, res, args in [
    (user32.DefWindowProcW, LRESULT, [wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM]),
    (user32.RegisterClassW, wt.ATOM, [ctypes.POINTER(WNDCLASSW)]),
    (user32.CreateWindowExW, wt.HWND, [wt.DWORD, wt.LPCWSTR, wt.LPCWSTR, wt.DWORD, ctypes.c_int,
                                       ctypes.c_int, ctypes.c_int, ctypes.c_int, wt.HWND, wt.HMENU,
                                       wt.HINSTANCE, wt.LPVOID]),
    (user32.AddClipboardFormatListener, wt.BOOL, [wt.HWND]),
    (user32.GetMessageW, wt.BOOL, [ctypes.POINTER(wt.MSG), wt.HWND, wt.UINT, wt.UINT]),
    (user32.TranslateMessage, wt.BOOL, [ctypes.POINTER(wt.MSG)]),
    (user32.DispatchMessageW, LRESULT, [ctypes.POINTER(wt.MSG)]),
    (user32.OpenClipboard, wt.BOOL, [wt.HWND]),
    (user32.CloseClipboard, wt.BOOL, []),
    (user32.EmptyClipboard, wt.BOOL, []),
    (user32.GetClipboardData, wt.HANDLE, [wt.UINT]),
    (user32.SetClipboardData, wt.HANDLE, [wt.UINT, wt.HANDLE]),
    (user32.IsClipboardFormatAvailable, wt.BOOL, [wt.UINT]),
    (user32.RegisterClipboardFormatW, wt.UINT, [wt.LPCWSTR]),
    (user32.GetClipboardSequenceNumber, wt.DWORD, []),
    (shell32.DragQueryFileW, wt.UINT, [wt.HANDLE, wt.UINT, wt.LPWSTR, wt.UINT]),
    (kernel32.GlobalAlloc, wt.HGLOBAL, [wt.UINT, ctypes.c_size_t]),
    (kernel32.GlobalLock, wt.LPVOID, [wt.HGLOBAL]),
    (kernel32.GlobalUnlock, wt.BOOL, [wt.HGLOBAL]),
    (kernel32.GlobalSize, ctypes.c_size_t, [wt.HGLOBAL]),
    (kernel32.GlobalFree, wt.HGLOBAL, [wt.HGLOBAL]),
    (kernel32.GetModuleHandleW, wt.HMODULE, [wt.LPCWSTR]),
]:
    fn.restype, fn.argtypes = res, args

CF_PNG = user32.RegisterClipboardFormatW("PNG")     # used by Chrome, GIMP, Paint.NET, Discord, ...


def _open_clipboard(retries=10, delay=0.02) -> bool:
    for _ in range(retries):
        if user32.OpenClipboard(None):
            return True
        time.sleep(delay)
    return False


def _global_bytes(h) -> bytes:
    p = kernel32.GlobalLock(h)
    if not p:
        return b""
    try:
        return ctypes.string_at(p, kernel32.GlobalSize(h))
    finally:
        kernel32.GlobalUnlock(h)


def _global_from_bytes(data: bytes):
    h = kernel32.GlobalAlloc(GMEM_MOVEABLE, len(data))
    if not h:
        return None
    p = kernel32.GlobalLock(h)
    ctypes.memmove(p, data, len(data))
    kernel32.GlobalUnlock(h)
    return h


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


class Item:
    """
    One clipboard content.  kind 'text': text.  kind 'file': name, mime, size, sha256, path;
    files always live on disk (a screenshot is written to files_dir first), never in memory.
    kind 'files': a group of two or more files copied together, in `members` (each a 'file'),
    with `size` their total and `name` the first one's, for the log.

    `limit_waived` is the originator lifting the size limits for this one clip, which Android's
    share sheet can ask for. It travels with the clip, so a device that connects later, or one a
    clip is forwarded to, is treated the same way.
    """

    def __init__(self, kind, text=None, name=None, mime=None, path=None, size=0, sha256=None,
                 members=None, limit_waived=False):
        self.kind, self.text, self.name, self.mime, self.path, self.size = kind, text, name, mime, path, size
        self.members = members or []
        self.limit_waived = limit_waived
        self._sha = sha256

    @property
    def sha256(self) -> str:
        if self._sha is None:
            if self.kind == "text":
                self._sha = hashlib.sha256(self.text.replace("\r\n", "\n").encode("utf-8")).hexdigest()
            elif self.kind == "files":
                self._sha = group_id([m.sha256 for m in self.members])
            else:
                self._sha = sha256_file(self.path)
        return self._sha

    @staticmethod
    def group(members: list, limit_waived=False):
        return Item("files", name=members[0].name, mime=members[0].mime,
                    size=sum(m.size for m in members), members=list(members), limit_waived=limit_waived)

    def files(self) -> list:
        """The files this clip consists of: the members of a group, or the file itself."""
        return self.members if self.kind == "files" else [self] if self.kind == "file" else []

    @staticmethod
    def from_path(path: str, mime=None, sha=None):
        return Item("file", name=os.path.basename(path), mime=mime or guess_mime(path), path=path,
                    size=os.path.getsize(path), sha256=sha)

    def __str__(self):
        if self.kind == "text":
            return f"text {len(self.text)} chars"
        if self.kind == "files":
            return f"{len(self.members)} files, {self.name} first, {self.size} bytes"
        return f"{self.mime} {self.name} {self.size} bytes"


def group_id(shas) -> str:
    """
    The identity of a group of files: SHA-256 over the members' own SHA-256 hex digests, in order,
    joined by newlines. Content only, never names, because a receiver may save a member under a
    different name (`photo (1).jpg`) and must still recognise the group as the one it received when
    it reads its own clipboard back. Android's Files.groupId computes exactly the same.
    """
    return hashlib.sha256("\n".join(shas).encode("ascii")).hexdigest()


def dib_to_bmp(dib: bytes) -> bytes:
    """Prepend a BITMAPFILEHEADER so a CF_DIB blob becomes a .bmp file."""
    hdr = struct.unpack_from("<I", dib, 0)[0]
    if hdr >= 40:
        bpp = struct.unpack_from("<H", dib, 14)[0]
        compression = struct.unpack_from("<I", dib, 16)[0]
        clr_used = struct.unpack_from("<I", dib, 32)[0]
        entry = 4
    else:                                   # BITMAPCOREHEADER
        bpp = struct.unpack_from("<H", dib, 10)[0]
        compression, clr_used, entry = 0, 0, 3
    colors = clr_used if clr_used else ((1 << bpp) if bpp <= 8 else 0)
    masks = 12 if (compression == 3 and hdr == 40) else 0
    offset = 14 + hdr + masks + colors * entry
    return b"BM" + struct.pack("<IHHI", 14 + len(dib), 0, 0, offset) + dib


def clipboard_read(cfg: Cfg):
    """
    Highest-value content on the clipboard: file > image > text. None if nothing usable.
    Images that only exist in memory are written to files_dir so they can be served later.
    """
    if not _open_clipboard():
        return None
    try:
        # 1. files copied in Explorer (or any app that offers CF_HDROP). Every file of the copy
        # goes, as one clip. A folder is skipped with everything in it: walking a tree, whatever
        # its depth and however many entries it holds, is not something a clipboard copy should
        # set off.
        if user32.IsClipboardFormatAvailable(CF_HDROP):
            h = user32.GetClipboardData(CF_HDROP)
            if h:
                n = shell32.DragQueryFileW(h, 0xFFFFFFFF, None, 0)
                files = []
                for i in range(n):
                    buf = ctypes.create_unicode_buffer(32768)
                    shell32.DragQueryFileW(h, i, buf, 32768)
                    path = buf.value
                    if os.path.isfile(path):
                        files.append(Item.from_path(path))
                    else:
                        log.info("skip %s: not a file", path)
                if files:
                    # All or nothing: over the larger limit, no peer could take the whole copy, and
                    # a part of it is not what the user copied.
                    total = sum(f.size for f in files)
                    if total > cfg.max_file_any:
                        log.info("skip a copy of %d file(s): %d bytes > every limit", len(files), total)
                        return None
                    return files[0] if len(files) == 1 else Item.group(files)
        # 2. an image (screenshot tool, browser "copy image", ...)
        png = None
        if user32.IsClipboardFormatAvailable(CF_PNG):
            h = user32.GetClipboardData(CF_PNG)
            if h:
                data = _global_bytes(h)
                if data[:8] == b"\x89PNG\r\n\x1a\n":
                    png = data
        if png is None and user32.IsClipboardFormatAvailable(CF_DIB):
            h = user32.GetClipboardData(CF_DIB)
            if h:
                bmp = dib_to_bmp(_global_bytes(h))
                try:
                    png = bmp_to_png(bmp)
                except OSError as e:
                    # A DIB layout WIC does not read still travels, as the BMP it already is.
                    log.info("DIB to PNG conversion failed, sending the BMP: %s", e)
                    path = unique_path(cfg.files_dir, time.strftime("clip_%Y%m%d_%H%M%S.bmp"))
                    with open(path, "wb") as f:
                        f.write(bmp)
                    return Item.from_path(path, "image/bmp")
        if png is not None:
            path = unique_path(cfg.files_dir, time.strftime("clip_%Y%m%d_%H%M%S.png"))
            with open(path, "wb") as f:
                f.write(png)
            return Item.from_path(path, "image/png")
        # 3. text
        if user32.IsClipboardFormatAvailable(CF_UNICODETEXT):
            h = user32.GetClipboardData(CF_UNICODETEXT)
            if h:
                p = kernel32.GlobalLock(h)
                if p:
                    try:
                        return Item("text", text=ctypes.wstring_at(p).replace("\r\n", "\n"))
                    finally:
                        kernel32.GlobalUnlock(h)
        return None
    finally:
        user32.CloseClipboard()


def _clipboard_write(required: tuple, *optional: tuple) -> int:
    """Replace the clipboard with `required` and any `optional` renditions, each (format, bytes).

    Every payload is prepared before the clipboard is opened, so it is held only for the copies
    into global memory and other applications are never kept waiting on an image conversion.

    Returns the clipboard sequence number of this write, or 0 when it failed. That number is how
    the listener recognises the WM_CLIPBOARDUPDATE our own write raises, without reading the
    clipboard back. It is taken after CloseClipboard because the write is complete only then.
    """
    if not _open_clipboard():
        return 0
    try:
        user32.EmptyClipboard()
        ok = _set_clipboard_data(*required)
        for rendition in optional:
            _set_clipboard_data(*rendition)
    finally:
        user32.CloseClipboard()
    return user32.GetClipboardSequenceNumber() if ok else 0


def _set_clipboard_data(fmt: int, data: bytes) -> bool:
    """SetClipboardData from bytes. The clipboard owns the memory only on success, so a failed
    call frees it here."""
    h = _global_from_bytes(data)
    if not h:
        return False
    if user32.SetClipboardData(fmt, h):
        return True
    kernel32.GlobalFree(h)
    return False


def clipboard_set_text(text: str) -> int:
    """Put text on the clipboard; returns the write's sequence number, or 0 (see _clipboard_write)."""
    data = text.replace("\r\n", "\n").replace("\n", "\r\n")
    return _clipboard_write((CF_UNICODETEXT, (data + "\0").encode("utf-16-le")))


def clipboard_set_files(paths: list, mime: str) -> int:
    """
    Put saved files on the clipboard.  Always CF_HDROP with every path (pastes as files in
    Explorer and in apps that accept dropped files).  For a single image also "PNG" and CF_DIB so
    image-aware apps paste the picture itself; a group has no one picture to paste, and an app that
    takes only one file takes the first from CF_HDROP.  `mime` is the first file's.  Returns the
    write's sequence number, or 0 (see _clipboard_write).
    """
    # DROPFILES { pFiles=20, pt=(0,0), fNC=0, fWide=1 } + UTF-16 paths, each ending in \0, + \0
    drop = struct.pack("<IiiII", 20, 0, 0, 0, 1) + ("".join(p + "\0" for p in paths) + "\0").encode("utf-16-le")
    images = []
    path = paths[0]
    if len(paths) == 1 and mime.startswith("image/"):
        with open(path, "rb") as f:
            data = f.read()
        png = data if mime == "image/png" else None
        try:
            png, dib = png_and_dib(data, mime == "image/png")
            images.append((CF_DIB, dib))
        except OSError as e:
            log.info("image conversion skipped: %s", e)
        if png:
            images.append((CF_PNG, png))
    return _clipboard_write((CF_HDROP, drop), *images)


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

    `ignore_part` is the transfer's *own* part file. Without it finalize() asked whether
    `clip.png.part` existed, found the very file it was about to rename, decided the name was taken
    and saved as `clip (1).png`, every single time, for every received file.
    """
    os.makedirs(folder, exist_ok=True)
    base, ext = os.path.splitext(name)
    p = os.path.join(folder, name)
    i = 1
    while os.path.exists(p) or (os.path.exists(p + ".part") and p + ".part" != ignore_part):
        p = os.path.join(folder, f"{base} ({i}){ext}")
        i += 1
    return p


class FileCache:
    """
    sha256 -> local path of every file we have (received into files_dir, or copied locally).
    Lets an OFFER be answered with HAVE instead of transferring the bytes again, and serves WANTs.

    The digests are remembered between runs in %TMP%, keyed by name + size + mtime. Without that,
    every logon re-hashed the whole folder, up to keep_max_mb of reading before the clipboard
    listener was even registered. The index is a cache in the strict sense: delete it and the only
    consequence is one slow start. It lives in %TMP% and not next to the files for exactly that
    reason, and because the folder it describes is the user's, not ours to litter.
    """

    # 2: index entries carry an origin ("local" or "remote") as a fourth element, which prune needs
    # in order to delete only what we received. An older index is simply discarded and rebuilt.
    INDEX_VERSION = 2

    def __init__(self, cfg: Cfg):
        self.cfg = cfg
        self.lock = threading.Lock()
        self.by_sha = {}
        self.dir = pathlib.Path(cfg.files_dir)
        self.dir.mkdir(parents=True, exist_ok=True)
        self.partials = {}                     # maps a sha to its Partial (interrupted transfers, resumable)
        # The name each received file arrived with. The copy on disk may carry the " (1)" that kept it
        # apart from an older file, and a relay offers it on under the original.
        self.names = {}
        self.index_path = self._index_path()
        # maps a name to [sha, size, mtime_ns, origin]. `origin` is "remote" for a file this service
        # received and "local" for anything else, such as a screenshot we wrote or a file the user
        # dropped in the folder. Only prune reads it, and only to decide what it may delete.
        self.index = self._load_index()
        self._scan()

    def _index_path(self) -> pathlib.Path:
        # one index per files_dir: the same %TMP% may serve several folders over time, and an
        # index describing a different folder is worse than none
        key = hashlib.sha256(str(self.dir.resolve()).lower().encode("utf-8")).hexdigest()[:16]
        return pathlib.Path(tempfile.gettempdir()) / f"clipsync-index-{key}.json"

    def _load_index(self) -> dict:
        try:
            doc = json.loads(self.index_path.read_text(encoding="utf-8"))
            if doc.get("v") == self.INDEX_VERSION and doc.get("dir") == str(self.dir.resolve()):
                return {k: list(v) for k, v in doc.get("files", {}).items()}
        except (OSError, ValueError, TypeError):
            pass
        return {}

    def _save_index(self):
        try:
            tmp = self.index_path.with_suffix(".tmp")
            tmp.write_text(json.dumps({"v": self.INDEX_VERSION, "dir": str(self.dir.resolve()),
                                       "files": self.index}), encoding="utf-8")
            os.replace(tmp, self.index_path)
        except OSError as e:
            log.info("cannot write the digest index (%s); it will be rebuilt next time", e)

    def _scan(self):
        """One pass over files_dir: resume partials, drop orphans, digest what is new or changed."""
        fresh, hashed = {}, 0
        try:
            entries = list(os.scandir(self.dir))
        except OSError as e:
            log.warning("cannot read %s: %s", self.dir, e)
            return
        for e in entries:
            n = p = None
            try:
                n, p = e.name, e.path
                if n.endswith(".part"):
                    try:
                        pt = Partial(str(self.dir), part=p)
                        self.partials[pt.sha] = pt
                        log.info("resumable transfer found: %s", pt)
                    except Exception:
                        for q in (p, Partial.map_path(p)):
                            try:
                                os.remove(q)
                            except OSError:
                                pass
                elif n.endswith(".part.json") or n.endswith(".part.json.tmp"):
                    if not os.path.exists(p[:-5] if n.endswith(".json") else p[:-9]):
                        os.remove(p)
                elif e.is_file():
                    st = e.stat()
                    if st.st_size > self.cfg.max_file_any:
                        continue
                    known = self.index.get(n)
                    # size and mtime together: a file whose content changed but kept both is a
                    # file someone built to be mistaken for another one, and it would have to
                    # survive our own writes, which always produce a new name
                    if known and known[1] == st.st_size and known[2] == st.st_mtime_ns:
                        sha = known[0]
                    else:
                        sha = sha256_file(p)
                        hashed += 1
                    # A file we cannot place, because the index is gone or someone put it here, counts
                    # as local, so prune leaves it alone. Keeping a file too long costs disk;
                    # deleting one of the user's costs the file.
                    origin = known[3] if known and len(known) > 3 else "local"
                    fresh[n] = [sha, st.st_size, st.st_mtime_ns, origin]
                    self.by_sha[sha] = p
            except OSError:
                pass
        self.index = fresh                      # entries whose file is gone die here
        self._save_index()
        if self.by_sha:
            log.info("file cache: %d file(s) in %s (%d digested, %d from the index)",
                     len(self.by_sha), self.dir, hashed, len(self.by_sha) - hashed)

    def _remember(self, sha: str, path: str, origin: str = "local"):
        """Record a digest we already know, so the next start does not recompute it."""
        try:
            st = os.stat(path)
        except OSError:
            return
        self.index[os.path.basename(path)] = [sha, st.st_size, st.st_mtime_ns, origin]
        self._save_index()

    def put(self, sha: str, path: str, origin: str = "local"):
        """Record content we hold. `origin` says whether we received it, which is what prune asks."""
        with self.lock:
            self.by_sha[sha] = path
        if os.path.dirname(os.path.abspath(path)) == str(self.dir.resolve()):
            self._remember(sha, path, origin)

    def get(self, sha: str):
        """Path if we still have that content, else None (stale entries are dropped)."""
        with self.lock:
            p = self.by_sha.get(sha)
            if p and os.path.isfile(p):
                return p
            self.by_sha.pop(sha, None)
            return None

    def touch(self, path: str):
        """Mark a file as used just now. mtime doubles as "last used" for housekeeping."""
        try:
            os.utime(path, None)
        except OSError:
            return
        # touching is exactly the case where mtime moves without the content changing, so the
        # index has to be told, otherwise every re-use of a cached file costs a re-hash next start
        name = os.path.basename(path)
        known = self.index.get(name)
        if known:
            self._remember(known[0], path, known[3] if len(known) > 3 else "local")

    def prune(self, keep):
        """
        Drop files we *received* and have not used for keep_hours, then the oldest of them until
        the folder is under keep_max_mb.  `keep`, the paths on the clipboard right now and those of
        a group still arriving, is never removed: a group goes onto the clipboard only once its last
        member is in, and pruning an early member in the meantime would leave it incomplete.

        **Counting and deleting have deliberately different scopes.** The budget counts everything
        in files_dir, because the folder's size is the folder's size and the user's own files take
        up the same disk. Only files marked "remote" in the index, and `.part` files, are candidates
        for deletion: files_dir is also where this service writes a screenshot it is about to offer,
        and deleting those after keep_hours meant a phone asking for one got "not available any
        more" for a picture the user could still see on the clipboard.

        The consequence is that keep_max_mb can be unreachable: a folder full of the user's own
        files stays full. That is the right way round to fail.
        """
        cfg = self.cfg
        try:
            # scandir, not listdir + stat: the directory entry already carries size and mtime on
            # Windows, so this is one syscall for the whole folder instead of one per file.
            entries = []
            counted = 0
            for e in os.scandir(cfg.files_dir):
                n, p = e.name, e.path
                if n.endswith(".part.json") or n.endswith(".json.tmp"):
                    continue                                # handled with their .part
                if not e.is_file():
                    continue
                st = e.stat()
                counted += st.st_size                       # the budget sees the whole folder
                if p in keep:
                    continue
                known = self.index.get(n)
                removable = n.endswith(".part") or (known is not None and len(known) > 3
                                                    and known[3] == "remote")
                if removable:
                    entries.append((st.st_mtime, st.st_size, p))
            entries.sort()                                  # oldest first
            now = time.time()
            total = counted
            removed = 0
            for mtime, size, p in entries:
                too_old = cfg.keep_hours > 0 and now - mtime > cfg.keep_hours * 3600
                too_big = cfg.keep_max_bytes > 0 and total > cfg.keep_max_bytes
                if not (too_old or too_big):
                    continue
                try:
                    if p.endswith(".part"):
                        with self.lock:
                            pt = next((x for x in self.partials.values() if x.part == p), None)
                            if pt is not None and pt.streams > 0:
                                continue                    # still being received
                            if pt is not None:
                                del self.partials[pt.sha]
                        try:
                            os.remove(Partial.map_path(p))
                        except OSError:
                            pass
                    os.remove(p)
                    total -= size
                    removed += 1
                    self.index.pop(os.path.basename(p), None)
                    with self.lock:
                        for k, v in list(self.by_sha.items()):
                            if v == p:
                                del self.by_sha[k]
                except OSError as e:
                    log.info("prune: cannot remove %s: %s", p, e)
            if removed:
                self._save_index()
                log.info("prune: removed %d old file(s) from %s", removed, cfg.files_dir)
        except Exception as e:
            log.info("prune failed: %s", e)


# ----------------------------------------------------------------------------- sync state
class GroupRx:
    """A group of files being received: what its OFFERs said, and which members are here."""

    def __init__(self, bid: str, count: int, total: int, hdr: dict, origin):
        self.id, self.count, self.total = bid, count, total
        self.origin = origin
        self.seq = int(hdr.get("seq", 0) or 0)
        self.ts = local_ts(hdr.get("ts"), origin)     # set again with `origin`
        self.from_session = str(hdr.get("from", ""))
        self.to = [str(x) for x in (hdr.get("to") or [])]
        self.forwarded = bool(hdr.get("forwarded", False))
        self.limit_waived = bool(hdr.get("limit_waived", False))
        self.members = {}      # index: the member's OFFER header
        self.paths = {}        # index: where the member is on disk, once it is
        self.active = None     # the member being fetched now


class SyncState:
    """
    Text: CLIP frames, pushed as-is.
    Files: OFFER {name,mime,size,sha256,forwarded} -> HAVE (cached: re-used, nothing sent) | SKIP
    (too big for that link) | WANT {ranges: missing chunks}.  The bytes then move over data
    connections (HELLO role=data) opened by whichever end SecureChannel.drives_transfer() names;
    both ends can open them now, so it is the dialler unless the other end says it cannot.  The end
    that opens them pushes CHUNK frames when it holds the file and sends PULL {ranges} when it
    wants them; the accepting end answers in data_thread.  Every chunk lands in a Partial
    (positional writes + persisted chunk map), so a lost connection, a restart or an ABORT leaves a
    resumable .part behind and the next OFFER/WANT only moves what is still missing.
    ABORT {sha256} from either side stops a transfer (the local clipboard changed while it ran).
    """

    def __init__(self, cfg: Cfg, cache: FileCache):
        self.cfg = cfg
        self.cache = cache
        self.lock = threading.Lock()
        self.clients: set[SecureChannel] = set()
        # The live links, keyed by the peer's session. Keyed by session and not by address because
        # that is what makes a duplicate visible: two names can be two names for one machine, and the
        # only moment that becomes knowable is when a second handshake returns a session already held.
        self.by_peer: dict[str, SecureChannel] = {}
        # The version of the clip this node currently holds: `(wall-clock ms, session)`, compared
        # lexicographically, last writer wins. There is no hub and no monotonic sequence number, so
        # this is the only answer to "which clip is newer", and it has to be one every node
        # computes the same way. Incoming versions are normalised by the per-link clock offset
        # before being compared against it.
        self.clip_ts = 0
        self.clip_from = session_id()   # session of whoever produced the current clip
        self.clip_sha = None         # SHA-256 hex of the current clip content
        self.latest_item = None      # the Item, for catch-up and relay
        # Last 64 "ts:from:sha" keys, for dedup across any topology. The sha is part of the key
        # because two different clips can share a millisecond and a sender, and because files join
        # this set too, keyed on the OFFER's `seq`, where the digest is the whole identity.
        self.seen_set = {}
        # Echo suppression for what peers send us, 16 entries each (see _Bounded): what we wrote
        # into the local clipboard, and what we sent out. A hash in either is ours coming back and
        # must not be applied.
        self.remote_hashes = _Bounded()
        self.sent_hashes = _Bounded()
        # Our own writes to the local clipboard are recognised by sequence number, not by content:
        # the WM_CLIPBOARDUPDATE a write raises is skipped unread, while the user copying the same
        # content again is a new sequence number and goes out as a new clip. See write_clipboard.
        self.own_clip_seq = 0
        self.clip_write_lock = threading.Lock()
        self.last_copy_at = 0.0      # monotonic time of the last local copy that went out
        self.last_set_paths = ()     # files we last put on the clipboard, which prune must keep
        # Groups of files arriving, by group id, and the group each member belongs to. A group is
        # fetched one member at a time, in order, and goes onto the clipboard only once every
        # member is here (see _group_next).
        self.groups: dict[str, GroupRx] = {}
        self.member_group: dict[str, str] = {}
        self.last_announce = 0.0     # monotonic time of the last T_KEYS broadcast (rate limit)
        self.last_announced_keys = None   # (psk, since, next) of it; only exact repeats are damped
        self.aborted = {}            # maps a sha to the time every transfer of it here was called off
        self.stopped = {}            # maps (sha, peer session) to the time that peer called off what we send it
        self.pushing = set()         # shas we are currently pushing over our own data connections
        # Shas with a debounced re-ask already armed (see _schedule_reask). One timer per file at a
        # time: eight streams of one transfer can end within microseconds of each other, and one
        # WANT per ended stream is a re-ask storm that also burns the WANT_RETRIES budget in a
        # single breath.
        self.reask_pending = set()
        # Relay coordination: files we are waiting on someone else to fetch for us, and files we
        # have agreed to fetch for someone else.
        self.relay_waits = {}        # maps a sha to its RelayWait
        self.relay_accepted = {}     # maps a sha to the set of SecureChannel waiters we accepted
        self.relay_waived = set()    # shas we relay with the limits lifted, which our offers pass on
        # What each direct peer told us about *its* direct peers, so this node knows the two-hop
        # neighbourhood and can build an OFFER `to` list naming devices it has no connection to.
        # A full snapshot, replaced entirely on each T_PEERS; dropped when the sender disconnects.
        self.indirect: dict[str, list[dict]] = {}
        # Peers that said BYE {reason: idle}, by session, and that is the whole reason this is a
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
        # Key rotation state, mirroring KeyRotation.kt's cfg.keys / cfg.rotate.
        self.schedule = cfg.keys
        self.rotate = cfg.rotate
        # Which devices may use which old key (clipsync_trust). Pruned to the schedule this process
        # starts with, since a key changed in the settings window takes its list with it.
        self.trust = TrustList(clipsync_config.TRUST_PATH)
        self.trust.prune(self.schedule)
        # Held across reading the schedule, computing the next one and persisting it, by on_keys on
        # every link's thread and by check_rotation on the rotation clock. Two of them starting
        # from the same schedule would each persist a result missing the other's change, such as a
        # key accepted from a peer dropped by a rotation computed from the list before it. Taken
        # outside `lock`, and released before the announcement goes out.
        self.keys_lock = threading.Lock()

    def persist_schedule(self, sched: Schedule):
        """Persist a new key schedule to config.json and update everything that reads it.

        **Including cfg.** `cfg` is otherwise a start-up snapshot, but the three key fields are the
        ones the connection paths read on every accept and every dial, so a rotation that only wrote
        the new key to disk without updating them would leave every live connection path using a key
        the file has replaced. Android gets the same effect by reloading Config after the
        save; this is the equivalent, and the contract is written down on Cfg itself.

        Done inside the lock so nobody can observe a psk from before the swap together with an
        accepted list from after it.
        """
        try:
            save_schedule(sched, self.rotate)
            with self.lock:
                self.schedule = sched
                self.cfg.keys = sched
                self.cfg.psk = bytes.fromhex(sched.psk)
                self.cfg.psk_hex = sched.psk
        except Exception as e:
            log.warning("rotation: could not save schedule: %s", e)
            return
        # A key that has left the ring takes its list with it.
        self.trust.prune(sched)

    # -- link registry --
    #
    # The same node can be reachable two ways at once, a listed address *and* its mDNS
    # advertisement, or two listed names pointing at one machine, and both sides may dial each
    # other in the same moment. When a second connection to a known session appears, three rules decide
    # which one goes:
    #
    #   1. keep the one whose peer address is on-link, drop the other;
    #   2. if both are on-link or neither is, and the two were opened by *different* nodes, the node
    #      with the larger session closes the connection it opened;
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
    def _duplicate_loser(old: "SecureChannel", new: "SecureChannel") -> "SecureChannel":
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
            # 2. opened by different nodes: the link opened by the *larger* session goes. `initiator` is
            # true for the links this PC opened, so this picks a side, not a link we happen to own.
            #
            # The larger node's link is the one to close; performing it from whichever end notices
            # first is the same close of the same socket, both ends name the same loser, and it
            # does not depend on the larger node having both links registered yet.
            loser_is_ours = session_id() > str(new.session or "")
            return old if old.initiator == loser_is_ours else new
        # 3. same opener, two names for one machine. Keep the older: it is the one already carrying
        # traffic, and `new` is the newer by construction, having registered second.
        return new

    def register(self, ch: "SecureChannel"):
        """
        Claim the peer behind `ch`, or arbitrate against the link that already holds it.

        :return: None when `ch` is now the link for its peer, or the reason it must be closed with.
                 When the incumbent loses instead it is closed from here and `ch` takes its place.
        """
        if not ch.session:
            # HELLO requires one, and without it none of the rules above can be applied: an
            # anonymous peer cannot be recognised as a duplicate, or as this PC.
            return "no session"
        dead = None                        # a link that did not answer, see _answers
        while True:
            with self.lock:
                # A peer that has just completed a handshake is awake, whatever it said last time it
                # left. Dropped here and not on the BYE, so it also covers the peer coming back on a
                # link some *other* thread dialled.
                self.idle_peers.discard(ch.session)
                other = self.by_peer.get(ch.session)
                if other is None or other is ch:
                    self.clients.add(ch)
                    self.by_peer[ch.session] = ch
                    return None
                if dead is other or self._duplicate_loser(other, ch) is other:
                    self.clients.discard(other)
                    self.clients.add(ch)
                    self.by_peer[ch.session] = ch
                    other.superseded = True
                    break
            # Outside the lock, because the answer arrives through a thread that needs it.
            if self._answers(other):
                return "duplicate"
            # Round again rather than straight in: the peer may have been released, or taken by a
            # third link, during the wait.
            dead = other
        if dead is other:
            log.info("the %s link to %s [%s] does not answer, replacing it",
                     "outbound" if other.initiator else "inbound", other.device, short_id(other.session))
            # No goodbye: nobody is there to read it, and a send can block on a link that is gone.
            try:
                other.sock.close()
            except OSError:
                pass
            return None
        log.info("two links to %s [%s], closing the %s one", other.device,
                 short_id(other.session), "outbound" if other.initiator else "inbound")
        other.bye("duplicate")
        return None

    def _answers(self, ch: "SecureChannel") -> bool:
        """
        Does the peer at the other end of this registered link answer a PING in time?

        Only a PONG counts. Any other frame may be the last one the peer sent before it left, a BYE
        above all.
        """
        before = ch.pongs

        def ping():
            try:
                ch.send_json(T_PING, {"t1": int(time.time() * 1000)})
            except Exception:
                pass                       # no PONG will come, which is the answer

        # On its own thread, because a send blocks once a dead link's buffer is full, or behind
        # another thread that is already blocked in one.
        threading.Thread(target=ping, daemon=True, name="clipsync-probe").start()
        until = time.monotonic() + PROBE_TIMEOUT_S
        while time.monotonic() < until:
            if ch.pongs != before:
                return True
            with self.lock:
                if self.by_peer.get(ch.session) is not ch:
                    return False           # its own thread found it gone first
            time.sleep(0.02)
        return False

    def note_link(self, ch: "SecureChannel"):
        """A control link's HELLO is in, its id matching its handshake: put the device on the trust
        list of the key that handshake used, on whichever end dialled."""
        if ch.device_id == device_id():
            # Not refused, because a copied data folder is a working setup until somebody notices,
            # and the session tells the two apart everywhere it matters.
            log.warning("%s [%s] holds this PC's own identity key; was the data folder copied?",
                        ch.device, short_id(ch.session))
        self.trust.record(ch.matched_secret, ch.device_id)

    def unregister(self, ch: "SecureChannel"):
        """Conditional on still being the registered link: a replacement may already have taken it."""
        with self.lock:
            # Only the link that holds the peer counts. A data connection ends here after every
            # transfer, and so does a link that lost a duplicate race, while the peer is still
            # connected; taking either for the peer leaving would drop its roster and walk away
            # from a relay that is still there.
            held = bool(ch.session) and self.by_peer.get(ch.session) is ch
            self.clients.discard(ch)
            if held:
                del self.by_peer[ch.session]
                # Drop what this peer told us about its peers: the roster is a snapshot of one
                # node's direct links, so with that node gone there is nothing left to vouch for it.
                self.indirect.pop(ch.session, None)
        if held:
            # The remaining peers need to know this one is gone, or their own `to` lists go on
            # naming a device they cannot reach through us.
            broadcast_peers(self)
            # If a relay we were waiting on disconnected, walk to the next candidate rather than
            # falling back to the origin; see _ask_relay.
            for rw in list(self.relay_waits.values()):
                if ch.session == self._current_relay_for(rw) and self._advance(rw, ch.session):
                    self._ask_relay(rw)
            # A file we relay from this peer with no stream running has nothing left to end it.
            # The re-ask finds the origin gone and gives up, which tells our waiters.
            for sha, pt in list(self.cache.partials.items()):
                if pt.origin is ch and not pt.finalized and pt.streams == 0 \
                        and sha in self.relay_accepted:
                    self._schedule_reask(pt)
        elif ch.superseded:
            # The peer stays, on the link that displaced this one, but the relay dropped our wait
            # with this link and stopped what it sent over it. A wait already fetching through it
            # has no clock and nobody left to say no, so it asks the same relay again. Only a wait
            # fetched over this very link: one carried by the link that won the race is still
            # running, and asking again would displace it.
            for rw in list(self.relay_waits.values()):
                pt = self.cache.partials.get(rw.sha256)
                if ch.session == self._current_relay_for(rw) and rw.fetching \
                        and pt is not None and pt.origin is ch:
                    self._ask_relay(rw)
        # Remove this channel from relay-accepted waiter sets, and a set it leaves empty with it: a
        # sha in relay_accepted is what sends serve_pull down the streaming path.
        with self.lock:
            for sha, waiters in list(self.relay_accepted.items()):
                waiters.discard(ch)
                if not waiters:
                    del self.relay_accepted[sha]
            self.relay_waived &= set(self.relay_accepted)

    def holds(self, node: str) -> bool:
        """Is some link to that node still up?  Dial-time duplicate suppression asks this."""
        with self.lock:
            return node in self.by_peer

    def note_bye(self, ch: "SecureChannel", reason):
        """Record an idle goodbye against the peer, whichever link it arrived on.

        Called from both ends of every control connection, the accepting one as well as the
        dialling one, because that is the whole point of keeping it by session: the link that hears
        the goodbye is often not the link that would otherwise redial.
        """
        if reason == BYE_IDLE and ch.session:
            with self.lock:
                self.idle_peers.add(ch.session)

    def is_idle(self, node: str) -> bool:
        with self.lock:
            return node in self.idle_peers

    def not_idle(self, node: str):
        """A dial that failed outright: whatever it is, it is not merely asleep."""
        if node:
            with self.lock:
                self.idle_peers.discard(node)

    def known_peer_sessions(self) -> set:
        """Direct peers ∪ the peers they reported.  The full `to` set for OFFER and CLIP.

        Naming a device this node cannot reach is the point: it tells whoever *can* reach it that
        the originator meant it to have the content, which is what lets a receiver two hops away
        compute a sound relay decision instead of one based on the forwarder's own client list.
        """
        with self.lock:
            result = {c.session for c in self.clients if c.session}
            for entries in self.indirect.values():
                for entry in entries:
                    pid = entry.get("session")
                    if pid:
                        result.add(pid)
        return result

    def online(self) -> int:
        with self.lock:
            return len(self.clients)

    # -- abort helpers --
    def is_aborted(self, sha: str) -> bool:
        with self.lock:
            return sha in self.aborted

    def is_stopped(self, sha: str, peer) -> bool:
        """Whether to stop sending `sha` to `peer`: every transfer of it here was called off, or
        that peer called off its own."""
        with self.lock:
            return sha in self.aborted or (sha, peer or "") in self.stopped

    @staticmethod
    def _stamp(table: dict, key):
        """Note `key` in `table` at the current time; caller holds the lock. An entry only has to
        outlive the transfer it ends, so the ones over an hour old are dropped on the way."""
        now = time.time()
        for k in [k for k, v in table.items() if now - v >= 3600]:
            del table[k]
        table[key] = now

    def abort(self, sha: str, reason: str, notify=None, keep=True, ended: str = "failed"):
        """Stop every transfer of `sha`: pull loops exit, an inbound Partial is kept for resume.
        Only for what this device decides, or for the peer it fetches `sha` from calling that
        fetch off (see on_abort). `ended` is what our relay waiters are told (see _relay_failed),
        and the paths that see the abort mark leave the telling to this one."""
        with self.lock:
            self._stamp(self.aborted, sha)
            targets = list(notify) if notify else []
        pt = self.cache.partials.get(sha)
        if pt is not None:
            if keep:
                pt.keep()
            else:
                pt.discard()
                self.cache.partials.pop(sha, None)
        for c in targets:
            try:
                c.send_json(T_ABORT, {"sha256": sha, "reason": reason})
            except Exception:
                pass
        log.info("transfer %s aborted: %s", sha[:12], reason)
        self._relay_failed(sha, ended)

    def _relay_failed(self, sha: str, ended: str = "failed"):
        """Our own fetch of `sha` ended without the file and nothing here will try again, so tell
        every waiter that asked us to relay it. A waiter that has our OFFER keeps its wait open
        until the file is here, and without this it would wait on us until our link dropped.

        `ended` is how the fetch ended, and the waiter acts on it. "aborted" means the source we
        fetch from called the file off, which ends the waiter's wait as well, since its origin
        would only serve a file that has been superseded. "failed" is every other ending (the
        transport, the hash, this device superseding the file, the re-ask giving up), after
        which the waiter walks on and in the end fetches from the origin itself."""
        with self.lock:
            waiters = self.relay_accepted.pop(sha, None) or ()
            self.relay_waived.discard(sha)
            targets = [c for c in waiters if c in self.clients]
        for c in targets:
            try:
                c.send_json(T_RELAY_NO, {"sha256": sha, "reason": ended})
                log.info("relay: told %s that %s %s here", c.device, sha[:12], ended)
            except Exception:
                pass

    def on_abort(self, sha: str, reason: str, ch: "SecureChannel"):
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
        with self.lock:
            self._stamp(self.stopped, (sha, ch.session or ""))
            waiters = self.relay_accepted.get(sha)
            if waiters is not None:
                waiters -= {c for c in waiters if same_peer(c, ch)}
                if not waiters:
                    del self.relay_accepted[sha]
                    self.relay_waived.discard(sha)
        rw = self.relay_waits.get(sha)
        if rw is not None:
            if same_peer(rw.origin, ch):
                self._end_relay_wait(rw, f"{ch.device}: {reason}")
                return
            # A relay speaks for its own leg only: what it carries stops on its own, and whether the
            # file still exists is what its RELAY_NO says, so the walk keeps its way to the next
            # source and in the end to the origin. A relay that already handed the file on has no
            # RELAY_NO left to send, so the start clock runs again and moves the walk on if none comes.
            log.info("%s stopped passing on %s: %s", ch.device, sha[:12], reason)
            with self.lock:
                rearm = bool(ch.session) and ch.session == self._current_relay_for(rw) and rw.fetching
                if rearm:
                    rw.fetching = False
            if rearm:
                self._arm_relay_timeout(rw, ch.session, RELAY_START_TIMEOUT_S)
            return
        pt = self.cache.partials.get(sha)
        if pt is None or pt.finalized or pt.complete() or not same_peer(pt.origin, ch):
            log.info("%s stopped %s: %s", ch.device, sha[:12], reason)
            return
        self.abort(sha, f"{ch.device}: {reason}", ended="aborted")

    def _end_relay_wait(self, rw: RelayWait, reason: str):
        """The file a relay wait is for was called off at its origin: end the wait for good, with
        no walk on and no fallback, and stop whatever part of it is already arriving."""
        with self.lock:
            if self.relay_waits.get(rw.sha256) is not rw:
                return
            del self.relay_waits[rw.sha256]
            # Marked in the same step, so a walk already under way on another thread finds the
            # mark when it runs out and does not fall back to the origin.
            self._stamp(self.aborted, rw.sha256)
        self.abort(rw.sha256, reason, ended="aborted")

    def clear_abort(self, sha: str, peer=None):
        """A fresh start for `sha`. A WANT from `peer` also takes back what that peer called off."""
        with self.lock:
            self.aborted.pop(sha, None)
            if peer is not None:
                self.stopped.pop((sha, peer or ""), None)

    # -- frames --
    def header(self, item: Item, *, forwarded: bool = False, from_session: str = "",
               seq: int = 0, ts: int = 0, to=None, group: Item = None, index: int = 0,
               limit_waived: bool = False) -> dict:
        """An OFFER header.

        `forwarded` is what caps a file at one hop, exactly as it does for text: a node that
        receives an OFFER already marked forwarded passes it to nobody. Without it a file reaching
        a node with two other peers is re-offered by each of them in turn, and in a triangle it
        comes back to where it started, where, the digest being unknown by then, it is applied to
        the clipboard and offered onwards again.

        `seq` and `from` together with the digest are also the seen-set key, so a forwarded copy of
        a file keeps the *originator's* identity rather than acquiring ours. `ts` is the version,
        which a forwarder or relay passes in already in its own clock; an originator passes none,
        and the version is then its `seq`.
        """
        seq = seq or int(time.time() * 1000)
        hdr = {"seq": seq, "ts": ts or seq, "name": item.name, "mime": item.mime,
               "size": item.size, "sha256": item.sha256, "forwarded": forwarded,
               "from": from_session or session_id(),
               "to": list(self.known_peer_sessions()) if to is None else list(to)}
        if group is not None:
            # A member of a group: which group, where in it, and the group's total, so the receiver
            # can refuse the whole group on its first OFFER rather than part of the way through.
            hdr.update({"bundle": group.sha256, "index": index, "count": len(group.members),
                        "total": group.size})
        if limit_waived:
            hdr["limit_waived"] = True
        return hdr

    def keep_paths(self) -> set:
        """What prune must not touch: the files on the clipboard, and every member already in of a
        group still arriving."""
        with self.lock:
            keep = set(self.last_set_paths)
            for g in self.groups.values():
                keep.update(g.paths.values())
        return keep

    def announce(self, item: Item, targets, *, ts=0, from_session="", forwarded=False, extra_to=None,
                 seq=0):
        """Push text, or offer a file or a group.

        `ts` is the version in this node's clock, which a forwarder passes in; without it text goes
        at the current clip's version and a file at its `seq`, as an originator's does."""
        all_sessions = self.known_peer_sessions()
        if extra_to:
            all_sessions |= extra_to
        for c in targets:
            try:
                if item.kind == "text":
                    c.send_json(T_CLIP, {
                        "ts": ts or self.clip_ts,
                        "from": from_session or self.clip_from,
                        "to": list(all_sessions),
                        "forwarded": forwarded,
                        "mime": "text/plain",
                        "sha256": item.sha256,
                        "data": item.text,
                    })
                elif item.size > c.limit and not item.limit_waived and self.relay_route(c, item.size) is None:
                    log.info("not offering %s to %s: %d bytes > %d (%s link), and no relay can take it",
                             item.name, c.device, item.size, c.limit, "lan" if c.lan else "internet")
                elif item.kind == "files":
                    # Every member at once, under one seq: the receiver fetches them in order
                    # itself, so the offers only have to tell it what the group holds.
                    group_seq = seq or int(time.time() * 1000)
                    for i, m in enumerate(item.members):
                        c.send_json(T_OFFER, self.header(m, forwarded=forwarded, from_session=from_session,
                                                         seq=group_seq, ts=ts, to=all_sessions, group=item,
                                                         index=i, limit_waived=item.limit_waived))
                    log.info("offered %s to %s%s", item, c.device, " (forwarded)" if forwarded else "")
                else:
                    c.send_json(T_OFFER, self.header(item, forwarded=forwarded, from_session=from_session,
                                                     seq=seq, ts=ts, to=all_sessions,
                                                     limit_waived=item.limit_waived))
                    log.info("offered %s to %s%s", item.name, c.device,
                             " (forwarded)" if forwarded else "")
            except Exception as e:
                log.warning("send to %s failed: %s", c.device, e)

    def catch_up(self, ch: SecureChannel, peer_clip_ts: int, peer_clip_sha: str):
        """Send our clip if it is newer than the peer's.

        There is no hub: each side states its `(version, sha256)` in HELLO and the one holding the
        newer content sends it. Both evaluate independently, only the newer one acts, and no request
        frame is needed, so catching a device back up does not depend on any one particular machine
        having been awake.
        """
        with self.lock:
            item = self.latest_item
            ts, from_session, sha = self.clip_ts, self.clip_from, self.clip_sha
        # Files take part too, same as Android's catchUp(). announce() sends them as an OFFER, and
        # a peer that already has the bytes answers HAVE, so the cost of offering something it
        # does not need is one frame, while *not* offering would leave a device that went offline
        # before the transfer finished unable to get the file without a fresh copy.
        if item is None:
            return
        # Same content, so there is nothing to send.
        if peer_clip_sha and peer_clip_sha == sha:
            return
        # Version comparison: (ts, from) lexicographic.  HELLO does not carry clip_from,
        # so ch.session is an approximation, which is wrong when the peer's clip was originated by a
        # third node.  The sha check above handles the common case; this guard is a tiebreak.
        if peer_clip_ts > 0 and (ts, from_session) <= (peer_clip_ts, ch.session or ""):
            return
        # At the clip's own version, so a file is not passed off as newer than it is.
        self.announce(item, [ch], ts=ts)

    # -- local clipboard changed --
    def write_clipboard(self, setter, *args) -> bool:
        """Write the local clipboard with a clipboard_set_* function and remember the write.

        The lock spans the write and the bookkeeping because the update the write raises can reach
        clipboard_worker before the setter has returned; is_own_write waits for it instead of
        mistaking our write for a copy.
        """
        with self.clip_write_lock:
            written = setter(*args)
            if written:
                self.own_clip_seq = written
        return bool(written)

    def is_own_write(self) -> bool:
        """Does the clipboard still hold what write_clipboard last put there?"""
        with self.clip_write_lock:
            return user32.GetClipboardSequenceNumber() == self.own_clip_seq

    def on_local_change(self, item: Item):
        """The user copied something: it becomes the newest clip and goes to every peer.

        Even when it is content we sent or received before. Only a copy reaches here (our own
        writes are filtered by sequence number in clipboard_worker), so a repeat is the user asking
        for it again, typically because a peer that was asleep never got it. The one exception is
        the Windows screenshot tool's double write, see REPEAT_COPY_WINDOW_S.
        """
        if item.kind == "text" and (not item.text or len(item.text.encode("utf-8")) > self.cfg.max_bytes):
            return
        h = item.sha256
        now = time.monotonic()
        with self.lock:
            if h == self.clip_sha and now - self.last_copy_at < REPEAT_COPY_WINDOW_S:
                return                               # the screenshot tool's second write
            self.last_copy_at = now
            previous = self.latest_item
            self.sent_hashes.add(h)
            for m in item.files():
                self.sent_hashes.add(m.sha256)
            self.latest_item = item
            # Files are versioned exactly like text, so HELLO states what this node really holds
            # and catch_up can tell a peer that missed a file apart from one that has it.
            self.clip_ts = int(time.time() * 1000)
            self.clip_from = session_id()
            self.clip_sha = h
            targets = list(self.clients)
            # A copy here outranks any group still arriving, which would otherwise land on the
            # clipboard over it once its last member came in.
            self.groups.clear()
            self.member_group.clear()
        # a newer clip supersedes whatever is still in flight, in either direction
        mine = {m.sha256 for m in item.files()}
        if previous is not None:
            for m in previous.files():
                if m.sha256 not in mine:
                    self.abort(m.sha256, "superseded by a newer clip on the PC", notify=targets)
        for sha, pt in list(self.cache.partials.items()):
            if pt.streams > 0 and sha not in mine:
                self.abort(sha, "superseded by a newer clip on the PC", notify=[pt.origin] if pt.origin else None)
        for m in item.files():
            # "local": this is a file the user copied here, or a screenshot we just wrote. prune
            # must not delete it out from under a peer that is about to ask for it.
            self.cache.put(m.sha256, m.path, origin="local")
            self.clear_abort(m.sha256)
        log.info("sent local clip to remote (%s)", item)
        self.announce(item, targets)

    # -- a peer offers a file --
    def on_offer(self, hdr: dict, origin: SecureChannel):
        if hdr.get("bundle"):
            self._on_group_offer(hdr, origin)
            return
        sha = str(hdr.get("sha256", ""))
        name = safe_name(str(hdr.get("name", "clip")))
        size = int(hdr.get("size", -1))
        # `forwarded` is read off the header by Partial and carried to _apply_remote, which is where
        # the forwarding decision is finally made, by then the bytes have arrived, possibly minutes
        # and one restart later, so it cannot be decided here.
        #
        # Files go through the same seen-set as text, keyed on the OFFER's `seq` where text uses its
        # `ts`. Without it a file has no dedup at all: a peer that reconnects and re-offers
        # something it sent an hour ago is indistinguishable from a peer offering it for the first
        # time, and in a three-node network the same file circulates until something else is
        # copied. Hitting the set means we have already decided about this exact file from this
        # exact sender, so answer HAVE if we have it, and otherwise say nothing.
        #
        # The relay we asked is the exception: its OFFER carries the originator's seq and from, so it
        # has the very key the originator's OFFER put in the set, and is the answer we are waiting for.
        rw = self.relay_waits.get(sha)
        from_relay = rw is not None and bool(origin.session) and origin.session == self._current_relay_for(rw)
        seen_key = "%s:%s:%s" % (int(hdr.get("seq", 0) or 0), str(hdr.get("from", "")), sha)
        with self.lock:
            seen = seen_key in self.seen_set and not from_relay
            if not seen:
                self.seen_set[seen_key] = int(hdr.get("seq", 0) or 0)
                while len(self.seen_set) > 64:
                    self.seen_set.pop(next(iter(self.seen_set)))
            echo = sha in self.sent_hashes or sha in self.remote_hashes
        if seen:
            if self.cache.get(sha) is not None:
                origin.send_json(T_HAVE, {"sha256": sha})
            log.info("offer from %s: %s already seen, ignored", origin.device, name)
            return
        if echo:
            origin.send_json(T_HAVE, {"sha256": sha})
            return
        path = self.cache.get(sha)
        if path is not None:
            # HAVE and a touch, and nothing else: an OFFER for content we already hold on disk is
            # not evidence the user just copied it, so it must not be applied to the clipboard;
            # otherwise a reconnecting phone re-offering an old file would silently replace whatever
            # is on the clipboard right now and get that copy broadcast back out.
            origin.send_json(T_HAVE, {"sha256": sha})
            log.info("offer from %s: %s already cached as %s", origin.device, name, path)
            self.cache.touch(path)
            return
        waived = bool(hdr.get("limit_waived", False))
        if size < 0:
            origin.send_json(T_SKIP, {"sha256": sha, "reason": "no size"})
            return
        if size > origin.limit and waived:
            log.info("offer from %s: %s (%d bytes) is over the %s limit, which its sender lifted for it",
                     origin.device, name, size, "lan" if origin.lan else "internet")
        # A single file from this device replaces any group it was still giving us.
        self._drop_groups(origin)

        # --- Relay election ---
        # A file offered to N peers is otherwise uploaded N times, and the origin is often the
        # phone, on the link that can least afford it. Receivers coordinate and the sender does not:
        # the OFFER says who it went to, and each receiver picks the single highest-priority node in
        # `(to ∩ my LAN peers) ∪ {me} ∪ {origin if on my LAN}`, each only if its links take the file
        # (see _build_candidate_list). Us or the origin means WANT as usual; anyone else means ask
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
            pt = self.cache.partials.get(sha)
            if again and pt is not None and pt.streams > 0:
                log.info("offer from relay %s: %s, already on its way", short_id(origin.session), name)
                return
            # Offered again with nothing arriving: a relay that drives the link puts off a WANT
            # for a file it is still receiving, and offers it again once it has it.
            log.info("offer from relay %s: %s, want directly", short_id(origin.session), name)
            self._want_from_peer(hdr, origin)
            return
        self._fetch(hdr, origin, size, waived)

    def _fetch(self, hdr: dict, origin: SecureChannel, size: int, waived: bool):
        """
        Get one offered file: from the origin, or through the relay the election names. `size` is
        what the limits are checked against, the group's total for a file of a group.

        A file over this link's limit is not refused outright when a LAN peer could fetch it for us
        over links that take it; the walk then ends in a SKIP to the origin instead of a WANT, since
        we may not fetch it ourselves. Every way a relay can fail (declining, timing out, its link
        dropping, or reporting that its own fetch failed) moves the walk on, so a stale view of who
        reaches whom costs time, never the file.
        """
        sha = str(hdr.get("sha256", ""))
        name = safe_name(str(hdr.get("name", "clip")))
        if sha in self.relay_waits:
            return                              # a relay is already being asked for it
        direct = waived or size <= origin.limit
        offer_from = str(hdr.get("from", ""))
        to_list = hdr.get("to") or []
        if to_list and offer_from:
            candidates = self._build_candidate_list(offer_from, origin, set(str(x) for x in to_list),
                                                    size, waived)
            if candidates and candidates[0] != session_id() and candidates[0] != offer_from:
                # A fresh offer takes back an earlier calling off, which would otherwise stop the
                # walk from ever falling back to the origin.
                self.clear_abort(sha)
                wait = RelayWait(sha, hdr, origin, candidates, size, waived, direct)
                self.relay_waits[sha] = wait
                self._ask_relay(wait)
                return
        if not direct:
            self._skip_over_limit(origin, sha, name, size)
            return
        self._want_from_peer(hdr, origin)

    def _skip_over_limit(self, origin: SecureChannel, sha: str, name: str, size: int):
        origin.send_json(T_SKIP, {"sha256": sha, "reason": f"{size} bytes > {origin.limit} ({'lan' if origin.lan else 'internet'} link)"})
        log.info("offer from %s: %s (%d bytes) skipped, over the %s limit and no relay can take it",
                 origin.device, name, size, "lan" if origin.lan else "internet")
        self._relay_failed(sha)

    # -- a peer offers a group of files --
    def _on_group_offer(self, hdr: dict, origin: SecureChannel):
        """
        One member of a group. The group is decided on as a whole: its total against this link's
        limit, unless its originator lifted the limit; its identity against what this node already
        holds. Members are then fetched one at a time, in order, so a group moves through the same
        single transfer per peer that one file does, and goes onto the clipboard when the last is in.

        Each member goes through the same relay election as a single file. A relay offers the
        member it fetched as a single file, and `_member_done` files it into its group by digest.
        """
        sha = str(hdr.get("sha256", ""))
        bid = str(hdr.get("bundle", ""))
        try:
            index, count, total = int(hdr.get("index", -1)), int(hdr.get("count", 0)), int(hdr.get("total", -1))
        except (TypeError, ValueError):
            index, count, total = -1, 0, -1
        if not sha or count < 1 or not 0 <= index < count or total < 0:
            origin.send_json(T_SKIP, {"sha256": sha, "reason": "malformed group offer"})
            return
        waived = bool(hdr.get("limit_waived", False))
        with self.lock:
            # Already on our clipboard, or our own coming back: nothing to fetch, and the
            # clipboard must not be written again.
            known = bid == self.clip_sha or bid in self.sent_hashes or bid in self.remote_hashes
        if known:
            origin.send_json(T_HAVE, {"sha256": sha})
            return
        if total > origin.limit and not waived and not self._build_candidate_list(
                str(hdr.get("from", "")), origin, set(str(x) for x in (hdr.get("to") or [])), total, False):
            origin.send_json(T_SKIP, {"sha256": sha, "reason": f"group of {total} bytes > {origin.limit} ({'lan' if origin.lan else 'internet'} link)"})
            if index == 0:
                log.info("group from %s: %d files, %d bytes, skipped, over the %s limit and no relay can"
                         " take it", origin.device, count, total, "lan" if origin.lan else "internet")
            return
        with self.lock:
            g = self.groups.get(bid)
            if g is None:
                # A new group from this device replaces anything it was still giving us.
                for other_id in [k for k, v in self.groups.items() if v.origin is origin]:
                    self._forget_group_locked(other_id)
                g = GroupRx(bid, count, total, hdr, origin)
                self.groups[bid] = g
                if total > origin.limit:
                    log.info("group from %s: %d files, %d bytes, over the %s limit, %s", origin.device,
                             count, total, "lan" if origin.lan else "internet",
                             "which its sender lifted" if waived else "so through a relay")
            elif g.origin not in self.clients:
                g.origin = origin               # the same group again, over a link that is still up
                g.ts = local_ts(hdr.get("ts"), origin)
            g.members[index] = hdr
            self.member_group[sha] = bid
            reoffer = sha == g.active
        path = self.cache.get(sha)
        if path is not None:
            self.cache.touch(path)
            with self.lock:
                g.paths[index] = path
            origin.send_json(T_HAVE, {"sha256": sha})
        self._group_next(g, again=reoffer)

    def _group_next(self, g: "GroupRx", again: bool = False):
        """Fetch the next member of `g` that is not here yet, or apply the group when none is left.

        `again` is a member being offered a second time while it is the one being fetched, after a
        reconnect or a catch-up: it is asked for again, which resumes it from its partial file.
        """
        with self.lock:
            if self.groups.get(g.id) is not g:
                return                          # superseded or already applied
            if len(g.paths) == g.count:
                del self.groups[g.id]
                for m in g.members.values():
                    self.member_group.pop(str(m.get("sha256", "")), None)
                complete = True
            else:
                complete = False
                if g.active is not None and not again:
                    return
                waiting = sorted(i for i in g.members if i not in g.paths)
                if not waiting:
                    return                      # the next member has not been offered yet
                hdr = g.members[waiting[0]]
                g.active = str(hdr.get("sha256", ""))
                origin = g.origin
        if complete:
            self._apply_group(g)
            return
        self._fetch(hdr, origin, g.total, g.limit_waived)

    def _member_done(self, sha: str, path: str) -> bool:
        """A file finished arriving. True when it is a member of a group, which then moves on."""
        with self.lock:
            bid = self.member_group.get(sha)
            g = self.groups.get(bid) if bid else None
            if g is None:
                return False
            for i, m in g.members.items():
                if str(m.get("sha256", "")) == sha:
                    g.paths[i] = path
            if g.active == sha:
                g.active = None
        self._group_next(g)
        return True

    def _forget_group_locked(self, bid: str):
        g = self.groups.pop(bid, None)
        if g is not None:
            for m in g.members.values():
                self.member_group.pop(str(m.get("sha256", "")), None)

    def _drop_groups(self, origin: SecureChannel):
        with self.lock:
            for bid in [k for k, v in self.groups.items() if v.origin is origin]:
                self._forget_group_locked(bid)

    def _apply_group(self, g: "GroupRx"):
        """Every member of a group is here: put them all on the clipboard, and forward the group
        where a single file would go."""
        members = []
        for i in range(g.count):
            hdr = g.members[i]
            members.append(Item.from_path(g.paths[i], str(hdr.get("mime") or guess_mime(g.paths[i])),
                                          str(hdr.get("sha256", ""))))
        item = Item.group(members, limit_waived=g.limit_waived)
        item._sha = g.id                        # the originator's id, which every node keys on
        origin = g.origin
        author = g.from_session or (origin.session or "")
        with self.lock:
            if g.id in self.sent_hashes or g.id in self.remote_hashes:
                return
            # Compared as a single file is (see _apply_remote).
            stale = g.ts > 0 and not self._newer_locked(g.ts, author)
            if not stale:
                self.remote_hashes.add(g.id)
                for m in members:
                    self.remote_hashes.add(m.sha256)
                self.latest_item = item
                if g.ts > 0:
                    self.clip_ts = g.ts
                    self.clip_from = author
                self.clip_sha = g.id
                others = [c for c in self.clients if c is not origin]
                self.last_set_paths = tuple(m.path for m in members)
        if stale:
            log.info("remote(%s) clip %s is older than the current clip; kept, not applied",
                     origin.device, item)
            return
        log.info("applied remote(%s) clip locally (%s%s)", origin.device, item,
                 ", forwarded" if g.forwarded else "")
        if not self.write_clipboard(clipboard_set_files, [m.path for m in members], members[0].mime):
            log.warning("failed to set clipboard")
        self.cache.prune(self.keep_paths())
        if g.forwarded or not others:
            return
        to_set = set(g.to)
        to_set.add(author)
        to_set.add(session_id())
        targets = [c for c in others if c.session and c.session not in to_set]
        if targets:
            self.announce(item, targets, forwarded=True, from_session=g.from_session or session_id(),
                          seq=g.seq, ts=g.ts, extra_to=to_set)

    def _want_from_peer(self, hdr: dict, origin: SecureChannel):
        """The common WANT path: prepare a Partial, send WANT (extracted for relay fallback)."""
        sha = str(hdr.get("sha256", ""))
        name = safe_name(str(hdr.get("name", "clip")))
        size = int(hdr.get("size", -1))
        # a new offer from this device supersedes anything it was still sending us
        for other, pt in list(self.cache.partials.items()):
            if other != sha and pt.origin is origin and pt.streams > 0:
                self.abort(other, f"{origin.device} offered something newer", notify=[origin])
        self.clear_abort(sha)
        pt = self.cache.partials.get(sha)
        if pt is None or pt.finalized:
            try:
                pt = Partial(self.cfg.files_dir, hdr=hdr)
            except OSError as e:
                # A read-only files_dir, a full disk, a name the filesystem will not take. Letting
                # this propagate closed the *control* connection, so the peer saw a link failure and
                # reconnected into the same wall, with nothing anywhere saying why. SKIP is the
                # frame that means "not this file", and it leaves the link up.
                log.warning("cannot open a file for %s: %s", name, e)
                origin.send_json(T_SKIP, {"sha256": sha, "reason": "cannot open a file for it"})
                self._relay_failed(sha)
                return
            self.cache.partials[sha] = pt
        pt.origin = origin
        pt.ts = local_ts(hdr.get("ts"), origin)
        pt.retries = 0
        missing = pt.missing()
        if not missing:
            self._finalize(pt, origin)
            origin.send_json(T_HAVE, {"sha256": sha})
            log.info("offer from %s: %s already complete on disk", origin.device, name)
            return
        origin.send_json(T_WANT, {"sha256": sha, "ranges": missing})
        log.info("offer from %s: %s (%d bytes), want %s", origin.device, name, size,
                 "all" if len(pt.have) == 0 else f"{sum(b - a for a, b in missing)}/{pt.n} chunks (resume)")
        # Only one end opens the data connections. When it is this one, the WANT above is not the
        # whole of our part: nothing else will happen until we go and pull the bytes.
        if origin.drives_transfer():
            self.start_pull(origin, pt, missing)

    # -- a peer wants a file we offered (or that we have): whoever drives the link moves the bytes --
    def on_want(self, hdr: dict, origin: SecureChannel):
        sha = str(hdr.get("sha256", ""))
        path = self.cache.get(sha)
        if path is None:
            # Streaming relay: a file we accepted to relay is still arriving, so it is in `partials`
            # and by definition not in the cache, but we can forward it chunk by chunk as it lands,
            # which is what serve_relay_pull does. An ABORT here on the control connection would
            # end that before the data connection got the chance, degrading the relay to
            # store-and-forward and doubling the end-to-end time for every relayed file.
            pt = self.cache.partials.get(sha)
            if not (pt is not None and sha in self.relay_accepted):
                log.warning("%s wants %s but it is not in the cache any more", origin.device, sha[:12])
                origin.send_json(T_ABORT, {"sha256": sha, "reason": "not available any more"})
                return
        self.clear_abort(sha, origin.session or "")
        if not origin.drives_transfer():
            # The other end opens the streams on this link: it will PULL, and serve_pull answers.
            log.info("%s wants %s: waiting for its data connections", origin.device, sha[:12])
            return
        if path is None:
            # We drive, but the bytes are not all here yet. There is nothing to push; the waiter
            # will be offered the file again by offer_to_waiters when it completes.
            log.info("%s wants %s: still receiving it ourselves", origin.device, sha[:12])
            return
        ranges = hdr.get("ranges") or [[0, nchunks(os.path.getsize(path))]]
        self.start_push(origin, sha, path, ranges)

    # -- data connection: phone pushes chunks of an inbound file --
    def on_push_open(self, sha: str, ch: SecureChannel):
        """This data connection has shown itself to be a pusher: count it in, and hand back the
        Partial it feeds.  Called from the first CHUNK, never at open, because until a frame arrives
        a pusher and a relay waiter's puller are indistinguishable (see data_thread)."""
        pt = self.cache.partials.get(sha)
        if pt is None or pt.finalized:
            raise ConnectionError(f"no transfer in progress for {sha[:12]}")
        with pt.lock:
            pt.streams += 1
        return pt

    @staticmethod
    def on_chunk(pt: Partial, f, payload: bytes):
        (idx,) = struct.unpack(">I", payload[:4])
        pt.write(f, idx, payload[4:])

    def on_push_close(self, pt: Partial, ch: SecureChannel, clean: bool):
        """A push stream ended (END frame or connection loss).  Finalize when complete, re-ask otherwise."""
        with pt.lock:
            pt.streams -= 1
            last = pt.streams == 0
        if pt.finalized:
            return
        if pt.complete():
            self._finalize(pt, ch)
        elif last and not self.is_aborted(pt.sha):
            pt.keep()
            self._schedule_reask(pt)

    def on_stream_gone(self, sha: str, ch: SecureChannel):
        """A data connection we accepted closed without ever having been counted as a push stream.

        Counting a push stream at its first CHUNK rather than at open is right, because until a frame
        arrives, a pusher and a relay waiter's puller are indistinguishable, and counting a puller
        as a pusher let an unrelated connection decide when "the last push stream is out". But it
        left a hole: a connection that opens *to push* and dies before its first byte is counted by
        nobody, so `on_push_close` never runs and the one thing that restarts a stalled transfer,
        the debounced WANT, is never armed. With all eight streams failing before their first byte
        (a peer whose storage read fails, a link that drops the moment it is used) the transfer then
        waited for the peer's next OFFER, which may be a reconnect or a catch-up away.

        Deliberately *not* a stream for counting purposes: this connection pushed nothing, and
        counting it in `pt.streams` would be exactly what the late counting is designed to avoid. It
        only arms the same debounced re-ask, which re-checks everything before it sends anything.

        The caller filters out connections that identified themselves as pullers (a PULL arrived),
        so what reaches here is "pushed nothing and never said it was pulling". A connection that
        died before saying anything at all is ambiguous by construction; re-asking is the safe way
        to resolve it, because a stray WANT to a peer that drives the transfer costs one log line
        and nothing else, while not asking costs the transfer.
        """
        pt = self.cache.partials.get(sha)
        if pt is None or pt.finalized or self.is_aborted(sha):
            return
        # Only where WANT is our lever at all: when the peer drives, it opens the data connections
        # and a WANT asks it to do what it is already doing. When *we* drive there is no stall to
        # clear either, since _pull_transfer retries its own stripes.
        origin = pt.origin
        if origin is None or origin.drives_transfer():
            return
        with pt.lock:
            busy = pt.streams > 0
        if busy or pt.complete():
            return
        log.info("%s opened a data connection for %s and closed it before the first chunk; re-asking",
                 ch.device, sha[:12])
        pt.keep()
        self._schedule_reask(pt)

    def _schedule_reask(self, pt: Partial):
        """Arm the debounced re-ask for `pt`, at most one timer per file.

        The debounce gives the peer a moment to open its remaining streams before we re-ask, so the
        ordinary "one stripe finished early" case never produces a WANT at all. The one-timer rule
        is what keeps eight streams ending together, or failing together before their first byte,
        from turning into eight WANTs.

        daemon: a two-second debounce must not be a reason the process refuses to exit.
        """
        with self.lock:
            if pt.sha in self.reask_pending:
                return
            self.reask_pending.add(pt.sha)
        t = threading.Timer(2.0, self._reask, args=(pt,))
        t.daemon = True
        t.start()

    def _finalize(self, pt: Partial, ch: SecureChannel):
        """Verify, publish and apply a complete file. Called from a stream ending and from an offer
        of something already on disk, so it is a method of its own rather than inline in either."""
        try:
            path = pt.finalize()
        except ValueError as e:
            log.warning("transfer from %s rejected: %s", ch.device, e)
            self.cache.partials.pop(pt.sha, None)
            self._relay_failed(pt.sha)
            return
        self.cache.partials.pop(pt.sha, None)
        self.relay_waits.pop(pt.sha, None)     # here, whichever way it came
        self.cache.put(pt.sha, path, origin="remote")
        self.cache.names[pt.sha] = pt.name
        log.info("saved %s", path)
        self._receipt(pt.sha, pt.origin_session)
        # Offer it to every waiter that asked us to relay this file, carrying the originator's
        # seq/from, since this is the only caller that still holds them, and without them the completed
        # offer would land under a different seen-set key than the early one already sent.
        self.offer_to_waiters(pt.sha, seq=pt.seq, from_session=pt.origin_session, ts=pt.ts)
        if self._member_done(pt.sha, path):
            return
        received = Item.from_path(path, pt.mime, pt.sha)
        received.limit_waived = pt.limit_waived
        self._apply_remote(received, pt.origin or ch, forwarded=pt.forwarded, to=pt.to,
                           from_session=pt.origin_session, seq=pt.seq, ts=pt.ts)

    def _receipt(self, sha: str, origin_session: str):
        """Tell the originator a file is here, whichever way it came. A HAVE after the fact: it is
        what lets the originator count a device that got the file through a relay, or by pulling
        it, as done."""
        with self.lock:
            ch = self.by_peer.get(origin_session) if origin_session else None
        if ch is None:
            return
        try:
            ch.send_json(T_HAVE, {"sha256": sha})
        except Exception as e:
            log.info("receipt for %s to %s failed: %s", sha[:12], ch.device, e)

    def _reask(self, pt: Partial):
        # Released first thing, so a stream that ends while this one is deciding can arm the next
        # timer rather than being swallowed by a flag that outlives its timer.
        with self.lock:
            self.reask_pending.discard(pt.sha)
        with pt.lock:
            busy = pt.streams > 0
        if busy or pt.finalized or pt.complete() or self.is_aborted(pt.sha):
            return
        origin = pt.origin
        with self.lock:
            alive = origin in self.clients
        if alive and pt.retries < WANT_RETRIES:
            pt.retries += 1
            missing = pt.missing()
            log.info("%s incomplete (%s), asking %s again for %d chunk(s)", pt.name, pt, origin.device,
                     sum(b - a for a, b in missing))
            try:
                origin.send_json(T_WANT, {"sha256": pt.sha, "ranges": missing})
            except Exception:
                pass
        else:
            log.info("%s incomplete (%s); kept for resume", pt.name, pt)
            self._relay_failed(pt.sha)

    # -- data connection: phone pulls chunks of a file we have --
    def serve_pull(self, sha: str, ranges, ch: SecureChannel):
        # If a Partial exists and the file is not yet in the cache, serve chunks as they become
        # available rather than waiting for the complete file. Only possible because chunks are
        # addressed by index: they may arrive here over eight connections in any order, be forwarded
        # in that order, and still be written positionally at the far end.
        pt = self.cache.partials.get(sha)
        if pt is not None and not pt.complete() and sha in self.relay_accepted:
            self.serve_relay_pull(sha, ranges, ch, pt)
            return
        path = self.cache.get(sha)
        if path is None:
            ch.send_json(T_ABORT, {"sha256": sha, "reason": "not available any more"})
            return
        size = os.path.getsize(path)
        n = nchunks(size)
        sent = 0
        with open(path, "rb") as f:
            for idx in expand(ranges):
                if idx < 0 or idx >= n:
                    continue
                if self.is_stopped(sha, ch.session):
                    ch.send_json(T_ABORT, {"sha256": sha, "reason": "aborted"})
                    return
                f.seek(idx * CHUNK)
                ch.send(T_CHUNK, struct.pack(">I", idx) + f.read(CHUNK))
                sent += 1
        ch.send_json(T_END, {"sha256": sha})
        log.info("streamed %d chunk(s) of %s to %s", sent, os.path.basename(path), ch.device)

    # -- data connections this end opens (the other half of drives_transfer) --
    def _data_connect(self, control: SecureChannel, sha: str) -> SecureChannel:
        """One outbound data connection to the peer behind `control`, already past HELLO.

        Aimed at the peer's **declared listening port**, not at the control socket's remote port:
        on a connection we accepted that is the peer's ephemeral source port and reaches nothing.
        The rest of the address is copied from the control socket verbatim, flow info and scope id
        included, because a link-local IPv6 peer is unreachable without its scope.
        """
        peer = control.sock.getpeername()
        port = control.peer_port or self.cfg.port
        addr = (peer[0], port) + tuple(peer[2:])
        with self.lock:
            psk = self.cfg.psk
        sock = socket.socket(control.sock.family, socket.SOCK_STREAM)
        try:
            sock.settimeout(10)
            sock.connect(addr)
            sock.settimeout(HANDSHAKE_READ_TIMEOUT)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            ch = SecureChannel(sock, identity(), self.cfg.max_frame, initiator=True, psk=psk)
            # The handshake is through. The first frame on a data connection waits for the peer to
            # read the file, so the short handshake leash ends here.
            sock.settimeout(READ_TIMEOUT)
        except Exception:
            try:
                sock.close()
            except OSError:
                pass
            raise
        # A data connection's HELLO is deliberately short: it enrols nothing, so it carries only
        # what the accepter needs to route it: who we are, and which file this stream is for. The
        # session names the link it belongs to, which the accepter checks against the identity this
        # handshake proved.
        ch.send_json(T_HELLO, {"v": PROTOCOL_VERSION, "session": session_id(), "id": device_id(),
                               "device": node_name(), "role": "data", "sha256": sha})
        return ch

    @staticmethod
    def _stripes(idxs: list) -> list:
        """Deal chunk indexes round-robin into at most DATA_STREAMS stripes, as Transfer does."""
        n = max(1, min(DATA_STREAMS, len(idxs)))
        return [idxs[k::n] for k in range(n)]

    def start_pull(self, control: SecureChannel, pt: Partial, ranges):
        """Fetch the missing chunks of `pt` over data connections we open."""
        t = threading.Thread(target=self._pull_transfer, args=(control, pt, ranges),
                             daemon=True, name="clipsync-pull")
        t.start()

    def _pull_transfer(self, control: SecureChannel, pt: Partial, ranges):
        sha = pt.sha
        try:
            for _ in range(1 + WANT_RETRIES):
                # A fallback can hand the file to another source mid-pull; this pull then stops.
                if pt.finalized or pt.complete() or self.is_aborted(sha) or pt.origin is not control:
                    break
                idxs = [i for i in expand(ranges) if 0 <= i < pt.n]
                if not idxs:
                    break
                stripes = self._stripes(idxs)
                log.info("pulling %s from %s: %d chunk(s) over %d connection(s)", pt.name,
                         control.device, len(idxs), len(stripes))
                threads = []
                for mine in stripes:
                    t = threading.Thread(target=self._pull_worker, args=(control, pt, mine),
                                         daemon=True, name="clipsync-pull")
                    t.start()
                    threads.append(t)
                for t in threads:
                    t.join()
                if pt.complete() or self.is_aborted(sha) or pt.origin is not control:
                    break
                ranges = pt.missing()
                # Retried from here rather than by re-sending WANT: we are the end that opens the
                # connections, so a WANT would ask the peer to do something it is not going to do.
                log.info("%s incomplete (%s), pulling the rest", pt.name, pt)
            if pt.complete() and not pt.finalized:
                self._finalize(pt, control)
            elif not pt.finalized and pt.origin is control:
                pt.keep()
                log.info("%s incomplete (%s); kept for resume", pt.name, pt)
                if not self.is_aborted(sha):
                    self._relay_failed(sha)
        except Exception as e:
            log.warning("pull of %s failed: %s", pt.name, e)
            if not self.is_aborted(sha) and pt.origin is control:
                self._relay_failed(sha)

    def _pull_worker(self, control: SecureChannel, pt: Partial, mine: list):
        ch, fh, counted = None, None, False
        try:
            ch = self._data_connect(control, pt.sha)
            with pt.lock:
                # Counted from the moment it opens, unlike the connections *they* open (data_thread
                # waits for a CHUNK, because there a pusher and a relay waiter's puller look alike
                # until the first frame). There is no ambiguity here: we opened this one, to pull
                # this file, so it feeds this Partial or it fails.
                pt.streams += 1
            counted = True
            ch.send_json(T_PULL, {"sha256": pt.sha, "ranges": ranges_of(mine)})
            fh = pt.open_writer()
            # Read until the peer's END rather than until our own chunks are in: closing earlier
            # makes its final send fail with a reset and log a fault that did not happen.
            while True:
                if self.is_aborted(pt.sha) or pt.origin is not control:
                    return
                typ, payload = ch.recv()
                if typ == T_CHUNK:
                    (idx,) = struct.unpack(">I", payload[:4])
                    # Streaming relay, when *we* drive the download: the write happens here
                    # rather than in data_thread, so this is where the first chunk has to be
                    # watched for and the early OFFER sent; otherwise a PC relay that pulls silently
                    # degrades to store-and-forward and doubles the end-to-end time for every file
                    # crossing it. This is the symmetric half of Java's
                    # FileExchange.startDownload, which hangs Transfer.onFirstChunk on the download
                    # for exactly this; `claim_first_chunk` is the one shared judgement of "first",
                    # used by the push path (data_thread) and by Java's `claimFirstChunk` on both of
                    # its paths, and asked *before* the write, of the state the write is about to
                    # change. Eight stripes reach their first write together, and the test-and-set
                    # under the Partial's own lock is what makes one of them win.
                    was_first = pt.claim_first_chunk()
                    pt.write(fh, idx, payload[4:])
                    # Only when we are relaying it: an early OFFER means "start pulling from me",
                    # and with no waiter there is nobody it could mean it to. Java's condition is
                    # `relay.hasWaiters(sha)`, which is this same membership test on the accepted
                    # map: RelayCoordinator.hasWaiters is the same thing as relayAccepted.containsKey.
                    if was_first and pt.sha in self.relay_accepted:
                        self.early_offer_to_waiters(pt.sha, pt)
                elif typ == T_END:
                    return
                elif typ == T_ABORT:
                    reason = json.loads(payload.decode("utf-8")).get("reason", "")
                    log.info("%s aborted the transfer: %s", control.device, reason)
                    return
                elif typ == T_PING:
                    ch.send(T_PONG)
        except Exception as e:
            if not self.is_aborted(pt.sha):
                log.info("pull stream for %s failed: %s", pt.sha[:12], e)
        finally:
            if fh is not None:
                try:
                    fh.close()
                except OSError:
                    pass
            if counted:
                with pt.lock:
                    pt.streams -= 1
            if ch is not None:
                try:
                    ch.sock.close()
                except OSError:
                    pass

    def start_push(self, control: SecureChannel, sha: str, path: str, ranges):
        """Send the chunks a peer asked for over data connections we open."""
        with self.lock:
            if sha in self.pushing:
                log.info("%s wants %s: already sending it", control.device, sha[:12])
                return
            self.pushing.add(sha)
        t = threading.Thread(target=self._push_transfer, args=(control, sha, path, ranges),
                             daemon=True, name="clipsync-push")
        t.start()

    def _push_transfer(self, control: SecureChannel, sha: str, path: str, ranges):
        try:
            n = nchunks(os.path.getsize(path))
            idxs = [i for i in expand(ranges) if 0 <= i < n]
            if not idxs:
                return
            stripes = self._stripes(idxs)
            log.info("pushing %s to %s: %d chunk(s) over %d connection(s)",
                     os.path.basename(path), control.device, len(idxs), len(stripes))
            threads = []
            for mine in stripes:
                t = threading.Thread(target=self._push_worker, args=(control, sha, path, mine),
                                     daemon=True, name="clipsync-push")
                t.start()
                threads.append(t)
            for t in threads:
                t.join()
        except Exception as e:
            log.warning("push of %s failed: %s", sha[:12], e)
        finally:
            with self.lock:
                self.pushing.discard(sha)

    def _push_worker(self, control: SecureChannel, sha: str, path: str, mine: list):
        ch = None
        try:
            ch = self._data_connect(control, sha)
            with open(path, "rb") as f:
                for idx in mine:
                    if self.is_stopped(sha, control.session):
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
            if not self.is_stopped(sha, control.session):
                log.info("push stream for %s failed: %s", sha[:12], e)
        finally:
            if ch is not None:
                try:
                    ch.sock.close()
                except OSError:
                    pass

    # -- a peer sent text --
    def on_remote_text(self, item: Item, origin: SecureChannel, msg: dict):
        """Handle a text CLIP from a peer, with version comparison and forwarding."""
        h = item.sha256
        remote_ts = int(msg.get("ts", 0))
        remote_from = str(msg.get("from", ""))
        forwarded = bool(msg.get("forwarded", False))

        norm_ts = local_ts(remote_ts, origin)

        # Seen-set check. The digest is part of the key, not just (ts, from): two different clips
        # from one sender can land in the same millisecond, and a key without it would drop the
        # second one without trace. The same key shape is used for files, where `seq` stands in for
        # `ts`.
        seen_key = f"{remote_ts}:{remote_from}:{h}"
        with self.lock:
            if seen_key in self.seen_set:
                return
            self.seen_set[seen_key] = remote_ts
            # Bound to 64 entries.
            while len(self.seen_set) > 64:
                self.seen_set.pop(next(iter(self.seen_set)))

            if h in self.sent_hashes or h in self.remote_hashes:
                return
            if not self._newer_locked(norm_ts, remote_from):
                return
            self.remote_hashes.add(h)
            self.clip_ts = norm_ts
            self.clip_from = remote_from
            self.clip_sha = h
            self.latest_item = item
            others = [c for c in self.clients if c is not origin]

        log.info("applied remote(%s) clip locally (%s%s)", origin.device, item,
                 ", forwarded" if forwarded else "")
        if not self.write_clipboard(clipboard_set_text, item.text):
            log.warning("failed to set clipboard")

        # Forward to exactly `my peers ∖ to`: the ones the origin could not reach itself. One hop
        # only: a frame we forward is marked so and nobody forwards it again, which bounds the
        # depth at two without a TTL, and it never goes back down the link it arrived on. It goes
        # at its version in this node's clock, because the next hop has no offset to the origin.
        if not forwarded and others:
            to_set = set(msg.get("to") or [])
            to_set.add(remote_from)
            to_set.add(session_id())
            forward_targets = [c for c in others if c.session and c.session not in to_set]
            if forward_targets:
                self.announce(item, forward_targets, ts=norm_ts, from_session=remote_from,
                              forwarded=True, extra_to=to_set)
                for c in forward_targets:
                    log.info("forwarded clip to %s", c.device)

    def _newer_locked(self, norm_ts: int, from_session: str) -> bool:
        """Whether a received clip, at `norm_ts` in this node's clock and made by `from_session`, is
        newer than the one this node holds, and so may replace it. The one comparison for text,
        files and groups alike; the caller holds the lock."""
        return self.clip_ts <= 0 or (norm_ts, from_session) > (self.clip_ts, self.clip_from)

    def _apply_remote(self, item: Item, origin: SecureChannel, *, forwarded: bool = False,
                      to=None, from_session: str = "", seq: int = 0, ts: int = 0):
        """Apply a received file to the local clipboard, and forward it where text would go.

        Forwarding is the same rule as for text (`on_remote_text`), and it has to be: unconditional
        forwarding to every other connected device would re-offer the file to a peer that already
        had it and bounce it back and forth on a node with two peers. Instead it goes only to peers
        the OFFER's `to` list did not already cover, carries `forwarded=True` so they pass it no
        further, and keeps the originator's `from`/`seq` so everyone's seen-set agrees about which
        file this is.

        `ts` is the file's version, already in this node's clock (see local_ts), and 0 when the
        OFFER gave none. Versioned like a text clip, with the OFFER's `from` as the originator, the
        same as Android's adoptFile.
        """
        h = item.sha256
        author = from_session or (origin.session or "")
        with self.lock:
            if h in self.sent_hashes or h in self.remote_hashes:
                return
            # A large file can finish after a newer clip has arrived. It stays in the cache, but
            # the clipboard keeps the newer clip, and like older text it goes no further.
            stale = ts > 0 and not self._newer_locked(ts, author)
            if not stale:
                self.remote_hashes.add(h)
                self.latest_item = item
                if ts > 0:
                    self.clip_ts = ts
                    self.clip_from = author
                self.clip_sha = h
                others = [c for c in self.clients if c is not origin]
        if stale:
            log.info("remote(%s) clip %s is older than the current clip; kept, not applied",
                     origin.device, item)
            return
        log.info("applied remote(%s) clip locally (%s%s)", origin.device, item,
                 ", forwarded" if forwarded else "")
        with self.lock:
            self.last_set_paths = (item.path,)
        if not self.write_clipboard(clipboard_set_files, [item.path], item.mime):
            log.warning("failed to set clipboard")
        self.cache.prune(self.keep_paths())
        if forwarded or not others:
            return                       # one hop only, as for text
        to_set = set(to or ())
        to_set.add(author)
        to_set.add(session_id())
        targets = [c for c in others if c.session and c.session not in to_set]
        if targets:
            self.announce(item, targets, forwarded=True, from_session=from_session or session_id(),
                          seq=seq, ts=ts, extra_to=to_set)

    # -- relay coordination --
    def _leg(self, via: str, to: str):
        """The limit of `via`'s link to `to`, from the roster `via` reported, or None when it reported
        no such link."""
        with self.lock:
            entries = list(self.indirect.get(via, ()))
        for e in entries:
            if isinstance(e, dict) and e.get("session") == to:
                return int(e.get("limit", 0) or 0)
        return None

    def _build_candidate_list(self, offer_from: str, origin_ch: SecureChannel, recipients: set,
                              size: int, waived: bool) -> list:
        """Compute the candidate list for relay election, sorted by priority (best first).

        Only nodes that can carry the file are in it: this node and the origin when our own link to
        the origin takes `size`, and a LAN peer when its link to the origin, as its roster reports
        it, and its link to us both do. A peer whose roster names no link to the origin cannot fetch
        from it, so it is no candidate at all. With the limits lifted, every one of them can.
        """
        direct = waived or size <= origin_ch.limit
        cands = []
        # Me. A PC is type pc, so it wins this order against anything else on the LAN,
        # which is the intended outcome: in a normal household the relay resolves to the PC every
        # time, the difference from a hardcoded hub being that the role is derived and replaceable.
        #
        # `persistent` comes from relay_opt_out and is not hardcoded true, because this has to agree
        # with what declaration() puts in our HELLO. If it did not, a PC that has opted out would go
        # on electing *itself* while every other node had already written it out of their candidate
        # lists, so nobody would ask it to relay and it would never ask anyone else either, and the
        # file would go the expensive way round with no log line anywhere saying why.
        if direct:
            cands.append((session_id(), priority_key(not self.cfg.relay_opt_out, "pc")))
        # Origin, if on LAN.
        if origin_ch.lan and direct:
            cands.append((offer_from, priority_key(origin_ch.persistent, origin_ch.node_type)))
        # LAN peers that are in the recipient list.
        with self.lock:
            peers = [(pid, ch) for pid, ch in self.by_peer.items()
                     if pid != offer_from and ch.lan and pid in recipients]
        for pid, ch in peers:
            leg = self._leg(pid, offer_from)
            if leg is None:
                continue
            cap = min(ch.limit, leg) if leg > 0 else ch.limit
            if waived or size <= cap:
                cands.append((pid, priority_key(ch.persistent, ch.node_type)))
        cands.sort(key=lambda x: (x[1], x[0]))
        return [c[0] for c in cands]

    def relay_route(self, ch: SecureChannel, size: int):
        """
        A LAN peer of `ch` that could fetch a file of `size` from this node and pass it on: one of
        our own peers, on `ch`'s LAN by `ch`'s roster, whose link to us and to `ch` both take it.
        None when there is none, and "" when `ch` has not reported its roster yet: the caller cannot
        tell, so it offers anyway and leaves the decision to the receiver, whose SKIP says if it was
        wrong.
        """
        with self.lock:
            entries = self.indirect.get(ch.session or "")
            entries = list(entries) if entries is not None else None
            peers = dict(self.by_peer)
        if entries is None:
            return ""
        for e in entries:
            if not isinstance(e, dict) or not e.get("lan"):
                continue
            r = peers.get(str(e.get("session", "")))
            if r is None or r is ch:
                continue
            leg = int(e.get("limit", 0) or 0)
            if size <= (min(r.limit, leg) if leg > 0 else r.limit):
                return r.session
        return None

    def _current_relay_for(self, rw: RelayWait):
        """Return the session of the relay we are currently asking, or None."""
        if rw.next_idx < len(rw.candidates):
            cid = rw.candidates[rw.next_idx]
            origin_session = rw.origin.session if rw.origin else None
            if cid != session_id() and cid != origin_session:
                return cid
        return None

    def _advance(self, rw: RelayWait, cid: str) -> bool:
        """Mark `cid` failed and move the walk past it, **once**.

        Several threads can reach this for the same candidate: the ask timeout fires, a RELAY_NO
        arrives, and the relay's link drops, all within the same second. Advancing `next_idx` only
        once no matter how many of them arrive is what keeps the walk from skipping a candidate that
        was never asked, or walking off the end of the candidate list. Returns False when the walk
        has already moved on, which is the caller's signal to do nothing at all.
        """
        with self.lock:
            if rw.next_idx >= len(rw.candidates) or rw.candidates[rw.next_idx] != cid:
                return False
            rw.failed.add(cid)
            rw.next_idx += 1
            return True

    @staticmethod
    def _relay_ask(rw: RelayWait) -> dict:
        """A RELAY_ASK: the file, the size the limits are checked against, the originator the relay
        has to fetch it from, and whether the originator lifted the limits, which the relay then
        lifts for this file too."""
        ask = {"sha256": rw.sha256, "size": rw.size, "from": str(rw.offer_hdr.get("from", ""))}
        if rw.waived:
            ask["limit_waived"] = True
        return ask

    def _arm_relay_timeout(self, rw: RelayWait, cid: str, seconds: float):
        """Start the clock on the current step of the walk: `cid` has `seconds` to answer the ask,
        or once it has accepted, to start passing the file on. Each step arms its own timer, and a
        timer that finds a later step in place does nothing."""
        with self.lock:
            rw.ask_time = time.monotonic()
            rw.timeout = seconds

        def _timeout():
            with self.lock:
                late = (self.relay_waits.get(rw.sha256) is rw and not rw.fetching and rw.ask_time > 0
                        and time.monotonic() - rw.ask_time >= rw.timeout)
            if late and self._advance(rw, cid):
                log.info("relay: %s timed out for %s", short_id(cid), rw.sha256[:12])
                self._ask_relay(rw)

        t = threading.Timer(seconds + 0.5, _timeout)
        t.daemon = True
        t.start()

    def _ask_relay(self, rw: RelayWait):
        """Walk the candidate list: send RELAY_ASK to the next viable candidate, or fall back
        to the origin when the list is exhausted."""
        while True:
            with self.lock:
                if rw.next_idx >= len(rw.candidates):
                    break
                cid = rw.candidates[rw.next_idx]
            origin_session = rw.origin.session if rw.origin else None
            if cid == session_id() or cid == origin_session:
                break                              # reached self or origin, so stop walking
            if cid in rw.failed:
                if not self._advance(rw, cid):
                    return                         # another thread is already walking
                continue
            with self.lock:
                relay_ch = self.by_peer.get(cid)
            if relay_ch is None:
                if not self._advance(rw, cid):
                    return
                continue
            try:
                # `size` lets the candidate refuse immediately when the file is over its own limit,
                # rather than leaving the walk to its timeout at every step.
                relay_ch.send_json(T_RELAY_ASK, self._relay_ask(rw))
                rw.retried = False
                rw.fetching = False
                self._arm_relay_timeout(rw, cid, RELAY_ASK_TIMEOUT_S)
                log.info("relay: asking %s to relay %s", short_id(cid), rw.sha256[:12])
                return
            except Exception:
                if not self._advance(rw, cid):
                    return

        # Exhausted the candidate list, so WANT from origin, unless the file was called off.
        self.relay_waits.pop(rw.sha256, None)
        if rw.origin is None or self.is_aborted(rw.sha256):
            return
        with self.lock:
            alive = rw.origin in self.clients
        if not alive:
            return
        try:
            if not rw.direct:
                # Over our own link's limit: no relay took it, and we may not fetch it ourselves.
                self._skip_over_limit(rw.origin, rw.sha256, safe_name(str(rw.offer_hdr.get("name", "clip"))),
                                      rw.size)
                return
            self._want_from_peer(rw.offer_hdr, rw.origin)
            log.info("relay: fell back to origin for %s", rw.sha256[:12])
        except Exception as e:
            log.warning("relay: fallback to origin failed: %s", e)

    def on_relay_ask(self, msg: dict, origin: SecureChannel):
        """A peer asks us to relay a file.  Accept unless we are ourselves waiting for it."""
        sha = str(msg.get("sha256", ""))
        # Relay opt-out, second layer. The first is the `persistent: false` this node declares in
        # HELLO, which takes it out of everyone's election before they ask; this catches the peers
        # that handshook before the switch was set, or that computed their candidate list from a
        # roster entry someone else reported. `refused` and not `busy`: this will never change its
        # mind, so the asker must skip us at once rather than retrying.
        if self.cfg.relay_opt_out:
            origin.send_json(T_RELAY_NO, {"sha256": sha, "reason": "refused"})
            log.info("relay: declined %s from %s (opted out)", sha[:12], origin.device)
            return
        # Over what our link to the originator or to the asker takes: say so now. The asker's walk is
        # driven by our answer, and without one it has nothing to go on but the timeout, per
        # candidate. Lifted limits are lifted here too.
        size = int(msg.get("size", -1))
        waived = bool(msg.get("limit_waived", False))
        src = str(msg.get("from", ""))
        with self.lock:
            src_ch = self.by_peer.get(src) if src else None
        if src and src_ch is None:
            origin.send_json(T_RELAY_NO, {"sha256": sha, "reason": "refused"})
            log.info("relay: declined %s from %s (no link to its origin)", sha[:12], origin.device)
            return
        cap = min(origin.limit, src_ch.limit) if src_ch is not None else origin.limit
        if size >= 0 and size > cap and not waived:
            origin.send_json(T_RELAY_NO, {"sha256": sha, "reason": "refused"})
            log.info("relay: declined %s from %s (%d bytes > %d on the links it needs)", sha[:12],
                     origin.device, size, cap)
            return
        # PC is on mains, so there is no low-battery refusal.
        # A node that is itself waiting declines with `busy`, and that is what caps the depth at one
        # hop by construction rather than by assumption: views are not always consistent; AP
        # isolation can let D see C but not B, so D can pick C as its relay while C is itself
        # waiting on B. Retryable, because when a relay dies its waiters notice at slightly
        # different moments and the node answering `busy` may be about to become the new relay.
        if sha in self.relay_waits:
            origin.send_json(T_RELAY_NO, {"sha256": sha, "reason": "busy"})
            log.info("relay: declined %s from %s (busy)", sha[:12], origin.device)
            return
        # Accept.
        origin.send_json(T_RELAY_OK, {"sha256": sha})
        with self.lock:
            self.relay_accepted.setdefault(sha, set()).add(origin)
            if waived:
                self.relay_waived.add(sha)
        log.info("relay: accepted %s for %s", sha[:12], origin.device)
        # If we already have the file, offer immediately.
        if self.cache.get(sha) is not None:
            self.offer_to_waiters(sha)
            return
        # If a complete Partial exists, finalize and offer.
        pt = self.cache.partials.get(sha)
        if pt is not None and pt.complete():
            self._finalize(pt, origin)
            # _finalize calls offer_to_waiters

    def on_relay_ok(self, msg: dict, origin: SecureChannel):
        """Relay accepted our request; wait for its OFFER."""
        sha = str(msg.get("sha256", ""))
        rw = self.relay_waits.get(sha)
        if rw is None or not origin.session or origin.session != self._current_relay_for(rw):
            return
        log.info("relay: %s accepted relay for %s", short_id(origin.session), sha[:12])
        self._arm_relay_timeout(rw, origin.session, RELAY_START_TIMEOUT_S)

    def on_relay_no(self, msg: dict, origin: SecureChannel):
        """The relay we are asking declined, or its own fetch of the file failed: walk to the next
        candidate, in whatever stage the wait is. Only the current relay can move the walk; a late
        answer from one already passed over says nothing about the step in place.

        "aborted" is the one answer that ends the wait instead: the origin called the file off
        while the relay fetched it, so nobody is left to fetch it from."""
        sha = str(msg.get("sha256", ""))
        reason = str(msg.get("reason", ""))
        rw = self.relay_waits.get(sha)
        if rw is None or not origin.session or origin.session != self._current_relay_for(rw):
            return
        if reason == "aborted":
            self._end_relay_wait(rw, f"{origin.device}: its source called it off")
            return
        log.info("relay: %s declined %s: %s", short_id(origin.session), sha[:12], reason)
        # A busy relay may be about to take the file on, which is worth one retry; that is a
        # question only while asking, and a relay already passing the file on is not busy.
        if reason == "busy" and not rw.fetching and not rw.retried:
            rw.retried = True
            jitter = 0.5 + struct.unpack(">H", os.urandom(2))[0] / 65535.0

            def _retry(sha_ref=sha, rw_ref=rw, pid=origin.session):
                w = self.relay_waits.get(sha_ref)
                if w is not rw_ref:
                    return
                with self.lock:
                    relay_ch = self.by_peer.get(pid)
                if relay_ch is not None:
                    try:
                        # size goes on the retry too: a relay that refuses on its own file limit can
                        # only do so if it is told the size, and leaving it off here would leave the
                        # busy path to the timeout the size field exists to avoid.
                        relay_ch.send_json(T_RELAY_ASK, self._relay_ask(rw_ref))
                        self._arm_relay_timeout(rw_ref, pid, RELAY_ASK_TIMEOUT_S)
                        log.info("relay: retrying %s for %s", short_id(pid), sha_ref[:12])
                        return
                    except Exception:
                        pass
                if self._advance(rw_ref, pid):
                    self._ask_relay(rw_ref)

            t = threading.Timer(jitter, _retry)
            t.daemon = True
            t.start()
        elif self._advance(rw, origin.session):
            self._ask_relay(rw)

    def offer_to_waiters(self, sha: str, *, seq: int = 0, from_session: str = "", ts: int = 0):
        """Send OFFER to every waiter that asked for this file via RELAY_ASK.

        A normal OFFER, deliberately: there is no READY frame, because OFFER already means "I have
        this, do you want it", the digest identifies it unambiguously, and reusing it puts the
        second half of the transfer on the path that already works: data connections, chunking,
        resume, dedup.

        `seq`/`from_session` are the ORIGINATOR's, passed in by whoever still has the Partial that
        carried them. A relay must not restamp them: they are two thirds of the seen-set key, so a
        waiter that also gets the file by the direct route has to compute the same key from both
        copies; and, just as importantly, the early offer this same relay already sent
        (`early_offer_to_waiters`) used the originator's pair, so restamping here would make one
        file look like two to the same waiter. Zero means "we never had the header", the case
        `on_relay_ask` hits when the file was already in the cache; `header()` then falls back to
        this node's own values, exactly as RelayCoordinator.relayOrigin does. `ts` is the version
        in this node's clock, which a relay restamps like any forwarder.
        """
        with self.lock:
            waiters = self.relay_accepted.pop(sha, None)
            waived = sha in self.relay_waived
            self.relay_waived.discard(sha)
        if not waiters:
            return
        path = self.cache.get(sha)
        if path is None:
            return
        item = Item.from_path(path)
        item.name = self.cache.names.get(sha, item.name)
        for ch in waiters:
            with self.lock:
                alive = ch in self.clients
            if not alive:
                continue
            try:
                # forwarded=True: we are a relay handing on someone else's file, so the waiter that
                # asked for it must not pass it along again. Matches RelayCoordinator.offerToWaiters.
                ch.send_json(T_OFFER, self.header(item, forwarded=True, seq=seq, ts=ts,
                                                  from_session=from_session, to=[ch.session], limit_waived=waived))
                log.info("relay: offered %s to waiter %s", item.name, ch.device)
            except Exception as e:
                log.warning("relay: offer to %s failed: %s", ch.device, e)

    def early_offer_to_waiters(self, sha: str, pt: Partial):
        """Send OFFER to waiters on the first chunk, so they can start pulling while we are still
        receiving.  Does NOT remove from relay_accepted; that stays so serve_pull knows to use the
        streaming path.

        This is what makes the relay a relay rather than a store-and-forward hop, and it is worth
        the extra state: waiting for the whole file first doubles the end-to-end time for every
        relayed byte.
        """
        with self.lock:
            waiters = list(self.relay_accepted.get(sha) or ())
            waived = sha in self.relay_waived
        for ch in waiters:
            with self.lock:
                alive = ch in self.clients
            if not alive:
                continue
            try:
                # forwarded=True, and seq/from taken from the Partial rather than restamped: this is
                # a relay handing on someone else's file, so the waiter must not pass it along again
                # (one hop), and the seen-set key it computes has to match the one it would get by
                # the direct route. The version is restamped into this node's clock, as every
                # forwarder's is. Matches RelayCoordinator.earlyOfferToWaiters.
                ch.send_json(T_OFFER, {"seq": pt.seq, "ts": pt.ts or pt.seq, "name": pt.name,
                                       "mime": pt.mime, "size": pt.size, "sha256": pt.sha,
                                       "forwarded": True, "from": pt.origin_session or session_id(),
                                       "to": [ch.session], **({"limit_waived": True} if waived else {})})
                log.info("relay: early offer %s to waiter %s (streaming)", pt.name, ch.device)
            except Exception as e:
                log.warning("relay: early offer to %s failed: %s", ch.device, e)

    def serve_relay_pull(self, sha: str, ranges, ch: SecureChannel, pt: Partial):
        """Forward chunks from an in-progress Partial as they arrive.
        Waits on the Partial's condition for each missing chunk, with a 60 s per-chunk timeout.

        A relay that dies mid-transfer costs the waiter nothing new: it is left holding a .part and
        its chunk map, and falls back to asking the origin for the ranges it is missing, the
        ordinary resume path, unchanged.
        """
        sent = 0
        for idx in expand(ranges):
            if idx < 0 or idx >= pt.n:
                continue
            if self.is_stopped(sha, ch.session):
                ch.send_json(T_ABORT, {"sha256": sha, "reason": "aborted"})
                return
            deadline = time.monotonic() + 60
            with pt.cond:
                while idx not in pt.have:
                    if len(pt.have) == pt.n:   # inlined complete(): we already hold pt.lock
                        break
                    # Our own fetch was called off, so the chunk will not come. Read without
                    # is_aborted, which takes the state lock, so this never holds the two at once.
                    if sha in self.aborted:
                        break
                    remain = deadline - time.monotonic()
                    if remain <= 0:
                        log.warning("relay pull: timed out waiting for chunk %d of %s", idx, sha[:12])
                        ch.send_json(T_ABORT, {"sha256": sha, "reason": "relay timeout"})
                        return
                    pt.cond.wait(min(remain, 0.5))
            if idx not in pt.have:
                why = "aborted" if self.is_aborted(sha) else "chunk not available"
                ch.send_json(T_ABORT, {"sha256": sha, "reason": why})
                return
            data = pt.read_chunk(idx)
            ch.send(T_CHUNK, struct.pack(">I", idx) + data)
            sent += 1
        ch.send_json(T_END, {"sha256": sha})
        log.info("relay: streamed %d chunk(s) of %s to %s", sent, sha[:12], ch.device)


def parse_clip(payload: bytes, cfg: Cfg):
    msg = json.loads(payload.decode("utf-8"))
    text = msg.get("data")
    if not isinstance(text, str) or msg.get("mime", "text/plain") != "text/plain":
        return None, None
    if len(text.encode("utf-8")) > cfg.max_bytes:
        return None, None
    # The digest is always over the LF-normalised text, on both platforms and at every point that
    # computes one (Item.sha256 does the same). Line endings are a property of the clipboard the
    # text passed through, not of the clip: Windows hands back CRLF for text that arrived as LF, so
    # hashing what we hold would make the two ends disagree about a clip they both have, every
    # reconnect would re-send it, and each catch-up would decide the peer was behind again.
    text = text.replace("\r\n", "\n")
    if msg.get("sha256") != hashlib.sha256(text.encode("utf-8")).hexdigest():
        log.warning("hash mismatch, dropping")
        return None, None
    return Item("text", text=text), msg


# ----------------------------------------------------------------------------- server
def send_keys(ch: SecureChannel, state: SyncState):
    """Send this device's key schedule to a peer."""
    s = state.schedule
    if not s.psk:
        return
    try:
        ch.send_json(T_KEYS, {"psk": s.psk, "since": s.since, "next": s.next})
    except Exception as e:
        log.info("could not send key schedule: %s", e)


# The shortest gap between two T_KEYS broadcasts. `agreed()`'s idempotence already keeps the
# reconciliation exchange self-limiting; this is a second line of defence, because a broadcast is
# also a full config write on every peer that reconciles, and nothing legitimate needs to announce
# twice in five seconds. The rotation clock ticks every 30 s, so it is never affected.
ANNOUNCE_MIN_INTERVAL = 5


def announce_keys(state: SyncState):
    """Send T_KEYS to every connected peer, suppressing only *repeats* inside the window.

    A plain time window would be wrong: a real change that lands a second after the previous
    broadcast, a freshly generated successor say, would be swallowed and would not go out until
    the next phase change, possibly half a day later. So the window only suppresses an announcement whose
    content is identical to the last one. Matches KeyRotation.announceKeys().
    """
    now = time.monotonic()
    with state.lock:
        # The three fields the frame actually carries, not just (psk, next): the damping is meant to
        # suppress a *repeat*, and a repeat is a frame identical to the last one. `since` moves on
        # its own when a schedule is adopted from a peer that started the key earlier than we
        # thought, and a peer that never hears the corrected value keeps a key age that is wrong in
        # the direction that delays rotation. KeyRotation.announceKeys compares the whole schedule
        # for the same reason.
        what = (state.schedule.psk, state.schedule.since, state.schedule.next)
        if what == state.last_announced_keys and now - state.last_announce < ANNOUNCE_MIN_INTERVAL:
            return
        state.last_announce = now
        state.last_announced_keys = what
        targets = list(state.clients)
    for c in targets:
        send_keys(c, state)


def send_peers(ch: SecureChannel, state: SyncState):
    """Send this node's direct-peer roster to one peer, excluding that peer.

    Excluded because telling B that we are connected to B is noise, and one hop only: we report the
    peers we hold a connection to, never peers we learned about from someone else. That single rule
    is what makes this loop-free without sequence numbers or a TTL, bounds the traffic at one frame
    per peer per change, and leaves no stale transitive chain to age out: every entry is one hop
    from us, and we are one hop from the receiver.
    """
    with state.lock:
        entries = []
        for c in state.clients:
            if c.session and c.session != ch.session:
                # `lan` and `limit` describe our link to that peer, which is what lets the receiver of
                # this roster tell whether we could fetch a file for it, and how large.
                entries.append({
                    "session": c.session, "id": c.device_id, "name": c.device,
                    "type": c.node_type, "persistent": c.persistent,
                    "battery": c.battery, "lan": c.lan, "limit": c.limit,
                })
    try:
        ch.send_json(T_PEERS, {"peers": entries})
        names = ", ".join(e.get("name", "?") for e in entries) if entries else "(empty)"
        log.info("sent roster to %s: %d peer(s) [%s]", ch.device, len(entries), names)
    except Exception as e:
        log.info("could not send peers to %s: %s", ch.device, e)


def broadcast_peers(state: SyncState):
    """Send an updated T_PEERS to every connected peer."""
    with state.lock:
        targets = list(state.clients)
    for c in targets:
        send_peers(c, state)


def on_peers(ch: SecureChannel, msg: dict, state: SyncState):
    """A peer reported its direct-peer roster. Replace our record for that sender.

    Replaced entirely and never merged: the frame is a full snapshot, so a dropped one followed by a
    received one leaves the right state rather than a half-updated view of somebody else's LAN. An
    empty list is a legitimate value: "I have no other peers right now".
    """
    if not ch.session:
        return
    entries = msg.get("peers", [])
    if not isinstance(entries, list):
        return
    with state.lock:
        state.indirect[ch.session] = entries
    names = ", ".join(e.get("name", "?") for e in entries) if entries else "(none)"
    log.info("roster from %s: %d peer(s) [%s]", ch.device, len(entries), names)


def on_keys(ch: SecureChannel, msg: dict, state: SyncState):
    """A peer reported its key schedule. Reconcile, persist if changed, and reply with ours."""
    their_psk = str(msg.get("psk", "")).strip().lower()
    their_next = str(msg.get("next", "")).strip().lower()
    if not their_psk:
        return
    # Validated at the door. An authenticated peer could otherwise put anything at all in these two
    # fields, and a non-hex `psk_next` written to config.json bricks this device permanently: every
    # inbound connection builds its candidate key list from the ring, and one unparsable entry
    # makes all of them fail. Refusing the frame is cheap; recovering from the file is not.
    if check_psk(their_psk) is not None:
        log.warning("keys: %s sent a malformed psk, ignored", ch.device)
        return
    if their_next and check_psk(their_next) is not None:
        log.warning("keys: %s sent a malformed next key, ignored", ch.device)
        return
    with state.keys_lock:
        before = state.schedule
        now = int(time.time() * 1000)
        # Which key this connection authenticated with decides whether the peer may hand us a key
        # we have never seen. A peer on a retired ring key is one we still talk to, because it is on
        # that key's trust list; the ring is what lets a device that was switched off for most of a
        # week back in, but rotation exists on the premise
        # that a superseded key may have leaked, so it does not get to name the next one.
        matched = (ch.matched_secret or b"").hex()
        trusted = bool(matched) and (matched == before.psk or (before.next and matched == before.next))
        if not trusted and before.would_adopt(their_psk):
            log.warning("keys: %s authenticated with a retired key; not adopting its psk", ch.device)
        after = before.reconcile(their_psk, their_next, now, trusted)
        # Compared field by field rather than with `!=`: Schedule equality deliberately ignores
        # `agreed_at`, and the first agreement (0 to non-zero, which moves phase() from stranded to
        # due) is a real change that must reach the file. Everything else about `agreed_at` is
        # noise that must not be treated as a change, or the two ends would keep re-announcing to
        # each other indefinitely.
        changed = (after.psk != before.psk or after.next != before.next or after.old != before.old
                   or after.since != before.since or after.retire_at != before.retire_at
                   or (before.agreed_at == 0 and after.agreed_at != 0))
        if changed:
            log.info("key schedule reconciled with %s: psk=%s%s", ch.device,
                     short_key(after.psk),
                     ("" if not after.next else " next=" + short_key(after.next)))
            state.persist_schedule(after)
    if changed:
        announce_keys(state)


def serve(ch: SecureChannel, cfg: Cfg, state: SyncState):
    """
    The frame loop of one control connection, whichever end opened it.

    Extracted so the client role reuses it rather than growing a second copy. Nothing in here ever
    needed to know which side dialled; that is settled by the time the first frame arrives, and a
    peer is a peer from then on. The caller owns registration and cleanup.

    :return: the reason the peer gave in BYE, or None if it simply went away. A dialler must not
             redial a peer that said goodbye on purpose: that is the loop BYE exists to prevent.
    """
    while True:
        typ, payload = ch.recv()
        if typ == T_BYE:
            reason = str(json.loads(payload.decode("utf-8")).get("reason", "")) or "no reason given"
            log.info("%s said goodbye: %s", ch.device, reason)
            return reason
        if typ == T_PING:
            ping = json.loads(payload.decode("utf-8")) if payload else {}
            t1 = ping.get("t1", 0)
            t2 = int(time.time() * 1000)
            ch.send_json(T_PONG, {"t1": t1, "t2": t2, "t3": int(time.time() * 1000)})
            # Answering is the whole of this end's part. The offset is computed from the PONG to
            # *our own* PING below, where all four timestamps are known; a one-way estimate taken
            # from someone else's PING is not merely coarser, it is an estimate that includes the
            # network delay with the wrong sign. Setting it here would overwrite the correct value
            # on every heartbeat.
        elif typ == T_KEYS:
            on_keys(ch, json.loads(payload.decode("utf-8")), state)
        elif typ == T_CLIP:
            item, msg = parse_clip(payload, cfg)
            if item and msg:
                state.on_remote_text(item, ch, msg)
        elif typ == T_OFFER:
            state.on_offer(json.loads(payload.decode("utf-8")), ch)
        elif typ == T_WANT:
            state.on_want(json.loads(payload.decode("utf-8")), ch)
        elif typ == T_HAVE:
            log.info("%s already has %s", ch.device, json.loads(payload.decode("utf-8")).get("sha256", "")[:12])
        elif typ == T_SKIP:
            m = json.loads(payload.decode("utf-8"))
            log.info("%s skipped %s: %s", ch.device, m.get("sha256", "")[:12], m.get("reason", ""))
        elif typ == T_ABORT:
            m = json.loads(payload.decode("utf-8"))
            state.on_abort(str(m.get("sha256", "")), str(m.get("reason", "")), ch)
        elif typ == T_RELAY_ASK:
            state.on_relay_ask(json.loads(payload.decode("utf-8")), ch)
        elif typ == T_RELAY_OK:
            state.on_relay_ok(json.loads(payload.decode("utf-8")), ch)
        elif typ == T_RELAY_NO:
            state.on_relay_no(json.loads(payload.decode("utf-8")), ch)
        elif typ == T_PEERS:
            on_peers(ch, json.loads(payload.decode("utf-8")), state)
        elif typ == T_PONG:
            ch.pongs += 1
            t4 = int(time.time() * 1000)
            pong = json.loads(payload.decode("utf-8")) if payload else {}
            t1, t2, t3 = pong.get("t1", 0), pong.get("t2", 0), pong.get("t3", 0)
            if t1 > 0 and t2 > 0 and t3 > 0:
                ch.clock_offset = ((t2 - t1) + (t3 - t4)) // 2
        else:
            log.warning("unknown frame type %d", typ)


def client_thread(sock: socket.socket, addr, cfg: Cfg, state: SyncState):
    # A short leash until the peer has said something. READ_TIMEOUT is sized for a link that is
    # simply idle, which a caller that has not yet declared itself is not; the absolute deadline
    # inside SecureChannel bounds the handshake as a whole, and this bounds each read within it.
    sock.settimeout(HANDSHAKE_READ_TIMEOUT)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    ch = None
    try:
        # The keys this caller may use, decided once the handshake has told us who it is: the
        # current key and the successor for anyone, an old key only for a device on its trust list.
        #
        # The schedule is read under the lock: rotation replaces cfg.keys while this runs (see
        # persist_schedule), and a schedule is only consistent as a whole.
        def psks(hs):
            with state.lock:
                sched = cfg.keys
            return state.trust.candidates(sched, hs.remote_static)

        ch = SecureChannel(sock, identity(), cfg.max_frame, psks=psks)
        hello = ch.read_hello()
        sock.settimeout(READ_TIMEOUT)          # it has spoken; the short leash was for silence
        role = hello.get("role")
        if role not in (None, "", "data"):
            # Pairing has a port of its own; on this one only a peer link or a data connection.
            raise ConnectionError("a %s connection is not served on this port" % role)
        if role == "data":
            # A data connection belongs to a link: its session has to be one we hold, held by the
            # same device, or a device admitted on one key could open streams in another's name.
            with state.lock:
                link = state.by_peer.get(ch.session or "")
            if link is None or link.remote_static != ch.remote_static:
                raise ConnectionError("a data connection for no link of this device")
            data_thread(ch, hello, state)
            return
        # Refuse to talk to ourselves. Both ends hold the same PSK, so the handshake succeeds and the
        # node would enrol itself as a peer, broadcasting to itself and comparing versions against
        # its own clips. This is the authority for that; the declared own_addresses are only a fast
        # path that catches it before a socket is opened. Nothing else can replace this rule: a name
        # that resolves to this machine looks like any other name, and only the session exchange
        # knows for certain. It is easy to arrange by accident, such as the same config copied onto a second PC,
        # a LAN address typed on the machine that owns it, or a name that resolves home, and a device
        # browsing the LAN it advertises on finds itself every single time.
        if ch.session and ch.session == session_id():
            # Answer the handshake anyway, then close. The dialler is this same process, and the
            # only way it can discover that is to read back a session it recognises. Closing without
            # replying left it blocked in its own read until the timeout, where an EOF is
            # indistinguishable from a peer that crashed, so it redialled itself forever on the
            # back-off ladder and reported the LAN as failing.
            try:
                ch.send_json(T_HELLO, {"v": PROTOCOL_VERSION, "clip_ts": 0, "clip_sha": "",
                                       **declaration(cfg)})
            except Exception:
                pass                           # it is closing regardless
            raise ConnectionError("that is this device")
        state.note_link(ch)
        ch.lan = bool(hello.get("lan", False))
        # The accepter answers with its own declaration, so both ends know who they are talking to.
        # clip_ts/clip_sha carry the local clip version so the peer can decide whether to catch us up.
        with state.lock:
            my_clip_ts, my_clip_sha = state.clip_ts, state.clip_sha
        ch.send_json(T_HELLO, {"v": PROTOCOL_VERSION,
                               "clip_ts": my_clip_ts, "clip_sha": my_clip_sha or "",
                               **declaration(cfg)})
        ch.limit = link_limit(cfg, ch)
        refusal = state.register(ch)
        if refusal is not None:
            # Announced, not just dropped: the peer dialled us, and a silent close is the thing its
            # redial logic cannot tell from a network fault.
            log.info("client %s (%s) refused: %s", addr[0], ch.device, refusal)
            ch.bye(refusal)
            return
        log.info("client %s connected (%s %s, id %s, %s link, file limit %d MB), %d online", addr[0],
                 ch.device, short_id(ch.session), short_id(ch.device_id), "lan" if ch.lan else "internet",
                 ch.limit // (1024 * 1024), state.online())
        send_keys(ch, state)
        broadcast_peers(state)
        state.catch_up(ch, int(hello.get("clip_ts", 0)), str(hello.get("clip_sha", "")))
        # The return value is not decoration on this path either. The goodbye that says "I am going
        # to sleep" very often arrives here, on a link the peer dialled, while the thread that would
        # otherwise redial it is the one in dial_thread, which never sees this frame. Dropping the
        # result on the floor would leave the dialler waking a phone that has just settled, with no
        # way to find out it had said so.
        state.note_bye(ch, serve(ch, cfg, state))
    except Exception as e:
        log.info("client %s (%s) dropped: %s", addr[0], ch.device if ch else "?", e)
    finally:
        if ch:
            state.unregister(ch)
        try:
            sock.close()
        except OSError:
            pass


def data_thread(ch: SecureChannel, hello: dict, state: SyncState):
    """
    One data connection we accepted (HELLO role=data, sha256=<file>).  Two modes:
      push : the peer sends CHUNK frames of a file we WANTed, then END
      pull : the peer sends PULL {ranges}; we stream CHUNKs of a file we have, then END
    Several of these run in parallel for one file, and the end that opened them decides how many.

    This is the *accepting* half. The other half, opening them, is SyncState._pull_worker and
    ._push_worker, and which of the two ends does which is settled by drives_transfer().
    """
    sha = str(hello.get("sha256", ""))
    # `pt` is set by the first CHUNK and by nothing else, so it is both "this connection turned out
    # to be a pusher" and the Partial on_push_close has to be told about. Deliberately not looked up
    # (and counted) at open, before either mode is known: a waiter opening a connection to PULL a
    # file we are relaying has no bearing on any push, and counting at open would let such a
    # connection hold `pt.streams` above zero and confuse "the last push stream is out", which
    # decides the re-ask, with an unrelated pull.
    #
    # A stream that has opened but not yet sent is therefore not counted, so a fast stream finishing
    # first can still look like "all streams closed, file incomplete". Nothing is lost when it does,
    # because the re-ask below is debounced by two seconds and re-checks pt.streams, and pt.keep() only
    # flushes the map, and the window is one disk read on the pushing side. The phone's
    # FileExchange.serveData is the same shape.
    pt = None
    # What this connection turned out to be, when it turned out to be nothing. A PULL identifies a
    # puller for good: it is a relay waiter fetching from us and it has no bearing on a transfer
    # coming *in*. Everything else that closes without a single CHUNK, including a connection that
    # said nothing at all, may have been a push that died before its first byte, and that case has
    # to reach on_stream_gone or the transfer stalls until the peer's next OFFER.
    was_pull = False
    clean = False
    fh = None                                    # this connection's own handle on the .part file
    try:
        while True:
            typ, payload = ch.recv()
            if typ == T_PULL:
                m = json.loads(payload.decode("utf-8"))
                was_pull = True                  # a puller, and never a push stream that failed
                state.serve_pull(sha, m.get("ranges") or [[0, 1 << 30]], ch)
                clean = True                     # our END went out; the peer closing now is normal
            elif typ == T_CHUNK:
                if pt is None:
                    pt = state.on_push_open(sha, ch)
                if state.is_aborted(sha):
                    # Our own fetch of it was called off. The answer goes to this pusher alone, and
                    # it speaks only for what this pusher sends us.
                    ch.send_json(T_ABORT, {"sha256": sha, "reason": "aborted"})
                    break
                if fh is None:
                    fh = pt.open_writer()
                # claim_first_chunk, not `len(pt.have) == 0` read under the lock and acted on after
                # it: eight streams reach their first write together and every one of them would
                # see an empty set. Same rule, same method, as the pull side (Partial docstring).
                was_first = pt.claim_first_chunk()
                state.on_chunk(pt, fh, payload)
                # On the first chunk, offer to the waiters we accepted so they can start pulling
                # while we are still receiving: the whole difference between relaying and storing
                # and forwarding is that this does not wait for the last chunk.
                if was_first and sha in state.relay_accepted:
                    state.early_offer_to_waiters(sha, pt)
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
        if not clean:
            log.info("data connection from %s (%s) dropped: %s", ch.device, sha[:12], e)
    finally:
        if fh is not None:
            try:
                fh.close()                       # before on_push_close, which may finalize the file
            except OSError:
                pass
        if pt is not None:
            state.on_push_close(pt, ch, clean)
        elif not was_pull:
            # Opened, pushed nothing, never said it was pulling: this must not pass in silence. It
            # is not counted as a stream, since that is what on_push_open is for; it only arms the same
            # debounced re-ask, so eight streams failing before their first byte are one WANT and
            # not a stall.
            state.on_stream_gone(sha, ch)
        try:
            ch.sock.close()
        except OSError:
            pass


def exclusive_bind(sock: socket.socket):
    """Ask for sole ownership of the port this socket is about to bind. Call before bind().

    **Never SO_REUSEADDR on Windows.** The name is the same as the POSIX one and the meaning is not:
    Microsoft's own page says a second socket setting SO_REUSEADDR "can forcibly bind to a port in
    use by another socket", after which "the behavior for all sockets bound to that port is
    indeterminate", and that "no special privileges are required to use this option"
    (https://learn.microsoft.com/en-us/windows/win32/winsock/using-so-reuseaddr-and-so-exclusiveaddruse).
    The hijack needs the *first* binder to have opted in, which is exactly what
    `setsockopt(SO_REUSEADDR, 1)` here would do; on Windows Server 2003 and later the same table
    shows first=SO_REUSEADDR/wildcard, second=SO_REUSEADDR/wildcard as "Success", so setting it
    would hold the door open for that hijack. CPython reaches the same conclusion and cites the
    same page: `socket.create_server` sets SO_REUSEADDR only when `os.name not in ('nt', 'cygwin')`
    (Lib/socket.py).

    SO_EXCLUSIVEADDRUSE is not merely the Windows spelling of SO_REUSEADDR; it is stronger than
    doing nothing. With no option at all, a second bind to *our* port on a *specific* interface
    still succeeds ("Default wildcard" x "Default specific" = Success in the Server 2003+ table);
    with the exclusive flag on our wildcard bind it is refused. It needs no privilege on anything
    newer than Windows XP, and the checks run on both stacks for a dual-stack wildcard bind, which
    is what this socket is.

    The constant is registered only under `#ifdef SO_EXCLUSIVEADDRUSE`, i.e. on Windows only
    (cpython commit 42851ab, Modules/socketmodule.c); CPython's own test helper guards it with
    `hasattr(socket, 'SO_EXCLUSIVEADDRUSE')` and notes "(i.e. on Windows)"
    (Lib/test/support/socket_helper.py). Hence the getattr. The fallback is deliberately *not*
    SO_REUSEADDR-on-Windows: if the constant were ever missing here, doing nothing is safe (the
    Windows default already refuses a second wildcard bind) and SO_REUSEADDR is not.
    """
    opt = getattr(socket, "SO_EXCLUSIVEADDRUSE", None)
    if opt is not None:
        sock.setsockopt(socket.SOL_SOCKET, opt, 1)
    elif os.name != "nt" and hasattr(socket, "SO_REUSEADDR"):
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)


def server_thread(cfg: Cfg, state: SyncState):
    # Retried, and only because of the exclusive flag. The same Microsoft page warns that a socket with
    # SO_EXCLUSIVEADDRUSE set "cannot necessarily be reused immediately after socket closure":
    # if the listener accepted a connection and was then closed, the port stays taken "until the
    # original connection becomes inactive". The settings window restarts this service by killing
    # the old process and starting a new one within the same second, which is precisely that case.
    # Without the retry the exclusive flag would have traded a rare hijack for a routine failure to
    # come back; ten seconds is far more than a closing TCP connection needs and far less than a
    # user waits before deciding ClipSync is broken.
    deadline = time.monotonic() + 10
    while True:
        # A fresh socket per attempt: a socket whose bind failed is not documented to be reusable,
        # and one file descriptor per retry is not worth the question.
        srv = socket.socket(socket.AF_INET6, socket.SOCK_STREAM)
        srv.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 0)
        exclusive_bind(srv)
        try:
            srv.bind(("::", cfg.port))
            srv.listen(LISTEN_BACKLOG)
            break
        except OSError as e:
            srv.close()
            if time.monotonic() < deadline:
                log.info("port %d still busy (%s); retrying", cfg.port, e)
                time.sleep(0.5)
                continue
            # Logged loudly and fatal on purpose: under pythonw.exe there is no console to show a
            # silent failure, and a service that kept running with a clipboard listener and an mDNS
            # advertisement but no listening socket would look alive while being useless.
            log.error("cannot listen on [::]:%d (%s); another instance, or the port is taken. Exiting.",
                      cfg.port, e)
            os._exit(1)
    log.info("listening on [::]:%d", cfg.port)
    # Bounded, with no queue of our own. A bare thread per connection let anyone who could open
    # sockets decide how many threads this process has, and a queue in this process would let an
    # unauthenticated caller put unbounded work in front of a real peer. The executor caps how many
    # run at once and the semaphore caps how many are admitted at all, because a
    # ThreadPoolExecutor's own queue is unbounded, so the cap has to be taken before submitting.
    # A ceiling for a flood of sockets rather than for real use; see MAX_INBOUND.
    pool = ThreadPoolExecutor(max_workers=MAX_INBOUND, thread_name_prefix="clipsync-inbound")
    slots = threading.Semaphore(MAX_INBOUND)

    def serve_one(s, a):
        try:
            client_thread(s, a, cfg, state)
        finally:
            slots.release()

    while True:
        # A slot first, then the accept. With every slot taken, the next connection waits in the
        # listen backlog until a transfer ends and frees one, rather than failing and costing its
        # sender a round of retries. The wait has limits of its own: the caller gives up after its
        # handshake timeout, and with the backlog full the system turns the rest away.
        if not slots.acquire(blocking=False):
            log.info("%d inbound connections; holding new ones until one ends", MAX_INBOUND)
            slots.acquire()
        try:
            sock, addr = srv.accept()
        except OSError as e:
            slots.release()
            # Caught rather than left to propagate: a transient accept failure, such as running out of descriptors or
            # a connection reset between the SYN and the accept, must not kill this loop, or every
            # future inbound connection dies with it while the service looks like it is still running.
            log.warning("accept failed: %s", e)
            time.sleep(1)
            continue
        try:
            pool.submit(serve_one, sock, addr)
        except RuntimeError as e:
            slots.release()
            log.warning("refusing %s: %s", addr[0], e)
            try:
                sock.close()
            except OSError:
                pass


# ----------------------------------------------------------------------------- client role
DIAL_RETRY_MIN = 5         # seconds before re-dialling a peer that would not answer
DIAL_RETRY_MAX = 300       # ... doubling to here, per peer, so one dead name does not slow the rest
DIAL_DEFER_POLL = 5        # how often a deferred target checks whether the route that beat it is up


def on_lan(sock: socket.socket) -> bool:
    """
    Is the far end of this socket on a local network?

    Decides which of the two file-size limits applies, so it has to be decided by the dialler; an
    inbound client tells us, but there is nobody to ask on the way out.

    Private, unique-local and link-local addresses are LAN; everything else is treated as the
    internet. This is deliberately the conservative direction: a peer on the same LAN reached at a
    *global* IPv6 address is called "internet" and gets the smaller limit, which costs a large
    transfer that would have been allowed. The opposite error would push a 100 MB file over a
    metered link. The Android side applies the same ranges and also counts an address on one of
    its own interface prefixes, which catches a global IPv6 address on the same LAN; doing that
    here needs per-interface prefixes that local_addresses() does not collect.
    """
    try:
        ip = ipaddress.ip_address(sock.getpeername()[0].split("%")[0])
    except (OSError, ValueError, IndexError):
        return False
    return ip.is_private or ip.is_link_local or ip.is_loopback


def dial_thread(peer: str, cfg: Cfg, state: SyncState):
    """
    Keep one outbound connection to one listed peer.

    This gives the PC an outbound client role symmetric to Android's: without it, only whichever side
    happens to accept can ever find the other, so a PC could not reach a phone and two PCs could not
    find each other at all. One thread per peer, with its own back-off, because a peer that is
    switched off must not slow down the redial of one that is merely rebooting: a shared back-off
    would let any single dead target hold up everything else.

    A connection that comes up is an ordinary client of `state`, indistinguishable from an inbound
    one from there on: the same SecureChannel, the same registry, the same broadcast. Only the
    handshake differs, and only in which half of it this end performs.
    """
    # Checked once, not each round: `own` is one of the fields of cfg that never changes while the
    # process runs (only the three key fields do; see Cfg), and Apply restarts the service anyway.
    if is_self(peer, cfg.own):
        log.info("not dialling %s: that is this PC", peer)
        return
    backoff = DIAL_RETRY_MIN
    # The node the last handshake on this target reached. The link is gone by the time this loop
    # asks what its silence means, so the session has to outlive it, being the only handle on
    # state.idle_peers, which is keyed by peer and not by target precisely because a target is not
    # who you reach.
    last_peer_session = None
    while True:
        ch = None
        defer = None
        try:
            sock = socket.create_connection((peer, cfg.port), timeout=10)
            sock.settimeout(HANDSHAKE_READ_TIMEOUT)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            lan = on_lan(sock)
            # Outbound: use the current PSK. The accepter tries its old keys for a device on their
            # trust lists, so even if we are behind by a rotation, it will still let us in.
            #
            # Read here, inside the loop and inside the lock, and deliberately not hoisted out: this
            # thread outlives any number of rotations, and reading it once at start-up would leave
            # it offering a key the rest of the network has since retired.
            with state.lock:
                psk = cfg.psk
            ch = SecureChannel(sock, identity(), cfg.max_frame, initiator=True, psk=psk)
            # The dialler declares first and the accepter answers.
            with state.lock:
                my_clip_ts, my_clip_sha = state.clip_ts, state.clip_sha
            ch.send_json(T_HELLO, {"v": PROTOCOL_VERSION, "lan": lan,
                                   "clip_ts": my_clip_ts, "clip_sha": my_clip_sha or "",
                                   **declaration(cfg)})
            reply = ch.read_hello()
            sock.settimeout(READ_TIMEOUT)      # it has spoken; the short leash was for silence
            if ch.session and ch.session == session_id():
                log.info("%s is this PC; not dialling it again", peer)
                return
            last_peer_session = ch.session
            state.note_link(ch)
            ch.lan = lan
            ch.limit = link_limit(cfg, ch)
            refusal = state.register(ch)
            if refusal is not None:
                # This name reaches a peer another route already holds. Say so and defer below,
                # rather than connecting and handshaking every back-off interval to re-learn it.
                log.info("%s is %s [%s] by another name, closing this link", peer, ch.device,
                         short_id(ch.session))
                ch.bye(refusal)
                defer = ch.session
            else:
                log.info("dialled %s (%s %s, id %s, %s link, file limit %d MB), %d online", peer,
                         ch.device, short_id(ch.session), short_id(ch.device_id),
                         "lan" if ch.lan else "internet", ch.limit // (1024 * 1024), state.online())
                backoff = DIAL_RETRY_MIN
                send_keys(ch, state)
                broadcast_peers(state)
                # Symmetric with the inbound path: tell the peer whatever it is behind on. Without
                # this an outbound link delivers nothing until the next local copy, which reads as a
                # link that works in one direction only.
                state.catch_up(ch, int(reply.get("clip_ts", 0)), str(reply.get("clip_sha", "")))
                reason = serve(ch, cfg, state)
                state.note_bye(ch, reason)
                if reason == BYE_IDLE:
                    # It has gone to sleep on purpose, and it dials out the moment its screen comes
                    # on, so this PC is always listening; waiting costs nothing and a redial costs a
                    # wake-up on a phone that has just settled.  Not the deferral path either: there
                    # is no winning link to wait on, so that loop would find nothing holding the node
                    # and dial again at its poll interval.  The back-off itself is set below, from
                    # idle_peers rather than from here, because the goodbye may just as well have
                    # arrived on an inbound link this thread knows nothing about.
                    log.info("%s is idle; leaving it alone until it comes back", peer)
                elif reason is not None:
                    # It closed us deliberately, most often a duplicate link, because it reached
                    # us by another route as well. Redialling would rebuild exactly what it just
                    # discarded.
                    defer = ch.session
        except Exception as e:
            log.info("dial %s: %s", peer, e)
            # This is the one branch that is a *fault*: a timeout, a refusal, a name that will not
            # resolve, or a link that died without saying anything. A device that will not answer at
            # all is not merely asleep, so any idle claim against it is stale and has to go;
            # otherwise a peer that was switched off while idle would sit at the maximum back-off
            # for the life of this process, with the last thing it ever said standing in for the
            # real reason it is unreachable.
            if not (ch is not None and ch.superseded):
                state.not_idle(last_peer_session)
        finally:
            if ch is not None:
                state.unregister(ch)
                try:
                    ch.sock.close()
                except OSError:
                    pass
        if ch is not None and ch.superseded:
            defer = ch.session          # closed from the accept side as the duplicate; see above
        if last_peer_session and state.is_idle(last_peer_session):
            # It said it was going to sleep, as asked of idle_peers and not of this link, because the
            # goodbye may have arrived on an inbound one this thread never sees. A long wait, not
            # silence: suppressing the dial outright would be cheaper still and would leave a peer
            # switched off while idle reading as idle for ever, since the only things that clear the
            # claim are a handshake and a failed dial. Redialling at the slowest rate buys a state
            # that corrects itself instead of one that needs a timeout to babysit it.
            backoff = DIAL_RETRY_MAX
        if defer:
            # A deferral, not a surrender. This target reaches a peer that is already connected
            # by another route, so stop dialling it, but only while that route is up. Returning
            # outright here instead would leave a name that lost the tiebreak once never dialled
            # again, and the peer unreachable the moment the winning route died.
            log.info("%s: deferring while %s is connected another way", peer, short_id(defer))
            # Sleep first, so a winner that dies in the same instant cannot turn this into a spin.
            while True:
                time.sleep(DIAL_DEFER_POLL)
                if not state.holds(defer):
                    break
            log.info("%s: that route is gone, dialling again", peer)
            backoff = DIAL_RETRY_MIN
            continue
        time.sleep(backoff)
        backoff = min(backoff * 2, DIAL_RETRY_MAX)


def client_role_thread(cfg: Cfg, state: SyncState):
    """
    One dialler per listed peer.

    Still only the *listed* ones: this PC advertises but does not browse, so it finds a phone on the
    LAN by being found rather than by looking. That is enough for the pair to connect, since only one of
    two nodes has to do the finding, and it is the remaining asymmetry between the two platforms.
    """
    for peer in cfg.peers:
        threading.Thread(target=dial_thread, args=(peer, cfg, state), daemon=True,
                         name="clipsync-dial-%s" % peer).start()


# ----------------------------------------------------------------------------- mDNS (LAN fallback path)
MDNS_TYPE = "_clipsync._tcp.local."
MDNS_SCAN = 5              # seconds between local-address rescans (local only, cheap)


def local_addresses():
    """All non-loopback unicast addresses of this host (IPv4 + IPv6), packed."""
    out = []
    try:
        infos = socket.getaddrinfo(socket.gethostname(), None)
    except socket.gaierror:
        return out
    for family, _, _, _, sockaddr in infos:
        try:
            ip = ipaddress.ip_address(sockaddr[0].split("%")[0])
        except ValueError:
            continue
        if ip.is_loopback or ip.is_multicast or ip.is_unspecified:
            continue
        # 169.254/16 means the adapter never got a lease. Nothing can reach us there, and it would
        # otherwise be advertised *first*: the ranking below only demotes link-local for IPv6, so
        # an APIPA address counts as a plain IPv4 one. (fe80::/10 is kept but ranked last; it is
        # at least usable by a device on the same segment.)
        if ip.version == 4 and ip.is_link_local:
            continue
        if ip.packed not in out:
            out.append(ip.packed)
    # IPv4 first (most reliable on a LAN), then global IPv6, link-local last
    def rank(p):
        ip = ipaddress.ip_address(p)
        return (0 if ip.version == 4 else (2 if ip.is_link_local else 1), p)
    out.sort(key=rank)
    return out


def mdns_thread(cfg: Cfg):
    """
    Advertise _clipsync._tcp on every network this PC is attached to.

    One cadence, on one thread: "what are my addresses?" is local and instant, so it is asked every
    MDNS_SCAN seconds and is the only thing that drives the advertisement. There is no hub to
    arbitrate against and nothing here waits on a resolver.
    """
    try:
        from zeroconf import IPVersion, ServiceInfo, Zeroconf
    except ImportError:
        log.warning("mDNS disabled: 'zeroconf' not installed (pip install zeroconf)")
        return
    host = node_name()
    # The device name, and nothing added to it. Android advertises Build.MODEL, the same string it
    # puts in HELLO's `device`, so one LAN shows one naming convention and the browse results look
    # like they come from one product.
    #
    # Unadorned is also the right convention to share. The service type already says what the
    # service is, so a prefix such as "ClipSync on" would repeat it in the one field that exists to
    # say *which* device; and the instance name is what the peer sheet shows and what the dialler
    # keys a target by, so it wants to read like a device, not like a sentence.
    name = host
    # `v` is published and, on THIS service type, read by nobody, so it is stated plainly rather than
    # left as a field that looks like a negotiation.  This end never browses _clipsync._tcp at all
    # (there is no ServiceBrowser for it anywhere in this file); Android browses it, and its dialler
    # keys targets by instance name without consulting the TXT record.  A version disagreement is
    # therefore found at HELLO, one connection later, which is cheap: nobody is standing there
    # waiting on it.
    #
    # Kept rather than deleted, and the reason is not inertia.  A TXT key is free to send and cannot
    # be added retroactively to builds already installed, so removing it would mean any future
    # filter could only be applied to peers running a build that came after the decision, which is
    # exactly backwards, since the peers worth filtering are the old ones.  The same key on
    # _clipsync-pair._tcp already earns its keep (clipsync_pair.TXT_VERSION), where the cost of
    # finding out at HELLO instead is a person who has typed a nine-digit code for nothing.
    props = {"v": str(PROTOCOL_VERSION)}

    zc = None
    info = None
    published = None            # the address set currently being advertised

    def stop(why=None):
        nonlocal zc, info, published
        if zc is None:
            return
        try:
            if info is not None:
                zc.unregister_service(info)
            zc.close()
        except Exception as e:
            log.warning("mDNS teardown: %s", e)
        if why:                 # a republish passes no reason: it is not an outage
            log.info("mDNS advertising stopped (%s)", why)
        zc, info, published = None, None, None

    def publish(addrs):
        """(Re)announce on `addrs`, from a Zeroconf bound to the interfaces that exist right now."""
        nonlocal zc, info, published
        again = published is not None       # read it before stop() clears it
        # A Zeroconf instance binds its sockets when it is created, so an adapter that comes up
        # later is invisible to it, so re-registering on the old instance would keep announcing on
        # the old sockets only. Recreating it is what makes a new network actually see us.
        stop()
        try:
            zc = Zeroconf(ip_version=IPVersion.All)
        except Exception as e:
            log.warning("mDNS dual-stack init failed (%s), retrying IPv4 only", e)
            zc = Zeroconf(ip_version=IPVersion.V4Only)
        info = ServiceInfo(MDNS_TYPE, f"{name}.{MDNS_TYPE}", addresses=addrs, port=cfg.port,
                           properties=props, server=f"{host}.local.")
        zc.register_service(info, allow_name_change=True)
        published = addrs
        # Two wordings, because the two events mean different things to someone reading the log:
        # the first is "the LAN path is up", a later one is "the network moved and we followed it".
        if again:
            log.info("mDNS re-advertising %s after a network change (%d addresses)", name, len(addrs))
        else:
            log.info("mDNS advertising %s on port %d (%d addresses)", name, cfg.port, len(addrs))

    seen = None
    while True:
        try:
            addrs = local_addresses()
            # Announce only once two consecutive scans agree. The scheduled task fires at logon,
            # when adapters are still coming up and the first enumeration is usually short a few
            # addresses; announcing that set would advertise a PC that is not reachable at some of
            # them, and would miss the network that appears a second later. Waiting for the list to
            # settle costs one scan when the network is already up, and exactly as long as it takes
            # when it is not.
            settled = addrs == seen
            seen = addrs

            if addrs and settled and addrs != published:
                publish(addrs)
        except Exception as e:
            log.warning("mDNS error: %s", e)
        time.sleep(MDNS_SCAN)


# ----------------------------------------------------------------------------- key rotation scheduler
ROTATION_CHECK_INTERVAL = 30   # seconds, same cadence as Android's heartbeat


def check_rotation(state: SyncState):
    """The rotation clock, called every ~30 s. Mirrors KeyRotation.checkRotation()."""
    if not state.rotate:
        return
    with state.keys_lock:
        s = state.schedule
        if not s.psk:
            return
        now = int(time.time() * 1000)
        phase = s.phase(now)
        nxt = None
        if phase == "pre_retired":
            if not s.next:
                successor = random_psk_hex()
                nxt = s.with_next(successor)
                log.info("rotation: generated successor %s, announcing to peers", short_key(successor))
        elif phase == "due":
            nxt = s.promoted(now)
            log.info("rotation: promoted successor to current key %s", short_key(nxt.psk))
        elif phase == "stranded":
            nxt = s.extended()
            log.info("rotation: no peer agreed, extending deadline by %dh",
                     EXTEND_MS // 3600_000)
        if nxt is not None:
            state.persist_schedule(nxt)
    if nxt is not None:
        announce_keys(state)


def rotation_thread(state: SyncState):
    """A daemon thread that periodically checks whether a rotation action is due."""
    while True:
        try:
            check_rotation(state)
        except Exception as e:
            log.warning("rotation check failed: %s", e)
        time.sleep(ROTATION_CHECK_INTERVAL)


# ----------------------------------------------------------------------------- heartbeat
def heartbeat_thread(state: SyncState):
    """PING every link every HEARTBEAT_INTERVAL, and run the folder housekeeping while we are here.

    Sending PINGs, and not only answering them, is what lets the four-timestamp offset calculation
    in the PONG branch of `serve()` run; without it the clock offset between two PCs stays zero,
    and version comparison then simply believes whichever machine's clock is ahead. And a link that
    dies without closing (a cable pulled, a laptop lid shut) would otherwise be noticed only when
    READ_TIMEOUT expires ninety seconds later; a ping that fails is a dead link found in thirty.

    prune rides along because its only other caller is receiving a file, so a PC that only ever
    sends would keep everything for ever, and `keep_hours` would be a setting that does nothing on
    it.
    """
    while True:
        time.sleep(HEARTBEAT_INTERVAL)
        with state.lock:
            targets = list(state.clients)
        for c in targets:
            try:
                c.send_json(T_PING, {"t1": int(time.time() * 1000)})
            except Exception:
                # Close it: the thread that owns this link is blocked in recv(), and closing the
                # socket is what makes that return and the link get rebuilt. Nothing else notices.
                try:
                    c.sock.close()
                except OSError:
                    pass
        try:
            state.cache.prune(state.keep_paths())
        except Exception as e:
            log.info("prune failed: %s", e)


def say_goodbye(state: SyncState):
    """Tell every peer we are going, on the way out.

    Without it each of them waits out a full READ_TIMEOUT before deciding we are gone, and in the
    meantime keeps handing clips to a socket nobody is reading. Five lines to turn ninety seconds
    of a peer talking to a corpse into an immediate, deliberate close.
    """
    with state.lock:
        targets = list(state.clients)
    for c in targets:
        try:
            c.bye("shutting down")
        except Exception:
            pass


# ----------------------------------------------------------------------------- main
_MUTEX = []            # the single-instance handle, held for the life of the process


def single_instance() -> bool:
    """Take the named mutex that says "the ClipSync service is running here".

    Four things can start this service: the scheduled task at logon, the installer, the settings
    window's Apply, and a person double-clicking it, and two of them running at once is not
    harmless. Both register a clipboard listener, so every copy is read twice and broadcast twice;
    both build a FileCache over the same folder, so each one's prune deletes the other's `.part`
    files mid-transfer. The exclusive bind of the listening socket is not enough of a guard,
    because the loser would only exit after it had already done the damage.

    Returns False when another instance holds it. A failure to create one at all is not treated as
    a refusal: being unable to tell is not a reason not to run.

    This is a *coordination* check, not a security boundary: Microsoft's CreateMutexW page points
    out that anyone can create the name first and keep an application from starting. The thing that
    actually guarantees one listener is the exclusive bind in server_thread(); the mutex only exists
    so that the second instance stops before it has registered a clipboard listener and started
    pruning the other one's .part files.
    """
    error_already_exists = 183                  # ERROR_ALREADY_EXISTS
    error_access_denied = 5                     # ERROR_ACCESS_DENIED
    kernel32.CreateMutexW.restype = wt.HANDLE
    kernel32.CreateMutexW.argtypes = [wt.LPVOID, wt.BOOL, wt.LPCWSTR]
    # `Global\`, with no `Local\` fallback. Such a fallback is for a privilege check that does not
    # apply here: SeCreateGlobalPrivilege gates "the creation of a file-mapping object
    # or symbolic link object in the global namespace", and "the privilege check is limited to the
    # creation of these objects"
    # (https://learn.microsoft.com/en-us/windows/win32/termserv/kernel-object-namespaces). A mutex is
    # neither, so an ordinary interactive user can create one in Global\ and a fallback could only
    # ever fire for some *other* reason, in which case dropping to a per-session name would answer a
    # different question than the one being asked. And the question is machine-wide: the port is, the
    # config file is, files_dir is. Two sessions on one PC (fast user switching) are exactly the case
    # the per-session namespace would have hidden.
    #
    # get_last_error(), not GetLastError(): kernel32 is loaded with use_last_error=True, so ctypes
    # keeps a private copy of the thread's last-error and hands it back here
    # (https://docs.python.org/3/library/ctypes.html#ctypes.get_last_error). It has to be read
    # immediately after the call, before any other ctypes call can overwrite it; hence the next line.
    h = kernel32.CreateMutexW(None, False, "Global\\ClipSyncService")
    err = ctypes.get_last_error()
    if h:
        # "If the mutex is a named mutex and the object existed before this function call, the
        # return value is a handle to the existing object, and GetLastError returns
        # ERROR_ALREADY_EXISTS", so a non-NULL handle plus that code is the whole test.
        if err == error_already_exists:
            return False
        # Held for the life of the process and never released: bInitialOwner is False, so this
        # process never *owns* the mutex, it merely keeps the named object alive. No leak is
        # possible across runs, since "the system closes the handle automatically when the process
        # terminates. The mutex object is destroyed when its last handle has been closed"
        # (https://learn.microsoft.com/en-us/windows/win32/api/synchapi/nf-synchapi-createmutexw),
        # which covers the crash and the kill as well as the tidy exit. The list is only here to
        # keep the handle referenced so nothing collects it.
        _MUTEX.append(h)
        return True
    if err == error_access_denied:
        # The name exists and belongs to someone else's logon session: CreateMutexW gives a new
        # mutex the creator's default DACL, so this is another *account* already running ClipSync
        # on this PC rather than a missing privilege. It is still "one is already running".
        log.error("a ClipSync service is already running under another account on this PC")
        return False
    return True


def startup_report(cfg: Cfg, state: SyncState):
    """One line naming the facts that otherwise fail silently.

    Every one of these presents as "it just does not work, and there is nothing in the log": a key
    whose age is unknown so rotation never fires, a ring entry nothing can parse, a `data_out`
    nobody honours, two PCs on one LAN invisible to each other because this end advertises but does
    not browse, a files_dir that grows for ever when nothing prunes it. Printing them costs a
    directory scan at start-up.
    """
    s = state.schedule
    now = int(time.time() * 1000)
    age = max(0, now - s.since) // 60000
    ring = len(s.old)
    drift = audit_hello_sent({"v": PROTOCOL_VERSION, "clip_ts": 0, "clip_sha": "", "lan": False,
                              **declaration(cfg)})
    if drift:
        log.warning("hello audit: %s", drift)
    try:
        files = [e for e in os.scandir(cfg.files_dir) if e.is_file()]
        used = sum(e.stat().st_size for e in files)
    except OSError:
        files, used = [], 0
    log.info("config: key %s age %dh%02dm (rotate %s, next %s), ring %d old key(s), "
             "listening [::]:%d, data_out %s, discovery %s, files_dir %s (%.1f MB, %d files, "
             "prune every %ds, keep %sh / %s MB)",
             short_key(s.psk), age // 60, age % 60, "on" if state.rotate else "off",
             short_key(s.next) if s.next else "none", ring, cfg.port,
             declaration(cfg).get("data_out"),
             "advertise only (this end does not browse)" if cfg.discovery else "off",
             cfg.files_dir, used / (1024 * 1024), len(files), HEARTBEAT_INTERVAL,
             cfg.keep_hours or "forever", cfg.keep_max_bytes // (1024 * 1024) or "unlimited")
    if state.rotate and s.psk and now - s.since < PRE_RETIRE_MS:
        log.info("rotation: nothing due for another %dh",
                 (PRE_RETIRE_MS - (now - s.since)) // 3600_000)


def main():
    if not single_instance():
        log.error("another ClipSync service is already running; this one is exiting")
        return
    cfg = Cfg()
    state = SyncState(cfg, FileCache(cfg))
    # First line of every run. The session is per-process (see clipsync_node), so this is what ties
    # every later "client <session> connected" in this file to the run it belongs to. Reading the
    # identity here makes the key on first start, before anything dials or listens.
    log.info("ClipSync %s, session %s, id %s (protocol %d)", node_name(), short_id(session_id()),
             device_id(), PROTOCOL_VERSION)

    # A key with no recorded start date is 55 years old by arithmetic and zero seconds old by
    # intent, and schedule_from_raw resolves that to "now" in memory only, so every restart would
    # reset the clock and a rotation window that needs 12 hours would never be reached. Write it
    # down once.
    # Here and not in clipsync_config, which must stay free of side effects.
    if cfg.psk_hex and int(read_config().get("psk_since", 0) or 0) == 0:
        state.persist_schedule(cfg.keys)      # cfg.keys.since is already now
        log.info("key age was unknown; recorded as starting now")
    startup_report(cfg, state)

    # The rotation thread runs unconditionally; the check inside is what skips when rotate is off.
    threading.Thread(target=rotation_thread, args=(state,), daemon=True, name="clipsync-rotation").start()
    threading.Thread(target=heartbeat_thread, args=(state,), daemon=True, name="clipsync-heartbeat").start()
    # BYE on the way out, for every ordinary exit. Registered before the network starts so that a
    # failure during start-up still says goodbye to whatever did connect.
    atexit.register(say_goodbye, state)
    for _sig in (signal.SIGINT, signal.SIGTERM):
        try:
            signal.signal(_sig, lambda *_a: sys.exit(0))
        except (ValueError, OSError):
            pass                              # not the main thread, or not supported here

    def start_network():
        threading.Thread(target=server_thread, args=(cfg, state), daemon=True).start()
        if cfg.discovery:
            threading.Thread(target=mdns_thread, args=(cfg,), daemon=True).start()
        if cfg.direct and cfg.peers:
            client_role_thread(cfg, state)

    # Reading the clipboard can mean writing a screenshot to disk, and handling the result means
    # hashing a file that may be 100 MB, none of which belongs on the thread that pumps the
    # window's messages. A listener window that stops answering is one Windows may drop from the
    # clipboard chain, and it would stall every other message besides. So the callback does the one
    # thing it must do quickly: note that something changed.
    changed = queue.Queue()

    def wndproc(hwnd, msg, wparam, lparam):
        if msg == WM_CLIPBOARDUPDATE:
            changed.put(None)
            return 0
        return user32.DefWindowProcW(hwnd, msg, wparam, lparam)

    def clipboard_worker():
        while True:
            changed.get()
            # Several updates in a row need one read, not one each: an app that writes text and
            # then an image raises two, and only the final state is worth sending.
            while True:
                try:
                    changed.get_nowait()
                except queue.Empty:
                    break
            # Our own write, recognised without opening the clipboard or writing a screenshot file.
            if state.is_own_write():
                continue
            try:
                item = clipboard_read(cfg)
                if item is not None:
                    state.on_local_change(item)
            except Exception as e:
                log.warning("clipboard read failed: %s", e)

    threading.Thread(target=clipboard_worker, daemon=True, name="clipsync-clipboard").start()

    proc = WNDPROC(wndproc)  # keep a reference alive
    wc = WNDCLASSW()
    wc.lpfnWndProc = proc
    wc.hInstance = kernel32.GetModuleHandleW(None)
    wc.lpszClassName = "ClipSyncListener"
    if not user32.RegisterClassW(ctypes.byref(wc)):
        raise ctypes.WinError(ctypes.get_last_error())
    hwnd = user32.CreateWindowExW(0, wc.lpszClassName, "ClipSync", 0, 0, 0, 0, 0,
                                  HWND_MESSAGE, None, wc.hInstance, None)
    if not hwnd:
        raise ctypes.WinError(ctypes.get_last_error())
    if not user32.AddClipboardFormatListener(hwnd):
        raise ctypes.WinError(ctypes.get_last_error())
    log.info("clipboard listener ready, files go to %s", cfg.files_dir)

    # Only now: a device that connects can immediately be sent a clip, and answering one means
    # writing this PC's clipboard, so the listener window has to exist first. The network side
    # needs no delay of its own; the listening socket is a wildcard bind and serves interfaces
    # that appear later anyway, and the mDNS advertiser waits for the address list to settle.
    # start_delay remains for the one case that still wants it: a PC whose DDNS record is published
    # by something else at boot, where dialling before the record exists costs a full back-off
    # ladder of failures before the first success.
    if cfg.start_delay > 0:
        log.info("network start delayed by %ds", cfg.start_delay)
        t = threading.Timer(cfg.start_delay, start_network)
        t.daemon = True     # a pending delay is not a reason the service cannot be stopped
        t.start()
    else:
        start_network()

    msg = wt.MSG()
    while user32.GetMessageW(ctypes.byref(msg), None, 0, 0) > 0:
        user32.TranslateMessage(ctypes.byref(msg))
        user32.DispatchMessageW(ctypes.byref(msg))


def run():
    """
    The service's entry point, shared by `pythonw clipsync.py` and `ClipSync.exe --service`.

    The same `sys.stderr is None` that the handler list above is built around has a second
    consequence, and this is it: the default excepthook prints an uncaught traceback to sys.stderr,
    and in a windowless process there is nowhere for it to go. Left uncaught, any `raise` in main(),
    such as the WinError()s around the listener window or an unreadable config, would end the
    process leaving nothing behind but a missing service. One catch-all puts them in the file
    instead.

    Re-raised afterwards, so nothing about the exit code or a console run changes; the only effect
    is that the traceback exists somewhere.
    """
    try:
        main()
    except SystemExit:
        raise
    except BaseException:
        log.exception("ClipSync is stopping on an unhandled error")
        raise


if __name__ == "__main__":
    run()
