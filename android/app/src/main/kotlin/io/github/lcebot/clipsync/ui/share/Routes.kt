package io.github.lcebot.clipsync.ui.share

import android.content.Context
import io.github.lcebot.clipsync.security.Node
import io.github.lcebot.clipsync.service.Status
import io.github.lcebot.clipsync.sync.RelayWaits

/**
 * How each connected device is expected to fetch a copy of a given size: straight from here, or
 * through one of this device's LAN peers that shares its LAN.
 *
 * Each device makes that choice itself when the offer arrives, from what it sees then, so this is
 * the same election run ahead of time on the rosters in the status file. It only decides what the
 * sheet shows and asks; a device whose view differs still corrects the outcome on its own.
 */
internal object Routes {

    /**
     * The way to one device. [via] is the relay's `device`, or null when it fetches from here. [limit] is
     * the smallest limit along the way, and [over] says the copy only gets there with the limits
     * lifted.
     */
    data class Route(val peer: Status.Peer, val via: String?, val limit: Long, val over: Boolean)

    fun plan(ctx: Context, peers: List<Status.Peer>, size: Long): List<Route> {
        // Rated by the frozen values it declares to its peers, as they and RelayWaits rate it.
        // This sheet runs in the service's process, which froze them. The identity is asked for with the
        // context, because the sheet can be there before the service has loaded it.
        val d = Node.election(ctx)
        val me = Candidate(Node.identity(ctx).device, d.persistent, d.type)
        return peers.mapNotNull { p ->
            if (p.device == null) return@mapNotNull null
            // The way it takes as things stand, and otherwise the way it would take with the limits
            // lifted, which is what the question offers.
            elect(me, p, peers, size, waived = false)?.let { (via, limit) -> Route(p, via, limit, false) }
                ?: elect(me, p, peers, size, waived = true)?.let { (via, limit) -> Route(p, via, limit, true) }
        }
    }

    private class Candidate(val device: String, persistent: Boolean, type: String) {
        val key = RelayWaits.priorityKey(persistent, type)
    }

    /**
     * Device [p]'s own election, as the receiving side runs it: itself and this device when the copy
     * fits their link, and each LAN peer of its own that this device also reaches, when the copy fits
     * both legs. The relay has to fetch the copy straight from here, which is all the receiving side
     * can count on too.
     *
     * @return the relay's `device` (null for straight from here) and the limit along the way, or null when
     *         no way takes the copy
     */
    private fun elect(me: Candidate, p: Status.Peer, peers: List<Status.Peer>, size: Long,
                      waived: Boolean): Pair<String?, Long>? {
        val pid = p.device ?: return null
        val direct = waived || size <= p.limit
        val cands = ArrayList<Pair<Candidate, Long>>()
        if (direct) {
            cands.add(Candidate(pid, p.persistent, p.type ?: "phone") to p.limit)
            if (p.lan) cands.add(me to p.limit)
        }
        for (leg in p.links) {
            if (!leg.lan || leg.device == pid || leg.device == me.device) continue
            val r = peers.firstOrNull { it.device == leg.device } ?: continue
            if (!waived && size > r.limit) continue
            val cap = if (leg.limit > 0) Math.min(r.limit, leg.limit) else r.limit
            if (waived || size <= cap) cands.add(Candidate(leg.device, r.persistent, r.type ?: "phone") to cap)
        }
        val best = cands.minWithOrNull { a, b ->
            RelayWaits.comparePriority(a.first.key, a.first.device, b.first.key, b.first.device)
        } ?: return null
        return if (best.first.device == pid || best.first.device == me.device) null to p.limit else best.first.device to best.second
    }
}
