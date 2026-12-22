package io.github.lcebot.clipsync.base

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.StructStat

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/**
 * The app's log: one file per process, files/clipsync-ui.log for the main process and
 * files/clipsync-sync.log for :sync (the service, the share sheet and the boot receiver), each rotated
 * to `.1` at 256 KB by the process that writes it. The Log page reads both into an in-memory buffer,
 * merged by the time each entry was logged. Nothing goes to logcat.
 *
 * One file per process, so that every file has a single writer: appending and rotating need no lock
 * between processes, and a rotation in one process leaves alone what a reader holds of the other.
 *
 * Lines are collected in memory and appended to the file at most every [FLUSH_MS] ms, on a thread of
 * the logger's own, so a line can be up to that far behind the disk, which is the price of not
 * paying a write per line on whichever thread happened to log. A crash can therefore lose the last
 * fraction of a second; everything older is there.
 * The Xposed hook runs in system_server and is a different process; it keeps using the
 * framework logger (visible in LSPosed's log viewer).
 */
object Logger {
    /** Told, on the logger's writing thread, after this process has written lines to its file. */
    fun interface Listener { fun onWritten() }

    /**
     * Entries kept in memory, oldest dropped first. One entry is one logged message: a message that
     * spans several lines, such as one logged with a throwable and carrying its whole stack trace,
     * is a single entry (see [CONTINUATION]). This is also what bounds the cost of the Log page,
     * which shows one item per entry.
     */
    internal const val MAX_ENTRIES = 512
    /** The size at which a file is rotated, and the most of one process's log a [refresh] reads. */
    private const val MAX_FILE_BYTES = 256L * 1024

    /**
     * The processes that log, by the names their files carry: the main process and :sync, the two
     * AndroidManifest.xml runs the app in.
     */
    private val PROCESSES = arrayOf("ui", "sync")

    /**
     * What every line of an entry after its first begins with in the file, so the buffer can put the
     * entry back together. A tab, because the stack frames printStackTrace writes already begin with
     * one; the first line of an entry begins with its timestamp and never with this.
     */
    private const val CONTINUATION = '\t'

    /**
     * How an entry's time is shown. The files keep it as epoch milliseconds, which sort the same
     * whatever the time zone and across a change of it; the buffer shows them as local time.
     */
    private val TS: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS", Locale.US)

    /**
     * How many evicted entries a reader tolerates before it is told to rebuild instead of append.
     * Without it, a full buffer would evict one entry per new line and every update would be a
     * rebuild, exactly what appending exists to avoid. With it, a reader's view may hold up to
     * MAX_ENTRIES + this many entries between rebuilds.
     */
    private const val REBUILD_SLACK = 64

    /**
     * The class lock: the one monitor behind every block that locks the class as a whole. Covers the
     * in-memory buffer, its counters and how far it has read each process's file.
     */
    private val classLock = Any()

    /** One entry of the buffer: when it was logged, the file it came from, and how it reads. */
    private class Entry(val at: Long, val source: Source, var text: String) {
        val id = ++lastId

        fun line() = Line(id, text)
    }

    /** The last id given to an entry. Under the class lock, and never reset, so an id names one entry only. */
    private var lastId = 0L

    /** One entry as a reader shows it. [id] stays with the entry wherever it moves in the buffer. */
    class Line internal constructor(val id: Long, val text: String)

    /** One process's file, and how far the buffer has read it. */
    private class Source(val file: File) {
        val rotated = File(file.path + ".1")
        /** The inode the buffer is reading, which is how a rotation shows; -1 before the first read. */
        var ino = -1L
        var offset = 0L
        /** When the last entry read was logged, for a first line whose own time cannot be read. */
        var lastAt = 0L
    }

    /** A run of whole lines read from a file, and where the reader got to in that file. */
    private class Chunk(val bytes: ByteArray, val begin: Int, val end: Int, val cut: Boolean, val next: Long)

    private val NOTHING = ByteArray(0)

