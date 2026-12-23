package io.github.lcebot.clipsync.files

import io.github.lcebot.clipsync.base.Content
import io.github.lcebot.clipsync.base.FileRef

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * How far a clip copied from the share sheet has got on its way to the other devices, for the
 * sheet to show.
 *
 * Process-wide, because the two ends of it live in different places: the sheet is an activity
 * that may be gone by the time the copy finishes, and the bytes are counted by the service's
 * transfer code, which knows nothing about the sheet. The sheet's activity runs in the service's
 * process for exactly this. Only one copy is watched at a time; a newer one replaces it.
 *
 * The clip goes to the devices that were connected and within its limit when it was captured
 * ([deliver]), and every byte a peer is sent, or every file it already had, counts for that peer.
 * The copy is done for the sheet when every one of those devices has every file. A device that
 * goes away does not hold it open: it gets the clip when it reconnects, like any other device.
 */
internal object CopyProgress {

    /** How the copy stands: it is under way, or it ended, and which way it ended. */
    enum class Outcome {
        RUNNING,

        /** Every device it is going to has it, or none is left that it is going to now. */
        DONE,

        /** A newer clip, copied here or on a peer, came first, so the devices may not all have got it. */
        REPLACED,
    }

    /**
     * @param sha     the clip's hash, so the sheet knows the progress is about its own copy
     * @param total   the bytes each device needs. Files with the same content travel once, so they
     *                count once here, and this can be less than the sizes of all files together
     * @param done    the average over the devices of what each has received, so it runs from 0 to
     *                [total] once, not once per device
     * @param current the file moving right now
     * @param devices how many devices the clip is going to
     */
    data class State(
        val sha: String,
        val outcome: Outcome,
        val files: Int,
        val total: Long,
        val done: Long,
        val current: String?,
        val devices: Int,
    )

    private val flow = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = flow

    /**
     * What one device has been sent: the bytes of each member, capped at the member's size, and their sum.
     * Summed as it goes, because this is asked for with every chunk, and adding up every file for every
     * device each time makes a share of many small files slower the more there are.
     */
    private class Received {
        private val members = HashMap<String, Long>()
        var sum = 0L
            private set

        /** The device stopped a file of the clip, and nothing has gone to it since. */
        var stopped = false

        fun of(sha: String): Long = members[sha] ?: 0L

        /** Records that member `sha` stands at `bytes`, and returns how many of them are new. */
        fun set(sha: String, bytes: Long): Long {
            val more = bytes - (members.put(sha, bytes) ?: 0L)
            sum += more
            return more
        }
    }

    private class Watch(
        val sha: String,
        val members: Map<String, Pair<String, Long>>,   // member sha: (name, size)
        val files: Int,
        val total: Long,
        /** The devices the clip is going to. */
        val peers: MutableMap<String, Received>,
    ) {
        /** The sums of all [peers] together. */
        var sum = 0L
    }

    @Volatile private var watch: Watch? = null

    /**
     * The clip is on this device's clipboard and starts going out to `peers`, by `device`. With
     * none, it is done for the sheet at once: it goes out as devices connect.
     */
    @Synchronized
    fun deliver(sha: String, members: List<FileRef>, peers: Set<String>) {
        val total = bytesOf(members)
        if (peers.isEmpty() || total == 0L) {
            // Empty files move no bytes to count, so they are as good as there.
            watch = null
            flow.value = State(sha, Outcome.DONE, members.size, total, total, null, peers.size)
            return
        }
        watch = Watch(sha, members.associate { it.sha256 to Pair(it.name, it.size) }, members.size, total,
                peers.associateWithTo(HashMap()) { Received() })
        flow.value = State(sha, Outcome.RUNNING, members.size, total, 0, members[0].name, peers.size)
    }

    /** What a device needs to receive for these files: each content once. */
    private fun bytesOf(files: List<FileRef>): Long = files.distinctBy { it.sha256 }.sumOf { it.size }

    /** `n` more bytes of member `sha` went to `peer`. */
    fun sent(peer: String?, sha: String, n: Long) {
        val w = watch ?: return
        if (peer == null) return
        val m = w.members[sha] ?: return
        synchronized(this) {
            if (watch !== w) return
            val p = w.peers[peer] ?: return
            p.stopped = false
            w.sum += p.set(sha, Math.min(m.second, p.of(sha) + n))
            publish(w, m.first)
        }
    }

    /** `peer` will not need member `sha` sent: it had it already, turned it down, or has it all. */
    fun settled(peer: String?, sha: String) {
        val w = watch ?: return
        if (peer == null) return
        val m = w.members[sha] ?: return
        synchronized(this) {
            if (watch !== w) return
            val p = w.peers[peer] ?: return
            w.sum += p.set(sha, m.second)
            publish(w, null)
        }
    }

    /**
     * `sha`, the clip or a member of it, does not go to `peer`. The answer to a file of an earlier clip can
     * still come in, and says nothing here.
     */
    @Synchronized
    fun declined(peer: String?, sha: String) {
        val w = watch ?: return
        if (w.sha == sha || sha in w.members) drop(peer)
    }

    /**
     * `peer` stopped fetching member `sha`, for something newer. That is the end of this copy for it once it has
     * answered for `all` of the clip. Until then the newer thing can be this very clip, and the file one that
     * was still on its way for an earlier one, which the peer asks for again.
     */
    @Synchronized
    fun stopped(peer: String?, sha: String, all: Boolean) {
        val w = watch ?: return
        if (peer == null || sha !in w.members) return
        val p = w.peers[peer] ?: return
        p.stopped = true
        if (all) drop(peer)
    }

    /**
     * `peer` is not getting the clip after all: it does not take it, or went away. One that went away gets it
     * when it reconnects, like any other device, so the copy does not wait for it.
     */
    fun drop(peer: String?) {
        val w = watch ?: return
        if (peer == null) return
        synchronized(this) {
            if (watch !== w) return
            val gone = w.peers.remove(peer) ?: return
            w.sum -= gone.sum
            if (w.peers.isEmpty()) {
                watch = null
                val outcome = if (gone.stopped) Outcome.REPLACED else Outcome.DONE
                flow.value = flow.value?.copy(outcome = outcome, done = w.total, devices = 0)
                return
            }
            publish(w, null)
        }
    }

    /** A newer clip replaced the one being watched: the sheet has nothing more to follow. */
    @Synchronized
    fun superseded(sha: String) {
        val w = watch ?: return
        if (w.sha == sha) return
        watch = null
        val s = flow.value
        if (s != null && s.outcome == Outcome.RUNNING) flow.value = s.copy(outcome = Outcome.REPLACED)
    }

    /**
     * The share `content` was overtaken by another copy before the service took it up. It was never
     * watched, but the sheet is waiting for it to be, so it is told that this share has ended.
     */
    @Synchronized
    fun overtaken(content: Content) {
        if (watch != null) return
        flow.value = State(content.sha, Outcome.REPLACED, content.files.size, bytesOf(content.files), 0, null, 0)
    }

    @Synchronized
    fun clear() {
        watch = null
        flow.value = null
    }

    private fun publish(w: Watch, current: String?) {
        val complete = w.sum >= w.total * w.peers.size
        flow.value = State(
            w.sha, if (complete) Outcome.DONE else Outcome.RUNNING, w.files, w.total, Math.min(w.sum / w.peers.size, w.total),
            current ?: flow.value?.current, w.peers.size,
        )
        if (complete) watch = null
    }
}
