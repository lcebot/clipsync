"""
ClipSync - the three things the service and the pairing window both need from the network of this PC:
the addresses it can be reached at, mDNS on it, and sole ownership of a listening port.

Free of side effects, because the settings window imports clipsync.network.pairing.
"""
import ipaddress
import logging
import os
import socket
import time

log = logging.getLogger('clipsync')

ADDRESS_SCAN = 5            # seconds between looks at the addresses of this PC (local only, cheap)


def local_addresses() -> list:
    """The addresses of this PC worth advertising, packed, the one most likely to work first."""
    out = []
    try:
        infos = socket.getaddrinfo(socket.gethostname(), None)
    except socket.gaierror:
        return out
    for _, _, _, _, sockaddr in infos:
        try:
            ip = ipaddress.ip_address(sockaddr[0].split('%')[0])
        except ValueError:
            continue
        if ip.is_loopback or ip.is_multicast or ip.is_unspecified:
            continue
        # 169.254/16 means the adapter never got a lease. Nothing can reach us there, and it would
        # otherwise be advertised *first*: the ranking below only demotes link-local for IPv6, so
        # an APIPA address counts as a plain IPv4 one. (fe80::/10 is kept but ranked last; it is
        # at least usable by a device on the same segment.)
        if ip.version == 4 and ip.is_link_local:
            continue
        if ip.packed not in out:
            out.append(ip.packed)

    # IPv4 first (most reliable on a LAN), then global IPv6, link-local last. The order matters to a
    # reader that tries them in turn, with a timeout for each.
    def rank(p):
        ip = ipaddress.ip_address(p)
        return (0 if ip.version == 4 else (2 if ip.is_link_local else 1), p)

    out.sort(key=rank)
    return out


def _resolved(name: str) -> set:
    try:
        return {info[4][0] for info in socket.getaddrinfo(name, None)}
    except (OSError, UnicodeError):
        return set()


def wait_while_self(name: str):
    """`name` leads to this PC. Return once it may not: this PC has other addresses, or the name has."""
    ours, its = local_addresses(), _resolved(name)
    while True:
        time.sleep(ADDRESS_SCAN)
        # A name that does not resolve for a moment has not moved anywhere.
        if local_addresses() != ours or _resolved(name) - its:
            return


def open_zeroconf():
    """A Zeroconf on both address families, or on IPv4 alone on a PC where that cannot be had, such as
    one with IPv6 switched off. Raises ImportError without the 'zeroconf' package."""
    from zeroconf import IPVersion, Zeroconf
    try:
        return Zeroconf(ip_version=IPVersion.All)
    except Exception as e:
        log.warning('mDNS dual-stack init failed (%s), retrying IPv4 only', e)
        return Zeroconf(ip_version=IPVersion.V4Only)


def exclusive_bind(sock: socket.socket):
    """Ask for sole ownership of the port this socket is about to bind. Call before bind().

    **Never SO_REUSEADDR on Windows.** The name is the same as the POSIX one and the meaning is not:
    Microsoft's own page says a second socket setting SO_REUSEADDR "can forcibly bind to a port in
    use by another socket", after which "the behavior for all sockets bound to that port is
    indeterminate", and that "no special privileges are required to use this option"
    (https://learn.microsoft.com/en-us/windows/win32/winsock/using-so-reuseaddr-and-so-exclusiveaddruse).
    The hijack needs the *first* binder to have opted in, which is exactly what
    `setsockopt(SO_REUSEADDR, 1)` here would do; on Windows Server 2003 and later the same table
    shows first=SO_REUSEADDR/wildcard, second=SO_REUSEADDR/wildcard as "Success", so setting it
    would hold the door open for that hijack. CPython reaches the same conclusion and cites the
    same page: `socket.create_server` sets SO_REUSEADDR only when `os.name not in ('nt', 'cygwin')`
    (Lib/socket.py).

    SO_EXCLUSIVEADDRUSE is not merely the Windows spelling of SO_REUSEADDR; it is stronger than
    doing nothing. With no option at all, a second bind to *our* port on a *specific* interface
    still succeeds ("Default wildcard" x "Default specific" = Success in the Server 2003+ table);
    with the exclusive flag on our wildcard bind it is refused. It needs no privilege on anything
    newer than Windows XP, and the checks run on both stacks for a dual-stack wildcard bind, which
    is what this socket is.

    The constant is registered only under `#ifdef SO_EXCLUSIVEADDRUSE`, i.e. on Windows only
    (cpython commit 42851ab, Modules/socketmodule.c); CPython's own test helper guards it with
    `hasattr(socket, 'SO_EXCLUSIVEADDRUSE')` and notes "(i.e. on Windows)"
    (Lib/test/support/socket_helper.py). Hence the getattr. The fallback is deliberately *not*
    SO_REUSEADDR-on-Windows: if the constant were ever missing here, doing nothing is safe (the
    Windows default already refuses a second wildcard bind) and SO_REUSEADDR is not.
    """
    opt = getattr(socket, 'SO_EXCLUSIVEADDRUSE', None)
    if opt is not None:
        sock.setsockopt(socket.SOL_SOCKET, opt, 1)
    elif os.name != 'nt' and hasattr(socket, 'SO_REUSEADDR'):
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
