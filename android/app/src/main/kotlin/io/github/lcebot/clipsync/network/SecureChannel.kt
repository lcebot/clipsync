package io.github.lcebot.clipsync.network

import android.content.Context
import android.net.Network
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.security.Crypto
import io.github.lcebot.clipsync.security.Node
import io.github.lcebot.clipsync.security.Noise
import io.github.lcebot.clipsync.security.TrustList

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Locale

import org.json.JSONObject

/**
 * One authenticated TCP connection to one peer, dialled or accepted, whatever it is for. The wire format
 * is in windows/clipsync/__init__.py, and what each frame is for in windows/clipsync/network/channel.py.
 *
 * Every connection opens with a Noise XXpsk3 handshake ([Noise]): each handshake message is a
 * 4-byte big-endian length and the message, the dialler is the initiator, and the two transport
 * keys come from the handshake's split. After it, frames are a 4-byte length and a
 * ChaCha20-Poly1305 ciphertext under a counter nonce ([Crypto.Sealer], [Crypto.Opener]).
 *
 * Data and pairing connections are used as they are: each has a thread of its own, whose pace the peer
 * is meant to set, so a frame is written by whoever sends it. A link is a [LinkConnection] over one.
 * [Connections] opens every kind, and who is at the other end is what [readHello] finds out.
 */
class SecureChannel : AutoCloseable {
    /**
     * Which path a session came up on. A data connection has its control connection's, because it
     * goes to the same place. Its string form is what the log and the status show.
     */
    enum class Via {
        /** A listed address this device dialled. */
        DIRECT,
        /** The peer dialled us. */
        INBOUND,
        /** An instance local discovery found. */
        MDNS,
        /** A pairing channel, on either end. */
        PAIR;

        override fun toString(): String = name.lowercase(Locale.ROOT)
    }

    /**
     * The connected socket a session opens on, how it came up, and what to call the far end until
     * its HELLO gives a name.
     */
    internal class Route(val socket: Socket, val via: Via, val peer: String)

    internal companion object {
        /** How long a connection whose peer has said who it is may stay silent. */
        internal const val READ_TIMEOUT_MS = 90_000

        /**
         * How long a socket may stay silent before the peer has said who it is.
         *
         * Much shorter than [READ_TIMEOUT_MS] on purpose. An authenticated peer is allowed to
         * be quiet for a heartbeat interval; before that, silence is either a stuck network or something
         * that is not a peer at all. On an accepted socket it is holding one of a bounded number of
         * accept workers; on one we opened it is holding a dialler, which may be parked in a busy
         * peer's listen backlog, where nothing answers the handshake until a slot frees.
         *
         * Two bounds come from it. The whole handshake, in both directions, has to finish within it
         * of the connection being set up ([handshakeDeadline]), or [Keying.Dial.extraMs] later on an
         * end that has reason to wait for its turn; a pairing handshake spends about a
         * second of scrypt on each side inside that, and on a slow phone two, which leaves plenty.
         * After the handshake it is the read timeout until the HELLO lands, raised to the session
         * timeout then, or straight after the handshake on a connection whose first answer waits on
         * work rather than on the peer (see [Connections.data] and [Connections.pairTo]).
         */
        private const val HANDSHAKE_TIMEOUT_MS = 15_000

        /** How much of a frame is written at once, and the longest one whose arrival is not looked into. */
        private const val PIECE = 32 * 1024

        /**
         * Frames that say something about the link and carry nothing over it. A peer's PING comes for as
         * long as its link is open, so counting it as movement could keep a sleeping device awake.
         */
        private fun keepsQuiet(type: Int): Boolean = type == Wire.T_PING || type == Wire.T_PONG || type == Wire.T_BYE
    }

    private val socket: Socket
    private val `in`: DataInputStream
    private val out: OutputStream

