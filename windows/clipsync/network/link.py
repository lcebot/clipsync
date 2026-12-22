"""
ClipSync - the connection of a link: a channel to a peer that has introduced itself, and the frames that
wait to go out on it.
"""
import collections
import json
import logging
import socket
import threading
import time

from clipsync.config.checks import Amount
from clipsync.config.schedule import now_ms
from clipsync.config.settings import Cfg
from clipsync.network.channel import (HANDSHAKE_READ_TIMEOUT, PROTOCOL_VERSION, READ_TIMEOUT, T_BYE, T_HELLO, T_PING,
                                      SecureChannel, close_quietly)
from clipsync.security.identity import device, identity, node_name

log = logging.getLogger('clipsync')


# How long a goodbye may take, with everything queued before it, until the socket is closed regardless.
# Matches Android's LinkConnection.
_LEAVE_TIMEOUT_S = 2.0


def _link_limit(cfg: Cfg, hello: dict, lan: bool) -> Amount:
    """The limit of a clip of files on one link: the smaller of what this node and the peer each keep for
    that kind of link. Both ends compute the same, so a sender only offers what the receiver will take."""
    size = hello.get('max_file_local' if lan else 'max_file', 0)
    theirs = Amount(int(size or 0), int(hello.get('max_files', 0) or 0))
    return cfg.file_limit(lan).both(theirs)


class _Outbox:
    """
    What a link has yet to send: its frames in the order they were given, written by one thread, which
    lives for as long as there is something to write.

    A peer that has gone without closing blocks a write as soon as the link's buffer is full, for as
    long as READ_TIMEOUT. That must hold up neither the other peers nor the thread that reads the
    clipboard, nor the one that reads this link, so nothing but this thread ever waits for a peer.

    A frame that cannot be written ends the link, and so does the heartbeat when `stuck` says so: the
    socket is closed, which is what makes the link's own thread, blocked in recv(), let go of it. Every
    frame that was still to go, or is given later, then has its `failed` called, on this thread, for a
    caller whose next step would otherwise wait for an answer that cannot come.
    """

    def __init__(self, ch: SecureChannel):
        self._ch = ch
        self._lock = threading.Lock()
        self._queue = collections.deque()      # (type, function that builds the payload, failed)
        self._running = False                  # whether the thread lives, which is while _queue is not empty
        self._moved_at = None                  # monotonic time the frame being written last made progress
        self._closer: threading.Timer | None = None    # closes the socket if the goodbye takes too long
        self.over = threading.Event()          # the socket is closed, and nothing more goes out

    @property
    def leaving(self) -> bool:
        return self._closer is not None

    def put(self, typ: int, build, failed=None):
        with self._lock:
            self._queue.append((typ, build, failed))
            if self._running:
                return
            self._running = True
        threading.Thread(target=self._run, daemon=True, name='clipsync-send').start()

    def _run(self):
        while True:
            with self._lock:
                if not self._queue:
                    self._running = False
                    return
                typ, build, failed = self._queue.popleft()
            try:
                if not self.over.is_set():
                    self._moved()
                    self._ch.send(typ, build(), self._moved)
                    if typ == T_BYE:
                        self.end()
                    continue
            except Exception as e:
                if not self.over.is_set():
                    log.info('send to %s failed: %s', self._ch.name, e)
                    self.end()
            finally:
                self._moved_at = None
            if failed is not None:
                try:
                    failed()
                except Exception:
                    log.exception('after a failed send to %s', self._ch.name)

    def _moved(self):
        self._moved_at = time.monotonic()

    def stuck(self, seconds: float) -> bool:
        moved = self._moved_at
        return moved is not None and time.monotonic() - moved > seconds

    def leave(self, reason: str):
        """Send a goodbye after everything queued, then close, both within _LEAVE_TIMEOUT_S. What is
        given to the _Outbox after this never goes out."""
        with self._lock:
            if self._closer is not None or self.over.is_set():
                return
            self._closer = threading.Timer(_LEAVE_TIMEOUT_S, self.end)
            self._closer.daemon = True
            self._closer.start()
        self.put(T_BYE, lambda: json.dumps({'reason': reason}).encode('utf-8'))

    def end(self):
        """Close the socket now."""
        with self._lock:
            if self.over.is_set():
                return
            self.over.set()
            if self._closer is not None:
                self._closer.cancel()
        self._ch.close()


