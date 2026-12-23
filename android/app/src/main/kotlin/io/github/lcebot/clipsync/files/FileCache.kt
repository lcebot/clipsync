package io.github.lcebot.clipsync.files

import android.content.Context
import android.net.Uri
import io.github.lcebot.clipsync.base.AtomicFile
import io.github.lcebot.clipsync.base.Clock
import io.github.lcebot.clipsync.base.FileRef
import io.github.lcebot.clipsync.base.Logger

import org.json.JSONObject

import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets

/**
 * Maps sha256 to the MediaStore URI of every file this app has stored (received, or re-used).
 * Answers OFFERs with HAVE when the content is already here, and is the ground truth for
 * housekeeping ("last used" is tracked here, since MediaStore dates are not ours to set).
 * Persisted as files/cache.json so it survives process death.
 *
 * The digests are computed when the content passes through and are read back from this file
 * afterwards; nothing is ever re-hashed at start-up, and [intact] and [prune] hash a file only once it
 * has changed. (The Windows side keeps a separate digest index in %TMP% to reach the same position: it
 * owns a folder rather than a set of MediaStore rows, so it cannot assume the folder only changes
 * through it.)
 */
internal class FileCache(ctx: Context, private val timer: FileTimer) {
    companion object {
        private const val FILE = "cache.json"

        /** How long a change of the index waits for others to be written with it. */
        private const val SAVE_MS = 2_000L

        /** How many files [dropped] remembers. More than any clip or list of offers holds. */
        private const val MAX_DROPPED = 1024
    }

    private class Entry {
        lateinit var uri: String
        lateinit var name: String
        lateinit var mime: String
        var size = 0L
        var used = 0L

        /** [ProviderFiles.mark] of the file when its content was last known to match. Null when it had none. */
        var mark: String? = null
    }

    private val ctx: Context = ctx.applicationContext
    private val file: File = File(this.ctx.filesDir, FILE)
    private val entries: MutableMap<String, Entry> = LinkedHashMap()

    /**
     * Files that turned out to be gone or changed, or were pruned, as (digest, URI), the latest last, see
     * [outdated]. The Windows side needs no such list: it knows files by path, and looks at any of them, its own
     * or not, for the price of a stat.
     */
    private val dropped = LinkedHashSet<Pair<String, String>>()

    /** Is the index on its way to the disk, with every change made until then? Under the lock. */
    private var saving = false

    init {
        load()
    }

    /**
     * What this cache is holding, for the startup line: `{bytes, count}`.
     *
     * From the index rather than from the directory, deliberately: the index is what the budget
     * in [prune] is spent against, so this is the number that explains a prune, and a
     * disagreement with the folder's real size is itself worth seeing.
     */
    @Synchronized
    fun usage(): LongArray {
        var bytes = 0L
        for (e in entries.values) bytes += e.size
        return longArrayOf(bytes, entries.size.toLong())
    }

    @Synchronized
    private fun load() {
        if (!file.exists()) return
        try {
            FileInputStream(file).use { inp ->
                val b = inp.readAllBytes()
                val root = JSONObject(String(b, StandardCharsets.UTF_8))
                val it = root.keys()
                while (it.hasNext()) {
                    val sha = it.next()
                    val o = root.getJSONObject(sha)
                    val e = Entry()
                    e.uri = o.getString("uri")
                    e.name = o.optString("name", "clip")
                    e.mime = o.optString("mime", "application/octet-stream")
                    e.size = o.optLong("size", 0)
                    e.used = o.optLong("used", 0)
                    e.mark = o.optString("mark").ifEmpty { null }
                    entries[sha] = e
                }
            }
        } catch (e: Exception) {
            Logger.w("cache: cannot load index: $e")
        }
    }

    /**
     * Writes the index. Never straight onto the live file: this process can be killed at any
     * moment, and a half-written cache.json is an index lost in full, since load() can only start
     * over from empty. [AtomicFile.write] is that rule, shared with the configuration and the
     * status file rather than spelled out here a third time.
     */
    @Synchronized
    private fun store() {
        try {
            val root = JSONObject()
            for (me in entries.entries) {
                val e = me.value
                root.put(
                    me.key,
                    JSONObject().put("uri", e.uri).put("name", e.name)
                        .put("mime", e.mime).put("size", e.size).put("used", e.used)
                        .put("mark", e.mark),
                )
            }
            AtomicFile.write(file) { out -> out.write(root.toString().toByteArray(StandardCharsets.UTF_8)) }
        } catch (e: Exception) {
            Logger.w("cache: cannot save index: $e")
        }
    }

