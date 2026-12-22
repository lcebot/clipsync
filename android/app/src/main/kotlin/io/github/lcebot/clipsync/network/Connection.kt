package io.github.lcebot.clipsync.network

import android.content.Context
import android.net.Network
import android.os.SystemClock
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.config.Config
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
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Locale

import org.json.JSONObject

/**
 * One authenticated TCP session with one peer, dialled or accepted. The wire format is in
 * windows/clipsync/__init__.py.
 *
 * Every connection opens with a Noise XXpsk3 handshake ([Noise]): each handshake message is a
 * 4-byte big-endian length and the message, the dialler is the initiator, and the two transport
 * keys come from the handshake's split. After it, frames are a 4-byte length and a
 * ChaCha20-Poly1305 ciphertext under a counter nonce ([Crypto.Sealer], [Crypto.Opener]).
 */
class Connection : AutoCloseable {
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
    private class Route(val socket: Socket, val via: Via, val peer: String)

    companion object {
        private const val READ_TIMEOUT_MS = 90_000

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
         * of the connection being set up ([handshakeDeadline]); a pairing handshake spends about a
         * second of scrypt on each side inside that, and on a slow phone two, which leaves plenty.
         * After the handshake it is the read timeout until the HELLO lands, raised to the session
         * timeout then, or straight after the handshake on a connection whose first answer waits on
         * work rather than on the peer (see [data] and [pairTo]).
         */
        private const val HANDSHAKE_TIMEOUT_MS = 15_000

        /** How much of a frame is written at once, and the longest one whose arrival is not looked into. */
        private const val PIECE = 32 * 1024

        /**
         * Frames that say something about the link and carry nothing over it. A peer's PING comes for as
         * long as its link is open, so counting it as movement could keep a sleeping device awake.
         */
        private fun keepsQuiet(type: Int): Boolean = type == Wire.T_PING || type == Wire.T_PONG || type == Wire.T_BYE

        /** The prologue of every control and data connection. */
        private val PROLOGUE_LINK = "clipsync link".toByteArray(StandardCharsets.US_ASCII)

        /**
         * The prologue of a pairing connection. Its own, so a pairing handshake can never be taken
         * for a link's. The protocol version is deliberately in neither: a mismatch has to reach the
         * HELLO to be reported as one, and in pairing it must not be counted as a wrong code.
         */
        private val PROLOGUE_PAIR = "clipsync pair".toByteArray(StandardCharsets.US_ASCII)

        /** An ordinary link's dialler always offers its current key, whatever it holds besides. */
        private fun dialling(cfg: Config): Keying {
            val psk = cfg.psk
            return Keying.Dial { psk }
        }

        /**
         * One listed address. Resolves and connects to that name and nothing else.
         *
         * Deliberately not a race across every target: the losers such a race closes are the other
         * peers. [Dialing.toHost] still tries every address *that one name* resolves to,
         * which is the only sense in which alternatives exist here.
         */
        internal fun toPeer(
            ctx: Context, cfg: Config, activity: ActivityClock, peer: String, net: Network?,
        ): Connection {
            val keying = dialling(cfg)
            return closingOnFailure(Dialing.toHost(peer, cfg.port, net)) { s ->
                Connection(keying, PROLOGUE_LINK, Node.identity(ctx), cfg.maxFrame(), cfg.port,
                    Route(s, Via.DIRECT, peer), ctx, net, activity)
            }
        }

        /**
         * Finish opening a connection on a socket we connected, closing the socket if any of it fails.
         *
         * Until [open] returns there is no Connection for a caller to close, so a handshake that
         * throws would otherwise leave the socket open, and the peer's accept worker with it.
         */
        private inline fun closingOnFailure(s: Socket, open: (Socket) -> Connection): Connection {
            try {
                return open(s)
            } catch (e: Throwable) {
                try { s.close() } catch (ignored: IOException) {}
                throw e
            }
        }

        /**
         * A connection a peer opened to us.
         *
         * The device listens, which is what makes phone-to-tablet possible at all: neither of
         * them has a stable address the other can be configured with, and only one of the two needs to
         * find the other for both to be connected.
         *
         * The name is the address until the peer says otherwise: on this side the HELLO arrives
         * before we answer, so there is no window in which the peer is anonymous for long.
         *
         * Several keys: the third handshake message names the caller's identity before its key is
         * tried, so [TrustList.candidates] picks the keys worth trying for that identity: the current
         * key and the successor for anyone, a ring key only for a device on its trust list. Which
         * one authenticated is [matchedSecret].
         */
        internal fun accept(
            ctx: Context, cfg: Config, trust: TrustList, activity: ActivityClock, s: Socket, net: Network?,
        ): Connection {
            if (cfg.keys.accepted().isEmpty()) throw IOException("no usable key to authenticate with")
            return Connection(Keying.AcceptAny { remoteStatic -> trust.candidates(cfg.keys, remoteStatic) },
                PROLOGUE_LINK, Node.identity(ctx), cfg.maxFrame(), cfg.port,
                Route(s, Via.INBOUND, callerOf(s)), ctx, net, activity)
        }

        /** The address of an accepted socket's far end, without the host name Java may put before it. */
        private fun callerOf(s: Socket): String {
            val ra: SocketAddress? = s.remoteSocketAddress
            return ra.toString().replaceFirst(Regex("^[^/]*/"), "")
        }

        /**
         * One peer found on the local network, reached at whichever of its addresses answers first.
         *
         * It takes an instance rather than browsing for itself, and that is the difference between
         * one peer and several. Browsing inside the connect would mean "find the LAN peer and connect to
         * it", which cannot express two of them; the browse belongs to the service, which keeps one
         * dialler per instance it has found, and this is only the connect.
         *
         * Still a race, and still the right one: a machine typically advertises every adapter it has
         * (VMware/Hyper-V/WSL/hotspot subnets included), so these are several routes to *one*
         * peer. Addresses on our own subnet go first, then Happy-Eyeballs, rather than eating a 3 s
         * timeout per dead address.
         *
         * @param net the active network, used to rank addresses by whether they are on-link
         */
        internal fun toInstance(
            ctx: Context, cfg: Config, activity: ActivityClock, inst: Mdns.Instance, net: Network?,
        ): Connection {
            val keying = dialling(cfg)
            return closingOnFailure(Dialing.toInstance(ctx, inst, net)) { s ->
                Connection(keying, PROLOGUE_LINK, Node.identity(ctx), cfg.maxFrame(), cfg.port,
                    Route(s, Via.MDNS, inst.name), ctx, net, activity)
            }
        }

        /**
         * A data connection to a known address (opened by the transfer workers, several in parallel).
         *
         * Opened only by the end that [drivesTransfer] names, and aimed at the peer's
         * declared listening port rather than at the control socket's remote port.
         */
        fun data(cfg: Config, control: Connection, sha256: String, name: String): Connection {
            return closingOnFailure(Dialing.toPort(control)) { s ->
                val c = Connection(dialling(cfg), PROLOGUE_LINK, control.me, cfg.maxFrame(), cfg.port,
                    Route(s, control.via, "data"), null, control.network, control.activity)
                // The handshake is over once its third message is out: the peer sends no HELLO back,
                // and its first frame waits on the file, a chunk read from wherever it lives, which
                // is no reason to call it silent.
                c.setSoTimeout(READ_TIMEOUT_MS)
                // The session is here so an accepting peer can tell whose transfer this is; the sha
                // names which file. Everything a peer link declares is deliberately absent: see
                // Hello.data.
                c.sendJson(Wire.T_HELLO, Hello.data(Node.session(), c.me.device, name, sha256).toJson())
                c
            }
        }

        /**
         * The two ends of a pairing channel: the same machinery with a code-derived key.
         *
         * Neither takes a [Config], and that is not tidiness; a device being paired has no
         * usable configuration yet, which is the whole reason it is being paired. The things a
         * channel actually needs are a key, a frame cap and, for HELLO, a port; a Config is merely
         * where an ordinary link finds them. The key is a function of an ephemeral public key
         * (see [Pairing.channelKey]): the joiner's own, which `pairTo` passes once message 1 is out,
         * and the same one as the provider receives it in message 1. `pairTo` takes a socket that
         * [Dialing.toPairing] opened.
         *
         * `maxFrame` is small on purpose: a pairing channel carries two short JSON frames and
         * nothing else.
         */
        fun pairTo(ctx: Context, s: Socket, key: (ByteArray) -> ByteArray, net: Network?): Connection {
            return closingOnFailure(s) {
                val c = Connection(Keying.Dial(key), PROLOGUE_PAIR, Node.identity(ctx), PAIR_MAX_FRAME, 0,
                    Route(s, Via.PAIR, s.remoteSocketAddress.toString()), null, net, null)
                // The provider's answer waits on a person reading a dialog (PairProvider.ASK_TIMEOUT_MS),
                // so the short leash ends with the handshake.
                c.setSoTimeout(READ_TIMEOUT_MS)
                c
            }
        }

        fun pairAccept(ctx: Context, s: Socket, key: (ByteArray) -> ByteArray): Connection {
            return Connection(Keying.AcceptOne(key), PROLOGUE_PAIR, Node.identity(ctx), PAIR_MAX_FRAME, 0,
                Route(s, Via.PAIR, callerOf(s)), null, null, null)
        }

        /** Two short JSON frames is all a pairing channel ever carries. */
        private const val PAIR_MAX_FRAME = 4096

        /** How long the frames still queued may take to go out before [finish] closes without them. */
        private const val LINGER_MS = 2_000L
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

    /** This device's own listening port, declared in HELLO so an accepted peer can reach us back. */
    private val listenPort: Int

    /** The identity this end proved in the handshake; a data connection proves its control link's. */
    private val me: Node.Identity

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
     * What a link still has to write; null on a connection that carries no link, whose frames are
     * written by whoever sends them. See [queueSends].
     */
    @Volatile
    private var outbox: Outbox? = null

    /** [finish] is seeing the last frames out, and closes the socket itself. */
    @Volatile
    private var leaving = false

    /**
     * Told of each piece of a frame and not of each frame, because a chunk or a large text can take
     * longer than any allowance to cross a slow link.
     */
    private val activity: ActivityClock?

    /** Which path this session came up on (for logs and the UI). */
    val via: Via

    /**
     * True when the peer opened this connection, not us.
     *
     * It decides **which side of the handshake** this end takes: the end that opened the socket
     * is the initiator, so an accepted connection is the responder of the peer's link, and sends
     * with the second of the two split keys.
     *
     * It is also half of [drivesTransfer], the other half being what the peer declares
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
    private val onMyLan: Boolean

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

    @Volatile
    private var declared: PeerInfo? = null

    /**
     * What the peer declared about itself, from [readHello] on; asking earlier throws. Whoever opens a
     * link or accepts a connection reads the HELLO before anything else and hands the connection on only
     * then. A connection this end opens for data or for pairing never has one, because the peer sends no
     * HELLO back on it.
     */
    val peerInfo: PeerInfo
        get() = declared ?: throw IllegalStateException("the peer at $peer has sent no HELLO")

    /**
     * The file limit on this link: the smaller of what this device and the peer each keep for
     * that kind of link. Both ends compute the same number, so a sender only offers what the
     * receiver will take.
     */
    fun fileLimit(cfg: Config): Long {
        val them = peerInfo
        return if (them.lan) Math.min(cfg.maxFileBytesLocal, them.maxFileLocal)
        else Math.min(cfg.maxFileBytes, them.maxFile)
    }

    /**
     * Our half of a pairing declaration: who is asking, and nothing that only a configured node has.
     *
     * Deliberately not [sendHello]: that one carries a session, the version of a clip and the
     * capability flags of a peer, none of which a device without a key has any business claiming,
     * and the session is what the self-check and the dedup map key on, so an unpaired device
     * offering one would be enrolling itself into machinery it is not part of yet.
     */
    fun sendPairHello(ctx: Context) {
        sendJson(Wire.T_HELLO, Hello.pair(Node.name(), Node.type(ctx)).toJson())
    }

    /**
     * The control handshake: declare ourselves, then read what the peer declares back.
     *
     * Both directions matter: each end has to learn who the other is in order to tell two peers
     * apart, to notice that two addresses lead to one machine, or to notice that one of them leads
     * back here.
     *
     * Which is the last thing this does: **if the peer's session is ours, the connection is
     * dropped.** Both ends hold the same PSK and the same identity, so the handshake succeeds and
     * the node would otherwise enrol itself as a peer, broadcasting to itself and comparing versions
     * against its own clips. The user's declared own-addresses list catches the common spellings before a socket is ever
     * opened; this catches everything else, and is the authority.
     *
     * @return the peer's HELLO: the dialler's half of catch-up reads [Hello.clipTs] and
     *         [Hello.clipSha] from it to decide whether the peer is behind. Both ends send
     *         these fields, so both must consume them, or two devices can reconnect and never
     *         converge.
     * @throws SelfConnection when the peer turns out to be this device
     */
    fun hello(ctx: Context, clipTs: Long, clipSha: String?): Hello {
        sendHello(ctx, clipTs, clipSha)
        return readHello()
    }

    /**
     * Our half of the declaration.
     *
     * Separate from [readHello] because the two ends do them in opposite orders, and
     * the order is not a detail: the dialler declares first because it has nothing to wait for,
     * and the accepter answers, which means an accepted connection knows who the peer is
     * *before* it has to say anything.
     */
    fun sendHello(ctx: Context, clipTs: Long, clipSha: String?) {
        // Values, not a Context: Hello is the semantic layer and knows nothing about Android. The
        // two fields nothing else could supply are listenPort (an accepted connection cannot see
        // our listening port any other way) and onMyLan, which is the dialler's verdict on whether the
        // two are on one LAN. The accepter takes it as final, and so has none of its own to declare.
        val election = Node.election(ctx)
        val mine = Hello.control(Node.session(), me.device, Node.name(), election.type,
            election.persistent, Node.battery(ctx), clipTs, clipSha, if (inbound) null else onMyLan, listenPort,
            Node.maxText, Node.maxFile, Node.maxFileLocal)
        // Once per process, and here rather than at start-up because this is the only place a real
        // outgoing declaration exists: the thing being checked is what control() built, not a
        // reconstruction of it. See Hello.auditSent.
        mine.auditSent()
        sendJson(Wire.T_HELLO, mine.toJson())
    }

    /**
     * Read what the peer declares, and refuse it here if it cannot be talked to.
     *
     * Parsing is [Hello.parse]'s job; what is left here is everything that is about
     * *this connection* rather than about the message: the version gate, the fields that
     * become connection state, the check that the declared `device` is the one the handshake
     * proved, the self-check, and raising the read timeout now that the peer has proved it is one.
     *
     * @return the peer's declaration, for the fields only the caller cares about
     *         ([Hello.clipTs], [Hello.clipSha], and on an accepted connection
     *         [Hello.role] and [Hello.sha256])
     * @throws SelfConnection when the peer turns out to be this device
     */
    fun readHello(): Hello {
        val f = try {
            recv()
        } catch (e: EOFException) {
            throw refusedByPeer(e)
        } catch (e: SocketException) {
            throw refusedByPeer(e)
        }
        if (f.type != Wire.T_HELLO) throw IOException("expected HELLO, got frame type " + f.type)
        val theirs = Hello.parse(JSONObject(String(f.payload, StandardCharsets.UTF_8)))
        if (theirs.v != Wire.PROTOCOL_VERSION)
            throw OtherVersion(theirs.v)
        val them = PeerInfo.of(theirs, peerName, remote.port,
            if (inbound && theirs.has(Hello.K_LAN)) theirs.lan else onMyLan)
        declared = them
        socket.setSoTimeout(READ_TIMEOUT_MS)      // it has spoken; the short leash was for silence
        // A pairing exchange, not a peer: it enrols nothing, so it needs none of the checks below.
        // What it declared is in peerInfo all the same: its name and type are the only description of
        // the caller the provider has to put in front of the user before it hands the key over.
        if (Hello.ROLE_PAIR == theirs.role) return theirs
        // A peer link and a data connection both name the identity they come from, and the
        // handshake has already proved which identity that is. A declaration that disagrees is not
        // that device speaking.
        if (theirs.device != peerDevice)
            throw IOException("HELLO names device " + theirs.device + " but the handshake proved " + peerDevice)
        if (Hello.ROLE_DATA == theirs.role) return theirs
        theirs.audit(them.label)
        // Protocol 2's premise is that a peer can name itself, and everything downstream assumes it:
        // a link with no session cannot be deduplicated, cannot be recognised as this device, and
        // would sit outside the map that the heartbeat, the broadcast and the status all iterate,
        // running but reaching nobody. Refusing here is much easier to diagnose than that.
        if (them.session.isEmpty()) throw IOException("peer sent no session")
        if (them.session == Node.session()) throw SelfConnection(peerName)
        // Not refused: the other device holds a copy of this one's identity file, so the two share a
        // `device` and trust lists cannot tell them apart. Sessions still can, so the link works.
        if (remoteStatic.contentEquals(me.publicKey))
            Logger.w(them.label + " proved this device's own identity key; was identity.key copied" +
                " from here?")
        return theirs
    }

    /**
     * The peer closed before its HELLO. On a connection we dialled, the likeliest reason is the
     * one nothing else reports: the listener took our third handshake message, found it authenticated
     * under no key it accepts from us, and closed.
     */
    private fun refusedByPeer(e: IOException): IOException {
        return if (inbound) e else OtherKey(e)
    }

    /** The peer speaks another version of the protocol. */
    class OtherVersion internal constructor(theirs: Int) :
        IOException("protocol version mismatch (peer speaks $theirs, we speak ${Wire.PROTOCOL_VERSION})")

    /** The peer closed on our proof of the key, see [refusedByPeer]. */
    class OtherKey internal constructor(cause: IOException) :
        IOException("closed during the handshake (the peer may hold another key)", cause)

    /**
     * The peer reached by this connection turned out to be this device.
     *
     * Carries no address of its own: the dialler marks the target it was *dialling*, which
     * is the string its own map is keyed by, and not the name this connection happened to reach.
     * The two differ for a discovery target, and the one that stops the redial is the dialler's.
     */
    class SelfConnection internal constructor(target: String) : IOException("that is this device: $target")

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
         */
        class Dial(val psk: (ByteArray) -> ByteArray) : Keying()

        /** A pairing provider's one key, derived from the caller's ephemeral public key in message 1. */
        class AcceptOne(val psk: (ByteArray) -> ByteArray) : Keying()

        /** A link listener's keys worth trying for the identity message 3 proves, in order. */
        class AcceptAny(val psks: (ByteArray) -> List<ByteArray>) : Keying()
    }

