"""
ClipSync - this PC's clipboard as the rest of the service sees it.
"""
import logging
import threading
import time

from clipsync.clipboard import win32
from clipsync.clipboard.clip import Item
from clipsync.clipboard.win32 import user32
from clipsync.config.settings import Cfg
from clipsync.files.cache import FileCache

log = logging.getLogger('clipsync')

# Another program may hold the clipboard open just as this one needs it, usually for an instant and
# now and then for seconds. How long to leave it between two attempts, and after how long to give up.
_CLIPBOARD_RETRY_S = 0.3
_CLIPBOARD_GIVE_UP_S = 5.0


class LocalClipboard:
    """
    This PC's clipboard, as one device among the others: what is copied here goes to the host, which
    is SyncState, as `on_local_change(item)`, and a clip from a peer is written here, provided that
    the host still says `is_current(item)`.

    Our own writes are recognised by sequence number, not by content: the WM_CLIPBOARDUPDATE a write
    raises is skipped unread, while the user copying the same content again is a new sequence number
    and goes out as a new clip.

    A clipboard that another program holds open is tried again by `run`, the worker thread, for
    _CLIPBOARD_GIVE_UP_S, in both directions. A write is tried once where the clip arrives, so that it
    does not wait for a copy the worker is busy announcing, and is left to the worker in two cases:
    when that finds the clipboard taken, because a link's thread has other frames to read, and when a
    copy made here has not become the current clip yet, because the write would destroy it.

    A picture is converted first, on a thread of its own, because that can take seconds and the link's has
    other frames to read, the PING that keeps the link among them.
    """

    def __init__(self, cfg: Cfg, cache: FileCache, host):
        self.cfg, self.cache, self.host = cfg, cache, host
        # Spans a write and the bookkeeping, because the update the write raises can reach the worker
        # before the setter has returned; it then waits rather than mistaking our write for a copy.
        self.lock = threading.Lock()
        self.converting = threading.Lock()     # one picture at a time, because each can take half a gigabyte
        self.own_seq = 0
        self.unread = False            # the clipboard changed and has not been looked at
        self.reading = False           # it is being looked at, or found taken and to be tried again
        self.unwritten = None          # the (Item, pictures) of a write that found the clipboard taken
        self.work = threading.Event()

    def changed(self):
        """WM_CLIPBOARDUPDATE. Several in a row need one read, not one each: an app that writes text
        and then an image raises two, and only the final state is worth sending."""
        self.unread = True
        self.work.set()

    def put(self, item: Item):
        """Write one clip's content, provided that clip is still the current one."""
        if win32.is_picture(item):
            threading.Thread(target=self._put_picture, args=(item,), daemon=True, name='clipsync-picture').start()
        else:
            self._write(item, [])

    def _put_picture(self, item: Item):
        with self.converting:
            if not self.host.is_current(item):
                return
            try:
                # Not under `lock`, because a copy made here meanwhile is not to wait.
                pictures = win32.pictures(item)
            except (OSError, MemoryError) as e:
                log.warning('cannot read the file for the clipboard: %s', e or 'out of memory')
                return
        self._write(item, pictures)

    def _write(self, item: Item, pictures: list):
        with self.lock:
            if self.unwritten is not None and self.unwritten[0] is item:
                self.unwritten = None
            # Of two clips that arrive together over two links, the older must not be written last.
            if not self.host.is_current(item):
                return
            if self.unread or self.reading:
                self.unwritten = item, pictures
                self.work.set()
                return
            try:
                if item.kind == 'text':
                    written = win32.set_text(item.text, item.sensitive)
                else:
                    written = win32.set_files([m.path for m in item.files()], pictures)
            except win32.ClipboardBusy:
                self.unwritten = item, pictures
                self.work.set()
                return
            if written:
                self.own_seq = written
            else:
                log.warning('failed to set clipboard')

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
                time.sleep(_CLIPBOARD_RETRY_S)
            self.work.clear()
            # Read before writing: a copy made here in the meantime is newer than the clip that waits,
            # and becoming the current one is what drops it.
            with self.lock:
                if self.unread:
                    self.unread, self.reading = False, True
            if self.reading:
                try:
                    # Our own write, recognised without opening the clipboard or saving a screenshot.
                    item = None if self._is_own_write() else win32.read(self.cfg, self.cache)
                    if item is not None:
                        self.host.on_local_change(item)
                    self.reading = False
                except win32.ClipboardBusy:
                    pass
                except Exception as e:
                    self.reading = False
                    log.warning('clipboard read failed: %s', e)
            waiting = self.unwritten
            if waiting is not None:
                self._write(*waiting)
                waiting = self.unwritten
            if not self.reading and waiting is None:
                taken_since = None
            elif taken_since is None:
                taken_since = time.monotonic()
            elif time.monotonic() - taken_since > _CLIPBOARD_GIVE_UP_S:
                log.warning('another program has held the clipboard open for %d s; gave up %s',
                            _CLIPBOARD_GIVE_UP_S, 'reading a copy' if self.reading else f'writing {waiting[0]}')
                if self.reading and waiting is not None:
                    # The clip that waited for the read has not been tried yet.
                    self.reading, taken_since = False, time.monotonic()
                    continue
                self.reading, taken_since = False, None
                with self.lock:
                    if self.unwritten is waiting:
                        self.unwritten = None
