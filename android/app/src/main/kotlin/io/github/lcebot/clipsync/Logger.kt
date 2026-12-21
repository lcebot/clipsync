package io.github.lcebot.clipsync

import android.content.Context

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.io.StringWriter
import java.nio.channels.FileLock
import java.nio.charset.StandardCharsets
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/**
 * App-process log: in-memory ring buffer (shown on the Log page) + files/clipsync.log
 * (survives process death, rotated at 256 KB). Nothing goes to logcat.
 *
 * Lines are collected in memory and appended to the file at most every [FLUSH_MS] ms, so a line can
 * be up to that far behind the disk, which is the price of not paying a write and a lock across
 * processes per line on whichever thread happened to log. A crash can therefore lose the last
 * fraction of a second; everything older is there.
 * The Xposed hook runs in system_server and is a different process; it keeps using the
 * framework logger (visible in LSPosed's log viewer).
 */
object Logger {
    fun interface Listener { fun onLine(line: String) }

    /**
     * Entries kept in memory, oldest dropped first. One entry is one logged message: a message that
     * spans several lines, such as one logged with a throwable and carrying its whole stack trace,
     * is a single entry (see [CONTINUATION]). This is also what bounds the cost of the Log page,
     * which shows one item per entry.
     */
    internal const val MAX_ENTRIES = 512
    private const val MAX_FILE_BYTES = 256L * 1024

    /**
     * What every line of an entry after its first begins with in the file, so the ring can put the
     * entry back together. A tab, because the stack frames printStackTrace writes already begin with
     * one; the first line of an entry begins with its timestamp and never with this.
     */
    private const val CONTINUATION = '\t'

