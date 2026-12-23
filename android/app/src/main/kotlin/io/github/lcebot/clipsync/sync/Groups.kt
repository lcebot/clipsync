package io.github.lcebot.clipsync.sync

import android.net.Uri
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.files.Offer
import io.github.lcebot.clipsync.network.Link

/** A group of files being received: what its OFFERs said, and which members are here. */
internal class GroupFetch(offer: Offer, place: Offer.Place, var origin: Link) {
    val id: String = place.group
    val count: Int = place.count

    var offer: Offer = offer
        private set

    val members = HashMap<Int, Offer>()           // index: the member's OFFER
    val uris = HashMap<Int, Uri>()                // index: where the member is, once it is here
    var active: Int? = null                       // the index of the member being fetched now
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
internal class Groups internal constructor(private val held: HeldFiles, private val host: Host) {
    internal interface Host {
        /** Get one member from the peer at `l`. */
        fun fetch(l: Link, o: Offer)

        /** Where the file `o` offers is on this device, as it was offered, or null. */
        fun onHand(look: HeldFiles.Look, o: Offer): Uri?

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

    /**
     * A group that was let go of before it was complete.
     *
     * @param unanswered the files of it that [origin] has yet to hear about, by hash
     */
    internal class Dropped(val origin: Link, val unanswered: Set<String>)

    /** By group id, oldest first. */
    private val groups = java.util.LinkedHashMap<String, GroupFetch>()

    /** One announcement of a group by one peer, whose OFFERs all have the same `seq`. */
    private data class Announced(val group: String, val seq: Long, val by: String)

    /**
     * The announcements let go of last. Every member comes in an OFFER of its own, and those still to come
     * would begin the group anew, without the members before them.
     */
    private val over = LinkedHashSet<Announced>()

    /** A member is offered, as `place` in its group. Null when that group has been let go of. */
    internal fun add(l: Link, o: Offer, place: Offer.Place): Added? {
        synchronized(this) {
            if (Announced(place.group, o.seq, l.peerDevice()) in over) return null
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
            // By its place and not by its content, which another member may have as well.
            return Added(g, had == null, place.index == g.active)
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
        held.ask(shas) { look ->
            lookAgain(g, look)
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
                next = g.members.getValue(index)
                g.active = index
                origin = g.origin
            }
        }
        val o = next
        val l = origin
        if (o == null || l == null) {
            host.complete(g)
            return
        }
        host.fetch(l, o)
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
    private fun lookAgain(g: GroupFetch, look: HeldFiles.Look) {
        val members = synchronized(this) { HashMap(g.members) }
        val found = members.mapValues { (_, o) -> host.onHand(look, o) }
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

    /** A file finished arriving. Every group it is a member of moves on. */
    internal fun arrived(sha: String, uri: Uri) {
        val waiting = synchronized(this) {
            groups.values.filter { g -> g.members.values.any { it.sha == sha } }.onEach { g ->
                for ((i, m) in g.members) if (m.sha == sha) g.uris[i] = uri
                if (g.members[g.active]?.sha == sha) g.active = null
            }
        }
        for (g in waiting) advance(g, false)
    }

    /**
     * Drop the groups [l] was still giving us, but for any that is a newer clip than [o]. Its peer offers
     * something newer over that link, and counts on no answer for what it replaces.
     */
    internal fun drop(l: Link, o: Offer) {
        synchronized(this) { dropLocked(l, o) }
    }

    private fun dropLocked(l: Link, o: Offer) {
        groups.values.removeIf { it.origin === l && !o.olderThan(it.offer) }
    }

    /** Drop every group that `older` says is an older clip, whoever is giving it to us. */
    internal fun dropOlder(older: (Offer) -> Boolean): List<Dropped> =
        dropped(answered = GroupFetch::active) { older(it.offer) }

    /** Drop them all: a clip newer than any of them was copied here. */
    internal fun clear(): List<Dropped> = dropped(answered = GroupFetch::active) { true }

    /** The member with this content is not going to arrive, and no group is applied without all of its files. */
    internal fun lost(sha: String): List<Dropped> =
        dropped(answered = { null }) { g -> g.members[g.active]?.sha == sha && g.active !in g.uris }

    /** `peer` called off a file it had offered, which ends the groups it was giving us that still lack it. */
    internal fun calledOff(sha: String, peer: String) {
        val _ = dropped(answered = { null }) { g ->
            g.origin.peerDevice() == peer && g.members.any { (i, m) -> m.sha == sha && i !in g.uris }
        }
    }

    /**
     * Drop the groups that `which` picks.
     *
     * @param answered the member of a group whose origin hears of it another way, as it does of the one being
     *                 fetched when that fetch is called off
     */
    private fun dropped(answered: (GroupFetch) -> Int?, which: (GroupFetch) -> Boolean): List<Dropped> {
        synchronized(this) {
            val gone = groups.values.filter(which)
            for (g in gone) {
                groups.remove(g.id)
                over.add(Announced(g.id, g.offer.seq, g.origin.peerDevice()))
                while (over.size > GROUPS_MAX) over.remove(over.first())
            }
            return gone.map { g ->
                val told = g.members[answered(g)]?.sha
                val open = g.members.filterKeys { it !in g.uris }.values.mapTo(HashSet()) { it.sha }
                Dropped(g.origin, if (told == null) open else open - told)
            }
        }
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
