package io.github.lcebot.clipsync.sync

import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.network.Frames
import io.github.lcebot.clipsync.network.KeyRotation
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.PeerRegistry
import io.github.lcebot.clipsync.network.SecureChannel

/**
 * One place for every frame type on a control connection, and the only one that knows them all.
 *
 * It is the only one of the app's three read loops that understands the session: CLIP, KEYS,
 * BYE and the roster exist nowhere else, and CHUNK/PULL/END, the entire vocabulary of the two
 * data loops in [Frames.dataLoop], cannot appear here at all, because a control
 * connection never carries a byte of a file. The overlap is PING/PONG and ABORT. A PING is
 * answered on both kinds of connection, differently: here with [Frames.pong]'s three
 * timestamps, which feed the clock offset used to compare clip versions, and on a data
 * connection with a bare PONG that only keeps the stream alive.
 *
 * @param rosterChanged a peer reported whom it reaches
 */
internal class FrameRouter(
    private val clip: ClipboardBridge,
    private val files: FileExchange,
    private val peers: PeerRegistry,
    private val keys: KeyRotation,
    private val rosterChanged: () -> Unit,
) {
    /** Act on one frame. On the thread that reads `l`, so a frame is dealt with before the next is read. */
    fun handle(l: Link, f: SecureChannel.Frame) {
        val c = l.connection()
        when (f.type) {
            Wire.T_CLIP -> clip.onRemoteClip(l, Frames.json(f))
            Wire.T_OFFER -> files.onOffer(l, Frames.json(f))
            Wire.T_WANT -> files.onWant(c, Frames.json(f))
            Wire.T_HAVE -> files.onHave(c, Frames.json(f))
            Wire.T_SKIP -> files.onSkip(c, Frames.json(f))
            Wire.T_ABORT -> files.onAbort(l, Frames.json(f))
            Wire.T_KEYS -> keys.onKeys(l, Frames.json(f))
            Wire.T_PING -> Frames.pong(c, Frames.json(f))
            Wire.T_PONG -> {
                l.ponged()
                val t4 = Clock.timeOfDay()
                val pong = Frames.json(f)
                val t1 = pong.optLong("t1", 0)
                val t2 = pong.optLong("t2", 0)
                val t3 = pong.optLong("t3", 0)
                if (t1 > 0 && t2 > 0 && t3 > 0) {
                    l.clockOffset = ((t2 - t1) + (t3 - t4)) / 2
                }
            }
            Wire.T_BYE -> {
                val why = Frames.json(f).optString("reason", "")
                Logger.i(c.peer + " said goodbye: " + (if (why.isEmpty()) "no reason given" else why))
                // Marked, not just closed. Closing alone ends the session and the dialer redials on
                // its usual back-off, handing the peer back exactly the link it discarded, which is
                // the loop BYE exists to prevent. The reason itself is logged above and, for the one
                // reason anything acts on, carried to the registry below.
                l.ended(Link.End.PEER_BYE)
                // Recorded against the peer rather than the link, because the dialler that needs to
                // know may not be the one this arrived on. See PeerRegistry.markIdle.
                if (Wire.BYE_IDLE == why) peers.markIdle(c.peerDevice)
                l.close()
            }
            Wire.T_RELAY_ASK -> files.relayServing.onRelayAsk(l, Frames.json(f))
            Wire.T_RELAY_OK -> files.relayWaits.onRelayOk(l, Frames.json(f))
            Wire.T_RELAY_NO -> files.relayWaits.onRelayNo(l, Frames.json(f))
            Wire.T_PEERS -> {
                peers.onPeers(l, Frames.json(f))
                rosterChanged()
            }
            else -> { }
        }
    }
}
