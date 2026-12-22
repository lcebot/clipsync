"""
ClipSync - the Windows clipboard, and the parts of user32, kernel32 and shell32 the service calls.
"""
import ctypes
import ctypes.wintypes as wt
import hashlib
import logging
import os
import re
import struct
import time

from clipsync.clipboard.clip import Item
from clipsync.clipboard.image import bmp_to_png, png_and_dib
from clipsync.config.settings import Cfg
from clipsync.files.cache import FileCache
from clipsync.files.offer import unique_path
from clipsync.system import whole_characters, wide

log = logging.getLogger('clipsync')


user32 = ctypes.WinDLL('user32', use_last_error=True)
kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)
_shell32 = ctypes.WinDLL('shell32', use_last_error=True)

_CF_UNICODETEXT = 13
CF_DIB = 8
CF_HDROP = 15
_GMEM_MOVEABLE = 0x0002
HWND_MESSAGE = wt.HWND(-3)
WM_CLIPBOARDUPDATE = 0x031D
WM_QUIT = 0x0012

_LRESULT = ctypes.c_ssize_t
CTRL_HANDLER = ctypes.WINFUNCTYPE(wt.BOOL, wt.DWORD)
WNDPROC = ctypes.WINFUNCTYPE(_LRESULT, wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM)


class WNDCLASSW(ctypes.Structure):
    _fields_ = [
        ('style', wt.UINT), ('lpfnWndProc', WNDPROC), ('cbClsExtra', ctypes.c_int),
        ('cbWndExtra', ctypes.c_int), ('hInstance', wt.HINSTANCE), ('hIcon', wt.HICON),
        ('hCursor', wt.HANDLE), ('hbrBackground', wt.HBRUSH),
        ('lpszMenuName', wt.LPCWSTR), ('lpszClassName', wt.LPCWSTR),
    ]


for fn, res, args in [
    (user32.DefWindowProcW, _LRESULT, [wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM]),
    (user32.RegisterClassW, wt.ATOM, [ctypes.POINTER(WNDCLASSW)]),
    (user32.CreateWindowExW, wt.HWND, [wt.DWORD, wt.LPCWSTR, wt.LPCWSTR, wt.DWORD, ctypes.c_int,
                                       ctypes.c_int, ctypes.c_int, ctypes.c_int, wt.HWND, wt.HMENU,
                                       wt.HINSTANCE, wt.LPVOID]),
    (user32.AddClipboardFormatListener, wt.BOOL, [wt.HWND]),
    (user32.GetMessageW, wt.BOOL, [ctypes.POINTER(wt.MSG), wt.HWND, wt.UINT, wt.UINT]),
    (user32.TranslateMessage, wt.BOOL, [ctypes.POINTER(wt.MSG)]),
    (user32.DispatchMessageW, _LRESULT, [ctypes.POINTER(wt.MSG)]),
    (user32.PostThreadMessageW, wt.BOOL, [wt.DWORD, wt.UINT, wt.WPARAM, wt.LPARAM]),
    (kernel32.SetConsoleCtrlHandler, wt.BOOL, [CTRL_HANDLER, wt.BOOL]),
    (user32.OpenClipboard, wt.BOOL, [wt.HWND]),
    (user32.CloseClipboard, wt.BOOL, []),
    (user32.EmptyClipboard, wt.BOOL, []),
    (user32.GetClipboardData, wt.HANDLE, [wt.UINT]),
    (user32.SetClipboardData, wt.HANDLE, [wt.UINT, wt.HANDLE]),
    (user32.IsClipboardFormatAvailable, wt.BOOL, [wt.UINT]),
    (user32.RegisterClipboardFormatW, wt.UINT, [wt.LPCWSTR]),
    (user32.GetClipboardSequenceNumber, wt.DWORD, []),
    (_shell32.DragQueryFileW, wt.UINT, [wt.HANDLE, wt.UINT, wt.LPWSTR, wt.UINT]),
    (kernel32.GlobalAlloc, wt.HGLOBAL, [wt.UINT, ctypes.c_size_t]),
    (kernel32.GlobalLock, wt.LPVOID, [wt.HGLOBAL]),
    (kernel32.GlobalUnlock, wt.BOOL, [wt.HGLOBAL]),
    (kernel32.GlobalSize, ctypes.c_size_t, [wt.HGLOBAL]),
    (kernel32.GlobalFree, wt.HGLOBAL, [wt.HGLOBAL]),
    (kernel32.GetModuleHandleW, wt.HMODULE, [wt.LPCWSTR]),
    (kernel32.GetCurrentThreadId, wt.DWORD, []),
]:
    fn.restype, fn.argtypes = res, args


