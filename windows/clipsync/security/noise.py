"""
ClipSync - X25519 and the Noise_XXpsk3_25519_ChaChaPoly_SHA256 handshake.

Every connection starts with this handshake (https://noiseprotocol.org/noise.html, revision 34):

    -> e
    <- e, ee, s, es
    -> s, se, psk

Both ends prove a long-term identity key (`s`), the ephemeral exchange (`ee`) gives forward secrecy,
and the shared key comes in last (`psk` in the third message). That order is what lets a responder
choose which keys to try after it has learned who is asking: an old key from the ring is tried only
for an identity that already connected with it.

X25519 comes from the OpenSSL that ships with Python, through ctypes, as the AEAD in
clipsync.security.aead does. Noise.kt on the Android side mirrors this module message for message,
and this one is checked against the Noise test vectors by build/tools/noise_vectors.py.
"""
import ctypes
import hashlib
import hmac
import os

import _hashlib

from clipsync.security.aead import ChaCha20Poly1305, InvalidTag

_PROTOCOL_NAME = b'Noise_XXpsk3_25519_ChaChaPoly_SHA256'
_DH_LEN = 32
_HASH_LEN = 32
_TAG_LEN = 16
# The three handshake messages' lengths with empty payloads: e; e, s and tag, payload tag; s and tag,
# payload tag. A reader checks these before anything else, so a stranger's length prefix decides
# nothing.
MSG1_LEN = _DH_LEN + _TAG_LEN
MSG2_LEN = _DH_LEN + _DH_LEN + _TAG_LEN + _TAG_LEN
MSG3_LEN = _DH_LEN + _TAG_LEN + _TAG_LEN

_NID_X25519 = 1034


def _load():
    lib = ctypes.CDLL(os.path.join(os.path.dirname(os.path.realpath(_hashlib.__file__)), 'libcrypto-3.dll'))
    p, i, sz = ctypes.c_void_p, ctypes.c_int, ctypes.c_size_t
    for name, res, args in (
            ('EVP_PKEY_new_raw_private_key', p, [i, p, ctypes.c_char_p, sz]),
            ('EVP_PKEY_new_raw_public_key', p, [i, p, ctypes.c_char_p, sz]),
            ('EVP_PKEY_get_raw_public_key', i, [p, ctypes.c_char_p, ctypes.POINTER(sz)]),
            ('EVP_PKEY_free', None, [p]),
            ('EVP_PKEY_CTX_new', p, [p, p]),
            ('EVP_PKEY_CTX_free', None, [p]),
            ('EVP_PKEY_derive_init', i, [p]),
            ('EVP_PKEY_derive_set_peer', i, [p, p]),
            ('EVP_PKEY_derive', i, [p, ctypes.c_char_p, ctypes.POINTER(sz)])):
        fn = getattr(lib, name)
        fn.restype, fn.argtypes = res, args
    return lib


_lib = _load()


def _generate_private() -> bytes:
    """32 random bytes; X25519 clamps them itself, so any 32 bytes are a valid private key."""
    return os.urandom(_DH_LEN)


def public_key(private: bytes) -> bytes:
    pkey = _lib.EVP_PKEY_new_raw_private_key(_NID_X25519, None, bytes(private), len(private))
    if not pkey:
        raise ValueError('not an X25519 private key')
    try:
        out = ctypes.create_string_buffer(_DH_LEN)
        n = ctypes.c_size_t(_DH_LEN)
        if _lib.EVP_PKEY_get_raw_public_key(pkey, out, ctypes.byref(n)) != 1 or n.value != _DH_LEN:
            raise ValueError('X25519 public key derivation failed')
        return out.raw
    finally:
        _lib.EVP_PKEY_free(pkey)