    /** Oldest first, by when each entry was logged. */
    private val entries = ArrayList<Entry>(MAX_ENTRIES + 1)
    private var sources: List<Source> = emptyList()
    private val listeners: MutableList<Listener> = CopyOnWriteArrayList()
    private var added = 0L          // entries ever pushed; never reset except by a rebuild
    private var evicted = 0L        // entries dropped off the head
    private var epoch = 0           // bumped whenever readers' copies must be thrown away and rebuilt

    /** A reader's place in the buffer. Single-threaded use (the UI thread). */
    class Cursor {
        internal var epoch = -1
        internal var seen = 0L
        internal var evicted = 0L
    }

    /** What a reader must do to catch up: either append these lines, or replace everything. */
    class Tail internal constructor(val replace: Boolean, val lines: List<Line>) {
        fun isEmpty(): Boolean {
            return !replace && lines.isEmpty()
        }
    }

    /**
     * Advances `c` to the present and returns the work needed to match it. Appending is the
     * normal case; a replace is only asked for when the buffer was rebuilt or has dropped more
     * than [REBUILD_SLACK] entries since this reader last rebuilt.
     */
    fun read(c: Cursor): Tail {
        synchronized(classLock) {
            val rebuild = c.epoch != epoch || evicted - c.evicted >= REBUILD_SLACK || c.seen > added
            if (rebuild) {
                c.epoch = epoch
                c.evicted = evicted
                c.seen = added
                return Tail(true, entries.map { it.line() })
            }
            val fresh = added - c.seen
            c.seen = added
            if (fresh <= 0) return Tail(false, emptyList())
            if (fresh >= entries.size) return Tail(true, entries.map { it.line() })
            val skip = entries.size - fresh.toInt()
            return Tail(false, entries.subList(skip, entries.size).map { it.line() })
        }
    }

    /**
     * Idempotent. Names this process's file and the files the buffer reads; nothing is read before
     * the first [refresh], which only the Log page asks for.
     */
    fun init(ctx: Context) {
        synchronized(classLock) {
            if (file != null) return
            val dir = ctx.applicationContext.filesDir
            sources = PROCESSES.map { Source(File(dir, "clipsync-$it.log")) }
            // the main process is named after the package alone, every other one after the package
            // and a suffix following ':'
            val process = Application.getProcessName().substringAfter(':', "ui")
            file = File(dir, "clipsync-$process.log")
        }
    }

    /**
     * Reads what both processes have written since the last call into the buffer; the UI polls
     * this to pick up new lines. Entries enter the buffer only here, this process's own included,
     * so the buffer holds both files merged by time.
     *
     * Only what was appended since the last call is read, so a new line costs one small read and
     * one entry, and readers can then append rather than rebuild. They rebuild only when an entry
     * arrives later than one logged after it in the other process, which a reader would otherwise
     * show out of order. A rotated file is followed to `.1` for whatever the buffer had not read of
     * it yet, so a rotation drops nothing the buffer holds.
     *
     * Returns true when anything changed.
     */
    fun refresh(): Boolean {
        synchronized(classLock) {
            val batches = sources.map { s ->
                val batch = ArrayList<Entry>()
                var rejoined = false
                for (c in readNew(s)) {
                    if (parse(c, s, batch)) rejoined = true
                }
                // The newest entries of both files together are among the newest of each, and the
                // newest are all the buffer keeps.
                if (batch.size > MAX_ENTRIES) batch.subList(0, batch.size - MAX_ENTRIES).clear()
                Pair(batch, rejoined)
            }
            var changed = false
            var reordered = batches.any { it.second }
            // A merge of the two batches, each taken in its file's order, the main process's first
            // where two were logged in the same millisecond.
            val heads = IntArray(batches.size)
            while (true) {
                var pick = -1
                for (k in batches.indices) {
                    val b = batches[k].first
                    if (heads[k] == b.size) continue
                    if (pick < 0 || b[heads[k]].at < batches[pick].first[heads[pick]].at) pick = k
                }
                if (pick < 0) break
                if (insert(batches[pick].first[heads[pick]++])) reordered = true
                changed = true
            }
            if (reordered) epoch++
            return changed || reordered
        }
    }

