"""
ClipSync - this PC's identity on the network: a session, a device id, a type, and what it can
promise about staying connected.

**Two names, for two different questions.**

The *session* is a random UUID generated once per process and never stored, declared in HELLO as
`session`. It is the key for link dedup, the recipient list in an OFFER, the priority tie-break and
the self-connection guard, and it is shown as its first 8 characters in logs beside the friendly
name. Every one of those uses compares sessions that arrived in a HELLO on a connection that is open
right now; nothing compares a session against one from last week.

The *device id* is the fingerprint of this installation's identity key (clipsync_noise.fingerprint),
declared in HELLO as `id`. It is what the trust list records and what a person can be shown, and it
cannot be claimed without the private key: every handshake proves the key, and a HELLO whose `id`
is not the fingerprint of the key its handshake proved is refused.

They are kept apart on purpose. A stored value used as a session would need atomic writes, an
installer that knows not to touch it, and would invite a collision: a copied or hand-edited file
makes two nodes share it, and two nodes sharing a session break dedup and relay selection in ways
that are very hard to trace back to their cause. Moving the data folder to a new PC copies the
identity key, which is harmless for a device id (the trust list then knows the new PC by the old
one's name) and would be exactly that collision for a session. A fresh UUID per start cannot
collide at all.

The accepted cost of a per-process session is narrow and worth stating: after an *unclean* restart,
a peer that has not yet noticed the old TCP connection is dead sees the returning node as a new one,
so for up to one read timeout (90 s) it holds a live link and a stale one and cannot collapse them by
session. That is bounded, self-healing, needs a crash to happen at all (a clean restart closes its
connections on the way out), and costs duplicate delivery rather than lost delivery.

Log continuity is handled separately: each side logs its own session in its first line, so every
later `client <session> connected` has a run to belong to. Host names are neither name: they are
neither unique (two `DESKTOP-XXXX` on one LAN is normal) nor stable (the user can rename at any
time).
"""
import logging
import os
import socket
import threading
import uuid

import clipsync_config
from clipsync_noise import fingerprint, generate_private, public_key

log = logging.getLogger("clipsync")

# Generated at import, which is once per process. Not lazily: a session that appears at first use is
# one whose value depends on when something first asked, and the log line at startup should be able
# to name it.
SESSION_ID = str(uuid.uuid4())

_identity = None
_identity_lock = threading.Lock()


def session_id() -> str:
    return SESSION_ID


def short_id(value: str) -> str:
    """The first 8 characters, which is what logs and the peer list show beside the friendly name."""
    return (value or "?")[:8]


def node_name() -> str:
    return socket.gethostname().split(".")[0]


def identity() -> bytes:
    """
    This installation's X25519 private key, from clipsync_config.IDENTITY_PATH, made on first need.

    Read once per process and kept. A file that is there but does not hold 64 hex digits is replaced
    by a new key, with a warning: the device then looks new to its peers' trust lists, which costs at
    most a pairing for a device that comes back on an old key, while refusing to start would cost
    everything.

    The path is read when this is called rather than at import, so a test can point each node at a
    file of its own.
    """
    global _identity
    with _identity_lock:
        if _identity is None:
            _identity = _load_identity(clipsync_config.IDENTITY_PATH)
        return _identity


def _read_identity(path: str):
    """The key in the file, None when there is no file, or b"" when there is one without a key."""
    try:
        with open(path, encoding="ascii") as f:
            key = bytes.fromhex(f.read().strip())
    except FileNotFoundError:
        return None
    except ValueError as e:
        # Only a file that cannot be a key is replaced. Any other OSError (a denied read, a locked
        # file) goes up: replacing a key that is there but unreadable would silently give this
        # device a new id.
        log.warning("identity: %s does not hold a key (%s); making a new identity key", path, e)
        return b""
    if len(key) != 32:
        log.warning("identity: %s does not hold a key; making a new identity key", path)
        return b""
    return key