def dh(private: bytes, public: bytes) -> bytes:
    """
    X25519(private, public). Raises ValueError for a public key whose result is all zeros (a small
    order point), which OpenSSL refuses; the handshake treats that as a failed handshake.
    """
    if len(public) != _DH_LEN:
        raise ValueError('an X25519 public key is 32 bytes')
    mine = _lib.EVP_PKEY_new_raw_private_key(_NID_X25519, None, bytes(private), len(private))
    theirs = _lib.EVP_PKEY_new_raw_public_key(_NID_X25519, None, bytes(public), len(public))
    ctx = _lib.EVP_PKEY_CTX_new(mine, None) if mine else None
    try:
        if not (mine and theirs and ctx):
            raise ValueError('bad X25519 key')
        out = ctypes.create_string_buffer(_DH_LEN)
        n = ctypes.c_size_t(_DH_LEN)
        if (_lib.EVP_PKEY_derive_init(ctx) != 1 or _lib.EVP_PKEY_derive_set_peer(ctx, theirs) != 1
                or _lib.EVP_PKEY_derive(ctx, out, ctypes.byref(n)) != 1 or n.value != _DH_LEN):
            raise ValueError('X25519 failed')
        return out.raw
    finally:
        if ctx:
            _lib.EVP_PKEY_CTX_free(ctx)
        if theirs:
            _lib.EVP_PKEY_free(theirs)
        if mine:
            _lib.EVP_PKEY_free(mine)


def fingerprint(public: bytes) -> str:
    """A `device`: the first 16 bytes of SHA-256 over the identity public key, as 32 hex digits."""
    return hashlib.sha256(public).digest()[:16].hex()


def _hkdf(ck: bytes, ikm: bytes, n: int):
    temp = hmac.new(ck, ikm, hashlib.sha256).digest()
    out, prev = [], b''
    for i in range(1, n + 1):
        prev = hmac.new(temp, prev + bytes([i]), hashlib.sha256).digest()
        out.append(prev)
    return out


class _HandshakeFailed(ConnectionError):
    """A handshake message did not authenticate, or was malformed."""


class WrongKey(_HandshakeFailed):
    """
    The third message's payload did not authenticate under any key the responder tried: the
    initiator holds a key this end does not accept for it.
    """


class _Symmetric:
    """The Noise SymmetricState with its CipherState folded in."""

    def __init__(self, prologue: bytes):
        self.h = hashlib.sha256(_PROTOCOL_NAME).digest() if len(_PROTOCOL_NAME) > _HASH_LEN \
            else _PROTOCOL_NAME.ljust(_HASH_LEN, b'\x00')
        self.ck = self.h
        self.k = None
        self.n = 0
        self.mix_hash(prologue)

    def copy(self) -> '_Symmetric':
        c = _Symmetric.__new__(_Symmetric)
        c.h, c.ck, c.k, c.n = self.h, self.ck, self.k, self.n
        return c

    def mix_hash(self, data: bytes):
        self.h = hashlib.sha256(self.h + data).digest()

    def mix_key(self, ikm: bytes):
        self.ck, k = _hkdf(self.ck, ikm, 2)
        self.k, self.n = k, 0

    def mix_key_and_hash(self, ikm: bytes):
        self.ck, th, k = _hkdf(self.ck, ikm, 3)
        self.mix_hash(th)
        self.k, self.n = k, 0

    @staticmethod
    def nonce(n: int) -> bytes:
        return b'\x00\x00\x00\x00' + n.to_bytes(8, 'little')

    def encrypt_and_hash(self, pt: bytes) -> bytes:
        if self.k is None:
            ct = pt
        else:
            ct = ChaCha20Poly1305(self.k).encrypt(self.nonce(self.n), pt, self.h)
            self.n += 1
        self.mix_hash(ct)
        return ct

    def decrypt_and_hash(self, ct: bytes) -> bytes:
        if self.k is None:
            pt = ct
        else:
            pt = ChaCha20Poly1305(self.k).decrypt(self.nonce(self.n), ct, self.h)   # InvalidTag
            self.n += 1
        self.mix_hash(ct)
        return pt

    def split(self):
        k1, k2 = _hkdf(self.ck, b'', 2)
        return k1, k2