    /**
     * Caller holds the class lock. Places `e` after every entry logged no later than it and after
     * every entry of its own file, so each file keeps its own order whatever its clock did. Returns
     * true when that is anywhere but the end, which only a rebuild shows readers.
     */
    private fun insert(e: Entry): Boolean {
        var i = entries.size
        while (i > 0 && entries[i - 1].at > e.at && entries[i - 1].source !== e.source) i--
        val atEnd = i == entries.size
        entries.add(i, e)
        added++
        if (entries.size > MAX_ENTRIES) {
            entries.removeAt(0)
            evicted++
        }
        return !atEnd
    }

    /**
     * Caller holds the class lock. Reads what `s`'s process has written since the last call, oldest
     * first, and moves `s` past it: the rest of the file it was reading and, when that file has been
     * rotated since, the rest of it under its `.1` name followed by the new file. At most
     * [MAX_FILE_BYTES] of it, the newest.
     *
     * The rotation shows as a different inode under the name. A file of the same inode that is
     * shorter than where the buffer got to was emptied in place by [clear], and is read again from
     * its start.
     */
    private fun readNew(s: Source): List<Chunk> {
        val chunks = ArrayList<Chunk>(2)
        open(s.file).use { cur ->
            val curStat = cur?.let { stat(it) }
            if (curStat != null && curStat.st_ino == s.ino) {
                if (curStat.st_size < s.offset) s.offset = 0
            } else {
                open(s.rotated).use { old ->
                    val oldStat = old?.let { stat(it) }
                    // the same inode as the current file only when it was rotated between the two
                    // opens, and then it is read once, as the current file
                    if (old != null && oldStat != null && oldStat.st_ino != curStat?.st_ino) {
                        val from = if (oldStat.st_ino == s.ino && oldStat.st_size >= s.offset) s.offset else 0L
                        // the current file is newer, so it has the first claim on the budget
                        val c = readRange(old, from, oldStat.st_size, MAX_FILE_BYTES - (curStat?.st_size ?: 0L))
                        chunks.add(c)
                        s.ino = oldStat.st_ino
                        s.offset = c.next
                    }
                }
                if (curStat == null) return chunks
                s.ino = curStat.st_ino
                s.offset = 0
            }
            val c = readRange(cur, s.offset, curStat.st_size, MAX_FILE_BYTES)
            chunks.add(c)
            s.offset = c.next
        }
        return chunks
    }

    private fun open(f: File): FileInputStream? {
        return try {
            FileInputStream(f)
        } catch (e: IOException) {
            null
        }
    }

    private fun stat(inp: FileInputStream): StructStat? {
        return try {
            Os.fstat(inp.fd)
        } catch (e: ErrnoException) {
            null
        } catch (e: IOException) {
            null
        }
    }

    /**
     * Bytes `from` to `to` of `inp`, or only the last `budget` of them when there are more, whole
     * lines only. The chunk's [Chunk.next] is where the reader goes on from: after the last newline,
     * so a half-written line is read whole next time, or past everything when a cut leaves no
     * newline at all to stop at.
     */
    private fun readRange(inp: FileInputStream, from: Long, to: Long, budget: Long): Chunk {
        val cut = to - from > budget
        val start = if (cut) to - Math.max(budget, 0L) else from
        val buf = ByteArray((to - start).toInt())
        val bb = ByteBuffer.wrap(buf)
        try {
            val ch = inp.channel
            while (bb.hasRemaining()) {
                // emptied by [clear] while being read
                if (ch.read(bb, start + bb.position()) < 0) break
            }
        } catch (e: IOException) {
            return Chunk(NOTHING, 0, 0, false, from)
        }
        var end = bb.position()
        while (end > 0 && buf[end - 1] != '\n'.code.toByte()) end--
        // a cut starts inside a line, so what is whole begins after the first newline
        var begin = 0
        if (cut) {
            while (begin < end && buf[begin] != '\n'.code.toByte()) begin++
            if (begin < end) begin++
        }
        val next = if (cut && end == 0) to else start + end
        return Chunk(buf, begin, end, cut, next)
    }

