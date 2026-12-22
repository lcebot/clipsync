package io.github.lcebot.clipsync.security

import io.github.lcebot.clipsync.base.Hex

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

import javax.crypto.KeyAgreement

/**
 * X25519 and the Noise_XXpsk3_25519_ChaChaPoly_SHA256 handshake.
 *
 * Every connection starts with this handshake (https://noiseprotocol.org/noise.html, revision 34):
 *
 * ```
 *   -> e
 *   <- e, ee, s, es
 *   -> s, se, psk
 * ```
 *
 * Both ends prove a long-term identity key (`s`), the ephemeral exchange (`ee`) gives forward
 * secrecy, and the shared key comes in last (`psk` in the third message). That order is what lets a
 * responder choose which keys to try after it has learned who is asking: an old key from the ring is
 * tried only for an identity that already connected with it.
 *
 * A port of `windows/clipsync/security/noise.py`, function for function and in the same order, which is
 * checked against the Noise test vectors on the Windows side; the two must produce the same bytes
 * from the same inputs. Where this file has to differ, a comment at that spot says why.
 *
 * ## What the platform provides (checked against Conscrypt's sources)
 *
 * Conscrypt registers `KeyFactory.XDH` and `KeyAgreement.XDH`, each with the alias `X25519`
 * (`OpenSSLProvider`). The key factory takes an [X509EncodedKeySpec] whose bytes start with the
 * fixed X25519 SubjectPublicKeyInfo preamble [X509_PREFIX] and a [PKCS8EncodedKeySpec] in the fixed
 * form [PKCS8_PREFIX] (`OpenSSLX25519PublicKey` and `OpenSSLX25519PrivateKey`), so a raw 32-byte key
 * goes in behind its preamble. The agreement is BoringSSL's `X25519()`, which returns failure for an
 * all-zero result; Conscrypt turns that into an [InvalidKeyException] out of `doPhase`, and [dh]
 * also checks for zeros itself so the rule does not rest on the provider alone.
 */
object Noise {
    private val PROTOCOL_NAME = "Noise_XXpsk3_25519_ChaChaPoly_SHA256".toByteArray(StandardCharsets.US_ASCII)
    const val DH_LEN = 32
    const val HASH_LEN = 32
    const val TAG_LEN = 16

    // The three handshake messages' lengths with empty payloads: e; e, s and tag, payload tag; s and
    // tag, payload tag. A reader checks these before anything else, so a stranger's length prefix
    // decides nothing.
    const val MSG1_LEN = DH_LEN + TAG_LEN
    const val MSG2_LEN = DH_LEN + DH_LEN + TAG_LEN + TAG_LEN
    const val MSG3_LEN = DH_LEN + TAG_LEN + TAG_LEN

    /** SubjectPublicKeyInfo for X25519 (OID 1.3.101.110) up to the 32 key bytes. */
    private val X509_PREFIX = Hex.decode("302a300506032b656e032100")!!

    /** PrivateKeyInfo for X25519 up to the 32 key bytes. */
    private val PKCS8_PREFIX = Hex.decode("302e020100300506032b656e04220420")!!

    /** The X25519 base point, u = 9 (RFC 7748 section 4.1). */
    private val BASE_POINT = ByteArray(DH_LEN).also { it[0] = 9 }

    /** 32 random bytes; X25519 clamps them itself, so any 32 bytes are a valid private key. */
    fun generatePrivate(): ByteArray {
        val b = ByteArray(DH_LEN)
        Crypto.RNG.nextBytes(b)
        return b
    }

    /**
     * The public key of a raw private key.
     *
     * X25519 of the base point, which is the definition of the public key (RFC 7748 section 6.1).
     * The Python asks OpenSSL for the raw public key instead; the platform API has no call that
     * derives one from a raw private key, and the result is the same 32 bytes.
     */
    fun publicKey(privateKey: ByteArray): ByteArray {
        return dh(privateKey, BASE_POINT)
    }

    /**
     * X25519(private, public). Throws a [GeneralSecurityException] for a public key whose result is
     * all zeros (a small order point); the handshake treats that as a failed handshake.
     */
    fun dh(privateKey: ByteArray, publicKey: ByteArray): ByteArray {
        if (publicKey.size != DH_LEN) throw InvalidKeyException("an X25519 public key is 32 bytes")
        if (privateKey.size != DH_LEN) throw InvalidKeyException("not an X25519 private key")
        val kf = KeyFactory.getInstance("XDH")
        val mine = kf.generatePrivate(PKCS8EncodedKeySpec(PKCS8_PREFIX + privateKey))
        val theirs = kf.generatePublic(X509EncodedKeySpec(X509_PREFIX + publicKey))
        val ka = KeyAgreement.getInstance("XDH")
        ka.init(mine)
        ka.doPhase(theirs, true)
        val out = ka.generateSecret()
        if (out.size != DH_LEN || out.all { it == 0.toByte() }) throw InvalidKeyException("X25519 failed")
        return out
    }

