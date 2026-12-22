"""
ClipSync - the files this PC has, by digest.
"""
import hashlib
import json
import logging
import os
import pathlib
import tempfile
import threading
import time

from clipsync.config.settings import Cfg
from clipsync.files.offer import Offer, sha256_file
from clipsync.files.partial import Partial

log = logging.getLogger('clipsync')


def _key(path: str) -> str:
    """A file's name as the index knows it: in one case, since a program may hand over another."""
    return os.path.normcase(os.path.basename(path))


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
        os.makedirs(cfg.files_dir, exist_ok=True)
        # The real path of files_dir, and the one spelling of every path built here. The setting may
        # name the folder in another case, or by way of a junction or a subst drive.
        self.folder = os.path.realpath(cfg.files_dir)
        # maps a sha to the .part file of an interrupted transfer that nothing is feeding. Only the
        # path, so that the one Partial of a file is the one its Fetch holds.
        self.parked = {}
        # The name each received file arrived with. The copy on disk may carry the " (1)" that kept it
        # apart from an older file, and a relay offers it on under the original.
        self.names = {}
        self.index_path = self._index_path()
        # maps a name, as _key spells it, to [sha, size, mtime_ns, origin]. `origin` is "remote" for a file this service
        # received and "local" for anything else, such as a screenshot we wrote or a file the user
        # dropped in the folder. Only prune reads it, and only to decide what it may delete.
        self.index = self._load_index()
        self._scan()

    def _index_path(self) -> pathlib.Path:
        # one index per files_dir: the same %TMP% may serve several folders over time, and an
        # index describing a different folder is worse than none
        key = hashlib.sha256(self.folder.lower().encode('utf-8')).hexdigest()[:16]
        return pathlib.Path(tempfile.gettempdir()) / f'clipsync-index-{key}.json'

    def _load_index(self) -> dict:
        try:
            doc = json.loads(self.index_path.read_text(encoding='utf-8'))
            if doc.get('v') == self.INDEX_VERSION and doc.get('dir') == self.folder:
                return {os.path.normcase(k): list(v) for k, v in doc.get('files', {}).items()}
        except (OSError, ValueError, TypeError):
            pass
        return {}

    def _save_index(self):
        try:
            tmp = self.index_path.with_suffix('.tmp')
            tmp.write_text(json.dumps({'v': self.INDEX_VERSION, 'dir': self.folder, 'files': self.index}),
                           encoding='utf-8')
            os.replace(tmp, self.index_path)
        except OSError as e:
            log.info('cannot write the digest index (%s); it will be rebuilt next time', e)

    def _scan(self):
        """One pass over files_dir: note partials to resume, drop orphans, digest what is new or
        changed."""
        fresh, hashed = {}, 0
        try:
            entries = list(os.scandir(self.folder))
        except OSError as e:
            log.warning('cannot read %s: %s', self.folder, e)
            return
        for e in entries:
            try:
                n, p = e.name, e.path
                if n.endswith('.part'):
                    try:
                        pt = Partial.load(p)
                        if pt.sha in self.parked:
                            raise ValueError('there is another one for this file')
                        if pt.complete():
                            # The last run ended between the last chunk and the check.
                            p = pt.finalize()
                            st = os.stat(p)
                            fresh[_key(p)] = [pt.sha, st.st_size, st.st_mtime_ns, 'remote']
                            self.by_sha[pt.sha] = (p, st.st_size, st.st_mtime_ns)
                        else:
                            self.parked[pt.sha] = p
                            log.info('resumable transfer found: %s', pt)
                    except Exception:
                        Partial.remove(p)
                elif n.endswith('.part.json') or n.endswith('.part.json.tmp'):
                    if not os.path.exists(p[:-5] if n.endswith('.json') else p[:-9]):
                        os.remove(p)
                elif e.is_file():
                    st = e.stat()
                    if st.st_size > self.cfg.max_file_any:
                        continue
                    known = self.index.get(_key(n))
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
                    fresh[_key(n)] = [sha, st.st_size, st.st_mtime_ns, known[3] if known else 'local']
                    self.by_sha[sha] = (p, st.st_size, st.st_mtime_ns)
            except OSError:
                pass
        self.index = fresh                      # entries whose file is gone die here
        self._save_index()
        if self.by_sha:
            log.info('file cache: %d file(s) in %s (%d digested, %d from the index)',
                     len(self.by_sha), self.folder, hashed, len(self.by_sha) - hashed)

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

    def _among(self, name: str, paths) -> bool:
        """Is the file `name` of files_dir one of `paths`? The names are compared first, because
        resolving a folder can mean asking a network drive."""
        name = os.path.normcase(name)
        return any(os.path.normcase(os.path.basename(p)) == name and self._inside(p) for p in paths)

    def put(self, sha: str, path: str, origin: str = 'local'):
        """Record content we hold. `origin` says whether we received it, which is what prune asks."""
        try:
            st = os.stat(path)
        except OSError:
            return
        inside = self._inside(path)
        with self.lock:
            self.by_sha[sha] = (path, st.st_size, st.st_mtime_ns)
            if inside:
                # The digest is known already, so the next start does not recompute it.
                self.index[_key(path)] = [sha, st.st_size, st.st_mtime_ns, origin]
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
            known = self.index.get(_key(path))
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
            for e in os.scandir(self.folder):
                n, p = e.name, e.path
                if n.endswith('.part.json') or n.endswith('.json.tmp'):
                    continue                                # handled with their .part
                if not e.is_file():
                    continue
                st = e.stat()
                counted += st.st_size                       # the budget sees the whole folder
                known = self.index.get(_key(n))
                removable = n.endswith('.part') or (known is not None and known[3] == 'remote')
                if removable and not self._among(n, keep):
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
                    if p.endswith('.part'):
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
                    self._save_index()
                log.info('prune: removed %d old file(s) from %s', removed, self.folder)
        except Exception as e:
            log.info('prune failed: %s', e)
