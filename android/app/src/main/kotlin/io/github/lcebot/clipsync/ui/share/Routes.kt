package io.github.lcebot.clipsync.ui.share

import android.content.Context
import io.github.lcebot.clipsync.base.Amount
import io.github.lcebot.clipsync.security.Node
import io.github.lcebot.clipsync.service.Status
import io.github.lcebot.clipsync.sync.RelayCandidate
import io.github.lcebot.clipsync.sync.RelayElection

/**
 * How each connected device is expected to fetch a copy of a given amount: straight from here, or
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
    data class Route(val peer: Status.Peer, val via: String?, val limit: Amount, val over: Boolean)

    fun plan(ctx: Context, peers: List<Status.Peer>, total: Amount): List<Route> {
        // Rated by the frozen values it declares to its peers, as they and RelayWaits rate it.
        // This sheet runs in the service's process, which froze them. The identity is asked for with the
        // context, because the sheet can be there before the service has loaded it.
        val d = Node.election(ctx)
        val me = RelayCandidate(Node.identity(ctx).device, d.persistent, d.type)
        return peers.mapNotNull { p ->
            if (p.device == null) return@mapNotNull null
            // The way it takes as things stand, and otherwise the way it would take with the limits
            // lifted, which is what the question offers.
            elect(me, p, peers, total, waived = false)?.let { (via, limit) -> Route(p, via, limit, false) }
                ?: elect(me, p, peers, total, waived = true)?.let { (via, limit) -> Route(p, via, limit, true) }
        }
    }

    /**
     * Device [p]'s own election, as the receiving side runs it (see [RelayElection]), for a copy that comes
     * from this device. A relay has to fetch the copy straight from here, which is all the receiving side
     * can count on too.
     *
     * @return the relay's `device` (null for straight from here) and the limit along the way, or null when
     *         no way takes the copy
     */
    private fun elect(me: RelayCandidate, p: Status.Peer, peers: List<Status.Peer>, total: Amount,
                      waived: Boolean): Pair<String?, Amount>? {
        val pid = p.device ?: return null
        val ways = ArrayList<RelayElection.Way>()
        for (leg in p.links) {
            if (!leg.lan || leg.device == pid || leg.device == me.device) continue
            val r = peers.firstOrNull { it.device == leg.device } ?: continue
            ways.add(RelayElection.Way(RelayCandidate(leg.device, r.persistent, r.type ?: "phone"),
                    r.limit.and(leg.limit)))
        }
        val best = RelayElection.order(
            fetcher = RelayCandidate(pid, p.persistent, p.type ?: "phone"), origin = me, sameLan = p.lan,
            direct = p.limit, ways = ways, amount = total, waived = waived,
        ).firstOrNull() ?: return null
        // This device and `p` itself are in no way, and both mean straight from here.
        val way = ways.firstOrNull { it.by === best } ?: return Pair(null, p.limit)
        return Pair(best.device, way.limit)
    }
}
