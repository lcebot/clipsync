"""
ClipSync - the dialling half: one outbound connection to each peer in the settings.
"""
import ipaddress
import logging
import socket
import threading
import time

from clipsync.config.checks import is_self
from clipsync.config.settings import Cfg
from clipsync.files.transfer import close_quietly
from clipsync.network.addresses import wait_while_self
from clipsync.network.channel import BYE_IDLE, HANDSHAKE_READ_TIMEOUT, READ_TIMEOUT, T_HELLO, SecureChannel
from clipsync.network.link import LinkConnection
from clipsync.security.identity import identity, session_id, short_id
from clipsync.service.link_loop import run_link
from clipsync.sync.state import SyncState

log = logging.getLogger('clipsync')


_DIAL_RETRY_MIN = 5         # seconds before re-dialling a peer that would not answer
_DIAL_RETRY_MAX = 300       # ... doubling to here, per peer, so one dead name does not slow the rest
_DIAL_DEFER_POLL = 5        # how often a deferred target checks whether the route that beat it is up


def _on_lan(sock: socket.socket) -> bool:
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
        ip = ipaddress.ip_address(sock.getpeername()[0].split('%')[0])
    except (OSError, ValueError, IndexError):
        return False
    return ip.is_private or ip.is_link_local or ip.is_loopback


