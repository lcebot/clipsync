package io.github.lcebot.clipsync.network

import io.github.lcebot.clipsync.base.Content
import io.github.lcebot.clipsync.base.FileRef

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
     * The files offered that the peer has not answered for, by hash: those of the last clip of files, and those
     * this device fetched as a relay for the peer. Apart from [open], because a newer text replaces [content]
     * at once, while the files stay offered until the peer, which lets go of them for the text, has said so.
     */
    private val offers = LinkedHashMap<String, FileRef>()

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
        }
        return true
    }

    /** Nothing of `content` was sent after all, so there is nothing to answer for. */
    @Synchronized
    fun waive(content: Content) {
        if (this.content === content) open.clear()
    }

    /** `files`, a clip, are offered, in place of whatever was offered before. */
    @Synchronized
    fun offer(files: List<FileRef>) {
        offers.clear()
        files.associateByTo(offers) { it.sha256 }
    }

    /** `f` is offered by itself, to a peer that asked this device to relay it. It is no part of a clip. */
    @Synchronized
    fun offer(f: FileRef) {
        offers[f.sha256] = f
    }

    /** The peer answered for `sha`. Returns what was handed over when that was the last of it, or else null. */
    @Synchronized
    fun answered(sha: String): Content? {
        offers.remove(sha)
        return if (open.remove(sha) && open.isEmpty() && !takenBack) content else null
    }

    /**
     * The peer asked for `sha`, which this device cannot give any more. Without it the peer lets go of the whole
     * clip, so there is nothing left of that to answer for. Returns the clip's content, or else null.
     */
    @Synchronized
    fun gone(sha: String): Content? {
        offers.remove(sha)
        if (sha !in open) return null
        offers.keys.removeAll(open)
        open.clear()
        return if (takenBack) null else content
    }

    /** Has the peer yet to answer for anything? */
    @Synchronized
    fun waiting(): Boolean = open.isNotEmpty() || offers.isNotEmpty()

    /** This device takes the file `sha` back. False when the peer has answered for it, or never got it. */
    @Synchronized
    fun takeBack(sha: String): Boolean {
        if (offers.remove(sha) == null) return false
        if (open.remove(sha)) takenBack = true
        return true
    }

    /** The files the peer has not answered for. */
    @Synchronized
    fun files(): List<FileRef> = offers.values.toList()
}