    /**
     * The two halves of the channel, one per direction, keyed from the handshake's split.
     *
     * Stateful on purpose. They own the nonce counters themselves, which turns "a nonce is never
     * reused under one key" from a convention this class would otherwise have to keep into something
     * it cannot break: there is no way from outside to set a counter, and no way to seal a frame
     * without advancing one. `tx` is touched only under [sendLock]; `rx` only on
     * the single thread that reads this connection.
     */
    private val tx: Crypto.Sealer
    private val rx: Crypto.Opener
    private val maxFrame: Int

    /** The identity this end proved in the handshake; a data connection proves its control link's. */
    internal val me: Node.Identity

    /**
     * When the handshake has run out of time, on the monotonic clock.
     *
     * Absolute, where [HANDSHAKE_TIMEOUT_MS] as a socket timeout is per read. The two
     * differ for exactly the caller worth stopping: one byte every fourteen seconds never trips a
     * per-read timeout, so it can hold an inbound worker for as long as it likes at no cost to
     * itself. A deadline set at construction is the only thing that bounds it, and [readHandshake]
     * trims every read to it.
     */
    private val handshakeDeadline: Long

    /**
     * The key the handshake used: this end's current key when it dialled, and on an accepted
     * connection whichever of [TrustList.candidates] authenticated the third message.
     *
     * Exposed so that [KeyRotation] can tell whether the peer is using the current key,
     * the successor, or an old one, and act accordingly: a peer on the successor has promoted
     * ahead of us, and one on an old key is behind. The trust list records the peer under it.
     */
    val matchedSecret: ByteArray

    /** The identity public key the peer proved in the handshake. */
    val remoteStatic: ByteArray

    /**
     * The peer's `device`, [Noise.fingerprint] of [remoteStatic]: proved, not declared. Its HELLO
     * has to name the same one ([readHello]).
     */
    val peerDevice: String
    private val sendLock = Any()

    /**
     * Told of each piece of a frame and not of each frame, because a chunk or a large text can take
     * longer than any allowance to cross a slow link.
     */
    internal val activity: ActivityClock?

    /** Which path this session came up on (for logs and the UI). */
    val via: Via

    /**
     * True when the peer opened this connection, not us.
     *
     * It decides **which side of the handshake** this end takes: the end that opened the socket
     * is the initiator, so an accepted connection is the responder of the peer's link, and sends
     * with the second of the two split keys.
     *
     * It is also half of [LinkConnection.drivesTransfer], the other half being what the peer declares
     * it can do, and it is why [PeerInfo.port] exists: an accepted socket's remote port is the
     * peer's ephemeral source port, so the listening port has to be declared rather than observed.
     */
    val inbound: Boolean

    /** Human-readable peer: listed address or mDNS service name, plus the address actually used. */
    val peer: String

    /** Just the name part: the listed address, or the advertised mDNS service name. */
    val peerName: String

    /**
     * Whether this end takes the peer to be on its LAN: reached via mDNS, or its address is private or on
     * one of the prefixes of the network in use. The dialler's verdict, which it declares in its HELLO,
     * is the one both ends go by; see [PeerInfo.lan].
     */
    internal val onMyLan: Boolean

    /** Where this session connected; data connections for file transfer go to the same place. */
    val remote: InetSocketAddress

    /**
     * The network this session rides on, or null if it could not be established.
     *
     * Two things need it. A socket **bound** to a network fails immediately when that network
     * goes away, instead of hanging until the 90-second read timeout; switching between Wi-Fi and
     * cellular does not close a TCP socket, it leaves it half-open, and that delay is the whole of
     * what "the drop is noticed at once" asks for. And with several peers, "which connections died"
     * is a question that cannot be answered at all while sockets ride the default network
     * anonymously.
     */
    val network: Network?

    /**
     * The third handshake message arrived whole and did not authenticate under any key this end
     * accepts from the caller ([Noise.WrongKey]): the caller holds a different key, which on a
     * pairing channel means a wrong code. Its own type because a pairing provider counts this ending
     * and no other (the pairing table's Counted row, beside `T_PAIR_ASK` in
     * `windows/clipsync/network/channel.py`). The message names no key, not even a prefix: it goes to
     * the log.
     */
    class Unauthenticated internal constructor() :
        IOException("the third handshake message did not authenticate under any accepted key")