    /** A `device`: the first 16 bytes of SHA-256 over the identity public key, as 32 hex digits. */
    fun fingerprint(publicKey: ByteArray): String {
        return Hex.encode(MessageDigest.getInstance("SHA-256").digest(publicKey).copyOfRange(0, 16))
    }

    /**
     * Noise's HKDF, which is RFC 5869 with the chaining key as the salt and no info, so it is
     * [Crypto.hkdfSha256] cut into `n` outputs.
     */
    private fun hkdf(ck: ByteArray, ikm: ByteArray, n: Int): Array<ByteArray> {
        val okm = Crypto.hkdfSha256(ikm, ck, ByteArray(0), n * HASH_LEN)
        return Array(n) { okm.copyOfRange(it * HASH_LEN, (it + 1) * HASH_LEN) }
    }

    /** A handshake message did not authenticate, or was malformed. */
    open class HandshakeFailed(message: String) : IOException(message)

    /**
     * The third message's payload did not authenticate under any key the responder tried: the
     * initiator holds a key this end does not accept for it.
     */
    class WrongKey(message: String) : HandshakeFailed(message)

    /**
     * The Noise SymmetricState with its CipherState folded in.
     *
     * Every field is replaced, never written into, which is what makes [copy] a safe snapshot for
     * the responder's key trial.
     */
    private class Symmetric private constructor(
        var h: ByteArray,
        var ck: ByteArray,
        var k: ByteArray?,
        var n: Long,
    ) {
        constructor(prologue: ByteArray) : this(
            if (PROTOCOL_NAME.size > HASH_LEN) sha256(PROTOCOL_NAME) else PROTOCOL_NAME.copyOf(HASH_LEN),
            ByteArray(0), null, 0,
        ) {
            ck = h
            mixHash(prologue)
        }

        fun copy(): Symmetric {
            return Symmetric(h, ck, k, n)
        }

        fun mixHash(data: ByteArray) {
            h = sha256(h + data)
        }

        fun mixKey(ikm: ByteArray) {
            val (ck, k) = hkdf(this.ck, ikm, 2)
            this.ck = ck
            this.k = k
            this.n = 0
        }

        fun mixKeyAndHash(ikm: ByteArray) {
            val (ck, th, k) = hkdf(this.ck, ikm, 3)
            this.ck = ck
            mixHash(th)
            this.k = k
            this.n = 0
        }

        fun encryptAndHash(pt: ByteArray): ByteArray {
            val key = k
            val ct: ByteArray
            if (key == null) {
                ct = pt
            } else {
                ct = Crypto.aeadSeal(key, nonce(n), h, pt)
                n++
            }
            mixHash(ct)
            return ct
        }

        /** Throws a [GeneralSecurityException] where the Python raises InvalidTag. */
        fun decryptAndHash(ct: ByteArray): ByteArray {
            val key = k
            val pt: ByteArray
            if (key == null) {
                pt = ct
            } else {
                pt = Crypto.aeadOpen(key, nonce(n), h, ct)
                n++
            }
            mixHash(ct)
            return pt
        }

        fun split(): Pair<ByteArray, ByteArray> {
            val (k1, k2) = hkdf(ck, ByteArray(0), 2)
            return Pair(k1, k2)
        }

        companion object {
            fun sha256(b: ByteArray): ByteArray {
                return MessageDigest.getInstance("SHA-256").digest(b)
            }

            /** Noise's nonce for ChaChaPoly: 4 zero bytes and the counter as 64 bits little-endian. */
            fun nonce(n: Long): ByteArray {
                val out = ByteArray(12)
                for (i in 0 until 8) out[4 + i] = (n ushr (8 * i)).toByte()
                return out
            }
        }
    }

