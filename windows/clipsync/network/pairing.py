"""
Pairing on the PC: taking the PSK from a device that has it, and giving it to one that does not.

The flow: the provider opens a window, advertises `_clipsync-pair._tcp` with a random salt in its
TXT record, and shows a nine-digit code.  The joiner browses, picks a device, types the code and
dials.  Both derive the same channel key from the code, the salt and the joiner's ephemeral key in
the handshake, and the joiner then speaks the ordinary protocol on an ordinary SecureChannel, sending
HELLO with `role: pair` and then PAIR_ASK, and gets PAIR_KEY with the PSK and the service port.
Nothing new is invented for it; only the key and the handshake's prologue differ.  Pairing puts
nothing on the trust list: the key handed over is the provider's current key, open to any device,
and the joiner's first control link records it by the ordinary rule (clipsync.security.trust).

The PC could be made a joiner only, since a provider has to listen and a listening port on Windows
is a firewall rule somebody has to create. But that cost is not a reason to leave out the case where
the PC is the device that was set up first, so the provider role lives here too. The firewall rule is
install.ps1's job: it opens a **bounded** range from `port + 1`, the same range `Provider` searches,
so the two cannot disagree about which ports are open.

Free of side effects, like every module here but the service's own, because the settings
window imports it and must not drag the service's logging and clipboard in with it.
"""
import hashlib
import json
import os
import socket
import threading
import time
from typing import NamedTuple

from clipsync.network.addresses import exclusive_bind, local_addresses, open_zeroconf
from clipsync.network.channel import (PROTOCOL_VERSION, T_HELLO, T_PAIR_ASK, T_PAIR_KEY, AuthError, SecureChannel,
                                      VersionMismatch)
from clipsync.security.identity import identity, node_name


# Must match Pairing.kt exactly, because both ends derive the same key from the same code or nothing
# works, and nothing about the failure would say why.  CODE_DIGITS and all four scrypt parameters
# feed the key derivation, so a mismatch is not a degraded pairing, it is a pairing that fails every
# time and reports "wrong code" for a code that was typed correctly.  They are not negotiated in the
# TXT record on purpose: a joiner that lets the provider choose its own work factor lets an attacker
# advertise N=2.
_SERVICE_TYPE = '_clipsync-pair._tcp.local.'
_TXT_SALT = b's'
# The advertised protocol version.  `find` compares it, and the reason is specific to *pairing*: on
# an ordinary link a version mismatch costs a connection nobody was watching, but here it costs the
# user reading nine digits off another screen, typing them, and waiting out a key derivation, only
# to be told "wrong code, or the window has closed" about a code that was right.  Saying it where
# the device is picked is the only place that failure can be turned into something true.
TXT_VERSION = b'v'

