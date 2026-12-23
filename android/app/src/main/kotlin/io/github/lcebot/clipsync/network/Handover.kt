package io.github.lcebot.clipsync.network

import io.github.lcebot.clipsync.base.Content

/**
 * What this device handed its peer last over one link, and what of it the peer has yet to answer for.
 *
 * A clip is delivered once the peer has answered for all of it, for the text or for each of the files,
 * with HAVE, SKIP or ABORT. That its frames were written says little, because a link that has died takes
 * them for a while without anyone reading them.
 *
 * What was handed over is told by the content object and not by its hash. Every copy makes an object of
 * its own, so the same thing copied again is handed over again, and a clip that has only taken over a newer
 * version from a peer is not.
 */
internal class Handover {
    private var content: Content? = null

    /** What of [content] the peer has not answered for, by hash. */
    private val open = LinkedHashSet<String>()

    /**
     * The files offered last that the peer has not answered for. Apart from [open], because a peer lets go of
     * them by itself once it is offered newer files, but not for a newer text.
     */
    private val offers = LinkedHashSet<String>()

    /** This device called off some of [content], so that no answer to the rest can complete it. */
    private var takenBack = false

    /** `content` is about to go out. False when it is what was handed over last. */
    @Synchronized
    fun begin(content: Content): Boolean {
        if (this.content === content && !takenBack) return false
        this.content = content
        takenBack = false
        open.clear()
        if (content is Content.Text) {
            open.add(content.sha)
        } else {
            content.files.mapTo(open) { it.sha256 }
            offers.clear()
            offers.addAll(open)
        }
        return true
    }

    /** Nothing of `content` was sent after all, so there is nothing to answer for. */
    @Synchronized
    fun waive(content: Content) {
        if (this.content !== content) return
        offers.removeAll(open)
        open.clear()
    }

    /** The peer answered for `sha`. Returns what was handed over when that was the last of it, or else null. */
    @Synchronized
    fun answered(sha: String): Content? {
        offers.remove(sha)
        return if (open.remove(sha) && open.isEmpty() && !takenBack) content else null
    }

    /** Has the peer been handed `content`, and not answered for all of it? */
    @Synchronized
    fun awaits(content: Content): Boolean = this.content === content && !takenBack && open.isNotEmpty()

    /** This device takes the file `sha` back. False when the peer has answered for it, or never got it. */
    @Synchronized
    fun takeBack(sha: String): Boolean {
        if (!offers.remove(sha)) return false
        if (open.remove(sha)) takenBack = true
        return true
    }

    /** The files the peer has not answered for. */
    @Synchronized
    fun files(): List<String> = offers.toList()
}
