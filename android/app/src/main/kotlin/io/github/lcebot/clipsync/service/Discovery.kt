@file:Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")

package io.github.lcebot.clipsync.service

import android.content.Context
import android.net.Network
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.config.ConfigChecks
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.Mdns
import io.github.lcebot.clipsync.network.PeerRegistry
import io.github.lcebot.clipsync.network.usesLocalNetwork

/**
 * How this device finds its peers: the targets it dials, one [Dialer] each, and the LAN browse. How they
 * find it is [Listener].
 *
 * The set of dialers lives here because the browse is what creates and retires the ones for the LAN: a
 * target per advertised instance, rebuilt from [discovered] after every browse, so those targets and the
 * advertisements are one fact.
 *
 * **Locking.** None of the monitors here is held while another is taken: [browseLock] guards the browse
 * interval, [era] and what a browse found, and the dialer map guards itself and [selfTargets]. A dialer
 * has its own besides, and sleeps on the device's [lock].
 */
internal class Discovery(
    private val ctx: Context,
    /** The device's one monitor; see the service's KDoc. */
    private val lock: Any,
    private val peers: PeerRegistry,
    private val linkOwner: Link.Owner,
    private val device: DeviceState,
    private val host: Host,
) : Dialer.Targets {
    /** What finding peers needs from the device, besides what its dialers do. */
    internal interface Host : Dialer.Host {
        fun activeNetwork(): Network?

        /** Advertise this device if it is not and may be; see [Listener.advertiseIfAllowed]. */
        fun advertiseIfAllowed()
    }

    companion object {
        /**
         * The target prefix for a peer found by local discovery: `*mdns*NAME`.
         *
         * A target per advertised instance, rather than one target naming "whatever the LAN has"
         * (which could hold exactly one peer however many were advertising), is what gives each of
         * them its own dialer, its own back-off and its own line in the sheet.
         *
         * Asterisks because they cannot appear in a host name, so these collide with nothing a user
         * can type.
         */
        private const val MDNS = "*mdns*"

        internal fun isMdns(target: String): Boolean {
            return target.startsWith(MDNS)
        }

        /** The advertised service name behind an mDNS target. */
        internal fun instanceOf(target: String): String {
            return target.substring(MDNS.length)
        }

        /** How often to browse while the screen is on. Off, the device is not looking for anything. */
        private const val REBROWSE_MS = 60_000L
        /**
         * How many browses in a row have to miss an advertisement before it is no longer believed.
         *
         * More than one, because multicast is lossy, and a peer missed by a single browse must not lose
         * its dialer and its back-off only to have them rebuilt a minute later. Browses and not minutes,
         * because a sleeping device does not browse, and time that passed without a look says nothing
         * about whether the peer is there.
         */
        private const val MDNS_MISSES = 4
    }

    // ------------------------------------------------------------------ one dialer per target
    /** One dialer per target, keyed by the target. Rebuilt when the configuration changes. */
    private val dialers: MutableMap<String, Dialer> = java.util.LinkedHashMap()

    fun snapshotDialers(): MutableList<Dialer> {
        synchronized(dialers) { return ArrayList(dialers.values) }
    }

    /** Give every target its first retry back. A network appearing is good news for all of them. */
    fun resetBackoff() {
        for (d in snapshotDialers()) d.resetBackoff()
    }

    /**
     * The link registered for this peer is closed: the dialers that deferred to it take over at once.
     *
     * Not when the peer said it was going to sleep. It dials out itself when it wakes, so its other
     * targets wait out the slow rate they are on, as the one that carried the link does.
     */
    fun linkReleased(pid: String?) {
        if (pid == null || peers.isIdle(pid)) return
        for (d in snapshotDialers()) d.linkReleased(pid)
    }

    /**
     * Targets a handshake has proved to be this device, normalised. Guarded by [dialers], because
     * such a target has no dialer: the two change together.
     *
     * Held in memory rather than written to the configuration: it is a *discovery*, not a setting, and
     * an address that leads here today may be another device's on the next network. [forget] clears it.
     */
    private val selfTargets = mutableSetOf<String>()

    /** Stop every dialer and forget them all, for shutdown. */
    fun cancelDialers() {
        for (d in snapshotDialers()) d.cancel()
        synchronized(dialers) { dialers.clear() }
    }

    /**
     * Start a dialer for every target the configuration names, and stop the ones it no longer does.
     *
     * Called at start-up, on every reload, and after every browse, or in its place where discovery is
     * off, which covers a network change. Dialers for targets that survive are left running: a
     * configuration change that adds a peer should not disconnect the others.
     */
    fun syncDialers() {
        val cfg = device.config()
        val want: MutableSet<String> = java.util.LinkedHashSet(cfg.peers)
        // One per advertisement, not one for "the LAN". Each gets its own back-off and its own row
        // in the sheet, and a peer that leaves takes its dialer with it at the next browse.
        if (cfg.discovery) for (name in discovered.keys) want.add(MDNS + name)
        val cancel: MutableList<Dialer> = ArrayList()
        synchronized(dialers) {
            val it = dialers.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                // A link that came up while the browse gave its peer up is kept, and looked at again next time.
                val linked = cfg.discovery && isMdns(e.key) && e.value.live?.isOpen() == true
                if (!want.contains(e.key) && !linked) { cancel.add(e.value); it.remove() }
            }
            for (t in want) {
                if (dialers.containsKey(t) || selfTargets.contains(ConfigChecks.normalisePeer(t))) continue
                val d = Dialer(ctx, t, lock, peers, device, this, host)
                dialers[t] = d
                val th = Thread(d, "clipsync-dial-" + (if (isMdns(t)) instanceOf(t) else t))
                th.isDaemon = true
                th.start()
            }
        }
        for (d in cancel) d.cancel()
    }

    override fun open(target: String): Link {
        val net = host.activeNetwork()
        if (!isMdns(target)) return Link.toPeer(ctx, linkOwner, target, net)
        val inst = discovered[instanceOf(target)]
        if (inst == null) throw Dialer.NotAdvertised()
        return Link.viaMdns(ctx, linkOwner, target, inst, net)
    }

    override fun reachedSelf(d: Dialer, began: Int) {
        // One rule for both kinds of target. A listed address that is this device stays so
        // on this network; and an advertisement that is this device is *our own*, which no
        // amount of retrying will change either, because the device advertises on the same
        // LAN it browses, so it finds itself every time. Marking the target as self is what
        // stops the discovery loop recreating this dialer, and leaving the map is what lets
        // a new one start once forget() has cleared the mark. Without a dialer the sheet
        // has no row for the target, and it needs none: there is nothing here to fix.
        val current = synchronized(dialers) {
            if (dialers[d.target] === d) dialers.remove(d.target)
            // One reached before the network or the configuration changed says nothing about
            // what the address is now.
            (began == era).also { if (it) selfTargets.add(ConfigChecks.normalisePeer(d.target)) }
        }
        if (current) Logger.i("not retrying ${d.target} until the network or the configuration changes")
        else syncDialers()
    }

    // ------------------------------------------------------------------ local discovery
    /**
     * Peers seen advertising on the LAN, by advertised name.
     *
     * A browse is a multicast round trip and a radio wake-up, so its result is kept rather than
     * repeated per dial, but only until a few browses in a row have missed it ([MDNS_MISSES]), so a
     * laptop leaving the network is noticed rather than believed for a whole day.
     */
    private val discovered: MutableMap<String, Mdns.Instance> = java.util.concurrent.ConcurrentHashMap()
    /** How many browses in a row have missed each of [discovered]. Under [browseLock]. */
    private val missed: MutableMap<String, Int> = HashMap()
    /** Why nothing has been found, for the sheet; null once discovery has a peer of its own. */
    @Volatile
    private var discoveryState: String? = null
    /**
     * Counts the networks and configurations there have been. What was begun in an earlier one, a
     * browse or a link being opened, is about somewhere else by the time it ends, and is dropped.
     */
    @Volatile
    override var era = 0
        private set
    /** Its own monitor, for the same reason the back-off has one: a clipboard copy is not news here. */
    private val browseLock = Any()
    /** Counts the calls of [rebrowse], so that one made while a browse runs is not lost on it. */
    private var browseAsked = 0
    private var browser: Thread? = null

    fun state(): String? {
        return discoveryState
    }

    /**
     * Forget everything learned about targets so far: every advertisement seen, and which of the
     * targets are this device. The LAN they were on is not the one this device is on now, or the
     * settings that found them have changed. The browse repopulates it, and a stale instance is worse
     * than none.
     */
    fun forget() {
        synchronized(browseLock) {
            era++
            discovered.clear()
            missed.clear()
            discoveryState = null
        }
        synchronized(dialers) { selfTargets.clear() }
    }

    fun startBrowsing() {
        val b = Thread(this::browseLoop, "clipsync-browse")
        browser = b
        b.isDaemon = true
        b.start()
    }

    fun stopBrowsing() {
        browser?.interrupt()
    }

    private fun browseLoop() {
        while (device.isRunning()) {
            val asked = synchronized(browseLock) { browseAsked }
            if (device.usesLocalNetwork(ctx) && device.hasNetwork() && (device.isScreenOn() || host.worthWaking())) {
                host.advertiseIfAllowed()
                browse()
            } else {
                discoveryState = null
                // A listed address that was this device on the last network may be another on this one.
                if (!device.usesLocalNetwork(ctx)) syncDialers()
            }
            val until = Clock.sinceBoot() + REBROWSE_MS
            synchronized(browseLock) {
                // Not entered at all when a browse was asked for while the last one ran: that one looked
                // at the network as it was before.
                while (browseAsked == asked) {
                    val left = until - Clock.sinceBoot()
                    if (left <= 0) break
                    try { (browseLock as Object).wait(left) } catch (e: InterruptedException) { return }
                }
            }
        }
    }

    /** A network arrived, the screen came on, or the configuration changed: look again now. */
    fun rebrowse() {
        synchronized(browseLock) {
            browseAsked++
            (browseLock as Object).notifyAll()
        }
    }

    private fun browse() {
        val began = era
        val net = host.activeNetwork()
        val found = Mdns.discover(ctx, net, device.config().mdnsTimeoutMs.toLong())
        // An open link is better evidence of its peer than an advertisement, which some networks filter,
        // and a target that is dropped takes its link with it.
        val linked = snapshotDialers().filter { isMdns(it.target) && it.live?.isOpen() == true }
            .map { instanceOf(it.target) }.toSet()
        synchronized(browseLock) {
            if (began != era) return        // see [era]; the loop browses again at once
            // Our own advertisement is on the same LAN we are browsing, so we find ourselves every time.
            // The handshake is what proves it, and syncDialers() leaves out what it proved.
            for (i in found) discovered[i.name] = i
            val here = found.map { it.name }.toSet() + linked
            missed.keys.removeAll(here)
            for (name in discovered.keys - here) {
                val times = (missed[name] ?: 0) + 1
                missed[name] = times
                if (times >= MDNS_MISSES) {
                    discovered.remove(name)
                    missed.remove(name)
                }
            }
        }
        // This device's own advertisement is no peer found.
        val none = synchronized(dialers) { discovered.keys.all { ConfigChecks.normalisePeer(MDNS + it) in selfTargets } }
        synchronized(browseLock) {
            if (began == era) discoveryState = if (none) ctx.getString(R.string.discovery_none) else null
        }
        syncDialers()
        host.refreshStatus()    // the sheet's list of targets just changed; do not wait for a heartbeat
    }
}
