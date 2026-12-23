"""
ClipSync - the files this PC has, by digest.
"""
import contextlib
import hashlib
import json
import logging
import os
import pathlib
import re
import secrets
import tempfile
import threading
import time

from clipsync.config import paths
from clipsync.config.settings import DEFAULTS, Cfg
from clipsync.files.offer import PART_SUFFIX, Offer, sha256_file
from clipsync.files.partial import Partial

log = logging.getLogger('clipsync')

_MAP_SUFFIX = Partial.map_path(PART_SUFFIX)
_SAVE_EVERY_S = 30          # how often the index is written while a folder is being digested
_SAVE_DELAY_S = 2.0         # how long a change waits for others to be written with it


def _key(path: str) -> str:
    """A file's name as the index knows it: in one case, since a program may hand over another."""
    return os.path.normcase(os.path.basename(path))


def _check_folder(folder: str):
    """Make `folder` if need be. Raises OSError unless files can be made, renamed, deleted and listed in it."""
    os.makedirs(folder, exist_ok=True)
    # Tried, because a transfer needs every one of these and some folders allow only the first. The names
    # are always the same, so that a folder nothing can be deleted from gets one such file and not one with
    # each start, and they are those of partial files, which the scan clears away.
    made, renamed = (os.path.join(folder, n + PART_SUFFIX) for n in ('check', 'checked'))
    with open(made, 'wb'):
        pass
    os.replace(made, renamed)
    os.remove(renamed)
    os.scandir(folder).close()


def _choose_folder(wanted: str) -> str:
    """
    Where this run keeps files: `wanted`, the folder of the settings, unless it cannot be used, as when its
    drive is away. Then the default folder, and if that one is closed to this account, one beside it under
    a name that is nobody else's. Such a folder is used again by later starts, or each would leave one.

    With no place at all it is `wanted` again: every file is then refused until that folder can be used,
    and text goes on.

    Decided once per run, because moving to another folder in the middle would leave an index, partial files
    and the files of the current clip behind. What a folder has received stays there when a later start uses
    another one, as it does when the setting is changed, and is pruned whenever that folder is in use.
    """
    default = os.path.join(paths.ROOT, DEFAULTS['files_dir'])
    root, name = os.path.split(default)
    made_before = []
    with contextlib.suppress(OSError):
        made_before = sorted(os.path.join(root, n) for n in os.listdir(root)
                             if re.fullmatch(re.escape(name) + '-[0-9a-f]{8}', n))
    new = f'{default}-{secrets.token_hex(4)}'
    for folder in dict.fromkeys((wanted, default, *made_before, new)):
        try:
            _check_folder(folder)
        except OSError as e:
            log.warning('cannot keep files in %s: %s', folder, e)
            continue
        if folder != wanted:
            log.warning('files go to %s until the next start', folder)
        return folder
    with contextlib.suppress(OSError):
        os.rmdir(new)
    log.error('there is no folder to keep files in, so only text is received until %s can be used', wanted)
    return wanted


