package io.github.lcebot.clipsync.sync

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.FileRef
import io.github.lcebot.clipsync.base.Hex
import io.github.lcebot.clipsync.base.Logger
import io.github.lcebot.clipsync.files.ProviderFiles

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * The copies the share sheet makes of what is shared to it.
 *
 * A share grants read access to the activity that received it, and only for as long as that
 * activity lives, while the clipboard holds the files until the next copy and a device that
 * connects later still fetches them. So the bytes are copied first, and everything after reads the
 * copy, which other apps reach through a [FileProvider] when they paste.
 *
 * They live in the cache and not in the received files folder, because the user has these files
 * already: a second copy there would show up in galleries, and would spend the folder's size limit
 * and push received files out. That also leaves them out of `FileCache` and its retention. They are
 * kept for as long as something uses them and no longer, see [sweep]. The system may clear a cache
 * whenever it wants the space, so every reader has to expect a copy to be gone, see [isGone].
 *
 * One folder per share, `cache/shared/<n>/<index>/<name>`, where a larger n is a later share. The
 * index keeps two files of one name apart. A share still being copied is `partial-<n>`, so one a
 * killed process left unfinished is never taken for the newest share.
 *
 * Everything here runs in the sync process, which the share sheet, the service and the provider
 * all belong to, so the state below covers every user of the copies.
 */
internal object SharedFiles {
    private const val ROOT = "shared"
    private const val PARTIAL = "partial-"

    /** The name of the root in res/xml/shared_paths.xml, the first segment of every URI's path. */
    private const val PATH_NAME = "shared"

    /** The longest file name the file system takes. */
    private const val MAX_NAME_BYTES = 255

    /** The shares being copied, until the clipboard code can see their files. */
    private val importing = HashSet<Long>()

    private fun authority(ctx: Context): String {
        return ctx.packageName + ".shared"
    }

    private fun root(ctx: Context): File {
        return File(ctx.applicationContext.cacheDir, ROOT)
    }

    /** The share a folder belongs to, or null for a folder that is none. */
    private fun shareOf(dirName: String): Long? {
        return dirName.removePrefix(PARTIAL).toLongOrNull()
    }

    /** The share a URI belongs to, or null when it is not one of ours. */
    private fun shareOf(ctx: Context, uri: Uri): Long? {
        if (uri.authority != authority(ctx)) return null
        return uri.pathSegments.getOrNull(1)?.let { shareOf(it) }
    }

    /**
     * One share being copied. [close] ends it: a share that was not [finish]ed leaves nothing
     * behind, and a finished one is from then on kept only by what uses it.
     */
    class Import internal constructor(private val ctx: Context, private val share: Long) : AutoCloseable {
        private class Copied(val index: Int, val file: String, val name: String, val mime: String, val size: Long,
                             val sha256: String)

        private val dir = File(root(ctx), PARTIAL + share)
        private val copied = ArrayList<Copied>()
        private var finished = false

        /** How many bytes were copied so far. */
        val bytes: Long get() = copied.sumOf { it.size }

