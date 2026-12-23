package io.github.lcebot.clipsync.service

import android.content.Context
import android.net.Network
import io.github.lcebot.clipsync.base.Clip
import io.github.lcebot.clipsync.base.Content
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.files.CopyProgress
import io.github.lcebot.clipsync.network.ActivityClock
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Introduction
import io.github.lcebot.clipsync.network.KeyRotation
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.PeerRegistry
import io.github.lcebot.clipsync.network.SecureChannel
import io.github.lcebot.clipsync.security.Node
import io.github.lcebot.clipsync.security.TrustList
import io.github.lcebot.clipsync.sync.ClipboardBridge
import io.github.lcebot.clipsync.sync.FileExchange
import io.github.lcebot.clipsync.sync.FrameRouter

/**
 * The life of every link, whichever end opened it: what happens once it is up, whom its frames go to, and
 * its end, which most of the parts have a stake in and which has an order.
 *
 * A [Dialer] runs the links this device opens, with [owner], and hands each back to [end]. Those a peer opens
 * come from the listening socket, through [server], and are run here.
 */
internal class Sessions internal constructor(
    private val ctx: Context,
    private val device: DeviceState,
    private val peers: PeerRegistry,
    private val activity: ActivityClock,
    private val clip: ClipboardBridge,
    private val files: FileExchange,
    private val frames: FrameRouter,
    private val keys: KeyRotation,
    private val trust: TrustList,
    private val sleep: SleepKeeper,
    private val host: Host,
) {
    internal interface Host {
        /** Asked for when a link needs it, because its dialers run the links of [owner]. */
        val discovery: Discovery

        fun refreshStatus()
    }

    // ------------------------------------------------------------------ a link that is up

    /** What a [Link] may ask: state that belongs to the device, not to a peer. */
    val owner: Link.Owner = object : Link.Owner {
        override fun onFrame(link: Link, frame: SecureChannel.Frame) {
            frames.handle(link, frame)
        }

        override fun onConnected(link: Link) {
            val c = link.connection()
            val what = (if (c.peerInfo.lan) "LAN link" else "internet link") +
                    ", limit " + c.fileLimit(device.config())
            Logger.i("connected via " + c.via + " to " + c.peer + " [" +
                    Node.shortId(c.peerDevice) + "] (" + what + ")")
            // The device completed a link with this key, so the key stays open to it once it moves
            // into the ring.
            trust.record(c.matchedSecret, c.peerDevice)
            // Tell the peer our key schedule, so it can align its successor with ours. Both ends
            // send one if rotation is on; the frame is harmless either way (a peer without rotation
            // simply ignores it), so it goes out unconditionally when the schedule has anything to
            // say, which is whenever a successor exists, because that is news the peer needs
            // whether or not it is rotating itself.
            keys.sendKeys(c)
            peers.announcePeers()
            // Both halves of the handshake carry clip_ts / clip_sha, so this runs on a link we
            // dialled and on one we accepted alike, which is the point: the peer that is behind is
            // as often the one that called us as the one we called.
            clip.catchUp(link)
            host.refreshStatus()
        }

        override fun currentClip(): Clip? { return clip.current() }

        override fun pendingClip(link: Link): Clip? { return clip.undelivered(link.peerDevice()) }

        override fun send(link: Link, clip: Clip): Boolean {
            // A file that waited while its peer copied something newer elsewhere. The two clocks are
            // known only so well right after the handshake, and a text costs next to nothing, so that
            // goes out either way and the peer compares the versions.
            if (clip.content is Content.Text || this@Sessions.clip.newsTo(link, clip)) {
                return this@Sessions.send(link, clip)
            }
            Logger.i("not sending " + clip.content + " to " + link.connection().peerInfo.label +
                    ": it holds a newer clip")
            return false
        }

        override fun handed(link: Link, content: Content) { clip.pending.handed(content, link.peerDevice()) }

        override fun settled(link: Link, content: Content) {
            clip.pending.settled(content, link.peerDevice())
            CopyProgress.declined(link.peerDevice(), content.sha)
        }

        override fun isRunning(): Boolean { return device.isRunning() }

        override fun isScreenOn(): Boolean { return device.isScreenOn() }

        override fun fallAsleep() { sleep.fallAsleep() }

        override fun config(): Config { return device.config() }

        override fun activity(): ActivityClock { return this@Sessions.activity }
    }

    /** What the listening socket hands over. */
    val server: Server.Handler = object : Server.Handler {
        override fun onControl(c: SecureChannel, who: Introduction, era: Int) { serve(c, who, era) }

        override fun onData(c: SecureChannel, who: Introduction) {
            // A data connection rides on the live link of the device that opened it. Server closes it on
            // return.
            val l = peers.linkTo(c.peerDevice)
            if (l == null || !l.isOpen()) {
                Logger.i("data connection from " + c.peer + ": no live link of device " +
                        Node.shortId(c.peerDevice) + ", closed")
                return
            }
            files.serving.serve(c, who, l.connection())
        }

        override fun era(): Int { return host.discovery.era }

        override fun config(): Config { return device.config() }

        override fun trust(): TrustList { return this@Sessions.trust }

        override fun activity(): ActivityClock { return this@Sessions.activity }
    }

    /**
     * Put one clip on one link.
     *
     * Two kinds, two paths, and they diverge here rather than sharing a method that would have to
     * branch on the type twice over: text goes out whole in a CLIP frame and is compared by version,
     * a file, or each file of a group, is announced by hash in an OFFER and its bytes only move if
     * the peer answers WANT. False when the clip does not go to that peer.
     */
    private fun send(link: Link, c: Clip): Boolean = when (val content = c.content) {
        is Content.Text -> clip.sendText(link, c, content)
        is Content.File, is Content.Group -> files.offer(link, c)
    }

    // ------------------------------------------------------------------ a link a peer opened

    /**
     * One session with a peer that dialled us.
     *
     * The mirror of [Dialer]'s body with everything about retrying removed, because there
     * is nothing to retry: we did not choose this link and cannot rebuild it. Past the handshake the
     * two are the same thing, using the same [Link], the same registry, and the same
     * broadcast, which is the
     * property that makes a peer a peer regardless of who reached whom.
     */
    private fun serve(c: SecureChannel, who: Introduction, era: Int) {
        val l = Link.accepted(ctx, owner, c, who)
        try {
            val winner = peers.register(l)
            if (winner != null) return      // a duplicate; register() has already said goodbye
            // Once registered, so that a change from here on finds the link and closes it.
            if (era != host.discovery.era) {
                Logger.i("inbound " + c.peer + ": closed, the network or the settings changed while it was connecting")
                return
            }
            l.run()
        } finally {
            end(l)
            host.refreshStatus()
        }
    }

    // ------------------------------------------------------------------ the end

    /**
     * After a link's owner is done with it: stop whatever it was carrying, release it, and keep what
     * can be resumed.
     *
     * Called once per link, from the `finally` of the one thread that owns it, which is what makes
     * the per-link part run exactly once. Usually in this order: stop the transfers that were riding
     * this link, then let the peer go if
     * nobody has yet. A heartbeat or a network change may have let the peer go already, before the
     * transfers here were stopped; nothing in that clean-up depends on them.
     */
    fun end(l: Link) {
        l.close()
        files.linkGone(l)
        peers.release(l)
        // Stop counting this link as a waiter for anything we were relaying to it, and ask again
        // over the peer's other link for a file that was coming over this one. A release() that let
        // the peer go, here or earlier, has already walked past it, so nothing here asks it again.
        files.relayWaits.onLinkGone(l)
        files.relayServing.onLinkGone(l)
    }

    /** The last link to a peer is closed and out of the registry. */
    fun peerGone(pid: String) {
        CopyProgress.drop(pid)
        files.relayWaits.onPeerGone(pid)
        // A target that deferred to that link may dial again.
        host.discovery.linkReleased(pid)
        clip.peerGone(pid)
    }

    /** Close the links on one network at once, or every link when `gone` is null, as after a change of network. */
    fun close(gone: Network? = null) {
        closeLinks(gone, Link::close)
    }

    /** Close every link once what is queued on it is out. */
    fun finish() {
        closeLinks(null, Link::finish)
    }

    /**
     * Close the links on one network, or every link when `gone` is null, each the way `how` does.
     *
     * Inbound links count as being on the network they were accepted from, which is the active
     * one at that moment, near enough, and the alternative is to leave a link the peer cannot reach
     * us on looking alive until its read times out.
     */
    private fun closeLinks(gone: Network?, how: (Link) -> Unit) {
        // Every link closed before any is released, so the roster each release() broadcasts goes
        // only to the links that stay, not to the ones about to close.
        val dropped = ArrayList<Link>()
        for (l in peers.links()) {
            if (spared(l, gone)) continue
            how(l)
            dropped.add(l)
        }
        for (l in dropped) peers.release(l)
        for (d in host.discovery.snapshotDialers()) {
            val l = d.live
            if (l == null || spared(l, gone)) continue
            how(l)
        }
    }

    /**
     * Does this link survive the loss of `gone`?
     *
     * Only if it is demonstrably on another network. A link whose network is unknown is closed
     * with the rest, because the failure that costs something here is keeping a dead link, which
     * looks connected until a read times out ninety seconds later, and not closing a live one,
     * which costs a reconnect.
     */
    private fun spared(l: Link, gone: Network?): Boolean {
        val on = l.connection().network
        return gone != null && on != null && gone != on
    }
}