# scrypt, and these four numbers must be BIT-FOR-BIT the same as Pairing.SCRYPT_N / _SCRYPT_R /
# SCRYPT_P / DK_BITS on Android.  The reasoning for each is written out there and is not repeated;
# the short version is: 128*R*N = 16 MiB of memory hardness, P spends the remaining sub-second time
# budget without raising that footprint, and 16 MiB was chosen over the obvious 32 MiB precisely
# because 32 MiB is OpenSSL's own default cap and would sit exactly on it.
#
# SCRYPT_P is the one of the four with slack left in it, and the slack is deliberate: it was set
# from an ESTIMATE of how long a phone takes, never a measurement, so it stops at the value whose
# pessimistic estimate is exactly the one-second budget.  Pairing.SCRYPT_P carries the reasoning,
# how to take the measurement, and what to do with the answer: P can go UP for free once anybody
# has a real figure (linear attacker cost, no extra memory), and the two ends move together or not
# at all.
#
# _DK_LEN is in BYTES here and Android's DK_BITS is in BITS (Conscrypt's KeySpec contract wants bits
# and divides by 8 itself).  32 bytes == 256 bits; if one is ever changed the other must move with
# it, and nothing will tell you if it does not.
_SCRYPT_N = 1 << 14
_SCRYPT_R = 8
SCRYPT_P = 10
_DK_LEN = 32
# NOT a derivation parameter: it is a policy cap on how much scrypt may allocate, so it is the one
# number here that does NOT have to match the other end, and Android could not match it anyway (the
# reflective KeySpec Conscrypt accepts has six fields and max_mem is not one of them; BoringSSL's
# own default of 65 MiB applies there).
#
# It must still be passed, and this is the trap the whole parameter choice was made around:
# hashlib.scrypt defaults maxmem to 0, which means OpenSSL's SCRYPT_MAX_MEM of 32 MiB, and OpenSSL
# needs 128*R*(N+P+2), which is about 16.01 MiB for these numbers, but exactly 32 MiB plus change for
# the N=2**15 that was the other candidate.  That one would have raised "memory limit exceeded" here
# while working fine on Android: a pairing broken on one end only, by a default nobody passed. 64 MiB
# is four times what is needed, so no default on either side is load-bearing.
_SCRYPT_MAXMEM = 64 * 1024 * 1024
# Nine digits: the reasoning is written out in Pairing.CODE_DIGITS on the Android side. The ninth
# digit is worth 10x the offline attack cost; the legibility it costs is bought back by SHOWING the
# code in groups of three (see format_code) rather than by shortening it.
#
# It counts DIGITS.  `format_code` below adds two spaces for display, and they are display and
# nothing else: what is generated here, what travels, what is compared and what `_channel_key`
# stretches is always the nine digits.  A grouped string reaching the KDF derives a different key
# and is reported to the user as a wrong code, which is why `join` refuses anything that is not
# exactly nine ASCII digits rather than stripping for the caller.
CODE_DIGITS = 9
_CODE_SPACE = 10 ** CODE_DIGITS
# Two short JSON frames is all a pairing channel ever carries, so this is also a bound on what an
# unauthenticated peer can make this end allocate.
_MAX_FRAME = 4096
_CONNECT_TIMEOUT = 5
# ... and for each address after one that did not answer. On a LAN a device answers in milliseconds,
# and a person is waiting.
_NEXT_CONNECT_TIMEOUT = 2

# --- provider only ---------------------------------------------------------------------------
# How long a window stays open, and how many wrong codes end it early.  What each means is in the
# pairing rules beside T_PAIR_ASK in clipsync/network/channel.py, which both platforms follow.
WINDOW_S = 120
MAX_TRIES = 5
# Where the provider listens.  A bounded search from port+1, and bounded is the point: install.ps1
# opens exactly this range, so a port outside it would be found free, bound, advertised, and then
# silently unreachable behind the firewall, which is the worst of the three possible failures.
# Android has no such problem and simply asks the OS for any free port, which is why the two ends
# are asymmetric here and the asymmetry is not a bug: the port is advertised in the TXT record, so
# the joiner never needs to guess it.
PAIR_PORT_SPAN = 8
# Long enough for the handshake, short enough that a silent caller is not standing in front of the
# person actually pairing: callers are served one at a time.
HANDSHAKE_TIMEOUT = 10
# How long the provider's own user has to approve a caller before it is refused.  Long enough to
# look up from the phone and read a device name, short enough that a caller who has guessed the code
# cannot sit on the window while nobody is at the PC.
ASK_TIMEOUT = 20

# What one served connection turned out to be.  Only _ATTEMPT_CODE spends one of MAX_TRIES, as the
# pairing rules in clipsync/network/channel.py say; _serve tells the endings apart and _run counts
# them.
_ATTEMPT_OK = 'ok'
_ATTEMPT_CODE = 'code'            # the third handshake message did not authenticate: a wrong code
_ATTEMPT_VERSION = 'version'      # the handshake held, so the code was right; the versions differ
_ATTEMPT_NETWORK = 'network'      # nothing was ever proved either way: the caller went away
_ATTEMPT_PROTOCOL = 'protocol'    # right code, wrong conversation
_ATTEMPT_DECLINED = 'declined'    # the person at this PC said no


