package io.github.lcebot.clipsync.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.network.ActivityClock
import io.github.lcebot.clipsync.network.Connections
import io.github.lcebot.clipsync.network.Hello
import io.github.lcebot.clipsync.network.Introduction
import io.github.lcebot.clipsync.network.SecureChannel
import io.github.lcebot.clipsync.network.readHello
import io.github.lcebot.clipsync.network.sendHello
import io.github.lcebot.clipsync.security.TrustList
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The listening half of the device: connections other peers open to us.
 *
 * Every device both dials and listens, with mDNS advertisement for discovery: two devices on the
 * same network can find each other directly, and neither needs a stable, externally reachable
 * address the other can be configured with. Only one side has to find the other for both to be
 * connected, since a listening socket plus an mDNS advertisement is the whole of it. There is no
 * server role anywhere in this protocol; every device listens.
 *
 * What arrives here is either a **control** connection, which becomes an ordinary peer link
 * indistinguishable from one we dialled, or a **data** connection, which is one stream of one
 * file transfer. Which it is, is in the HELLO, so this reads it before dispatching, which is why
 * the handshake is split in two ([readHello] / [sendHello]):
 * the accepter has to know who is calling before it can answer.
 *
 * The tradeoff, accepted deliberately: the attack surface is one open port per device rather than
 * one shared port. What limits it is that the handshake completes before a single frame is
 * parsed, so an unauthenticated peer gets three fixed-length handshake messages read and nothing
 * else; that, and this pool being bounded, means a flood of sockets cannot become a flood of
 * threads.
 */
internal class Server private constructor(ctx: Context, h: Handler, port: Int) : Closeable {
    /** What the listener needs from the service, and what it hands back. */
    internal interface Handler {
        /**
         * A control connection whose HELLO has been read and answered for. Runs the whole session;
         * returning ends it. Closing the connection is up to this, also when it throws.
         *
         * @param who   what the peer declared. Passed on rather than dropped because the accepting
         *              end needs `clipTs` / `clipSha` for the same reason the dialling
         *              end does: they say whether the peer's clipboard is behind ours, and a peer
         *              that reconnects after our pending slot was released has no other way to be
         *              told what it missed.
         * @param era   the [era] the connection was accepted in
         */
        fun onControl(c: SecureChannel, who: Introduction, era: Int)

        /** One data connection of one transfer: the peer will push chunks or pull them. */
        fun onData(c: SecureChannel, who: Introduction)

        /** Which network and configuration this is; see [Discovery.era]. */
        fun era(): Int

        fun config(): Config

        /** The trust list, for which keys to try on an inbound link. */
        fun trust(): TrustList

        fun activity(): ActivityClock
    }

    private val ctx: Context = ctx
    private val handler: Handler = h
    private val socket: ServerSocket
    private val workers: ThreadPoolExecutor
    private val slots = Semaphore(MAX_INBOUND)

    @Volatile
    private var closed = false

    init {
        val s = ServerSocket()
        try {
            s.reuseAddress = true
            // The wildcard address, which is the IPv6 one on Android and accepts IPv4 through it.
            // Deliberately not pinned to a Network: the peers that reach us do so over whichever
            // interface they can, and a socket bound to one of them would refuse the rest.
            s.bind(InetSocketAddress(port), LISTEN_BACKLOG)
        } catch (e: IOException) {
            try {
                s.close()
            } catch (ignored: IOException) {
            }
            throw e
        }
        this.socket = s
        // No ceiling of its own: the slots are the ceiling, and a pool capped at the same number would
        // turn away a connection in the moment between a worker giving back its slot and going idle.
        this.workers = ThreadPoolExecutor(
            0, Int.MAX_VALUE, 30L, TimeUnit.SECONDS,
            SynchronousQueue<Runnable>(),
        ) { r ->
            val t = Thread(r, "clipsync-inbound")
            t.isDaemon = true
            t
        }
        val t = Thread({ acceptLoop() }, "clipsync-accept")
        t.isDaemon = true
        t.start()
    }

    internal fun port(): Int {
        return socket.localPort
    }

