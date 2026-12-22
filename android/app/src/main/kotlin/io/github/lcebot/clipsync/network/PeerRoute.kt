package io.github.lcebot.clipsync.network

import io.github.lcebot.clipsync.config.Config

/**
 * What a file transfer may use of the link to its peer: open data connections, and name the peer. Giving
 * it the whole [LinkConnection] would let it send a CLIP or close a peer's link, none of which a transfer
 * has any business doing. What there is to say about it on the link itself, an ABORT above all, is said by
 * those who started it and know the link it was asked for over.
 *
 * It is the link and not the peer: with two links to one device, the one that closes stops only what it
 * was carrying itself.
 */
interface PeerRoute {
    val peerDevice: String

    /** One data connection to the peer, for one stripe of the file `sha256`, on which this device is called `name`. */
    fun data(cfg: Config, sha256: String, name: String): SecureChannel
}