_CF_PNG = user32.RegisterClipboardFormatW('PNG')     # used by Chrome, GIMP, Paint.NET, Discord, ...

# How a program marks what it copies as not to be kept, which password managers do: the first by being
# there, whatever it holds, and the other two by holding a DWORD of 0. Reference:
# https://learn.microsoft.com/en-us/windows/win32/dataxchg/clipboard-formats
_CF_EXCLUDE = user32.RegisterClipboardFormatW('ExcludeClipboardContentFromMonitorProcessing')
_CF_IN_HISTORY = user32.RegisterClipboardFormatW('CanIncludeInClipboardHistory')
_CF_IN_CLOUD = user32.RegisterClipboardFormatW('CanUploadToCloudClipboard')
_NO = bytes(4)


def _open_clipboard(retries=10, delay=0.02) -> bool:
    for _ in range(retries):
        if user32.OpenClipboard(None):
            return True
        time.sleep(delay)
    return False


def _global_bytes(h) -> bytes:
    p = kernel32.GlobalLock(h)
    if not p:
        return b''
    try:
        return ctypes.string_at(p, kernel32.GlobalSize(h))
    finally:
        kernel32.GlobalUnlock(h)


def _global_from_bytes(data: bytes):
    h = kernel32.GlobalAlloc(_GMEM_MOVEABLE, len(data))
    if not h:
        return None
    p = kernel32.GlobalLock(h)
    ctypes.memmove(p, data, len(data))
    kernel32.GlobalUnlock(h)
    return h


def _dib_to_bmp(dib: bytes) -> bytes:
    """Prepend a BITMAPFILEHEADER so a CF_DIB blob becomes a .bmp file."""
    hdr = struct.unpack_from('<I', dib, 0)[0]
    if hdr >= 40:
        bpp = struct.unpack_from('<H', dib, 14)[0]
        compression = struct.unpack_from('<I', dib, 16)[0]
        clr_used = struct.unpack_from('<I', dib, 32)[0]
        entry = 4
    else:                                   # BITMAPCOREHEADER
        bpp = struct.unpack_from('<H', dib, 10)[0]
        compression, clr_used, entry = 0, 0, 3
    colors = clr_used if clr_used else ((1 << bpp) if bpp <= 8 else 0)
    masks = 12 if (compression == 3 and hdr == 40) else 0
    offset = 14 + hdr + masks + colors * entry
    return b'BM' + struct.pack('<IHHI', 14 + len(dib), 0, 0, offset) + dib


_ONE_URL = re.compile(r'\s*[A-Za-z][A-Za-z0-9+.-]*://\S+\s*')


class ClipboardBusy(Exception):
    """Another program holds the clipboard open."""


def _save_capture(cache: FileCache, data: bytes, ext: str, mime: str) -> Item:
    """A file for an image that exists only in memory: the one the cache has of these bytes already,
    or a new one. The screenshot tool writes every capture to the clipboard twice (see
    REPEAT_COPY_WINDOW_S in clipsync.sync.state), and the second would otherwise leave a file nothing
    refers to."""
    sha = hashlib.sha256(data).hexdigest()
    path = cache.get(sha)
    if path is None:
        path = unique_path(cache.folder, time.strftime('clip_%Y%m%d_%H%M%S') + ext)
        with open(path, 'wb') as f:
            f.write(data)
    return Item.from_path(path, mime, sha)