class Handshake:
    """
    One side of one XXpsk3 handshake.

    The initiator calls write_message, read_message, write_message; the responder the other way
    round. The responder may leave `psk` out and pass `psks` to its last read_message instead: a
    function of the handshake (whose `remote_static` and `remote_ephemeral` are known by then) that
    returns the keys worth trying, in order. The first under which the payload authenticates wins
    and is kept in `psk`.

    :param ephemeral: a fixed ephemeral private key, for the test vectors only
    """

    def __init__(self, initiator: bool, static: bytes, prologue: bytes, psk: bytes = None,
                 ephemeral: bytes = None):
        self.initiator = initiator
        self.s = static
        self.s_pub = public_key(static)
        self.e = ephemeral
        self.e_pub = None
        self.psk = psk
        self.remote_static = None
        self.remote_ephemeral = None
        self.sym = _Symmetric(prologue)
        self.step = 0

    # -- tokens --
    def _write_e(self, out: bytearray):
        if self.e is None:
            self.e = _generate_private()
        self.e_pub = public_key(self.e)
        out += self.e_pub
        self.sym.mix_hash(self.e_pub)
        self.sym.mix_key(self.e_pub)              # psk handshakes mix e into the key as well

    def _read_e(self, msg: bytes, pos: int) -> int:
        self.remote_ephemeral = msg[pos:pos + _DH_LEN]
        self.sym.mix_hash(self.remote_ephemeral)
        self.sym.mix_key(self.remote_ephemeral)
        return pos + _DH_LEN

    def _read_s(self, msg: bytes, pos: int) -> int:
        n = _DH_LEN + (_TAG_LEN if self.sym.k is not None else 0)
        try:
            self.remote_static = self.sym.decrypt_and_hash(msg[pos:pos + n])
        except InvalidTag:
            raise _HandshakeFailed('the peer\'s identity did not authenticate') from None
        return pos + n

    def _dh(self, mine: bytes, theirs: bytes):
        try:
            self.sym.mix_key(dh(mine, theirs))
        except ValueError as e:
            raise _HandshakeFailed(str(e)) from None

    # -- messages --
    def write_message(self, payload: bytes = b'') -> bytes:
        out = bytearray()
        if self.initiator and self.step == 0:
            self._write_e(out)
        elif not self.initiator and self.step == 1:
            self._write_e(out)
            self._dh(self.e, self.remote_ephemeral)                       # ee
            out += self.sym.encrypt_and_hash(self.s_pub)                  # s
            self._dh(self.s, self.remote_ephemeral)                       # es
        elif self.initiator and self.step == 2:
            out += self.sym.encrypt_and_hash(self.s_pub)                  # s
            self._dh(self.s, self.remote_ephemeral)                       # se
            if self.psk is None:
                raise ValueError('the initiator needs its key before the third message')
            self.sym.mix_key_and_hash(self.psk)                           # psk
        else:
            raise RuntimeError('write_message out of turn')
        out += self.sym.encrypt_and_hash(payload)
        self.step += 1
        return bytes(out)

    def read_message(self, msg: bytes, psks=None) -> bytes:
        msg = bytes(msg)
        if not self.initiator and self.step == 0:
            if len(msg) < _DH_LEN:
                raise _HandshakeFailed('short first message')
            pos = self._read_e(msg, 0)
        elif self.initiator and self.step == 1:
            if len(msg) < _DH_LEN + _DH_LEN + _TAG_LEN:
                raise _HandshakeFailed('short second message')
            pos = self._read_e(msg, 0)
            self._dh(self.e, self.remote_ephemeral)                       # ee
            pos = self._read_s(msg, pos)                                  # s
            self._dh(self.e, self.remote_static)                          # es
        elif not self.initiator and self.step == 2:
            if len(msg) < _DH_LEN + _TAG_LEN:
                raise _HandshakeFailed('short third message')
            pos = self._read_s(msg, 0)                                    # s
            self._dh(self.e, self.remote_static)                          # se
            candidates = [self.psk] if self.psk is not None else list(psks(self) if psks else [])
            body = msg[pos:]
            for psk in candidates:                                        # psk
                trial = self.sym.copy()
                trial.mix_key_and_hash(psk)
                try:
                    payload = trial.decrypt_and_hash(body)
                except InvalidTag:
                    continue
                self.sym, self.psk = trial, psk
                self.step += 1
                return payload
            raise WrongKey('the peer holds a key this end does not accept from it')
        else:
            raise RuntimeError('read_message out of turn')
        try:
            payload = self.sym.decrypt_and_hash(msg[pos:])
        except InvalidTag:
            raise _HandshakeFailed('handshake message %d did not authenticate' % (self.step + 1)) from None
        self.step += 1
        return payload

    @property
    def done(self) -> bool:
        return self.step == 3

    @property
    def handshake_hash(self) -> bytes:
        return self.sym.h

    def split(self):
        """(initiator-to-responder key, responder-to-initiator key), once the third message is
        through."""
        if not self.done:
            raise RuntimeError('handshake not finished')
        return self.sym.split()
