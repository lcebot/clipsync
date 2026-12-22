package io.github.lcebot.clipsync.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import io.github.lcebot.clipsync.base.Logger

/**
 * Which network this device is on, and when that becomes another one.
 *
 * What follows from a change is the service's to do, through [Host]. The callbacks come on a thread of the
 * system's, one at a time.
 */
internal class NetworkWatch internal constructor(private val ctx: Context, private val host: Host) {
    internal interface Host {
        /** This is another network, so what was advertised on the last one is not seen any more. */
        fun moved()

        /** Another network, or the same one with other abilities. Follows [moved] when that applies. */
        fun changed()

        /** `n` is gone, and nothing has taken its place yet. */
        fun lost(n: Network)
    }

    /** Whether the default network is there and reaches the internet. True until it is known. */
    @Volatile
    internal var hasNetwork = true
        private set

    /** Whether the default network is Wi-Fi or Ethernet. */
    @Volatile
    internal var onLan = false
        private set

    /** The network the links and the advertisement currently belong to; 0 before there is one. */
    @Volatile
    private var handle: Long = 0

    private val connectivity: ConnectivityManager by lazy {
        checkNotNull(ctx.getSystemService(ConnectivityManager::class.java)) { "no ConnectivityManager" }
    }

    internal fun active(): Network? = connectivity.activeNetwork

    /** Read the network as it is, and follow it from here on. */
    internal fun start() {
        // The handle is seeded here, before the callback exists, and that ordering is the whole
        // point. registerDefaultNetworkCallback delivers the current network immediately, so an
        // unseeded handle (0) would make that first delivery look like a network change and
        // trigger a re-advertisement on top of the one the listener just made. NsdManager's
        // unregister is asynchronous, so the two registrations would race, mDNS would resolve the
        // name collision by suffixing, and the device would end up advertising as both "NAME" and
        // "NAME (2)", finding both, building a dialer for each, and recognising itself twice.
        val active = active()
        handle = active?.networkHandle ?: 0L
        read(connectivity.getNetworkCapabilities(active))
        connectivity.registerDefaultNetworkCallback(callback)
    }

    internal fun stop() {
        try { connectivity.unregisterNetworkCallback(callback) } catch (ignored: Exception) {}
    }

    /** Derive [hasNetwork] and [onLan] from the default network; returns true if either changed. */
    private fun read(nc: NetworkCapabilities?): Boolean {
        val lan = nc != null && (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        val net = nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val changed = lan != onLan || net != hasNetwork
        onLan = lan
        hasNetwork = net
        return changed
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n: Network, nc: NetworkCapabilities) {
            // The handle, not the capabilities: this callback fires on signal strength and on
            // metered-ness, several times a minute on a moving phone, and tearing down the mDNS
            // registration that often would make the device invisible more than it made it visible.
            // A different handle is a different network, which is the only thing that matters here.
            val now = n.networkHandle
            val moved = now != handle
            handle = now
            if (moved) host.moved()
            if (read(nc) || moved) {
                Logger.i("network: " + (if (onLan) "lan" else "mobile") + (if (hasNetwork) "" else " (no internet)"))
                host.changed()
            }
        }

        override fun onLost(n: Network) {
            hasNetwork = false
            onLan = false
            Logger.i("network lost")
            host.lost(n)
        }
    }
}
