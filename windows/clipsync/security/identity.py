"""
ClipSync - this PC's identity on the network: a device, a type, and what it can promise about staying
connected.

The *device* is the fingerprint of an identity key (clipsync.security.noise.fingerprint). It is the
one name a node goes by: links are told apart by it, OFFERs and rosters name it, it breaks ties, the
trust list records it, it is how a connection that leads back here is recognised, and logs show its
first 8 characters beside the friendly name. It cannot be claimed without the private key, because
every handshake proves that key, and a HELLO whose `device` is another one is refused.

**The key is derived on each start and stored nowhere.** It is made of two parts:

* a random seed, kept in a file, which nobody else knows;
* the id of this PC (clipsync.security.machine), which no other PC has.

So this PC has the same `device` on every start, while a data folder copied to another PC, settings
and seed included, gives that one a `device` of its own. A stored key would be copied along, and two
PCs with one `device` take each other for themselves. The id of the PC alone would not do either,
because every program here can read it, and a key anybody can work out proves nothing.

A host name is neither unique (two `DESKTOP-XXXX` on one LAN is normal) nor stable (the user can
rename at any time), so it is only ever a label.
"""
import hashlib
import logging
import os
import socket
import threading

from clipsync.config import paths
from clipsync.config.private_file import write_private
from clipsync.config.schedule import now_ms
from clipsync.security.machine import machine_id
from clipsync.security.noise import fingerprint, public_key

log = logging.getLogger('clipsync')

_SEED_LEN = 32

_identity = _device = None
_identity_lock = threading.Lock()


def short_id(value: str) -> str:
    """The first 8 characters, which is what logs and the peer list show beside the friendly name."""
    return (value or '?')[:8]


def node_name() -> str:
    return socket.gethostname().split('.')[0]


def _read_seed(path: str):
    """The seed in the file, None when there is no file, or b"" when there is one without a seed."""
    try:
        with open(path, encoding='utf-8') as f:
            seed = bytes.fromhex(f.read().strip())
    except FileNotFoundError:
        return None
    except ValueError as e:
        # Only a file that cannot be a seed is replaced. Any other OSError (a denied read, a locked
        # file) goes up: replacing a seed that is there but unreadable would silently give this
        # PC a new `device`.
        log.warning('identity: %s does not hold a seed (%s); making a new one', path, e)
        return b''
    if len(seed) != _SEED_LEN:
        log.warning('identity: %s does not hold a seed; making a new one', path)
        return b''
    return seed


def _load_seed(path: str) -> bytes:
    found = _read_seed(path)
    if found:
        return found
    seed = os.urandom(_SEED_LEN)
    try:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        # The settings window and the service can both get here on a first start, and the two must not
        # end up holding different seeds: with `replace` off the first one in wins and the other takes
        # its seed. Only a file that holds none is written over.
        problem = write_private(path, seed.hex() + '\n', replace=found is not None)
    except FileExistsError:
        return _read_seed(path) or seed
    except OSError as e:
        # In a folder this account cannot write to. A `device` for this run costs less than no sync at all.
        log.warning('identity: cannot keep a seed in %s, so this PC looks new on each start: %s', path, e)
        return seed
    if problem:
        log.warning('identity: could not restrict who can read %s: %s', path, problem)
    return seed


def identity() -> bytes:
    """
    This PC's X25519 private key, derived from the seed in clipsync.config.paths.IDENTITY_PATH, which is
    made on first need, and from the id of this PC.

    Worked out once per process and kept. A file that is there but does not hold 64 hex digits is
    replaced by a new seed, with a warning: the device then looks new to its peers' trust lists, which
    costs at most a pairing for a device that comes back on an old key, while refusing to start would
    cost everything.

    The path is read when this is called rather than at import, so a test can point each node at a
    file of its own.
    """
    global _identity, _device
    with _identity_lock:
        if _identity is None:
            seed = _load_seed(paths.IDENTITY_PATH)
            key = hashlib.sha256(b'clipsync identity key' + seed + machine_id().encode('utf-8')).digest()
            _device = fingerprint(public_key(key))
            _identity = key
        return _identity


def device() -> str:
    """This PC's `device`: the fingerprint of its identity public key."""
    identity()
    return _device


def declaration(cfg) -> dict:
    """
    The fields a node puts in HELLO beside `v`.

    Between them they are everything the other end cannot work out for itself: `device` (who this is,
    as the handshake proved), `name` (what to call it), `type` and `persistent` (where it sits in the
    relay priority order), `battery` (its power source, which is passed on in rosters but ranks
    nothing), `port` and `data_out` (how to move a file's bytes to it), `clock` (its wall clock at this
    moment, by which the receiver reads this node's clip versions in its own clock from the first one
    on), and the limits it keeps.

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
    RELAY_ASK that reaches us anyway, is in RelayServing.on_ask, and both are needed: the
    declaration only reaches peers that handshake after the switch was set, while the refusal
    catches the rest.

    `data_out` is the other capability, and it is why this is a declaration rather than something
    either end infers.  A file's bytes move over separate data connections, and exactly one of the
    two nodes must open them: both opening means the file is transferred twice, while neither opening
    means it is not transferred at all.  This PC opens them as well as accepting them, so it says
    true, and the rule is the symmetric one: **the node that dialled opens them**, which both ends
    work out from the same two facts (see LinkConnection.drives_transfer).  Getting this field wrong
    between two PCs, with both saying false, is not merely inefficient: neither end would open
    anything, so every WANT would go unanswered and the transfer would simply hang.

    `port` is where this node listens, which an accepted connection cannot work out for itself:
    the source port it sees is ephemeral and reaches nothing.
    """
    return {
        'device': device(),
        'name': node_name(),
        'type': 'pc',
        'persistent': not cfg.relay_opt_out,
        'battery': 'mains',
        'data_out': True,
        'port': cfg.port,
        'clock': now_ms(),
        # The limits this node keeps. Each end of a link takes the smaller of the two limits on files for
        # it, and a sender keeps a text to itself that is over the receiver's, so nothing is sent
        # that the receiver would only refuse.
        'max_file': cfg.max_file_bytes,
        'max_file_local': cfg.max_file_bytes_local,
        'max_files': cfg.max_files,
        'max_text': cfg.max_bytes,
    }