class FileCache:
    """
    sha256 -> local path of every file we have (received into files_dir, or copied locally).
    Lets an OFFER be answered with HAVE instead of transferring the bytes again, and serves WANTs.

    The digests are remembered between runs in %TMP%, keyed by name + size + mtime. Without that,
    every logon would hash the whole folder again, up to keep_max_mb of reading. The index is a cache in
    the strict sense: delete it and the only consequence is that reading. It lives in %TMP% and not
    next to the files for exactly that reason, and because the folder it describes is the user's, not
    ours to litter.

    Files the index does not know are digested by a thread of their own, because the folder may hold tens
    of gigabytes that were there before ClipSync, and the service must not wait for them. Until a file's
    turn comes it is one this PC does not know it has, which at worst has it transferred once more.
    """

    INDEX_VERSION = 2          # an index of any other version is discarded and rebuilt

    def __init__(self, cfg: Cfg):
        self.cfg = cfg
        self.lock = threading.Lock()
        self._save_lock = threading.Lock()     # held across a write of the index, and taken before `lock`
        self._saver: threading.Timer | None = None     # writes the changes made since the last write
        # maps a sha to (path, size, mtime_ns). The last two are how `get` knows that the file still
        # holds what was digested: a file the user copied is theirs, and they may have edited it since.
        self.by_sha = {}
        # The real path of the folder in use, and the one spelling of every path built here. The setting may
        # name the folder in another case, or by way of a junction or a subst drive.
        self.folder = os.path.realpath(_choose_folder(cfg.files_dir))
        # maps a sha to the partial file of an interrupted transfer that nothing is feeding. Only the
        # path, so that the one Partial of a file is the one its Fetch holds.
        self.parked = {}
        # maps the sha of a received file to the name it arrived with, where the copy on disk has another,
        # such as one with the " (1)" that keeps it apart from an older file. A relay offers it on under the
        # original. Kept in the index, and only for the files in there.
        self.names = {}
        self.index_path = self._index_path()
        # maps a name, as _key spells it, to [sha, size, mtime_ns, origin]. `origin` is "remote" for a file this service
        # received and "local" for anything else, such as a screenshot we wrote or a file the user
        # dropped in the folder. Only prune reads it, and only to decide what it may delete.
        self.index = self._load_index()
        rest = self._scan()
        if rest or self.parked:
            # At the ordinary priority: a thread below it can be kept from running by a busy PC while it
            # holds the interpreter's lock, and the whole service with it.
            threading.Thread(target=self._catch_up, args=(rest, list(self.parked)), daemon=True,
                             name='clipsync-digest').start()

    def _index_path(self) -> pathlib.Path:
        # one index per files_dir: the same %TMP% may serve several folders over time, and an
        # index describing a different folder is worse than none
        key = hashlib.sha256(self.folder.lower().encode('utf-8')).hexdigest()[:16]
        return pathlib.Path(tempfile.gettempdir()) / f'clipsync-index-{key}.json'

    def _load_index(self) -> dict:
        try:
            doc = json.loads(self.index_path.read_text(encoding='utf-8'))
            if doc.get('v') == self.INDEX_VERSION and doc.get('dir') == self.folder:
                self.names = dict(doc.get('names', {}))
                return {os.path.normcase(k): list(v) for k, v in doc.get('files', {}).items()}
        except (OSError, ValueError, TypeError):
            pass
        return {}

    def _save_soon_locked(self):
        """The index has changed. It is written as a whole, so the changes of a moment, such as the
        members of one group, share a write. The caller holds `lock`."""
        if self._saver is None:
            self._saver = threading.Timer(_SAVE_DELAY_S, self.save_pending)
            self._saver.daemon = True
            self._saver.start()

    def save_pending(self):
        """Write the changes that wait for their write now, if there are any."""
        self._save_index(only_pending=True)

    def _save_index(self, only_pending=False):
        """Write the index. The caller does not hold `lock`, which is let go of before the disk is."""
        with self._save_lock:
            with self.lock:
                if self._saver is not None:
                    self._saver.cancel()
                    self._saver = None
                elif only_pending:
                    return
                here = {entry[0] for entry in self.index.values()}
                self.names = {sha: name for sha, name in self.names.items() if sha in here}
                text = json.dumps({'v': self.INDEX_VERSION, 'dir': self.folder, 'files': self.index,
                                   'names': self.names})
            try:
                tmp = self.index_path.with_suffix('.tmp')
                tmp.write_text(text, encoding='utf-8')
                os.replace(tmp, self.index_path)
            except OSError as e:
                log.info('cannot write the digest index (%s); it will be rebuilt next time', e)

    def _scan(self) -> list:
        """One pass over files_dir that reads no file's content: note partials to resume, drop orphans, and
        take what the index knows. Returns what is new or changed, each a (path, size, mtime_ns)."""
        fresh, rest = {}, []
        try:
            entries = list(os.scandir(self.folder))
        except OSError as e:
            log.warning('cannot read %s: %s', self.folder, e)
            return rest
        for e in entries:
            try:
                n, p = e.name, e.path
                if n.endswith(PART_SUFFIX):
                    try:
                        pt = Partial.load(p)
                        if pt.sha in self.parked:
                            raise ValueError('there is another one for this file')
                        self.parked[pt.sha] = p
                        log.info('resumable transfer found: %s', pt)
                    except Exception:
                        Partial.remove(p)
                elif n.endswith(_MAP_SUFFIX) or n.endswith(_MAP_SUFFIX + '.tmp'):
                    if not os.path.exists(p[:p.rindex(PART_SUFFIX)] + PART_SUFFIX):
                        os.remove(p)
                elif e.is_file():
                    st = e.stat()
                    known = self.index.get(_key(n))
                    if known:
                        # Also when the file looks changed: the digest to come tells whether it is, and so
                        # whether it is still the file that was received.
                        fresh[_key(n)] = known
                    # size and mtime together: a file whose content changed but kept both is a
                    # file someone built to be mistaken for another one, and it would have to
                    # survive our own writes, which always produce a new name
                    if known and known[1:3] == [st.st_size, st.st_mtime_ns]:
                        self.by_sha[known[0]] = (p, st.st_size, st.st_mtime_ns)
                    elif known or st.st_size <= self.cfg.file_limit(lan=True).size:
                        # A large file nobody knows is not worth reading, since no peer would offer it. One
                        # that was received is known whatever its size, because its sender may have lifted
                        # the limit, and forgetting it would keep prune from ever deleting it.
                        rest.append((p, st.st_size, st.st_mtime_ns))
            except OSError:
                pass
        self.index = fresh                      # entries whose file is gone die here
        self._save_index()
        if self.by_sha or rest:
            log.info('file cache: %d file(s) in %s from the index, %d to digest', len(self.by_sha), self.folder,
                     len(rest))
        return rest

    def _catch_up(self, rest: list, parked: list):
        """
        What the scan left to do that means reading whole files, on a thread that ends with the process
        whenever that is.

        Everything else goes on meanwhile, so a digest counts only for a file that is still what the scan
        saw, and only when nobody has recorded that file since.
        """
        for sha in parked:
            self._finish_parked(sha)
        done, saved_at = 0, time.monotonic()
        for path, size, mtime in rest:
            try:
                sha = sha256_file(path)
                with self.lock:
                    st = os.stat(path)
                    known = self.index.get(_key(path))
                    if (st.st_size, st.st_mtime_ns) != (size, mtime) or (known and known[1:3] == [size, mtime]):
                        continue
                    # A file we cannot place, because the index is gone or someone put it here or
                    # edited it, counts as local, so prune leaves it alone. Keeping a file too long
                    # costs disk; deleting one of the user's costs the file.
                    origin = known[3] if known and known[0] == sha else 'local'
                    self.index[_key(path)] = [sha, size, mtime, origin]
                    self.by_sha.setdefault(sha, (path, size, mtime))
                    done += 1
                if time.monotonic() - saved_at > _SAVE_EVERY_S:
                    self._save_index()
                    saved_at = time.monotonic()
            except OSError:
                pass                            # gone in the meantime, or not ours to read
        if done:
            self._save_index()
            log.info('file cache: digested %d file(s) in %s', done, self.folder)

    def _finish_parked(self, sha: str):
        """Check a transfer whose every chunk is here, which a run that ended before it could has left. It
        is taken out of `parked` first, as for a fetch, so that one starting now does not find it."""
        with self.lock:
            part = self.parked.get(sha)
            if part is None:
                return
            try:
                pt = Partial.load(part)
            except (OSError, ValueError, KeyError, TypeError):
                return                          # open_partial or prune deals with it
            if not pt.complete():
                return
            del self.parked[sha]
        try:
            path = pt.finalize()
        except (OSError, ValueError) as e:
            log.info('cannot finish %s: %s', pt.name, e)
            self.park(pt)
            return
        self.put(sha, path, origin='remote', name=pt.name)
        log.info('saved %s', path)

    def _inside(self, path: str) -> bool:
        """Is this file in files_dir? Its folder is resolved as files_dir was, because a file copied in
        Explorer carries whatever spelling of the folder the user went there by."""
        folder = os.path.dirname(path)
        if os.path.normcase(os.path.realpath(folder)) == os.path.normcase(self.folder):
            return True
        try:
            # A share of this PC leads to the same folder under a path that resolves to itself.
            return os.path.samefile(folder, self.folder)
        except OSError:
            return False

    def put(self, sha: str, path: str, origin: str = 'local', stamp: tuple = None, name: str = None):
        """Record content we hold. `origin` says whether we received it, which is what prune asks, and `name`
        is the one it arrived with. `stamp` is the (size, mtime_ns) the file had before it was digested: a
        file that was written to meanwhile is not recorded, or the digest of its old content would pass for
        that of the new.

        A received file that is copied here again stays a received one while its content is the same. Copying
        it is a use like any other, from which its time in the folder is counted anew, and no reason to keep
        it for good."""
        try:
            st = os.stat(path)
        except OSError:
            return
        if stamp is not None and stamp != (st.st_size, st.st_mtime_ns):
            log.info('%s changed while it was being read, not kept', path)
            return
        inside = self._inside(path)
        with self.lock:
            self.by_sha[sha] = (path, st.st_size, st.st_mtime_ns)
            known = self.index.get(_key(path)) if inside else None
            again = origin == 'local' and known is not None and known[0] == sha and known[3] == 'remote'
            if inside and not again:
                # The digest is known already, so the next start does not recompute it.
                self.index[_key(path)] = [sha, st.st_size, st.st_mtime_ns, origin]
                if name and name != os.path.basename(path):
                    self.names[sha] = name
                else:
                    self.names.pop(sha, None)
                self._save_soon_locked()
        if again:
            self.touch(sha)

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

    def digest_of(self, path: str, stamp: tuple):
        """The digest of the file that has this (size, mtime_ns), if it is known, else None. Copying a large
        file again is how a user resends it, and that should not read it all again."""
        name = os.path.normcase(path)
        with self.lock:
            for sha, (held, size, mtime) in self.by_sha.items():
                if (size, mtime) == stamp and os.path.normcase(held) == name:
                    return sha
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
            known = self.index.get(_key(path))
            if known:
                known[1:3] = [st.st_size, st.st_mtime_ns]
                self._save_soon_locked()

    def open_partial(self, offer: Offer) -> Partial:
        """What an interrupted transfer left of this file, or an empty one. The caller holds the only
        Partial of it until it hands it back with `park`. Raises OSError when it cannot be made."""
        with self.lock:
            part = self.parked.pop(offer.sha, None)
        if part is not None:
            try:
                return Partial.load(part)
            except (OSError, ValueError, KeyError, TypeError) as e:
                log.info('cannot resume %s, starting over: %s', offer.name, e)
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
        up the same disk. Only files marked "remote" in the index that are still what arrived, and
        partial files, are candidates for deletion. A received file the user has edited is theirs, and
        so is another one that has taken its name. files_dir is also where this service writes a
        screenshot it is about to offer, and deleting those after keep_hours would answer a phone asking
        for one with "not available any more" for a picture the user could still see on the clipboard.

        The consequence is that keep_max_mb can be unreachable: a folder full of the user's own
        files stays full. That is the right way round to fail.
        """
        cfg = self.cfg
        if not (cfg.keep_hours or cfg.keep_max_bytes):
            return                                          # nothing to look for
        # By name, because resolving a folder can mean asking a network drive, and only a path of the same
        # name can be the same file.
        kept = {}
        for p in keep:
            kept.setdefault(_key(p), []).append(p)
        try:
            # scandir, not listdir + stat: the directory entry already carries size and mtime on
            # Windows, so this is one syscall for the whole folder instead of one per file.
            entries = []
            counted = 0
            for e in os.scandir(self.folder):
                n, p = e.name, e.path
                if n.endswith(_MAP_SUFFIX) or n.endswith(_MAP_SUFFIX + '.tmp'):
                    continue                                # handled with their partial file
                if not e.is_file():
                    continue
                st = e.stat()
                counted += st.st_size                       # the budget sees the whole folder
                known = self.index.get(_key(n))
                removable = n.endswith(PART_SUFFIX) or (
                    known is not None and known[1:] == [st.st_size, st.st_mtime_ns, 'remote'])
                if removable and not any(self._inside(k) for k in kept.get(_key(n), ())):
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
                    if p.endswith(PART_SUFFIX):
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
                        self.index.pop(_key(p), None)
                        for k, v in list(self.by_sha.items()):
                            if v[0] == p:
                                del self.by_sha[k]
                except OSError as e:
                    log.info('prune: cannot remove %s: %s', p, e)
            if removed:
                with self.lock:
                    self._save_soon_locked()
                log.info('prune: removed %d old file(s) from %s', removed, self.folder)
        except Exception as e:
            log.info('prune failed: %s', e)
