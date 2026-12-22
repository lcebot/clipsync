package io.github.lcebot.clipsync.sync

import io.github.lcebot.clipsync.base.Clip
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Content
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.PeerRegistry

/**
 * The slot of the newest local clip still to be delivered, which is also what decides whether the radio
 * may sleep.
 *
 * **Not consumed.** Taking the clip on the first flush would be wrong with more than one peer, since the
 * first connection to send it would take it away from the rest. Instead each link records what it has
 * delivered (`Link.hasDelivered`), so this stays put until a newer clip, from here or from a peer, replaces
 * it, and a peer that connects a minute later still gets it.
 *
 * **Locking.** `lock` is the device's monitor, which [ClipboardBridge] says more about. The slot changes
 * together with the current clip, so whoever changes both holds it across the two.
 */
internal class PendingClip internal constructor(
    private val lock: Any,
    private val device: DeviceState,
    private val peers: PeerRegistry,
) {
    /**
     * @param since when `clip` *first* entered the slot, on [Clock.sinceBoot]; see [worthWaking].
     *              First, not last, and that distinction is what makes the wake window a bound at all. A
     *              file is released from the slot as soon as every link has been *offered* it, and put
     *              back by [putBack] when the link died before the peer had answered or had
     *              all of it, so a file too large for the link it is crossing cycles through the slot
     *              indefinitely. Stamping each re-entry with the current time would restart the window on
     *              every cycle, letting a clip that can never be delivered keep the radio awake.
     */
    private class Entry(val clip: Clip, val since: Long)

    @Volatile private var entry: Entry? = null

    /** What was last let go of by [release], so [putBack] can keep its [Entry.since]. */
    private var released: Entry? = null

    /** The clip already reported as stuck, so the diagnosis is one line per clip and not one per heartbeat. */
    @Volatile private var staleReported: Clip? = null

    /** The newest local clip, or null. Not consumed: every link delivers it once. */
    internal fun clip(): Clip? = entry?.clip

    /** Is there a clip recent enough to justify waking the radio for it? See [WAKE_MS]. */
    internal fun worthWaking(): Boolean {
        val e = entry ?: return false
        return Clock.sinceBoot() - e.since < WAKE_MS
    }

    /** `clip` was copied here, and is to go to every peer. */
    internal fun put(clip: Clip) {
        synchronized(lock) { entry = Entry(clip, Clock.sinceBoot()) }
    }

    /** A clip newer than the one waiting has come from a peer. */
    internal fun clear() {
        synchronized(lock) { entry = null }
    }

    /**
     * `clip`, the current one, turned out not to be delivered. A clip that waits by now is newer, and stays.
     *
     * @return whether it waits again, which whoever sleeps until there is something to send has to be told
     */
    internal fun putBack(clip: Clip): Boolean {
        synchronized(lock) {
            if (entry != null) return false
            entry = released?.takeIf { it.clip.sameVersion(clip) } ?: Entry(clip, Clock.sinceBoot())
            return true
        }
    }

    /**
     * Let go of the pending clip once every live link has it.
     *
     * **This is what keeps the radio asleep.** With the screen off, a dialer or a browse runs only
     * while [worthWaking] says so (a `Discovery` dialer waits on `(!screenOn && !worthWaking()) || !hasNetwork`),
     * and [worthWaking] is true while the slot holds a clip that entered it less than [WAKE_MS] ago. This
     * method is what empties it once delivery is actually done, rather than on the first
     * flush, since the clip is a broadcast to every link and not something a single flush consumes.
     * Without a release every copy would keep the radio waking for the whole of [WAKE_MS]:
     * screen off drops the links, the gate passes, each dialer reconnects, runs a burst, returns
     * "success" so skips its back-off, and does it again, with the same clip re-sent every cycle
     * because each new link starts having delivered nothing.
     *
     * Delivered to every live link is the condition, rather than "to one": a clip that has reached
     * the PC but not the tablet is not delivered while both are connected. A peer that is not
     * connected at all does not hold the slot: it catches up by version when it next connects
     * ([ClipboardBridge.catchUp]), and [WAKE_MS] bounds how long an unreachable peer can keep the radio
     * waking anyway. With no live link at all nothing is released, since nothing has been
     * delivered.
     */
    internal fun release(clip: Clip) {
        var live = 0
        for (l in peers.links()) {
            if (!l.isOpen()) continue
            live++
            if (!l.hasDelivered(clip)) return
        }
        if (live == 0) return
        synchronized(lock) {
            val e = entry
            if (e != null && e.clip.sameVersion(clip)) {
                released = e
                entry = null
            }
        }
    }

    /**
     * The limits may be exactly what just changed, so a clip already reported as stuck
     * deserves to be judged again rather than stay silently written off. Called on reload.
     */
    internal fun forgetStaleReport() {
        staleReported = null
    }

    /**
     * Say once, when a clip has been waiting long enough to stop justifying wake-ups, why it has not
     * gone out.
     *
     * This diagnosis is easy to mistake for a frozen-process warning, so it is worth being clear
     * about the distinction. A phone does not
     * reach deep sleep until it has been locked for some time, so a clip still retrying by then is
     * not evidence that the system is interfering; the system suspending an idle process is the
     * system being right. It is evidence that **delivery is failing**, and the three ways it can
     * fail want three different things from the user, which is why this branches rather than printing
     * one line:
     *
     * - **no peer connected**: a reachability problem; the sheet already says why each target
     *   is down, so this only points at it;
     * - **connected, but the clip never went out**: sends are failing, and the log above this
     *   line has the exception;
     * - **connected and offered, and still here**: the link dropped before the peer had answered or had all of it.
     *   For a file this is almost always the interesting one: a link that drops before the file
     *   is through will retry for as long as the clip is on the clipboard, and the fix is the
     *   size limit, not the battery settings.
     */
    internal fun reportStale() {
        val e = entry ?: return
        val clip = e.clip
        val age = Clock.sinceBoot() - e.since
        if (age < WAKE_MS) return
        if (clip.sameVersion(staleReported)) return
        staleReported = clip

        val mins = Math.max(1L, age / 60_000)
        var live = 0
        var owing = 0
        var limit = Long.MAX_VALUE
        for (l in peers.links()) {
            if (!l.isOpen()) continue
            live++
            limit = Math.min(limit, l.connection().fileLimit(device.config()).bytes)
            if (!l.hasDelivered(clip)) owing++
        }
        val head = clip.content.toString() + " has not been delivered in $mins min"
        if (live == 0) {
            Logger.w(head + ": no peer has been connected. It stops waking the radio now and goes out" +
                    " as soon as one is; open the app's peer list to see why each target is down.")
        } else if (owing > 0) {
            Logger.w(head + ": " + owing + " of " + live + " connected peer(s) never received it, so a" +
                    " send is failing, and the reason is in the lines above this one.")
        } else if (clip.content !is Content.Text) {
            Logger.w(head + ": every peer was offered it and no transfer finished. A link that drops" +
                    " before the whole file is through will keep retrying for as long as this file is" +
                    " on the clipboard; the limit in use on these link(s) is " + limit / (1024 * 1024) + " MB, and" +
                    " lowering it is what ends this. Not a battery-optimisation problem: a system" +
                    " that suspends an idle app is behaving correctly.")
        } else {
            Logger.w(head + ": every peer took it, yet it is still queued. This should not happen;" +
                    " please report it with the log.")
        }
    }

    private companion object {
        /**
         * How long an undelivered clip may keep the radio awake with the screen off.
         *
         * Without a bound this is a permanent cost, not a transient one: the slot is released only
         * when a live link has taken the clip, so with no peer reachable at all it never clears, the
         * screen-off gate never closes, and every dialer goes on dialling, once a minute each once the
         * back-off ladder tops out, for as long as the phone is locked. A peer that is simply switched
         * off would otherwise drain the phone all night.
         *
         * The clip is **not** discarded when this expires. It stops being a reason to wake the
         * radio, and is still delivered the moment a link comes up for any other reason, which is the
         * honest split: undelivered is not the same as unwanted.
         *
         * It is also the moment the device has learned something worth saying, so it is where
         * [reportStale] speaks. Measuring [Entry.since] from the clip's
         * *first* entry into the slot, rather than each re-entry, is what makes this reachable even
         * for a file that re-enters the slot on every failed transfer.
         */
        private const val WAKE_MS: Long = 5 * 60_000L
    }
}
