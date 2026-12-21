"""
ClipSync - ChaCha20-Poly1305 (RFC 8439) through the OpenSSL that ships with Python.

Python's own hashlib is built on OpenSSL, so every Python on Windows carries libcrypto-3.dll beside
_hashlib.pyd, and the packaged build carries it too. The same library implements the AEAD this
protocol uses, so calling it through ctypes gives the cipher without a second copy of OpenSSL, which
is what the 'cryptography' package would bring along.

The class mirrors the part of cryptography's ChaCha20Poly1305 that the protocol uses: a 32-byte key,
a 12-byte nonce, the 16-byte tag appended to the ciphertext, and InvalidTag on a failed check.
Free of side effects beyond loading the library, because the settings window imports it
through clipsync.network.pairing.
"""
import ctypes
import os

import _hashlib

_KEY_SIZE = 32
_NONCE_SIZE = 12
_TAG_SIZE = 16

_EVP_CTRL_AEAD_GET_TAG = 0x10
_EVP_CTRL_AEAD_SET_TAG = 0x11


class InvalidTag(Exception):
    """The ciphertext or its associated data does not match the tag, or the key is wrong."""


def _load():
    # _hashlib has already loaded this exact file into the process; naming it by full path means the
    # cipher comes from the same OpenSSL build and never from another libcrypto-3.dll on PATH.
    lib = ctypes.CDLL(os.path.join(os.path.dirname(os.path.realpath(_hashlib.__file__)), 'libcrypto-3.dll'))
    p, i = ctypes.c_void_p, ctypes.c_int
    for name, res, args in (
            ('EVP_chacha20_poly1305', p, []),
            ('EVP_CIPHER_CTX_new', p, []),
            ('EVP_CIPHER_CTX_free', None, [p]),
            ('EVP_CipherInit_ex', i, [p, p, p, ctypes.c_char_p, ctypes.c_char_p, i]),
            ('EVP_CipherUpdate', i, [p, p, ctypes.POINTER(i), ctypes.c_char_p, i]),
            ('EVP_CipherFinal_ex', i, [p, p, ctypes.POINTER(i)]),
            ('EVP_CIPHER_CTX_ctrl', i, [p, i, i, p])):
        fn = getattr(lib, name)
        fn.restype, fn.argtypes = res, args
    return lib


_lib = _load()
_CIPHER = _lib.EVP_chacha20_poly1305()


class ChaCha20Poly1305:
    """One key. A fresh OpenSSL context per call, so one instance is safe to share across threads."""

    def __init__(self, key: bytes):
        key = bytes(key)
        if len(key) != _KEY_SIZE:
            raise ValueError('ChaCha20Poly1305 key must be 32 bytes')
        self._key = key

    def encrypt(self, nonce: bytes, data: bytes, associated_data=None) -> bytes:
        """data encrypted, followed by its 16-byte tag."""
        ctx = self._start(nonce, 1, associated_data)
        try:
            body = self._update(ctx, bytes(data))
            if not self._final(ctx):
                raise RuntimeError('OpenSSL could not finish the encryption')
            tag = ctypes.create_string_buffer(_TAG_SIZE)
            if _lib.EVP_CIPHER_CTX_ctrl(ctx, _EVP_CTRL_AEAD_GET_TAG, _TAG_SIZE, tag) != 1:
                raise RuntimeError('OpenSSL could not produce the tag')
            return body + tag.raw
        finally:
            _lib.EVP_CIPHER_CTX_free(ctx)

    def decrypt(self, nonce: bytes, data: bytes, associated_data=None) -> bytes:
        """The plaintext of ciphertext-plus-tag, or InvalidTag if any of it was altered."""
        data = bytes(data)
        if len(data) < _TAG_SIZE:
            raise InvalidTag()
        body, tag = data[:-_TAG_SIZE], data[-_TAG_SIZE:]
        ctx = self._start(nonce, 0, associated_data)
        try:
            plain = self._update(ctx, body)
            if _lib.EVP_CIPHER_CTX_ctrl(ctx, _EVP_CTRL_AEAD_SET_TAG, _TAG_SIZE, tag) != 1:
                raise RuntimeError('OpenSSL refused the tag')
            if not self._final(ctx):
                raise InvalidTag()
            return plain
        finally:
            _lib.EVP_CIPHER_CTX_free(ctx)

    def _start(self, nonce, encrypting: int, associated_data):
        nonce = bytes(nonce)
        if len(nonce) != _NONCE_SIZE:
            raise ValueError('ChaCha20Poly1305 nonce must be 12 bytes')
        ctx = _lib.EVP_CIPHER_CTX_new()
        if not ctx:
            raise MemoryError('OpenSSL could not allocate a cipher context')
        if _lib.EVP_CipherInit_ex(ctx, _CIPHER, None, self._key, nonce, encrypting) != 1:
            _lib.EVP_CIPHER_CTX_free(ctx)
            raise RuntimeError('OpenSSL could not start ChaCha20-Poly1305')
        if associated_data:
            # A NULL output buffer is how OpenSSL's AEAD interface takes associated data.
            n = ctypes.c_int()
            aad = bytes(associated_data)
            if _lib.EVP_CipherUpdate(ctx, None, ctypes.byref(n), aad, len(aad)) != 1:
                _lib.EVP_CIPHER_CTX_free(ctx)
                raise RuntimeError('OpenSSL rejected the associated data')
        return ctx

    @staticmethod
    def _update(ctx, data: bytes) -> bytes:
        out = ctypes.create_string_buffer(len(data) or 1)
        n = ctypes.c_int()
        if _lib.EVP_CipherUpdate(ctx, out, ctypes.byref(n), data, len(data)) != 1:
            raise RuntimeError('OpenSSL failed while processing data')
        return out.raw[:n.value]

    @staticmethod
    def _final(ctx) -> bool:
        # A stream cipher has nothing left to flush; for decryption this is where the tag is checked.
        out = ctypes.create_string_buffer(16)
        n = ctypes.c_int()
        return _lib.EVP_CipherFinal_ex(ctx, out, ctypes.byref(n)) == 1