    private fun acceptLoop() {
        while (!closed) {
            // A slot first, then the accept. With every slot taken, the next connection waits in the
            // listen backlog until a transfer ends and frees one, rather than failing and costing
            // its sender a round of retries. The wait has limits of its own: a held caller is
            // waiting for our half of the handshake, so it gives up when its handshake read
            // timeout runs out, and with the backlog full the system turns the rest away.
            if (!slots.tryAcquire()) {
                Logger.i("$MAX_INBOUND inbound connections; holding new ones until one ends")
                try {
                    while (!slots.tryAcquire(1, TimeUnit.SECONDS)) if (closed) return
                } catch (ie: InterruptedException) {
                    return
                }
            }
            val s: Socket = try {
                socket.accept()
            } catch (e: IOException) {
                slots.release()
                if (closed || socket.isClosed) return      // the ordinary way this thread ends
                // Anything else is transient: out of descriptors, or a connection reset between the
                // SYN and the accept. Returning here would silently end every future inbound
                // connection while the service went on looking healthy, which is the expensive
                // failure; a second of quiet and another try is the cheap one.
                Logger.w("accept failed: $e")
                try {
                    Thread.sleep(1000)
                } catch (ie: InterruptedException) {
                    return
                }
                continue
            }
            try {
                workers.execute {
                    try {
                        serve(s)
                    } finally {
                        slots.release()
                    }
                }
            } catch (e: RejectedExecutionException) {
                // Only once closed: the pool itself has no ceiling.
                slots.release()
                shut(s)
            }
        }
    }

    private fun serve(s: Socket) {
        val remote: java.net.SocketAddress? = s.remoteSocketAddress
        val from = remote.toString()
        var c: SecureChannel? = null
        // The link closes its connection itself, once its goodbye is out. Closed here as well, that would
        // be cut off, and the peer would take a link ended on purpose for one that failed.
        var handedOver = false
        try {
            val era = handler.era()        // before the configuration and the network are read
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val net: Network? = cm?.activeNetwork
            c = Connections.accept(ctx, handler.config(), handler.trust(), handler.activity(), s, net)
            val who = c.readHello()
            val hello = who.hello
            if (Hello.ROLE_DATA == hello.role) {
                handler.onData(c, who)
            } else if (!hello.role.isEmpty()) {
                // A role this port does not serve, rather than "anything that is not data is a peer".
                // readHello lets a declared role past the "peer sent no session" check,
                // because a pairing caller legitimately has none, so a `role=pair` HELLO arriving
                // here would be handed to onControl and register() would key the peer map on null.
                // Pairing has its own ephemeral listener (PairProvider); it never belongs on this port.
                throw IOException("role '" + hello.role + "' is not served on this port")
            } else {
                handedOver = true
                handler.onControl(c, who, era)
            }
        } catch (e: Introduction.SelfConnection) {
            // Reached ourselves, most often our own mDNS advertisement, since a device browses the
            // same LAN it advertises on.
            //
            // Answer the handshake anyway, then close. The dialler is this same process, and the only
            // way it can recognise that is by reading back a session it knows; closing without replying
            // would leave it blocked in its own read, seeing an EOFException indistinguishable from a
            // peer that crashed. One frame on a connection that is about to die is enough, and it
            // keeps the self-check where it belongs: with whichever end is reading a session.
            try {
                if (c != null) c.sendHello(ctx, handler.config().port, 0, "")
            } catch (ignored: Exception) {
                // it is closing regardless; the dialler falls back to its own timeout
            }
            Logger.i("inbound $from: that is this device")
        } catch (e: Introduction.OtherVersion) {
            // Answered for the same reason: the dialler reads our version from it and says that the two
            // differ. Closed without a word, it would take the silence for a key we do not accept.
            try {
                if (c != null) c.sendHello(ctx, handler.config().port, 0, "")
            } catch (ignored: Exception) {
                // it is closing regardless
            }
            Logger.i("inbound $from: $e")
        } catch (e: Exception) {
            Logger.i("inbound $from: $e")
        } finally {
            if (c == null) shut(s)
            else if (!handedOver) c.close()
        }
    }

    override fun close() {
        closed = true
        try {
            socket.close()
        } catch (ignored: IOException) {
        }
        workers.shutdownNow()
    }

    internal companion object {
        /**
         * Concurrent inbound connections.
         *
         * Bounded, with no queue of our own: a queue would let an unauthenticated peer put unbounded
         * work in front of a real one, and unbounded threads would let it put them on the phone. A
         * handful of peers hold one control link each plus at most `threads` data connections during
         * a transfer, so this is generous for the real case and still a ceiling for the other one.
         */
        private const val MAX_INBOUND = 24

        /**
         * Connections the system holds for us while every slot is taken: one peer's full set of data
         * connections, so a transfer starting while another runs waits rather than being turned away.
         */
        private const val LISTEN_BACKLOG = 32

        /**
         * Bind and start accepting.
         *
         * @throws IOException if the port cannot be bound, which is not fatal to the service: a device
         *                     that cannot listen can still dial out, it just cannot be dialled.
         */
        fun start(ctx: Context, h: Handler, port: Int): Server {
            return Server(ctx, h, port)
        }

        private fun shut(s: Socket) {
            try {
                s.close()
            } catch (ignored: IOException) {
            }
        }
    }
}
