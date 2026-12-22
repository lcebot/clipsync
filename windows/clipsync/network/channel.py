"""
The wire: frame types, the key schedule, and the channel that carries them.

This module is deliberately free of side effects, because the settings window pairs over the same
channel the service links over.  It takes a logger by name rather than configuring one, so the
service's handlers apply in the service and nothing is emitted in the settings window.

The Android side of all of this is Wire.kt and Connection.kt; the files are read together, and between
them they are the protocol's only specification, because there is no separate document to consult, so a
rule that is not written down here or there is not written down anywhere.

The shape of the thing, once, so the constants below have somewhere to hang:

* **Everyone dials everyone they can see, and everyone listens.** There is no hub and no server
  role.  A node opens a connection to every address it is configured with and every peer it finds
  over mDNS, one dialler per target with its own back-off, because a peer that is switched off must
  not slow the redial of one that is merely rebooting.  Inbound and outbound are the same thing
  once the handshake is over: the same channel, the same registry, the same broadcast.  Only the
  handshake role differs: the end that opened the socket is the initiator.
* **Every connection is authenticated by a pre-shared key and two identity keys.**  There are no
  certificates, no accounts and no server to vouch for anybody; two nodes that hold the same secret
  are the same person's devices, which is the whole of the trust model.  Each connection opens with
  the Noise handshake in clipsync.security.noise, which proves both ends' identity keys and then the
  shared key, and a connection whose third handshake message does not authenticate under a key this
  end accepts from that identity is a stranger and is closed.  Which old keys are accepted from whom
  is the trust list's business (clipsync.security.trust).
* **`session` for links, `device` for devices.** A node's session is generated per process and
  stored nowhere, and every use of it compares sessions that arrived in a HELLO on a connection that
  is open right now.  Its `device` is the fingerprint of its identity key, which the handshake
  proves and HELLO must name (see clipsync.security.identity).
* **Nothing is negotiated.** `PROTOCOL_VERSION` must match exactly and a mismatch is refused with a
  plain message; capabilities (`persistent`, `data_out`, `port`) are *declared* in HELLO and each
  end works out the consequences from the same declarations, so both reach the same answer without
  exchanging a single decision.  That guarantee only holds if both ends actually read every
  declared field; one end declaring something the other never reads is a silent asymmetry, which
  is what `audit_hello_sent` / `_audit_hello` below exist to catch.
"""
import collections
import json
import logging
import socket
import struct
import threading
import time

from clipsync.security.aead import ChaCha20Poly1305, InvalidTag
from clipsync.security.noise import MSG1_LEN, MSG2_LEN, MSG3_LEN, Handshake, WrongKey, fingerprint

log = logging.getLogger('clipsync')


__all__ = [
    'T_HELLO', 'T_BYE', 'T_PING', 'T_PONG', 'T_KEYS', 'T_CLIP',
    'T_OFFER', 'T_WANT', 'T_HAVE', 'T_SKIP', 'T_CHUNK', 'T_PULL', 'T_END', 'T_ABORT',
    'T_PAIR_ASK', 'T_PAIR_KEY',
    'T_RELAY_ASK', 'T_RELAY_OK', 'T_RELAY_NO',
    'T_PEERS',
    'BYE_IDLE', 'PROTOCOL_VERSION', 'READ_TIMEOUT', 'HANDSHAKE_TIMEOUT', 'HANDSHAKE_READ_TIMEOUT',
    'AuthError', 'SecureChannel', 'VersionMismatch', 'audit_hello_sent',
]


# Frame types, grouped by purpose.  No external release has ever shipped, so the numbering is free
# to be whatever groups most sensibly.