class Unreachable(ConnectionError):
    """No address of the provider answered, so it has not been asked anything."""


class WrongCode(ConnectionError):
    """The provider closed before it sent the key. A wrong code, a refusal and a closed window all look
    like this from the joining end."""


def _channel_key(code: str, salt: bytes, ephemeral: bytes) -> bytes:
    """
    The code, stretched, with the provider's advertised salt and the joiner's ephemeral public key
    from the first handshake message as scrypt's salt.

    Nine digits is 10**9 possibilities: the provider's five-try window bounds *online* guessing.
    Offline, a recording of a pairing offers nothing to guess against, because the handshake's
    ephemeral exchange keys everything a guess could be checked on.  What is left is a fake
    provider: the joiner hands it a third handshake message, and it can try codes against that one
    message at its leisure.  The joiner's ephemeral key in the salt makes each such attempt start
    from nothing, since no table built in advance for the advertised salt is any use, and scrypt
    makes each guess cost something real.  It does not make the attack impossible: a low-entropy
    secret stays low-entropy, and a PAKE is the only real answer, but it prices the attack out of
    being done on the off-chance, which is the threat that is actually there.

    **The numbers, one RTX 4090 walking the whole code space**, from a single published hashcat
    v6.2.6 run: scrypt at exactly our N and r with p=1 is hashcat mode 8900 and measures 7 126 H/s; p
    is that many sequential ROMix passes, so p=10 is 713 H/s. Nine digits at p=10 is an expected hit
    around 8 days on that one card, which is an honest fortnight rather than an impossible wall, and
    that is the realistic bound for a low-entropy secret. The full argument, including why the memory
    footprint rather than the work factor is what does the work, and why p stopped at 10, is in the
    Pairing class comment on the Android side; this end's job is to agree with it.

    Both ends run native scrypt (`hashlib.scrypt` here, Conscrypt's `SecretKeyFactory.SCRYPT` on
    Android, which is why minSdk is 35, since that registration only exists from the android15 branch
    up), so the derivation costs something under a second on either side, and the timeouts in this
    file are sized around the parts of pairing that actually dominate: a four-second browse, and up
    to ASK_TIMEOUT of a person at the other device deciding. The derivation runs inside the
    handshake, the joiner's once its first message is out and the provider's once it has read it, so
    the two overlap and the handshake deadline (clipsync.network.channel.HANDSHAKE_TIMEOUT) covers
    both.
    """
    # maxmem is explicit and must be; see _SCRYPT_MAXMEM.  dklen is in bytes here; Android's
    # equivalent is in bits.  ASCII, matching Java's `new String(password).getBytes("UTF-8")` over a
    # char[] of digits: for [0-9] the two encodings are byte-identical, which is the only reason the
    # two ends agree, and the reason `join` below refuses a code that is not ASCII digits.
    return hashlib.scrypt(code.encode('ascii'), salt=salt + ephemeral, n=_SCRYPT_N, r=_SCRYPT_R,
                          p=SCRYPT_P, maxmem=_SCRYPT_MAXMEM, dklen=_DK_LEN)


def format_code(code: str) -> str:
    """
    The code as a person should see it: "123456789" becomes "123 456 789".

    **Display only, and the distinction is load-bearing.**  A nine-digit run is read back wrong and
    read *aloud* worse, and somebody copying a code off one device into another does both, so the
    two spaces go in here, at the last moment before a label, and nowhere else.  What is generated,
    typed, compared and stretched by `_channel_key` is always the nine digits (CODE_DIGITS).
    Feeding the result of this function to a KDF derives a different key on one end only, and the
    user is told their code was wrong.

    A plain U+0020 rather than a thin space: both ends draw the code in a monospace font, where
    every character has the same advance, so the width of the result is computable, and the
    Android sheet is laid out on it, with eleven characters only just fitting a narrow phone (see
    Code in ui/pair/PairSheet.kt).  U+2009 would measure a full advance anyway where the font has it
    and something unpredictable where it does not.
    """
    return ' '.join(code[i:i + 3] for i in range(0, len(code), 3))


