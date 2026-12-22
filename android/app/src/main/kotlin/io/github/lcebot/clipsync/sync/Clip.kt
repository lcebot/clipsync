package io.github.lcebot.clipsync.sync

import io.github.lcebot.clipsync.files.Files
import io.github.lcebot.clipsync.security.Crypto

import java.nio.charset.StandardCharsets

/** What a clip holds: one text, one file, or several files copied together. */
internal sealed interface Content {
    /** The identity of the content, whichever kind it is, and a value on the wire. */
    val sha: String

    /** The files it consists of, in order; none for text. */
    val files: List<Files.Ref>

    /** The user lifted the size limits for it. */
    val limitWaived: Boolean

    /** [toString] is what the log calls it. */
    class Text(val text: String) : Content {
        override val sha: String = Crypto.sha256Hex(normalise(text))
        override val files: List<Files.Ref> get() = emptyList()
        override val limitWaived: Boolean get() = false

        /** How long it is as the text limits count it. */
        val bytes: Int = text.toByteArray(StandardCharsets.UTF_8).size

        override fun toString(): String = "text " + text.length + " chars"

        private companion object {
            /**
             * One line ending, so that one piece of text has one hash.
             *
             * The hash of a clip is a value on the wire: the sender puts it in the frame, the receiver
             * recomputes it and drops anything that disagrees, and both ends advertise it in HELLO to
             * decide who is behind. Windows puts CRLF on the clipboard and Android does not, so without
             * normalising first, the same text hashed as typed would produce two different answers on
             * the two platforms, so every clip from a PC would look corrupt to a peer computing it the
             * other way, and the catch-up check "do we already agree" would never answer yes, re-sending
             * the same paragraph on every single reconnect.
             *
             * Every hash of a text is taken here. The text itself is sent unchanged; this decides what
             * is *hashed*, not what is pasted.
             */
            fun normalise(text: String): String = text.replace("\r\n", "\n")
        }
    }

    class File(val ref: Files.Ref) : Content {
        override val sha: String get() = ref.sha256
        override val files: List<Files.Ref> get() = listOf(ref)
        override val limitWaived: Boolean get() = ref.limitWaived

        override fun toString(): String = ref.toString()
    }

    class Group(val group: Files.Group) : Content {
        override val sha: String get() = group.sha256
        override val files: List<Files.Ref> get() = group.members
        override val limitWaived: Boolean get() = group.limitWaived

        override fun toString(): String = group.toString()
    }
}

/**
 * One clip: its content and its version, never one without the other.
 *
 * Immutable, and passed around whole, so whatever sends it, holds it back or puts it back later has
 * the version it was made with. A version taken from somewhere else at the moment of sending would
 * let an old file claim to be the newest clip.
 *
 * @param ts   when it was copied, in this device's clock
 * @param from the session of the device it was copied on
 */
internal class Clip(val content: Content, val ts: Long, val from: String) {
    val sha: String get() = content.sha

    /**
     * Is [other] this very copy? Not the same as holding the same content: a user who copies A, then
     * B, then A again has made three clips, and the third has to go out like the first.
     */
    fun sameVersion(other: Clip?): Boolean =
        other != null && ts == other.ts && from == other.from && sha == other.sha

    /** Is this clip newer than one of version (`ts`, `from`)? */
    fun newerThan(ts: Long, from: String): Boolean = compareVersion(this.ts, this.from, ts, from) > 0

    companion object {
        /**
         * Compare two clip versions lexicographically by (ts, from).
         *
         * @return positive if a is newer, negative if b is newer, 0 if equal
         */
        fun compareVersion(tsA: Long, fromA: String, tsB: Long, fromB: String): Int {
            val c = tsA.compareTo(tsB)
            return if (c != 0) c else fromA.compareTo(fromB)
        }
    }
}

/**
 * A clip waiting to go out.
 *
 * @param since when it **first** went into the slot, for [ClipboardBridge.worthWaking].
 *              First, not last, and that distinction is what makes the wake window a bound at all. A
 *              file is released from the slot as soon as every link has been *offered* it, and put
 *              back by [ClipboardBridge.requeue] when the transfer that followed died with the file
 *              unanswered, so a file too large for the link it is crossing cycles through the slot
 *              indefinitely. Stamping each re-entry with the current time would restart the window on
 *              every cycle, letting a clip that can never be delivered keep the radio awake.
 */
internal class Pending(val clip: Clip, val since: Long)
