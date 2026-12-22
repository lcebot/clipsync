package io.github.lcebot.clipsync.files

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.lcebot.clipsync.base.FileRef
import io.github.lcebot.clipsync.base.Wire

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Random access to the chunks of a file we are sending. One per worker thread.
 *
 * Reads by position when the provider gives us a seekable descriptor, and by skipping through a stream
 * otherwise.
 */
class ChunkSource(ctx: Context, ref: FileRef) : AutoCloseable {
    private val ctx: Context
    private val uri: Uri
    private val size: Long
    private var pfd: ParcelFileDescriptor? = null
    private var ch: FileChannel? = null
    private var seq: InputStream? = null   // fallback: sequential stream
    private var seqPos = 0L

    init {
        this.ctx = ctx
        this.uri = ref.uri
        this.size = ref.size
        try {
            val p = if (ContentResolver.SCHEME_FILE == uri.scheme)
                ParcelFileDescriptor.open(
                    File(uri.path ?: throw NullPointerException("uri has no path")),
                    ParcelFileDescriptor.MODE_READ_ONLY,
                )
            else ctx.contentResolver.openFileDescriptor(uri, "r")
            if (p != null && seekable(p)) {
                pfd = p
                ch = FileInputStream(p.fileDescriptor).channel
            } else p?.close()
        } catch (ignored: Exception) {
            // No descriptor to be had: read() opens the stream, and reports it if that fails too.
        }
    }

    /**
     * Whether chunks can be read by position. A provider that serves a pipe hands over a perfectly
     * good descriptor, and only the first positional read would fail on it.
     */
    private fun seekable(p: ParcelFileDescriptor): Boolean {
        return try {
            Os.lseek(p.fileDescriptor, 0, OsConstants.SEEK_CUR)
            true
        } catch (e: ErrnoException) {
            false
        }
    }

    /** Reads chunk `idx` into `buf`; returns its length. */
    @Throws(IOException::class)
    fun read(idx: Int, buf: ByteArray): Int {
        val pos = idx.toLong() * Wire.CHUNK
        val want = Math.min(Wire.CHUNK.toLong(), size - pos).toInt()
        val c = ch
        if (c != null) {
            val bb = ByteBuffer.wrap(buf, 0, want)
            while (bb.hasRemaining()) {
                if (c.read(bb, pos + bb.position()) < 0) throw IOException("short read at chunk $idx")
            }
            return want
        }
        // The sequential stream is only trusted while its position is known. Any failure below,
        // opening included, drops it, so the next read reopens from the start instead of reading
        // a closed stream or one that stopped at an unknown offset.
        try {
            val cur = seq
            val s: InputStream = if (cur == null || seqPos > pos) {
                seq = null
                seqPos = 0
                cur?.close()
                val opened = ProviderFiles.open(ctx, uri)
                seq = opened
                opened
            } else cur
            while (seqPos < pos) {
                var k = s.skip(pos - seqPos)
                if (k <= 0) { if (s.read() < 0) throw IOException("short read"); k = 1 }
                seqPos += k
            }
            var got = 0
            while (got < want) {
                val n = s.read(buf, got, want - got)
                if (n < 0) throw IOException("short read at chunk $idx")
                got += n
            }
            seqPos += got
            return want
        } catch (e: Exception) {
            val broken = seq
            seq = null
            seqPos = 0
            try {
                broken?.close()
            } catch (ignored: IOException) {
            }
            throw e
        }
    }

    override fun close() {
        try { ch?.close() } catch (ignored: Exception) {}
        try { pfd?.close() } catch (ignored: Exception) {}
        try { seq?.close() } catch (ignored: Exception) {}
    }
}