    // DateTimeFormatter is immutable/thread-safe (SimpleDateFormat is not; write() is called from
    // the net, ping, push and UI threads concurrently)
    private val TS: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.US)

    /**
     * How many evicted entries a reader tolerates before it is told to rebuild instead of append.
     * Without it, a full buffer would evict one entry per new line and every update would be a
     * rebuild, exactly what appending exists to avoid. With it, a reader's view may hold up to
     * MAX_ENTRIES + this many entries between rebuilds.
     */
    private const val REBUILD_SLACK = 64

    /**
     * The class lock: the one monitor behind every `synchronized` method of this object and every
     * block that locks the class as a whole. Covers the in-memory ring and its counters.
     */
    private val classLock = Any()

    private val lines = ArrayDeque<String>(MAX_ENTRIES)
    private val listeners: MutableList<Listener> = CopyOnWriteArrayList()
    /** Volatile: set under the class lock by [init], read under [FILE_LOCK]. */
    @Volatile
    private var file: File? = null

    // ------------------------------------------------------------------ the file side
    /**
     * Guards [pending], [out], [lockFile] and the flush schedule; the file side of this class, and
     * nothing else.
     *
     * A second lock rather than reusing the class lock, because they protect different things and
     * one of them touches the disk. Holding the class lock across a flush would block every other
     * thread, including the UI's [read], for the duration of a lock across processes and a write.
     * So the class lock covers only the in-memory ring, and this one covers the file.
     *
     * **Lock order is always class lock first, then this one, then the lock on [lockFile]**
     * ([refresh] and [clear] hold all three). Nothing under this lock ever asks for the class lock.
     */
    private val FILE_LOCK = Any()
    /**
     * Entries logged and not yet written, as UTF-8. Written in one append per flush rather than one
     * per line: an append per log call is a write and a lock across processes on whichever thread
     * happened to log, and on the screen-on broadcast, that is the main thread.
     */
    private val pending = ByteArrayOutputStream()
    /** Append-mode stream on the log, opened by the first flush and held open after it. */
    private var out: FileOutputStream? = null
    /**
     * clipsync.log.lock: the lock both processes hold around everything that writes, truncates or
     * reads the log, and the log's generation, a counter bumped whenever the log is truncated.
     *
     * A file of its own because the lock is a POSIX record lock, which a process loses as soon as it
     * closes any descriptor of the locked file, and both processes open and close the log itself
     * all the time.
     *
     * The generation is how a reader tells that the file it has read part of was emptied and
     * refilled. While the Log page is not showing, the UI process does not read, and the :sync
     * process may meanwhile rotate the log and write past the offset the reader had reached, so the
     * length alone cannot tell.
     */
    private var lockFile: RandomAccessFile? = null
    /**
     * How long a line may sit in [pending].
     *
     * Not "never" and not "immediately". Never is wrong because this log's whole purpose is to
     * survive the process, and because the UI process reads the :sync process's lines out of this
     * very file, so an unwritten line is a line that never appears on the Log page. Immediately is
     * wrong because it is a write per line again. A third of a second is below what anybody
     * notices on a log tail and still batches a burst, such as a reload or a network change, into one
     * write.
     */
    private const val FLUSH_MS = 300L
    private var flusher: ScheduledExecutorService? = null
    /** A deferred flush is already queued; no need for another. */
    private var flushPending = false
    private var lastFlushAt = 0L

    /**
     * How far into the file the ring has read, in generation [loadedGen]. Every entry comes from
     * the file, so this is exact.
     */
    private var loadedLen = 0L
    /** The log's generation when the ring last read it; -1 before the first read. */
    private var loadedGen = -1
    private var added = 0L          // entries ever pushed; never reset except by a rebuild
    private var evicted = 0L        // entries dropped off the head
    private var epoch = 0           // bumped whenever the buffer is thrown away and rebuilt

    /** A reader's place in the buffer. Single-threaded use (the UI thread). */
    class Cursor {
        internal var epoch = -1
        internal var seen = 0L
        internal var evicted = 0L
    }

    /** What a reader must do to catch up: either append these lines, or replace everything. */
    class Tail internal constructor(val replace: Boolean, val lines: List<String>) {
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
                return Tail(true, ArrayList(lines))
            }
            val fresh = added - c.seen
            c.seen = added
            if (fresh <= 0) return Tail(false, java.util.List.of())
            if (fresh >= lines.size) return Tail(true, ArrayList(lines))
            val out = ArrayList<String>(fresh.toInt())
            val skip = lines.size - fresh.toInt()
            var i = 0
            for (l in lines) {
                if (i++ >= skip) out.add(l)
            }
            return Tail(false, out)
        }
    }

    /** Idempotent; loads the tail of the on-disk log into the buffer the first time. */
    fun init(ctx: Context) {
        synchronized(classLock) {
            if (file != null) return
            file = File(ctx.applicationContext.filesDir, "clipsync.log")
            load()
        }
    }

    /**
     * The service writes the log from its own process (":sync") and the UI from its own, both
     * appending to one file; the UI polls this to pick up new lines. Entries enter the ring only
     * here, so the ring holds the file's entries in the file's order, this process's own included,
     * which is why they are written first. Only the bytes appended since the last call are read, so
     * a new line costs one small read and one entry, so readers can then append rather than
     * rebuild. A log that was truncated, by rotation or by [clear] in either process, is the one
     * case that reloads wholesale.
     *
     * Returns true when anything was added.
     */
    fun refresh(): Boolean {
        synchronized(classLock) {
            return load()
        }
    }

    /** Caller holds the class lock. The body of [refresh], and of [init]'s first read. */
    private fun load(): Boolean {
        val f = file ?: return false
        var rebuild = false
        val buf = acrossProcesses(f) { lf ->
            drain(f, lf)
            val gen = generation(lf)
            val len = f.length()
            if ((gen != null && gen != loadedGen) || len < loadedLen) {
                rebuild = true
                if (gen != null) loadedGen = gen
                loadedLen = 0
            }
            if (len == loadedLen) null else readFrom(f, loadedLen, len)
        }
        if (rebuild) {
            lines.clear()
            epoch++
            added = 0
            evicted = 0
        }
        if (buf == null) return rebuild
        // stop at the last newline: the read is capped, so the tail can be half a line, and that
        // half must be left for the next call
        var end = buf.size
        while (end > 0 && buf[end - 1] != '\n'.code.toByte()) end--
        if (end == 0) return rebuild
        // The rest of an entry readers may already hold, which only a rebuild shows them. Rare,
        // because an entry is written whole, but a capped read can still end inside one.
        if (buf[0] == CONTINUATION.code.toByte() && !lines.isEmpty()) epoch++
        for (l in String(buf, 0, end, StandardCharsets.UTF_8).split("\n")) {
            if (!l.isEmpty()) push(l)
        }
        loadedLen += end
        return true
    }

    /** Bytes `from` up to `len` of the log, at most [MAX_FILE_BYTES] of them; null if unreadable. */
    private fun readFrom(f: File, from: Long, len: Long): ByteArray? {
        val buf = ByteArray(Math.min(len - from, MAX_FILE_BYTES).toInt())
        try {
            FileInputStream(f).use { inp ->
                if (inp.skip(from) != from || inp.read(buf) != buf.size) return null
            }
        } catch (e: IOException) {
            return null
        }
        return buf
    }

    fun i(msg: String) { write("I", msg, null) }
    fun w(msg: String) { write("W", msg, null) }
    fun w(msg: String, t: Throwable) { write("W", msg, t) }

    private fun write(level: String, msg: String, t: Throwable?) {
        var text = msg
        if (t != null) {
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            // trimmed with Java's rule (every character up to U+0020), as String.trim() defines it
            text += "\n" + sw.toString().trim { it <= ' ' }
        }
        val sb = StringBuilder(LocalDateTime.now().format(TS)).append(' ').append(level).append(' ')
        // Every line after the first carries the marker, which is what lets the ring rejoin them.
        for ((i, l) in text.lines().withIndex()) {
            if (i > 0) {
                sb.append('\n')
                if (!l.startsWith(CONTINUATION)) sb.append(CONTINUATION)
            }
            sb.append(l)
        }
        val entry = sb.toString()
        // Only to the file: the ring reads it back from there in [refresh]. Pushing it here as well
        // would place it by this process's clock, out of order with the other process's lines.
        appendFile(entry)
        for (l in listeners) l.onLine(entry)
    }

    /** One line of the file into the ring; a continuation line rejoins the entry before it. */
    private fun push(line: String) {
        if (line.startsWith(CONTINUATION) && !lines.isEmpty()) {
            lines.addLast(lines.pollLast() + "\n" + line)
            return
        }
        if (lines.size >= MAX_ENTRIES) {
            lines.pollFirst()
            evicted++
        }
        lines.addLast(line)
        added++
    }

    private fun appendFile(entry: String) {
        synchronized(FILE_LOCK) {
            if (file == null) return
            val bytes = entry.toByteArray(StandardCharsets.UTF_8)
            pending.write(bytes, 0, bytes.size)
            pending.write('\n'.code)
            val now = System.currentTimeMillis()
            if (now - lastFlushAt >= FLUSH_MS) {
                flushNow()
            } else if (!flushPending) {
                flushPending = true
                scheduleFlush(FLUSH_MS - (now - lastFlushAt))
            }
        }
    }

    /** Gets the pending lines onto the disk, where [refresh] and the other process can read them. */
    private fun flushNow() {
        synchronized(FILE_LOCK) {
            flushPending = false
            lastFlushAt = System.currentTimeMillis()
            val f = file
            if (f == null || pending.size() == 0) return
            acrossProcesses(f) { lf -> drain(f, lf) }
        }
    }

    /** One daemon thread, created on the first deferred flush and shared from then on. */
    private fun scheduleFlush(delayMs: Long) {
        val f: ScheduledExecutorService = flusher
            ?: Executors.newSingleThreadScheduledExecutor(ThreadFactory { r ->
                val t = Thread(r, "clipsync-log-flush")
                t.isDaemon = true
                t
            }).also { flusher = it }
        f.schedule(Runnable { flushNow() }, Math.max(0L, delayMs), TimeUnit.MILLISECONDS)
    }

    /**
     * Runs [block] holding [FILE_LOCK] and the lock on [lockFile], handing it the lock file, or
     * null when that lock could not be had. The log is then still written, only unprotected from
     * the other process, which beats losing it.
     */
    private inline fun <T> acrossProcesses(f: File, block: (RandomAccessFile?) -> T): T {
        synchronized(FILE_LOCK) {
            val lf = openLockFile(f)
            val held: FileLock? = try {
                lf?.channel?.lock()
            } catch (e: IOException) {
                // an interrupted thread closes the channel as it fails, so start again next time
                closeLockFile()
                null
            }
            try {
                return block(if (held == null) null else lf)
            } finally {
                if (held != null) {
                    try {
                        held.release()
                    } catch (e: IOException) {
                        closeLockFile()        // closing the file is what releases it then
                    }
                }
            }
        }
    }

    /** Caller holds [FILE_LOCK]. */
    private fun openLockFile(f: File): RandomAccessFile? {
        lockFile?.let { return it }
        return try {
            RandomAccessFile(File(f.path + ".lock"), "rw").also { lockFile = it }
        } catch (e: IOException) {
            null
        }
    }

    /** Caller holds [FILE_LOCK]. */
    private fun closeLockFile() {
        val r = lockFile
        lockFile = null
        try {
            r?.close()
        } catch (ignored: IOException) {
        }
    }

    /**
     * Caller holds the lock on `lf`. The log's generation, or null when it cannot be read, which
     * every caller takes as unchanged.
     */
    private fun generation(lf: RandomAccessFile?): Int? {
        if (lf == null) return null
        return try {
            if (lf.length() < 4) {
                0
            } else {
                lf.seek(0)
                lf.readInt()
            }
        } catch (e: IOException) {
            closeLockFile()
            null
        }
    }

    /**
     * Caller holds the lock on `lf`. Empties the log in place and returns its new generation, or
     * null when the generation could not be bumped.
     *
     * In place, never by deleting or renaming, because the other process holds its own append-mode
     * stream on the log. A deleted log goes on receiving that stream's lines in an inode nothing can
     * open, and a renamed one goes on receiving them under its new name, so either way the other
     * process's lines stay off the Log page until it reopens. An append-mode stream always writes at
     * the current end, so after a truncation its next line lands at the start of the emptied file,
     * where [refresh] finds it.
     */
    @Throws(IOException::class)
    private fun truncate(f: File, lf: RandomAccessFile?): Int? {
        FileOutputStream(f, false).use {
            // opening without append is the truncation
        }
        if (lf == null) return null
        val gen = generation(lf) ?: return null
        return try {
            lf.seek(0)
            lf.writeInt(gen + 1)
            gen + 1
        } catch (e: IOException) {
            closeLockFile()
            null
        }
    }

    /**
     * Caller holds the lock on `lf`, or could not get it. Writes [pending] in one append, first
     * rotating the log if it is full: copied to `.1`, then [truncate]d.
     *
     * Measured here, under the lock, rather than counted as lines are written, because the other
     * process appends to and rotates the same file, and a stat per flush is cheap.
     */
    private fun drain(f: File, lf: RandomAccessFile?) {
        if (pending.size() == 0) return
        try {
            if (f.length() > MAX_FILE_BYTES) {
                try {
                    java.nio.file.Files.copy(f.toPath(), File(f.path + ".1").toPath(),
                            StandardCopyOption.REPLACE_EXISTING)
                    truncate(f, lf)
                } catch (e: IOException) {
                    // the log outgrows its limit until a rotation succeeds, which beats losing lines
                }
            }
            val o = out ?: FileOutputStream(f, true).also { out = it }
            pending.writeTo(o)
        } catch (e: IOException) {
            closeWriter()                  // a broken stream stays broken; reopen on the next flush
        } finally {
            pending.reset()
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

    fun clear() {
        synchronized(classLock) {
            lines.clear()
            epoch++                    // readers rebuild rather than try to append onto nothing
            added = 0
            evicted = 0
            val f = file ?: return
            acrossProcesses(f) { lf ->
                pending.reset()        // logged before the clear, so cleared with it
                try {
                    truncate(f, lf)?.let { loadedGen = it }
                } catch (e: IOException) {
                    // nothing to clear, or nothing that can be: the next write reopens it
                }
                File(f.path + ".1").delete()
            }
            loadedLen = 0
        }
    }

    fun addListener(l: Listener) { listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }
}