    /**
     * One side of one XXpsk3 handshake.
     *
     * The initiator calls [writeMessage], [readMessage], [writeMessage]; the responder the other way
     * round. The responder may leave [psk] out and pass `psks` to its last [readMessage] instead: a
     * function of the handshake (whose [remoteStatic] and [remoteEphemeral] are known by then) that
     * returns the keys worth trying, in order. The first under which the payload authenticates wins
     * and is kept in [psk].
     *
     * @param e a fixed ephemeral private key, for the test vectors only
     */
    class Handshake(
        val initiator: Boolean,
        private val s: ByteArray,
        prologue: ByteArray,
        var psk: ByteArray? = null,
        private var e: ByteArray? = null,
    ) {
        val sPub: ByteArray = publicKey(s)
        var ePub: ByteArray? = null
            private set
        var remoteStatic: ByteArray? = null
            private set
        var remoteEphemeral: ByteArray? = null
            private set
        private var sym = Symmetric(prologue)
        private var step = 0

        // -- tokens --
        private fun writeE(out: java.io.ByteArrayOutputStream) {
            val mine = e ?: generatePrivate().also { e = it }
            val pub = publicKey(mine)
            ePub = pub
            out.write(pub)
            sym.mixHash(pub)
            sym.mixKey(pub)                          // psk handshakes mix e into the key as well
        }

        private fun readE(msg: ByteArray, pos: Int): Int {
            val re = msg.copyOfRange(pos, pos + DH_LEN)
            remoteEphemeral = re
            sym.mixHash(re)
            sym.mixKey(re)
            return pos + DH_LEN
        }

        private fun readS(msg: ByteArray, pos: Int): Int {
            val n = DH_LEN + (if (sym.k != null) TAG_LEN else 0)
            try {
                remoteStatic = sym.decryptAndHash(slice(msg, pos, pos + n))
            } catch (x: GeneralSecurityException) {
                throw HandshakeFailed("the peer's identity did not authenticate")
            }
            return pos + n
        }

        private fun dh(mine: ByteArray, theirs: ByteArray) {
            try {
                sym.mixKey(Noise.dh(mine, theirs))
            } catch (x: GeneralSecurityException) {
                throw HandshakeFailed(x.message ?: "X25519 failed")
            }
        }

        // -- messages --
        fun writeMessage(payload: ByteArray = ByteArray(0)): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            if (initiator && step == 0) {
                writeE(out)
            } else if (!initiator && step == 1) {
                writeE(out)
                dh(e!!, remoteEphemeral!!)                                  // ee
                out.write(sym.encryptAndHash(sPub))                         // s
                dh(s, remoteEphemeral!!)                                    // es
            } else if (initiator && step == 2) {
                out.write(sym.encryptAndHash(sPub))                         // s
                dh(s, remoteEphemeral!!)                                    // se
                val key = psk ?: throw IllegalStateException("the initiator needs its key before the third message")
                sym.mixKeyAndHash(key)                                      // psk
            } else {
                throw IllegalStateException("writeMessage out of turn")
            }
            out.write(sym.encryptAndHash(payload))
            step++
            return out.toByteArray()
        }

        fun readMessage(msg: ByteArray, psks: ((Handshake) -> List<ByteArray>)? = null): ByteArray {
            val pos: Int
            if (!initiator && step == 0) {
                if (msg.size < DH_LEN) throw HandshakeFailed("short first message")
                pos = readE(msg, 0)
            } else if (initiator && step == 1) {
                if (msg.size < DH_LEN + DH_LEN + TAG_LEN) throw HandshakeFailed("short second message")
                var p = readE(msg, 0)
                dh(e!!, remoteEphemeral!!)                                  // ee
                p = readS(msg, p)                                           // s
                dh(e!!, remoteStatic!!)                                     // es
                pos = p
            } else if (!initiator && step == 2) {
                if (msg.size < DH_LEN + TAG_LEN) throw HandshakeFailed("short third message")
                val p = readS(msg, 0)                                       // s
                dh(e!!, remoteStatic!!)                                     // se
                val fixed = psk
                val candidates = if (fixed != null) listOf(fixed) else (psks?.invoke(this) ?: emptyList())
                val body = slice(msg, p, msg.size)
                for (key in candidates) {                                   // psk
                    val trial = sym.copy()
                    trial.mixKeyAndHash(key)
                    val payload = try {
                        trial.decryptAndHash(body)
                    } catch (x: GeneralSecurityException) {
                        continue
                    }
                    sym = trial
                    psk = key
                    step++
                    return payload
                }
                throw WrongKey("the peer holds a key this end does not accept from it")
            } else {
                throw IllegalStateException("readMessage out of turn")
            }
            val payload = try {
                sym.decryptAndHash(slice(msg, pos, msg.size))
            } catch (x: GeneralSecurityException) {
                throw HandshakeFailed("handshake message " + (step + 1) + " did not authenticate")
            }
            step++
            return payload
        }

        val done: Boolean
            get() = step == 3

        val handshakeHash: ByteArray
            get() = sym.h

        /** (initiator-to-responder key, responder-to-initiator key), once the third message is through. */
        fun split(): Pair<ByteArray, ByteArray> {
            if (!done) throw IllegalStateException("handshake not finished")
            return sym.split()
        }

        /** Python's `msg[from:to]`, which stops at the end of the message rather than throwing. */
        private fun slice(msg: ByteArray, from: Int, to: Int): ByteArray {
            return msg.copyOfRange(Math.min(from, msg.size), Math.min(to, msg.size))
        }
    }
}
