@file:Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")

package io.github.lcebot.clipsync.service

import android.content.Context
import android.system.ErrnoException
import android.system.OsConstants
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Introduction
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.PeerRegistry
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Keeps one link to one target alive, with its own back-off.
 *
 * **Its own**, and that is the point of one thread per target rather than one loop over
 * them: a peer that is switched off must not slow the redial of one that is merely rebooting.
 * A single shared back-off would do exactly that, and it would be invisible while there was
 * only ever one target to punish.
 */
internal class Dialer(
    private val ctx: Context,
    /** A listed address, or the name of a peer found on the local network, see [Discovery.isMdns]. */
    val target: String,
    /** The device's one monitor, whose gate every dialer sleeps on; see the service's KDoc. */
    private val lock: Any,
    private val peers: PeerRegistry,
    private val device: DeviceState,
    private val targets: Targets,
    private val host: Host,
) : Runnable {
    /** What keeping a link up needs from the device, besides its [DeviceState]. */
    internal interface Host {
        /** Is the active network Wi-Fi or Ethernet? Chooses the back-off cap. */
        fun onLan(): Boolean

        /** Is a clip still waiting to go out? See `PendingClip.worthWaking`. */
        fun worthWaking(): Boolean

        /** Everything that has to happen once a link's owner is done with it. */
        fun teardown(l: Link)

        /** Re-derive and publish the status: a target's row just changed. */
        fun refreshStatus()
    }

    /** The set of targets this dialer is one of. */
    internal interface Targets {
        /** Which network and configuration this is; see [Discovery.era]. */
        val era: Int

        /** Open a link to `target`. Throws [NotAdvertised] for one that has left the network. */
        fun open(target: String): Link

        /** `d`, which began to dial in [era] `began`, reached this device. It ends, and takes itself out. */
        fun reachedSelf(d: Dialer, began: Int)
    }

    /** The target's advertisement is gone, so there is no address to dial. */
    internal class NotAdvertised : IOException("no longer advertising on this network")

    private companion object {
        /**
         * How long a dialer waits, with the screen off, after a link it opened to deliver a clip.
         *
         * Not the ordinary minimum: a burst ends in success, so the doubling ladder does not apply,
         * but the gate that should close afterwards only closes once every live peer has the clip. When
         * it does not, this is the only thing standing between the device and a connect-per-second while
         * it is asleep. Thirty seconds still delivers promptly to a peer that comes back, and costs two
         * wake-ups a minute instead of sixty.
         */
        const val BURST_RETRY_MS = 30_000L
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
        const val BACKOFF_MIN_MS = 1_000L
        const val BACKOFF_MAX_WIFI_MS = 60_000L
        const val BACKOFF_MAX_MOBILE_MS = 300_000L

        /**
         * What the sheet says about a dial that failed: what the user can check or do. The error itself
         * is in the log.
         */
        fun failureText(e: Exception): Int = when (e) {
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
     * The link is gone by the time the dialler asks what its silence means, so its `device` has to
     * outlive it, because it is the only handle on [PeerRegistry.isIdle], which is keyed by peer
     * and not by target precisely because a target is not who you reach. The status reads it
     * too, for the sheet.
     */
    @Volatile
    var lastPeer: String? = null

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
     * here this one was not among them. It is put there before the look at [Targets.era], so that a change
     * in between is either seen here or finds the link.
     */
    private fun take(l: Link, began: Int): Boolean {
        synchronized(this) {
            live = l
            if (!stop && began == targets.era) return true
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

    /** The link to the peer `pid` is gone. See [Discovery.linkReleased]. */
    fun linkReleased(pid: String) {
        if (deferredTo?.peerDevice() == pid) resetBackoff()
    }

    /** Whether the link this target deferred to has closed, for a peer that is not asleep. */
    private fun deferralLapsed(): Boolean {
        val held = deferredTo ?: return false
        return !held.isOpen() && !peers.isIdle(held.peerDevice())
    }

    override fun run() {
        while (device.isRunning() && !stop) {
            synchronized(lock) {
                // Hold a link while the screen is on, or while something is waiting to go out,
                // and never try without a network (the callback wakes us when one appears).
                //
                // No timeout: everything that can open this gate already notifies it, namely the
                // device's wake(), which a new clip, one that waits again, the screen coming on and a
                // network change all call, and its onDestroy, so a poll would only wake every dialer
                // a minute to discover nothing had changed and rewrite status.json for no reason.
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
                val lp = lastPeer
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
            val began = targets.era
            try {
                val opened = targets.open(target)
                l = opened
                lastPeer = opened.peerDevice()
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
                Logger.i(e.message.toString())
                targets.reachedSelf(this, began)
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
                    val lp = lastPeer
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
            val endedPid = if (l != null && l.endedOnPurpose()) l.peerDevice() else null
            val winner = peers.linkTo(endedPid)
            val lp = lastPeer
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

    private fun backoffMax(): Long {
        return if (host.onLan()) BACKOFF_MAX_WIFI_MS else BACKOFF_MAX_MOBILE_MS
    }

    private fun waitBackoff(say: Boolean) {
        if ((!device.isScreenOn() && !host.worthWaking()) || !device.hasNetwork()) return
        val wait = Math.min(backoff, backoffMax())
        if (say) Logger.i(target + ": retry in " + wait / 1000 + "s (" + (if (host.onLan()) "lan" else "mobile") + ")")
        // A deadline and a loop, not a bare wait(ms): a single wait returns on ANY notify, and
        // on a spurious wake-up too. Waiting out the remainder each time is what makes the
        // logged interval the interval that is served.
        val until = Clock.sinceBoot() + wait
        synchronized(retry) {
            while (device.isRunning() && !stop) {
                // Asked under the monitor that linkReleased() notifies on, so a link that closed
                // between this dialler deferring to it and this wait is not slept through.
                if (deferralLapsed()) { backoff = BACKOFF_MIN_MS; return }
                val left = until - Clock.sinceBoot()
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
