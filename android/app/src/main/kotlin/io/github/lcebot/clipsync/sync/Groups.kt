package io.github.lcebot.clipsync.sync

import android.net.Uri
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.files.Offer
import io.github.lcebot.clipsync.network.Link

/** A group of files being received: what its OFFERs said, and which members are here. */
internal class GroupFetch(offer: Offer, place: Offer.Place, var origin: Link) {
    val id: String = place.group
    val count: Int = place.count
    val total: Long = place.total

    var offer: Offer = offer
        private set

    val members = HashMap<Int, Offer>()           // index: the member's OFFER
    val uris = HashMap<Int, Uri>()                // index: where the member is, once it is here
    var active: String? = null                    // the member being fetched now
    val refetched = HashSet<String>()             // members that were here, were lost, and are fetched again

    /**
     * Another OFFER of a member, of this round of them or a later one. [offer] is the newest: it
     * speaks for the group, whose members' OFFERs say all alike but which member they are.
     */
    fun offered(index: Int, o: Offer) {
        members[index] = o
        if (!o.olderThan(offer)) offer = o
    }
}

/**
 * The groups of files on their way here, each fetched one member at a time, in order, and complete when
 * the last is in.
 *
 * Whether a group is taken at all, and what becomes of one that is complete, is for [FileExchange] to
 * decide, which this reaches through [Host].
 *
 * **Locking.** One monitor, this object's, guards the map and every [GroupFetch] in it. It is never held
 * across a call into [Host]. A group handed to [Host.complete] has left the map, so nothing changes it
 * any longer.
 */
internal class Groups internal constructor(private val host: Host) {
    internal interface Host {
        /** Get one member from the peer at `l`, `total` being what the size limits are checked against. */
        fun fetch(l: Link, o: Offer, total: Long)

        /** Where the file `o` offers is on this device, as it was offered, or null. May read the file. */
        fun onHand(o: Offer): Uri?

        /**
         * Run `then`, which looks at the files `shas` name: at once, or on the thread that reads files when
         * one of them has to be read for that.
         */
        fun onceRead(shas: List<String>, then: () -> Unit)

        /** Every member of `g` is here. */
        fun complete(g: GroupFetch)
    }

    /**
     * The group an OFFER belongs to.
     *
     * @param first whether this OFFER started it
     * @param again whether the member it offers is the one being fetched already
     */
    internal class Added(val group: GroupFetch, val first: Boolean, val again: Boolean)

    /** By group id, oldest first. */
    private val groups = java.util.LinkedHashMap<String, GroupFetch>()

    /** A member is offered, as `place` in its group. */
    internal fun add(l: Link, o: Offer, place: Offer.Place): Added {
        synchronized(this) {
            val had = groups[place.group]
            if (had == null) {
                // A new group from this peer replaces anything it was still giving us.
                dropLocked(l, o)
            } else if (!had.origin.isOpen()) {
                had.origin = l                // the same group again, over a link that is still up
            }
            val g = had ?: GroupFetch(o, place, l).also {
                groups[place.group] = it
                while (groups.size > GROUPS_MAX) groups.remove(groups.keys.iterator().next())
            }
            g.offered(place.index, o)
            return Added(g, had == null, o.sha == g.active)
        }
    }

    /** The member at `index` of `g` is here already. */
    internal fun here(g: GroupFetch, index: Int, uri: Uri) {
        synchronized(this) { if (groups[g.id] === g) g.uris[index] = uri }
    }

    /**
     * Fetch the next member of `g` that is not here yet, or apply the group when none is left.
     *
     * `again` is a member being offered a second time while it is the one being fetched, after a
     * reconnect or a catch-up: it is asked for again, which resumes it from its partial file.
     */
    internal fun advance(g: GroupFetch, again: Boolean) {
        val shas = shasIfFull(g)
        if (shas.isEmpty()) {
            step(g, again)
            return
        }
        host.onceRead(shas) {
            lookAgain(g)
            step(g, again)
        }
    }

    /** [advance], once a group that is full has been looked at again. */
    private fun step(g: GroupFetch, again: Boolean) {
        var next: Offer? = null
        var origin: Link? = null
        synchronized(this) {
            if (groups[g.id] !== g) return                 // superseded or already applied
            if (g.uris.size == g.count) {
                groups.remove(g.id)
            } else {
                if (g.active != null && !again) return
                val index = g.members.keys.filter { it !in g.uris }.minOrNull() ?: return
                next = g.members.getValue(index).also { g.active = it.sha }
                origin = g.origin
            }
        }
        val o = next
        val l = origin
        if (o == null || l == null) {
            host.complete(g)
            return
        }
        host.fetch(l, o, g.total)
    }

    /** The hashes of the members of `g` once every one of them has been here, and none before. */
    private fun shasIfFull(g: GroupFetch): List<String> {
        synchronized(this) { return if (g.uris.size == g.count) g.members.values.map { it.sha } else emptyList() }
    }

    /**
     * Every member of `g` has been here, the first perhaps long before the last, and the folder is the
     * user's. A member that was edited, moved or deleted meanwhile is no longer taken for here, so that it
     * is fetched like any other, once: a file that something removes each time it arrives ends the group
     * instead of being fetched for ever.
     */
    private fun lookAgain(g: GroupFetch) {
        val members = synchronized(this) { HashMap(g.members) }
        val found = members.mapValues { (_, o) -> host.onHand(o) }
        val lost = members.filterKeys { found[it] == null }.values.mapTo(HashSet()) { it.sha }
        synchronized(this) {
            // Over, or another thread has looked and fetches what is lost.
            if (groups[g.id] !== g || g.uris.size != g.count) return
            if (lost.any { it in g.refetched }) {
                groups.remove(g.id)
                Logger.w("group: a file of it is gone again right after it arrived, given up")
                return
            }
            g.refetched.addAll(lost)
            g.uris.clear()
            for ((i, uri) in found) if (uri != null) g.uris[i] = uri
        }
        if (lost.isNotEmpty())
            Logger.i("group: " + lost.size + " file(s) changed or gone since they arrived, fetching them again")
    }

    /** A file finished arriving. When it is a member of a group, the newest one it is in, that moves on. */
    internal fun arrived(sha: String, uri: Uri) {
        val g = synchronized(this) {
            val x = groups.values.lastOrNull { g -> g.members.values.any { it.sha == sha } } ?: return
            for ((i, m) in x.members) if (m.sha == sha) x.uris[i] = uri
            if (x.active == sha) x.active = null
            x
        }
        advance(g, false)
    }

    /** Drop the groups [l] was still giving us, but for any that is a newer clip than [o]. */
    internal fun drop(l: Link, o: Offer) {
        synchronized(this) { dropLocked(l, o) }
    }

    private fun dropLocked(l: Link, o: Offer) {
        groups.values.removeIf { it.origin === l && !o.olderThan(it.offer) }
    }

    /** Drop every group that is an older clip than [o], whoever is giving it to us. */
    internal fun dropOlder(o: Offer) {
        synchronized(this) { groups.values.removeIf { it.offer.olderThan(o) } }
    }

    /** Drop them all: a clip newer than any of them was copied here. */
    internal fun clear() {
        synchronized(this) { groups.clear() }
    }

    /** The hashes of every member that is here, which retention must leave alone. */
    internal fun memberShas(): List<String> {
        synchronized(this) { return groups.values.flatMap { g -> g.uris.keys.mapNotNull { g.members[it]?.sha } } }
    }

    private companion object {
        /** How many groups are kept at once, against a peer that starts them without end. */
        const val GROUPS_MAX = 8
    }
}