# Session lifecycle.
T_HELLO = 1
# "I am closing this connection, and here is why" - {reason}.  A close without one becomes a loop,
# and it needs no network trouble to happen: the side whose connection is closed sees nothing but a
# drop, its reconnect logic fires, and it rebuilds exactly the link that was just discarded, only to be
# discarded again.  So the closing side says why first, and the peer that hears it does not schedule
# a redial.  The reason is what tells the two long waits apart: another route won, or the device
# went to sleep.
T_BYE = 2
T_PING, T_PONG = 3, 4
# The reason a device sends as it goes to sleep, and the one BYE that does not mean "this link was
# redundant".  The two must not be confused: a duplicate defers to the link that won, while an idle
# peer has no winning link to defer to, so treating it as one leaves the deferral loop finding
# nothing and dialling again at its poll interval.
#
# The right answer is to stop dialling it and wait, which is only correct because the sleeper still
# *listens* and dials out itself the moment its screen comes on.  Redialling would buy nothing and
# cost a wake-up on a phone that has just settled.  Android says it at the end of every screen-off
# session and not only at the transition, because a sleeping device still accepts a connection,
# delivers its burst and closes, and that close, unannounced, arrives as a reset and reads as a
# fault.
#
# Recorded against the **peer**, not the link (Links.idle_peers / PeerRegistry.idlePeers): two
# devices that found each other over mDNS both dial, one of the two links is dropped as a duplicate,
# and the survivor may be the inbound one, so the goodbye can arrive on a link the dialler does not
# own and would never hear about.
BYE_IDLE = 'idle'

# Key rotation.  Sent after HELLO on every control connection, and again whenever the schedule
# changes, carrying {psk, since, next}: the sender's current key, when it became active (epoch ms,
# the *sender's* clock), and its successor if one exists yet.
#
# A device with rotation switched off still sends this when it has a non-empty schedule: a key set
# on one device can rotate even when the other has the checkbox off, and the schedule survives in
# both config stores regardless of the flag.
#
# It only ever goes over a link the handshake admitted, and that is what makes handing out the
# current key safe: a device on an old key is admitted only if it is on that key's trust list
# (clipsync.security.trust), so a device that missed some rotations catches up while a leaked old key
# alone learns nothing.
#
# There is deliberately no clock agreement between devices.  Every deadline is measured against the
# device's own wall clock, and the protocol is built so that this does not matter: a device is never
# told "retire at this instant", only "here is a successor", and it retires on its own schedule
# while still accepting the old key, from the devices on its trust list, for a ring of KEYRING
# rotations.  Two devices whose clocks differ by hours rotate hours apart and never notice.  See
# clipsync.config.schedule.Schedule for the phase clock and the reconciliation rules.
T_KEYS = 5

# Clipboard.  {ts, from, to, forwarded, mime, sha256, data, sensitive}.
#
# `sensitive` is true when the program the text was copied in marked it as something not to show or
# keep, such as a password, and is left out otherwise.  Such a text is synced like any other; the mark
# goes along, through every hop, and each platform applies what it has for it.
#
# Every copy goes to every connected peer; there is no hub to route through, so "which clip is
# newer" needs an answer every node computes the same way.  The version is `(wall clock ms, session)`
# compared lexicographically, and a node applies an incoming clip only if its version is greater
# than what it holds.  Last writer wins.
#
# Clock skew is corrected, not tolerated, because a device running 30 seconds fast would win every
# race it should lose, so each node keeps a per-peer offset (see clock_offset below) and normalises
# an incoming version into its own clock domain before comparing, the `clip_ts` in a HELLO included.
# Ordering survives that because a common shift preserves order: every node reaches the same verdict
# in its own domain.  A forwarder must re-normalise on the way out, because the next hop has no
# offset for the *origin*; it has no connection to it, which is why the clip was forwarded at all.
# Shifts compose, so the chain stays consistent at any depth.
#
# `to` is who the sender already sent this to, and a receiver forwards to exactly
# `my peers ∖ to`, the ones the origin could not reach itself.  Three rules keep that bounded:
# a forwarded frame carries `forwarded: true` and is never forwarded again (so depth is at most two
# hops and no TTL is needed); a frame is never sent back down the link it arrived on; and every node
# keeps the last 64 seen keys and drops repeats.  The third is the safety net that makes duplicate
# delivery harmless whatever the topology, which is what lets the rest stay this simple.
#
# Content decides nothing but this: a newer version of the content a node already holds moves the
# version alone, with no clipboard write and no forward.  Copying something again after something
# else is a new version like any other, and has to replace what was copied in between.
#
# A text over the receiver's `max_text` is not sent, and neither is one whose escaping makes the frame
# larger than the receiver reads, which follows from the same limit (see frame_limit in
# clipsync.config.settings).  Sending it would break the link, and the catch-up on the next one would
# send it again.
T_CLIP = 6

