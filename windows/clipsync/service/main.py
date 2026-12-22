"""
ClipSync - the service: one process per PC, from logon until it is asked to leave.

Packaged, it runs as `ClipSync.exe --service`. Running it from source, as `python launcher.py --service`, is
for debugging only, and nothing here goes out of its way for that beyond leaving on Ctrl+C.
"""
import ctypes
import ctypes.wintypes as wt
import itertools
import logging
import os
import sys
import tempfile
import threading
import time
from signal import CTRL_BREAK_EVENT, CTRL_C_EVENT

from clipsync.clipboard.win32 import (CTRL_HANDLER, HWND_MESSAGE, WM_CLIPBOARDUPDATE, WM_QUIT, WNDCLASSW, WNDPROC,
                                      kernel32, user32)
from clipsync.config.paths import LOG_PATH
from clipsync.config.schedule import PRE_RETIRE_MS, now_ms, short_key, stored_time
from clipsync.config.settings import Cfg, ConfigError, NoConfigYet, read_config
from clipsync.files.cache import FileCache
from clipsync.network.channel import PROTOCOL_VERSION, audit_hello_sent
from clipsync.security.identity import device, node_name
from clipsync.service.dialler import start_dialling
from clipsync.service.mdns import mdns_thread
from clipsync.service.server import server_thread
from clipsync.service.stop_event import create_stop_event, wait_handle
from clipsync.sync.state import SyncState

log = logging.getLogger('clipsync')


_LOG_MAX_BYTES = 128 * 1024  # roll clipsync.log over at this size; see _RotatingLog


class _RotatingLog(logging.FileHandler):
    """
    A file handler that keeps one generation: at _LOG_MAX_BYTES the current log becomes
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

    def __init__(self, path, max_bytes=_LOG_MAX_BYTES):
        super().__init__(path, encoding='utf-8')
        self.max_bytes = max_bytes
        # From baseFilename, which FileHandler has already made absolute, and not from `path`:
        # os.replace below uses baseFilename, so a relative path would otherwise rename the log into
        # whatever the working directory happens to be rather than next to itself.
        self.old_path = self.baseFilename + '.old'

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
            # such as a long traceback, rolls before writing, then rolls again on the next record,
            # and the second roll overwrites .old with that one record and then throws it away too.
            # The limit is a ceiling for ordinary lines, not a promise to truncate one enormous one.
            return False
        # Counted in bytes, not characters: the stream is UTF-8, and a peer name or a received file
        # name can put the two a long way apart.
        return pos + len(self.format(record).encode('utf-8')) + 1 > self.max_bytes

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


def _set_up_logging():
    problem = None
    try:
        os.makedirs(os.path.dirname(LOG_PATH), exist_ok=True)    # data/ does not exist before the first run
        handlers = [_RotatingLog(LOG_PATH)]
    except OSError as e:
        # A folder this account cannot write to costs the files, see clipsync.files.cache, but not the text,
        # and the reason has to be written down somewhere.
        problem = e
        handlers = [_RotatingLog(os.path.join(tempfile.gettempdir(), os.path.basename(LOG_PATH)))]
    # The check is not defensive programming, it is the documented state this service normally runs in:
    # "Under some conditions stdin, stdout and stderr as well as the original values __stdin__,
    # __stdout__ and __stderr__ can be None. It is usually the case for Windows GUI apps that aren't
    # connected to a console and Python apps started with pythonw."
    # (https://docs.python.org/3/library/sys.html#sys.__stdout__). logging.StreamHandler(None) would
    # fall back to sys.stderr, which is None too, and every record would then raise inside logging.
    # The file handler is therefore not the *second* log, it is the only one.
    if sys.stdout is not None:          # absent under pythonw.exe
        handlers.append(logging.StreamHandler(sys.stdout))
    logging.basicConfig(level=logging.INFO, format='%(asctime)s %(levelname)s %(message)s', handlers=handlers)
    if problem is not None:
        log.warning('the log is here because it cannot be written to %s: %s', LOG_PATH, problem)


_HEARTBEAT_INTERVAL = 30    # seconds between PINGs, matching Android's PING_WIFI_MS
_PRUNE_EVERY = 60           # heartbeats between two looks at the folder, which makes half an hour
_MUTEX = []            # the single-instance handle, held for the life of the process


def _single_instance() -> bool:
    """Take the named mutex that says "the ClipSync service is running here".

    Four things can start this service: the scheduled task at logon, the installer, the settings
    window's Apply, and a person double-clicking it, and two of them running at once is not
    harmless. Both register a clipboard listener, so every copy is read twice and broadcast twice;
    both build a FileCache over the same folder, so each one's prune deletes the other's partial
    files mid-transfer. The exclusive bind of the listening socket is not enough of a guard,
    because the loser would only exit after it had already done the damage.

    Returns False when another instance holds it. A failure to create one at all is not treated as
    a refusal: being unable to tell is not a reason not to run.

    This is a *coordination* check, not a security boundary: Microsoft's CreateMutexW page points
    out that anyone can create the name first and keep an application from starting. The thing that
    actually guarantees one listener is the exclusive bind in server_thread(); the mutex only exists
    so that the second instance stops before it has registered a clipboard listener and started
    pruning the other one's partial files.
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
    h = kernel32.CreateMutexW(None, False, 'Global\\ClipSyncService')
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
        log.error('a ClipSync service is already running under another account on this PC')
        return False
    return True


