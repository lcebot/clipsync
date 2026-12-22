package io.github.lcebot.clipsync.ui.status

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import io.github.lcebot.clipsync.R
import io.github.lcebot.clipsync.service.Status

/**
 * What the screen shows about the service, as immutable values.
 *
 * Immutable so Compose can skip everything that did not change between two reads of the status
 * file. The snapshot carries no such promise, so nothing from it crosses this boundary as-is.
 * Strings stay resource ids here and are resolved when drawn, so a change of language needs no new
 * mapping.
 */
@Immutable
data class StatusUi(
    val link: Link,
    val chip: Chip,
    /** The service process exists and has not reported itself stopped. Where the service's switch stands. */
    val running: Boolean,
    val battery: Battery,
    /** The system blocks this app's LAN traffic until local network access is granted. */
    val lanBlocked: Boolean,
    val relayCount: Int,
    /** This device, while its service runs; null otherwise. */
    val self: PeerUi?,
    val peers: List<PeerUi>,
    val indirectPeers: List<IndirectPeerUi>,
    val targets: List<TargetUi>,
) {
    enum class Link { CONNECTED, CONNECTING, IDLE }

    /**
     * The chip's label. [count] is the number of DIRECT peers, the devices this one holds an open
     * connection to; peers known only through another device's roster are listed in the sheet under
     * their own heading, where a number that included them would need explaining.
     */
    @Immutable
    data class Chip(@StringRes val label: Int, val count: Int?, val dimmed: Boolean)

    enum class Battery {
        HIDDEN,
        /** Not exempt from battery optimisation: offer the fix. */
        OPTIMISED,
        /** Exempt, yet the service reports it was frozen anyway: explain, there is nothing to press. */
        STILL_FROZEN,
    }

    companion object {
        val Initial = StatusUi(
            link = Link.IDLE,
            chip = Chip(R.string.state_stopped, null, dimmed = true),
            running = false,
            battery = Battery.HIDDEN,
            lanBlocked = false,
            relayCount = 0,
            self = null,
            peers = emptyList(),
            indirectPeers = emptyList(),
            targets = emptyList(),
        )
    }
}

@Immutable
data class PeerUi(
    val device: String?,
    val name: String?,
    val type: String?,
    val address: String?,
    val lan: Boolean,
)

@Immutable
data class IndirectPeerUi(val device: String?, val name: String?, val type: String?, val via: String?)

/**
 * A target that is not connected, or discovery itself when [target] is null. [reason] is null until a first
 * attempt has told, and takes [other], another target, where it names one.
 */
@Immutable
data class TargetUi(
    val target: String?,
    @StringRes val reason: Int?,
    val other: String?,
    val why: Status.Why,
    val device: String?,
)

/**
 * The rules from one status snapshot to the screen.
 *
 * [alive], [exemptFromBatteryOptimisation] and [lanAllowed] are passed in, not read here, so the
 * mapping itself touches no clock and no system service: the caller reads them once, alongside the
 * snapshot.
 */
object StatusRules {
    @StringRes
    private fun wording(r: Status.Reason): Int = when (r) {
        Status.Reason.SAME_AS -> R.string.peer_same_as
        Status.Reason.DISCONNECTED -> R.string.peer_disconnected
        Status.Reason.IDLE -> R.string.peer_idle
        Status.Reason.TIMEOUT -> R.string.peer_timeout
        Status.Reason.NOT_LISTENING -> R.string.peer_not_listening
        Status.Reason.UNKNOWN_HOST -> R.string.peer_unknown_host
        Status.Reason.OTHER_KEY -> R.string.peer_other_key
        Status.Reason.OTHER_VERSION -> R.string.peer_other_version
        Status.Reason.FAILED -> R.string.peer_failed
        Status.Reason.NONE_FOUND -> R.string.discovery_none
    }

    fun toUi(s: Status.Snapshot, alive: Boolean, exemptFromBatteryOptimisation: Boolean, lanAllowed: Boolean): StatusUi {
        // A process that is gone without saying it stopped has been killed. The watchdog restarts
        // it, and until then the screen says it is not running and lists nothing, rather than
        // showing the last peers a dead process wrote.
        val killed = !alive && s.state != Status.State.STOPPED
        val state = if (killed) Status.State.STOPPED else s.state
        val stopped = state == Status.State.STOPPED

        val label = when (state) {
            Status.State.STOPPED -> R.string.state_stopped
            Status.State.NO_NETWORK -> R.string.state_no_network
            Status.State.IDLE -> R.string.state_idle
            Status.State.CONNECTING -> R.string.state_connecting
            Status.State.CONNECTED -> R.string.state_connected
            Status.State.RELAY -> R.string.state_relay
        }
        val self = if (killed || stopped) null else PeerUi(s.device, s.name, s.type, null, lan = false)
        val peers = if (killed) emptyList() else s.peers.map { PeerUi(it.device, it.name, it.type, it.addr, it.lan) }
        val indirect = if (killed) emptyList() else s.indirectPeers.map {
            IndirectPeerUi(it.device, it.name, it.type, it.via)
        }
        val targets = if (killed) emptyList() else s.targets.map {
            TargetUi(it.target, it.cause?.reason?.let(::wording), it.cause?.other, it.cause?.reason?.why ?: Status.Why.WAITING,
                it.device)
        }

        val battery = when {
            exemptFromBatteryOptimisation && !s.suspended -> StatusUi.Battery.HIDDEN
            exemptFromBatteryOptimisation -> StatusUi.Battery.STILL_FROZEN
            else -> StatusUi.Battery.OPTIMISED
        }
        return StatusUi(
            link = when (state) {
                Status.State.CONNECTED, Status.State.RELAY -> StatusUi.Link.CONNECTED
                Status.State.CONNECTING -> StatusUi.Link.CONNECTING
                Status.State.STOPPED, Status.State.NO_NETWORK, Status.State.IDLE -> StatusUi.Link.IDLE
            },
            chip = StatusUi.Chip(
                label = label,
                // A relay names itself in place of the count; see state_relay.
                count = if (state == Status.State.CONNECTED) s.count() else null,
                dimmed = stopped,
            ),
            running = !stopped,
            battery = battery,
            lanBlocked = !lanAllowed,
            relayCount = if (killed) 0 else s.relayCount,
            self = self,
            peers = peers,
            indirectPeers = indirect,
            targets = targets,
        )
    }
}