    /**
     * Which key a handshake uses, and the moment it becomes known: the three points of the
     * handshake at which a key can be supplied ([Noise.Handshake]). Each function is handed the one
     * public key that moment makes available.
     */
    internal sealed class Keying {
        /**
         * The dialler's one key, asked for once message 1 is out, from this end's own ephemeral
         * public key: a link answers with its current key, a pairing joiner derives its key from it.
         * [extraMs] is how much longer than usual the handshake may take.
         */
        class Dial(val extraMs: Long = 0, val psk: (ByteArray) -> ByteArray) : Keying()

        /** A pairing provider's one key, derived from the caller's ephemeral public key in message 1. */
        class AcceptOne(val psk: (ByteArray) -> ByteArray) : Keying()

        /** A link listener's keys worth trying for the identity message 3 proves, in order. */
        class AcceptAny(val psks: (ByteArray) -> List<ByteArray>) : Keying()
    }

    /**
     * Opens the channel: the handshake runs here, so a constructed SecureChannel is an authenticated
     * one, whichever end opened it.
     *
     * @param keying   which key the handshake uses, and so also which end this is: [Keying.Dial] is
     *                 the end that opened the socket. A code-derived key for pairing is the whole of
     *                 what makes pairing possible without new machinery: confidentiality,
     *                 authentication and replay resistance all come along unchanged, and a caller
     *                 without the code fails at the handshake exactly as a wrong PSK does.
     * @param prologue what the connection is for, see [Connections]
     * @param me       the identity this end proves
     * @param activity told of all that moves, except frames that [keepsQuiet]; null for
     *                 pairing, which keeps nobody awake
     */
    internal constructor(
        keying: Keying, prologue: ByteArray, me: Node.Identity, maxFrame: Int,
        route: Route, ctx: Context?, net: Network?, activity: ActivityClock?,
    ) {
        this.activity = activity
        this.maxFrame = maxFrame
        this.me = me
        this.inbound = keying !is Keying.Dial
        this.network = net
        this.handshakeDeadline = Clock.sinceBoot() + HANDSHAKE_TIMEOUT_MS + ((keying as? Keying.Dial)?.extraMs ?: 0)
        socket = route.socket
        via = route.via
        remote = socket.remoteSocketAddress as InetSocketAddress
        peerName = route.peer
        peer = "$peerName [$remote]"
        onMyLan = via == Via.MDNS || OnLink.isPrivate(socket.inetAddress) ||
                (ctx != null && OnLink.isOnLink(ctx, net, socket.inetAddress))
        socket.setTcpNoDelay(true)
        // A hint to the kernel and nothing more: Android's default idle time before the first probe
        // is two hours, which is far past every timeout here, and it is not settable from this API.
        // The heartbeat is what actually notices a dead peer; this only helps on the ROMs that
        // shorten the default themselves.
        socket.setKeepAlive(true)
        `in` = DataInputStream(socket.getInputStream())
        out = socket.getOutputStream()

        // Either direction is bounded by the deadline: a peer that never answers the handshake is no
        // more a peer because we dialled it.
        val hs = Noise.Handshake(!inbound, me.privateKey, prologue)
        try {
            when (keying) {
                is Keying.Dial -> {
                    writeHandshake(hs.writeMessage())
                    hs.psk = keying.psk(hs.ePub ?: throw IllegalStateException("no ephemeral key"))
                    hs.readMessage(readHandshake(Noise.MSG2_LEN))
                    writeHandshake(hs.writeMessage())
                }
                is Keying.AcceptOne -> {
                    hs.readMessage(readHandshake(Noise.MSG1_LEN))
                    hs.psk = keying.psk(hs.remoteEphemeral ?: throw IllegalStateException("no remote ephemeral key"))
                    writeHandshake(hs.writeMessage())
                    hs.readMessage(readHandshake(Noise.MSG3_LEN))
                }
                is Keying.AcceptAny -> {
                    hs.readMessage(readHandshake(Noise.MSG1_LEN))
                    writeHandshake(hs.writeMessage())
                    hs.readMessage(readHandshake(Noise.MSG3_LEN)) { h ->
                        keying.psks(h.remoteStatic ?: throw IllegalStateException("no remote static key"))
                    }
                }
            }
        } catch (e: Noise.WrongKey) {
            throw Unauthenticated()
        }
        // The initiator sends with the first key of the split and the responder with the second.
        val (k1, k2) = hs.split()
        tx = Crypto.Sealer(if (inbound) k2 else k1)
        rx = Crypto.Opener(if (inbound) k1 else k2)
        matchedSecret = hs.psk ?: throw IllegalStateException("handshake finished without a key")
        remoteStatic = hs.remoteStatic ?: throw IllegalStateException("handshake finished without a peer identity")
        peerDevice = Noise.fingerprint(remoteStatic)
        // Until the HELLO: the peer has proved a key, but has not said who it is yet.
        socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS)
    }

    /** One handshake message: a 4-byte big-endian length, then the message. */
    private fun writeHandshake(msg: ByteArray) {
        out.write(ByteBuffer.allocate(4 + msg.size).putInt(msg.size).put(msg).array())
        out.flush()            // before the next read, always: the peer is waiting for these bytes
    }

    /**
     * Read one handshake message of exactly `expected` bytes; any other length is refused before
     * a byte of the body is read, so a stranger's length prefix decides nothing.
     */
    private fun readHandshake(expected: Int): ByteArray {
        val head = ByteArray(4)
        readByDeadline(head)
        val len = ByteBuffer.wrap(head).getInt()
        if (len != expected) throw IOException("handshake message of $len bytes, expected $expected")
        val msg = ByteArray(len)
        readByDeadline(msg)
        return msg
    }

    /**
     * Fill `buf`, with every read's timeout trimmed to what is left of [handshakeDeadline], so a
     * caller that dribbles bytes cannot restart the clock with each one.
     */
    private fun readByDeadline(buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val left = handshakeDeadline - Clock.sinceBoot()
            if (left <= 0) throw SocketTimeoutException("the handshake did not finish in time")
            socket.setSoTimeout(left.toInt())
            val n = `in`.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException("closed during the handshake")
            off += n
        }
    }

    /**
     * Write one frame, on this thread and at the peer's pace.
     *
     * @param moved called after each piece of it, for a caller that has to tell a slow peer from one that is gone
     */
    fun send(type: Int, payload: ByteArray, moved: (() -> Unit)? = null) {
        val pt = ByteArray(1 + payload.size)
        pt[0] = type.toByte()
        System.arraycopy(payload, 0, pt, 1, payload.size)
        synchronized(sendLock) {
            val ct = tx.seal(pt)
            val frame = ByteBuffer.allocate(4 + ct.size).putInt(ct.size).put(ct).array()
            write(type, frame, frame.size, moved)
        }
    }

    /** The first `len` bytes of `frame`, a sealed frame of this type. Under [sendLock]. */
    private fun write(type: Int, frame: ByteArray, len: Int, moved: (() -> Unit)?) {
        var off = 0
        while (off < len) {
            val n = Math.min(PIECE, len - off)
            out.write(frame, off, n)
            off += n
            moved?.invoke()
            if (!keepsQuiet(type)) activity?.touch()
        }
        out.flush()
    }

    fun setSoTimeout(ms: Int) {
        socket.setSoTimeout(ms)
    }

    fun send(type: Int) {
        send(type, ByteArray(0))
    }

    fun sendJson(type: Int, o: JSONObject) {
        send(type, o.toString().toByteArray(StandardCharsets.UTF_8))
    }

    /**
     * CHUNK frame: u32 index ‖ bytes.
     *
     * Through two buffers held for the life of the connection, rather than three allocations per
     * frame. A data connection sends nothing but chunks, so the buffers are as long-lived as it is
     * and are allocated on first use, since an ordinary control connection never sends a chunk and never
     * pays for them. Both are written only under [sendLock], which is what makes holding them
     * on the connection safe.
     *
     * `chunkFrame` is sized exactly, not generously, and the margin is zero: Conscrypt
     * refuses a write-through `doFinal` whose destination has fewer than
     * `plaintextLen + 16` bytes left, and the largest plaintext this sends is
     * `1 + 4 + CHUNK`. So `4 + 1 + 4 + CHUNK + 16` is the smallest array that works and
     * one byte less is a ShortBufferException on every full chunk. See `Crypto.Sealer.sealInto`
     * for why 16 is a constant here and not something to ask the provider for.
     *
     * Two separate arrays rather than one, also deliberately: Conscrypt tolerates sealing within
     * a single array but does it by copying the input range first, which is the copy this whole
     * arrangement exists to avoid.
     */
    private var chunkPlain: ByteArray? = null
    private var chunkFrame: ByteArray? = null

    fun sendChunk(index: Int, data: ByteArray, len: Int) {
        synchronized(sendLock) {
            val plain = chunkPlain ?: ByteArray(1 + 4 + Wire.CHUNK).also { chunkPlain = it }
            // length prefix ‖ ciphertext ‖ tag
            val frame = chunkFrame ?: ByteArray(4 + 1 + 4 + Wire.CHUNK + 16).also { chunkFrame = it }
            plain[0] = Wire.T_CHUNK.toByte()
            plain[1] = (index ushr 24).toByte(); plain[2] = (index ushr 16).toByte()
            plain[3] = (index ushr 8).toByte(); plain[4] = index.toByte()
            System.arraycopy(data, 0, plain, 5, len)
            val n = tx.sealInto(plain, 0, 5 + len, frame, 4)
            frame[0] = (n ushr 24).toByte(); frame[1] = (n ushr 16).toByte()
            frame[2] = (n ushr 8).toByte(); frame[3] = n.toByte()
            write(Wire.T_CHUNK, frame, 4 + n, null)
        }
    }

    /**
     * The receiving side's two buffers: the ciphertext as read, and the plaintext it opens to.
     *
     * Held for the life of the connection so that a frame costs one allocation, its payload,
     * rather than three. Both are touched only by the single thread that reads this connection
     * (the same rule that keeps [rx] safe), and nothing outside [recv] ever sees them: the
     * payload handed out is always a fresh copy. They grow to the largest frame received and no
     * further, so a control connection that only ever carries short frames keeps short buffers.
     */
    private var recvCipher = ByteArray(0)
    private var recvPlain = ByteArray(0)

    /** Blocks until a frame arrives. Returns {type, payload}. */
    fun recv(): Frame {
        val len = `in`.readInt()
        if (len < Wire.FRAME_OVERHEAD || len > maxFrame) throw IOException("bad frame length $len")
        if (recvCipher.size < len) {
            recvCipher = ByteArray(len)
            recvPlain = ByteArray(len)          // the plaintext is 16 bytes shorter, so this always fits
        }
        val ct = recvCipher
        val pt = recvPlain
        var off = 0
        while (off < len) {
            val n = `in`.read(ct, off, len - off)
            if (n < 0) throw EOFException()
            off += n
            // The type is known only once the frame is whole, but none that keeps quiet is this long.
            if (len > PIECE) activity?.touch()
        }
        val f = frameOf(pt, rx.openInto(ct, 0, len, pt, 0))
        if (!keepsQuiet(f.type)) activity?.touch()
        return f
    }

    /** The frame in the first `n` bytes of `pt`, with its payload copied out of the shared buffer. */
    private fun frameOf(pt: ByteArray, n: Int): Frame {
        return Frame(pt[0].toInt() and 0xff, pt.copyOfRange(1, n))
    }

    internal fun isClosed(): Boolean = socket.isClosed

    override fun close() {
        try { socket.close() } catch (ignored: IOException) {}
    }

    class Frame internal constructor(val type: Int, val payload: ByteArray)
}