def _startup_report(cfg: Cfg, state: SyncState):
    """One line naming the facts that otherwise fail silently.

    Every one of these presents as "it just does not work, and there is nothing in the log": a key
    whose age is unknown so rotation never fires, a ring entry nothing can parse, a `data_out`
    nobody honours, two PCs on one LAN invisible to each other because this end advertises but does
    not browse, a folder of files that grows for ever when nothing prunes it. Printing them costs a
    directory scan at start-up.
    """
    s = state.keys.schedule
    now = now_ms()
    age = max(0, now - s.since) // 60000
    ring = len(s.old)
    hello = state.hello(lan=False)
    drift = audit_hello_sent(hello)
    if drift:
        log.warning('hello audit: %s', drift)
    try:
        files = [e for e in os.scandir(state.cache.folder) if e.is_file()]
        used = sum(e.stat().st_size for e in files)
    except OSError:
        files, used = [], 0
    log.info('config: key %s age %dh%02dm (rotate %s, next %s), ring %d old key(s), '
             'listening [::]:%d, data_out %s, discovery %s, files in %s (%.1f MB, %d files, '
             'keep %sh / %s MB)',
             short_key(s.psk), age // 60, age % 60, 'on' if state.keys.rotate else 'off',
             short_key(s.next) if s.next else 'none', ring, cfg.port,
             hello['data_out'],
             'advertise only (this end does not browse)' if cfg.discovery else 'off',
             state.cache.folder, used / (1024 * 1024), len(files),
             cfg.keep_hours or 'forever', cfg.keep_max_bytes // (1024 * 1024) or 'unlimited')
    if state.keys.rotate and s.psk and now - s.since < PRE_RETIRE_MS:
        log.info('rotation: nothing due for another %dh',
                 (PRE_RETIRE_MS - (now - s.since)) // 3600_000)


def _heartbeat_thread(state: SyncState):
    """PING every link every _HEARTBEAT_INTERVAL, and run the folder housekeeping while we are here.

    Sending PINGs, and not only answering them, is what lets the four-timestamp offset calculation in
    the PONG branch of the link loop run, which keeps the offset the HELLO gave accurate for as long
    as the link lasts. And a link that dies without closing (a cable pulled, a laptop lid shut) would
    otherwise be noticed only when READ_TIMEOUT expires ninety seconds later; a ping that fails is a
    dead link found in thirty. A link that takes nothing at all for a whole interval is closed as well,
    since what is queued on it, the PING included, is going nowhere.

    prune rides along because its only other caller is receiving a file, so a PC that only ever
    sends would keep everything for ever, and `keep_hours` would be a setting that does nothing on
    it. Its limits are counted in hours, so it looks far less often than the links need.
    """
    for beat in itertools.count():
        time.sleep(_HEARTBEAT_INTERVAL)
        with state.links.lock:
            targets = list(state.links.clients)
        for c in targets:
            if c.stuck(_HEARTBEAT_INTERVAL):
                log.info('%s has taken nothing for %d s, closing its link', c.name, _HEARTBEAT_INTERVAL)
                c.close()
            else:
                c.ping()
        if beat % _PRUNE_EVERY == 0:
            try:
                state.cache.prune(state.files.held_paths())
            except Exception as e:
                log.info('prune failed: %s', e)


# How long the goodbyes may take between them, to the peers and to the LAN. Whoever asked the service to
# leave ends it by force a little later, and a link whose peer is gone can block a send for much longer
# than either.
_GOODBYE_TIMEOUT_S = 1.0


def _say_goodbye(state: SyncState, advertiser: threading.Thread, leaving: threading.Event):
    """Tell every peer we are going, and take the mDNS advertisement back, on the way out.

    Without it each of them waits out a full READ_TIMEOUT before deciding we are gone, and in the
    meantime keeps handing clips to a socket nobody is reading. It turns ninety seconds of a peer
    talking to a corpse into an immediate, deliberate close. An advertisement left behind has every
    phone on the LAN dial a PC that is not there until the record expires.
    """
    leaving.set()
    with state.links.lock:
        targets = list(state.links.clients)
    deadline = time.monotonic() + _GOODBYE_TIMEOUT_S
    for c in targets:
        c.bye('shutting down')
    for c in targets:
        c.wait_closed(max(0.0, deadline - time.monotonic()))
    if advertiser.is_alive():
        advertiser.join(max(0.0, deadline - time.monotonic()))


def main():
    if not _single_instance():
        log.error('another ClipSync service is already running; this one is exiting')
        return
    # Early, so that a service that is still starting can already be told to leave.
    stop = create_stop_event()
    if not stop:
        log.warning('no stop event; this service can only be ended by force')
    cfg = Cfg()
    cache = FileCache(cfg)
    state = SyncState(cfg, cache)
    # First line of every run. Reading the identity here makes the seed on first start, before anything
    # dials or listens.
    log.info('ClipSync %s, device %s (protocol %d)', node_name(), device(), PROTOCOL_VERSION)

    # A key with no recorded start date is 55 years old by arithmetic and zero seconds old by
    # intent, and schedule_from_raw takes the time the file was last written, in memory only, so every
    # change of a setting would reset the clock and a rotation window that needs 12 hours might never be
    # reached. Write it down once.
    # Here and not in clipsync.config.settings, which must stay free of side effects.
    if cfg.keys.psk and stored_time(read_config(), 'psk_since') == 0 \
            and state.keys.persist(cfg.keys):      # cfg.keys.since is resolved already
        log.info('key age was unknown; recorded as starting when the settings were last written')
    _startup_report(cfg, state)

    # The rotation thread runs unconditionally; the check inside is what skips when rotate is off.
    threading.Thread(target=state.keys.run, daemon=True, name='clipsync-rotation').start()
    threading.Thread(target=_heartbeat_thread, args=(state,), daemon=True, name='clipsync-heartbeat').start()

    leaving = threading.Event()
    advertiser = threading.Thread(target=mdns_thread, args=(cfg, leaving), daemon=True, name='clipsync-mdns')

    # The callback does the one thing it must do quickly: note that something changed. The rest is
    # the worker's, see LocalClipboard.run.
    def wndproc(hwnd, msg, wparam, lparam):
        if msg == WM_CLIPBOARDUPDATE:
            state.clipboard.changed()
            return 0
        return user32.DefWindowProcW(hwnd, msg, wparam, lparam)

    threading.Thread(target=state.clipboard.run, daemon=True, name='clipsync-clipboard').start()

    proc = WNDPROC(wndproc)  # keep a reference alive
    wc = WNDCLASSW()
    wc.lpfnWndProc = proc
    wc.hInstance = kernel32.GetModuleHandleW(None)
    wc.lpszClassName = 'ClipSyncListener'
    if not user32.RegisterClassW(ctypes.byref(wc)):
        raise ctypes.WinError(ctypes.get_last_error())
    hwnd = user32.CreateWindowExW(0, wc.lpszClassName, 'ClipSync', 0, 0, 0, 0, 0,
                                  HWND_MESSAGE, None, wc.hInstance, None)
    if not hwnd:
        raise ctypes.WinError(ctypes.get_last_error())
    if not user32.AddClipboardFormatListener(hwnd):
        raise ctypes.WinError(ctypes.get_last_error())
    log.info('clipboard listener ready, files go to %s', cache.folder)

    # Only once the window exists, because a thread has no message queue to post to before that.
    message_thread = kernel32.GetCurrentThreadId()

    def wait_for_stop():
        if wait_handle(stop):
            log.info('asked to leave')
            user32.PostThreadMessageW(message_thread, WM_QUIT, 0, 0)

    if stop:
        threading.Thread(target=wait_for_stop, daemon=True, name='clipsync-stop').start()

    # Windows calls this on a thread of its own. A signal handler of Python's would run on this one, which
    # waits for window messages and would get to it with the next copy.
    def console(event):
        if event not in (CTRL_C_EVENT, CTRL_BREAK_EVENT):
            return False
        user32.PostThreadMessageW(message_thread, WM_QUIT, 0, 0)
        return True

    on_console = CTRL_HANDLER(console)  # keep a reference alive
    kernel32.SetConsoleCtrlHandler(on_console, True)

    # Only now: a device that connects can immediately be sent a clip, and answering one means
    # writing this PC's clipboard, so the listener window has to exist first. Being reached needs no
    # delay; the listening socket is a wildcard bind and serves interfaces that appear later anyway,
    # and the mDNS advertiser waits for the address list to settle.
    threading.Thread(target=server_thread, args=(cfg, state), daemon=True).start()
    if cfg.discovery:
        advertiser.start()
    # start_delay is for a PC whose DDNS record is published by something else at boot, where dialling
    # before the record exists costs a full back-off ladder of failures before the first success.
    if cfg.direct and cfg.peers:
        if cfg.start_delay > 0:
            log.info('dialling delayed by %ds', cfg.start_delay)
            t = threading.Timer(cfg.start_delay, start_dialling, args=(cfg, state))
            t.daemon = True     # a pending delay is not a reason the service cannot be stopped
            t.start()
        else:
            start_dialling(cfg, state)

    try:
        msg = wt.MSG()
        while user32.GetMessageW(ctypes.byref(msg), None, 0, 0) > 0:
            user32.TranslateMessage(ctypes.byref(msg))
            user32.DispatchMessageW(ctypes.byref(msg))
    finally:
        _say_goodbye(state, advertiser, leaving)
        cache.save_pending()


def run():
    """
    The service's entry point, see launcher.py.

    The same `sys.stderr is None` that _set_up_logging is built around has a second
    consequence, and this is it: the default excepthook prints an uncaught traceback to sys.stderr,
    and in a windowless process there is nowhere for it to go. Left uncaught, any `raise` in main(),
    such as the WinError()s around the listener window, would end the process leaving nothing behind
    but a missing service. One catch-all puts them in the file instead.

    Settings the service cannot run with are the user's to correct rather than a fault here, so they
    get one line and no traceback. No settings at all is a PC where ClipSync is installed and not set
    up yet, which is no failure, and an exit code of 0 keeps the scheduled task from trying again.

    The process is then ended outright rather than by returning. The interpreter waits for every
    thread of the inbound pool before it exits, and one that is reading a data connection may take
    until READ_TIMEOUT, while whoever asked the service to leave waits a few seconds.
    """
    _set_up_logging()
    code = 0
    try:
        main()
    except NoConfigYet as e:
        log.info('%s', e)
    except ConfigError as e:
        log.error('%s', e)
        code = 1
    except BaseException:
        log.exception('ClipSync is stopping on an unhandled error')
        code = 1
    logging.shutdown()
    os._exit(code)