# File transfer.  OFFER {seq,ts,name,mime,size,sha256,from,to,forwarded,relayed} is answered with HAVE
# (already on disk, nothing moves, and the copy on disk is applied by version as if it had just
# arrived), SKIP (over this link's size limit), or WANT {ranges of missing
# chunks}; then the bytes move over up to N parallel data connections, as CHUNK (u32 index || bytes)
# answered by PULL {ranges}, ending in END or ABORT.
#
# An OFFER carries two stamps because it needs two things that a CLIP gets from one.  `ts` is the
# file's version and behaves exactly like a CLIP's: the originator sets it to its `seq`, every
# forwarder re-normalises it into its own clock domain on the way out, and a receiver compares `ts`
# minus the delivering link's clock_offset against its current clip.  Neither stamp is read from a
# `relayed` OFFER, whose receiver has them from the originator.  `seq` and `from`
# are the originator's and pass through every forward untouched, because with the digest they are the
# seen-set key, and a file that reaches a node by two routes has to carry the same key both times.
# Every member of a group carries the group's `seq` and `ts`.
#
# Chunks are addressed **by index, not by byte offset**, and that is load-bearing rather than
# cosmetic: they may arrive over eight connections in any order, be forwarded in that order by a
# relay, and still be written positionally at the far end.  A byte-stream protocol could not relay
# while receiving.  There are no per-chunk hashes on purpose, because the receiver verifies the whole
# file when it reassembles it, so a corrupted chunk cannot escape, and a second layer of verification
# would cost bandwidth on every transfer to save work on a failure that should not happen.
T_OFFER, T_WANT, T_HAVE, T_SKIP = 7, 8, 9, 10
T_CHUNK, T_PULL, T_END, T_ABORT = 11, 12, 13, 14

# Pairing: ask for the key, and here it is.  Ordinary frames on an ordinary channel, reached after
# an ordinary handshake and an ordinary HELLO, where only the key and the prologue differ: the key is
# derived from the code the user reads off one screen and types into the other, rather than being
# the PSK.  That is the whole of what makes pairing possible without new machinery.  See
# clipsync/network/pairing.py.
#
# The rules of a pairing window.  This table is the specification: clipsync/network/pairing.py on
# this side, and Pairing.kt, PairProvider.kt and PairJoiner.kt on Android, follow it and point here
# instead of restating it.  The constants are clipsync.network.pairing's WINDOW_S (120 s), MAX_TRIES
# (5) and ASK_TIMEOUT (20 s), which Pairing.WINDOW_MS, Pairing.MAX_TRIES and
# PairProvider.ASK_TIMEOUT_MS match.
#
#   Order      The joiner dials and writes the first handshake message, then derives the channel
#              key from the code, the advertised salt and the ephemeral key in that message; the
#              provider derives the same key once it has read it.  After the handshake the joiner
#              sends HELLO {v, role: "pair", name, type} and PAIR_ASK, and waits for PAIR_KEY for
#              at least ASK_TIMEOUT, because a person is deciding.  The provider reads
#              HELLO and PAIR_ASK, asks the person in front of it, and on a yes sends PAIR_KEY
#              {psk, port, name, type}.  It sends no other frame, so every other ending is the
#              socket closing.
#   Window     It opens with a fresh code and salt and lasts WINDOW_S from the moment the provider
#              starts accepting.  It ends at that deadline, when the person closes it, or once
#              MAX_TRIES attempts have been counted.  Handing the key over does not end it, because
#              the next device wants the same key.
#   Counted    Only a third handshake message that arrived whole and did not authenticate under
#              the attempt's key, which is a wrong code.  A refusal, an unanswered question, a
#              connection that drops or stalls before that message, and a version or protocol error
#              after it cost nothing, since none of them tests a guess.  Handing the key over sets
#              the count back to zero.
#   Answer     A question not answered within ASK_TIMEOUT is a refusal.  A yes counts only while
#              the window is still open, neither closed nor past its deadline; a yes given later
#              is a refusal, and nothing is sent.
#   Reporting  The provider's screen names each device given the key and, when the window ends
#              without the person closing it, whether the clock ended it or MAX_TRIES wrong codes
#              did.  Attempts that did not end in a key are not shown one by one; an end that keeps
#              a log writes each there with its reason.  The joiner cannot tell a wrong code, a
#              refusal and a closed window apart, since each is a close before PAIR_KEY, and reports
#              them as one.
T_PAIR_ASK, T_PAIR_KEY = 15, 16

