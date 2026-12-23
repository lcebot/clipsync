package io.github.lcebot.clipsync.sync

import android.content.Context
import android.net.Uri
import io.github.lcebot.clipsync.base.FileRef
import io.github.lcebot.clipsync.files.FileCache
import io.github.lcebot.clipsync.files.FileTimer
import io.github.lcebot.clipsync.files.Partial
import io.github.lcebot.clipsync.network.LinkConnection

/**
 * The files this device holds and can give to a peer: those it has received, those it has offered, and
 * those of the current clip.
 *
 * A received file is in a folder that belongs to the user, who may have edited, moved or deleted it since,
 * and a shared one is in a cache the system may clear. So no file is taken for what it was without a look
 * at it. Most looks cost a query, but a file that has moved on since the last one is read from end to end,
 * which takes seconds, and a thread that reads a link must not be held up for that long: every other frame
 * would stay unread, the PONG among them that tells a second link to the same peer that this one is alive.
 *
 * That is why what a file is now is answered by a [Look] alone, and a [Look] is only given by [ask], which
 * settles where the answer is worked out. [find] is for the threads that may wait.
 *
 * **Locking.** `offered` and `sent` share one monitor, which is held for nothing else.
 */
internal class HeldFiles internal constructor(
    private val ctx: Context,
    private val cache: FileCache,
    private val clip: ClipboardBridge,
    private val timer: FileTimer,
) {

    /** One announcement of a clip, by whoever made it. The OFFERs of a group are all of the same one. */
    internal data class Announcement(val clip: String, val seq: Long, val from: String)

    /** What the files asked about are now. Not to be kept: it answers for the moment it was given. */
    internal interface Look {
        /** The received file with this content, marked as used. This device can always read that one. */
        fun received(sha: String): FileRef?

        /**
         * A file this device has offered, recently sent, or holds in the current clip, unless it is known to be gone or
         * changed. One of another app may still turn out not to be readable, which only opening it tells. A
         * received one gets into all three as well, by being passed on, and it counts only while it is
         * unchanged.
         */
        fun own(sha: String): FileRef?

        /**
         * A file to serve, wherever it is. Neither kind is a fallback for the other: an offer stays
         * answerable until HAVE, SKIP or ABORT because a lost stream is asked for again, a sent file because
         * the far end may have lost its last chunk, and a received one is how a file reaches a third device
         * at all.
         */
        fun any(sha: String): FileRef? = received(sha) ?: own(sha)

        /**
         * Is the clip of this announcement the current one, with every file as it was? If the user has edited
         * one, the clipboard does not hold what is announced.
         */
        fun holds(a: Announcement): Boolean
    }

    private val look = object : Look {
        override fun received(sha: String): FileRef? = cache.intact(sha)

        override fun own(sha: String): FileRef? {
            val f = synchronized(offered) { offered[sha] ?: sent[sha] }
                ?: clip.heldFiles().firstOrNull { it.sha256 == sha }
            return f?.takeIf { asItWas(it) }
        }

        override fun holds(a: Announcement): Boolean {
            val current = clip.current()?.takeIf { it.sha == a.clip } ?: return false
            looked?.takeIf { it.first == a }?.let { return it.second }
            return current.content.files.all { asItWas(it) }.also { looked = Pair(a, it) }
        }
    }

    /** Is this very file still what it was, whatever other copy of its content the cache may have? */
    private fun asItWas(f: FileRef): Boolean = !SharedFiles.isGone(ctx, f.uri) && !cache.outdated(f)

    // ------------------------------------------------------------------ asking

    /** The last [Look.holds], because each file of a group has an OFFER of its own, and one answers them all. */
    @Volatile private var looked: Pair<Announcement, Boolean>? = null

    /**
     * The announcement whose [Look.holds] is being worked out on the thread that reads files. The OFFERs of a
     * group come in one burst, and each would ask the provider about every file of it again.
     */
    @Volatile private var looking: Announcement? = null

    /**
     * Run `then`, which a frame from `c` asks for and which depends on what the file `sha` is now, and on
     * [Look.holds] for the announcement `of`: at once, or on the thread that reads files when one has to be
     * read to tell, unless the link has closed by then.
     */
    internal fun ask(c: LinkConnection, sha: String, of: Announcement? = null, then: (Look) -> Unit) {
        val open = { of != null && clip.current()?.sha == of.clip && looked?.first != of }
        val about = { if (open()) clip.currentShas() + sha else setOf(sha) }
        val left = lookAt(about, read = open() && looking == of, still = { !c.isClosed() }, then)
        if (left && open()) looking = of
    }

    /** Run `then`, which depends on what the files `shas` are now, as the other [ask] does, for no link. */
    internal fun ask(shas: Collection<String>, then: (Look) -> Unit) {
        lookAt({ shas }, read = false, still = { true }, then)
    }

    /**
     * @param about asked again on the other thread, because what ran there before may have settled most of it
     * @param read  whether it is known already that a file has to be read
     * @return whether it was left to that thread
     */
    private fun lookAt(about: () -> Collection<String>, read: Boolean, still: () -> Boolean,
                       then: (Look) -> Unit): Boolean {
        if (!read && about().all { cache.settled(it) }) {
            then(look)
            return false
        }
        timer.verify {
            for (sha in about()) cache.intact(sha)
            if (still()) then(look)
        }
        return true
    }

    /**
     * [Look.any] at once, however long that takes: for the thread of a data connection, which holds up
     * nothing but its own stream, and for a file that has just arrived or was just asked about.
     */
    internal fun find(sha: String): FileRef? = look.any(sha)

    // ------------------------------------------------------------------ the received files

    /** The file of `p` is here in full, at `uri`. */
    internal fun store(p: Partial, uri: Uri) {
        cache.put(p.sha256, uri, p.name, p.mime, p.size)
    }

    /** Apply the retention settings, see [FileCache.prune]. */
    internal fun prune(keepHours: Int, keepMaxBytes: Long, keep: Set<String>,
                       unlessFetching: (String, () -> Unit) -> Unit) {
        cache.prune(keepHours, keepMaxBytes, keep, unlessFetching)
    }

    // ------------------------------------------------------------------ the offered files

    /** Files this device has offered and may be asked for. Bounded, and only URIs are held in memory. */
    private val offered = java.util.LinkedHashMap<String, FileRef>()

    /** Files fully uploaded recently; a late WANT, for a stream the peer lost, is served from here. */
    private val sent = java.util.LinkedHashMap<String, FileRef>()

    /**
     * `f` is offered to a peer. A group is several entries at once, and every one of them has to stay
     * answerable until each peer has fetched it, so the bound is sized for groups rather than for one file.
     */
    internal fun offer(f: FileRef) {
        synchronized(offered) {
            offered[f.sha256] = f
            while (offered.size > OFFER_MEMORY) offered.remove(offered.keys.iterator().next())
        }
    }

    /** The files with an offer nobody has answered. */
    internal fun offers(): List<FileRef> = synchronized(offered) { offered.values.toList() }

    /** The file of this offer, unless it has been answered. */
    internal fun offerOf(sha: String): FileRef? = synchronized(offered) { offered[sha] }

    /** No peer is waiting on this offer any more. The file stays servable for a late WANT. */
    internal fun retire(f: FileRef) {
        synchronized(offered) {
            offered.remove(f.sha256)
            sent[f.sha256] = f
            while (sent.size > OFFER_MEMORY) sent.remove(sent.keys.iterator().next())
        }
    }

    /** Every open offer is about content nobody is going to ask for. */
    internal fun withdrawOffers() {
        synchronized(offered) { offered.clear() }
    }

    private companion object {
        /** How many offered or sent files are remembered: the largest group there can be. */
        private const val OFFER_MEMORY = 256
    }
}