def _dial_thread(peer: str, cfg: Cfg, state: SyncState):
    """
    Keep one outbound connection to one listed peer.

    This gives the PC an outbound client role symmetric to Android's: without it, only whichever side
    happens to accept can ever find the other, so a PC could not reach a phone and two PCs could not
    find each other at all. One thread per peer, with its own back-off, because a peer that is
    switched off must not slow down the redial of one that is merely rebooting: a shared back-off
    would let any single dead target hold up everything else.

    A connection that comes up is an ordinary client of `state`, indistinguishable from an inbound
    one from there on: the same LinkConnection, the same registry, the same broadcast. Only the
    handshake differs, and only in which half of it this end performs.
    """
    # Checked once, not each round: `own` is one of the fields of cfg that never changes while the
    # process runs, and Apply restarts the service anyway.
    if is_self(peer, cfg.own):
        log.info('not dialling %s: that is this PC', peer)
        return
    backoff = _DIAL_RETRY_MIN
    # The node the last handshake on this target reached. The link is gone by the time this loop
    # asks what its silence means, so the session has to outlive it, being the only handle on
    # Links.idle_peers, which is keyed by peer and not by target precisely because a target is not
    # who you reach.
    last_peer_session = None
    while True:
        sock = channel = ch = None
        defer = None
        itself = False
        try:
            sock = socket.create_connection((peer, cfg.port), timeout=10)
            sock.settimeout(HANDSHAKE_READ_TIMEOUT)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            lan = _on_lan(sock)
            channel = SecureChannel(sock, identity(), cfg.max_frame, initiator=True, psk=state.keys.current())
            # The dialler declares first and the accepter answers.
            channel.send_json(T_HELLO, state.hello(lan=lan))
            reply = channel.read_hello()
            sock.settimeout(READ_TIMEOUT)      # it has spoken; the short leash was for silence
            if channel.session and channel.session == session_id():
                itself = True
                raise ConnectionError('that is this PC')
            ch = LinkConnection(channel, reply, lan, cfg)
            last_peer_session = ch.session
            state.keys.note_link(ch)
            refusal = state.links.register(ch)
            if refusal is not None:
                # This name reaches a peer another route already holds. Say so and defer below,
                # rather than connecting and handshaking every back-off interval to re-learn it.
                log.info('%s is %s [%s] by another name, closing this link', peer, ch.name,
                         short_id(ch.session))
                ch.bye(refusal)
                defer = ch.session
            else:
                log.info('dialled %s (%s, session %s, device %s, %s link, file limit %d MB), %d online', peer,
                         ch.name, short_id(ch.session), short_id(ch.device),
                         'lan' if ch.lan else 'internet', ch.limit // (1024 * 1024), state.links.online())
                backoff = _DIAL_RETRY_MIN
                reason = run_link(ch, reply, state)
                if reason == BYE_IDLE:
                    # It has gone to sleep on purpose, and it dials out the moment its screen comes
                    # on, so this PC is always listening; waiting costs nothing and a redial costs a
                    # wake-up on a phone that has just settled.  Not the deferral path either: there
                    # is no winning link to wait on, so that loop would find nothing holding the node
                    # and dial again at its poll interval.  The back-off itself is set below, from
                    # idle_peers rather than from here, because the goodbye may just as well have
                    # arrived on an inbound link this thread knows nothing about.
                    log.info('%s is idle; leaving it alone until it comes back', peer)
                elif reason is not None:
                    # It closed us deliberately, most often a duplicate link, because it reached
                    # us by another route as well. Redialling would rebuild exactly what it just
                    # discarded.
                    defer = ch.session
        except Exception as e:
            log.info('dial %s: %s', peer, e)
            # This is the one branch that is a *fault*: a timeout, a refusal, a name that will not
            # resolve, or a link that died without saying anything. A device that will not answer at
            # all is not merely asleep, so any idle claim against it is stale and has to go;
            # otherwise a peer that was switched off while idle would sit at the maximum back-off
            # for the life of this process, with the last thing it ever said standing in for the
            # real reason it is unreachable.
            if not (ch is not None and ch.superseded):
                state.links.not_idle(last_peer_session)
        finally:
            if ch is not None:
                state.link_gone(ch)
                ch.close()
            else:
                close_quietly(sock)         # there is no link when the handshake or the HELLO failed
        if itself:
            # The address was another device's when it was listed, and it may be again: a router hands
            # addresses round, and a name can be pointed elsewhere.
            log.info('%s: not dialling it until it or this PC has another address', peer)
            wait_while_self(peer)
            backoff = _DIAL_RETRY_MIN
            continue
        if ch is not None and ch.superseded:
            defer = ch.session          # closed from the accept side as the duplicate; see above
        if last_peer_session and state.links.is_idle(last_peer_session):
            # It said it was going to sleep, as asked of idle_peers and not of this link, because the
            # goodbye may have arrived on an inbound one this thread never sees. A long wait, not
            # silence: suppressing the dial outright would be cheaper still and would leave a peer
            # switched off while idle reading as idle for ever, since the only things that clear the
            # claim are a handshake and a failed dial. Redialling at the slowest rate buys a state
            # that corrects itself instead of one that needs a timeout to babysit it.
            backoff = _DIAL_RETRY_MAX
        if defer:
            # A deferral, not a surrender. This target reaches a peer that is already connected
            # by another route, so stop dialling it, but only while that route is up. Returning
            # outright here instead would leave a name that lost the tiebreak once never dialled
            # again, and the peer unreachable the moment the winning route died.
            log.info('%s: deferring while %s is connected another way', peer, short_id(defer))
            # Sleep first, so a winner that dies in the same instant cannot turn this into a spin.
            while True:
                time.sleep(_DIAL_DEFER_POLL)
                if not state.links.holds(defer):
                    break
            log.info('%s: that route is gone, dialling again', peer)
            backoff = _DIAL_RETRY_MIN
            continue
        time.sleep(backoff)
        backoff = min(backoff * 2, _DIAL_RETRY_MAX)


def start_dialling(cfg: Cfg, state: SyncState):
    """
    One dialler per listed peer.

    Still only the *listed* ones: this PC advertises but does not browse, so it finds a phone on the
    LAN by being found rather than by looking. That is enough for the pair to connect, since only one
    of two nodes has to do the finding, and it is the remaining asymmetry between the two platforms.
    """
    for peer in cfg.peers:
        threading.Thread(target=_dial_thread, args=(peer, cfg, state), daemon=True,
                         name='clipsync-dial-%s' % peer).start()
