package io.github.lcebot.clipsync.sync

import android.content.Context
import io.github.lcebot.clipsync.base.Amount
import io.github.lcebot.clipsync.base.FileRef
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.base.Wire
import io.github.lcebot.clipsync.files.Offer
import io.github.lcebot.clipsync.files.Partial
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.Frames
import io.github.lcebot.clipsync.network.Link
import io.github.lcebot.clipsync.network.PeerRegistry
import io.github.lcebot.clipsync.security.Node

import org.json.JSONObject

import java.util.concurrent.ConcurrentHashMap

/**
 * The files this device fetches for others: who waits for each, and what they are told. Why files are
 * relayed at all, and how a node comes to be asked, is with the waiting side, [RelayWaits].
 *
 * A set of waiting links per hash, which this device will OFFER the file to, as soon as the *first
 * chunk* lands, not when the file is complete, so a relayed file moves through rather than being stored
 * and forwarded, and will tell with RELAY_NO when its own fetch ends without the file, and whether its
 * source called the file off. The file itself is fetched as any other is, because this device was
 * offered it too, and the pull that streams it out to a waiter is [Serving]'s.
 *
 * **Locking.** It takes no lock: both collections are concurrent ones. The one invariant, that a hash
 * with an empty waiter set is a finished relay and not a busy one, is stated in [busy] and in
 * [onLinkGone] and is maintained entirely inside this file.
 */