    /**
     * Caller holds the class lock. Turns the lines of `c` into entries of `s` at the end of `batch`.
     * A continuation line rejoins the entry before it, which can be one the buffer already holds
     * when a read ended inside an entry; returns true then, since only a rebuild shows readers that.
     */
    private fun parse(c: Chunk, s: Source, batch: ArrayList<Entry>): Boolean {
        if (c.begin == c.end) return false
        var rejoined = false
        // the rest of an entry whose first line a cut left behind belongs to nothing that is read
        var orphan = c.cut
        val zone = ZoneId.systemDefault()
        for (line in String(c.bytes, c.begin, c.end - c.begin, StandardCharsets.UTF_8).split('\n')) {
            if (line.isEmpty()) continue
            if (line[0] == CONTINUATION) {
                if (orphan) continue
                val last = batch.lastOrNull() ?: entries.lastOrNull { it.source === s }?.also { rejoined = true }
                if (last != null) last.text += "\n" + line
                continue
            }
            orphan = false
            val sp = line.indexOf(' ')
            val at = if (sp > 0) line.substring(0, sp).toLongOrNull() else null
            if (at == null) {
                batch.add(Entry(s.lastAt, s, line))
                continue
            }
            s.lastAt = at
            batch.add(Entry(at, s, TS.format(Instant.ofEpochMilli(at).atZone(zone)) + line.substring(sp)))
        }
        return rejoined
    }

    fun i(msg: String) { write("I", msg, null) }
    fun w(msg: String) { write("W", msg, null) }
    fun w(msg: String, t: Throwable) { write("W", msg, t) }

    private fun write(level: String, msg: String, t: Throwable?) {
        var text = msg
        if (t != null) {
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            text += "\n" + sw.toString().trim()
        }
        val sb = StringBuilder().append(System.currentTimeMillis()).append(' ').append(level).append(' ')
        // Every line after the first carries the marker, which is what lets the buffer rejoin them.
        for ((i, l) in text.lines().withIndex()) {
            if (i > 0) {
                sb.append('\n')
                if (!l.startsWith(CONTINUATION)) sb.append(CONTINUATION)
            }
            sb.append(l)
        }
        // Only to the file: the buffer reads every entry back from the files in [refresh], where it
        // is placed among the other process's entries by time.
        appendFile(sb.toString())
    }

    // ------------------------------------------------------------------ writing this process's file
    /** Volatile: set under the class lock by [init], read under [PENDING_LOCK] and on the flusher. */
    @Volatile
    private var file: File? = null

    /**
     * Guards [pending], [flushPending], [lastFlushAt] and [flusher], and nothing else, so a thread
     * that logs waits at most for another thread's append to memory and never for the disk.
     *
     * **Lock order is the class lock first, then this one** ([clear] holds both). Nothing under this
     * lock ever asks for the class lock.
     */
    private val PENDING_LOCK = Any()
    /**
     * Entries logged and not yet written, as UTF-8. Written in one append per flush rather than one
     * per line, and on the flusher rather than by the caller: whichever thread happened to log may
     * be the main thread, as it is for the screen-on broadcast.
     */
    private val pending = ByteArrayOutputStream()
    /**
     * How long a line may sit in [pending].
     *
     * Not "never" and not "immediately". Never is wrong because this log's whole purpose is to
     * survive the process, and because the Log page reads every line out of the files, so an
     * unwritten line is a line that never appears there. Immediately is wrong because it is a
     * write per line again. A third of a second is below what anybody notices on a log tail and
     * still batches a burst, such as a reload or a network change, into one write.
     */
    private const val FLUSH_MS = 300L
    private var flusher: ScheduledExecutorService? = null
    /** A flush is already queued; no need for another. */
    private var flushPending = false
    /** By the clock that runs from boot: were the time of day set back, the next flush would wait that long. */
    private var lastFlushAt = 0L
    /** Append-mode stream on [file], opened by the first flush; only the flusher touches it. */
    private var out: FileOutputStream? = null