# Relay coordination: one copy per LAN.  A file sent to N peers is otherwise uploaded N times, and
# the origin is often the phone, on the link that can least afford it.
#
# **Receivers coordinate; the sender does not.**  The sender states who it offered to, and each
# receiver computes `(OFFER.to ∩ my LAN peers) ∪ {me} ∪ {origin, if on my LAN}` and takes the
# highest-priority member: itself or the origin means WANT as usual, anyone else means RELAY_ASK
# {sha256, size} to that one node and wait.  No topology protocol, no election messages: the
# priority order is total, so every node derives the same answer from the same inputs.
#
# RELAY_OK accepts; RELAY_NO declines with a reason that says whether to come back: `busy`
# (retryable, because the relay is itself waiting for this file, which caps the depth at one hop by
# construction rather than by assumption) or `refused` (final, because it is over its size limit, or
# opted out). On acceptance the relay sends an OFFER when it has the data, and the waiter answers
# with a normal WANT: there is deliberately no READY frame, because OFFER already means "I have this,
# do you want it" and reusing it puts the second half of the transfer on the existing, debugged path.
#
# That OFFER carries `relayed: true`, and only one a relay sends to a device that asked it does.  It
# answers the RELAY_ASK and is never a clip of its own: a waiter still waiting on that relay takes the
# version, the originator and the place in a group from the originator's OFFER, and any other device
# answers HAVE if the file is here and otherwise ignores it.  It is never looked up in the seen-set or
# noted there.
#
# A relay that fails is not a jump back to the origin: the waiter walks *down* its candidate list,
# which it fixed when the OFFER arrived and never recomputes.  Jumping to the origin would throw the
# whole optimisation away at the first failure, because three waiters on a dead relay would send three
# WANTs up the expensive link, which is the exact thing this exists to prevent.  A fixed descending
# walk over a finite totally-ordered list terminates at the origin by construction.
#
# A relay whose own fetch ends without the file says so with RELAY_NO as well: `failed` moves the
# waiter's walk on like any other failure, while `aborted` says the source called the file off,
# and ends the wait with no fallback, because the origin would only serve a superseded file.
T_RELAY_ASK, T_RELAY_OK, T_RELAY_NO = 17, 18, 19
# Peer roster exchange: {peers: [{session, device, name, type, persistent, battery, lan, limit}]}, sent
# after HELLO and again whenever a direct peer connects, disconnects or changes a relay-relevant
# property.
#
# Each node otherwise knows only the peers it has a TCP connection to.  In a chain where A reaches B
# over the internet and B reaches C over the LAN, neither A nor C knows the other exists, so the `to`
# list A builds is {B}, and C, receiving B's re-announcement rather than A's original OFFER, cannot
# make a sound relay decision from it.  The roster gives every node the 2-hop neighbourhood, which is
# what the relay election needed all along.
#
# **One hop, no re-gossip**: a node reports only its own direct peers, never peers it learned from
# others.  That is what makes it loop-free without sequence numbers, bounds the message count at
# |N(v)| per change, and leaves no stale transitive chain to age out.  The frame is a **full
# snapshot** and replaces the receiver's record for that sender entirely, so a dropped frame
# followed by a received one leaves the right state rather than a partial merge.
#
# It is informational and does not create a forwarding plane: A knows C exists, but it cannot send C
# a frame through B.  The roster enriches `to` lists and the status display; it does not route.
T_PEERS = 20
# The handshake rejects anything that is not an exact match, and that is the design rather than
# laziness: a capability list would allow mixed versions at the cost of a capability matrix to
# reason about and to test, and for a tool whose devices all belong to one person the version check
# is the cheaper correctness guarantee. What it buys is that every incompatibility is one refused
# connection with a plain message instead of a feature that silently does the wrong thing.
#
# It changes whenever a peer that does not know of a change would do harm rather than do without.
# Fields with a default can be such a change: without `data_out`, both ends would open data
# connections and every file would move twice; without `bundle`, each member of a group would be
# taken for a clip of its own and replace the one before.  So can a value that both ends compute, as
# the hash of a text is, over its LF-normalised form: a peer using another rule would drop every clip
# with a Windows line ending as corrupt, and only its log would say so.
PROTOCOL_VERSION = 6
FRAME_OVERHEAD = 17        # what a frame's length counts beyond the payload: the type byte and the tag
READ_TIMEOUT = 90          # seconds without any frame before the client is dropped
# An absolute deadline for the whole handshake, in both directions, not a per-read timeout.  A
# per-read timeout is no defence against a caller that sends one byte every 14 seconds: each read
# succeeds, and the worker is held forever.  A pairing handshake spends a key derivation on each
# side inside it, about two seconds on a slow phone, which this leaves ample room for.  Matches
# Connection.HANDSHAKE_TIMEOUT_MS.
HANDSHAKE_TIMEOUT = 15
# A connection that has not finished its handshake gets a much shorter leash than READ_TIMEOUT: a
# peer that has said nothing at all is not a peer yet, and 90 seconds of silence per read is 90
# seconds of a worker held by anyone who can open a socket. The absolute deadline above bounds the
# whole handshake; this bounds each read within it.
HANDSHAKE_READ_TIMEOUT = 10
# Bound into the handshake, so a pairing handshake and a link handshake can never complete against
# each other.  The protocol version is deliberately not part of it: a version mismatch has to get as
# far as HELLO to be reported as one, and in pairing it must not look like a wrong code.
_LINK_PROLOGUE = b'clipsync link'
_PAIR_PROLOGUE = b'clipsync pair'


