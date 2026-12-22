package io.github.lcebot.clipsync.network

import android.content.Context
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.security.Node

import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.nio.charset.StandardCharsets

import org.json.JSONObject

/**
 * Who is at the other end of a [SecureChannel], as it says in its [Hello], which [readHello] has checked
 * against what the handshake proved.
 *
 * Whoever opens a link or accepts a connection reads the HELLO before anything else. A connection this end
 * opens for data or for pairing never has one, because the peer sends no HELLO back on it.
 *
 * @param hello what it declared
 * @param info  the same as this end takes it, for the life of the connection
 */
class Introduction internal constructor(val hello: Hello, val info: PeerInfo) {
    /** The peer speaks another version of the protocol. */
    class OtherVersion internal constructor(theirs: Int) :
        IOException("protocol version mismatch (peer speaks $theirs, we speak ${Wire.PROTOCOL_VERSION})")

    /** The peer closed on our proof of the key, see [readHello]. */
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
}

/**
 * Our half of a pairing declaration: who is asking, and nothing that only a configured node has.
 *
 * Deliberately not [sendHello]: that one carries a session, the version of a clip and the
 * capability flags of a peer, none of which a device without a key has any business claiming,
 * and the session is what the self-check and the dedup map key on, so an unpaired device
 * offering one would be enrolling itself into machinery it is not part of yet.
 */
internal fun SecureChannel.sendPairHello(ctx: Context) {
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
 * @param listenPort see [sendHello]
 * @return the peer's HELLO: the dialler's half of catch-up reads [Hello.clipTs] and
 *         [Hello.clipSha] from it to decide whether the peer is behind. Both ends send
 *         these fields, so both must consume them, or two devices can reconnect and never
 *         converge.
 * @throws Introduction.SelfConnection when the peer turns out to be this device
 */
internal fun SecureChannel.hello(ctx: Context, listenPort: Int, clipTs: Long, clipSha: String?): Introduction {
    sendHello(ctx, listenPort, clipTs, clipSha)
    return readHello()
}

/**
 * Our half of the declaration.
 *
 * Separate from [readHello] because the two ends do them in opposite orders, and
 * the order is not a detail: the dialler declares first because it has nothing to wait for,
 * and the accepter answers, which means an accepted connection knows who the peer is
 * *before* it has to say anything.
 *
 * @param listenPort this device's own listening port, so that an accepted peer can reach it back
 */
internal fun SecureChannel.sendHello(ctx: Context, listenPort: Int, clipTs: Long, clipSha: String?) {
    // Values, not a Context: Hello is the semantic layer and knows nothing about Android. The
    // one this channel supplies is onMyLan, which is the dialler's verdict on whether the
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
 * become a [PeerInfo], the check that the declared `device` is the one the handshake
 * proved, the self-check, and raising the read timeout now that the peer has proved it is one.
 *
 * @return the peer's declaration, both as sent, for the fields only the caller cares about
 *         ([Hello.clipTs], [Hello.clipSha], and on an accepted connection
 *         [Hello.role] and [Hello.sha256]), and as this end takes it
 * @throws Introduction.SelfConnection when the peer turns out to be this device
 */
internal fun SecureChannel.readHello(): Introduction {
    val f = try {
        recv()
    } catch (e: EOFException) {
        throw refusedByPeer(this, e)
    } catch (e: SocketException) {
        throw refusedByPeer(this, e)
    }
    if (f.type != Wire.T_HELLO) throw IOException("expected HELLO, got frame type " + f.type)
    val theirs = Hello.parse(JSONObject(String(f.payload, StandardCharsets.UTF_8)))
    if (theirs.v != Wire.PROTOCOL_VERSION)
        throw Introduction.OtherVersion(theirs.v)
    val them = PeerInfo.of(theirs, peerName, remote.port,
        if (inbound && theirs.has(Hello.K_LAN)) theirs.lan else onMyLan)
    val who = Introduction(theirs, them)
    setSoTimeout(SecureChannel.READ_TIMEOUT_MS)      // it has spoken; the short leash was for silence
    // A pairing exchange, not a peer: it enrols nothing, so it needs none of the checks below.
    // What it declared is returned all the same: its name and type are the only description of
    // the caller the provider has to put in front of the user before it hands the key over.
    if (Hello.ROLE_PAIR == theirs.role) return who
    // A peer link and a data connection both name the identity they come from, and the
    // handshake has already proved which identity that is. A declaration that disagrees is not
    // that device speaking.
    if (theirs.device != peerDevice)
        throw IOException("HELLO names device " + theirs.device + " but the handshake proved " + peerDevice)
    if (Hello.ROLE_DATA == theirs.role) return who
    theirs.audit(them.label)
    // Protocol 2's premise is that a peer can name itself, and everything downstream assumes it:
    // a link with no session cannot be deduplicated, cannot be recognised as this device, and
    // would sit outside the map that the heartbeat, the broadcast and the status all iterate,
    // running but reaching nobody. Refusing here is much easier to diagnose than that.
    if (them.session.isEmpty()) throw IOException("peer sent no session")
    if (them.session == Node.session()) throw Introduction.SelfConnection(peerName)
    // Not refused: the other device holds a copy of this one's identity file, so the two share a
    // `device` and trust lists cannot tell them apart. Sessions still can, so the link works.
    if (remoteStatic.contentEquals(me.publicKey))
        Logger.w(them.label + " proved this device's own identity key; was identity.key copied" +
            " from here?")
    return who
}

/**
 * The peer closed before its HELLO. On a connection we dialled, the likeliest reason is the
 * one nothing else reports: the listener took our third handshake message, found it authenticated
 * under no key it accepts from us, and closed.
 */
private fun refusedByPeer(c: SecureChannel, e: IOException): IOException {
    return if (c.inbound) e else Introduction.OtherKey(e)
}