class LinkConnection:
    """
    A SecureChannel on which both HELLOs have been exchanged, so that it is known who the peer is, and on
    which every frame goes out through an _Outbox, so that no caller waits for the peer.

    What only a link has is here and not on the channel, so that a data or a pairing connection cannot be
    asked for it. Nothing else sends on `channel` from here on. `hello` is the peer's, and `lan` whether the
    two are on one LAN, which is the dialler's word on both ends.
    """

    def __init__(self, channel: SecureChannel, hello: dict, lan: bool, cfg: Cfg):
        self._channel = channel
        self.sock, self.initiator = channel.sock, channel.initiator
        self.name, self.node_type = channel.name, channel.node_type
        self.device = channel.device
        self.matched_secret = channel.matched_secret
        self.persistent = bool(hello.get('persistent', False))
        self.battery = str(hello.get('battery', 'medium'))
        self.lan = lan
        # The peer's *listening* port and whether it can open data connections of its own. Both come
        # from HELLO because neither is observable: an accepted socket's remote port is the peer's
        # ephemeral source port and reaches nothing, and "can you dial out?" is a capability, not a
        # property of the socket. Together they decide which end opens data connections; see
        # drives_transfer().
        self.peer_port = int(hello.get('port', 0) or 0)
        self.peer_data_out = bool(hello.get('data_out', False))
        self.peer_max_text = int(hello.get('max_text', 0) or 0)     # the largest text the peer takes, in bytes
        self.limit = _link_limit(cfg, hello, lan)
        # Set when this link lost a duplicate tiebreak and was closed from another thread. The owning
        # thread sees only a closed socket, which is indistinguishable from the peer going away,
        # and a dialler that cannot tell those apart redials into the link it just lost.
        self.superseded = False
        # Offset to the peer's clock in ms: peer_clock = my_clock + offset, used to normalise an
        # incoming clip's version into this node's own clock domain before comparing it.
        #
        # Measured with a round trip and not a single reading: `peer clock − my clock` taken on
        # arrival is wrong by about half the round-trip time, while the NTP form
        # `((t2 − t1) + (t3 − t4)) / 2` costs the same two messages. Re-measured continuously,
        # because phones jump when NTP corrects them; PING/PONG is already a round trip on a timer,
        # so carrying the four timestamps on it makes this nearly free.
        #
        # The peer's HELLO gives the first value, low by the time that frame was under way, because
        # versions are compared as soon as the handshake is done, before any PING has been answered.
        self.clock_offset = int(hello['clock']) - now_ms() if hello.get('clock') else 0
        # The digests of the files offered over this link that the peer has neither taken in full nor
        # refused, which are the ones worth calling off once a newer clip is here.
        self.unanswered = set()
        # PONGs received, which is how Links._answers sees the peer reply to its PING.
        self.pongs = 0
        self._ping_waits = False       # a PING is queued and its turn has not come, see ping()
        self._outbox = _Outbox(channel)

    def drives_transfer(self) -> bool:
        """Does this end open the data connections for files on this link?

        Exactly one of the two must: both opening moves every file twice, neither opening leaves a
        WANT unanswered forever. If the peer cannot open them we do, whoever dialled; otherwise the
        node that dialled does, because it has already proved it can reach the other's listening
        port, which is precisely what a data connection needs. Both ends decide from the same two
        facts and therefore agree.

        Mirrors LinkConnection.drivesTransfer(), whose `!inbound` is this end's `initiator`.
        """
        return (not self.peer_data_out) or self.initiator

    def recv(self):
        """SecureChannel.recv, on the thread that reads this link."""
        return self._channel.recv()

    def send(self, typ: int, payload: bytes = b'', failed=None):
        """Queue one frame. This neither blocks nor raises, and `failed`, if given, is called when the frame
        turns out not to go out (see _Outbox)."""
        self._outbox.put(typ, lambda: payload, failed)

    def send_json(self, typ: int, obj, failed=None):
        """`send` with a JSON payload. `obj` may be a function that returns it, called when the frame's
        turn has come, for what has to be as true as possible when it leaves."""
        self._outbox.put(typ, lambda: json.dumps(obj() if callable(obj) else obj, ensure_ascii=False).encode('utf-8'),
                         failed)

    def stuck(self, seconds: float) -> bool:
        """Has the frame on its way out made no progress for this long?"""
        return self._outbox.stuck(seconds)

    def ping(self):
        """Send a PING, unless one is still waiting for its turn."""
        if self._ping_waits:
            return
        self._ping_waits = True

        def now():
            self._ping_waits = False
            return {'t1': now_ms()}

        self.send_json(T_PING, now)

    def bye(self, reason: str):
        """
        Close deliberately, telling the peer why first. Returns at once: the goodbye is the last frame
        of the _Outbox, which closes the socket after it.

        The BYE is the whole point: a close without one becomes a loop. The far side would see only
        a disconnect, reconnect, and rebuild exactly the link that was discarded.

        Closing the socket is what ends the link; the owning thread is blocked in `recv()` and
        unwinds through its own `finally`, so this is safe to call from another thread and needs no
        co-operation from the one that owns the channel.
        """
        self._outbox.leave(reason)

    @property
    def leaving(self) -> bool:
        """Has this end said goodbye? What the peer still sends is then of no use."""
        return self._outbox.leaving

    def close(self):
        """Close at once, unless a goodbye is on its way out, which closes the socket by itself."""
        if not self._outbox.leaving:
            self._outbox.end()

    def wait_closed(self, timeout: float):
        """Wait for a goodbye to be out, or given up."""
        self._outbox.over.wait(timeout)


def same_peer(a, b) -> bool:
    """Whether two links reach one device. By `device` as well as by object, because a link
    displaced by a newer one to the same peer still names the transfers it started."""
    return a is b or (a is not None and b is not None and a.device == b.device)


def data_connection(control: LinkConnection, sha: str, cfg: Cfg, psk: bytes) -> SecureChannel:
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
        ch = SecureChannel(sock, identity(), cfg.max_frame, initiator=True, psk=psk)
        # The handshake is through. The first frame on a data connection waits for the peer to
        # read the file, so the short handshake leash ends here.
        sock.settimeout(READ_TIMEOUT)
        # A data connection's HELLO is deliberately short: it enrols nothing, so it carries only
        # what the accepter needs to route it: who we are, which is also whose link it belongs to,
        # and which file this stream is for.
        ch.send_json(T_HELLO, {'v': PROTOCOL_VERSION, 'device': device(), 'name': node_name(),
                               'role': 'data', 'sha256': sha})
    except Exception:
        close_quietly(sock)
        raise
    return ch