# ----------------------------------------------------------------------------- HELLO field contract
# The two halves of the declaration, written down so they can be compared against what actually
# arrives. A field one end puts in HELLO and the other simply never reads produces no exception, no
# timeout and no log line on its own; it just silently does nothing, for as long as nobody notices.
#
# Keep these in lockstep with the HELLO that SyncState.hello builds (both the dialling and the
# accepting path) and with read_hello() below. Costs one set lookup per session and catches that
# class of bug at the moment it is introduced rather than the week a file will not transfer.
_HELLO_SENT = frozenset({'v', 'session', 'device', 'name', 'type', 'persistent', 'battery',
                         'clip_ts', 'clip_sha', 'lan', 'port', 'data_out', 'clock', 'max_text', 'max_file',
                         'max_file_local'})
_HELLO_READ = frozenset({'v', 'session', 'device', 'name', 'type', 'persistent', 'battery',
                         'port', 'data_out', 'lan', 'role', 'clip_ts', 'clip_sha', 'sha256',
                         'clock', 'max_text', 'max_file', 'max_file_local'})
# Genuinely optional: a field whose absence is a legitimate state rather than an omission.
_HELLO_OPTIONAL = frozenset({'role', 'sha256', 'clip_sha', 'lan'})

_audited = set()
_audit_lock = threading.Lock()


def audit_hello_sent(hello: dict) -> str:
    """Compare a HELLO this end is about to send against _HELLO_SENT.

    The audit below is only as good as the constants, and a constant kept by hand drifts. Called
    once at start-up with a real HELLO, this is what notices that someone added a field to the
    declaration and not to the contract. Returns "" when they agree, or a description of the
    difference.
    """
    keys = set(hello)
    extra = sorted(keys - _HELLO_SENT)
    missing = sorted((_HELLO_SENT - _HELLO_OPTIONAL) - keys)
    if not extra and not missing:
        return ''
    return '_HELLO_SENT is out of date: sends but undeclared %s; declared but not sent %s' % (
        extra or '[]', missing or '[]')


def _audit_hello(ch: 'SecureChannel', theirs: dict) -> None:
    """One line the first time a peer is seen, naming the fields the two ends disagree about.

    Data and pairing connections are skipped: they carry a deliberately short HELLO, so the whole
    control-connection contract would show up as missing on every stream of every transfer.
    """
    if theirs.get('role') in ('data', 'pair'):
        return
    key = str(theirs.get('session') or id(ch))
    with _audit_lock:
        if key in _audited:
            return
        _audited.add(key)
        if len(_audited) > 64:
            _audited.pop()
    got = set(theirs)
    ignored = sorted(got - _HELLO_READ)
    missing = sorted((_HELLO_READ - _HELLO_OPTIONAL) - got)
    if ignored or missing:
        log.warning('hello audit with %s: peer sent but we ignore %s; we expect but peer omits %s',
                    ch.name, ignored or '[]', missing or '[]')


class AuthError(ConnectionError):
    """
    The third handshake message arrived whole and did not authenticate under any key this end
    accepts from the device that sent it.

    A class of its own because it is the one ending that says something about the peer's secret:
    every other ConnectionError in the handshake (a drop, a timeout, a bad length, a message that
    does not authenticate earlier on) is the network or a stranger, and a pairing provider counts
    only this one towards MAX_TRIES. It stays a ConnectionError so that every caller that treats a
    failed handshake as a lost link still does.
    """