    /**
     * Opens the channel: the handshake runs here, so a constructed Connection is an authenticated
     * one, whichever end opened it.
     *
     * @param keying   which key the handshake uses, and so also which end this is: [Keying.Dial] is
     *                 the end that opened the socket. A code-derived key for pairing is the whole of
     *                 what makes pairing possible without new machinery: confidentiality,
     *                 authentication and replay resistance all come along unchanged, and a caller
     *                 without the code fails at the handshake exactly as a wrong PSK does.
     * @param prologue [PROLOGUE_LINK] or [PROLOGUE_PAIR]
     * @param me       the identity this end proves
     * @param activity told of all that moves, except frames that [keepsQuiet]; null for
     *                 pairing, which keeps nobody awake
     */
    private constructor(
        keying: Keying, prologue: ByteArray, me: Node.Identity, maxFrame: Int, listenPort: Int,
        route: Route, ctx: Context?, net: Network?, activity: ActivityClock?,
    ) {
        this.activity = activity
        this.maxFrame = maxFrame
        this.listenPort = listenPort
        this.me = me
        this.inbound = keying !is Keying.Dial
        this.network = net
        this.handshakeDeadline = SystemClock.elapsedRealtime() + HANDSHAKE_TIMEOUT_MS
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
            val left = handshakeDeadline - SystemClock.elapsedRealtime()
            if (left <= 0) throw SocketTimeoutException("handshake did not finish in " + HANDSHAKE_TIMEOUT_MS / 1000 + "s")
            socket.setSoTimeout(left.toInt())
            val n = `in`.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException("closed during the handshake")
            off += n
        }
    }

    /**
     * From here on every frame goes out through an [Outbox], so that no caller waits for the peer.
     * For a link, once its HELLOs are exchanged: a handshake is a conversation, and a data connection
     * has a thread of its own whose pace the peer is meant to set.
     */
    internal fun queueSends() {
        outbox = Outbox { e ->
            if (!isClosed()) Logger.i("$peer: sending failed, closing the link: $e")
            shut()
        }
    }

    /**
     * Send one frame. On a link it is queued, and the only thing that fails here is a connection
     * that has closed; an error in the writing closes it.
     */
    fun send(type: Int, payload: ByteArray) {
        val q = outbox
        if (q == null) transmit(type, payload) else q.post { transmit(type, payload) }
    }

    /** Run `work` once every frame sent so far on this link is written. An error in it closes the link. */
    internal fun afterSends(work: () -> Unit) {
        val q = outbox ?: throw IllegalStateException("not a link")
        q.post(work)
    }

    /** Is there nothing on its way out? */
    internal fun sendsIdle(): Boolean = outbox?.isIdle() ?: true

    /** How long a link has had something to write without any of it getting out. */
    internal fun stuckFor(): Long = outbox?.stuckFor() ?: 0

    private fun transmit(type: Int, payload: ByteArray) {
        val pt = ByteArray(1 + payload.size)
        pt[0] = type.toByte()
        System.arraycopy(payload, 0, pt, 1, payload.size)
        synchronized(sendLock) {
            val ct = tx.seal(pt)
            val frame = ByteBuffer.allocate(4 + ct.size).putInt(ct.size).put(ct).array()
            write(type, frame, frame.size)
        }
    }

    /** The first `len` bytes of `frame`, a sealed frame of this type. Under [sendLock]. */
    private fun write(type: Int, frame: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val n = Math.min(PIECE, len - off)
            out.write(frame, off, n)
            off += n
            outbox?.progressed()
            if (!keepsQuiet(type)) activity?.touch()
        }
        out.flush()
    }

    /**
     * Does this end open the data connections for files on this link?
     *
     * Exactly one of the two must, and this is the rule that decides it:
     *
     * - if the peer **cannot** open them, we do, whoever dialled, since the PC is in exactly this
     *   position, having gained a client role for control connections and none for data ones;
     * - otherwise **the node that dialled** does. It has proved it can reach the other's
     *   listening port, which is precisely what a data connection needs, and the far end reaches
     *   the same verdict from the same two facts.
     *
     * Getting this wrong in either direction is a visible failure rather than an inefficiency:
     * both ends opening moves every file twice, and neither opening leaves a WANT unanswered
     * forever.
     */
    fun drivesTransfer(): Boolean {
        return !peerInfo.dataOut || !inbound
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
            if (chunkPlain == null) {
                chunkPlain = ByteArray(1 + 4 + Wire.CHUNK)
                chunkFrame = ByteArray(4 + 1 + 4 + Wire.CHUNK + 16)   // length prefix ‖ ciphertext ‖ tag
            }
            val plain = chunkPlain ?: throw NullPointerException("chunkPlain")
            val frame = chunkFrame ?: throw NullPointerException("chunkFrame")
            plain[0] = Wire.T_CHUNK.toByte()
            plain[1] = (index ushr 24).toByte(); plain[2] = (index ushr 16).toByte()
            plain[3] = (index ushr 8).toByte(); plain[4] = index.toByte()
            System.arraycopy(data, 0, plain, 5, len)
            val n = tx.sealInto(plain, 0, 5 + len, frame, 4)
            frame[0] = (n ushr 24).toByte(); frame[1] = (n ushr 16).toByte()
            frame[2] = (n ushr 8).toByte(); frame[3] = n.toByte()
            write(Wire.T_CHUNK, frame, 4 + n)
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

    /** Close at once, unless [finish] is about to: what it still has to write is the goodbye. */
    override fun close() {
        if (!leaving) shut()
    }

    /**
     * Take no more frames, and close once the queued ones are out or [LINGER_MS] have passed,
     * whichever comes first. Returns at once.
     */
    internal fun finish() {
        if (leaving || isClosed()) return
        val q = outbox
        if (q == null) {
            shut()
            return
        }
        leaving = true
        q.finish()
        val t = Thread({
            q.awaitDrained(LINGER_MS)
            shut()
        }, "clipsync-finish")
        t.isDaemon = true
        t.start()
    }

    internal fun isClosed(): Boolean = socket.isClosed

    private fun shut() {
        try { socket.close() } catch (ignored: IOException) {}
        outbox?.drop()
    }

    class Frame internal constructor(val type: Int, val payload: ByteArray)
}
