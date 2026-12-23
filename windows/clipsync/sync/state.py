"""
ClipSync - the parts of a running node, put together.
"""
import logging
import time

from clipsync.clipboard.clip import Clip, Item
from clipsync.clipboard.local import LocalClipboard
from clipsync.config.schedule import now_ms
from clipsync.config.settings import Cfg
from clipsync.files.cache import FileCache
from clipsync.network.channel import PROTOCOL_VERSION
from clipsync.network.link import LinkConnection
from clipsync.network.key_rotation import KeyRotation
from clipsync.network.links import Links
from clipsync.security.identity import declaration, device
from clipsync.sync.current_clip import CurrentClip
from clipsync.sync.exchange import FileExchange

log = logging.getLogger('clipsync')

# Workaround for the Windows screenshot tool (Snipping Tool, Win+Shift+S), which writes each capture
# to the clipboard in two separate sessions about a tenth of a second apart. Identical copies closer
# together than this count as one, so a capture goes out once; a person copying something again
# because a peer missed it does so seconds later and is unaffected.
REPEAT_COPY_WINDOW_S = 1.0


class SyncState:
    """
    What this device holds and whom it is linked to. Each part has a class of its own; here is what
    concerns several of them at once.
    """

    def __init__(self, cfg: Cfg, cache: FileCache):
        self.cfg, self.cache = cfg, cache
        self.links = Links()
        self.keys = KeyRotation(cfg, self.links)
        self.clipboard = LocalClipboard(cfg, cache, self)
        self.current = CurrentClip(self.links, self.clipboard)
        self.files = FileExchange(cfg, cache, self.links, self.keys, self.current)
        self.last_copy_at = 0.0      # monotonic time of the last local copy that went out

    def hello(self, **more) -> dict:
        """The HELLO of a control link: this node's declaration and the version of the clip it holds,
        so that the peer can decide whether to catch us up."""
        clip = self.current.clip
        return {'v': PROTOCOL_VERSION, 'clip_ts': clip.ts if clip else 0, 'clip_sha': clip.sha if clip else '',
                **declaration(self.cfg), **more}

    def link_gone(self, ch: LinkConnection):
        """The thread of a link has ended, whether or not it still was the link of its peer."""
        held = self.links.unregister(ch)
        if held:
            # The remaining peers need to know this one is gone, or they go on showing it as reached
            # through us, and electing us as the relay for its files.
            self.links.broadcast_rosters()
        self.files.link_gone(ch, held)

    def on_remote_text(self, item: Item, origin: LinkConnection, msg: dict):
        """A peer sent a text. Once it is the current clip, the files of an older one are fetched no further."""
        clip = self.current.on_remote_text(item, origin, msg)
        if clip is not None:
            self.files.stop_older(clip.version, f'{origin.name} sent something newer')

    def is_current(self, item: Item) -> bool:
        return self.current.is_current(item)

    def on_local_change(self, item: Item):
        """The user copied something: it becomes the newest clip and goes to every peer.

        Even when it is content we sent or received before. Only a copy reaches here (our own
        writes are filtered by sequence number in LocalClipboard), so a repeat is the user asking
        for it again, typically because a peer that was asleep never got it. The one exception is
        the Windows screenshot tool's double write, see REPEAT_COPY_WINDOW_S.
        """
        if item.kind == 'text':
            size = len(item.text.encode('utf-8'))
            if size > self.cfg.max_bytes:
                log.info('the copied text is %d bytes > %d, the limit here, not sent', size, self.cfg.max_bytes)
            if not 0 < size <= self.cfg.max_bytes:
                return
        sha = item.sha256                    # before the lock, because a large file takes its time
        now = time.monotonic()
        clip = Clip(item, now_ms(), device())
        with self.links.lock:
            previous = self.current.clip
            if previous is not None and sha == previous.sha and now - self.last_copy_at < REPEAT_COPY_WINDOW_S:
                return                               # the screenshot tool's second write
            self.last_copy_at = now
            self.current.clip = clip
            targets = list(self.links.clients)
            # A copy here outranks any group still arriving, so there is no use in fetching the rest.
            dropped = self.files.groups.clear_locked()
        self.clipboard.copy_taken()
        self.files.supersede(previous, item, targets, dropped)
        for m in item.files():
            # "local": this is a file the user copied here, or a screenshot we just wrote, and prune leaves
            # both alone. One that was received stays that, see FileCache.put.
            self.cache.put(m.sha256, m.path, origin='local', stamp=m.stamp)
        log.info('sent local clip to remote (%s)', item)
        self.current.announce(clip, targets)
