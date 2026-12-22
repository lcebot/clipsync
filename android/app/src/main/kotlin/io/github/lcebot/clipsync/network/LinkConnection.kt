package io.github.lcebot.clipsync.network

import android.net.Network
import io.github.lcebot.clipsync.base.Amount
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.security.Node

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

import org.json.JSONObject

/**
 * The connection of a [Link]: a [SecureChannel] on which both HELLOs have been exchanged, so that it is
 * known who the peer is, and on which every frame goes out through an [Outbox], so that no caller waits
 * for the peer.
 *
 * What only a link has is here and not on the channel, so that a data or a pairing connection cannot be
 * asked for it.
 *
 * @param channel nothing else sends on it from here on
 */
class LinkConnection internal constructor(
    private val channel: SecureChannel,
    /** What the peer declared about itself. */
    val peerInfo: PeerInfo,
) : PeerRoute, AutoCloseable {
    private companion object {
        /** How long the frames still queued may take to go out before [finish] closes without them. */
        private const val LINGER_MS = 2_000L
    }

    private val outbox = Outbox { e ->
        if (!isClosed()) Logger.i("$peer: sending failed, closing the link: $e")
        shut()
    }

    /**
     * The files of the last clip offered on this link that the peer has neither got nor refused, so it may
     * be fetching them or about to. A newer clip here has them called off.
     */
    internal val unanswered: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** [finish] is seeing the last frames out, and closes the socket itself. */
    @Volatile
    private var leaving = false

    /** [SecureChannel.peer], and so with the others of the same name. */
    val peer: String get() = channel.peer
    val via: SecureChannel.Via get() = channel.via
    val inbound: Boolean get() = channel.inbound
    val remote: InetSocketAddress get() = channel.remote
    val network: Network? get() = channel.network
    override val peerDevice: String get() = channel.peerDevice
    val matchedSecret: ByteArray get() = channel.matchedSecret
    internal val me: Node.Identity get() = channel.me
    internal val activity: ActivityClock? get() = channel.activity

    /**
     * The limit of a clip of files on this link: the smaller of what this device and the peer each
     * keep for that kind of link. Both ends compute the same, so a sender only offers what the
     * receiver will take.
     */
    fun fileLimit(cfg: Config): Amount = cfg.fileLimit(peerInfo.lan).and(peerInfo.fileLimit)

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

    override fun data(cfg: Config, sha256: String, name: String): SecureChannel = Connections.data(cfg, this, sha256, name)

    /**
     * Queue one frame. The only thing that fails here is a connection that has closed; an error in the
     * writing closes it.
     */
    fun send(type: Int, payload: ByteArray) {
        outbox.post { channel.send(type, payload, outbox::progressed) }
    }

    fun sendJson(type: Int, o: JSONObject) {
        send(type, o.toString().toByteArray(StandardCharsets.UTF_8))
    }

    /**
     * [sendJson] with an object that is built when the frame's turn has come, for a time in it that has
     * to be the one it leaves at: what it waits behind in the queue is no part of the way it takes.
     */
    internal fun sendJson(type: Int, build: () -> JSONObject) {
        outbox.post { channel.send(type, build().toString().toByteArray(StandardCharsets.UTF_8), outbox::progressed) }
    }

    /** Run `work` once every frame sent so far on this link is written. An error in it closes the link. */
    internal fun afterSends(work: () -> Unit) {
        outbox.post(work)
    }

    /** Is there nothing on its way out? */
    internal fun sendsIdle(): Boolean = outbox.isIdle()

    /** How long this link has had something to write without any of it getting out. */
    internal fun stuckFor(): Long = outbox.stuckFor()

    /** [SecureChannel.recv], on the thread that reads this link. */
    fun recv(): SecureChannel.Frame = channel.recv()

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
        leaving = true
        outbox.finish()
        val t = Thread({
            outbox.awaitDrained(LINGER_MS)
            shut()
        }, "clipsync-finish")
        t.isDaemon = true
        t.start()
    }

    internal fun isClosed(): Boolean = channel.isClosed()

    private fun shut() {
        channel.close()
        outbox.drop()
    }
}
