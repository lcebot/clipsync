package io.github.lcebot.clipsync.files

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import io.github.lcebot.clipsync.base.FileRef
import io.github.lcebot.clipsync.base.Hex
import io.github.lcebot.clipsync.base.Logger

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * What a clipboard URI refers to: its name, size, type and content, asked of the provider it belongs to.
 * Nothing here holds a whole file in memory.
 *
 * A clip item may carry a `content://` URI (image copied from the gallery, a browser, a file manager, a
 * screenshot's "copy"), rarely a `file://` one. The provider is asked for name, size and MIME type through
 * the [OpenableColumns] contract, anything over the limit is refused before reading it, and the rest is
 * hashed in one streaming pass. [ChunkSource] reads it again to send it.
 */
object ProviderFiles {
    /**
     * The name and declared size of a shared URI, without reading it. Size -1 when unknown, as it is for a
     * provider that answers no query.
     */
    fun describe(ctx: Context, uri: Uri): Pair<String, Long> {
        var name: String? = null
        var size = -1L
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                .use { c ->
                    if (c != null && c.moveToFirst()) {
                        val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val si = c.getColumnIndex(OpenableColumns.SIZE)
                        if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                        if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    }
                }
        } catch (ignored: Exception) {
        }
        val n = name
        return Pair(File(if (n.isNullOrEmpty()) (uri.lastPathSegment ?: "") else n).name.ifEmpty { "clip" }, size)
    }

    /** The MIME type to record for a shared file. */
    fun mimeOf(ctx: Context, uri: Uri, name: String): String {
        return mimeFor(try { ctx.contentResolver.getType(uri) } catch (e: Exception) { null }, name)
    }

    /** The file is larger than whoever asked for it can use. */
    class TooLarge internal constructor(name: String, max: Long) : Exception("$name is over $max bytes")

    /**
     * Describe and hash a clip URI. Null (and a log line) if unreadable.
     *
     * @throws TooLarge if it is over `maxBytes`, found from what its provider says or else while reading
     */
    fun stat(ctx: Context, uri: Uri, maxBytes: Long): FileRef? {
        val scheme = uri.scheme ?: ""
        try {
            var name: String
            val size: Long
            var mime: String? = null
            if (ContentResolver.SCHEME_FILE == scheme) {
                val f = File(uri.path ?: "")
                if (!f.isFile) { Logger.i("uri: not a file: $uri"); return null }
                name = f.name
                size = f.length()
            } else if (ContentResolver.SCHEME_CONTENT == scheme) {
                val (n, s) = describe(ctx, uri)
                name = n
                size = s
                mime = ctx.contentResolver.getType(uri)
            } else {
                Logger.i("uri: unsupported scheme $scheme")
                return null
            }
            if (size > maxBytes) throw TooLarge(name, maxBytes)
            if (!name.contains(".") && mime != null) {
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                if (ext != null) name = "$name.$ext"
            }
            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            open(ctx, uri).use { inp ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) throw TooLarge(name, maxBytes)
                    md.update(buf, 0, n)
                }
            }
            return FileRef(uri, name, mimeFor(mime, name), total, Hex.encode(md.digest()))
        } catch (e: TooLarge) {
            throw e
        } catch (e: SecurityException) {
            Logger.i("uri: no permission (" + e.message + "): " + uri)
        } catch (e: Exception) {
            Logger.i("uri: cannot read $uri: $e")
        }
        return null
    }

    /**
     * What tells, without reading it, whether a file in the received files folder has been changed: its
     * size, and the number MediaStore gives every change to it. Null when it cannot be asked.
     */
    fun mark(ctx: Context, uri: Uri): String? {
        return try {
            ctx.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.GENERATION_MODIFIED), null, null, null,
            ).use { c ->
                if (c == null || !c.moveToFirst() || c.isNull(0) || c.isNull(1)) null
                else c.getLong(0).toString() + ":" + c.getLong(1)
            }
        } catch (e: Exception) {
            null
        }
    }

    @Throws(IOException::class)
    fun open(ctx: Context, uri: Uri): InputStream {
        if (ContentResolver.SCHEME_FILE == uri.scheme) {
            return FileInputStream(uri.path ?: throw NullPointerException("uri has no path"))
        }
        val inp = ctx.contentResolver.openInputStream(uri)
        if (inp == null) throw IOException("provider returned no stream for $uri")
        return inp
    }

    private fun mimeFor(declared: String?, name: String): String {
        if (declared != null && !declared.isEmpty() && declared != "*/*") return declared
        val dot = name.lastIndexOf('.')
        if (dot >= 0) {
            val m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).lowercase(Locale.ROOT))
            if (m != null) return m
        }
        return "application/octet-stream"
    }
}
