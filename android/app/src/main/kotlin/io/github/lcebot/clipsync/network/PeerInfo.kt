package io.github.lcebot.clipsync.network

/**
 * What a peer declared about itself in its HELLO, as this end takes it: fixed for the life of the
 * connection it came over, and there only once the HELLO is ([Connection.peerInfo]).
 *
 * The peer's `device` is not among it, because the handshake proves that one ([Connection.peerDevice]).
 *
 * @param session      The key for link dedup, OFFER recipients and priority tie-breaks. Never empty on a
 *                     peer link, since [Connection.readHello] refuses one that names none.
 * @param label        what the peer calls itself, or the address it was reached at when it says nothing
 * @param type         `pc` | `tablet` | `phone`
 * @param persistent   whether the peer can hold a connection while idle, a capability it declares, not a
 *                     guess
 * @param battery      `mains` | `high` | `medium` | `low`
 * @param lan          Whether the two are on one LAN, which decides the size limit that applies and which
 *                     of two links to one peer is kept. It is the dialler's word on both ends, and that
 *                     is deliberate and is what the PC does: both ends must hold the *same* value,
 *                     because link dedup prefers the LAN link over the internet one and two ends that
 *                     disagree about which link is which can pick opposite winners and close both.
 * @param port         Where the peer listens. Needed only on an accepted connection, and needed badly
 *                     there: data connections go to the peer's *listening* port, and the one visible on
 *                     an accepted socket is the ephemeral source port of its dial, which reaches nothing.
 * @param dataOut      Whether the peer can open data connections of its own. A file's bytes move over
 *                     separate connections, and **exactly one** of the two nodes must open them: both
 *                     opening transfers the file twice, neither opening transfers it not at all. Both
 *                     ends of this app declare `true`, and [Connection.drivesTransfer] settles it by who
 *                     dialled. An end that cannot dial out says so, and the other one takes the job.
 * @param maxText      The largest text the peer takes, in bytes. Its frame limit follows from the same
 *                     setting, so a larger text sent anyway would cost the link.
 * @param maxFile      the file limit the peer keeps for itself on links over the internet
 * @param maxFileLocal and on links over its LAN
 */
class PeerInfo private constructor(
    val session: String,
    val label: String,
    val type: String,
    val persistent: Boolean,
    val battery: String,
    val lan: Boolean,
    val port: Int,
    val dataOut: Boolean,
    val maxText: Long,
    val maxFile: Long,
    val maxFileLocal: Long,
) {
    internal companion object {
        /**
         * @param reachedAt  what to call a peer that gives no name
         * @param remotePort where a peer listens that names no port, which is the right number on a
         *                   connection this end opened
         * @param lan        the dialler's verdict, see [PeerInfo.lan]
         */
        fun of(h: Hello, reachedAt: String, remotePort: Int, lan: Boolean): PeerInfo {
            return PeerInfo(h.session ?: "", h.name.ifEmpty { reachedAt }, h.type, h.persistent, h.battery, lan,
                if (h.has(Hello.K_PORT)) h.port else remotePort, h.dataOut, h.maxText, h.maxFile, h.maxFileLocal)
        }
    }
}