class VersionMismatch(ConnectionError):
    """The peer's HELLO names another protocol version. The handshake held, so its key is right, which
    is why a pairing provider tells this apart from every other ending."""


def _close_socket(sock: socket.socket):
    try:
        sock.close()
    except OSError:
        pass


# How long a goodbye may take, with everything queued before it, until the socket is closed regardless.
# Matches Android's Connection.
_LEAVE_TIMEOUT_S = 2.0
# The pieces a queued frame is written in. A text of many megabytes takes a slow link minutes, so what
# tells a link that is gone from one that is slow is whether a piece has gone out lately.
_PIECE = 32 * 1024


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

    def __init__(self, ch: 'SecureChannel'):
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
                    self._ch.write(typ, build(), self._moved)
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
        _close_socket(self._ch.sock)


class SecureChannel:
    """
    One TCP connection, opened with the Noise handshake and then carrying AEAD frames.

    `initiator` is the end that opened the socket, and it takes the initiator's half of the
    handshake (clipsync.security.noise.Handshake). Exactly one of three ways of keying it is given:

    * `psk`, the initiator of a link: this end's current key, the only one it ever offers.
    * `psks`, the responder of a link: a function of the handshake, called once the initiator's
      identity is known, that returns the keys worth trying for it (clipsync.security.trust).
    * `pair_key`, either end of a pairing: a function of the joiner's ephemeral public key that
      returns the key derived from the code. The joiner calls it once its first message is out, the
      provider once it has read that message, so both derivations run at the same time.

    `static` is this installation's identity key (clipsync.security.identity.identity). After the
    handshake, `remote_static` and `device` name the peer's, as proved, and `matched_secret` is the
    key the handshake used, which is how the caller tells a peer on the current key or the successor
    from one on an old key.

    Each handshake message travels as a 4-byte big-endian length and the message. With empty
    payloads every length is fixed, so a length that is not the expected one is refused before
    anything is read. After the handshake every frame is a 4-byte big-endian length and
    ChaCha20-Poly1305 over the type byte and payload, with a nonce of four zero bytes and a 64-bit
    big-endian counter from 0 per direction and no associated data; the initiator sends with the
    first key Split() gives and the responder with the second.
    """

    def __init__(self, sock: socket.socket, static: bytes, max_frame: int, *, initiator: bool = False,
                 psk: bytes = None, psks=None, pair_key=None):
        self.sock = sock
        self.max_frame = max_frame
        self.initiator = initiator
        self.name = '?'
        self.session = None            # the peer's session, set from HELLO
        self.node_type = '?'
        self.persistent = False
        self.battery = 'medium'
        self.lan = False
        # The peer's *listening* port and whether it can open data connections of its own. Both come
        # from HELLO because neither is observable: an accepted socket's remote port is the peer's
        # ephemeral source port and reaches nothing, and "can you dial out?" is a capability, not a
        # property of the socket. Together they decide which end opens data connections; see
        # drives_transfer().
        self.peer_port = 0
        self.peer_data_out = False
        self.limit = 0                 # file size limit on this link (set after HELLO, see link_limit)
        # The limits the peer keeps for itself, from its HELLO, in bytes.
        self.peer_max_file = 0
        self.peer_max_file_local = 0
        self.peer_max_text = 0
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
        self.clock_offset = 0
        # PONGs received, which is how Links._answers sees the peer reply to its PING.
        self.pongs = 0
        self._ping_waits = False       # a PING is queued and its turn has not come, see ping()
        self._outbox: _Outbox | None = None     # see queue_sends()
        self._write_lock = threading.Lock()
        self.rx_ctr = 0
        self.tx_ctr = 0
        # Set while read_hello waits: a close then is the one a refused key causes, while a data
        # connection, whose first frame is the file, can be closed for reasons of its own.
        self._reading_hello = False
        # Bounds the handshake as a whole, on both ends: until the third message is through, the
        # other end has proved nothing, and an initiator can be held as long as a responder.
        self._deadline = time.monotonic() + HANDSHAKE_TIMEOUT

        # Decided by the channel and never by what the peer later says about itself, so a HELLO on a
        # link cannot claim the pairing exemption from the `device` check in read_hello.
        self.pairing = pair_key is not None
        hs = Handshake(initiator, static, _PAIR_PROLOGUE if pair_key else _LINK_PROLOGUE, psk)
        try:
            if initiator:
                self._send_message(hs.write_message())
                if pair_key:
                    hs.psk = pair_key(hs.e_pub)
                hs.read_message(self._recv_message(MSG2_LEN))
                self._send_message(hs.write_message())
            else:
                hs.read_message(self._recv_message(MSG1_LEN))
                if pair_key:
                    hs.psk = pair_key(hs.remote_ephemeral)
                self._send_message(hs.write_message())
                hs.read_message(self._recv_message(MSG3_LEN), psks)
        except WrongKey as e:
            raise AuthError(str(e)) from None
        self._deadline = None
        self.remote_static = hs.remote_static
        self.device = fingerprint(hs.remote_static)
        self.matched_secret = hs.psk
        i2r, r2i = hs.split()
        self.tx = ChaCha20Poly1305(i2r if initiator else r2i)
        self.rx = ChaCha20Poly1305(r2i if initiator else i2r)

    def _send_message(self, msg: bytes):
        self.sock.sendall(struct.pack('>I', len(msg)) + msg)

    def _recv_message(self, expected: int) -> bytes:
        (length,) = struct.unpack('>I', self._recv_exact(4))
        if length != expected:
            raise ConnectionError('handshake message of %d bytes, expected %d' % (length, expected))
        return self._recv_exact(length)

    def read_hello(self) -> dict:
        """
        The first frame on a connection, and the only one read before anything is trusted.

        Its `device` has to be the fingerprint of the identity key the handshake proved, or a device
        could claim another's place on the trust list just by naming it. A pairing HELLO may leave
        `device` out, because the handshake has already proved it.
        """
        self._reading_hello = True
        try:
            typ, payload = self.recv()
        finally:
            self._reading_hello = False
        if typ != T_HELLO:
            raise ConnectionError('expected HELLO')
        hello = json.loads(payload.decode('utf-8'))
        if hello.get('v') != PROTOCOL_VERSION:
            raise VersionMismatch('protocol version mismatch (peer speaks %s, we speak %d)'
                                  % (hello.get('v'), PROTOCOL_VERSION))
        claimed = hello.get('device')
        if (claimed is not None or not self.pairing) and claimed != self.device:
            raise ConnectionError('HELLO names device %s but the handshake proved %s'
                                  % (claimed, self.device))
        self.name = str(hello.get('name', '?'))
        self.session = hello.get('session')
        self.node_type = str(hello.get('type', '?'))
        self.persistent = bool(hello.get('persistent', False))
        self.battery = str(hello.get('battery', 'medium'))
        self.peer_port = int(hello.get('port', 0) or 0)
        self.peer_data_out = bool(hello.get('data_out', False))
        self.peer_max_file = int(hello.get('max_file', 0) or 0)
        self.peer_max_file_local = int(hello.get('max_file_local', 0) or 0)
        self.peer_max_text = int(hello.get('max_text', 0) or 0)
        if hello.get('clock'):                 # not in the short HELLO of a data or pairing connection
            self.clock_offset = int(hello['clock']) - int(time.time() * 1000)
        _audit_hello(self, hello)
        return hello

    def drives_transfer(self) -> bool:
        """Does this end open the data connections for files on this link?

        Exactly one of the two must: both opening moves every file twice, neither opening leaves a
        WANT unanswered forever. If the peer cannot open them we do, whoever dialled; otherwise the
        node that dialled does, because it has already proved it can reach the other's listening
        port, which is precisely what a data connection needs. Both ends decide from the same two
        facts and therefore agree.

        Mirrors Connection.drivesTransfer(), whose `!inbound` is this end's `initiator`.
        """
        return (not self.peer_data_out) or self.initiator

    def _recv_exact(self, n: int) -> bytes:
        buf = bytearray()
        while len(buf) < n:
            # Checked per read, and only during the handshake: the socket's own timeout bounds each
            # individual read, and this bounds the sum of them. A slow trickle satisfies every
            # per-read timeout and would otherwise hold a worker for as long as it cared to.
            if self._deadline is not None and time.monotonic() > self._deadline:
                raise ConnectionError('handshake did not finish within %d s' % HANDSHAKE_TIMEOUT)
            try:
                chunk = self.sock.recv(min(n - len(buf), 256 * 1024))
            except (ConnectionResetError, ConnectionAbortedError):
                chunk = b''            # a close with our frame still unread arrives as a reset
            if not chunk:
                # A responder that refuses our key has nothing to say to us: it closes once the third
                # handshake message is in, and we find out at the first read after it. A peer that
                # closes for any other reason says why in a BYE, or has already answered our HELLO.
                if self.initiator and self._reading_hello and self.rx_ctr == 0:
                    raise ConnectionError('closed during the handshake (the peer may hold another key)')
                raise ConnectionError('peer closed')
            buf += chunk
        return bytes(buf)

    @staticmethod
    def _nonce(ctr: int) -> bytes:
        return b'\x00\x00\x00\x00' + struct.pack('>Q', ctr)

    def recv(self):
        (length,) = struct.unpack('>I', self._recv_exact(4))
        # The floor is the 16-byte tag plus the type byte: a shorter frame could at best decrypt to
        # an empty plaintext, which has no type to dispatch on.
        if length < FRAME_OVERHEAD or length > self.max_frame:
            raise ConnectionError(f'bad frame length ({length} bytes, cap {self.max_frame})')
        ct = self._recv_exact(length)
        try:
            pt = self.rx.decrypt(self._nonce(self.rx_ctr), ct, None)
        except InvalidTag:
            # Named explicitly rather than left to propagate, because `InvalidTag`'s str() is the
            # empty string: letting it escape unhandled would produce a log line that ends in
            # "dropped: " with no reason attached. The handshake has already settled the key, so
            # this is the stream out of step, a bug here rather than a misconfiguration.
            raise ConnectionError(
                'frame %d did not authenticate (stream out of step)' % self.rx_ctr) from None
        self.rx_ctr += 1
        return pt[0], pt[1:]

    def send(self, typ: int, payload: bytes = b'', failed=None):
        """
        Send one frame. On a registered link it is queued, so this neither blocks nor raises, and
        `failed`, if given, is called when the frame turns out not to go out (see _Outbox). On any other
        channel it is written here and now, and what goes wrong is raised.
        """
        self._submit(typ, lambda: payload, failed)

    def send_json(self, typ: int, obj, failed=None):
        """`send` with a JSON payload. `obj` may be a function that returns it, called when the frame's
        turn has come, for what has to be as true as possible when it leaves."""
        self._submit(typ, lambda: json.dumps(obj() if callable(obj) else obj, ensure_ascii=False).encode('utf-8'),
                     failed)

    def _submit(self, typ: int, build, failed):
        if self._outbox is None:
            self.write(typ, build())
        else:
            self._outbox.put(typ, build, failed)

    def write(self, typ: int, payload: bytes, moved=None):
        """
        Encrypt one frame and put it on the wire, for `send` and the _Outbox only. `moved` is called after
        every piece of it. The lock keeps the nonce counter and the order on the wire together.
        """
        with self._write_lock:
            ct = self.tx.encrypt(self._nonce(self.tx_ctr), bytes([typ]) + payload, None)
            self.tx_ctr += 1
            frame = memoryview(struct.pack('>I', len(ct)) + ct)
            if moved is None:
                self.sock.sendall(frame)
                return
            for at in range(0, len(frame), _PIECE):
                self.sock.sendall(frame[at:at + _PIECE])
                moved()

    def queue_sends(self):
        """From here on every frame goes through an _Outbox. Links does this as it registers the link,
        before anybody else can reach it, so that nothing that sends to a peer has to choose."""
        if self._outbox is None:
            self._outbox = _Outbox(self)

    def stuck(self, seconds: float) -> bool:
        """Has the frame on its way out made no progress for this long?"""
        return self._outbox is not None and self._outbox.stuck(seconds)

    def ping(self):
        """Send a PING, unless one is still waiting for its turn."""
        if self._ping_waits:
            return
        self._ping_waits = True

        def now():
            self._ping_waits = False
            return {'t1': int(time.time() * 1000)}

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
        self.queue_sends()
        self._outbox.leave(reason)

    @property
    def leaving(self) -> bool:
        """Has this end said goodbye? What the peer still sends is then of no use."""
        return self._outbox is not None and self._outbox.leaving

    def close(self):
        """Close at once, unless a goodbye is on its way out, which closes the socket by itself."""
        if self._outbox is None:
            _close_socket(self.sock)
        elif not self._outbox.leaving:
            self._outbox.end()

    def wait_closed(self, timeout: float):
        """Wait for a goodbye to be out, or given up."""
        if self._outbox is not None:
            self._outbox.over.wait(timeout)
