package io.github.lcebot.clipsync

import android.content.Context

/**
 * What the UI is told: the device's state, its peers, the peers two hops away, the targets that
 * are not up, and how much it is relaying, written to files/status.json (the UI runs in another
 * process; see [Status]).
 *
 * **Locking.** One monitor, [lock], held from deriving the state to writing the file. Link
 * threads, the heartbeat and the main thread all publish, and a snapshot taken outside the lock
 * could reach the file after a newer one; its signature would then match the next, correct
 * snapshot, which [write] skips as nothing new, leaving the stale file up for as long as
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
        fun dialers(): List<Discovery.Dialer>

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

    /** Orders whole publications, so the file and [lastStatusSig] always describe the same one. */
    private val lock = Any()

    // The four below are read and written only under [lock].
    private var lastState: String = "stopped"
    private var lastDetail: String? = null

    /** What the last status write said, so an identical one can be skipped. See [write]. */
    private var lastStatusSig: String? = null
    private var lastStatusAt: Long = 0

    /** The heartbeat saw this process frozen while the device was awake. */
    fun noteFrozen() {
        suspendedOnce = true
    }

    /** Say this state, as it is, and write it. */
    fun set(state: String, detail: String? = null) {
        synchronized(lock) {
            lastState = state
            lastDetail = detail
            write()
        }
    }

    /**
     * Work out what the device is doing, from what it is actually doing, and write it.
     *
     * Five states, and the reason they are distinct is that the answer to "what do I do now"
     * differs for each: *Stopped* needs a button pressed, *No network* needs the network fixed,
     * *Idle* needs nothing at all. There is no separate *Disconnected* state: with several targets,
     * "never connected" versus "connected, then lost" is not a fact about the device as a whole;
     * which target failed and why is per target, and lives in the sheet.
     *
     * It re-derives rather than re-writing what was last said, and that is not an optimisation to
     * skip. The state is computed from volatiles that change without anyone calling in here, namely
     * the screen, the network and the peer map, so re-writing the last string risks publishing a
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
            if (!device.isRunning()) { set("stopped"); return }
            if (!device.hasNetwork()) { set("no network"); return }
            if (!peers.isEmpty()) {
                // "Relay (n)" when this device is actively relaying for others; asked of the waiters
                // and not of the map, because a key with no waiters left is a relay that has finished.
                set(if (host.relayingCount() == 0) "connected" else "relay")
                return
            }
            if (!device.isScreenOn()) { set("idle", "screen off"); return }
            set("connecting")
        }
    }

    /** Caller holds [lock]. */
    private fun write() {
        val peerList: MutableList<Status.Peer> = ArrayList()
        for (l in peers.links()) {
            if (!l.isOpen()) continue
            val c = l.connection()
            // peerLabel, not peerName: once HELLO has arrived this is what the peer calls itself,
            // which is more use than the address we happened to reach it at. It falls back to the
            // address until then, so there is never a blank.
            // Its roster too, which is what the share sheet works out the relays from.
            val links = ArrayList<Status.Leg>()
            for (e in peers.roster(c.peerSession) ?: emptyList()) links.add(Status.leg(e.session, e.lan, e.limit))
            peerList.add(Status.peer(c.peerSession, c.peerDevice, c.peerLabel, c.peerType, c.via,
                    c.remote.toString().replaceFirst(Regex("^[^/]*/"), ""), c.lanPeer,
                    FileExchange.limitFor(device.config(), c), c.peerPersistent, c.peerBattery, links))
        }
        // Indirect peers: ones this device knows about only because a direct peer listed them in its
        // roster (T_PEERS), so they are reachable in two hops but not connected to us.
        // Exclude any session that is already a direct peer or is this device itself.
        val directSessions: MutableSet<String> = java.util.HashSet()
        for (l in peers.links()) {
            if (l.isOpen()) {
                val pid = l.peerSession()
                if (pid != null) directSessions.add(pid)
            }
        }
        val indirectPeers: MutableList<Status.IndirectPeer> = ArrayList()
        val seenIndirect: MutableSet<String> = java.util.HashSet()
        for ((reporterSession, entries) in peers.rosters()) {
            // Find reporter's name for the "via" field.
            val reporter = peers.linkTo(reporterSession)
            val reporterName = if (reporter != null && reporter.isOpen())
                reporter.connection().peerLabel else Node.shortId(reporterSession)
            for (entry in entries) {
                val pid = entry.session
                if (pid.isEmpty() || directSessions.contains(pid) || pid == Node.session()) continue
                if (!seenIndirect.add(pid)) continue   // dedup across reporters
                indirectPeers.add(Status.indirectPeer(pid, entry.device.ifEmpty { null }, entry.name, entry.type, reporterName))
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
            // attempt. Deriving it is the same rule the state string follows.
            val lastPeer = d.lastPeerSession
            val byOther = peers.linkTo(lastPeer)
            if (byOther != null && byOther.isOpen()) continue
            targets.add(Status.target(name, d.lastError, d.lastWhy, lastPeer))
        }
        // Discovery itself, when it is on and has nothing to show for it. Without this the sheet is
        // simply empty in exactly the case someone opens it to understand: the switch is on, no peer
        // has been found, and there is no target row to carry the reason because there is no target.
        val searching = host.discoveryState()
        // Waiting, not a fault: browsing and finding nothing is a fact about the network, not a
        // failure of this device, and the three ordinary causes are all outside it.
        if (searching != null) {
            targets.add(Status.target(ctx.getString(R.string.target_discovery), searching, Status.Why.WAITING))
        }
        // Nothing new to say, and something said recently enough: don't say it again. The heartbeat
        // calls in here every thirty seconds whether or not anything moved, and each call would be a
        // synchronous file write plus an inotify event that wakes the UI process to re-parse and
        // re-render an identical snapshot, about 2 900 of each a day on an idle phone.
        val relaying = host.relayingCount()
        val sig = signature(peerList, indirectPeers, targets, relaying)
        val now = System.currentTimeMillis()
        if (sig == lastStatusSig && now - lastStatusAt < STATUS_MAX_QUIET_MS) return
        lastStatusSig = sig
        lastStatusAt = now
        Status.write(ctx, Node.device(), Node.session(), Node.name(), Node.type(ctx), lastState, lastDetail,
                suspendedOnce, peerList, indirectPeers, targets, relaying)
    }

    /**
     * Everything a status write would say except the timestamp, flattened for comparison.
     *
     * Field for field what [Status.write] persists, so that a change the share sheet
     * would act on, such as a peer's limit or roster, is never held back as "nothing new". A field
     * added to the file belongs here too.
     */
    private fun signature(peers: List<Status.Peer>, indirect: List<Status.IndirectPeer>,
                          targets: List<Status.Target>, relaying: Int): String {
        val sb = StringBuilder()
        fun put(v: Any?) { sb.append(v).append('\u001f') }
        fun record(kind: Char) { sb.append('\u001e').append(kind) }
        put(Node.device()); put(Node.session()); put(Node.name()); put(Node.type(ctx))
        put(lastState); put(lastDetail); put(suspendedOnce); put(relaying)
        for (p in peers) {
            record('p')
            put(p.session); put(p.device); put(p.name); put(p.type); put(p.via); put(p.addr); put(p.lan)
            put(p.limit); put(p.persistent); put(p.battery)
            for (k in p.links) { put(k.session); put(k.lan); put(k.limit) }
        }
        for (p in indirect) {
            record('i')
            put(p.session); put(p.device); put(p.name); put(p.type); put(p.via)
        }
        for (t in targets) {
            record('t')
            put(t.target); put(t.reason); put(t.why); put(t.peerSession)
        }
        return sb.toString()
    }
}