class _Found(NamedTuple):
    """A device that offers to pair."""

    name: str
    addrs: list             # [(host, port), ...]
    salt: bytes
    other_version: bool     # it advertises a protocol version this build cannot speak; see TXT_VERSION


def find(timeout: float = 4.0) -> list[_Found]:
    """
    Browse for devices offering to pair.

    :return: those of another version last, and otherwise in the order they were found
    :raises RuntimeError: if zeroconf is not installed, the same dependency the advertiser needs
    """
    try:
        from zeroconf import IPVersion, ServiceBrowser, ServiceListener
    except ImportError:
        raise RuntimeError('mDNS needs the \'zeroconf\' package (pip install zeroconf)')

    found = {}

    class Listener(ServiceListener):
        def _resolve(self, zc, type_, name):
            info = zc.get_service_info(type_, name, timeout=2000)
            if info is None:
                return
            props = info.properties or {}
            raw = props.get(_TXT_SALT)
            if not raw:
                return                       # not one of ours, or a truncated record
            # Only an explicit disagreement counts.  The handshake is still the authority on whether the
            # two can talk, and a TXT record cut short by a flaky resolver must not rule a device out.
            ver = props.get(TXT_VERSION)
            other = bool(ver) and ver.decode('ascii', 'replace') != str(PROTOCOL_VERSION)
            # from_hex, not bytes(): the TXT value is the salt written as 32 hex characters, so
            # bytes() gives the ASCII of the digits rather than the sixteen bytes they spell.  The
            # two ends then derive different keys from the same correct code, the joiner's third
            # handshake message fails to authenticate, the provider closes, and every code, right or
            # wrong, reports "peer closed".  Nothing about that failure points at this line, which is
            # why it is worth a paragraph.
            try:
                salt = bytes.fromhex(raw.decode('ascii'))
            except (UnicodeDecodeError, ValueError):
                return                       # malformed: refusing beats guessing a salt
            # An IPv6 link-local address carries its scope id in text when the answer was heard over
            # IPv6, and without one it cannot be dialled. The link-local ones go last, because they are
            # the least likely to answer and `join` waits for each.
            ips = [ip for ip in info.ip_addresses_by_version(IPVersion.All)
                   if ip.version == 4 or not ip.is_link_local or ip.scope_id]
            ips.sort(key=lambda ip: ip.is_link_local)
            addrs = [(str(ip), info.port) for ip in ips]
            if addrs:
                # A device name may hold dots of its own, so only the service type comes off.
                found[name] = _Found(info.name.removesuffix('.' + info.type), addrs, salt, other)

        def add_service(self, zc, type_, name):
            self._resolve(zc, type_, name)

        def update_service(self, zc, type_, name):
            self._resolve(zc, type_, name)

        def remove_service(self, zc, type_, name):
            found.pop(name, None)

    zc = open_zeroconf()
    try:
        ServiceBrowser(zc, _SERVICE_TYPE, Listener())
        time.sleep(timeout)                  # the whole window: several devices do not answer together
    finally:
        zc.close()
    return sorted(found.values(), key=lambda f: f.other_version)