    /**
     * Has the index written [SAVE_MS] from now, with whatever else changes until then. The files of a group
     * arrive one right after the other, and each would rewrite all of it on the network's path. A process
     * killed before that loses what the index says of the last files to arrive, which then stay in the
     * folder until the user removes them.
     */
    @Synchronized
    private fun storeSoon() {
        if (saving) return
        saving = timer.schedule(SAVE_MS, ::save)
        if (!saving) store()        // the service is stopping, and save() may have run already
    }

    /** Writes the index now if a change of it has yet to be written: when it is due, and before the CPU or the service stops. */
    @Synchronized
    fun save() {
        if (!saving) return
        saving = false
        store()
    }

    fun put(sha: String, uri: Uri, name: String, mime: String, size: Long) {
        val e = Entry()
        e.uri = uri.toString()
        e.name = name
        e.mime = mime
        e.size = size
        e.used = Clock.timeOfDay()
        e.mark = ProviderFiles.mark(ctx, uri)       // outside the lock, see get()
        synchronized(this) {
            entries[sha] = e
            storeSoon()
        }
    }

    /**
     * The file filed under that content, under the name it arrived with, which the folder may have changed
     * to keep it apart from an older one. Null when it is not here or cannot be read; marks it as used.
     * Whether it still holds that content is for [intact] to say.
     *
     * It is opened, although a query costs less, because MediaStore can go on listing a file that is gone, for
     * example one deleted by a tool with root access. A peer would be told that the file is here, and the
     * clipboard would name one that nothing can paste.
     */
    private fun get(sha: String): FileRef? {
        val asked = synchronized(this) { entries[sha] } ?: return null
        // Outside the lock, like every call to the provider here: it runs in another process, and each
        // thread that asks about a file would wait for the ones before it.
        val here = readable(Uri.parse(asked.uri))
        synchronized(this) {
            val e = entries[sha] ?: return null
            // The same file may have been stored again in the meantime, and that one is here.
            if (!here && e === asked) {
                drop(sha, e)
                return null
            }
            e.used = Clock.timeOfDay()
            storeSoon()
            return FileRef(Uri.parse(e.uri), e.name, e.mime, e.size, sha)
        }
    }

    /** `e` does not hold `sha` any more. Under the lock. */
    private fun drop(sha: String, e: Entry) {
        if (entries[sha] !== e) return
        entries.remove(sha)
        noteDropped(sha, e)
        storeSoon()
    }

    /** Under the lock. */
    private fun noteDropped(sha: String, e: Entry) {
        dropped.add(Pair(sha, e.uri))
        if (dropped.size > MAX_DROPPED) dropped.remove(dropped.first())
    }

    /** One file is hashed at a time, and the eight streams of a transfer that ask together hash it once. */
    private val hashing = Any()

    /**
     * The file with that content, marked as used, or null when there is none here.
     *
     * The folder is the user's, who may have edited the file since. That is told by its
     * [mark][ProviderFiles.mark], and only a file whose mark has moved is read, because every data connection
     * of a transfer asks this again. One that has changed is dropped, so that it is not read again and the
     * content can be fetched anew. It is the user's file from then on, and [prune] leaves it alone.
     */
    fun intact(sha: String): FileRef? {
        val f = get(sha) ?: return null
        if (unmoved(sha, ProviderFiles.mark(ctx, f.uri))) return f
        synchronized(hashing) {
            val e = synchronized(this) { entries[sha] } ?: return null
            if (e.uri != f.uri.toString()) return get(sha)      // stored again meanwhile, and so just checked
            // Taken before the file is read, so that an edit during the read moves it again.
            val mark = ProviderFiles.mark(ctx, f.uri)
            if (unmoved(sha, mark)) return f
            // No limit: the cache holds only what this device accepted, waived limits included.
            if (ProviderFiles.stat(ctx, f.uri, Long.MAX_VALUE)?.sha256 != sha) {
                Logger.i("cache: " + f.name + " has been changed since it was received, so it is not used for that any more")
                synchronized(this) { drop(sha, e) }
                return null
            }
            synchronized(this) {
                e.mark = mark
                storeSoon()
            }
            return f
        }
    }

    /** Can [intact] answer for `sha` without reading a whole file? */
    fun settled(sha: String): Boolean {
        val e = synchronized(this) { entries[sha] } ?: return true
        return unmoved(sha, ProviderFiles.mark(ctx, Uri.parse(e.uri)))
    }

    /**
     * Is `f` a received file that does not hold its content any more? Asked about a file known from
     * elsewhere, such as the clip it is part of, which cannot tell a received file from one of another app.
     */
    fun outdated(f: FileRef): Boolean {
        val uri = f.uri.toString()
        synchronized(this) {
            if (Pair(f.sha256, uri) in dropped) return true
            if (entries[f.sha256]?.uri != uri) return false
        }
        return intact(f.sha256)?.uri != f.uri
    }

    @Synchronized
    private fun unmoved(sha: String, mark: String?): Boolean = mark != null && mark == entries[sha]?.mark