def _format_handle(fmt: int):
    """The handle of one format on the open clipboard, or None. A program that renders a format only
    when it is asked for does so in here."""
    return user32.GetClipboardData(fmt) if user32.IsClipboardFormatAvailable(fmt) else None


def _marked_sensitive() -> bool:
    """Whether the source of what is on the open clipboard asked for it not to be kept."""
    if user32.IsClipboardFormatAvailable(_CF_EXCLUDE):
        return True
    for fmt in (_CF_IN_HISTORY, _CF_IN_CLOUD):
        h = _format_handle(fmt)
        if h and _global_bytes(h)[:4] == _NO:
            return True
    return False


def _grab(passed_over):
    """
    The content that counts, as the clipboard holds it: (CF_HDROP, paths), (_CF_UNICODETEXT, (text,
    sensitive)), (_CF_PNG, bytes), (CF_DIB, bytes) or (None, None). `passed_over` is a list of paths of
    no use to the caller, which has the next best content instead.

    Files, then text, then an image, because a spreadsheet or a note puts a picture of the text beside
    it, and the text is what was copied. A text that is one URL and nothing else is the exception, as
    long as there is an image: a browser that copies an image adds the address it came from.

    The clipboard is open only while memory is copied out of it, because every other program waits
    for as long as it is. Everything that reads a disk or converts anything is `read`'s.
    """
    if not _open_clipboard():
        raise ClipboardBusy
    try:
        h = _format_handle(CF_HDROP)
        if h:
            paths = []
            for i in range(_shell32.DragQueryFileW(h, 0xFFFFFFFF, None, 0)):
                buf = ctypes.create_unicode_buffer(32768)
                _shell32.DragQueryFileW(h, i, buf, 32768)
                paths.append(buf.value)
            if paths and paths != passed_over:
                return CF_HDROP, paths
        text = None
        h = _format_handle(_CF_UNICODETEXT)
        if h:
            p = kernel32.GlobalLock(h)
            if p:
                try:
                    text = ctypes.wstring_at(p)
                finally:
                    kernel32.GlobalUnlock(h)
        if text is not None and text.strip() and not _ONE_URL.fullmatch(text):
            return _CF_UNICODETEXT, (text, _marked_sensitive())
        h = _format_handle(_CF_PNG)
        if h:
            data = _global_bytes(h)
            if data[:8] == b'\x89PNG\r\n\x1a\n':
                return _CF_PNG, data
        h = _format_handle(CF_DIB)
        if h:
            return CF_DIB, _global_bytes(h)
        if text is not None:
            return _CF_UNICODETEXT, (text, _marked_sensitive())
        return None, None
    finally:
        user32.CloseClipboard()