        /**
         * Copy one shared file, hashing it on the way.
         *
         * @param onBytes called with each block copied, for the share sheet's progress
         */
        @Throws(Exception::class)
        fun copy(src: Uri, name: String, mime: String, onBytes: (Int) -> Unit) {
            val index = copied.size
            val folder = File(dir, index.toString())
            if (!folder.mkdirs()) throw IOException("cannot create $folder")
            val file = File(folder, diskName(name, mime))
            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            ProviderFiles.open(ctx, src).use { inp ->
                FileOutputStream(file).use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        total += n
                        onBytes(n)
                    }
                }
            }
            copied.add(Copied(index, file.name, name, mime, total, Hex.encode(md.digest())))
        }

        /** Every file is copied: the files as the clipboard and the transfers use them. */
        @Throws(IOException::class)
        fun finish(): List<FileRef> {
            val done = File(root(ctx), share.toString())
            if (!dir.renameTo(done)) throw IOException("cannot rename $dir")
            val refs = copied.map { c ->
                val uri = FileProvider.getUriForFile(ctx, authority(ctx), File(File(done, c.index.toString()), c.file))
                FileRef(uri, c.name, c.mime, c.size, c.sha256)
            }
            finished = true
            return refs
        }

        override fun close() {
            if (!finished) {
                dir.deleteRecursively()
                File(root(ctx), share.toString()).deleteRecursively()
            }
            synchronized(importing) { importing.remove(share) }
        }
    }

    /** Start copying a share. Close it once [ClipboardBridge.shared] holds its files. */
    fun begin(ctx: Context): Import {
        synchronized(importing) {
            var n = Clock.timeOfDay()
            // Past every share there is, so the newest has the largest number even after the clock
            // was set back.
            for (d in root(ctx).list().orEmpty()) shareOf(d)?.let { n = Math.max(n, it + 1) }
            for (i in importing) n = Math.max(n, i + 1)
            importing.add(n)
            return Import(ctx.applicationContext, n)
        }
    }

    /**
     * Delete every share nothing uses any longer.
     *
     * A share moves from being copied, to waiting in [ClipboardBridge.shared], to being the
     * current clip, and the three are asked in that order, after the folders are listed. So a share
     * that moves on in between is met at its next place, and one that starts in between is not in
     * the list.
     *
     * @param inUse the files of the current clip and of every open offer and upload, or null when
     *              the current clip is not known, as in a service that has just started. The
     *              clipboard may then still hold the newest share, so that one stays.
     */
    @Synchronized
    fun sweep(ctx: Context, inUse: () -> Collection<Uri>?) {
        val dirs = root(ctx).listFiles() ?: return
        val keep: MutableSet<Long> = synchronized(importing) { HashSet(importing) }
        ClipboardBridge.shared?.let { sh ->
            if (!sh.adopted) for (r in sh.refs) shareOf(ctx, r.uri)?.let { keep.add(it) }
        }
        val used = inUse()
        if (used != null) {
            for (u in used) shareOf(ctx, u)?.let { keep.add(it) }
        } else {
            dirs.filter { !it.name.startsWith(PARTIAL) }.mapNotNull { shareOf(it.name) }.maxOrNull()?.let { keep.add(it) }
        }
        var removed = 0
        for (d in dirs) {
            val share = shareOf(d.name)
            if (share != null && share in keep) continue
            if (d.deleteRecursively()) removed++
            else Logger.i("share: cannot delete " + d)
        }
        if (removed > 0) Logger.i("share: removed the copies of $removed earlier share(s)")
    }

    /** Is this one of our copies, and no longer there? The system, or the user, may clear the cache. */
    fun isGone(ctx: Context, uri: Uri): Boolean {
        if (shareOf(ctx, uri) == null) return false
        val path = uri.pathSegments
        if (path[0] != PATH_NAME) return false
        return !File(root(ctx), path.drop(1).joinToString("/")).isFile
    }

    /**
     * The name a copy has on disk, which is what an app pasting it sees: the shared name made safe
     * to use as one, short enough for the file system, and with an extension, since the provider
     * tells the type by that alone.
     */
    private fun diskName(name: String, mime: String): String {
        var n = File(name).name
        if (n.isEmpty() || n == "." || n == "..") n = "clip"
        if (!n.contains(".")) MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { n = "$n.$it" }
        val dot = n.lastIndexOf('.')
        val ext = if (dot > 0 && n.length - dot <= 16) n.substring(dot) else ""
        var base = n.substring(0, n.length - ext.length)
        while ((base + ext).toByteArray(StandardCharsets.UTF_8).size > MAX_NAME_BYTES) {
            base = base.dropLast(1)
            if (base.last().isHighSurrogate()) base = base.dropLast(1)
        }
        return base + ext
    }
}