def join(addrs, salt: bytes, code: str) -> dict:
    """
    Ask one provider for the key.

    A wrong code does not produce a "wrong code" message and cannot: the code *is* the channel key,
    so getting it wrong fails at the third handshake message, which the provider cannot
    authenticate and answers by closing.  That is the design working:
    there is no cheaper way to test a guess than by spending one of the provider's five attempts,
    and it is why the error raised here says what the user can act on rather than what the cipher
    reported.

    :param addrs: every address of ONE device, tried in turn.  Not raced: an attempt that reaches
                  the far end with the wrong code costs one of its five.
    :return: the PAIR_KEY payload, with keys {"psk", "port", "name", "type"}
    :raises Unreachable: when no address answers
    :raises WrongCode: when the provider closes without sending the key
    :raises ValueError: when `code` is not CODE_DIGITS digits
    """
    # Checked here as well as in the window that collected it: a code of the wrong length cannot be
    # right, and finding that out from the provider would spend one of its five attempts on a typo.
    # isascii() as well as isdigit(), because isdigit() is true of ٤ and ４ and _channel_key encodes
    # the code as ASCII.
    #
    # It does NOT strip the display grouping, deliberately, although the code is shown as
    # "123 456 789" and will be typed that way.  Dropping the spaces belongs to the window that
    # collected the string, one step up; doing it here as well would make this function accept the
    # display form, and "the display form is acceptable input" is exactly the belief that ends with
    # somebody handing a spaced string to _channel_key.  Nine ASCII digits or nothing.
    if len(code) != CODE_DIGITS or not (code.isascii() and code.isdigit()):
        raise ValueError('the code is %d digits' % CODE_DIGITS)
    last = None
    timeout = _CONNECT_TIMEOUT
    for host, port in addrs:
        # The connect is separated from everything after it, and the split is exactly where the
        # meaning changes.  Only reaching the address can fail in a way another address might fix;
        # once a socket is open we are talking to the device, so a failure past this point is most
        # likely the code being wrong, which every address would report identically while spending
        # one of the provider's five attempts each time.
        #
        # This distinction matters because ConnectionError is an OSError: a provider that cannot
        # authenticate the third handshake message closes the socket, the joiner's next read raises
        # ConnectionError, and treating that the same as a genuinely unreachable address would
        # misreport a wrong code as "no address answered".
        try:
            sock = socket.create_connection((host, port), timeout=timeout)
        except OSError as e:
            last = e
            timeout = _NEXT_CONNECT_TIMEOUT
            continue
        ch = None
        try:
            # Another device may be served first, and its question answered by a person.
            sock.settimeout(_CONNECT_TIMEOUT + ASK_TIMEOUT)
            ch = SecureChannel(sock, identity(), _MAX_FRAME, initiator=True, extra_time=ASK_TIMEOUT,
                               pair_key=lambda e: _channel_key(code, salt, e))
            # role=pair, and nothing a configured node would claim: no device, no cursor, no
            # capability flags.  A device without a key has no business enrolling itself into the
            # machinery those fields drive, and its `device` is in the handshake already.
            ch.send_json(T_HELLO, {'v': PROTOCOL_VERSION, 'role': 'pair', 'name': node_name(), 'type': 'pc'})
            ch.send(T_PAIR_ASK)
            # The wait for PAIR_KEY is a person as well, not a network. The provider shows its user who
            # is asking before it sends the key, so five seconds, fine for a handshake, would
            # time this end out while somebody was still reading a device name off a dialog, and the
            # failure would be reported to them as a wrong code. The timeout set above covers how long
            # that can take, plus one connect timeout of slack for the frame itself.
            typ, payload = ch.recv()
            if typ != T_PAIR_KEY:
                raise ConnectionError('expected PAIR_KEY, got frame %d' % typ)
            return json.loads(payload.decode('utf-8'))
        except Exception as e:
            if ch is None and isinstance(e, TimeoutError):
                raise Unreachable('it did not answer') from e       # the code was never tested
            # Three endings share this one message because the wire cannot tell them apart: a wrong
            # code, a window that has closed, and, since the provider started asking its user
            # before handing the key over, a person who pressed Cancel.  All three are a socket
            # that closes before PAIR_KEY arrives.
            raise WrongCode('wrong code, or the other device refused, or the pairing window has closed') from e
        finally:
            if ch is not None:
                try:
                    ch.sock.close()
                except OSError:
                    pass
            else:
                sock.close()
    raise Unreachable('could not reach it: %s' % last)