    private fun readable(u: Uri): Boolean {
        return try {
            ctx.contentResolver.openInputStream(u).use { inp -> inp != null }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Delete files unused for keepHours, then the least recently used until the total is under
     * keepMaxBytes. One that was edited since it arrived is the user's, so it stays, out of the index.
     *
     * @param keep hashes in use, currently being received or served or on the clipboard
     * @param unlessFetching runs what it is given unless the file is being fetched, and keeps a fetch from
     *             starting meanwhile. For the partial files, and asked for each as it is about to go:
     *             reading the files above can take long enough for a transfer to be resumed. Their age
     *             alone does not tell, because a large file arriving slowly has an old chunk map and an
     *             open stream, and deleting its pending row would fail a transfer that is going
     *             perfectly well.
     */
    fun prune(keepHours: Int, keepMaxBytes: Long, keep: Set<String>, unlessFetching: (String, () -> Unit) -> Unit) {
        if (keepHours <= 0 && keepMaxBytes <= 0) return
        // Out of the index before the files go, so that nobody is told of a file about to be deleted.
        // The index is saved after, because a file still listed is tried again if this is cut short, while
        // one that is not listed stays for good.
        val leaving = synchronized(this) { takeExpired(keepHours, keepMaxBytes, keep) }
        var removed = 0
        for ((sha, e) in leaving) {
            if (!asReceived(sha, e)) {
                Logger.i("prune: " + e.name + " is gone or was changed since it was received, left alone")
                continue
            }
            try {
                removed += ctx.contentResolver.delete(Uri.parse(e.uri), null, null)
            } catch (ex: Exception) {
                Logger.i("prune: cannot delete " + e.uri + ": " + ex)
                // Listed again, so that the next prune tries again: a file nobody lists stays for good.
                synchronized(this) {
                    if (entries.putIfAbsent(sha, e) == null) dropped.remove(Pair(sha, e.uri))
                }
            }
        }
        if (leaving.isNotEmpty()) {
            storeSoon()
            Logger.i("prune: removed " + removed + " old file(s) from ClipSync folders")
        }
        prunePartials(keepHours, unlessFetching)
    }

    /** Does the file of `e` still hold `sha`? Read whole unless its mark says so. False when it is gone. */
    private fun asReceived(sha: String, e: Entry): Boolean {
        val uri = Uri.parse(e.uri)
        val mark = ProviderFiles.mark(ctx, uri)
        return (mark != null && mark == e.mark) || ProviderFiles.stat(ctx, uri, Long.MAX_VALUE)?.sha256 == sha
    }

    /** Take what [prune] is to delete out of the index. Under the lock. */
    private fun takeExpired(keepHours: Int, keepMaxBytes: Long, keep: Set<String>): List<Pair<String, Entry>> {
        val rows = entries.entries.map { Pair(it.key, it.value) }.sortedBy { it.second.used }      // LRU first
        var total = rows.sumOf { it.second.size }
        val now = Clock.timeOfDay()
        val out = ArrayList<Pair<String, Entry>>()
        for ((sha, e) in rows) {
            if (sha in keep) continue
            val tooOld = keepHours > 0 && now - e.used > keepHours * 3600_000L
            val tooBig = keepMaxBytes > 0 && total > keepMaxBytes
            if (!(tooOld || tooBig)) continue
            entries.remove(sha)
            noteDropped(sha, e)
            total -= e.size
            out.add(Pair(sha, e))
        }
        return out
    }

    /** Interrupted transfers (the .json chunk maps in files/partial + their pending rows) older than keepHours. */
    private fun prunePartials(keepHours: Int, unlessFetching: (String, () -> Unit) -> Unit) {
        if (keepHours <= 0) return
        val dir = File(ctx.filesDir, "partial")
        val maps = dir.listFiles() ?: return
        val cutoff = Clock.timeOfDay() - keepHours * 3600_000L
        for (m in maps) {
            if (m.lastModified() > cutoff) continue
            if (!m.name.endsWith(".json")) {
                // A map that was never finished. The transfer may have gone on from the one before it, so the
                // file it names can be in the folder by now, and only this one goes.
                m.delete()
                continue
            }
            // The map is named for the hash it belongs to, which is the only handle this class has
            // on "is somebody still using it".
            unlessFetching(m.name.removeSuffix(".json")) {
                try {
                    FileInputStream(m).use { inp ->
                        val o = JSONObject(String(inp.readAllBytes(), StandardCharsets.UTF_8))
                        ctx.contentResolver.delete(Uri.parse(o.getString("uri")), null, null)
                    }
                } catch (ignored: Exception) {
                }
                m.delete()
                Logger.i("prune: dropped stale partial " + m.name)
            }
        }
    }
}
