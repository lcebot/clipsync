package io.github.lcebot.clipsync

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.os.SystemClock

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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
        // ---- frame types, grouped by purpose.
        // No external release has shipped, so the numbering is free to be organised by purpose rather
        // than by the order types were added.

        // Session lifecycle.
        const val T_HELLO = 1

        /**
         * "I am closing this connection, and here is why", followed by `{reason}`.
         *
         * It exists because **a close without one becomes a loop**, and that failure needs no
         * network trouble to trigger. When a duplicate link is dropped, the far side sees nothing but a
         * disconnect, its reconnect logic fires, and it rebuilds exactly the link that was discarded, so
         * that link can then be discarded again. A peer that receives BYE does not schedule a redial.
         */
        const val T_BYE = 2
        const val T_PING = 3
        const val T_PONG = 4

        /**
         * The `BYE` reason a device sends as it goes to sleep, and the one that does not mean
         * "this link was redundant".
         *
         * The two must not be confused, because they ask for opposite things: a duplicate tells the
         * peer to defer to the link that won, while an idle peer has no winning link to defer to and
         * wants to be left alone until it dials out again. It lives here, beside the frame type, because
         * both ends compare against it and neither owns it.
         */
        const val BYE_IDLE = "idle"

        // Key rotation: the PSK is replaced on a schedule, and both ends accept the outgoing key for a
        // while so the changeover is invisible. Keys holds the arithmetic.
        /**
         * Sent after HELLO on a control connection, carrying this device's key schedule: `{psk,
         * since, next}`. Both ends send one if rotation is enabled; the receiver reconciles with
         * [Keys.betterNext] and persists the result.
         */
        const val T_KEYS = 5

        // Clipboard.
        const val T_CLIP = 6

        // File transfer.
        const val T_OFFER = 7
        const val T_WANT = 8
        const val T_HAVE = 9
        const val T_SKIP = 10
        const val T_CHUNK = 11
        const val T_PULL = 12
        const val T_END = 13
        const val T_ABORT = 14

        // Pairing: getting the PSK onto a second device without typing 64 hex characters into it. The
        // channel is an ordinary one keyed by a nine-digit code instead of the PSK; see Pairing.
        /**
         * The joiner sends `PAIR_ASK` to the provider, "give me the key", and the provider sends
         * `PAIR_KEY` back with it. What each end sends and when, and the rest of a pairing
         * window's rules, are the table beside `T_PAIR_ASK` in `windows/clipsync/network/channel.py`,
         * which [Pairing], [PairProvider] and [PairJoiner] follow.
         *
         * Ordinary frames on an ordinary channel, reached after an ordinary handshake and an ordinary
         * `HELLO`; only the key differs. Nothing here is allowed to be parsed before a key has
         * been proven: a pairing frame sent instead of HELLO, ahead of any authentication, would open a
         * parsing path an unproven caller could reach on an open port. Varying the key and adding a role
         * costs nothing by comparison, and keeps that one rule intact.
         */
        const val T_PAIR_ASK = 15
        const val T_PAIR_KEY = 16

        // Relay coordination: a node that cannot reach a sender directly asks a peer that can to hold
        // the file and offer it on.
        /**
         * The waiter sends `RELAY_ASK` to the relay, "I am waiting for this sha; offer it to me
         * when you have it." The relay sends `RELAY_OK` back to the waiter, "accepted." The relay
         * sends `RELAY_NO` back to the waiter, "declined", with a reason: `busy` (retryable)
         * or `refused` (final: opted out, over the size limit, or battery too low).
         */
        const val T_RELAY_ASK = 17
        const val T_RELAY_OK = 18
        const val T_RELAY_NO = 19

        // Peer roster exchange: a node tells each direct peer about its other direct peers, so every
        // node knows the 2-hop neighbourhood and can build a complete OFFER `to`.
        const val T_PEERS = 20

        /**
         * 2: HELLO is exchanged in both directions and carries the session, type, persistence and
         * battery bucket (see [Hello]). A clean break rather than a tolerated one, which is this
         * project's standing rule for protocol changes, because the two ends ship together, so a version
         * mismatch is refused with a plain message instead of being worked around. A version 1 peer
         * cannot name itself, and a peer that cannot name itself cannot be deduplicated or recognised
         * as self.
         *
         * 3: HELLO also carries `port` and `data_out`, and every device listens.
         *
         * The bump is not bookkeeping. The two new fields have defaults, so a version-2 peer would
         * connect and work, and then answer a WANT by opening its own data connections at the same
         * moment as this end opens its, because the rule that stops that is the field it does not send.
         * Every file would move twice. A failure a version check turns into one refused connection with
         * a plain message is worth a version number; both ends are updated together regardless.
         *
         * 5: the clipboard hash is taken over **newline-normalised** text (CRLF read as LF), OFFER
         * headers carry `forwarded`, and RELAY_ASK carries `size`. The first of those is why
         * this is a version and not three optional fields: the sha is a value on the wire that both ends
         * compute independently, so a peer using the other rule does not degrade, it disagrees; every
         * clip containing a Windows line ending would be dropped as corrupt, silently from the user's
         * side. The two ends ship together, so a refused handshake with a plain message is the cheapest
         * way for a mismatched pair to say so.
         *
         * 6: a clip may be a group of files. Each member is offered with `bundle`, `index`,
         * `count` and `total`, and any offer may carry `limit_waived`. A version-5 peer would take
         * every member for a clip of its own, so each would replace the one before on its clipboard;
         * refusing it is better.
         */
        const val PROTOCOL_VERSION = 6

        /** Chunk size (CHUNK frames carry u32 index ‖ bytes); also the largest frame anyone buffers. */
        const val CHUNK = 512 * 1024

        fun chunks(size: Long): Int {
            return Math.max(1L, (size + CHUNK - 1) / CHUNK).toInt()
        }

        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val MDNS_CONNECT_TIMEOUT_MS = 3_000   // LAN: fail fast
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

        // Discovered LAN instances live in the service's own map, refreshed by a scheduled browse, not
        // cached here: a single cached address could not represent several peers at once, and could not
        // notice one of them leaving.

        /**
         * When bytes last moved over any connection, in either direction, on
         * [SystemClock.elapsedRealtime]. It is what tells a device whose screen is off whether anything
         * still goes on; see [FileExchange.movedAt].
         *
         * Kept per piece of a frame and not per frame, because a chunk or a large text can take longer
         * than any allowance to cross a slow link. A [keepsQuiet] frame does not count.
         */
        @Volatile
        internal var movedAt = 0L
            private set

        /** How much of a frame is written at once, and the longest one whose arrival is not looked into. */
        private const val PIECE = 32 * 1024

        /**
         * Frames that say something about the link and carry nothing over it. A peer's PING comes for as
         * long as its link is open, so counting it as movement could keep a sleeping device awake.
         */
        private fun keepsQuiet(type: Int): Boolean = type == T_PING || type == T_PONG || type == T_BYE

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
         * peers. [connectDirect] still tries every address *that one name* resolves to,
         * which is the only sense in which alternatives exist here.
         */
        fun toPeer(ctx: Context, cfg: Config, peer: String, net: Network?): Connection {
            val keying = dialling(cfg)
            return closingOnFailure(connectDirect(peer, cfg.port, net)) { s ->
                Connection(keying, PROLOGUE_LINK, Node.identity(ctx), cfg.maxFrame(), cfg.port,
                    Route(s, Via.DIRECT, peer), ctx, net)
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
        internal fun accept(ctx: Context, cfg: Config, trust: TrustList, s: Socket, net: Network?): Connection {
            if (cfg.keys.accepted().isEmpty()) throw IOException("no usable key to authenticate with")
            return Connection(Keying.AcceptAny { remoteStatic -> trust.candidates(cfg.keys, remoteStatic) },
                PROLOGUE_LINK, Node.identity(ctx), cfg.maxFrame(), cfg.port,
                Route(s, Via.INBOUND, callerOf(s)), ctx, net)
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
        fun toInstance(ctx: Context, cfg: Config, inst: Mdns.Instance, net: Network?): Connection {
            if (inst.addrs.isEmpty()) throw IOException("mdns: " + inst.name + " advertised no usable address")
            val addrs = OnLink.sort(ctx, net, inst.addrs) { it.address }
            val keying = dialling(cfg)
            return closingOnFailure(race(addrs, MDNS_CONNECT_TIMEOUT_MS, net)) { s ->
                Connection(keying, PROLOGUE_LINK, Node.identity(ctx), cfg.maxFrame(), cfg.port,
                    Route(s, Via.MDNS, inst.name), ctx, net)
            }
        }

        /**
         * A data connection to a known address (opened by the transfer workers, several in parallel).
         *
         * Opened only by the end that [drivesTransfer] names, and aimed at the peer's
         * declared listening port rather than at the control socket's remote port.
         */
        fun data(cfg: Config, control: Connection, sha256: String, name: String): Connection {
            // The peer's LISTENING port, not the port of the control socket. On a connection we opened
            // they are the same number; on one we accepted, the control socket's is the ephemeral source
            // port of the peer's dial and connecting to it reaches nothing at all.
            val to = InetSocketAddress(control.remote.address, control.peerPort)
            val s = connectTo(to, if (control.lanPeer) MDNS_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS,
                control.network)
            return closingOnFailure(s) {
                val c = Connection(dialling(cfg), PROLOGUE_LINK, control.me, cfg.maxFrame(), cfg.port,
                    Route(s, control.via, "data"), null, control.network)
                // The handshake is over once its third message is out: the peer sends no HELLO back,
                // and its first frame waits on the file, a chunk read from wherever it lives, which
                // is no reason to call it silent.
                c.setSoTimeout(READ_TIMEOUT_MS)
                // Copied from the control connection rather than left to the constructor's guess. A
                // data connection is built with ctx == null, so the constructor can only fall back to
                // "did the link come up over mDNS", which says true for an mdns link and false for a
                // `direct` or `inbound` one even when the peer is a hop away on the same LAN. Nothing
                // reads it on a data connection today, and a wrong answer waiting for its first reader
                // is worse than no answer: the control connection settled this during its handshake,
                // so take its verdict.
                c.lanPeer = control.lanPeer
                // The session is here so an accepting peer can tell whose transfer this is; the sha
                // names which file. Everything a peer link declares is deliberately absent: see
                // Hello.data.
                c.sendJson(T_HELLO, Hello.data(Node.session(), c.me.device, name, sha256).toJson())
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
         * [connectPair] opened.
         *
         * `maxFrame` is small on purpose: a pairing channel carries two short JSON frames and
         * nothing else.
         */
        fun pairTo(ctx: Context, s: Socket, key: (ByteArray) -> ByteArray, net: Network?): Connection {
            return closingOnFailure(s) {
                val c = Connection(Keying.Dial(key), PROLOGUE_PAIR, Node.identity(ctx), PAIR_MAX_FRAME, 0,
                    Route(s, Via.PAIR, s.remoteSocketAddress.toString()), null, net)
                // The provider's answer waits on a person reading a dialog (PairProvider.ASK_TIMEOUT_MS),
                // so the short leash ends with the handshake.
                c.setSoTimeout(READ_TIMEOUT_MS)
                c
            }
        }

        /**
         * The joiner's connect, apart from [pairTo]'s handshake: only this half may be retried on
         * another address, because a handshake that fails has spent one of the provider's tries.
         * Bound to the network the browse ran on, like every other connect here: the address came
         * from a LAN advertisement, and a phone whose default route is cellular would otherwise send
         * a private address out of the modem and wait for the timeout.
         */
        fun connectPair(addr: InetSocketAddress, net: Network?): Socket {
            return connectTo(addr, MDNS_CONNECT_TIMEOUT_MS, net)
        }

        fun pairAccept(ctx: Context, s: Socket, key: (ByteArray) -> ByteArray): Connection {
            return Connection(Keying.AcceptOne(key), PROLOGUE_PAIR, Node.identity(ctx), PAIR_MAX_FRAME, 0,
                Route(s, Via.PAIR, callerOf(s)), null, null)
        }

        /** Two short JSON frames is all a pairing channel ever carries. */
        private const val PAIR_MAX_FRAME = 4096

        /**
         * Resolve fresh every time, because the address behind a name can move, which is the whole point
         * of a dynamic one; race its addresses, IPv6 first and the two families in turn, so a family
         * that is announced here but does not work costs one stagger rather than a timeout per address.
         * A literal is returned by getAllByName without a lookup, so an address entered directly costs
         * nothing extra here.
         */
        private fun connectDirect(host: String, port: Int, net: Network?): Socket {
            // Resolved on the network too, when there is one: the default resolver can answer from a
            // different interface's DNS than the one the socket will use, which on a phone with Wi-Fi
            // and cellular both up is how a LAN name resolves to nothing.
            val all: Array<InetAddress> = if (net != null) net.getAllByName(host) else InetAddress.getAllByName(host)
            val (v6, v4) = all.partition { it is Inet6Address }
            val addrs = ArrayList<InetSocketAddress>()
            for (i in 0 until Math.max(v6.size, v4.size)) {
                if (i < v6.size) addrs.add(InetSocketAddress(v6[i], port))
                if (i < v4.size) addrs.add(InetSocketAddress(v4[i], port))
            }
            return race(addrs, CONNECT_TIMEOUT_MS, net)
        }

        private val RACE_POOL: ExecutorService = Executors.newCachedThreadPool { r ->
            val t = Thread(r, "clipsync-race")
            t.isDaemon = true
            t
        }
        private const val RACE_STAGGER_MS = 250

        /**
         * Happy-Eyeballs style: start a connect to each address in order, [RACE_STAGGER_MS]
         * apart, return the first that succeeds and close the rest. The addresses are several routes
         * to one peer, never several peers.
         *
         * One deadline for the whole race, not one per address, so the total wait stays near the
         * stagger times n plus the timeout: a deadline each would add up, and eight adapters on one PC
         * would block the dialler thread for most of a minute for a peer that is simply not there.
         */
        private fun race(addrs: List<InetSocketAddress>, timeoutMs: Int, net: Network?): Socket {
            if (addrs.isEmpty()) throw IOException("no address to connect to")
            if (addrs.size == 1) return connectTo(addrs[0], timeoutMs, net)
            val first = CompletableFuture<Socket>()
            val trying = AtomicInteger(addrs.size)
            for ((i, addr) in addrs.withIndex()) {
                RACE_POOL.execute {
                    try {
                        Thread.sleep(i.toLong() * RACE_STAGGER_MS)
                        if (!first.isDone) {
                            val s = connectTo(addr, timeoutMs, net)
                            // Late: don't leave a half-open client on the peer.
                            if (!first.complete(s)) s.close()
                        }
                    } catch (e: Exception) {
                        // The last failure ends the race, and is the one reported.
                        if (trying.decrementAndGet() == 0) first.completeExceptionally(e)
                    }
                }
            }
            try {
                return first.get(RACE_STAGGER_MS.toLong() * addrs.size + timeoutMs + 1000, TimeUnit.MILLISECONDS)
            } catch (e: ExecutionException) {
                val cause = e.cause
                throw cause as? IOException ?: IOException(cause.toString(), cause)
            } catch (e: Exception) {             // out of time, or interrupted
                if (e is InterruptedException) Thread.currentThread().interrupt()
                // An address that won in the instant this gave up has nobody else to close it.
                if (!first.completeExceptionally(e)) first.thenAccept { s -> s.close() }
                throw IOException("no address answered", e)
            }
        }

        /**
         * @param net the network to pin this socket to, or null to use the default route. Binding must
         *            happen before the connect, which is why it is here and not in the constructor.
         */
        private fun connectTo(addr: InetSocketAddress, timeoutMs: Int, net: Network?): Socket {
            val s = Socket()
            try {
                if (net != null) net.bindSocket(s)
                s.connect(addr, timeoutMs)
                return s
            } catch (e: IOException) {
                try { s.close() } catch (ignored: IOException) {}
                throw e
            }
        }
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
     * it can do, and it is why [peerPort] exists: an accepted socket's remote port is the
     * peer's ephemeral source port, so the listening port has to be declared rather than observed.
     */
    val inbound: Boolean

    /** Human-readable peer: listed address or mDNS service name, plus the address actually used. */
    val peer: String

    /** Just the name part: the listed address, or the advertised mDNS service name. */
    val peerName: String

    /** What the peer calls itself, once it has said so in HELLO; the address until then. */
    var peerLabel: String

    /**
     * True when the peer is on our LAN: reached via mDNS, or its address is on one of the prefixes
     * of the network we are using. Decides which file-size limit applies (sent in HELLO too).
     *
     * Mutable, because an accepted connection learns it from the peer's HELLO and the
     * HELLO arrives after the constructor. Taking the dialler's word rather than re-deciding is
     * deliberate and is what the PC does: both ends must hold the *same* value,
     * because link dedup prefers the LAN link over the internet one and two ends that disagree
     * about which link is which can pick opposite winners and close both.
     *
     * On a data connection it is not decided here at all: [data] copies the control
     * connection's value over the constructor's guess, because a data connection has no Context to
     * answer [OnLink] with and `via` alone would call a LAN peer remote on every link
     * that did not come up over mDNS.
     */
    @Volatile
    var lanPeer: Boolean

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

    // ---- what the peer declared in its HELLO (protocol 2 onwards; see Hello). Set by readHello().
    /** The peer's session. The key for link dedup, OFFER recipients and priority tie-breaks. */
    var peerSession: String? = null

    /** `pc` | `tablet` | `phone`. */
    var peerType: String = "?"

    /** Whether the peer can hold a connection while idle, a capability it declares, not a guess. */
    var peerPersistent = false

    /** `mains` | `high` | `medium` | `low`. */
    var peerBattery: String = "medium"

    /** The file limits the peer keeps for itself, from its HELLO; 0 before that. */
    var peerMaxFile: Long = 0
    var peerMaxFileLocal: Long = 0

    /**
     * The largest text the peer takes, in bytes, from its HELLO; 0 before that. Its frame
     * limit follows from the same setting, so a larger text sent anyway would cost the link.
     */
    var peerMaxText: Long = 0

    /**
     * Where the peer listens, from its HELLO; the port of [remote] until it says.
     *
     * Needed only on an accepted connection, and needed badly there: data connections go to the
     * peer's *listening* port, and the one visible on an accepted socket is the ephemeral
     * source port of its dial, which reaches nothing. On a connection we opened the two are the same
     * number, so this changes nothing in that direction.
     */
    var peerPort: Int

    /**
     * Whether the peer can open data connections of its own.
     *
     * A file's bytes move over separate connections, and **exactly one** of the two nodes must
     * open them: both opening transfers the file twice, neither opening transfers it not at all.
     * Which end that is is not a structural constant, since every node can in principle dial and
     * accept, so it is a negotiation rather than a fixed role: both ends declare `true` here, and the
     * rule that actually decides who opens the connection is "whoever dialled drives", computed by
     * [drivesTransfer]. The field stays because the negotiation is real: an end that cannot
     * dial out says so, and the other one takes the job.
     */
    var peerDataOut = false

    /**
     * Our half of a pairing declaration: who is asking, and nothing that only a configured node has.
     *
     * Deliberately not [sendHello]: that one carries a session, the version of a clip and the
     * capability flags of a peer, none of which a device without a key has any business claiming,
     * and the session is what the self-check and the dedup map key on, so an unpaired device
     * offering one would be enrolling itself into machinery it is not part of yet.
     */
    fun sendPairHello(ctx: Context) {
        sendJson(T_HELLO, Hello.pair(Node.name(), Node.type(ctx)).toJson())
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
        // our listening port any other way) and lanPeer, which is this end's verdict on whether the
        // two are on one LAN and which the accepter takes as final.
        val election = Node.election(ctx)
        val mine = Hello.control(Node.session(), me.device, Node.name(), election.type,
            election.persistent, Node.battery(ctx), clipTs, clipSha, lanPeer, listenPort,
            Node.maxText, Node.maxFile, Node.maxFileLocal)
        // Once per process, and here rather than at start-up because this is the only place a real
        // outgoing declaration exists: the thing being checked is what control() built, not a
        // reconstruction of it. See Hello.auditSent.
        mine.auditSent()
        sendJson(T_HELLO, mine.toJson())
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
        if (f.type != T_HELLO) throw IOException("expected HELLO, got frame type " + f.type)
        val theirs = Hello.parse(JSONObject(String(f.payload, StandardCharsets.UTF_8)))
        if (theirs.v != PROTOCOL_VERSION)
            throw IOException("protocol version mismatch (peer speaks " + theirs.v +
                ", we speak " + PROTOCOL_VERSION + ")")
        peerSession = theirs.session
        peerType = theirs.type
        peerPersistent = theirs.persistent
        peerBattery = theirs.battery
        // Only if it said: a peer that omits the field leaves us with the remote port we already
        // have, which is the right number on a connection we opened.
        if (theirs.has(Hello.K_PORT)) peerPort = theirs.port
        peerDataOut = theirs.dataOut
        peerMaxText = theirs.maxText
        peerMaxFile = theirs.maxFile
        peerMaxFileLocal = theirs.maxFileLocal
        if (!theirs.name.isEmpty()) peerLabel = theirs.name
        socket.setSoTimeout(READ_TIMEOUT_MS)      // it has spoken; the short leash was for silence
        // A pairing exchange, not a peer: it enrols nothing, so it needs none of the checks below.
        // It still filled peerLabel and peerType above, and those two are the only description of
        // the caller the provider has to put in front of the user before it hands the key over.
        if (Hello.ROLE_PAIR == theirs.role) return theirs
        // A peer link and a data connection both name the identity they come from, and the
        // handshake has already proved which identity that is. A declaration that disagrees is not
        // that device speaking.
        if (theirs.device != peerDevice)
            throw IOException("HELLO names device " + theirs.device + " but the handshake proved " + peerDevice)
        if (Hello.ROLE_DATA == theirs.role) return theirs
        theirs.audit(peerLabel)
        // Protocol 2's premise is that a peer can name itself, and everything downstream assumes it:
        // a link with no session cannot be deduplicated, cannot be recognised as this device, and
        // would sit outside the map that the heartbeat, the broadcast and the status all iterate,
        // running but reaching nobody. Refusing here is much easier to diagnose than that.
        val session = peerSession
        if (session == null || session.isEmpty()) throw IOException("peer sent no session")
        if (session == Node.session()) throw SelfConnection(peerName)
        // Not refused: the other device holds a copy of this one's identity file, so the two share a
        // `device` and trust lists cannot tell them apart. Sessions still can, so the link works.
        if (remoteStatic.contentEquals(me.publicKey))
            Logger.w(peerLabel + " proved this device's own identity key; was identity.key copied" +
                " from here?")
        // On an accepted connection the dialler's verdict is the one that counts (see lanPeer). The
        // `has` test is what distinguishes "the peer says we are not on one LAN" from "the peer said
        // nothing", which are different answers and must not collapse into false.
        if (inbound && theirs.has(Hello.K_LAN)) lanPeer = theirs.lan
        return theirs
    }

    /**
     * The peer closed before its HELLO. On a connection we dialled, the likeliest reason is the
     * one nothing else reports: the listener took our third handshake message, found it authenticated
     * under no key it accepts from us, and closed.
     */
    private fun refusedByPeer(e: IOException): IOException {
        return if (inbound) e else IOException("closed during the handshake (the peer may hold another key)", e)
    }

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
     */
    private constructor(
        keying: Keying, prologue: ByteArray, me: Node.Identity, maxFrame: Int, listenPort: Int,
        route: Route, ctx: Context?, net: Network?,
    ) {
        this.maxFrame = maxFrame
        this.listenPort = listenPort
        this.me = me
        this.inbound = keying !is Keying.Dial
        this.network = net
        this.handshakeDeadline = SystemClock.elapsedRealtime() + HANDSHAKE_TIMEOUT_MS
        socket = route.socket
        via = route.via
        remote = socket.remoteSocketAddress as InetSocketAddress
        // The right answer for a connection we opened, and a placeholder for one we accepted until
        // its HELLO corrects it.
        peerPort = remote.port
        peerName = route.peer
        peerLabel = peerName
        peer = "$peerName [$remote]"
        lanPeer = via == Via.MDNS || OnLink.isPrivate(socket.inetAddress) ||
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
            if (left <= 0) throw IOException("handshake did not finish in " + HANDSHAKE_TIMEOUT_MS / 1000 + "s")
            socket.setSoTimeout(left.toInt())
            val n = `in`.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException("closed during the handshake")
            off += n
        }
    }

    /** Orders candidates so that addresses on one of the phone's own prefixes come first. */
    internal object OnLink {
        fun mine(ctx: Context, net: Network?): List<LinkAddress> {
            val mine = ArrayList<LinkAddress>()
            val cm: ConnectivityManager? = ctx.getSystemService(ConnectivityManager::class.java)
            val lp: LinkProperties? = if (cm != null && net != null) cm.getLinkProperties(net) else null
            if (lp != null) mine.addAll(lp.linkAddresses)
            return mine
        }

        fun isOnLink(ctx: Context, net: Network?, a: InetAddress?): Boolean {
            return a != null && onLink(a, mine(ctx, net))
        }

        /**
         * An address that only ever names a device on a local network: IPv4 private and link-local
         * ranges, IPv6 unique local (fc00::/7) and link-local, and loopback. The PC judges a link by
         * the same rule. It covers a direct address on another subnet of the same network, which
         * the prefix test above does not.
         */
        fun isPrivate(a: InetAddress?): Boolean {
            if (a == null) return false
            if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress) return true
            return a is Inet6Address && (a.address[0].toInt() and 0xfe) == 0xfc
        }

        /**
         * The candidates with the on-link ones first, each group in its given order. Ordinary
         * discovery and the pairing joiner both dial in this order, so a PC's virtual adapters cost
         * neither of them a connect timeout ahead of its real one.
         */
        fun <T> sort(ctx: Context, net: Network?, `in`: List<T>, addr: (T) -> InetAddress): List<T> {
            val mine = mine(ctx, net)
            val first = ArrayList<T>()
            val rest = ArrayList<T>()
            for (c in `in`) (if (onLink(addr(c), mine)) first else rest).add(c)
            first.addAll(rest)
            return first
        }

        fun onLink(a: InetAddress, mine: List<LinkAddress>): Boolean {
            val x = a.address
            for (la in mine) {
                val y = la.address.address
                if (y.size != x.size) continue
                val bits = la.prefixLength
                if (a is Inet6Address && a.isLinkLocalAddress) return true   // fe80:: is by definition on-link
                var same = true
                var i = 0
                while (i < bits && same) {
                    val mask = 0x80 shr (i and 7)
                    same = ((x[i shr 3].toInt() xor y[i shr 3].toInt()) and mask) == 0
                    i++
                }
                if (same) return true
            }
            return false
        }
    }

    fun send(type: Int, payload: ByteArray) {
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
            if (!keepsQuiet(type)) movedAt = SystemClock.elapsedRealtime()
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
        return !peerDataOut || !inbound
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
                chunkPlain = ByteArray(1 + 4 + CHUNK)
                chunkFrame = ByteArray(4 + 1 + 4 + CHUNK + 16)   // length prefix ‖ ciphertext ‖ tag
            }
            val plain = chunkPlain ?: throw NullPointerException("chunkPlain")
            val frame = chunkFrame ?: throw NullPointerException("chunkFrame")
            plain[0] = T_CHUNK.toByte()
            plain[1] = (index ushr 24).toByte(); plain[2] = (index ushr 16).toByte()
            plain[3] = (index ushr 8).toByte(); plain[4] = index.toByte()
            System.arraycopy(data, 0, plain, 5, len)
            val n = tx.sealInto(plain, 0, 5 + len, frame, 4)
            frame[0] = (n ushr 24).toByte(); frame[1] = (n ushr 16).toByte()
            frame[2] = (n ushr 8).toByte(); frame[3] = n.toByte()
            write(T_CHUNK, frame, 4 + n)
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
        if (len < 17 || len > maxFrame) throw IOException("bad frame length $len")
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
            if (len > PIECE) movedAt = SystemClock.elapsedRealtime()
        }
        val f = frameOf(pt, rx.openInto(ct, 0, len, pt, 0))
        if (!keepsQuiet(f.type)) movedAt = SystemClock.elapsedRealtime()
        return f
    }

    /** The frame in the first `n` bytes of `pt`, with its payload copied out of the shared buffer. */
    private fun frameOf(pt: ByteArray, n: Int): Frame {
        return Frame(pt[0].toInt() and 0xff, pt.copyOfRange(1, n))
    }

    override fun close() {
        try { socket.close() } catch (ignored: IOException) {}
    }

    class Frame internal constructor(val type: Int, val payload: ByteArray)
}
