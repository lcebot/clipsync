@file:Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")

package io.github.lcebot.clipsync.service

import android.content.Context
import android.net.Network
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.config.Config
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Introduction
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.LocalNetwork
import io.github.lcebot.clipsync.network.Mdns
import io.github.lcebot.clipsync.network.PeerRegistry
import io.github.lcebot.clipsync.security.Node
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * How this device finds its peers and how they find it: the listening socket and its mDNS
 * advertisement, the LAN browse, and one [Dialer] per target.
 *
 * The dialers live here rather than beside the links they open because the browse is what creates
 * and retires the ones for the LAN: a target per advertised instance, rebuilt from [discovered] after
 * every browse, so those targets and the advertisements are one fact.
 *
 * **Locking.** The dialers sleep on the device's [lock], the gate the device notifies whenever
 * there is work. Everything else here has a monitor of its own, and none of them is held while
 * another is taken: each dialer's retry monitor carries its back-off, and the dialer's own whether
 * it still takes a link; [browseLock] guards the browse interval, [era] and what a browse found;
 * [listenLock] keeps the listening socket and its advertisement belonging to one start; and the
 * dialer map guards itself and [selfTargets].
 */
internal class Discovery(
    private val ctx: Context,
    /** The device's one monitor; see the service's KDoc. */
    private val lock: Any,
    private val peers: PeerRegistry,
    private val serverHandler: Server.Handler,
    private val linkOwner: Link.Owner,
    private val device: DeviceState,
    private val host: Host,
) {
    /** What finding peers needs from the device, besides its [DeviceState]. */
    internal interface Host {
        /** Is the active network Wi-Fi or Ethernet? Chooses the back-off cap. */
        fun onLan(): Boolean

        fun activeNetwork(): Network?

        /** Is a clip still waiting to go out? See `ClipboardBridge.worthWaking`. */
        fun worthWaking(): Boolean

        /** Everything that has to happen once a link's owner is done with it. */
        fun teardown(l: Link)

        /** Re-derive and publish the status: a target's row just changed. */
        fun refreshStatus()
    }

    companion object {
        /** A bind the port refused is tried again for 10 s, matching the PC. */
        private const val LISTEN_RETRIES = 40
        private const val LISTEN_RETRY_MS = 250L
        /**
         * How long a dialer waits, with the screen off, after a link it opened to deliver a clip.
         *
         * Not the ordinary minimum: a burst ends in success, so the doubling ladder does not apply,
         * but the gate that should close afterwards only closes once every live peer has the clip. When
         * it does not, this is the only thing standing between the device and a connect-per-second while
         * it is asleep. Thirty seconds still delivers promptly to a peer that comes back, and costs two
         * wake-ups a minute instead of sixty.
         */
        private const val BURST_RETRY_MS = 30_000L
        /**
         * Reconnect back-off (doubling), capped per transport.
         *
         * The two caps differ, and the split only earns its keep because they do. What makes them
         * different is what a retry costs and what it is likely to buy. On Wi-Fi a connect is cheap
         * and the peer is usually a machine on the same LAN that will come back within the minute, so
         * a minute is the right ceiling. On cellular every attempt pulls the modem out of its idle
         * state, and the thing on the other end is typically a PC at home that is off for the
         * evening, so retrying it every minute all evening buys nothing and costs battery all night.
         * Five minutes is still prompt enough that nobody watches for it, because a network change or
         * the screen coming on resets the ladder to [BACKOFF_MIN_MS] anyway, and those are what
         * actually end most waits.
         */
        private const val BACKOFF_MIN_MS = 1_000L
        private const val BACKOFF_MAX_WIFI_MS = 60_000L
        private const val BACKOFF_MAX_MOBILE_MS = 300_000L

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

        /**
         * What the sheet says about a dial that failed: what the user can check or do. The error itself
         * is in the log.
         */
        private fun failureText(e: Exception): Int = when (e) {
            is Introduction.OtherVersion -> R.string.peer_other_version
            is Introduction.OtherKey -> R.string.peer_other_key
            is UnknownHostException -> R.string.peer_unknown_host
            // A machine that is off does not answer on the LAN either, which arrives as no route to it.
            is SocketTimeoutException, is NoRouteToHostException -> R.string.peer_timeout
            is ConnectException -> when ((e.cause as? ErrnoException)?.errno) {
                OsConstants.ECONNREFUSED -> R.string.peer_not_listening
                OsConstants.ETIMEDOUT, OsConstants.EHOSTUNREACH -> R.string.peer_timeout
                else -> R.string.peer_failed
            }
            else -> R.string.peer_failed
        }
    }

    /** The target's advertisement is gone, so there is no address to dial. */
    private class NotAdvertised : IOException("no longer advertising on this network")

    /**
     * May this device look for peers on the LAN and be found there: both the setting and the system
     * have to allow it. Asked each time, because the permission can be granted while this runs.
     */
    private fun onLocalNetwork(): Boolean = device.config().discovery && LocalNetwork.granted(ctx)

    // ------------------------------------------------------------------ listening
    @Volatile
    private var server: Server? = null
    @Volatile
    private var advert: Mdns.Advert? = null
    /** Bumped by every start and stop, so a bind still retrying for an older start gives up. */
    private var listenGen = 0
    private val listenLock = Any()

    /**
     * Bind the port and advertise, replacing whatever was there before.
     *
     * Called at start-up and on every reload, because both halves depend on settings the user can
     * change: the port on one, the discovery switch on the other. Restarting them is cheap and is
     * the only thing that is certainly correct: a port that did not change is rebound to itself.
     *
     * Neither failure is fatal. A device that cannot listen can still dial out, and one that
     * cannot advertise can still be reached at a listed address; both are worth a line in the log
     * and nothing more, because stopping the service over them would take away what still works.
     */
    fun startListening() {
        stopListening()
        val gen = synchronized(listenLock) { ++listenGen }
        if (!listen(gen, false)) {
            // The socket closed a moment ago can hold the port until its accept thread lets go of it,
            // so a reload can find it still taken. The PC waits it out the same way.
            Thread({
                for (i in 1..LISTEN_RETRIES) {
                    try { Thread.sleep(LISTEN_RETRY_MS) } catch (e: InterruptedException) { return@Thread }
                    if (!device.isRunning() || listen(gen, i == LISTEN_RETRIES)) return@Thread
                }
            }, "clipsync-listen").start()
        }
    }

    /**
     * One try at binding for start [gen]; true when done, which includes a newer start having taken over.
     *
     * Advertises on success, whichever try that was: an advertisement for a port nobody is
     * listening on would send every peer that finds it into a refused connect, and one made only
     * after the first try would leave a device whose bind succeeded on a retry unfindable.
     */
    private fun listen(gen: Int, last: Boolean): Boolean {
        synchronized(listenLock) {
            if (gen != listenGen) return true
            val cfg = device.config()
            return try {
                server = Server.start(ctx, serverHandler, cfg.port)
                Logger.i("listening on [::]:" + cfg.port)
                republishAdvert(null)
                true
            } catch (e: Exception) {
                if (last) Logger.w("cannot listen on port " + cfg.port + ": " + e +
                        "; this device can still reach peers, but no peer can reach it")
                false
            }
        }
    }

    /**
     * Drop the mDNS registration and make a new one, if this device should have one at all.
     *
     * Two callers, which is why it is a method: start-up (and every reload, where the port or the
     * discovery switch may have changed) and a network change. Both matter because a registration is
     * made on one network and means nothing on the next; without re-registering here, a phone that
     * moved to another Wi-Fi would go on browsing perfectly while being unfindable itself.
     *
     * Tied to the same switch as browsing: "Local network discovery" is one idea to the user, and
     * a device that looks for peers on the LAN but hides from them is not one of the ways anybody
     * wants it to work. Without [LocalNetwork] access there is neither, and the settings page says so.
     *
     * @param why a phrase for the log when this is a re-advertisement, or null at start-up, where
     *            "listening on …" has already said everything
     */
    fun republishAdvert(why: String?) {
        // Under the listener's lock, so the advertisement always belongs to the server of the
        // current start: a network change and a bind landing on a retry cannot interleave and
        // leave two registrations, or one for a server that has just been stopped.
        synchronized(listenLock) {
            val a = advert
            advert = null
            a?.close()
            val cfg = device.config()
            if (!onLocalNetwork() || server == null) return
            advert = Mdns.advertise(ctx, Node.name(), cfg.port)
            if (why != null && advert != null) Logger.i("mDNS re-advertising $why")
        }
    }

    /**
     * Advertise if nothing is advertised and it may be: access was granted since the last try, or the
     * system refused that one. Every round of the browse loop asks, which sets the pace of the retries.
     */
    private fun advertiseIfAllowed() {
        synchronized(listenLock) {
            val a = advert
            if (a == null) republishAdvert("now that it can")
            else if (a.failed) republishAdvert("after a failure")
        }
    }

    fun stopListening() {
        val (s, a) = synchronized(listenLock) {
            listenGen++
            val old = server
            val ad = advert
            server = null
            advert = null
            Pair(old, ad)
        }
        s?.close()
        a?.close()
    }

    // ------------------------------------------------------------------ one dialer per target
    /** One dialer per target, keyed by the target. Rebuilt when the configuration changes. */
    private val dialers: MutableMap<String, Dialer> = java.util.LinkedHashMap()

    fun snapshotDialers(): MutableList<Dialer> {
        synchronized(dialers) { return ArrayList(dialers.values) }
    }

    private fun backoffMax(): Long {
        return if (host.onLan()) BACKOFF_MAX_WIFI_MS else BACKOFF_MAX_MOBILE_MS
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
    fun linkReleased(session: String?) {
        if (session == null || peers.isIdle(session)) return
        for (d in snapshotDialers()) d.linkReleased(session)
    }

    /**
     * Targets a handshake has proved to be this device, normalised. Guarded by [dialers], because
     * such a target has no dialer: the two change together.
     *
     * Held in memory rather than written to the configuration: it is a *discovery*, not a setting, and
     * an address that leads here today may be another device's on the next network. [forget] clears it.
     */
    private val selfTargets: MutableSet<String> = java.util.HashSet()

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
                if (dialers.containsKey(t) || selfTargets.contains(Config.normalisePeer(t))) continue
                val d = Dialer(t)
                dialers[t] = d
                val th = Thread(d, "clipsync-dial-" + (if (isMdns(t)) instanceOf(t) else t))
                th.isDaemon = true
                th.start()
            }
        }
        for (d in cancel) d.cancel()
    }

    /**
     * Keeps one link to one target alive, with its own back-off.
     *
     * **Its own**, and that is the point of one thread per target rather than one loop over
     * them: a peer that is switched off must not slow the redial of one that is merely rebooting.
     * A single shared back-off would do exactly that, and it would be invisible while there was
     * only ever one target to punish.
     */
    internal inner class Dialer(
        /** A listed address, or [MDNS] for the peer found on the local network. */
        val target: String
    ) : Runnable {
        @Volatile
        var live: Link? = null
            private set
        @Volatile
        private var stop = false
        @Volatile
        private var backoff: Long = BACKOFF_MIN_MS
        /**
         * The link that won this target's peer, while a duplicate is being suppressed.
         *
         * Dial-time suppression: once a handshake has proved that two targets are one machine,
         * there is no reason to keep proving it. Held as the winning Link rather than as a flag so
         * it heals itself: once that link closes, this target dials again, which is what makes it a
         * suppression rather than a permanent surrender. [linkReleased] ends the wait at that moment.
         */
        @Volatile
        private var deferredTo: Link? = null
        /** Why this target is not connected, for the sheet. Null while it is. */
        @Volatile
        var lastError: String? = null
        /**
         * What kind of reason [lastError] is.
         *
         * Set only through [note], so the two cannot drift apart, which they would, being
         * assigned at seven different points in one loop. See [Status.Why].
         */
        @Volatile
        var lastWhy: Status.Why = Status.Why.WAITING
        /**
         * The node the last handshake on this target reached.
         *
         * The link is gone by the time the dialler asks what its silence means, so the session has to
         * outlive it, because it is the only handle on [PeerRegistry.isIdle], which is keyed by peer
         * and not by target precisely because a target is not who you reach. The status reads it
         * too, for the sheet.
         */
        @Volatile
        var lastPeerSession: String? = null

        private fun note(reason: String?, why: Status.Why) {
            lastError = reason
            lastWhy = why
        }

        private fun connected() {
            lastError = null
            lastWhy = Status.Why.WAITING
        }
        /**
         * The back-off's own monitor.
         *
         * Separate from `lock`, which is what the device's `wake()` notifies on every clipboard
         * copy: the two waits ask different questions, and sharing a monitor would answer one with
         * the other. The gate asks "is there work", which a new clip answers; the back-off asks "has
         * the world changed", which only a network change or a shutdown answers; a clipboard copy
         * must not cancel every dialer's back-off and force an immediate reconnect.
         */
        private val retry = Any()

        fun cancel() {
            val l = synchronized(this) {
                stop = true
                live
            }
            synchronized(retry) { (retry as Object).notifyAll() }
            l?.close()
        }

        /**
         * Take `l`, whose opening began in `began`, as this target's link, unless it is out of date by
         * now: the target was cancelled, or the network or the configuration changed, while it was
         * being opened. Whoever closes the links on such a change closes the ones in [live], and until
         * here this one was not among them. It is put there before the look at [era], so that a change
         * in between is either seen here or finds the link.
         */
        private fun take(l: Link, began: Int): Boolean {
            synchronized(this) {
                live = l
                if (!stop && began == era) return true
                live = null
                return false
            }
        }

        fun resetBackoff() {
            synchronized(retry) {
                backoff = BACKOFF_MIN_MS
                (retry as Object).notifyAll()      // a new network is a real new chance: do not sit out the wait
            }
        }

        /** The link to `session` is gone. See [Discovery.linkReleased]. */
        fun linkReleased(session: String) {
            if (deferredTo?.peerSession() == session) resetBackoff()
        }

        /** Whether the link this target deferred to has closed, for a peer that is not asleep. */
        private fun deferralLapsed(): Boolean {
            val held = deferredTo ?: return false
            return !held.isOpen() && !peers.isIdle(held.peerSession())
        }

        override fun run() {
            while (device.isRunning() && !stop) {
                synchronized(lock) {
                    // Hold a link while the screen is on, or while something is waiting to go out,
                    // and never try without a network (the callback wakes us when one appears).
                    //
                    // No timeout: everything that can open this gate already notifies it, namely the
                    // device's wake(), which a new clip, the screen coming on and a network change all
                    // call, and its onDestroy, so a poll would only wake every dialer a minute to
                    // discover nothing had changed and rewrite status.json for no reason.
                    // On a sleeping phone that is exactly the kind of CPU and file-write churn Doze
                    // batching exists to prevent. The heartbeat keeps status.json fresh; this does
                    // not need to.
                    while (device.isRunning() && !stop &&
                            ((!device.isScreenOn() && !host.worthWaking()) || !device.hasNetwork())) {
                        try { (lock as Object).wait() } catch (ignored: InterruptedException) {}
                    }
                }
                if (!device.isRunning() || stop) return

                // Dial-time suppression. Once a handshake has proved this target is a machine
                // another target already holds, stop proving it: a successful connect, handshake and
                // BYE once per back-off is the most expensive way possible to learn something we
                // already know. It lapses the moment the winning link closes, so this is a deferral
                // and not a surrender: if the other route dies, this one takes over.
                // Already connected by another route, most often because the peer dialled us while
                // this dialler was waiting out its back-off. Adopting that link as the one to defer
                // to costs nothing and saves the round trip this would otherwise make to be told the
                // same thing: connect, handshake, lose the dedup, BYE. The deferral lapses when that
                // link closes, exactly as it does when this dialler loses a tiebreak itself. Asked
                // again once that link has closed, because another may have replaced it.
                if (deferredTo?.isOpen() != true) {
                    val lp = lastPeerSession
                    if (lp != null) {
                        val other = peers.linkTo(lp)
                        if (other != null && other.isOpen()) deferredTo = other
                    }
                }
                val held = deferredTo
                if (held != null && held.isOpen()) {
                    // Quietly: this is not a retry, and logging "retry in 60s" once a minute for a
                    // target that is deliberately not being dialled reads as a fault when it is the
                    // fix working. The one line when it started is the whole story.
                    waitBackoff(false)
                    continue
                }
                deferredTo = null

                var burst = false
                var l: Link? = null
                val began = era
                try {
                    val opened = open()
                    l = opened
                    lastPeerSession = opened.peerSession()
                    val current = take(opened, began)
                    val winner = if (current) peers.register(opened) else null
                    if (!current) {
                        Logger.i("$target: closed, the network or the settings changed while it was connecting")
                        backoff = BACKOFF_MIN_MS
                    } else if (winner == null) {
                        backoff = BACKOFF_MIN_MS
                        connected()
                        burst = opened.run()
                    } else {
                        // Not a fault: two routes to one machine, and this is the pair choosing the
                        // one already carrying traffic. Reported so the row is not silent, coloured
                        // as ordinary information because that is what it is.
                        note(ctx.getString(R.string.peer_same_as, winner.target), Status.Why.NOTED)
                        // A duplicate of a peer another target already holds. Remember which link
                        // won, so the next round skips the dial entirely instead of connecting and
                        // handshaking only to be rejected again.
                        deferredTo = winner
                        backoff = backoffMax()
                        Logger.i(target + ": deferring to " + winner.target + " while that link is open")
                    }
                } catch (e: Introduction.SelfConnection) {
                    // One rule for both kinds of target. A listed address that is this device stays so
                    // on this network; and an advertisement that is this device is *our own*, which no
                    // amount of retrying will change either, because the device advertises on the same
                    // LAN it browses, so it finds itself every time. Marking the target as self is what
                    // stops the discovery loop recreating this dialer, and leaving the map is what lets
                    // a new one start once forget() has cleared the mark. Without a dialer the sheet
                    // has no row for the target, and it needs none: there is nothing here to fix.
                    Logger.i(e.message.toString())
                    val current = synchronized(dialers) {
                        if (dialers[target] === this) dialers.remove(target)
                        // One reached before the network or the configuration changed says nothing about
                        // what the address is now.
                        (began == era).also { if (it) selfTargets.add(Config.normalisePeer(target)) }
                    }
                    if (current) Logger.i("not retrying $target until the network or the configuration changes")
                    else syncDialers()
                    return
                } catch (e: Exception) {
                    if (l != null) {
                        // A link that was up and ended: the network changed, the configuration was
                        // reloaded, the heartbeat found it dead, or the peer went away. Nothing to act
                        // on yet, so no fault; if the peer cannot be reached again, the next dial says why.
                        if (l.isOpen()) Logger.i("$target: $e")
                        note(ctx.getString(R.string.peer_disconnected), Status.Why.WAITING)
                    } else if (e is NotAdvertised) {
                        // The peer left the network, which is the ordinary end of a visit. The target goes
                        // too, once enough browses have missed it.
                        note(ctx.getString(R.string.peer_disconnected), Status.Why.WAITING)
                    } else {
                        Logger.i("$target: $e")
                        // The one branch that IS a fault: a timeout, a refusal, a name that will not
                        // resolve.
                        note(ctx.getString(failureText(e)), Status.Why.FAULT)
                        // And it is not merely asleep: a device that will not answer at all has a
                        // better explanation than the last one it gave, and this is also what keeps a
                        // peer switched off while idle from reading as *Idle* for the life of the
                        // process.
                        val lp = lastPeerSession
                        if (lp != null) peers.notIdle(lp)
                    }
                } finally {
                    if (l != null) host.teardown(l)
                    live = null
                    // A link that ended without an exception ended cleanly: the peer closed, or a
                    // burst finished. Without a reason here the target shows in the sheet with a
                    // blank line and no account of the silence that follows. Not a fault: a clean
                    // close is the screen-off path working, and there is nothing to act on.
                    if (lastError == null) note(ctx.getString(R.string.peer_disconnected), Status.Why.WAITING)
                    host.refreshStatus()
                }
                if (!device.isRunning() || stop) return
                // Why this target is not connected, in the order the answers override each other.
                //
                // Another route won, first: it is the only one with somewhere better to point, and
                // the only one that can lapse on its own when that route closes.
                val endedPid = if (l != null && l.endedOnPurpose()) l.peerSession() else null
                val winner = peers.linkTo(endedPid)
                val lp = lastPeerSession
                if (winner != null && winner.isOpen() && winner !== l) {
                    deferredTo = winner
                    note(ctx.getString(R.string.peer_same_as, winner.target), Status.Why.NOTED)
                    backoff = backoffMax()
                } else if (lp != null && peers.isIdle(lp)) {
                    // It said it was going to sleep. This device keeps listening and the peer dials
                    // out the moment its screen comes on, so the long wait costs nothing that a
                    // redial would buy. Asked of the registry rather than of this link, because the
                    // goodbye may have arrived on an inbound one that this dialler never sees.
                    //
                    // The wait is long, not infinite, and that is deliberate: suppressing the dial
                    // outright would be cheaper still, and would leave a peer that was switched off
                    // while idle reading as *Idle* forever, since the only things that clear the
                    // claim are a handshake and a failed dial. One connect per minute, and only
                    // while this device's own screen is on, or the gate above stops it, buys a
                    // state that corrects itself instead of one that needs a timeout to babysit it.
                    note(ctx.getString(R.string.peer_idle), Status.Why.ASLEEP)
                    backoff = backoffMax()
                } else if (l != null && l.endedOnPurpose()) {
                    // Closed on purpose, reason unknown or no longer relevant. Redialling straight
                    // away would rebuild exactly the link that was just discarded.
                    backoff = backoffMax()
                } else if (burst && !device.isScreenOn()) {
                    // With the screen on again there is every reason to be back at once. Off, a burst
                    // ending is success, so no back-off ladder, but not *no delay*, and not
                    // a 1 s floor either. The gate normally closes right after, because
                    // the clip has been released; it does not when another live peer has yet to take
                    // the same clip, or when a send failed before it could be marked delivered. Then
                    // this spins: connect, burst, close, connect. At one second that is up to three
                    // hundred connects and handshakes per dialer across the five-minute window a
                    // pending clip stays worth waking for, a bound in name only.
                    backoff = BURST_RETRY_MS
                }
                waitBackoff(true)
            }
        }

        private fun open(): Link {
            val net = host.activeNetwork()
            if (!isMdns(target)) return Link.toPeer(ctx, linkOwner, target, net)
            val inst = discovered[instanceOf(target)]
            if (inst == null) throw NotAdvertised()
            return Link.viaMdns(ctx, linkOwner, target, inst, net)
        }

        private fun waitBackoff(say: Boolean) {
            if ((!device.isScreenOn() && !host.worthWaking()) || !device.hasNetwork()) return
            val wait = Math.min(backoff, backoffMax())
            if (say) Logger.i(target + ": retry in " + wait / 1000 + "s (" + (if (host.onLan()) "lan" else "mobile") + ")")
            // A deadline and a loop, not a bare wait(ms): a single wait returns on ANY notify, and
            // on a spurious wake-up too. Waiting out the remainder each time is what makes the
            // logged interval the interval that is served.
            val until = SystemClock.elapsedRealtime() + wait
            synchronized(retry) {
                while (device.isRunning() && !stop) {
                    // Asked under the monitor that linkReleased() notifies on, so a link that closed
                    // between this dialler deferring to it and this wait is not slept through.
                    if (deferralLapsed()) { backoff = BACKOFF_MIN_MS; return }
                    val left = until - SystemClock.elapsedRealtime()
                    if (left <= 0) break
                    val was = backoff
                    try { (retry as Object).wait(left) } catch (ignored: InterruptedException) { return }
                    if (backoff != was) return     // resetBackoff(): a genuinely new chance
                }
            }
            if (backoff == wait) backoff = Math.min(wait * 2, backoffMax())
            else if (backoff > backoffMax()) backoff = backoffMax()
        }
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
    internal var era = 0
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
            if (onLocalNetwork() && device.hasNetwork() && (device.isScreenOn() || host.worthWaking())) {
                advertiseIfAllowed()
                browse()
            } else {
                discoveryState = null
                // A listed address that was this device on the last network may be another on this one.
                if (!onLocalNetwork()) syncDialers()
            }
            val until = SystemClock.elapsedRealtime() + REBROWSE_MS
            synchronized(browseLock) {
                // Not entered at all when a browse was asked for while the last one ran: that one looked
                // at the network as it was before.
                while (browseAsked == asked) {
                    val left = until - SystemClock.elapsedRealtime()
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
        val none = synchronized(dialers) { discovered.keys.all { Config.normalisePeer(MDNS + it) in selfTargets } }
        discoveryState = if (none) ctx.getString(R.string.discovery_none) else null
        syncDialers()
        host.refreshStatus()    // the sheet's list of targets just changed; do not wait for a heartbeat
    }
}
