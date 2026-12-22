"""
ClipSync - the dialling half: one outbound connection to each peer in the settings.
"""
import ipaddress
import logging
import socket
import threading
import time

from clipsync.config.settings import Cfg
from clipsync.network.addresses import ADDRESS_SCAN, local_addresses
from clipsync.network.channel import (BYE_IDLE, HANDSHAKE_READ_TIMEOUT, READ_TIMEOUT, T_HELLO, SecureChannel,
                                      close_quietly)
from clipsync.network.link import LinkConnection
from clipsync.security.identity import device, identity, short_id
from clipsync.service.link_loop import run_link
from clipsync.sync.state import SyncState

log = logging.getLogger('clipsync')


_DIAL_RETRY_MIN = 5         # seconds before re-dialling a peer that would not answer
_DIAL_RETRY_MAX = 300       # ... doubling to here, per peer, so one dead name does not slow the rest
_DIAL_DEFER_POLL = 5        # how often a deferred target checks whether the route that beat it is up


class _Itself(Exception):
    """The far end of a connection is this process."""


def _on_lan(sock: socket.socket) -> bool:
    """
    Is the far end of this socket on a local network?

    Decides which of the two file-size limits applies, so it has to be decided by the dialler; an
    inbound client tells us, but there is nobody to ask on the way out.

    What Python calls private, which is every range set aside for special use, and link-local
    addresses are LAN; everything else is treated as the internet. This is deliberately the
    conservative direction: a peer on the same LAN reached at a *global* IPv6 address is called
    "internet" and gets the smaller limit, which costs a large transfer that would have been allowed.
    The opposite error would push a 100 MB file over a metered link. The Android side counts fewer
    special ranges, and also an address on one of its own interface prefixes, which catches a global
    IPv6 address on the same LAN; doing that here needs per-interface prefixes that local_addresses()
    does not collect.

    The wider ranges take in 198.18.0.0/15, which some proxies give every name they resolve, so a peer
    reached through one counts as on the LAN. That stays so on purpose: what a proxy does is its user's
    choice, and is not guessed at here.
    """
    try:
        ip = ipaddress.ip_address(sock.getpeername()[0].split('%')[0])
    except (OSError, ValueError, IndexError):
        return False
    return ip.is_private or ip.is_link_local or ip.is_loopback


def _network_changes(last: list, within: float) -> bool:
    """
    Wait `within` seconds, or until this PC is on a network it was not on before: True then, because what
    could not be reached until now has a real new chance. `last` is the addresses from before the attempt
    that failed, so a network that came while it ran out its timeout on the old one counts too.

    Every dialler that waits looks for itself. The look is local and cheap, there are only as many as
    listed peers, and one that is connected has no need to know. A network that goes counts as a change
    only once another is there, or the same one again.
    """
    until = time.monotonic() + within
    while True:
        now = local_addresses()
        if now and now != last:
            return True
        last = now
        left = until - time.monotonic()
        if left <= 0:
            return False
        time.sleep(min(ADDRESS_SCAN, left))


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
    backoff = _DIAL_RETRY_MIN
    # The node the last handshake on this target reached. The link is gone by the time this loop
    # asks what its silence means, so its `device` has to outlive it, being the only handle on
    # Links.idle_peers, which is keyed by peer and not by target precisely because a target is not
    # who you reach.
    last_peer = None
    itself = False              # whether the last connection led back here
    while True:
        sock = channel = ch = None
        defer = None
        asleep = False
        here = local_addresses()
        try:
            sock = socket.create_connection((peer, cfg.port), timeout=10)
            sock.settimeout(HANDSHAKE_READ_TIMEOUT)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            lan = _on_lan(sock)
            channel = SecureChannel(sock, identity(), cfg.max_frame, initiator=True, psk=state.keys.current())
            if channel.device == device():
                raise _Itself
            # The dialler declares first and the accepter answers.
            channel.send_json(T_HELLO, state.hello(lan=lan))
            reply = channel.read_hello()
            sock.settimeout(READ_TIMEOUT)      # it has spoken; the short leash was for silence
            itself = False
            ch = LinkConnection(channel, reply, lan, cfg)
            last_peer = ch.device
            state.keys.note_link(ch)
            refusal = state.links.register(ch)
            if refusal is not None:
                # This name reaches a peer another route already holds. Say so and defer below,
                # rather than connecting and handshaking every back-off interval to re-learn it.
                log.info('%s is %s [%s] by another name, closing this link', peer, ch.name,
                         short_id(ch.device))
                ch.bye(refusal)
                defer = ch.device
            else:
                log.info('dialled %s (%s, device %s, %s link, limit %s), %d online', peer,
                         ch.name, short_id(ch.device),
                         'lan' if ch.lan else 'internet', ch.limit, state.links.online())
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
                    defer = ch.device
        except _Itself:
            # Only the handshake can say so, whatever the name or address looks like, so there is another one
            # at the slowest rate: a router hands addresses round, and a name can be pointed elsewhere.
            if not itself:
                log.info('%s is this PC; looking again every %d s whether it still is', peer, _DIAL_RETRY_MAX)
            itself = True
            backoff = _DIAL_RETRY_MAX
        except Exception as e:
            log.info('dial %s: %s', peer, e)
            # This is the one branch that is a *fault*: a timeout, a refusal, a name that will not
            # resolve, or a link that died without saying anything. A device that will not answer at
            # all is not merely asleep, so any idle claim against it is stale and has to go;
            # otherwise a peer that was switched off while idle would sit at the maximum back-off
            # for the life of this process, with the last thing it ever said standing in for the
            # real reason it is unreachable.
            if not (ch is not None and ch.superseded):
                state.links.not_idle(last_peer)
        finally:
            if ch is not None:
                state.link_gone(ch)
                ch.close()
            else:
                close_quietly(sock)         # there is no link when the handshake or the HELLO failed
        if ch is not None and ch.superseded:
            defer = ch.device          # closed from the accept side as the duplicate; see above
        if last_peer and state.links.is_idle(last_peer):
            # It said it was going to sleep, as asked of idle_peers and not of this link, because the
            # goodbye may have arrived on an inbound one this thread never sees. A long wait, not
            # silence: suppressing the dial outright would be cheaper still and would leave a peer
            # switched off while idle reading as idle for ever, since the only things that clear the
            # claim are a handshake and a failed dial. Redialling at the slowest rate buys a state
            # that corrects itself instead of one that needs a timeout to babysit it.
            backoff = _DIAL_RETRY_MAX
            asleep = True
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
        if asleep:
            time.sleep(backoff)            # another network of this PC's does not wake it
        elif _network_changes(here, within=backoff):
            backoff = _DIAL_RETRY_MIN
            continue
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
