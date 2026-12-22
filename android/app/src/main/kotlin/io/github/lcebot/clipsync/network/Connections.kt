package io.github.lcebot.clipsync.network

import android.content.Context
import android.net.Network
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.security.Node
import io.github.lcebot.clipsync.security.TrustList

import java.io.IOException
import java.net.Socket
import java.net.SocketAddress
import java.nio.charset.StandardCharsets

/**
 * Every way a [SecureChannel] is opened: to a peer that is listed or was discovered, from one that dialled
 * this device, for the bytes of a file, and at both ends of a pairing. They differ in the key, the prologue,
 * the size of a frame and what the read timeout starts as, and in nothing else.
 */
internal object Connections {
    /** The prologue of every control and data connection. */
    private val PROLOGUE_LINK = "clipsync link".toByteArray(StandardCharsets.US_ASCII)

    /**
     * The prologue of a pairing connection. Its own, so a pairing handshake can never be taken
     * for a link's. The protocol version is deliberately in neither: a mismatch has to reach the
     * HELLO to be reported as one, and in pairing it must not be counted as a wrong code.
     */
    private val PROLOGUE_PAIR = "clipsync pair".toByteArray(StandardCharsets.US_ASCII)

    /** An ordinary link's dialler always offers its current key, whatever it holds besides. */
    private fun dialling(cfg: Config): SecureChannel.Keying {
        val psk = cfg.psk
        return SecureChannel.Keying.Dial { psk }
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
    ): SecureChannel {
        val keying = dialling(cfg)
        return closingOnFailure(Dialing.toHost(peer, cfg.port, net)) { s ->
            SecureChannel(keying, PROLOGUE_LINK, Node.identity(ctx), cfg.maxFrame(),
                SecureChannel.Route(s, SecureChannel.Via.DIRECT, peer), ctx, net, activity)
        }
    }

    /**
     * Finish opening a connection on a socket we connected, closing the socket if any of it fails.
     *
     * Until [open] returns there is no channel for a caller to close, so a handshake that
     * throws would otherwise leave the socket open, and the peer's accept worker with it.
     */
    private inline fun closingOnFailure(s: Socket, open: (Socket) -> SecureChannel): SecureChannel {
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
     * one authenticated is [SecureChannel.matchedSecret].
     */
    internal fun accept(
        ctx: Context, cfg: Config, trust: TrustList, activity: ActivityClock, s: Socket, net: Network?,
    ): SecureChannel {
        if (cfg.keys.accepted().isEmpty()) throw IOException("no usable key to authenticate with")
        return SecureChannel(SecureChannel.Keying.AcceptAny { remoteStatic -> trust.candidates(cfg.keys, remoteStatic) },
            PROLOGUE_LINK, Node.identity(ctx), cfg.maxFrame(),
            SecureChannel.Route(s, SecureChannel.Via.INBOUND, callerOf(s)), ctx, net, activity)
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
    ): SecureChannel {
        val keying = dialling(cfg)
        return closingOnFailure(Dialing.toInstance(ctx, inst, net)) { s ->
            SecureChannel(keying, PROLOGUE_LINK, Node.identity(ctx), cfg.maxFrame(),
                SecureChannel.Route(s, SecureChannel.Via.MDNS, inst.name), ctx, net, activity)
        }
    }

    /**
     * A data connection to a known address (opened by the transfer workers, several in parallel).
     *
     * Opened only by the end that [LinkConnection.drivesTransfer] names, and aimed at the peer's
     * declared listening port rather than at the control socket's remote port.
     */
    fun data(cfg: Config, control: LinkConnection, sha256: String, name: String): SecureChannel {
        return closingOnFailure(Dialing.toPort(control)) { s ->
            val c = SecureChannel(dialling(cfg), PROLOGUE_LINK, control.me, cfg.maxFrame(),
                SecureChannel.Route(s, control.via, "data"), null, control.network, control.activity)
            // The handshake is over once its third message is out: the peer sends no HELLO back,
            // and its first frame waits on the file, a chunk read from wherever it lives, which
            // is no reason to call it silent.
            c.setSoTimeout(SecureChannel.READ_TIMEOUT_MS)
            // The sha names which file this is for, and the handshake says whose transfer it is.
            // Everything a peer link declares is deliberately absent: see Hello.data.
            c.sendJson(Wire.T_HELLO, Hello.data(c.me.device, name, sha256).toJson())
            c
        }
    }

    /**
     * The two ends of a pairing channel: the same machinery with a code-derived key.
     *
     * Neither takes a [Config], and that is not tidiness; a device being paired has no
     * usable configuration yet, which is the whole reason it is being paired. The things a
     * channel actually needs are a key and a frame cap; a Config is merely where an ordinary link
     * finds them. The key is a function of an ephemeral public key
     * (see [Pairing.channelKey]): the joiner's own, which `pairTo` passes once message 1 is out,
     * and the same one as the provider receives it in message 1. `pairTo` takes a socket that
     * [Dialing.toPairing] opened.
     *
     * `maxFrame` is small on purpose: a pairing channel carries two short JSON frames and
     * nothing else.
     */
    fun pairTo(ctx: Context, s: Socket, key: (ByteArray) -> ByteArray, net: Network?): SecureChannel {
        return closingOnFailure(s) {
            // The provider serves one device at a time, and may be asking about another one first.
            val keying = SecureChannel.Keying.Dial(PairProvider.ASK_TIMEOUT_MS, key)
            val c = SecureChannel(keying, PROLOGUE_PAIR, Node.identity(ctx), PAIR_MAX_FRAME,
                SecureChannel.Route(s, SecureChannel.Via.PAIR, s.remoteSocketAddress.toString()), null, net, null)
            // The provider's answer waits on a person reading a dialog (PairProvider.ASK_TIMEOUT_MS),
            // so the short leash ends with the handshake.
            c.setSoTimeout(SecureChannel.READ_TIMEOUT_MS)
            c
        }
    }

    fun pairAccept(ctx: Context, s: Socket, key: (ByteArray) -> ByteArray): SecureChannel {
        return SecureChannel(SecureChannel.Keying.AcceptOne(key), PROLOGUE_PAIR, Node.identity(ctx), PAIR_MAX_FRAME,
            SecureChannel.Route(s, SecureChannel.Via.PAIR, callerOf(s)), null, null, null)
    }

    /** Two short JSON frames is all a pairing channel ever carries. */
    private const val PAIR_MAX_FRAME = 4096
}
