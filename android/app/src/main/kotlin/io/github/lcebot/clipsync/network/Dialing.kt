package io.github.lcebot.clipsync.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network

import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * A connected socket to a peer: which addresses to try, in which order, on which network, and for how
 * long. What is said over it is [SecureChannel]'s.
 */
internal object Dialing {
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val MDNS_CONNECT_TIMEOUT_MS = 3_000   // LAN: fail fast

    // Discovered LAN instances live in the service's own map, refreshed by a scheduled browse, not
    // cached here: a single cached address could not represent several peers at once, and could not
    // notice one of them leaving.

    /** Whichever address of an advertised instance answers first, the ones on our own subnet tried first. */
    fun toInstance(ctx: Context, inst: Mdns.Instance, net: Network?): Socket {
        if (inst.addrs.isEmpty()) throw IOException("mdns: " + inst.name + " advertised no usable address")
        return race(OnLink.sort(ctx, net, inst.addrs) { it.address }, MDNS_CONNECT_TIMEOUT_MS, net)
    }

    /** The port the peer at the other end of `control` listens on, over the network that link rides. */
    fun toPort(control: LinkConnection): Socket {
        // The peer's LISTENING port, not the port of the control socket. On a connection we opened
        // they are the same number; on one we accepted, the control socket's is the ephemeral source
        // port of the peer's dial and connecting to it reaches nothing at all.
        val to = InetSocketAddress(control.remote.address, control.peerInfo.port)
        return connectTo(to, if (control.peerInfo.lan) MDNS_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS, control.network)
    }

    /**
     * The joiner's connect, apart from the handshake of [Connections.pairTo]: only this half may be retried on
     * another address, because a handshake that fails has spent one of the provider's tries.
     * Bound to the network the browse ran on, like every other connect here: the address came
     * from a LAN advertisement, and a phone whose default route is cellular would otherwise send
     * a private address out of the modem and wait for the timeout.
     */
    fun toPairing(addr: InetSocketAddress, net: Network?): Socket {
        return connectTo(addr, MDNS_CONNECT_TIMEOUT_MS, net)
    }

    /**
     * Resolve fresh every time, because the address behind a name can move, which is the whole point
     * of a dynamic one; race its addresses, IPv6 first and the two families in turn, so a family
     * that is announced here but does not work costs one stagger rather than a timeout per address.
     * A literal is returned by getAllByName without a lookup, so an address entered directly costs
     * nothing extra here.
     */
    fun toHost(host: String, port: Int, net: Network?): Socket {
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
    private const val RACE_STAGGER_MS = 250L

    /**
     * Happy-Eyeballs style: start a connect to each address in order, the next one as soon as the
     * last has failed or [RACE_STAGGER_MS] after it, return the first that succeeds and close the
     * rest. The addresses are several routes to one peer, never several peers.
     *
     * One deadline for the whole race, not one per address, so the total wait is at most about the
     * stagger times n plus the timeout: a deadline each would add up, and eight adapters on one PC
     * would block the dialler thread for most of a minute for a peer that is simply not there.
     */
    private fun race(addrs: List<InetSocketAddress>, timeoutMs: Int, net: Network?): Socket {
        if (addrs.isEmpty()) throw IOException("no address to connect to")
        if (addrs.size == 1) return connectTo(addrs[0], timeoutMs, net)
        val first = CompletableFuture<Socket>()
        val trying = AtomicInteger(addrs.size)
        try {
            for ((i, addr) in addrs.withIndex()) {
                val failed = CompletableFuture<Unit>()
                RACE_POOL.execute {
                    try {
                        val s = connectTo(addr, timeoutMs, net)
                        // Late: don't leave a half-open client on the peer.
                        if (!first.complete(s)) s.close()
                    } catch (e: Exception) {
                        // The last failure ends the race, and is the one reported.
                        if (trying.decrementAndGet() == 0) first.completeExceptionally(e)
                        failed.complete(Unit)
                    }
                }
                if (i == addrs.lastIndex) break
                try {
                    CompletableFuture.anyOf(first, failed).get(RACE_STAGGER_MS, TimeUnit.MILLISECONDS)
                } catch (e: TimeoutException) {
                    // Still trying, and the next address tries beside it.
                }
                if (first.isDone) break
            }
            return first.get(timeoutMs + 1000L, TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            val cause = e.cause
            throw cause as? IOException ?: IOException(cause.toString(), cause)
        } catch (e: Exception) {             // out of time, or interrupted
            if (e is InterruptedException) Thread.currentThread().interrupt()
            // An address that won in the instant this gave up has nobody else to close it.
            if (!first.completeExceptionally(e)) first.thenAccept { s -> s.close() }
            throw SocketTimeoutException("no address answered")
        }
    }

    /**
     * @param net the network to pin this socket to, or null to use the default route. Binding must
     *            happen before the connect, which is why it is here and not left to [SecureChannel].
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
