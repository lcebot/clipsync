package io.github.lcebot.clipsync.base

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException

/** Bytes as the text they travel and are stored in, and digests in that form. */
object Hex {
    private val HEX = "0123456789abcdef".toCharArray()

    /** Lower-case hex, the form every key, salt and digest in this project travels and is stored in. */
    fun encode(b: ByteArray): String {
        val out = CharArray(b.size * 2)
        for (i in b.indices) {
            out[2 * i] = HEX[(b[i].toInt() shr 4) and 0xf]
            out[2 * i + 1] = HEX[b[i].toInt() and 0xf]
        }
        return String(out)
    }

    /**
     * Hex back to bytes, **leniently**: anything that is not an even-length run of hex digits is
     * `null`, not an exception.
     *
     * Deliberately lenient rather than throwing. Every caller here is reading a value that arrived
     * from somewhere it does not control, such as a configuration file, a mDNS TXT record, or a key
     * ring an authenticated peer can add to, and none of them wants the whole operation abandoned because
     * one entry is bad: a single malformed key in an accepted-key ring must not fail every inbound
     * connection. Returning null lets each caller skip the one bad entry and carry on, which is what
     * all of them actually want.
     *
     * @return the bytes, or null if `s` is null, odd-length, empty or not all hex digits
     */
    fun decode(s: String?): ByteArray? {
        if (s == null || s.isEmpty() || (s.length and 1) != 0) return null
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(s[2 * i], 16)
            val lo = Character.digit(s[2 * i + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** Is this a SHA-256 digest, written as [encode] writes it? */
    fun isDigest(s: String): Boolean = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }

    /** The digest of a text, over its UTF-8 bytes. */
    fun sha256(text: String): String {
        try {
            return encode(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8)))
        } catch (e: NoSuchAlgorithmException) {
            // SHA-256 is mandatory on every Java platform; a build without it cannot run this app.
            throw IllegalStateException("SHA-256 unavailable", e)
        }
    }
}
