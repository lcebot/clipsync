"""
ClipSync - the accepting half: the listening socket, and the links and data connections peers open.
"""
from concurrent.futures import ThreadPoolExecutor
import logging
import os
import socket
import threading
import time

from clipsync.config.settings import Cfg
from clipsync.files.transfer import close_quietly
from clipsync.network.addresses import exclusive_bind
from clipsync.network.channel import (HANDSHAKE_READ_TIMEOUT, READ_TIMEOUT, T_HELLO, SecureChannel,
                                      VersionMismatch)
from clipsync.network.link import LinkConnection
from clipsync.security.identity import identity, session_id, short_id
from clipsync.service.link_loop import run_link
from clipsync.sync.state import SyncState

log = logging.getLogger('clipsync')

# Concurrent inbound connections. Every phone fetching a file opens up to 16 data connections beside
# its control link, and the PC is the device several of them fetch from at once, so this sits well
# above what three phones at 16 each need. It only has to stop a flood of sockets, and a worker
# thread per connection is cheap on a PC.
_MAX_INBOUND = 64
# Connections the system holds for us while every slot above is taken: one phone's full set of
# data connections, so a transfer starting while another runs waits rather than being turned away.
_LISTEN_BACKLOG = 32


def _client_thread(sock: socket.socket, addr, cfg: Cfg, state: SyncState):
    # A short leash until the peer has said something. READ_TIMEOUT is sized for a link that is
    # simply idle, which a caller that has not yet declared itself is not; the absolute deadline
    # inside SecureChannel bounds the handshake as a whole, and this bounds each read within it.
    sock.settimeout(HANDSHAKE_READ_TIMEOUT)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    channel = ch = None
    try:
        channel = SecureChannel(sock, identity(), cfg.max_frame,
                                psks=lambda hs: state.keys.candidates(hs.remote_static))
        try:
            hello = channel.read_hello()
        except VersionMismatch:
            # Answered before the close, because a dialler that reads nothing takes this for another key,
            # while from our HELLO it learns the version and can say what is wrong.
            channel.send_json(T_HELLO, state.hello())
            raise
        sock.settimeout(READ_TIMEOUT)          # it has spoken; the short leash was for silence
        role = hello.get('role')
        if role not in (None, '', 'data'):
            # Pairing has a port of its own; on this one only a peer link or a data connection.
            raise ConnectionError('a %s connection is not served on this port' % role)
        if role == 'data':
            # A data connection belongs to a link: its session has to be one we hold, held by the
            # same device, or a device admitted on one key could open streams in another's name.
            with state.links.lock:
                link = state.links.by_peer.get(channel.session or '')
            if link is None or link.remote_static != channel.remote_static:
                raise ConnectionError('a data connection for no link of this device')
            state.files.serving.serve_data(channel, str(hello.get('sha256', '')))
            return
        # Refuse to talk to ourselves. Both ends hold the same PSK, so the handshake succeeds and the
        # node would enrol itself as a peer, broadcasting to itself and comparing versions against
        # its own clips. This is the authority for that; the declared own_addresses are only a fast
        # path that catches it before a socket is opened. Nothing else can replace this rule: a name
        # that resolves to this machine looks like any other name, and only the session exchange
        # knows for certain. It is easy to arrange by accident, such as the same config copied onto a
        # second PC, a LAN address typed on the machine that owns it, or a name that resolves home,
        # and a device browsing the LAN it advertises on finds itself every single time.
        if channel.session and channel.session == session_id():
            # Answer the handshake anyway, then close. The dialler is this same process, and the
            # only way it can discover that is to read back a session it recognises. Closing without
            # replying left it blocked in its own read until the timeout, where an EOF is
            # indistinguishable from a peer that crashed, so it redialled itself forever on the
            # back-off ladder and reported the LAN as failing.
            try:
                channel.send_json(T_HELLO, state.hello())
            except Exception:
                pass                           # it is closing regardless
            raise ConnectionError('that is this device')
        # The accepter answers with its own declaration, so both ends know who they are talking to.
        channel.send_json(T_HELLO, state.hello())
        ch = LinkConnection(channel, hello, bool(hello.get('lan', False)), cfg)
        state.keys.note_link(ch)
        refusal = state.links.register(ch)
        if refusal is not None:
            # Announced, not just dropped: the peer dialled us, and a silent close is the thing its
            # redial logic cannot tell from a network fault.
            log.info('client %s (%s) refused: %s', addr[0], ch.name, refusal)
            ch.bye(refusal)
            return
        log.info('client %s connected (%s, session %s, device %s, %s link, file limit %d MB), %d online', addr[0],
                 ch.name, short_id(ch.session), short_id(ch.device), 'lan' if ch.lan else 'internet',
                 ch.limit // (1024 * 1024), state.links.online())
        run_link(ch, hello, state)
    except Exception as e:
        log.info('client %s (%s) dropped: %s', addr[0], channel.name if channel else '?', e)
    finally:
        if ch:
            state.link_gone(ch)
            ch.close()
        else:
            close_quietly(sock)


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
            srv.bind(('::', cfg.port))
            srv.listen(_LISTEN_BACKLOG)
            break
        except OSError as e:
            srv.close()
            if time.monotonic() < deadline:
                log.info('port %d still busy (%s); retrying', cfg.port, e)
                time.sleep(0.5)
                continue
            # Logged loudly and fatal on purpose: under pythonw.exe there is no console to show a
            # silent failure, and a service that kept running with a clipboard listener and an mDNS
            # advertisement but no listening socket would look alive while being useless.
            log.error('cannot listen on [::]:%d (%s); another instance, or the port is taken. Exiting.',
                      cfg.port, e)
            os._exit(1)
    log.info('listening on [::]:%d', cfg.port)
    # Bounded, with no queue of our own. A bare thread per connection let anyone who could open
    # sockets decide how many threads this process has, and a queue in this process would let an
    # unauthenticated caller put unbounded work in front of a real peer. The executor caps how many
    # run at once and the semaphore caps how many are admitted at all, because a
    # ThreadPoolExecutor's own queue is unbounded, so the cap has to be taken before submitting.
    # A ceiling for a flood of sockets rather than for real use; see _MAX_INBOUND.
    pool = ThreadPoolExecutor(max_workers=_MAX_INBOUND, thread_name_prefix='clipsync-inbound')
    slots = threading.Semaphore(_MAX_INBOUND)

    def serve_one(s, a):
        try:
            _client_thread(s, a, cfg, state)
        finally:
            slots.release()

    while True:
        # A slot first, then the accept. With every slot taken, the next connection waits in the
        # listen backlog until a transfer ends and frees one, rather than failing and costing its
        # sender a round of retries. The wait has limits of its own: the caller gives up after its
        # handshake timeout, and with the backlog full the system turns the rest away.
        if not slots.acquire(blocking=False):
            log.info('%d inbound connections; holding new ones until one ends', _MAX_INBOUND)
            slots.acquire()
        try:
            sock, addr = srv.accept()
        except OSError as e:
            slots.release()
            # Caught rather than left to propagate: a transient accept failure, such as running out
            # of descriptors or a connection reset between the SYN and the accept, must not kill this
            # loop, or every future inbound connection dies with it while the service looks like it
            # is still running.
            log.warning('accept failed: %s', e)
            time.sleep(1)
            continue
        try:
            pool.submit(serve_one, sock, addr)
        except RuntimeError as e:
            slots.release()
            log.warning('refusing %s: %s', addr[0], e)
            close_quietly(sock)
