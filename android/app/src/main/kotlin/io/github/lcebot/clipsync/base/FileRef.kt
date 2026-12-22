package io.github.lcebot.clipsync.base

import android.net.Uri

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * A file we can send: where it is, what it is called, and its size + SHA-256.
 *
 * [limitWaived] is the user lifting the size limits for this one clip, from the share sheet. It
 * goes out in the OFFER, so the receiver takes the file past its own limit too.
 */
class FileRef internal constructor(
    val uri: Uri,
    val name: String,
    val mime: String,
    val size: Long,
    val sha256: String,
) {
    @Volatile var limitWaived: Boolean = false

    override fun toString(): String {
        return "$mime $name $size bytes"
    }
}

/**
 * Two or more files copied together: one clip. Each member still moves as a file of its own,
 * by its own hash, and the group goes onto a clipboard only once every member is there.
 *
 * [sha256] is [idOf] over the members, the clip's identity wherever a clip hash is used.
 */
class FileGroup internal constructor(val members: List<FileRef>, val limitWaived: Boolean) {
    val sha256: String = idOf(members.map { it.sha256 })
    val size: Long = members.sumOf { it.size }
    val name: String get() = members[0].name

    override fun toString(): String {
        return members.size.toString() + " files, " + name + " first, " + size + " bytes"
    }

    companion object {
        /**
         * The identity of a group: SHA-256 over the members' own SHA-256 hex digests, in order, joined
         * by newlines. Content only, never names, because a receiver may save a member under another
         * name and must still recognise the group when it reads its own clipboard back. The PC's
         * `_group_id` in clipboard/clip.py computes exactly the same.
         */
        fun idOf(shas: List<String>): String {
            val md = MessageDigest.getInstance("SHA-256")
            return Hex.encode(md.digest(shas.joinToString("\n").toByteArray(StandardCharsets.US_ASCII)))
        }
    }
}
