package io.github.lcebot.clipsync.base

import android.app.Application

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/** Writing the files this app keeps its state in, so that a kill or another process never spoils one. */
object AtomicFile {
    /** What [write] hands a caller: the stream to fill, nothing else. */
    fun interface Sink {
        @Throws(Exception::class)
        fun writeTo(out: FileOutputStream)
    }

    /**
     * Replace a file's contents, or leave the old contents untouched. Never anything in between.
     *
     * Used by every file that must not be left half-written if the process dies mid-save:
     * `cache.json`, `status.json`, `trust.json`, `identity.seed`, and `clipsync.conf`, which carries
     * the PSK and is rewritten most often: a truncated key file would leave the service unable to
     * start until the user re-paired every device.
     *
     * It keeps the file whole and nothing more: a file two processes write is written under [locked].
     *
     * The `sync()` is not optional. A rename is atomic with respect to the directory, but
     * it says nothing about whether the new file's *blocks* have reached the disk; without
     * the flush a power loss can leave the rename durable and the contents not, which is the
     * failure the rename is meant to prevent.
     *
     * @param dst the file to replace; the temporary lives beside it, so both are on one filesystem
     *            and the rename cannot degrade into a copy. It is named after the writing process, so
     *            two processes never write into one temporary, and by the process's name rather than
     *            its id, so one left behind by a kill is overwritten by the next write.
     */
    @Throws(IOException::class)
    fun write(dst: File, body: Sink) {
        val tmp = File(dst.path + "." + Application.getProcessName().substringAfter(':', "main") + ".tmp")
        try {
            FileOutputStream(tmp).use { out ->
                body.writeTo(out)
                out.flush()
                out.fd.sync()
            }
        } catch (e: IOException) {
            tmp.delete()
            throw e
        } catch (e: Exception) {
            tmp.delete()
            throw IOException(e)
        }
        if (!tmp.renameTo(dst)) {
            tmp.delete()
            throw IOException("could not replace " + dst.name)
        }
    }

    /** One thread of this process at a time in [locked]: a file lock belongs to the whole process. */
    private val lockMonitor = Any()

    /**
     * Run `body` with every other process, and every other thread here, kept out of its own `locked`
     * call on the same file.
     *
     * For a file both processes write, around the whole of reading it, deciding and replacing it:
     * the settings screen and the sync service each merge their own values into what they read, and
     * without the lock the later of two overlapping writes puts back what the other had just
     * changed. The lock is on a file beside it, because the replace swaps the file itself for another.
     */
    @Throws(IOException::class)
    fun <T> locked(file: File, body: () -> T): T {
        return synchronized(lockMonitor) {
            RandomAccessFile(File(file.path + ".lock"), "rw").use { raf ->
                raf.channel.lock().use { body() }
            }
        }
    }
}
