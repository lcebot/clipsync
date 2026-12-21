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
             15 PAIR_ASK  16 PAIR_KEY {psk,port,name,type}
             17 RELAY_ASK {sha256,size}  18 RELAY_OK {sha256}  19 RELAY_NO {sha256,reason}
             20 PEERS {peers: [{session,device,name,type,persistent,battery,lan,limit}]}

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
device can find it with nothing configured at all.
`own_addresses` is the other side of `peers`: the names that point at THIS machine, which is how
it recognises itself and refuses to dial itself.  The network side starts `start_delay` seconds
after logon, which is 0 by default.
"""
import ctypes
import ctypes.wintypes as wt
import dataclasses
import hashlib
import ipaddress
import json
import logging
import os
import pathlib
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
from clipsync_config import (LOG_PATH, Cfg, is_self, Schedule,  # noqa: E402
                             save_schedule, read_config, random_psk_hex,
                             short_key, check_psk, EXTEND_MS, PRE_RETIRE_MS)
import clipsync_config   # noqa: E402
from clipsync_image import bmp_to_png, png_and_dib   # noqa: E402
from clipsync_net import exclusive_bind, local_addresses   # noqa: E402
from clipsync_node import declaration, device, identity, node_name, session_id, short_id   # noqa: E402
# Frame types, the key schedule and SecureChannel, so that clipsync_pair.py can speak the protocol
# without importing this module and its side effects.  A star import, unusually, because these are
# the protocol's vocabulary and the whole file refers to them unqualified, which is what `__all__`
# over there is there to keep honest.
from clipsync_proto import *   # noqa: E402,F403
from clipsync_transfer import (ABORTED, FAILED, GroupFetch, Offer, Partial, Transfers, guess_mime,  # noqa: E402
                               local_ts, same_peer, sha256_file, unique_path)
from clipsync_trust import TrustList   # noqa: E402

LOG_MAX_BYTES = 128 * 1024  # roll clipsync.log over at this size; see RotatingLog
# Workaround for the Windows screenshot tool (Snipping Tool, Win+Shift+S), which writes each capture
# to the clipboard in two separate sessions about a tenth of a second apart. Identical copies closer
# together than this count as one, so a capture goes out once; a person copying something again
# because a peer missed it does so seconds later and is unaffected. See SyncState.on_local_change.
REPEAT_COPY_WINDOW_S = 1.0
# Another program may hold the clipboard open just as this one needs it, usually for an instant and
# now and then for seconds. How long to leave it between two attempts, and after how long to give up.
CLIPBOARD_RETRY_S = 0.3
CLIPBOARD_GIVE_UP_S = 5.0
# The two clocks on one step of the relay fallback walk. "Will not do it" comes back at once as
# RELAY_NO and a relay that dies closes its connection, so these only catch one that is alive but
# stuck. The first covers the answer to RELAY_ASK, which a live link gives within a fraction of a
# second. The second starts when the relay accepts and covers its starting to pass the file on: its
# OFFER goes out with the first chunk it receives, which takes its own WANT to the origin first.
# Once that OFFER is here the transfer is an ordinary one and neither clock runs.
RELAY_ASK_TIMEOUT_S = 5
RELAY_START_TIMEOUT_S = 15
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


def link_limit(cfg: Cfg, ch: SecureChannel) -> int:
    """The file limit on one link: the smaller of what this node and the peer each keep for that kind
    of link. Both ends compute the same number, so a sender only offers what the receiver will take."""
    if ch.lan:
        return min(cfg.max_file_bytes_local, ch.peer_max_file_local)
    return min(cfg.max_file_bytes, ch.peer_max_file)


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


class RelayWait:
    """State for a file we are waiting on a relay to provide.

    `candidates` is fixed at the moment the OFFER arrived and is walked strictly downward, never
    revisited and never recomputed: recomputing it as LAN membership changes could send the walk
    back up and loop, while a fixed descending walk over a finite totally-ordered list terminates at
    the origin by construction. `failed` is the set that has already refused or died for this sha,
    skipped for the rest of the transfer.

    A wait is in force for as long as it is the one in SyncState.relay_waits. It leaves when the file
    is here, when the walk hands over to the origin, and when the origin or this device calls the file
    off, and a walk under way on another thread stops at the next step once it has.
    """
    __slots__ = ("sha", "offer", "origin", "source", "candidates", "next_idx",
                 "ask_time", "timeout", "failed", "retried", "size", "waived", "direct", "fetching")

    def __init__(self, offer: Offer, origin, candidates: list, size: int, waived: bool, direct: bool):
        self.sha = offer.sha
        self.offer = offer             # the newest one, see SyncState._fetch
        self.origin = origin           # SecureChannel of the originator
        self.source = offer.author     # whom a relay fetches from, which is what `candidates` is for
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
WM_QUIT = 0x0012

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
    (user32.PostQuitMessage, None, [ctypes.c_int]),
    (user32.PostThreadMessageW, wt.BOOL, [wt.DWORD, wt.UINT, wt.WPARAM, wt.LPARAM]),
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
    (kernel32.GetCurrentThreadId, wt.DWORD, []),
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


@dataclasses.dataclass(frozen=True)
class Clip:
    """
    A clip: its content, and the version that says which of two is newer.

    The version is `(wall-clock ms, session of the node it was copied on)`, compared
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


class ClipboardBusy(Exception):
    """Another program holds the clipboard open."""


def _save_capture(cache: "FileCache", data: bytes, ext: str, mime: str) -> Item:
    """A file for an image that exists only in memory: the one the cache has of these bytes already,
    or a new one. The screenshot tool writes every capture to the clipboard twice (see
    REPEAT_COPY_WINDOW_S), and the second would otherwise leave a file nothing refers to."""
    sha = hashlib.sha256(data).hexdigest()
    path = cache.get(sha)
    if path is None:
        path = unique_path(cache.folder, time.strftime("clip_%Y%m%d_%H%M%S") + ext)
        with open(path, "wb") as f:
            f.write(data)
    return Item.from_path(path, mime, sha)


