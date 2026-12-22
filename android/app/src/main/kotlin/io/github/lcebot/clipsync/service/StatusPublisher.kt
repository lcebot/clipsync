package io.github.lcebot.clipsync.service

import android.content.Context
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.network.DeviceState
import io.github.lcebot.clipsync.network.PeerRegistry
import io.github.lcebot.clipsync.security.Node

/**
 * What the UI is told: the device's state, its peers, the peers two hops away, the targets that
 * are not up, and how much it is relaying, written to files/status.json (the UI runs in another
 * process; see [Status]).
 *
 * **Locking.** One monitor, [lock], held from deriving the state to writing the file. Link
 * threads, the heartbeat and the main thread all publish, and a snapshot taken outside the lock
 * could reach the file after a newer one; the next, correct snapshot would then equal the last one
 * compared with, and [write] would skip it as nothing new, leaving the stale file up for as long as
 * [STATUS_MAX_QUIET_MS]. Every input is a volatile or a concurrent map read briefly, so the
 * section is one snapshot, one comparison and one small file write.
 */
internal class StatusPublisher(
    private val ctx: Context,
    private val peers: PeerRegistry,
    private val device: DeviceState,
    private val host: Host,
) {
    /** What the status needs from the device, besides its [DeviceState]. */
    internal interface Host {
        /** How many files this device is relaying, for "Relay (n)". */
        fun relayingCount(): Int

        /** Every dialer, for the targets that are not up. */
        fun dialers(): List<Dialer>

        /** Why local discovery has found nothing, or null when it has a peer or is not looking. */
        fun discoveryState(): String?
    }

    companion object {
        /**
         * The heartbeat has caught this process being frozen *while the device was awake*.
         *
         * The qualifier is the whole meaning of the flag: only a freeze that happens while the device
         * is awake is evidence of a problem. It drives the app's battery card, which tells the user the
         * system is still freezing ClipSync despite the exemption, advice that is right for a freeze the
         * device was awake through and wrong for the one that happens every time the phone is locked,
         * where being suspended is what the service asks for by idling. See [noteFrozen].
         *
         * Per process rather than per service instance, so a restart in the same process still says so.
         */
        @Volatile
        private var suspendedOnce = false

        /**
         * How long a status file may go unwritten while nothing changes.
         *
         * Not "forever", although nothing new is being said: the UI decides the service is alive from
         * the file's timestamp, with two minutes of slack. Staying under that is what makes skipping
         * writes safe, because the alternative is a chip that reads *Stopped* beside a service that is
         * running perfectly and a Start button that cold-starts a second copy.
         */
        private const val STATUS_MAX_QUIET_MS = 60_000L
    }

    /** Orders whole publications, so the file and [lastSaid] always describe the same one. */
    private val lock = Any()

    // The three below are read and written only under [lock].
    private var lastState: Status.State = Status.State.STOPPED

    /** The last status written, but for its time, so an identical one can be skipped. See [write]. */
    private var lastSaid: String? = null
    private var lastStatusAt: Long = 0

    /** The heartbeat saw this process frozen while the device was awake. */
    fun noteFrozen() {
        suspendedOnce = true
    }

    /** Say this state, as it is, and write it. */
    fun set(state: Status.State) {
        synchronized(lock) {
            lastState = state
            write()
        }
    }

    /**
     * Work out what the device is doing, from what it is actually doing, and write it.
     *
     * There is no *Disconnected* among the states: with several targets, "never connected" versus
     * "connected, then lost" is not a fact about the device as a whole; which target failed and why
     * is per target, and lives in the sheet.
     *
     * It re-derives rather than re-writing what was last said, and that is not an optimisation to
     * skip. The state is computed from volatiles that change without anyone calling in here, namely
     * the screen, the network and the peer map, so re-writing the last state risks publishing a
     * claim that has already stopped being true, such as a chip stuck on *Connecting…* while the
     * screen is off with no link left to die, or `Connected (0)` beside an emptied peer map. Deriving
     * here means every caller of this, the heartbeat included, is also a state transition, which is
     * exactly what it should be.
     *
     * Derived under [lock] as well, because a state worked out before another thread's publication
     * and written after it is as stale as an old snapshot.
     */
    fun refresh() {
        synchronized(lock) {
            if (!device.isRunning()) { set(Status.State.STOPPED); return }
            if (!device.hasNetwork()) { set(Status.State.NO_NETWORK); return }
            if (!peers.isEmpty()) {
                // "Relay (n)" when this device is actively relaying for others; asked of the waiters
                // and not of the map, because a key with no waiters left is a relay that has finished.
                set(if (host.relayingCount() == 0) Status.State.CONNECTED else Status.State.RELAY)
                return
            }
            if (!device.isScreenOn()) { set(Status.State.IDLE); return }
            set(Status.State.CONNECTING)
        }
    }

    /** Caller holds [lock]. */
    private fun write() {
        val peerList: MutableList<Status.Peer> = ArrayList()
        for (l in peers.links()) {
            if (!l.isOpen()) continue
            val c = l.connection()
            val i = c.peerInfo
            // The label it declares, not peerName, because what the peer calls itself is more use than
            // the address we happened to reach it at. It is that address for a peer that gives no name,
            // so there is never a blank. Its roster too, which is what the share sheet works out the
            // relays from.
            peerList.add(Status.Peer(device = c.peerDevice, name = i.label, type = i.type,
                    addr = c.remote.toString().replaceFirst(Regex("^[^/]*/"), ""), lan = i.lan,
                    limit = c.fileLimit(device.config()), persistent = i.persistent,
                    links = peers.roster(c.peerDevice).orEmpty().map { Status.Leg(it.device, it.lan, it.limit) }))
        }
        // Indirect peers: ones this device knows about only because a direct peer listed them in its
        // roster (T_PEERS), so they are reachable in two hops but not connected to us.
        // Exclude any that is already a direct peer or is this device itself.
        val direct = mutableSetOf<String>()
        for (l in peers.links()) if (l.isOpen()) direct.add(l.peerDevice())
        val indirectPeers: MutableList<Status.IndirectPeer> = ArrayList()
        val seenIndirect = mutableSetOf<String>()
        for ((reporterId, entries) in peers.rosters()) {
            // Find reporter's name for the "via" field.
            val reporter = peers.linkTo(reporterId)
            val reporterName = if (reporter != null && reporter.isOpen())
                reporter.connection().peerInfo.label else Node.shortId(reporterId)
            for (entry in entries) {
                val pid = entry.device
                if (pid.isEmpty() || direct.contains(pid) || pid == Node.device()) continue
                if (!seenIndirect.add(pid)) continue   // dedup across reporters
                indirectPeers.add(Status.IndirectPeer(device = pid, name = entry.name, type = entry.type,
                        via = reporterName))
            }
        }
        // Everything configured that is not up, with its last reason. Three addresses of which one
        // is failing is invisible in "Connected (2)", and that is exactly the thing someone opens
        // the sheet to find out.
        val targets: MutableList<Status.Target> = ArrayList()
        for (d in host.dialers()) {
            val l = d.live
            if (l != null && l.isOpen()) continue
            val name = if (Discovery.isMdns(d.target)) Discovery.instanceOf(d.target) else d.target
            // Not listed at all when its peer is connected by another route, which is what happens
            // every time a phone wakes up and dials us, leaving the dialler that would otherwise
            // reach it with nothing to do.
            //
            // This section means "configured targets that are not connected", and a target whose
            // device is connected is, in the only sense anyone opens this for, working. That the
            // address is not the one in use is a fact, but it is one the log already records; a row
            // for it here would sit directly under the same device's card in the group above, which
            // reads as the sheet contradicting itself rather than as a footnote.
            //
            // Asked of the live map either way, never of what the dialler last wrote down: the peer
            // map is the truth about who is connected, and a dialler knows only about its own last
            // attempt. Deriving it is the same rule the state follows.
            val lastPeer = d.lastPeer
            val byOther = peers.linkTo(lastPeer)
            if (byOther != null && byOther.isOpen()) continue
            targets.add(Status.Target(target = name, reason = d.lastError, why = d.lastWhy, device = lastPeer))
        }
        // Discovery itself, when it is on and has nothing to show for it. Without this the sheet is
        // simply empty in exactly the case someone opens it to understand: the switch is on, no peer
        // has been found, and there is no target row to carry the reason because there is no target.
        val searching = host.discoveryState()
        // Waiting, not a fault: browsing and finding nothing is a fact about the network, not a
        // failure of this device, and the three ordinary causes are all outside it.
        if (searching != null) {
            targets.add(Status.Target(target = ctx.getString(R.string.target_discovery), reason = searching,
                    why = Status.Why.WAITING, device = null))
        }
        // Nothing new to say, and something said recently enough: don't say it again. The heartbeat
        // calls in here every thirty seconds whether or not anything moved, and each call would be a
        // synchronous file write plus an inotify event that wakes the UI process to re-parse and
        // re-render an identical snapshot, about 2 900 of each a day on an idle phone.
        //
        // By the time of day, because that is how a reader tells the file's age: were it set forward,
        // the file would look too old at once, and set back, written in the future. Both are written anew.
        val status = Status.Snapshot(device = Node.device(), name = Node.name(), type = Node.type(ctx), state = lastState,
                suspended = suspendedOnce, peers = peerList, indirectPeers = indirectPeers, targets = targets,
                relayCount = host.relayingCount()).toJson()
        val said = status.toString()
        val now = Clock.timeOfDay()
        if (said == lastSaid && now - lastStatusAt in 0 until STATUS_MAX_QUIET_MS) return
        lastSaid = said
        lastStatusAt = now
        Status.write(ctx, status, now)
    }
}