internal class RelayServing internal constructor(
    private val ctx: Context,
    private val device: DeviceState,
    private val peers: PeerRegistry,
    private val waits: RelayWaits,
    private val host: Host,
) {

    /** What passing files on needs from the file exchange it is part of. */
    internal interface Host {
        /** A file we can serve, wherever it is: still offered, recently sent, or in the cache. */
        fun refFor(sha: String): FileRef?

        /** Remember this file as offered, so a WANT for it can be answered. */
        fun rememberOffered(sha: String, f: FileRef)

        /** Is the complete file already in the cache? Asked in [whenKnown] only. */
        fun cached(sha: String): Boolean

        /** Run `then` once [cached] and [refFor] can answer for `sha` without reading the file, unless `l` has closed. */
        fun whenKnown(l: Link, sha: String, then: () -> Unit)

        /** This device's own download of the file once it has a first chunk, until it has the last. */
        fun arriving(sha: String): Partial?

        /** Finish the download of this hash if every chunk is in: the waiters are then offered it. */
        fun finishIfComplete(sha: String)
    }

    /** Why a RELAY_ASK is declined: the reason its sender is told, and the explanation for the log. */
    private class Refusal(val reason: String, val why: String)

    /** Relay requests we accepted: sha mapped to the set of waiter Links that will receive the OFFER. */
    private val accepted: MutableMap<String, MutableSet<Link>> = ConcurrentHashMap()

    /** Shas we relay with the limits lifted, which our offers to the waiters pass on. */
    private val waivedShas: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** How many files this device is actually relaying: hashes that still have a waiter. */
    internal fun relayingCount(): Int {
        var n = 0
        for (w in accepted.values) if (!w.isEmpty()) n++
        return n
    }

    /**
     * Is a relay this device accepted still outstanding?
     *
     * A non-empty *set* of waiters, not a non-empty map, because a key whose waiters have all gone is
     * a finished relay, and treating it as outstanding would keep the links of a sleeping device up for
     * nothing. [onLinkGone] removes those keys; this is the belt to that pair of braces.
     */
    internal fun busy(): Boolean = relayingCount() > 0

    /** Are there waiters for this hash, i.e. is this device relaying it? */
    internal fun relaying(sha: String): Boolean {
        return accepted.containsKey(sha)
    }

    /**
     * A peer asks us to relay a file. Accept unless there is a [refusal].
     */
    internal fun onRelayAsk(l: Link, msg: JSONObject) {
        val sha: String = msg.optString("sha256")
        val lifted = msg.optBoolean("limit_waived", false)
        val c = l.connection()
        val amount = Amount(msg.optLong("size", -1), msg.optInt("files", 1))
        val no = refusal(l, sha, msg.optString("from", ""), amount, lifted)
        if (no != null) {
            c.sendJson(Wire.T_RELAY_NO, Frames.shaMsg(sha).put("reason", no.reason))
            Logger.i("relay: declined " + Frames.shortSha(sha) + " from " + Node.shortId(l.peerDevice()) + " (" + no.why + ")")
            return
        }
        c.sendJson(Wire.T_RELAY_OK, Frames.shaMsg(sha))
        // Added in the same step that finds the set: one that has just lost its last waiter is out of the
        // map, and a waiter put into it afterwards would never hear of the file again.
        accepted.compute(sha) { _, w -> (w ?: ConcurrentHashMap.newKeySet<Link>()).apply { add(l) } }
        if (lifted) waivedShas.add(sha)
        Logger.i("relay: accepted " + Frames.shortSha(sha) + " for " + Node.shortId(l.peerDevice()))
        host.whenKnown(l, sha) {
            // If we already have the file, offer immediately. Not for a file of our own, which may be one of
            // another app that lets us read it no more, and would end the wait with nothing to pull.
            if (host.cached(sha)) {
                offerToWaiters(sha)
            } else {
                // Every chunk may be in with only the last step missing. Otherwise the offer comes with the
                // first chunk of our own download (earlyOfferToWaiters), or when it completes; either way
                // of completing ends in offerToWaiters.
                host.finishIfComplete(sha)
                // The first chunk has gone by already, and its offer with it: this waiter gets its own, or
                // it would wait for the whole file and may give up on us and fetch it from the origin as well.
                host.arriving(sha)?.let { earlyOffer(listOf(l), sha, it) }
            }
        }
    }

    /**
     * Why this device does not relay `sha`, of a clip of `amount`, from the peer `origin` to the one at
     * `l`, or null when it does. `lifted` is the originator lifting the limits, which lifts them here
     * too.
     *
     * "refused" is final, and the asker's walk moves on at once: nothing about waiting and asking again
     * changes a switch or a size. "busy" is worth asking again, for a node that is itself waiting for the
     * file, which declines so that the depth is capped at one hop.
     */
    private fun refusal(l: Link, sha: String, origin: String, amount: Amount, lifted: Boolean): Refusal? {
        val cfg = device.config()
        if (cfg.relayOptOut) return Refusal("refused", "opted out")
        if ("low" == Node.battery(ctx)) return Refusal("refused", "low battery")
        val from = peers.linkTo(origin)
        if (from == null || !from.isOpen()) return Refusal("refused", "no link to its origin")
        val cap = l.connection().fileLimit(cfg).and(from.connection().fileLimit(cfg))
        if (!amount.fits(cap, lifted)) return Refusal("refused", "$amount is over $cap on the links it needs")
        if (waits.isWaiting(sha)) return Refusal("busy", "busy, also waiting")
        return null
    }

    /**
     * Send OFFER to every waiter that asked for this file via RELAY_ASK.
     * Called once the complete file is in the cache.
     */
    internal fun offerToWaiters(sha: String) {
        val waiters = accepted.remove(sha)
        val waived = waivedShas.remove(sha)
        if (waiters == null || waiters.isEmpty()) return
        val f = host.refFor(sha)
        if (f == null) {
            // Gone or changed since it was filed. Said at once, or the waiter would only move on when its
            // start timeout has passed.
            refuse(waiters, sha, Fetch.End.FAILED)
            return
        }
        host.rememberOffered(sha, f)
        offerTo(waiters, f.name, f.mime, f.size, sha, waived, early = false)
    }

    /**
     * Streaming relay: send OFFER to waiters as soon as we have the first chunk, so they can
     * start pulling while we are still receiving.  Does NOT remove from accepted; that stays
     * so the pull-serving path knows to use the streaming path, and [offerToWaiters] cleans
     * it when the file completes.
     */
    internal fun earlyOfferToWaiters(sha: String, p: Partial) {
        val waiters = accepted[sha]
        if (waiters == null || waiters.isEmpty()) return
        earlyOffer(waiters, sha, p)
    }

    private fun earlyOffer(waiters: Collection<Link>, sha: String, p: Partial) {
        offerTo(waiters, p.name, p.mime, p.size, sha, waivedShas.contains(sha), early = true)
    }

    /**
     * One OFFER per waiter. It names no version, no group and no originator, because the waiter has the
     * originator's own OFFER, which this one answers for: see [RelayWaits.originalOf].
     */
    private fun offerTo(waiters: Collection<Link>, name: String, mime: String, size: Long, sha: String,
                        waived: Boolean, early: Boolean) {
        for (w in waiters) {
            if (!w.isOpen()) continue
            try {
                // A relay is a forward: the waiter asked us for this file and must not pass it on
                // again, or the two of us hand it round the LAN between us.
                w.connection().sendJson(Wire.T_OFFER, Offer(sha, name, mime, size, 0, 0, Node.device(),
                    setOf(w.peerDevice()), forwarded = true, waived = waived, relayed = true).toJson())
                Logger.i(if (early) "relay: early offer $name to waiter ${Node.shortId(w.peerDevice())} (streaming)"
                    else "relay: offered $name to waiter ${Node.shortId(w.peerDevice())}")
            } catch (e: Exception) {
                Logger.w("relay: " + (if (early) "early offer" else "offer") + " to " +
                    Node.shortId(w.peerDevice()) + " failed: " + e)
            }
        }
    }

    /**
     * This device's own fetch of a file it accepted to relay ended without the file, and no attempt
     * of its own is left: tell each waiter with RELAY_NO, so its walk moves on now, or ends when the
     * source called the file off. Nothing else would: a waiter in the fetching stage runs no clock,
     * because a relay that drives the link rightly keeps it waiting until the whole file is here.
     * Called by [Fetches] alone, which says [how] it ended; a sha with no waiters left is a no-op, so
     * the waiters hear it once.
     */
    internal fun fetchEnded(sha: String, how: Fetch.End) {
        val waiters = accepted.remove(sha) ?: return
        waivedShas.remove(sha)
        refuse(waiters, sha, how)
    }

    /** Tell each of the `waiters` that `sha` does not come from here. */
    private fun refuse(waiters: Collection<Link>, sha: String, how: Fetch.End) {
        for (w in waiters) {
            if (!w.isOpen()) continue
            try {
                w.connection().sendJson(Wire.T_RELAY_NO, Frames.shaMsg(sha).put("reason", how.relayNo))
                Logger.i("relay: cannot pass on " + Frames.shortSha(sha) + " (" + how.relayNo + "), told " +
                    Node.shortId(w.peerDevice()))
            } catch (e: Exception) {
                Logger.w("relay: telling " + Node.shortId(w.peerDevice()) + " so did not work: " + e)
            }
        }
    }

    /**
     * [l] stopped waiting for [sha]: it gets no OFFER and no RELAY_NO from here. The last waiter leaves and
     * takes the set with it in one step, or a waiter that [onRelayAsk] adds meanwhile would go with them.
     */
    internal fun dropWaiter(sha: String, l: Link) {
        accepted.computeIfPresent(sha) { _, w -> w.remove(l); if (w.isEmpty()) null else w }
        if (!accepted.containsKey(sha)) waivedShas.remove(sha)
    }

    /**
     * A link went away: stop counting it as a waiter if it was one.
     *
     * Removing the empty sets is not tidiness. [busy] asks whether any hash still has a
     * waiter, so a finished relay left as an empty set would read as "busy" for the life of the
     * process, and a device whose screen goes off would keep its links up longer than it has to.
     */
    internal fun onLinkGone(l: Link) {
        for (sha in accepted.keys) dropWaiter(sha, l)
    }
}
