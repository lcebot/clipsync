"""
ClipSync - advertising this PC on the LAN, which is how a device finds it with nothing configured.
"""
import logging
import threading

from clipsync.config.settings import Cfg
from clipsync.network.addresses import ADDRESS_SCAN, local_addresses, open_zeroconf
from clipsync.network.channel import PROTOCOL_VERSION
from clipsync.security.identity import node_name

log = logging.getLogger('clipsync')


_MDNS_TYPE = '_clipsync._tcp.local.'


def mdns_thread(cfg: Cfg, leaving: threading.Event):
    """
    Advertise _clipsync._tcp on every network this PC is attached to, until `leaving` is set. The
    advertisement is then taken back, so that no device goes on dialling a PC that has left.

    One cadence, on one thread: "what are my addresses?" is local and instant, so it is asked every
    ADDRESS_SCAN seconds and is the only thing that drives the advertisement. There is no hub to
    arbitrate against and nothing here waits on a resolver.
    """
    try:
        from zeroconf import ServiceInfo
    except ImportError:
        log.warning('mDNS disabled: \'zeroconf\' not installed (pip install zeroconf)')
        return
    host = node_name()
    # The device name, and nothing added to it. Android advertises Build.MODEL, the same string it
    # puts in HELLO's `name`, so one LAN shows one naming convention and the browse results look
    # like they come from one product.
    #
    # Unadorned is also the right convention to share. The service type already says what the
    # service is, so a prefix such as "ClipSync on" would repeat it in the one field that exists to
    # say *which* device; and the instance name is what the peer sheet shows and what the dialler
    # keys a target by, so it wants to read like a device, not like a sentence.
    name = host
    # `v` is published and, on THIS service type, read by nobody, so it is stated plainly rather than
    # left as a field that looks like a negotiation.  This end never browses _clipsync._tcp at all
    # (there is no ServiceBrowser for it anywhere in this package); Android browses it, and its dialler
    # keys targets by instance name without consulting the TXT record.  A version disagreement is
    # therefore found at HELLO, one connection later, which is cheap: nobody is standing there
    # waiting on it.
    #
    # Kept rather than deleted, and the reason is not inertia.  A TXT key is free to send and cannot
    # be added retroactively to builds already installed, so removing it would mean any future filter
    # could only be applied to peers running a build that came after the decision, which is exactly
    # backwards, since the peers worth filtering are the old ones.  The same key on
    # _clipsync-pair._tcp already earns its keep (clipsync.network.pairing.TXT_VERSION), where the
    # cost of finding out at HELLO instead is a person who has typed a nine-digit code for nothing.
    props = {'v': str(PROTOCOL_VERSION)}

    zc = None
    info = None
    published = None            # the address set currently being advertised

    def stop(why=None):
        nonlocal zc, info, published
        if zc is None:
            return
        try:
            if info is not None:
                zc.unregister_service(info)
            zc.close()
        except Exception as e:
            log.warning('mDNS teardown: %s', e)
        if why:                 # a republish passes no reason: it is not an outage
            log.info('mDNS advertising stopped (%s)', why)
        zc, info, published = None, None, None

    def publish(addrs):
        """(Re)announce on `addrs`, from a Zeroconf bound to the interfaces that exist right now."""
        nonlocal zc, info, published
        again = published is not None       # read it before stop() clears it
        # A Zeroconf instance binds its sockets when it is created, so an adapter that comes up
        # later is invisible to it, so re-registering on the old instance would keep announcing on
        # the old sockets only. Recreating it is what makes a new network actually see us.
        stop()
        zc = open_zeroconf()
        info = ServiceInfo(_MDNS_TYPE, f'{name}.{_MDNS_TYPE}', addresses=addrs, port=cfg.port,
                           properties=props, server=f'{host}.local.')
        zc.register_service(info, allow_name_change=True)
        published = addrs
        # Two wordings, because the two events mean different things to someone reading the log:
        # the first is "the LAN path is up", a later one is "the network moved and we followed it".
        if again:
            log.info('mDNS re-advertising %s after a network change (%d addresses)', name, len(addrs))
        else:
            log.info('mDNS advertising %s on port %d (%d addresses)', name, cfg.port, len(addrs))

    seen = None
    lost = False                # whether a scan found no network since the last announcement
    while True:
        try:
            addrs = local_addresses()
            # Announce only once two consecutive scans agree. The scheduled task fires at logon,
            # when adapters are still coming up and the first enumeration is usually short a few
            # addresses; announcing that set would advertise a PC that is not reachable at some of
            # them, and would miss the network that appears a second later. Waiting for the list to
            # settle costs one scan when the network is already up, and exactly as long as it takes
            # when it is not.
            settled = addrs == seen
            seen = addrs

            # A network that comes back is announced on again even with the same addresses, because the
            # sockets of the announcement went with it. One scan without any is enough to tell.
            lost = lost or not addrs
            if addrs and settled and (addrs != published or lost):
                publish(addrs)
                lost = False
            elif published and settled and not addrs:
                stop('no network')
        except Exception as e:
            log.warning('mDNS error: %s', e)
        if leaving.wait(ADDRESS_SCAN):
            stop('leaving')
            return
