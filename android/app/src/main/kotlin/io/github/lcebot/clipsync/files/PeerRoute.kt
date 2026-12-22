package io.github.lcebot.clipsync.files

import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.network.Connections
import io.github.lcebot.clipsync.network.LinkConnection
import io.github.lcebot.clipsync.network.SecureChannel

/**
 * Everything a file transfer needs to know about the peer it is moving bytes to, and nothing else.
 *
 * A [Transfer] needs to open data connections to its peer, but nothing more. Giving it the whole
 * [LinkConnection] for that would let it send a CLIP, read a HELLO, or close a peer's link, none
 * of which a transfer has any business doing; every one of those would be one careless line away.
 * What there is to say about a transfer on the control connection, an ABORT above all, is said by
 * `Fetches` and `Pushes`, which know the link it was asked for over.
 *
 * **Three things, and no fields of its own.** A transfer opens a stream, is recognised by the link it
 * rides, and names its peer. The callers that need to know a peer's label, address, or how the link
 * came up hold the control connection already and ask it directly. Keeping no snapshot of the peer's
 * state here avoids a second copy of it that could drift from the connection's own.
 *
 * **What it is not.** It is not a value type, and the one thing stopping it is
 * [Connections.data], which takes the control connection to open a data one. Until that method
 * takes a route instead, the connection is held here, private, and reachable only through
 * [data], so the coupling is one field in one class instead of a field on
 * every transfer. It is also not an identity: two routes to one peer are two routes, and
 * [carriedBy] asks about the connection rather than about the peer, because a link closing
 * must abort what *that link* was carrying and not what a second link to the same device is.
 */
internal class PeerRoute private constructor(c: LinkConnection) {
    private val control: LinkConnection = c

    /**
     * Is this route the one riding `c`?
     *
     * Asked by identity and not by peer session on purpose. With several links a peer can be
     * reachable twice, and a link that closes must stop only what it was itself carrying; matching on the session
     * would let a target that merely failed to connect abort the transfer its twin is happily
     * running.
     */
    internal fun carriedBy(c: LinkConnection): Boolean {
        return control === c
    }

    /** The peer's session, for counting what it has been sent. */
    internal fun peerSession(): String {
        return control.peerInfo.session
    }

    /** One data connection to this peer, for one stripe of one file. */
    internal fun data(cfg: Config, sha256: String, name: String): SecureChannel {
        return Connections.data(cfg, control, sha256, name)
    }

    companion object {
        /** The route a transfer on this control connection takes. Call it after the handshake. */
        internal fun of(c: LinkConnection): PeerRoute {
            return PeerRoute(c)
        }
    }
}