def read(cfg: Cfg, cache: FileCache):
    """
    The content on the clipboard that counts: files, then text, then an image, except that an image goes
    before a text that is only a URL (see _grab). None if nothing usable.
    Images that only exist in memory are written to files_dir so they can be served later.
    Raises ClipboardBusy when another program does not let go of the clipboard.
    """
    fmt, data = _grab(None)
    # 1. files copied in Explorer (or any app that offers CF_HDROP). Every file of the copy goes, as
    # one clip. A folder is skipped with everything in it: walking a tree, whatever its depth and
    # however many entries it holds, is not something a clipboard copy should set off.
    while fmt == CF_HDROP:
        # All or nothing: over the larger limit, the one for the LAN, no peer could take the whole copy,
        # and a part of it is not what the user copied.
        limit = cfg.file_limit(lan=True)
        paths = []
        for path in data:
            if os.path.isfile(path):
                paths.append(path)
            else:
                log.info('skip %s: not a file', path)
        # Before any is read for its digest.
        if len(paths) > limit.count:
            log.info('skip a copy of %d files, over the limit of %d', len(paths), limit.count)
            return None
        files = [Item.from_path(path, digest_of=cache.digest_of) for path in paths]
        if files:
            item = files[0] if len(files) == 1 else Item.group(files)
            if not item.amount.within(limit):
                log.info('skip a copy of %s, over the limit of %s', item.amount, limit)
                return None
            return item
        # Not one file among them. Asked again rather than grabbed along with the paths, because the
        # image or text beside them is rarely wanted and can be costly to render. A copy made in the
        # meantime has other paths, which are then looked at in the same way.
        fmt, data = _grab(data)
    # 2. text
    if fmt == _CF_UNICODETEXT:
        text, sensitive = data
        return Item('text', text=whole_characters(text).replace('\r\n', '\n'), sensitive=sensitive)
    # 3. an image (screenshot tool, browser "copy image", ...)
    if fmt == _CF_PNG:
        return _save_capture(cache, data, '.png', 'image/png')
    if fmt == CF_DIB:
        bmp = _dib_to_bmp(data)
        try:
            png = bmp_to_png(bmp)
        except OSError as e:
            # A DIB layout WIC does not read still travels, as the BMP it already is.
            log.info('DIB to PNG conversion failed, sending the BMP: %s', e)
            return _save_capture(cache, bmp, '.bmp', 'image/bmp')
        return _save_capture(cache, png, '.png', 'image/png')
    return None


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


def _write(required: tuple, *optional: tuple) -> int:
    """Replace the clipboard with `required` and any `optional` renditions or marks, each (format, bytes).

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


def set_text(text: str, sensitive: bool = False) -> int:
    """Put text on the clipboard; returns the write's sequence number, or 0 (see _write)."""
    data = text.replace('\r\n', '\n').replace('\n', '\r\n')
    # A sensitive text is kept out of the cloud clipboard, and Win+V on this PC still lists it, as the
    # user wants. ExcludeClipboardContentFromMonitorProcessing and CanIncludeInClipboardHistory are not
    # set, because either would take it out of that list.
    marks = [(_CF_IN_CLOUD, _NO)] if sensitive else []
    return _write((_CF_UNICODETEXT, wide(data)), *marks)


def is_picture(item: Item) -> bool:
    """Does `item` go on the clipboard as a picture too? A group does not, having no one picture to paste."""
    return item.kind == 'file' and item.mime.startswith('image/')


def pictures(item: Item) -> list:
    """
    What the clipboard gets for a received image beside the file itself, each (format, bytes), so that
    image-aware apps paste the picture: a DIB, and a PNG where png_and_dib has one. Takes seconds for a
    large one.

    :raises OSError: when the file cannot be read
    """
    with open(item.path, 'rb') as f:
        data = f.read()
    is_png = item.mime == 'image/png'
    try:
        png, dib = png_and_dib(data, is_png)
    except (OSError, MemoryError) as e:
        log.info('image conversion skipped: %s', e or 'out of memory')
        png, dib = data if is_png else None, None
    return [(fmt, rendition) for fmt, rendition in ((CF_DIB, dib), (_CF_PNG, png)) if rendition]


def set_files(paths: list, renditions=()) -> int:
    """
    Put saved files on the clipboard: CF_HDROP with every path, which pastes as files in Explorer and in
    apps that accept dropped files, and the `renditions` that `pictures` has made of a single image. An app
    that takes only one file takes the first.  Returns the write's sequence number, or 0 (see _write).
    """
    # DROPFILES { pFiles=20, pt=(0,0), fNC=0, fWide=1 } + the paths, each terminated, + one more terminator
    drop = struct.pack('<IiiII', 20, 0, 0, 0, 1) + b''.join(map(wide, paths)) + wide('')
    return _write((CF_HDROP, drop), *renditions)
