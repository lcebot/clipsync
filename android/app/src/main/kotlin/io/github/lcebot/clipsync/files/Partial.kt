package io.github.lcebot.clipsync.files

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import io.github.lcebot.clipsync.base.Hex
import io.github.lcebot.clipsync.base.Wire

import org.json.JSONArray
import org.json.JSONObject

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.BitSet

/**
 * An inbound file being assembled from CHUNKs.  Backed by a pending MediaStore row (written
 * positionally through its file descriptor) and a map file listing the chunks received, so
 * the transfer survives a lost connection, an ABORT or a process restart.
 *
 * The row is under `Download/ClipSync` or the folder the user chose, because clipboard content is
 * transient and must not litter Pictures/, and the map is in files/partial/. [FileCache] clears away the
 * ones nobody resumes.
 */
class Partial private constructor(
    private val ctx: Context,
    private val uri: Uri,
    val name: String,
    val mime: String,
    val size: Long,
    sha: String,
    private val map: File,
) {
    val sha256: String = sha
    val n: Int = Wire.chunks(size)
    private val have: BitSet = BitSet(n)
    private var pfd: ParcelFileDescriptor? = null
    private var ch: FileChannel? = null
    private var unsaved = 0
    /**
     * Chunks a [write] is putting on disk outside the monitor, so a second writer of the same
     * chunk waits for the first instead of writing it again beside it.
     */
    private val writing: BitSet = BitSet(n)
    /**
     * Writers between claiming their chunk and finishing with it, map included: the channel is
     * closed, and the map deleted, only once this is back to zero.
     */
    private var inFlight = 0
    /** The newest map snapshot taken, under the monitor; see [writeMap]. */
    private var mapGen = 0L
    /** Held while the map file is written, which happens outside the monitor. Guards [savedGen]. */
    private val mapLock = Any()
    /** The newest snapshot on disk, so an older one finishing late cannot replace it. */
    private var savedGen = 0L
    private var finalized = false
    /**
     * [finalizeFile] is hashing the file outside the monitor. Every chunk is in by then and the
     * channel is closed, so nothing a reader looks at changes; the flag only keeps a second
     * finalizer and [keep] from acting on a file whose verdict is still out.
     */
    private var finalizing = false
    /** See [claimFirstChunk]. */
    private var firstChunkClaimed = false

    companion object {
        private fun mapFile(ctx: Context, sha: String): File {
            val dir = File(ctx.filesDir, "partial")
            dir.mkdirs()
            return File(dir, "$sha.json")
        }

        /** Where a map is written before it takes the place of the last one. A killed process leaves it. */
        private fun unfinished(map: File) = File(map.path + ".tmp")

        private fun dropMap(map: File) {
            map.delete()
            unfinished(map).delete()
        }

        /** Resume an earlier transfer of this hash if its map and MediaStore row still exist. */
        fun resume(ctx: Context, sha: String): Partial? {
            val map = mapFile(ctx, sha)
            if (!map.exists()) return null
            return try {
                FileInputStream(map).use { inp ->
                    val o = JSONObject(String(inp.readAllBytes(), StandardCharsets.UTF_8))
                    val p = Partial(
                        ctx, Uri.parse(o.getString("uri")), o.getString("name"), o.getString("mime"),
                        o.getLong("size"), sha, map,
                    )
                    val a = o.optJSONArray("have")
                    if (a != null) for (i in 0 until a.length()) p.have.set(a.getInt(i))
                    p.openChannel()                                    // throws if the row is gone
                    p
                }
            } catch (e: Exception) {
                dropMap(map)
                null
            }
        }

        /**
         * Start a new transfer: create the pending row under `relativePath` ("Download/ClipSync",
         * "Documents/…") and pre-size it. The generic Files collection accepts any MIME type there.
         *
         * A step that fails, on a full disk most often, takes the row with it: the caller gets no
         * Partial to discard, and each retry would leave another hidden pending entry.
         */
        @Throws(Exception::class)
        fun create(
            ctx: Context, relativePath: String, name: String, mime: String, size: Long, sha: String,
        ): Partial {
            val v = ContentValues()
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime)
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            v.put(MediaStore.MediaColumns.IS_PENDING, 1)
            val coll = if (relativePath.startsWith("Download"))
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = ctx.contentResolver.insert(coll, v) ?: throw IOException("MediaStore insert failed")
            val p = Partial(ctx, uri, name, mime, size, sha, mapFile(ctx, sha))
            try {
                p.openChannel()
                val c = checkNotNull(p.ch) { "channel not open" }
                if (size > 0 && c.size() < size) c.write(ByteBuffer.wrap(ByteArray(1)), size - 1)   // pre-size
                p.saveMap()
            } catch (e: Exception) {
                p.discard()
                throw e
            }
            return p
        }
    }

    @Throws(IOException::class)
    private fun openChannel() {
        if (ch != null) return
        val p = ctx.contentResolver.openFileDescriptor(uri, "rw")
        pfd = p
        if (p == null) throw IOException("cannot open $uri")
        ch = FileOutputStream(p.fileDescriptor).channel
    }

    @Synchronized
    fun missing(): MutableList<IntArray> {
        val out = ArrayList<IntArray>()
        var i = have.nextClearBit(0)
        while (i < n) {
            var j = have.nextSetBit(i)
            if (j < 0 || j > n) j = n
            out.add(intArrayOf(i, j))
            i = have.nextClearBit(j)
        }
        return out
    }

    @Synchronized
    fun haveCount(): Int = have.cardinality()

    @Synchronized
    fun complete(): Boolean = have.cardinality() == n

    /**
     * "Nothing has come yet, and I am the one who gets to say so": asked by whoever is about to
     * write a chunk of this transfer, and answered true to exactly one caller.
     *
     * It exists because looking and then calling [write] is *two*
     * operations: several streams carry one file, they all reach the first write at once, and
     * every one of them can see that nothing has come before any of them has written. Whoever it is
     * answered true then sends the relay's early OFFER, so "two threads both saw nothing" means one
     * waiter gets N identical OFFERs for one file. Folding the test and the flag into one
     * method on the monitor that `write` keeps its bookkeeping under makes that unrepresentable.
     *
     * Both the push and pull paths call this one method, the pull side from [Transfer]'s
     * chunk callback, so the guard is enforced identically regardless of which direction the
     * file is moving. Python's `Partial.claim_first_chunk` is the same method for the same
     * reason.
     *
     * Cleared by [keep], and asked of this transfer and not of the file: one that is resumed has chunks
     * from before, and the waiters of a device that relays it would otherwise hear nothing until the last
     * one is in, by when they have gone back to the origin.
     */
    @Synchronized
    fun claimFirstChunk(): Boolean {
        if (firstChunkClaimed) return false
        firstChunkClaimed = true
        return true
    }

    /**
     * Store chunk `idx`.
     *
     * The disk write runs outside the monitor, which [hasChunk], [claimFirstChunk] and the
     * relay's readers all need: chunks occupy disjoint ranges, so parallel streams of one file
     * can write at once, and only the bookkeeping on either side of the write is serialised.
     * [writing] keeps two writers off one chunk and [inFlight] keeps the channel open under
     * every writer.
     */
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    @Throws(IOException::class)
    fun write(idx: Int, data: ByteArray, off: Int, len: Int) {
        val c: FileChannel = synchronized(this) {
            if (idx < 0 || idx >= n) throw IOException("chunk $idx out of range")
            val expect: Long = if (idx < n - 1) Wire.CHUNK.toLong() else size - idx.toLong() * Wire.CHUNK
            if (len.toLong() != expect) throw IOException("chunk $idx: $len bytes, expected $expect")
            try {
                while (writing.get(idx)) (this as java.lang.Object).wait()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.io.InterruptedIOException("chunk $idx")
            }
            if (have.get(idx)) return
            openChannel()
            val open = checkNotNull(ch) { "channel not open" }
            writing.set(idx)
            inFlight++
            open
        }
        var snapshot: Pair<Long, String>? = null
        try {
            val bb = ByteBuffer.wrap(data, off, len)
            var pos = idx.toLong() * Wire.CHUNK
            while (bb.hasRemaining()) pos += c.write(bb, pos)
            synchronized(this) {
                have.set(idx)
                // Wakes the threads forwarding this file to a LAN peer, which block per chunk
                // until the chunk they owe it has landed here, without making them wait for the
                // map below as well.
                (this as java.lang.Object).notifyAll()
                if (++unsaved >= 8) snapshot = mapSnapshot()
            }
            snapshot?.let { writeMap(it.first, it.second) }
        } finally {
            synchronized(this) {
                writing.clear(idx)
                inFlight--
                // Wakes a writer waiting for this chunk and a close waiting for the writers.
                (this as java.lang.Object).notifyAll()
            }
        }
    }

    /** Whether chunk `idx` has been received. Thread-safe. */
    @Synchronized
    fun hasChunk(idx: Int): Boolean {
        return idx >= 0 && idx < n && have.get(idx)
    }

    /**
     * Read chunk `idx` into `buf`; returns its length.
     *
     * For forwarding a file while it is still arriving: it is being written by another set of
     * threads, but
     * chunks occupy disjoint ranges, so a chunk that [hasChunk] reports as present is safe
     * to read.  Opens a separate read descriptor each call; not the fastest path, but correct
     * without sharing the write channel's fd ownership, and the overhead is negligible next to
     * the 512 KiB chunk on the wire. The read runs outside the monitor, for the same reason
     * [write]'s does: a chunk once present is never written again.
     */
    @Throws(IOException::class)
    fun readChunk(idx: Int, buf: ByteArray): Int {
        if (!hasChunk(idx)) throw IOException("chunk $idx not received yet")
        val pos = idx.toLong() * Wire.CHUNK
        val want = Math.min(Wire.CHUNK.toLong(), size - pos).toInt()
        ctx.contentResolver.openFileDescriptor(uri, "r").use { rpfd ->
            if (rpfd == null) throw IOException("cannot open $uri for reading")
            val rch: FileChannel = FileInputStream(rpfd.fileDescriptor).channel
            val bb = ByteBuffer.wrap(buf, 0, want)
            while (bb.hasRemaining()) {
                if (rch.read(bb, pos + bb.position()) < 0) throw IOException("short read at chunk $idx")
            }
        }
        return want
    }

    /** Write the chunk map now. Under the monitor, or before the Partial is shared. */
    @Throws(IOException::class)
    private fun saveMap() {
        val (gen, s) = mapSnapshot()
        writeMap(gen, s)
    }

    /** The chunk map as it stands, numbered; taken under the monitor, written by [writeMap]. */
    @Throws(IOException::class)
    private fun mapSnapshot(): Pair<Long, String> {
        val a = JSONArray()
        var i = have.nextSetBit(0)
        while (i >= 0) {
            a.put(i)
            i = have.nextSetBit(i + 1)
        }
        val s: String = try {
            JSONObject().put("uri", uri.toString()).put("name", name).put("mime", mime)
                .put("size", size).put("have", a).toString()
        } catch (e: Exception) {
            throw IOException(e)
        }
        unsaved = 0
        return Pair(++mapGen, s)
    }

    /**
     * Put a snapshot on disk. Needs only [mapLock], so a writer can do it after leaving the
     * monitor; snapshots from several writers can then arrive out of order, and one older than
     * what is already on disk is dropped.
     */
    @Throws(IOException::class)
    private fun writeMap(gen: Long, s: String) {
        synchronized(mapLock) {
            if (gen <= savedGen) return
            val tmp = unfinished(map)
            FileOutputStream(tmp).use { out ->
                out.write(s.toByteArray(StandardCharsets.UTF_8))
            }
            if (!tmp.renameTo(map)) throw IOException("cannot save chunk map")
            savedGen = gen
        }
    }

    /**
     * Verify the whole file, publish the row, drop the map. Returns the final URI.
     *
     * The hash runs outside the monitor, because it reads the whole file (seconds per gigabyte
     * on a phone) and the relay's serve threads wait on that monitor for chunks of this very
     * file; they only need `have`, which is full and stays so. The decision to hash and the
     * publish are each taken under the monitor, with [finalizing] marking the window between.
     */
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    @Throws(Exception::class)
    fun finalizeFile(): Uri {
        synchronized(this) {
            try {
                while (finalizing) (this as java.lang.Object).wait()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.io.InterruptedIOException("finalize $name")
            }
            if (finalized) return uri
            // Claimed before closeChannel, whose wait releases the monitor: a second finalizer
            // arriving then waits above instead of hashing the file as well.
            finalizing = true
            closeChannel()
        }
        try {
            val md = MessageDigest.getInstance("SHA-256")
            ctx.contentResolver.openInputStream(uri).use { inp ->
                if (inp == null) throw IOException("cannot re-open $uri")
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val k = inp.read(buf)
                    if (k <= 0) break
                    md.update(buf, 0, k)
                }
            }
            synchronized(this) {
                if (Hex.encode(md.digest()) != sha256) {
                    discard()
                    throw IOException("hash mismatch after reassembly")
                }
                val v = ContentValues()
                v.put(MediaStore.MediaColumns.IS_PENDING, 0)
                ctx.contentResolver.update(uri, v, null, null)
                dropMap(map)
                finalized = true
            }
            return uri
        } finally {
            synchronized(this) {
                finalizing = false
                // Wakes a second finalizer, which then finds the verdict.
                (this as java.lang.Object).notifyAll()
            }
        }
    }

    /** Stop for now; everything stays on disk for a later resume. */
    @Synchronized
    fun keep() {
        closeChannel()                 // first, so the map below has every writer's chunk in it
        // Not while finalizing: the map is about to be dropped, or deleted with the file.
        try { if (!finalized && !finalizing) saveMap() } catch (ignored: IOException) {}
        firstChunkClaimed = false      // a resumed transfer may announce its first chunk again
    }

    @Synchronized
    private fun discard() {
        closeChannel()
        try { ctx.contentResolver.delete(uri, null, null) } catch (ignored: Exception) {}
        dropMap(map)
    }

    /**
     * Under the monitor. Waits out the writers first, so none has the channel closed under it
     * or saves its map after this Partial is finished with. Interrupted, it closes at once, and
     * a writer still at work fails its chunk, which is then asked for again like any other.
     */
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun closeChannel() {
        try {
            while (inFlight > 0) (this as java.lang.Object).wait()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try { ch?.close() } catch (ignored: Exception) {}
        try { pfd?.close() } catch (ignored: Exception) {}
        ch = null
        pfd = null
    }

    override fun toString(): String {
        return name + " " + haveCount() + "/" + n + " chunks"
    }
}
