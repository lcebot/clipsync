package io.github.lcebot.clipsync.sync

import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.Content
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.network.PeerRegistry
import io.github.lcebot.clipsync.security.Node

/**
 * Whether the clip copied here last is still to be delivered, and to whom, which is also what decides
 * whether the radio may sleep.
 *
 * It is delivered once every peer it is owed to has answered for all of it, see
 * [Handover][io.github.lcebot.clipsync.network.Handover]. It is owed to the peers connected when it was
 * copied and to every one that is handed it later. A peer keeps its claim when its link ends, so nothing
 * has to be put back, and an answer counts over whichever link it comes. A peer that was never connected
 * has none: it catches up by version when it next connects ([ClipboardBridge.catchUp]).
 *
 * Only a clip copied here gets in. One that came from a peer is for whoever copied it to deliver.
 *
 * **Locking.** `lock` is the device's monitor, which [ClipboardBridge] says more about. This changes
 * together with the current clip, so whoever changes both holds it across the two.
 */
internal class PendingClip internal constructor(
    private val lock: Any,
    private val peers: PeerRegistry,
) {
    /**
     * @param since when it was copied, on [Clock.sinceBoot]
     * @param owed  the `device` of every peer that has yet to answer for it. Empty only while no peer
     *              has been connected at all, because the last answer ends the entry
     */
    private class Entry(val content: Content, val since: Long, val owed: MutableSet<String>) {
        /** Those that have answered, so that one that connects again while others are owed does not get it again. */
        val answered = HashSet<String>()
    }

    private var entry: Entry? = null

    /** What was already reported as stuck, so the diagnosis is one line per clip and not one per heartbeat. */
    @Volatile private var staleReported: Content? = null

    /** Is `content` still to be delivered, and `peer` not one that has answered for it? */
    internal fun isFor(peer: String, content: Content): Boolean {
        synchronized(lock) {
            val e = entry ?: return false
            return e.content === content && peer !in e.answered
        }
    }

    /**
     * Is there a clip recent enough to justify waking the radio for it, and somebody to reach? With `peer`,
     * whether that is so for this one.
     *
     * Not while each of those it is owed to has a link, because then it is on its way already. While no peer
     * has been connected since it was copied, anyone will do. See [WAKE_MS] for how long it lasts.
     */
    internal fun worthWaking(peer: String?): Boolean {
        synchronized(lock) {
            val e = entry ?: return false
            if (Clock.sinceBoot() - e.since >= WAKE_MS) return false
            if (e.owed.isEmpty()) return true
            return e.owed.any { (peer == null || it == peer) && !connected(it) }
        }
    }

    private fun connected(peer: String): Boolean = peers.linkTo(peer)?.isOpen() == true

    /** `content` was copied here, and is to go to every peer. */
    internal fun put(content: Content) {
        synchronized(lock) { entry = Entry(content, Clock.sinceBoot(), peers.directPeers().toMutableSet()) }
    }

    /** A clip newer than the one waiting has come from a peer. */
    internal fun clear() {
        synchronized(lock) { entry = null }
    }

    /** `peer` is being handed `content`. */
    internal fun handed(content: Content, peer: String) {
        synchronized(lock) {
            val e = entry ?: return
            if (e.content !== content) return
            e.answered.remove(peer)
            e.owed.add(peer)
        }
    }

    /** `peer` has all it is going to take of `content`. */
    internal fun settled(content: Content, peer: String) {
        synchronized(lock) {
            val e = entry ?: return
            if (e.content !== content) return
            e.answered.add(peer)
            e.owed.remove(peer)
            if (e.owed.isEmpty()) entry = null
        }
    }

    /** Has `peer` yet to answer for the clip that waits? */
    internal fun owes(peer: String): Boolean {
        synchronized(lock) { return entry?.owed?.contains(peer) == true }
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
     * been delivered.
     *
     * This diagnosis is easy to mistake for a frozen-process warning, so it is worth being clear
     * about the distinction. A phone does not
     * reach deep sleep until it has been locked for some time, so a clip still retrying by then is
     * not evidence that the system is interfering; the system suspending an idle process is the
     * system being right. It is evidence that **delivery is failing**, and the ways it can
     * fail want different things from the user, which is why this branches rather than printing
     * one line:
     *
     * - **no peer connected**: a reachability problem; the sheet already says why each target
     *   is down, so this only points at it;
     * - **a peer whose link ended before it had answered**: for a file this is almost always the
     *   interesting one. A link that drops before the file is through will retry whenever it is up, and the
     *   fix is the size limit, not the battery settings;
     * - **a connected peer that has not answered**: a large file on its way, and nothing is wrong.
     */
    internal fun reportStale() {
        val (e, owed) = synchronized(lock) { entry?.let { Pair(it, it.owed.toList()) } } ?: return
        val age = Clock.sinceBoot() - e.since
        if (age < WAKE_MS || e.content === staleReported) return
        staleReported = e.content

        val head = e.content.toString() + " has not been delivered in " + age / 60_000 + " min: "
        val (here, gone) = owed.partition { connected(it) }
        if (here.isEmpty() && gone.isEmpty())
            Logger.w(head + "no peer has been connected. It stops waking the radio now and goes out" +
                    " as soon as one is; open the app's peer list to see why each target is down.")
        if (gone.isNotEmpty())
            Logger.w(head + "the link to " + names(gone) + " ended before it had answered for all of it. It stops" +
                    " waking the radio now and goes out when the link is next up." +
                    (if (e.content is Content.Text) "" else " If a file keeps ending the link, a lower file limit" +
                    " is what stops that.") + " Not a battery-optimisation problem: a system" +
                    " that suspends an idle app is behaving correctly.")
        if (here.isNotEmpty()) Logger.i(head + names(here) + " is connected and has yet to answer for all of it.")
    }

    private fun names(peers: List<String>): String = peers.joinToString(", ") { Node.shortId(it) }

    private companion object {
        /**
         * How long an undelivered clip may keep the radio awake with the screen off.
         *
         * Without a bound this is a permanent cost, not a transient one: a clip is delivered only
         * when a peer answers for it, so with no peer reachable at all it never is, the
         * screen-off gate never closes, and every dialer goes on dialling, once a minute each once the
         * back-off ladder tops out, for as long as the phone is locked. A peer that is simply switched
         * off would otherwise drain the phone all night.
         *
         * The clip is **not** discarded when this expires. It stops being a reason to wake the
         * radio, and is still delivered the moment a link comes up for any other reason, which is the
         * honest split: undelivered is not the same as unwanted.
         *
         * It is also the moment the device has learned something worth saying, so it is where
         * [reportStale] speaks.
         */
        private const val WAKE_MS: Long = 5 * 60_000L
    }
}
