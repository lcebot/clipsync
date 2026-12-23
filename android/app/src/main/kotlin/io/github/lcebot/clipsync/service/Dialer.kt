@file:Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")

package io.github.lcebot.clipsync.service

import android.system.ErrnoException
import android.system.OsConstants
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
    /** A listed address, or the name of a peer found on the local network, see [Discovery.isMdns]. */
    val target: String,
    /** The device's one monitor, whose gate every dialer sleeps on; see [SyncCore]. */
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

        /** Is a clip still to be delivered to `peer`, or with null to anyone? See `PendingClip.worthWaking`. */
        fun worthWaking(peer: String?): Boolean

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
         * How long a dialer waits, with the screen off, after a link it opened to deliver a clip, or one
         * that did not last as long as this.
         *
         * Not the ordinary minimum: the link did open, so the doubling ladder does not apply,
         * but the gate that should close afterwards only closes once the peer has answered for the clip. When
         * it has not, this is the only thing standing between the device and a connect-per-second while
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

        /** What the sheet says about a dial that failed: what the user can check or do. The error is in the log. */
        fun reasonFor(e: Exception): Status.Reason = when (e) {
            is Introduction.OtherVersion -> Status.Reason.OTHER_VERSION
            is Introduction.OtherKey -> Status.Reason.OTHER_KEY
            is UnknownHostException -> Status.Reason.UNKNOWN_HOST
            // A machine that is off does not answer on the LAN either, which arrives as no route to it.
            is SocketTimeoutException, is NoRouteToHostException -> Status.Reason.TIMEOUT
            is ConnectException -> when ((e.cause as? ErrnoException)?.errno) {
                OsConstants.ECONNREFUSED -> Status.Reason.NOT_LISTENING
                OsConstants.ETIMEDOUT, OsConstants.EHOSTUNREACH -> Status.Reason.TIMEOUT
                else -> Status.Reason.FAILED
            }
            else -> Status.Reason.FAILED
        }
    }

    /** What came of one attempt, see [settle]. */
    private sealed interface Ended {
        /** The address is this device's own. */
        data object Self : Ended

        /** The network or the settings changed while it was connecting. */
        data object OutOfDate : Ended

        /** The peer has left the network, the ordinary end of a visit. */
        data object Gone : Ended

        /** No link could be opened. */
        class Failed(val e: Exception) : Ended

        /** The link was opened and given up at once, because the peer has `winner` already. */
        class Duplicate(val winner: Link) : Ended

        /** The link was up, for [lasted] ms. [burst] when it was closed because this device sleeps. */
        class Over(val link: Link, val lasted: Long, val burst: Boolean) : Ended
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
    /** Why this target is not connected, for the sheet. Null while it is, and before the first attempt ends. */
    @Volatile
    var cause: Status.Cause? = null
        private set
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

    /** The [Targets.era] in which [lastPeer] was reached. In another one the target may be another device. */
    private var reachedIn: Int? = null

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
                // device's wake(), which a new clip, the end of a link whose peer is still owed one, the
                // screen coming on and a network change all call, and its stop, so a poll would only wake
                // every dialer a minute to discover nothing had changed and rewrite status.json for no reason.
                // On a sleeping phone that is exactly the kind of CPU and file-write churn Doze
                // batching exists to prevent. The heartbeat keeps status.json fresh; this does
                // not need to.
                while (device.isRunning() && !stop && resting()) {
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

            val began = targets.era
            val ended = attempt(began)
            if (ended is Ended.Self) targets.reachedSelf(this, began)
            else settle(ended, began)
            host.refreshStatus()
            if (ended is Ended.Self || !device.isRunning() || stop) return
            waitBackoff(true)
        }
    }

    /** Dial the target and, unless its peer is connected already, keep the link up until it ends. */
    private fun attempt(began: Int): Ended {
        var l: Link? = null
        var upSince = 0L
        try {
            val opened = targets.open(target)
            l = opened
            lastPeer = opened.peerDevice()
            reachedIn = began
            if (!take(opened, began)) {
                Logger.i("$target: closed, the network or the settings changed while it was connecting")
                return Ended.OutOfDate
            }
            val winner = peers.register(opened)
            if (winner != null) {
                Logger.i(target + ": deferring to " + winner.target + " while that link is open")
                return Ended.Duplicate(winner)
            }
            backoff = BACKOFF_MIN_MS
            cause = null
            upSince = Clock.sinceBoot()
            val burst = opened.run()
            return Ended.Over(opened, Clock.sinceBoot() - upSince, burst)
        } catch (e: Introduction.SelfConnection) {
            Logger.i(e.message.toString())
            return Ended.Self
        } catch (e: NotAdvertised) {
            return Ended.Gone
        } catch (e: Exception) {
            val up = l
            if (up == null) {
                Logger.i("$target: $e")
                return Ended.Failed(e)
            }
            if (up.isOpen()) Logger.i("$target: $e")
            // Never up when it was turned away before it could run.
            return Ended.Over(up, if (upSince == 0L) 0 else Clock.sinceBoot() - upSince, burst = false)
        } finally {
            if (l != null) host.teardown(l)
            live = null
        }
    }

    /**
     * What the end of an attempt means: why the target is not connected, which link it defers to, and how
     * long it waits, which is the ladder's to say where nothing here does. The first answer that holds
     * counts.
     *
     * @param began the [Targets.era] the attempt began in
     */
    private fun settle(ended: Ended, began: Int) {
        val pid = lastPeer
        val link = (ended as? Ended.Over)?.link
        val onPurpose = link != null && link.endedOnPurpose()
        val winner = when {
            ended is Ended.Duplicate -> ended.winner
            onPurpose -> peers.linkTo(pid)?.takeIf { it.isOpen() && it !== link }
            else -> null
        }
        when {
            // Two routes to one machine, and this is the pair choosing the one that carries traffic already.
            // First, because it is the only answer with somewhere better to point. Remembered, so that the
            // next round skips the dial instead of connecting and shaking hands only to be rejected again.
            winner != null -> {
                deferredTo = winner
                cause = Status.Cause(Status.Reason.SAME_AS, winner.target)
                backoff = backoffMax()
            }
            // A timeout, a refusal, a name that will not resolve. A device that will not answer at all has a
            // better explanation than the last one it gave, and forgetting that is also what keeps a peer
            // switched off while idle from reading as *Idle* for the life of the process.
            ended is Ended.Failed -> {
                cause = Status.Cause(reasonFor(ended.e))
                if (pid != null) peers.notIdle(pid)
            }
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
            pid != null && peers.isIdle(pid) -> {
                cause = Status.Cause(Status.Reason.IDLE)
                backoff = backoffMax()
            }
            // The network changed, the settings were reloaded, the heartbeat found the link dead, or the
            // peer went away. Nothing to act on; if the peer cannot be reached again, the next dial says why.
            else -> {
                cause = Status.Cause(Status.Reason.DISCONNECTED)
                if (onPurpose) {
                    // Redialling straight away would rebuild exactly the link that was just discarded.
                    backoff = backoffMax()
                } else if (began != targets.era) {
                    // The link was one of another network or other settings, and how it ended says nothing about
                    // how the peer is reached now.
                    backoff = BACKOFF_MIN_MS
                } else if (ended is Ended.Over && !device.isScreenOn() &&
                        (ended.burst || ended.lasted < BURST_RETRY_MS)) {
                    // With the screen on again there is every reason to be back at once. Off, the link
                    // did open, so no back-off ladder, but not *no delay*, and not
                    // a 1 s floor either. The gate normally closes right after, because
                    // the peer has answered for the clip; it does not when the link ends before that
                    // every time. Then this spins:
                    // connect, burst, close, connect. At one second that is up to three hundred connects
                    // and handshakes per dialer across the five-minute window a pending clip stays worth
                    // waking for, a bound in name only.
                    backoff = BURST_RETRY_MS
                }
            }
        }
    }

    /** Is there nothing to dial for, or no network to dial on? Asked for the peer behind the target, if it is known. */
    private fun resting(): Boolean {
        val peer = lastPeer.takeIf { reachedIn == targets.era }
        return (!device.isScreenOn() && !host.worthWaking(peer)) || !device.hasNetwork()
    }

    private fun backoffMax(): Long {
        return if (host.onLan()) BACKOFF_MAX_WIFI_MS else BACKOFF_MAX_MOBILE_MS
    }

    private fun waitBackoff(say: Boolean) {
        if (resting()) return
        val was = backoff
        val wait = Math.min(was, backoffMax())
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
                // resetBackoff(): a genuinely new chance, also when it came before this wait began.
                if (backoff != was) return
                val left = until - Clock.sinceBoot()
                if (left <= 0) break
                try { (retry as Object).wait(left) } catch (ignored: InterruptedException) { return }
            }
        }
        if (backoff == wait) backoff = Math.min(wait * 2, backoffMax())
        else if (backoff > backoffMax()) backoff = backoffMax()
    }
}
