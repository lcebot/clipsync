package io.github.lcebot.clipsync.sync

/**
 * One device that could fetch a file from its originator, for itself or for the LAN.
 *
 * Its order is the priority of the relay election, best first: one that can hold a connection while idle
 * beats one that cannot, a PC beats a tablet beats a phone, and `device` breaks ties, the lower first. The
 * order is total, so every node computes the same answer from the same HELLO fields without exchanging an
 * election message.
 *
 * Battery is not in it. A relay on low battery refuses RELAY_ASK on its live reading and the walk moves on,
 * so the order does not need it, and leaving it out keeps the order the same on every node however
 * batteries move between one HELLO and the next.
 */
internal class RelayCandidate(val device: String, val persistent: Boolean, type: String) : Comparable<RelayCandidate> {
    private val rank = when (type) { "pc" -> 0; "tablet" -> 1; else -> 2 }

    override fun compareTo(other: RelayCandidate): Int =
        compareValuesBy(this, other, { !it.persistent }, { it.rank }, { it.device })
}

/**
 * Who may bring a file to one device: the rule behind [RelayWaits], which runs it for this device, and the
 * share sheet, which runs it ahead of time for each device it lists.
 */
internal object RelayElection {
    /**
     * A LAN peer of the fetching device that also has a link to the originator. [limit] is the smallest
     * file limit along the two.
     */
    class Way(val by: RelayCandidate, val limit: Long)

    /**
     * Every device that can carry a file of `size` to `fetcher`, best first; empty when it is over every
     * link that could.
     *
     * The fetching device is in it when its own link to the originator takes the file, and so is the
     * originator when the two are on one LAN, where nothing is saved by a relay. With the limits lifted
     * every link takes it.
     *
     * @param direct the file limit of the link between `fetcher` and `origin`
     */
    fun order(fetcher: RelayCandidate, origin: RelayCandidate, sameLan: Boolean, direct: Long, ways: List<Way>,
              size: Long, waived: Boolean): List<RelayCandidate> {
        val able = ways.filter { waived || size <= it.limit }.mapTo(ArrayList()) { it.by }
        if (waived || size <= direct) {
            able.add(fetcher)
            if (sameLan) able.add(origin)
        }
        return able.sorted()
    }
}