def _load_identity(path: str) -> bytes:
    found = _read_identity(path)
    if found:
        return found
    key = generate_private()
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = "%s.%d.tmp" % (path, os.getpid())
    # Created empty and locked down before the key goes in, so the key never sits under the
    # folder's inherited ACL; NTFS then moves the file's ACL with it unchanged.
    open(tmp, "w").close()
    problem = clipsync_config.lock_down(tmp, [clipsync_config.current_account()])
    if problem:
        log.warning("identity: could not restrict who can read %s: %s", path, problem)
    with open(tmp, "w", encoding="ascii") as f:
        f.write(key.hex() + "\n")
    if found is not None:
        os.replace(tmp, path)
        return key
    # The settings window and the service can both get here on a first start, and the two must not
    # end up holding different keys: os.rename refuses to replace a file, so the first one in wins
    # and the other takes its key.
    try:
        os.rename(tmp, path)
        return key
    except FileExistsError:
        os.remove(tmp)
    return _read_identity(path) or key


def device_id() -> str:
    """This installation's device id: the fingerprint of its identity public key."""
    return fingerprint(public_key(identity()))


def declaration(cfg=None) -> dict:
    """
    The fields a node puts in HELLO beside `v`.

    Between them they are everything the other end cannot work out for itself: `session` (which run
    of which node this is), `id` (which device, as the handshake proved), `device` (what to call it),
    `type` and `persistent` (where it sits in the relay priority order), `battery` (its power
    source, which is passed on in rosters but ranks nothing), `port` and `data_out` (how to move a
    file's bytes to it), and the two file limits.

    `persistent` is a declaration of capability, not an inference from type, and a PC on mains
    power that is running this service can always hold a connection while idle, so it would simply
    be true here. It is the Android side where the distinction earns its keep: a non-rooted phone on
    charge still gets frozen, and electing it as the LAN's relay elects a node that silently stops
    relaying.

    `relay_opt_out` is the one thing that makes it false on a PC, and this is the first of its two
    layers. The switch means "do not be the LAN's relay", and the relay is not elected by any
    message: every node derives it as the highest-priority member of the candidate set, and
    `persistent` is the first component of that order. Declaring false is therefore what takes this
    node out of everyone *else's* election, before anyone asks. The second layer, which is refusing a
    RELAY_ASK that reaches us anyway, is in SyncState.on_relay_ask, and both are needed: the
    declaration only reaches peers that handshake after the switch was set, while the refusal
    catches the rest.

    `data_out` is the other capability, and it is why this is a declaration rather than something
    either end infers.  A file's bytes move over separate data connections, and exactly one of the
    two nodes must open them: both opening means the file is transferred twice, while neither opening
    means it is not transferred at all.  This PC opens them as well as accepting them, so it says true, and
    the rule is the symmetric one: **the node that dialled opens them**, which both ends work out
    from the same two facts (see SecureChannel.drives_transfer).  Getting this field wrong between
    two PCs, with both saying false, is not merely inefficient: neither end would open anything, so
    every WANT would go unanswered and the transfer would simply hang.

    `port` is where this node listens, which an accepted connection cannot work out for itself:
    the source port it sees is ephemeral and reaches nothing.
    """
    return {
        "session": SESSION_ID,
        "id": device_id(),
        # `device` and not a new `name`: the friendly name already has a field, and two fields
        # meaning one thing is how they end up disagreeing.
        "device": node_name(),
        "type": "pc",
        "persistent": not (cfg is not None and cfg.relay_opt_out),
        "battery": "mains",
        "data_out": True,
        **({"port": cfg.port} if cfg is not None else {}),
        # The two file limits this node keeps, so each end of a link can take the smaller of the two
        # for it and a sender never offers what the receiver would only refuse.
        **({"max_file": cfg.max_file_bytes, "max_file_local": cfg.max_file_bytes_local}
           if cfg is not None else {}),
    }