# ------------------------------------------------------------------------------- provider
class Provider:
    """
    Offer this PC's key for a while.

    The mirror of PairProvider.kt, and both follow the pairing rules beside T_PAIR_ASK in
    clipsync/network/channel.py: what ends the window, what counts towards MAX_TRIES, and when a yes
    still sends the key.  Callers are served one at a time.  Pairing is something a person does with
    two devices in front of them, so there is no concurrency to serve, and not spawning a thread per
    connection is what makes a flood cost nothing but a queue.
    """

    def __init__(self, current_key, base_port: int, on_ask, on_paired, on_closed,
                 on_attempt=None):
        """
        Opens the window.  Blocking, because reading the identity key, binding and advertising
        take a moment between them, so call it off the UI thread.

        :param current_key: () -> str, the key as the configuration stores it.  Asked when a device
                            is let in and not when the window opens: the service can rotate the
                            key in between, and the one it replaced lets in only devices that
                            have connected with it before, which a new device has not.
        :param on_ask: (name, type) -> bool, called on the provider's thread BEFORE the key is
                       sent, and blocking until the person at this PC answers.  Knowing the code is
                       not consent: a caller that has guessed it, or one the user did not mean to
                       pair, gets as far as a device name on screen and no further.  Returning False,
                       which is also what a timeout must return, is a refusal.
        :param on_paired: (name, type) -> None, ONCE PER DEVICE, since handing the key over does
                          not end the window.
        :param on_closed: burned: bool -> None, once, when the window is over
        :param on_attempt: (outcome, detail) -> None for every connection that did not end in a
                           key being handed over, on the provider's thread.  Optional, because the
                           rules have the screen show none of them one by one; it is for a caller
                           that keeps a log or checks the outcomes.
        """
        try:
            from zeroconf import ServiceInfo
        except ImportError:
            raise RuntimeError('mDNS needs the \'zeroconf\' package (pip install zeroconf)')

        self._current_key = current_key
        self._port = base_port          # the SERVICE port, handed over with the key
        self._on_ask = on_ask
        self._on_paired = on_paired
        self._on_closed = on_closed
        self._on_attempt = on_attempt
        self._closed = False
        self._failures = 0

        # Rejection-sampled rather than reduced modulo 10**9, matching Pairing.kt: 2**32 is not a
        # multiple of 1e9, so the plain modulo favours the low values.  The bias is tiny and free to
        # avoid, and impossible to explain away afterwards.  Leading zeros kept, because a code the
        # user reads as nine digits is a code they will type as nine.  (Four bytes are still enough,
        # with less room than there was: 10**9 < 2**32 by a factor of 4.29, so the limit is 4e9 and
        # the loop takes a second turn about 7% of the time, meaning a few extra reads of os.urandom,
        # once per pairing window.  A tenth digit would not fit in four bytes at all.)
        limit = (1 << 32) - ((1 << 32) % _CODE_SPACE)
        while True:
            n = int.from_bytes(os.urandom(4), 'big')
            if n < limit:
                break
        self.code = '%0*d' % (CODE_DIGITS, n % _CODE_SPACE)
        salt = os.urandom(16)
        self._salt = salt
        self._static = identity()

        self._zc = None
        self._sock, self.port = self._bind(base_port)
        try:
            self._sock.settimeout(1.0)      # so the accept loop can notice close() promptly
            self._zc = open_zeroconf()
            name = node_name()
            info = ServiceInfo(
                _SERVICE_TYPE, '%s.%s' % (name, _SERVICE_TYPE),
                addresses=local_addresses(), port=self.port,
                properties={TXT_VERSION: str(PROTOCOL_VERSION).encode(), _TXT_SALT: salt.hex().encode()},
                server='%s.local.' % name)
            self._zc.register_service(info, allow_name_change=True)

            # Stamped here, immediately before the loop starts counting: everything above has already
            # spent some of the window, and a countdown started from "now" by the UI would run late and
            # still be showing seconds after this had closed.
            self.closes_at = time.monotonic() + WINDOW_S
            self._thread = threading.Thread(target=self._run, name='clipsync-pair-provider', daemon=True)
            self._thread.start()
        except BaseException:
            # Nobody gets a window to close, and the port, one of a few, would stay taken for as long
            # as the exception keeps this object alive.
            self._shut()
            raise

    @staticmethod
    def _bind(base_port: int):
        """
        The first free port in the range install.ps1 opened.

        Bounded, and an honest error if none is free, rather than walking to 65535: in practice the
        first candidate is always free, and an unbounded scan would find a port the firewall has
        never heard of, which fails later, silently, and looks like a pairing problem.
        """
        last = None
        for port in range(base_port + 1, base_port + 1 + PAIR_PORT_SPAN):
            s = socket.socket(socket.AF_INET6, socket.SOCK_STREAM)
            try:
                s.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 0)
                # It matters more here than anywhere else in the project: this listener is the one
                # that hands out the PSK, and the whole point of this scan is to find a port nobody
                # else has. SO_REUSEADDR would turn "taken" into "shared", so a port that looked free
                # could already belong to something else; the exclusive flag is what makes the loop's
                # answer mean what it says.
                exclusive_bind(s)
                s.bind(('::', port))
                s.listen(4)
                return s, port
            except OSError as e:
                last = e
                s.close()
        raise RuntimeError('no free port in %d-%d for pairing: %s'
                           % (base_port + 1, base_port + PAIR_PORT_SPAN, last))

    def _run(self):
        burned = False
        try:
            while not self._closed and time.monotonic() < self.closes_at:
                try:
                    conn, _ = self._sock.accept()
                except socket.timeout:
                    continue                 # just the 1 s poll; the while condition is the window
                except OSError:
                    break                    # closed from under us
                outcome, detail = self._serve(conn)
                if outcome == _ATTEMPT_OK:
                    self._failures = 0       # the window stays open; see the pairing rules
                    continue
                if self._on_attempt is not None:
                    try:
                        self._on_attempt(outcome, detail)
                    except Exception:
                        pass             # a UI that throws must not close the pairing window
                if outcome != _ATTEMPT_CODE:
                    continue             # not a guess, so not counted
                self._failures += 1
                if self._failures >= MAX_TRIES:
                    burned = True
                    break
        finally:
            self._shut()
            # Only for an ending nobody asked for: a window the caller closed itself needs no
            # telling, and each success was announced as it happened.
            if not self._closed:
                self._closed = True
                self._on_closed(burned)
            self._closed = True

    def _serve(self, conn):
        """
        One caller, start to finish.

        :return: (outcome, detail), one of the ATTEMPT_* constants, and a line for the user.
                 Every exit tells the caller apart from the others on purpose: collapsing them into
                 a single `except Exception: return False` would report, and charge, a version
                 mismatch and a dropped socket as if each were a wrong code.
        """
        ch = None
        try:
            conn.settimeout(HANDSHAKE_TIMEOUT)
            # The key is derived per attempt, once the caller's first handshake message is in,
            # because its ephemeral key is part of the salt (see _channel_key). Each caller that gets
            # that far costs this PC a fraction of a second and 16 MiB on the one thread that serves
            # everybody, and serving callers one at a time keeps a flood of them a queue rather than
            # a load.
            try:
                ch = SecureChannel(conn, self._static, _MAX_FRAME,
                                   pair_key=lambda e: _channel_key(self.code, self._salt, e))
            except AuthError:
                # The third handshake message arrived whole and did not authenticate under the key
                # this caller's code derives: a wrong code, and the one ending the rules count.
                return _ATTEMPT_CODE, 'the code did not match'
            except OSError as e:
                # Anything else in the handshake, a drop, a stall or a malformed message, tests no
                # guess.  (ConnectionError is an OSError, and both land here.)
                return _ATTEMPT_NETWORK, str(e)
            try:
                hello = ch.read_hello()
            except VersionMismatch as e:
                return _ATTEMPT_VERSION, str(e)
            except ConnectionError as e:
                # The handshake held, so the caller knows the code, and rx_ctr tells the rest apart: it
                # only advances once a frame has decrypted, so a non-zero counter means a protocol
                # disagreement, while zero means the socket died before HELLO.
                return (_ATTEMPT_PROTOCOL if ch.rx_ctr else _ATTEMPT_NETWORK), str(e)
            except OSError as e:
                return _ATTEMPT_NETWORK, str(e)
            except Exception as e:       # noqa: BLE001 - malformed JSON and the like
                return _ATTEMPT_PROTOCOL, str(e)

            if hello.get('role') != 'pair':
                return _ATTEMPT_PROTOCOL, 'not a pairing client'
            typ, _ = ch.recv()
            if typ != T_PAIR_ASK:
                return _ATTEMPT_PROTOCOL, 'expected PAIR_ASK, got frame %d' % typ
            # The last gate, and the only one a correct code does not open: the person at this PC
            # sees who is asking before the key leaves it, because the code is a channel key, not an
            # authorisation.
            if not self._on_ask(ch.name, ch.node_type):
                return _ATTEMPT_DECLINED, '%s was refused at this PC' % ch.name
            # The question can outlast the window, and a yes counts only while it is open.
            if self._closed or time.monotonic() >= self.closes_at:
                return _ATTEMPT_DECLINED, 'the window closed before %s was let in' % ch.name
            # The port goes with the key: it is the other half of being able to connect at all, and
            # the one setting a joiner cannot discover or negotiate.  Two devices that agree on the
            # key and disagree on the port never meet.
            psk = self._current_key()
            if not psk:
                return _ATTEMPT_PROTOCOL, 'no key to give'
            ch.send_json(T_PAIR_KEY, {'psk': psk, 'port': self._port,
                                      'name': node_name(), 'type': 'pc'})
            self._on_paired(ch.name, ch.node_type)
            return _ATTEMPT_OK, ''
        except OSError as e:
            return _ATTEMPT_NETWORK, str(e)
        except Exception as e:           # noqa: BLE001 - nothing may take the window down with it
            return _ATTEMPT_PROTOCOL, str(e)
        finally:
            try:
                (ch.sock if ch is not None else conn).close()
            except OSError:
                pass

    def _shut(self):
        """Take the window down.  Idempotent, because it has to be.

        The window can end three ways: the clock, MAX_TRIES, and close() from the UI, and the
        first two race the third, so more than one path can call this. Taking `self._zc` out of the
        field before acting on it (`zc, self._zc = self._zc, None`) is what makes a second call a
        no-op instead of operating on an already-closed Zeroconf instance.

        Only `zc.close()` is called, never `unregister_service` first: `Zeroconf.close()` already
        unregisters everything it registered, goodbye packets included, so a separate call would be
        redundant, and `unregister_service` schedules work onto Zeroconf's own event loop, which a
        second, redundant call could find already gone.
        """
        zc, self._zc = self._zc, None
        if zc is not None:
            try:
                zc.close()
            except Exception:       # noqa: BLE001 - teardown must not take the window with it
                pass
        try:
            self._sock.close()
        except OSError:
            pass

    def close(self):
        """Give up on the window early: the user closed the dialog, or pressed Cancel.

        Returns at once and lets nobody in from here on. Taking the advertisement back takes about a third
        of a second, which the caller, tk's thread, must not wait for. Not on a daemon thread, because the
        settings window may be closed right after, and a program that ends would leave the advertisement
        up."""
        if self._closed:
            return
        self._closed = True
        threading.Thread(target=self._shut, name='clipsync-pair-close').start()