def clipboard_read(cfg: Cfg, cache: "FileCache"):
    """
    Highest-value content on the clipboard: file > image > text. None if nothing usable.
    Images that only exist in memory are written to files_dir so they can be served later.
    Raises ClipboardBusy when another program does not let go of the clipboard.
    """
    if not _open_clipboard():
        raise ClipboardBusy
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
                    return _save_capture(cache, bmp, ".bmp", "image/bmp")
        if png is not None:
            return _save_capture(cache, png, ".png", "image/png")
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

    Raises ClipboardBusy when another program does not let go of the clipboard.

    Returns the clipboard sequence number of this write, or 0 when it failed. That number is how
    the listener recognises the WM_CLIPBOARDUPDATE our own write raises, without reading the
    clipboard back. It is taken after CloseClipboard because the write is complete only then.
    """
    if not _open_clipboard():
        raise ClipboardBusy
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


class FileCache:
    """
    sha256 -> local path of every file we have (received into files_dir, or copied locally).
    Lets an OFFER be answered with HAVE instead of transferring the bytes again, and serves WANTs.

    The digests are remembered between runs in %TMP%, keyed by name + size + mtime. Without that,
    every logon would hash the whole folder again, up to keep_max_mb of reading before the clipboard
    listener is even registered. The index is a cache in the strict sense: delete it and the only
    consequence is one slow start. It lives in %TMP% and not next to the files for exactly that
    reason, and because the folder it describes is the user's, not ours to litter.
    """

    INDEX_VERSION = 2          # an index of any other version is discarded and rebuilt

    def __init__(self, cfg: Cfg):
        self.cfg = cfg
        self.lock = threading.Lock()
        # maps a sha to (path, size, mtime_ns). The last two are how `get` knows that the file still
        # holds what was digested: a file the user copied is theirs, and they may have edited it since.
        self.by_sha = {}
        self.dir = pathlib.Path(cfg.files_dir)
        self.dir.mkdir(parents=True, exist_ok=True)
        # One spelling for every path built here, because prune compares paths as strings.
        self.folder = str(self.dir)
        # maps a sha to the .part file of an interrupted transfer that nothing is feeding. Only the
        # path, so that the one Partial of a file is the one its Fetch holds.
        self.parked = {}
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
        """One pass over files_dir: note partials to resume, drop orphans, digest what is new or changed."""
        fresh, hashed = {}, 0
        try:
            entries = list(os.scandir(self.dir))
        except OSError as e:
            log.warning("cannot read %s: %s", self.dir, e)
            return
        for e in entries:
            try:
                n, p = e.name, e.path
                if n.endswith(".part"):
                    try:
                        pt = Partial.load(p)
                        if pt.sha in self.parked:
                            raise ValueError("there is another one for this file")
                        if pt.complete():
                            # The last run ended between the last chunk and the check.
                            p = pt.finalize()
                            st = os.stat(p)
                            fresh[os.path.basename(p)] = [pt.sha, st.st_size, st.st_mtime_ns, "remote"]
                            self.by_sha[pt.sha] = (p, st.st_size, st.st_mtime_ns)
                        else:
                            self.parked[pt.sha] = p
                            log.info("resumable transfer found: %s", pt)
                    except Exception:
                        Partial.remove(p)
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
                    fresh[n] = [sha, st.st_size, st.st_mtime_ns, known[3] if known else "local"]
                    self.by_sha[sha] = (p, st.st_size, st.st_mtime_ns)
            except OSError:
                pass
        self.index = fresh                      # entries whose file is gone die here
        self._save_index()
        if self.by_sha:
            log.info("file cache: %d file(s) in %s (%d digested, %d from the index)",
                     len(self.by_sha), self.dir, hashed, len(self.by_sha) - hashed)

    def _inside(self, path: str) -> bool:
        return os.path.dirname(os.path.abspath(path)) == str(self.dir.resolve())

    def put(self, sha: str, path: str, origin: str = "local"):
        """Record content we hold. `origin` says whether we received it, which is what prune asks."""
        try:
            st = os.stat(path)
        except OSError:
            return
        with self.lock:
            self.by_sha[sha] = (path, st.st_size, st.st_mtime_ns)
            if self._inside(path):
                # The digest is known already, so the next start does not recompute it.
                self.index[os.path.basename(path)] = [sha, st.st_size, st.st_mtime_ns, origin]
                self._save_index()

    def get(self, sha: str):
        """Path if we still have that content, else None. A file that is gone, or has been changed
        since it was digested, is dropped: it would go out under a digest that is not its own, or be
        put on the clipboard in place of what a peer copied."""
        with self.lock:
            held = self.by_sha.get(sha)
            if held is None:
                return None
            path, size, mtime = held
            try:
                st = os.stat(path)
                if (st.st_size, st.st_mtime_ns) == (size, mtime):
                    return path
            except OSError:
                pass
            del self.by_sha[sha]
            return None

    def touch(self, sha: str):
        """Mark a file as used just now. mtime doubles as "last used" for housekeeping, which only
        looks at this folder, so a file anywhere else keeps the date its owner knows it by."""
        with self.lock:
            held = self.by_sha.get(sha)
            if held is None or not self._inside(held[0]):
                return
            path = held[0]
            try:
                os.utime(path, None)
                st = os.stat(path)
            except OSError:
                return
            # This is exactly the case where mtime moves without the content changing, so both
            # records have to be told, or the file would count as changed, here and at the next start.
            self.by_sha[sha] = (path, st.st_size, st.st_mtime_ns)
            known = self.index.get(os.path.basename(path))
            if known:
                known[1:3] = [st.st_size, st.st_mtime_ns]
                self._save_index()

    def open_partial(self, offer: Offer) -> Partial:
        """What an interrupted transfer left of this file, or an empty one. The caller holds the only
        Partial of it until it hands it back with `park`. Raises OSError when it cannot be made."""
        with self.lock:
            part = self.parked.pop(offer.sha, None)
        if part is not None:
            try:
                return Partial.load(part)
            except (OSError, ValueError, KeyError, TypeError) as e:
                log.info("cannot resume %s, starting over: %s", offer.name, e)
                Partial.remove(part)
        return Partial.create(self.folder, offer)

    def park(self, pt: Partial):
        """Keep an interrupted transfer for the next WANT, if there is anything left to resume."""
        if pt.resumable:
            with self.lock:
                self.parked[pt.sha] = pt.part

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
        and deleting those after keep_hours would answer a phone asking for one with "not available any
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
            for e in os.scandir(self.dir):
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
                removable = n.endswith(".part") or (known is not None and known[3] == "remote")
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
                            sha = next((k for k, v in self.parked.items() if v == p), None)
                            if sha is None:
                                continue                    # a fetch is at work on it
                            del self.parked[sha]
                        Partial.remove(p)
                    else:
                        os.remove(p)
                    total -= size
                    removed += 1
                    with self.lock:
                        self.index.pop(os.path.basename(p), None)
                        for k, v in list(self.by_sha.items()):
                            if v[0] == p:
                                del self.by_sha[k]
                except OSError as e:
                    log.info("prune: cannot remove %s: %s", p, e)
            if removed:
                with self.lock:
                    self._save_index()
                log.info("prune: removed %d old file(s) from %s", removed, cfg.files_dir)
        except Exception as e:
            log.info("prune failed: %s", e)


class LocalClipboard:
    """
    This PC's clipboard, as one device among the others: what is copied here goes to SyncState, and a
    clip from a peer is written here.

    Our own writes are recognised by sequence number, not by content: the WM_CLIPBOARDUPDATE a write
    raises is skipped unread, while the user copying the same content again is a new sequence number
    and goes out as a new clip.

    A clipboard that another program holds open is tried again by `run`, the worker thread, for
    CLIPBOARD_GIVE_UP_S, in both directions. A write is tried once where the clip arrives, so that it
    does not wait for a copy the worker is busy announcing, and is left to the worker in two cases:
    when that finds the clipboard taken, because a link's thread has other frames to read, and when a
    copy made here has not become the current clip yet, because the write would destroy it.
    """

    def __init__(self, state: "SyncState"):
        self.state = state
        # Spans a write and the bookkeeping, because the update the write raises can reach the worker
        # before the setter has returned; it then waits rather than mistaking our write for a copy.
        self.lock = threading.Lock()
        self.own_seq = 0
        self.unread = False            # the clipboard changed and has not been looked at
        self.reading = False           # it is being looked at, or found taken and to be tried again
        self.unwritten = None          # the Item of a write that found the clipboard taken
        self.work = threading.Event()

    def changed(self):
        """WM_CLIPBOARDUPDATE. Several in a row need one read, not one each: an app that writes text
        and then an image raises two, and only the final state is worth sending."""
        self.unread = True
        self.work.set()

    def put(self, item: Item):
        """Write one clip's content, provided that clip is still the current one: of two that arrive
        together over two links, the older must not be written last."""
        with self.lock:
            if self.unwritten is item:
                self.unwritten = None
            if not self.state.is_current(item):
                return
            if self.unread or self.reading:
                self.unwritten = item
                self.work.set()
                return
            try:
                if item.kind == "text":
                    written = clipboard_set_text(item.text)
                else:
                    files = item.files()
                    written = clipboard_set_files([m.path for m in files], files[0].mime)
            except ClipboardBusy:
                self.unwritten = item
                self.work.set()
                return
            except OSError as e:
                log.warning("cannot read the files for the clipboard: %s", e)
                return
            if written:
                self.own_seq = written
            else:
                log.warning("failed to set clipboard")

    def copy_taken(self):
        """The copy being read is the current clip, so a write is judged against it."""
        self.reading = False

    def _is_own_write(self) -> bool:
        """Does the clipboard still hold what `put` last put there?"""
        with self.lock:
            return user32.GetClipboardSequenceNumber() == self.own_seq

    def run(self):
        """
        The worker thread.

        Reading the clipboard can mean writing a screenshot to disk, and handling the result means
        hashing a file that may be 100 MB, none of which belongs on the thread that pumps the
        window's messages. A listener window that stops answering is one Windows may drop from the
        clipboard chain, and it would stall every other message besides.
        """
        taken_since = None
        while True:
            if taken_since is None:
                self.work.wait()
            else:
                time.sleep(CLIPBOARD_RETRY_S)
            self.work.clear()
            # Read before writing: a copy made here in the meantime is newer than the clip that waits,
            # and becoming the current one is what drops it.
            with self.lock:
                if self.unread:
                    self.unread, self.reading = False, True
            if self.reading:
                try:
                    # Our own write, recognised without opening the clipboard or saving a screenshot.
                    item = None if self._is_own_write() else clipboard_read(self.state.cfg, self.state.cache)
                    if item is not None:
                        self.state.on_local_change(item)
                    self.reading = False
                except ClipboardBusy:
                    pass
                except Exception as e:
                    self.reading = False
                    log.warning("clipboard read failed: %s", e)
            waiting = self.unwritten
            if waiting is not None:
                self.put(waiting)
                waiting = self.unwritten
            if not self.reading and waiting is None:
                taken_since = None
            elif taken_since is None:
                taken_since = time.monotonic()
            elif time.monotonic() - taken_since > CLIPBOARD_GIVE_UP_S:
                log.warning("another program has held the clipboard open for %d s; gave up %s",
                            CLIPBOARD_GIVE_UP_S, "reading a copy" if self.reading else f"writing {waiting}")
                if self.reading and waiting is not None:
                    # The clip that waited for the read has not been tried yet.
                    self.reading, taken_since = False, time.monotonic()
                    continue
                self.reading, taken_since = False, None
                with self.lock:
                    if self.unwritten is waiting:
                        self.unwritten = None


# ----------------------------------------------------------------------------- sync state
# What becomes of a received clip, see SyncState._judge_locked.
OLDER, SAME, NEWER = "older", "same", "newer"


class SyncState:
    """
    What this device holds and whom it is linked to: the current clip, the registry of links, the
    groups of files arriving, and the relay's waits. The bytes of files are Transfers' business.

    Text: CLIP frames, pushed as-is.
    Files: OFFER {name,mime,size,sha256,forwarded} -> HAVE (cached: re-used, nothing sent) | SKIP
    (too big for that link) | WANT {ranges: missing chunks}.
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
        # The clip this node holds, or None. Replaced as a whole, under the lock.
        self.clip: Clip | None = None
        # Last 64 "stamp:author:sha" keys, for dedup across any topology. The sha is part of the key
        # because two different clips can share a millisecond and a sender, and because files join
        # this set too, keyed on the OFFER's `seq`, where the digest is the whole identity.
        self.seen_set = {}
        self.clipboard = LocalClipboard(self)
        self.last_copy_at = 0.0      # monotonic time of the last local copy that went out
        # Groups of files arriving, by group id. A group is fetched one member at a time, in order,
        # and goes onto the clipboard only once every member is here (see _group_next).
        self.groups: dict[str, GroupFetch] = {}
        self.last_announce = 0.0     # monotonic time of the last T_KEYS broadcast (rate limit)
        self.last_announced_keys = None   # (psk, since, next) of it; only exact repeats are damped
        self.transfers = Transfers(cfg, cache, self)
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

    def persist_schedule(self, sched: Schedule) -> bool:
        """Persist a new key schedule to config.json and update everything that reads it. The caller
        holds keys_lock since before it read the schedule this one was computed from. False when it
        could not be saved, and the schedule in force then stays in force.

        **Including cfg.** `cfg` is otherwise a start-up snapshot, but the three key fields are the
        ones the connection paths read on every accept and every dial, so a rotation that only wrote
        the new key to disk without updating them would leave every live connection path using a key
        the file has replaced. Android gets the same effect by reloading Config after the
        save; this is the equivalent, and the contract is written down on Cfg itself.

        Done inside the lock so nobody can observe a psk from before the swap together with an
        accepted list from after it.
        """
        try:
            problem = save_schedule(sched, computed_from=self.schedule.psk)
        except clipsync_config.KeyReplaced as e:
            # The settings window saved a key of the user's, and the restart that follows picks it up.
            log.info("key schedule not saved: %s", e)
            return False
        except Exception as e:
            log.warning("rotation: could not save schedule: %s", e)
            return False
        if problem:
            log.warning("could not restrict who can read the settings file: %s", problem)
        with self.lock:
            self.schedule = sched
            self.cfg.keys = sched
            self.cfg.psk = bytes.fromhex(sched.psk)
            self.cfg.psk_hex = sched.psk
        # A key that has left the ring takes its list with it.
        self.trust.prune(sched)
        return True

    def hello(self, **more) -> dict:
        """The HELLO of a control link: this node's declaration and the version of the clip it holds,
        so that the peer can decide whether to catch us up."""
        clip = self.clip
        return {"v": PROTOCOL_VERSION, "clip_ts": clip.ts if clip else 0, "clip_sha": clip.sha if clip else "",
                **declaration(self.cfg), **more}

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
                     "outbound" if other.initiator else "inbound", other.name, short_id(other.session))
            # No goodbye: nobody is there to read it, and a send can block on a link that is gone.
            try:
                other.sock.close()
            except OSError:
                pass
            return None
        log.info("two links to %s [%s], closing the %s one", other.name,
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
        ch.ping()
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
        """A control link's HELLO is in, its `device` matching its handshake: put it on the trust
        list of the key that handshake used, on whichever end dialled."""
        if ch.device == device():
            # Not refused, because a copied data folder is a working setup until somebody notices,
            # and the session tells the two apart everywhere it matters.
            log.warning("%s [%s] holds this PC's own identity key; was the data folder copied?",
                        ch.name, short_id(ch.session))
        self.trust.record(ch.matched_secret, ch.device)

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
        elif ch.superseded:
            # The peer stays, on the link that displaced this one, but the relay dropped our wait
            # with this link and stopped what it sent over it. A wait already fetching through it
            # has no clock and nobody left to say no, so it asks the same relay again. Only a wait
            # fetched over this very link: one carried by the link that won the race is still
            # running, and asking again would displace it.
            for rw in list(self.relay_waits.values()):
                f = self.transfers.fetching(rw.sha)
                if ch.session == self._current_relay_for(rw) and rw.fetching \
                        and f is not None and f.origin is ch:
                    self._ask_relay(rw)
        self.transfers.link_gone(ch, held, self.relay_waits)
        # Remove this channel from relay-accepted waiter sets, and a set it leaves empty with it: a
        # sha in relay_accepted is what sends a pull down the streaming path.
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

    # -- what Transfers asks of its host --
    def is_live(self, ch: SecureChannel) -> bool:
        with self.lock:
            return ch in self.clients

    def relaying(self, sha: str) -> bool:
        """Is some peer waiting for us to pass this file on?"""
        return sha in self.relay_accepted

    def fetch_ended(self, sha: str, how: str, source: SecureChannel):
        """Our own fetch of `sha` from `source` ended without the file. When `source` is a relay this
        device waits on, the wait goes on without it."""
        self._tell_waiters(sha, how)
        rw = self.relay_waits.get(sha)
        if how == FAILED and rw is not None:
            self._relay_leg_stopped(rw, source)

    def _tell_waiters(self, sha: str, how: str):
        """The file is not coming from here, so tell every waiter that asked us to relay it. A waiter
        that has our OFFER keeps its wait open until the file is here, and without this it would wait
        on us until our link dropped. What `how` means to the waiter is written beside FAILED and
        ABORTED in clipsync_transfer."""
        with self.lock:
            waiters = self.relay_accepted.pop(sha, None) or ()
            self.relay_waived.discard(sha)
            targets = [c for c in waiters if c in self.clients]
        for c in targets:
            try:
                c.send_json(T_RELAY_NO, {"sha256": sha, "reason": how})
                log.info("relay: told %s that %s %s here", c.name, sha[:12], how)
            except Exception:
                pass

    def _relay_leg_stopped(self, rw: RelayWait, relay: SecureChannel):
        """`relay` stopped passing a file on to this device, or our fetch from it failed, while the
        wait goes on. When it is the current relay and the file was on its way, the start clock runs
        again: a RELAY_NO decides if one comes, and the walk moves on if none does, because a relay
        that already handed the file on has none left to send."""
        with self.lock:
            stopped = rw.fetching and relay.session == self._current_relay_for(rw)
            if stopped:
                rw.fetching = False
        if stopped:
            self._arm_relay_timeout(rw, relay.session, RELAY_START_TIMEOUT_S)

    def file_arrived(self, f, path: str):
        """A file is here and in the cache, whichever way it came."""
        with self.lock:
            rw = self.relay_waits.pop(f.sha, None)
        # A newer offer of it may have reached the wait when the fetch was already over.
        offer = f.offer.at(rw.offer) if rw is not None and rw.offer.ts > f.offer.ts else f.offer
        self._receipt(f.sha, offer.author)
        # Offer it to every waiter that asked us to relay this file.
        self.offer_to_waiters(f.sha, offer)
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
            ch = self.by_peer.get(origin_session)
        if ch is None:
            return
        try:
            ch.send_json(T_HAVE, {"sha256": sha})
        except Exception as e:
            log.info("receipt for %s to %s failed: %s", sha[:12], ch.name, e)

    # -- calling a file off --
    def abort(self, sha: str, reason: str, notify=(), how: str = FAILED):
        """Stop every transfer of `sha`; what has arrived of it is kept for resume.
        Only for what this device decides, or for the peer it fetches `sha` from calling that
        fetch off (see on_abort). `how` is what our relay waiters are told."""
        # A wait would take a later offer of the same file for the one being called off, and its walk
        # would go on to fetch from the next source.
        self.relay_waits.pop(sha, None)
        self.transfers.stop(sha, how)
        for c in notify:
            try:
                c.send_json(T_ABORT, {"sha256": sha, "reason": reason})
            except Exception:
                pass
        log.info("transfer %s aborted: %s", sha[:12], reason)
        # A waiter may have been accepted for a file no fetch was started for. One whose last chunk
        # is in and being checked is still coming.
        if self.transfers.fetching(sha) is None:
            self._tell_waiters(sha, how)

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
        self.transfers.stop_push(sha, ch.session)
        with self.lock:
            waiters = self.relay_accepted.get(sha)
            if waiters is not None:
                waiters -= {c for c in waiters if same_peer(c, ch)}
                if not waiters:
                    del self.relay_accepted[sha]
                    self.relay_waived.discard(sha)
        rw = self.relay_waits.get(sha)
        if rw is not None:
            if same_peer(rw.origin, ch):
                self._end_relay_wait(rw, f"{ch.name}: {reason}")
                return
            # A relay speaks for its own leg only: what it carries stops on its own, and whether the
            # file still exists is what its RELAY_NO says, so the walk keeps its way to the next
            # source and in the end to the origin.
            log.info("%s stopped passing on %s: %s", ch.name, sha[:12], reason)
            self._relay_leg_stopped(rw, ch)
            return
        f = self.transfers.fetching(sha)
        if f is None or f.partial.complete() or not same_peer(f.origin, ch):
            log.info("%s stopped %s: %s", ch.name, sha[:12], reason)
            return
        self.abort(sha, f"{ch.name}: {reason}", how=ABORTED)

    def _end_relay_wait(self, rw: RelayWait, reason: str):
        """The file a relay wait is for was called off at its origin: end the wait for good, with
        no walk on and no fallback, and stop whatever part of it is already arriving."""
        with self.lock:
            if self.relay_waits.get(rw.sha) is not rw:
                return
            del self.relay_waits[rw.sha]
        self.abort(rw.sha, reason, how=ABORTED)

    # -- sending --
    def keep_paths(self) -> set:
        """What prune must not touch: the files of the current clip, and every member already in of a
        group still arriving."""
        with self.lock:
            keep = {m.path for m in self.clip.content.files()} if self.clip else set()
            for g in self.groups.values():
                keep.update(g.paths.values())
        return keep

    def announce(self, clip: Clip, targets, *, forwarded=False, to=(), seq=0):
        """Push text, or offer a file or a group, at the clip's own version.

        `to` names those who have it already, beyond the peers this node knows of. A forwarded file
        keeps its originator's `seq` and author; one this node offers itself, a copy of its own or a
        catch-up, names this node, because that is whom a relay would have to fetch it from.
        """
        item = clip.content
        sessions = tuple(self.known_peer_sessions() | set(to))
        text_size, offers = 0, []
        if item.kind == "text":
            text_size = len(item.text.encode("utf-8"))
        else:
            # Every member of a group at once, under one seq: the receiver fetches them in order
            # itself, so the offers only have to tell it what the group holds.
            seq = seq or int(time.time() * 1000)
            author = clip.author if forwarded else session_id()
            offers = [Offer(m.sha256, m.name, m.mime, m.size, seq, clip.ts, author, sessions, forwarded,
                            item.limit_waived) for m in item.files()]
            if item.kind == "files":
                offers = [dataclasses.replace(o, bundle=item.sha256, index=i, count=len(offers), total=item.size)
                          for i, o in enumerate(offers)]
        for c in targets:
            try:
                if item.kind == "text":
                    if text_size > c.peer_max_text:
                        log.info("not sending %s to %s: %d bytes > %d, the largest text it takes", item, c.name,
                                 text_size, c.peer_max_text)
                        continue
                    c.send_json(T_CLIP, {
                        "ts": clip.ts,
                        "from": clip.author,
                        "to": list(sessions),
                        "forwarded": forwarded,
                        "mime": "text/plain",
                        "sha256": clip.sha,
                        "data": item.text,
                    })
                    if forwarded:
                        log.info("forwarded clip to %s", c.name)
                elif item.size > c.limit and not item.limit_waived and self.relay_route(c, item.size) is None:
                    log.info("not offering %s to %s: %d bytes > %d (%s link), and no relay can take it",
                             item.name, c.name, item.size, c.limit, "lan" if c.lan else "internet")
                else:
                    for o in offers:
                        c.send_json(T_OFFER, o.frame())
                    log.info("offered %s to %s%s", item if item.kind == "files" else item.name, c.name,
                             " (forwarded)" if forwarded else "")
            except Exception as e:
                log.warning("send to %s failed: %s", c.name, e)

    def catch_up(self, ch: SecureChannel, peer_clip_ts: int, peer_clip_sha: str):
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
        # HELLO does not carry the author of the peer's clip, so ch.session is an approximation, which
        # is wrong when that clip was originated by a third node.  The sha check above handles the
        # common case; the author is a tiebreak. A `clip_ts` of 0 says that the peer holds nothing.
        theirs = local_ts(peer_clip_ts, ch)
        if theirs > 0 and clip.version <= (theirs, ch.session):
            return
        self.announce(clip, [ch])

    # -- the current clip --
    def is_current(self, item: Item) -> bool:
        clip = self.clip
        return clip is not None and clip.content is item

    def on_local_change(self, item: Item):
        """The user copied something: it becomes the newest clip and goes to every peer.

        Even when it is content we sent or received before. Only a copy reaches here (our own
        writes are filtered by sequence number in LocalClipboard), so a repeat is the user asking
        for it again, typically because a peer that was asleep never got it. The one exception is
        the Windows screenshot tool's double write, see REPEAT_COPY_WINDOW_S.
        """
        if item.kind == "text":
            size = len(item.text.encode("utf-8"))
            if size > self.cfg.max_bytes:
                log.info("the copied text is %d bytes > %d, the limit here, not sent", size, self.cfg.max_bytes)
            if not 0 < size <= self.cfg.max_bytes:
                return
        sha = item.sha256                    # before the lock, because a large file takes its time
        now = time.monotonic()
        clip = Clip(item, int(time.time() * 1000), session_id())
        with self.lock:
            previous = self.clip
            if previous is not None and sha == previous.sha and now - self.last_copy_at < REPEAT_COPY_WINDOW_S:
                return                               # the screenshot tool's second write
            self.last_copy_at = now
            self.clip = clip
            targets = list(self.clients)
            # A copy here outranks any group still arriving, so there is no use in fetching the rest.
            self.groups.clear()
        self.clipboard.copy_taken()
        # a newer clip supersedes whatever is still in flight, in either direction
        mine = {m.sha256 for m in item.files()}
        if previous is not None:
            for m in previous.content.files():
                if m.sha256 not in mine:
                    self.abort(m.sha256, "superseded by a newer clip on the PC", notify=targets)
        for f in self.transfers.live():
            if f.sha not in mine:
                self.abort(f.sha, "superseded by a newer clip on the PC", notify=[f.origin])
        # Nor is a file worth having that a relay was only asked for so far. The relay is told, or it
        # would offer the file here all the same.
        for sha, rw in list(self.relay_waits.items()):
            if sha not in mine:
                relay = self.by_peer.get(self._current_relay_for(rw))
                self.abort(sha, "superseded by a newer clip on the PC", notify=[relay] if relay else ())
        for m in item.files():
            # "local": this is a file the user copied here, or a screenshot we just wrote. prune
            # must not delete it out from under a peer that is about to ask for it.
            self.cache.put(m.sha256, m.path, origin="local")
        log.info("sent local clip to remote (%s)", item)
        self.announce(clip, targets)

    def _seen(self, stamp: int, author: str, sha: str) -> bool:
        """Has this exact clip been dealt with already? Notes it for the next time, up to 64 of them.

        The digest is part of the key: two different clips from one sender can land in the same
        millisecond, and a key without it would drop the second one without trace. `stamp` is the
        `ts` of a text and the `seq` of a file, as the originator sent it in either case.
        """
        key = f"{stamp}:{author}:{sha}"
        with self.lock:
            seen = key in self.seen_set
            self.seen_set[key] = True
            while len(self.seen_set) > 64:
                self.seen_set.pop(next(iter(self.seen_set)))
        return seen

    def _judge_locked(self, sha: str, ts: int, author: str) -> str:
        """
        How a received clip compares with the one this node holds; the caller holds the lock. The one
        comparison for text, files and groups alike, and it is by version alone.

        That a content was sent or received before says nothing: a copy of A after B is a new clip,
        and an old one coming round again carries its old version. Newer content that is already the
        current clip's brings nothing but its version, which is taken over here, so that all nodes
        go on agreeing about what is current.
        """
        if self.clip is None:
            return NEWER
        if (ts, author) <= self.clip.version:
            return OLDER
        if sha != self.clip.sha:
            return NEWER
        self.clip = dataclasses.replace(self.clip, ts=ts, author=author)
        return SAME

    def _adopt(self, clip: Clip, origin: SecureChannel, *, forwarded: bool, to, seq: int = 0):
        """Apply a received clip whose content is here in full, and forward it, if it is newer than
        the current one.

        Forward to exactly `my peers ∖ to`: the ones the origin could not reach itself. One hop
        only: a frame we forward is marked so and nobody forwards it again, which bounds the
        depth at two without a TTL, and it never goes back down the link it arrived on. Forwarding
        to every other connected device would re-offer a file to a peer that already had it and
        bounce it back and forth on a node with two peers. It goes at its version in this node's
        clock, because the next hop has no offset to the origin, and keeps the originator's author
        and `seq`, so that everyone's seen-set agrees about which clip this is.
        """
        item = clip.content
        with self.lock:
            verdict = self._judge_locked(clip.sha, clip.ts, clip.author)
            if verdict == NEWER:
                self.clip = clip
            others = [c for c in self.clients if c is not origin]
        if verdict != NEWER:
            # A large file can finish after a newer clip has arrived. It stays in the cache, but the
            # clipboard keeps the newer clip, and like older text it goes no further.
            log.info("remote(%s) clip %s is %s; not applied", origin.name, item,
                     "older than the current clip" if verdict == OLDER else "the current clip already")
            return
        log.info("applied remote(%s) clip locally (%s%s)", origin.name, item,
                 ", forwarded" if forwarded else "")
        self.clipboard.put(item)
        if item.kind != "text":
            self.cache.prune(self.keep_paths())
        covered = {*to, clip.author, session_id()}
        targets = [c for c in others if c.session not in covered]
        if targets and not forwarded:
            self.announce(clip, targets, forwarded=True, to=covered, seq=seq)

    def _adopt_file(self, path: str, offer: Offer, origin: SecureChannel):
        item = Item.from_path(path, offer.mime, offer.sha)
        item.limit_waived = offer.limit_waived
        self._adopt(Clip(item, offer.ts, offer.author), origin, forwarded=offer.forwarded, to=offer.to, seq=offer.seq)

    # -- a peer sent text --
    def on_remote_text(self, item: Item, origin: SecureChannel, msg: dict):
        if not self._seen(msg["ts"], msg["from"], item.sha256):
            self._adopt(Clip(item, local_ts(msg["ts"], origin), msg["from"]), origin,
                        forwarded=bool(msg.get("forwarded")), to=msg["to"])

    # -- a peer offers a file --
    def on_offer(self, msg: dict, origin: SecureChannel):
        try:
            offer = Offer.read(msg, origin)
        except ValueError as e:
            log.warning("%s sent a %s", origin.name, e)
            origin.send_json(T_SKIP, {"sha256": str(msg.get("sha256", "")), "reason": str(e)})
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
        rw = self.relay_waits.get(sha)
        from_relay = rw is not None and origin.session == self._current_relay_for(rw)
        if from_relay:
            # The version and the place in a group are the ones the originator offered it at. A relay
            # that held the file before it was asked never saw that OFFER and has none of its own to
            # give, and a relay's OFFER never names a group.
            offer = offer.at(rw.offer)
        if self._seen(offer.seq, offer.author, sha) and not from_relay:
            if self.cache.get(sha) is not None:
                origin.send_json(T_HAVE, {"sha256": sha})
            log.info("offer from %s: %s already seen, ignored", origin.name, name)
            return
        path = self.cache.get(sha)
        if path is not None:
            origin.send_json(T_HAVE, {"sha256": sha})
            log.info("offer from %s: %s already cached as %s", origin.name, name, path)
            self.cache.touch(sha)
            self.relay_waits.pop(sha, None)        # it is here, whichever way it came
            # From here on the same as a file that has just finished. That these bytes are here
            # already does not say whether the user has just copied them or a reconnecting peer is
            # catching us up with something old, but the version in the OFFER does.
            if offer.bundle:
                self._member_done(sha, path)
            else:
                self._adopt_file(path, offer, origin)
            return
        if offer.size > origin.limit and offer.limit_waived:
            log.info("offer from %s: %s (%d bytes) is over the %s limit, which its sender lifted for it",
                     origin.name, name, offer.size, "lan" if origin.lan else "internet")
        # A single file from this device replaces any older group it was still giving us.
        with self.lock:
            self._drop_groups_locked(origin, offer.ts)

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
            f = self.transfers.fetching(sha)
            if again and f is not None and f.streams:
                log.info("offer from relay %s: %s, already on its way", short_id(origin.session), name)
                return
            # Offered again with nothing arriving: a relay that drives the link puts off a WANT
            # for a file it is still receiving, and offers it again once it has it.
            log.info("offer from relay %s: %s, want directly", short_id(origin.session), name)
            self._want(offer, origin)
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
        with self.lock:
            rw = self.relay_waits.get(offer.sha)
            if rw is not None:
                newer = offer.ts > rw.offer.ts
                if same_peer(origin, rw.origin):
                    rw.origin = origin          # it may have reconnected
                elif newer and rw.origin not in self.clients:
                    # The origin is gone, so this wait would have nowhere to fall back to, while the
                    # device that offers the file now has it.
                    del self.relay_waits[offer.sha]
                    rw = None
                if rw is not None and newer:
                    # Copied again while the relay is at work on it. The bytes are the same, and the
                    # version they are judged at once they are here is the newer one.
                    rw.offer = offer
        if rw is not None:
            self.transfers.renew(offer)
            return                              # a relay is already being asked for it
        direct = waived or size <= origin.limit
        candidates = self._build_candidate_list(offer.author, origin, set(offer.to), size, waived)
        if candidates and candidates[0] != session_id() and candidates[0] != offer.author:
            wait = RelayWait(offer, origin, candidates, size, waived, direct)
            self.relay_waits[offer.sha] = wait
            self._ask_relay(wait)
        elif direct:
            self._want(offer, origin)
        else:
            self._skip_over_limit(origin, offer, size)

    def _want(self, offer: Offer, origin: SecureChannel):
        """Fetch a file from this one peer."""
        # A new offer from this device supersedes what it was still to send us, but its links also
        # carry files it relays, so the later offer need not be the newer clip.
        for f in self.transfers.live():
            if f.sha != offer.sha and f.origin is origin and f.offer.ts <= offer.ts:
                self.abort(f.sha, f"{origin.name} offered something newer", notify=[origin])
        self.transfers.want(offer, origin)

    def _skip_over_limit(self, origin: SecureChannel, offer: Offer, size: int):
        link = "lan" if origin.lan else "internet"
        origin.send_json(T_SKIP, {"sha256": offer.sha, "reason": f"{size} bytes > {origin.limit} ({link} link)"})
        log.info("offer from %s: %s (%d bytes) skipped, over the %s limit and no relay can take it",
                 origin.name, offer.name, size, link)
        self._tell_waiters(offer.sha, FAILED)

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
        link = "lan" if origin.lan else "internet"
        # Noted for the relay's sake alone, which offers a member again once it has all of it. When this
        # node has the member by then and waits no longer, that OFFER would pass for a clip of its own.
        # The answer does not matter here, where a group is offered again to resume it.
        self._seen(offer.seq, offer.author, sha)
        with self.lock:
            known = self.clip is not None and self.clip.sha == offer.bundle
            if known:
                self._judge_locked(offer.bundle, offer.ts, offer.author)
        if known:
            origin.send_json(T_HAVE, {"sha256": sha})
            return
        if total > origin.limit and not waived and not self._build_candidate_list(
                offer.author, origin, set(offer.to), total, False):
            origin.send_json(T_SKIP, {"sha256": sha, "reason": f"group of {total} bytes > {origin.limit} ({link} link)"})
            if offer.index == 0:
                log.info("group from %s: %d files, %d bytes, skipped, over the %s limit and no relay can"
                         " take it", origin.name, offer.count, total, link)
            return
        with self.lock:
            g = self.groups.get(offer.bundle)
            if g is None:
                # A new group from this device replaces any older one it was still giving us.
                self._drop_groups_locked(origin, offer.ts)
                g = self.groups[offer.bundle] = GroupFetch(offer, origin)
                if total > origin.limit:
                    log.info("group from %s: %d files, %d bytes, over the %s limit, %s", origin.name,
                             offer.count, total, link,
                             "which its sender lifted" if waived else "so through a relay")
            elif g.origin not in self.clients:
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
            origin.send_json(T_HAVE, {"sha256": sha})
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
        self._adopt(Clip(item, g.offer.ts, g.offer.author), g.origin, forwarded=g.offer.forwarded,
                    to=g.offer.to, seq=g.offer.seq)

    # -- relay coordination --
    def _leg(self, via: str, to: str):
        """The limit of `via`'s link to `to`, from the roster `via` reported, or None when it reported
        no such link."""
        with self.lock:
            entries = list(self.indirect.get(via, ()))
        for e in entries:
            if isinstance(e, dict) and e.get("session") == to:
                return int(e.get("limit", 0))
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
            if waived or size <= min(ch.limit, leg):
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
            if size <= min(r.limit, int(e.get("limit", 0))):
                return r.session
        return None

    def _current_relay_for(self, rw: RelayWait):
        """Return the session of the relay we are currently asking, or None."""
        if rw.next_idx < len(rw.candidates):
            cid = rw.candidates[rw.next_idx]
            if cid != session_id() and cid != rw.origin.session:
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
        ask = {"sha256": rw.sha, "size": rw.size, "from": rw.source}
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
                late = (self.relay_waits.get(rw.sha) is rw and not rw.fetching and rw.ask_time > 0
                        and time.monotonic() - rw.ask_time >= rw.timeout)
            if late and self._advance(rw, cid):
                log.info("relay: %s timed out for %s", short_id(cid), rw.sha[:12])
                self._ask_relay(rw)

        t = threading.Timer(seconds + 0.5, _timeout)
        t.daemon = True
        t.start()

    def _ask_relay(self, rw: RelayWait):
        """Walk the candidate list: send RELAY_ASK to the next viable candidate, or fall back
        to the origin when the list is exhausted."""
        while True:
            with self.lock:
                if self.relay_waits.get(rw.sha) is not rw:
                    return                         # the file is here, or was called off at its origin
                cid = rw.candidates[rw.next_idx] if rw.next_idx < len(rw.candidates) else None
                if cid is None or cid == session_id() or cid == rw.origin.session:
                    # Reached the end, this node or the origin, so the walk is over. Decided in the
                    # step that found the wait still in force: a file called off at its origin must
                    # not be asked of it.
                    del self.relay_waits[rw.sha]
                    break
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
                log.info("relay: asking %s to relay %s", short_id(cid), rw.sha[:12])
                return
            except Exception:
                if not self._advance(rw, cid):
                    return

        if not self.is_live(rw.origin):
            return
        try:
            if not rw.direct:
                # Over our own link's limit: no relay took it, and we may not fetch it ourselves.
                self._skip_over_limit(rw.origin, rw.offer, rw.size)
                return
            self._want(rw.offer, rw.origin)
            log.info("relay: fell back to origin for %s", rw.sha[:12])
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
            log.info("relay: declined %s from %s (opted out)", sha[:12], origin.name)
            return
        # Over what our link to the originator or to the asker takes: say so now. The asker's walk is
        # driven by our answer, and without one it has nothing to go on but the timeout, per
        # candidate. Lifted limits are lifted here too.
        size = int(msg.get("size", -1))
        waived = bool(msg.get("limit_waived", False))
        src = str(msg.get("from", ""))
        with self.lock:
            src_ch = self.by_peer.get(src)
        if src_ch is None:
            origin.send_json(T_RELAY_NO, {"sha256": sha, "reason": "refused"})
            log.info("relay: declined %s from %s (no link to its origin)", sha[:12], origin.name)
            return
        cap = min(origin.limit, src_ch.limit)
        if not (waived or 0 <= size <= cap):
            origin.send_json(T_RELAY_NO, {"sha256": sha, "reason": "refused"})
            log.info("relay: declined %s from %s (%d bytes > %d on the links it needs)", sha[:12],
                     origin.name, size, cap)
            return
        # PC is on mains, so there is no low-battery refusal.
        # A node that is itself waiting declines with `busy`, and that is what caps the depth at one
        # hop by construction rather than by assumption: views are not always consistent; AP
        # isolation can let D see C but not B, so D can pick C as its relay while C is itself
        # waiting on B. Retryable, because when a relay dies its waiters notice at slightly
        # different moments and the node answering `busy` may be about to become the new relay.
        if sha in self.relay_waits:
            origin.send_json(T_RELAY_NO, {"sha256": sha, "reason": "busy"})
            log.info("relay: declined %s from %s (busy)", sha[:12], origin.name)
            return
        # Accept.
        origin.send_json(T_RELAY_OK, {"sha256": sha})
        with self.lock:
            self.relay_accepted.setdefault(sha, set()).add(origin)
            if waived:
                self.relay_waived.add(sha)
        log.info("relay: accepted %s for %s", sha[:12], origin.name)
        # What is here already is offered at once, be it the whole file or a part. A file still arriving
        # is otherwise offered with its first chunk only, which this waiter would have missed.
        if self.cache.get(sha) is not None:
            self.offer_to_waiters(sha)
            return
        f = self.transfers.fetching(sha)
        if f is not None and f.partial.have:
            self.early_offer_to_waiters(sha, f, [origin])

    def on_relay_ok(self, msg: dict, origin: SecureChannel):
        """Relay accepted our request; wait for its OFFER."""
        sha = str(msg.get("sha256", ""))
        rw = self.relay_waits.get(sha)
        if rw is None or origin.session != self._current_relay_for(rw):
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
        if rw is None or origin.session != self._current_relay_for(rw):
            return
        if reason == "aborted":
            self._end_relay_wait(rw, f"{origin.name}: its source called it off")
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

    def offer_to_waiters(self, sha: str, offer: Offer = None):
        """Offer a file that is here to every waiter that asked for it via RELAY_ASK.

        A normal OFFER, deliberately: there is no READY frame, because OFFER already means "I have
        this, do you want it", the digest identifies it unambiguously, and reusing it puts the
        second half of the transfer on the path that already works: data connections, chunking,
        resume, dedup.

        `offer` is the one the file came by, and None for a file that was in the cache before anyone
        asked, whose OFFER this node may never have seen. The version is then that of the current
        clip if the file belongs to it, and none otherwise: claiming the present moment would put an
        old file over whatever the waiter holds.
        """
        with self.lock:
            waiters = self.relay_accepted.pop(sha, None)
            waived = sha in self.relay_waived
            self.relay_waived.discard(sha)
        if not waiters:
            return
        if offer is None:
            path = self.cache.get(sha)
            if path is None:
                return
            item, clip = Item.from_path(path, sha=sha), self.clip
            held = clip is not None and any(m.sha256 == sha for m in clip.content.files())
            offer = Offer(sha, self.cache.names.get(sha, item.name), item.mime, item.size,
                          seq=int(time.time() * 1000), ts=clip.ts if held else 0, author=session_id(), to=())
        self._offer_on(offer, waiters, waived, "offered %s to waiter %s")

    def early_offer_to_waiters(self, sha: str, f, waiters=None):
        """Offer the file of the fetch `f` on the first chunk, so that its waiters can start pulling
        while we are still receiving, or later to the `waiters` named, who asked after that.  Does NOT
        remove from relay_accepted; that stays so Transfers knows to use the streaming path.

        This is what makes the relay a relay rather than a store-and-forward hop, and it is worth
        the extra state: waiting for the whole file first doubles the end-to-end time for every
        relayed byte.
        """
        with self.lock:
            if waiters is None:
                waiters = list(self.relay_accepted.get(sha) or ())
            waived = sha in self.relay_waived
        self._offer_on(f.offer, waiters, waived, "early offer %s to waiter %s (streaming)")

    def _offer_on(self, offer: Offer, waiters, waived: bool, what: str):
        """
        Hand someone else's file on to the waiters that asked for it. `forwarded`, so that they pass
        it no further, which keeps it to one hop.

        `seq` and `author` stay the ORIGINATOR's. A relay must not restamp them: they are two thirds
        of the seen-set key, so a waiter that also gets the file by the direct route has to compute
        the same key from both copies, and the early offer and the later one have to look like the
        same file to it. The version is restamped into this node's clock, as every forwarder's is.
        """
        for ch in waiters:
            if not self.is_live(ch):
                continue
            try:
                ch.send_json(T_OFFER, dataclasses.replace(offer, forwarded=True, to=(ch.session,), bundle="",
                                                          limit_waived=waived).frame())
                log.info("relay: " + what, offer.name, ch.name)
            except Exception as e:
                log.warning("relay: offer to %s failed: %s", ch.name, e)


def parse_clip(payload: bytes, cfg: Cfg, ch: SecureChannel):
    """(Item, frame) of a CLIP, or None for one this node does not take, which the log then names."""
    msg = json.loads(payload.decode("utf-8"))
    text = msg.get("data")
    if not (isinstance(text, str) and isinstance(msg.get("ts"), int) and isinstance(msg.get("from"), str)
            and isinstance(msg.get("to"), list) and msg.get("mime") == "text/plain"):
        log.warning("%s sent a malformed clip, dropping", ch.name)
        return None
    size = len(text.encode("utf-8"))
    if size > cfg.max_bytes:
        log.warning("%s sent a text of %d bytes > %d, the limit here, dropping", ch.name, size, cfg.max_bytes)
        return None
    # The digest is always over the LF-normalised text, on both platforms and at every point that
    # computes one (Item.sha256 does the same). Line endings are a property of the clipboard the
    # text passed through, not of the clip: Windows hands back CRLF for text that arrived as LF, so
    # hashing what we hold would make the two ends disagree about a clip they both have, every
    # reconnect would re-send it, and each catch-up would decide the peer was behind again.
    item = Item("text", text=text.replace("\r\n", "\n"))
    if msg.get("sha256") != item.sha256:
        log.warning("hash mismatch in a clip from %s, dropping", ch.name)
        return None
    return item, msg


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
                    "session": c.session, "device": c.device, "name": c.name,
                    "type": c.node_type, "persistent": c.persistent,
                    "battery": c.battery, "lan": c.lan, "limit": c.limit,
                })
    try:
        ch.send_json(T_PEERS, {"peers": entries})
        names = ", ".join(e.get("name", "?") for e in entries) if entries else "(empty)"
        log.info("sent roster to %s: %d peer(s) [%s]", ch.name, len(entries), names)
    except Exception as e:
        log.info("could not send peers to %s: %s", ch.name, e)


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
    log.info("roster from %s: %d peer(s) [%s]", ch.name, len(entries), names)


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
        log.warning("keys: %s sent a malformed psk, ignored", ch.name)
        return
    if their_next and check_psk(their_next) is not None:
        log.warning("keys: %s sent a malformed next key, ignored", ch.name)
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
            log.warning("keys: %s authenticated with a retired key; not adopting its psk", ch.name)
        after = before.reconcile(their_psk, their_next, now, trusted)
        # Compared field by field rather than with `!=`: Schedule equality deliberately ignores
        # `agreed_at`, and the first agreement (0 to non-zero, which moves phase() from stranded to
        # due) is a real change that must reach the file. Everything else about `agreed_at` is
        # noise that must not be treated as a change, or the two ends would keep re-announcing to
        # each other indefinitely.
        changed = (after.psk != before.psk or after.next != before.next or after.old != before.old
                   or after.since != before.since or after.retire_at != before.retire_at
                   or (before.agreed_at == 0 and after.agreed_at != 0))
        changed = changed and state.persist_schedule(after)
    if changed:
        log.info("key schedule reconciled with %s: psk=%s%s", ch.name,
                 short_key(after.psk),
                 ("" if not after.next else " next=" + short_key(after.next)))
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
            log.info("%s said goodbye: %s", ch.name, reason)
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
            clip = parse_clip(payload, cfg, ch)
            if clip is not None:
                state.on_remote_text(clip[0], ch, clip[1])
        elif typ == T_OFFER:
            state.on_offer(json.loads(payload.decode("utf-8")), ch)
        elif typ == T_WANT:
            m = json.loads(payload.decode("utf-8"))
            state.transfers.wanted(str(m.get("sha256", "")), m.get("ranges"), ch)
        elif typ == T_HAVE:
            log.info("%s already has %s", ch.name, json.loads(payload.decode("utf-8")).get("sha256", "")[:12])
        elif typ == T_SKIP:
            m = json.loads(payload.decode("utf-8"))
            log.info("%s skipped %s: %s", ch.name, m.get("sha256", "")[:12], m.get("reason", ""))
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
            state.transfers.serve_data(ch, str(hello.get("sha256", "")))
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
                ch.send_json(T_HELLO, state.hello())
            except Exception:
                pass                           # it is closing regardless
            raise ConnectionError("that is this device")
        state.note_link(ch)
        ch.lan = bool(hello.get("lan", False))
        # The accepter answers with its own declaration, so both ends know who they are talking to.
        ch.send_json(T_HELLO, state.hello())
        ch.limit = link_limit(cfg, ch)
        refusal = state.register(ch)
        if refusal is not None:
            # Announced, not just dropped: the peer dialled us, and a silent close is the thing its
            # redial logic cannot tell from a network fault.
            log.info("client %s (%s) refused: %s", addr[0], ch.name, refusal)
            ch.bye(refusal)
            return
        log.info("client %s connected (%s, session %s, device %s, %s link, file limit %d MB), %d online", addr[0],
                 ch.name, short_id(ch.session), short_id(ch.device), "lan" if ch.lan else "internet",
                 ch.limit // (1024 * 1024), state.online())
        send_keys(ch, state)
        broadcast_peers(state)
        state.catch_up(ch, int(hello["clip_ts"]), str(hello.get("clip_sha", "")))
        # The return value is not decoration on this path either. The goodbye that says "I am going
        # to sleep" very often arrives here, on a link the peer dialled, while the thread that would
        # otherwise redial it is the one in dial_thread, which never sees this frame. Dropping the
        # result on the floor would leave the dialler waking a phone that has just settled, with no
        # way to find out it had said so.
        state.note_bye(ch, serve(ch, cfg, state))
    except Exception as e:
        log.info("client %s (%s) dropped: %s", addr[0], ch.name if ch else "?", e)
    finally:
        if ch:
            state.unregister(ch)
        try:
            sock.close()
        except OSError:
            pass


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
            ch.send_json(T_HELLO, state.hello(lan=lan))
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
                log.info("%s is %s [%s] by another name, closing this link", peer, ch.name,
                         short_id(ch.session))
                ch.bye(refusal)
                defer = ch.session
            else:
                log.info("dialled %s (%s, session %s, device %s, %s link, file limit %d MB), %d online", peer,
                         ch.name, short_id(ch.session), short_id(ch.device),
                         "lan" if ch.lan else "internet", ch.limit // (1024 * 1024), state.online())
                backoff = DIAL_RETRY_MIN
                send_keys(ch, state)
                broadcast_peers(state)
                # Symmetric with the inbound path: tell the peer whatever it is behind on. Without
                # this an outbound link delivers nothing until the next local copy, which reads as a
                # link that works in one direction only.
                state.catch_up(ch, int(reply["clip_ts"]), str(reply.get("clip_sha", "")))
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
    # puts in HELLO's `name`, so one LAN shows one naming convention and the browse results look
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
                event = f"generated successor {short_key(successor)}, announcing to peers"
        elif phase == "due":
            nxt = s.promoted(now)
            event = f"promoted successor to current key {short_key(nxt.psk)}"
        elif phase == "stranded":
            nxt = s.extended()
            event = f"no peer agreed, extending deadline by {EXTEND_MS // 3600_000}h"
        saved = nxt is not None and state.persist_schedule(nxt)
    if saved:
        log.info("rotation: %s", event)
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
    in the PONG branch of `serve()` run, which keeps the offset the HELLO gave accurate for as long as
    the link lasts. And a link that dies without closing (a cable pulled, a laptop lid shut) would
    otherwise be noticed only when READ_TIMEOUT expires ninety seconds later; a ping that fails is a
    dead link found in thirty.

    prune rides along because its only other caller is receiving a file, so a PC that only ever
    sends would keep everything for ever, and `keep_hours` would be a setting that does nothing on
    it.
    """
    while True:
        time.sleep(HEARTBEAT_INTERVAL)
        with state.lock:
            targets = list(state.clients)
        for c in targets:
            c.ping()
        try:
            state.cache.prune(state.keep_paths())
        except Exception as e:
            log.info("prune failed: %s", e)


# How long the goodbyes may take between them. Whoever asked the service to leave ends it by force a
# little later, and a link whose peer is gone can block a send for much longer than either.
GOODBYE_TIMEOUT_S = 1.0


def say_goodbye(state: SyncState):
    """Tell every peer we are going, on the way out.

    Without it each of them waits out a full READ_TIMEOUT before deciding we are gone, and in the
    meantime keeps handing clips to a socket nobody is reading. It turns ninety seconds of a peer
    talking to a corpse into an immediate, deliberate close.
    """
    with state.lock:
        targets = list(state.clients)
    threads = [threading.Thread(target=c.bye, args=("shutting down",), daemon=True) for c in targets]
    for t in threads:
        t.start()
    deadline = time.monotonic() + GOODBYE_TIMEOUT_S
    for t in threads:
        t.join(max(0.0, deadline - time.monotonic()))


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
    hello = state.hello(lan=False)
    drift = audit_hello_sent(hello)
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
             hello["data_out"],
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
    # Early, so that a service still digesting its folder can already be told to leave.
    stop = clipsync_config.create_stop_event()
    if not stop:
        log.warning("no stop event; this service can only be ended by force")
    cfg = Cfg()
    state = SyncState(cfg, FileCache(cfg))
    # First line of every run. The session is per-process (see clipsync_node), so this is what ties
    # every later "client <session> connected" in this file to the run it belongs to. Reading the
    # identity here makes the key on first start, before anything dials or listens.
    log.info("ClipSync %s, session %s, device %s (protocol %d)", node_name(), short_id(session_id()),
             device(), PROTOCOL_VERSION)

    # A key with no recorded start date is 55 years old by arithmetic and zero seconds old by
    # intent, and schedule_from_raw resolves that to "now" in memory only, so every restart would
    # reset the clock and a rotation window that needs 12 hours would never be reached. Write it
    # down once.
    # Here and not in clipsync_config, which must stay free of side effects.
    if cfg.psk_hex and int(read_config().get("psk_since", 0) or 0) == 0 \
            and state.persist_schedule(cfg.keys):      # cfg.keys.since is already now
        log.info("key age was unknown; recorded as starting now")
    startup_report(cfg, state)

    # The rotation thread runs unconditionally; the check inside is what skips when rotate is off.
    threading.Thread(target=rotation_thread, args=(state,), daemon=True, name="clipsync-rotation").start()
    threading.Thread(target=heartbeat_thread, args=(state,), daemon=True, name="clipsync-heartbeat").start()
    for _sig in (signal.SIGINT, signal.SIGTERM):
        try:
            signal.signal(_sig, lambda *_a: user32.PostQuitMessage(0))
        except (ValueError, OSError):
            pass                              # not the main thread, or not supported here

    def start_network():
        threading.Thread(target=server_thread, args=(cfg, state), daemon=True).start()
        if cfg.discovery:
            threading.Thread(target=mdns_thread, args=(cfg,), daemon=True).start()
        if cfg.direct and cfg.peers:
            client_role_thread(cfg, state)

    # The callback does the one thing it must do quickly: note that something changed. The rest is
    # the worker's, see LocalClipboard.run.
    def wndproc(hwnd, msg, wparam, lparam):
        if msg == WM_CLIPBOARDUPDATE:
            state.clipboard.changed()
            return 0
        return user32.DefWindowProcW(hwnd, msg, wparam, lparam)

    threading.Thread(target=state.clipboard.run, daemon=True, name="clipsync-clipboard").start()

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

    def wait_for_stop(message_thread: int):
        if clipsync_config.wait_handle(stop):
            log.info("asked to leave")
            user32.PostThreadMessageW(message_thread, WM_QUIT, 0, 0)

    # Only once the window exists, because a thread has no message queue to post to before that.
    if stop:
        threading.Thread(target=wait_for_stop, args=(kernel32.GetCurrentThreadId(),), daemon=True,
                         name="clipsync-stop").start()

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

    try:
        msg = wt.MSG()
        while user32.GetMessageW(ctypes.byref(msg), None, 0, 0) > 0:
            user32.TranslateMessage(ctypes.byref(msg))
            user32.DispatchMessageW(ctypes.byref(msg))
    finally:
        say_goodbye(state)


def run():
    """
    The service's entry point, shared by `pythonw clipsync.py` and `ClipSync.exe --service`.

    The same `sys.stderr is None` that the handler list above is built around has a second
    consequence, and this is it: the default excepthook prints an uncaught traceback to sys.stderr,
    and in a windowless process there is nowhere for it to go. Left uncaught, any `raise` in main(),
    such as the WinError()s around the listener window or an unreadable config, would end the
    process leaving nothing behind but a missing service. One catch-all puts them in the file
    instead.

    The process is then ended outright rather than by returning. The interpreter waits for every
    thread of the inbound pool before it exits, and one that is reading a data connection may take
    until READ_TIMEOUT, while whoever asked the service to leave waits a few seconds.
    """
    code = 0
    try:
        main()
    except SystemExit:
        raise
    except BaseException:
        log.exception("ClipSync is stopping on an unhandled error")
        code = 1
    logging.shutdown()
    os._exit(code)


if __name__ == "__main__":
    run()