    private fun appendFile(entry: String) {
        val bytes = entry.toByteArray(StandardCharsets.UTF_8)
        synchronized(PENDING_LOCK) {
            if (file == null) return
            pending.write(bytes, 0, bytes.size)
            pending.write('\n'.code)
            if (flushPending) return
            flushPending = true
            // No delay once the last flush is that long past, so a lone line is on the disk as soon
            // as it would be if it were written here.
            scheduleFlush(FLUSH_MS - (SystemClock.elapsedRealtime() - lastFlushAt))
        }
    }

    /** Caller holds [PENDING_LOCK]. One daemon thread, created on the first flush and kept. */
    private fun scheduleFlush(delayMs: Long) {
        val f: ScheduledExecutorService = flusher
            ?: Executors.newSingleThreadScheduledExecutor(ThreadFactory { r ->
                val t = Thread(r, "clipsync-log-flush")
                t.isDaemon = true
                t
            }).also { flusher = it }
        f.schedule(Runnable { flush() }, Math.max(0L, delayMs), TimeUnit.MILLISECONDS)
    }

    /** On the flusher: gets the pending lines onto the disk, where [refresh] reads them. */
    private fun flush() {
        val bytes = synchronized(PENDING_LOCK) {
            flushPending = false
            lastFlushAt = SystemClock.elapsedRealtime()
            if (pending.size() == 0) return
            pending.toByteArray().also { pending.reset() }
        }
        val f = file ?: return
        append(f, bytes)
        for (l in listeners) l.onWritten()
    }

    /**
     * On the flusher, the one thread that writes this process's file. Rotates the file first if it
     * is full, by renaming it to `.1`: nothing else writes it, and a reader partway through it finds
     * the rest under the new name.
     *
     * Measured rather than counted as lines are written, because [clear] in the other process can
     * empty the file, and a stat per flush is cheap.
     */
    private fun append(f: File, bytes: ByteArray) {
        try {
            if (f.length() > MAX_FILE_BYTES) {
                closeWriter()
                // when the rename fails, the file outgrows its limit until one succeeds, which beats
                // losing lines
                f.renameTo(File(f.path + ".1"))
            }
            val o = out ?: FileOutputStream(f, true).also { out = it }
            o.write(bytes)
        } catch (e: IOException) {
            closeWriter()                  // a broken stream stays broken; reopen on the next flush
        }
    }

    private fun closeWriter() {
        val w = out
        out = null
        if (w == null) return
        try {
            w.close()
        } catch (ignored: IOException) {
        }
    }

    /**
     * Empties the log: the buffer, this process's unwritten lines, and both processes' files.
     *
     * Each file is truncated in place, never deleted, because its writer, in whichever process,
     * holds an append-mode stream on it. Such a stream always writes at the current end, so after a
     * truncation its next line lands at the start of the emptied file, where [refresh] finds it,
     * whereas a deleted file would go on receiving that stream's lines in an inode nothing can open.
     */
    fun clear() {
        synchronized(classLock) {
            entries.clear()
            epoch++                    // readers rebuild rather than try to append onto nothing
            added = 0
            evicted = 0
            synchronized(PENDING_LOCK) {
                pending.reset()        // logged before the clear, so cleared with it
            }
            for (s in sources) {
                try {
                    FileOutputStream(s.file, false).close()      // opening without append truncates
                } catch (e: IOException) {
                    // nothing to clear, or nothing that can be
                }
                s.rotated.delete()
                s.ino = -1
                s.offset = 0
            }
        }
    }

    fun addListener(l: Listener) { listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }
}
