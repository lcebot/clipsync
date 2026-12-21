package io.github.lcebot.clipsync

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.util.Random

/**
 * Serves the made-up files of [TestShareActivity] the way a sharing app's provider does, with a
 * name and a size, since the share sheet sizes what it is given before it copies anything.
 */
class TestFilesProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = fileOf(uri)
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            addRow(arrayOf<Any>(f.name, f.length()))
        }
    }

    override fun getType(uri: Uri) = "application/octet-stream"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(fileOf(uri), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    private fun fileOf(uri: Uri): File {
        val name = uri.lastPathSegment ?: throw FileNotFoundException(uri.toString())
        val f = File(dir(context!!), name)
        if (name.contains('/') || !f.isFile) throw FileNotFoundException(uri.toString())
        return f
    }

    companion object {
        private const val AUTHORITY = "io.github.lcebot.clipsync.testhooks"

        private fun dir(ctx: Context) = File(ctx.cacheDir, "testhooks")

        /**
         * One file per size in [spec], each different from every file made before, so that no
         * device takes a new copy for one it has already seen.
         */
        fun make(ctx: Context, spec: String): List<Uri> {
            val d = dir(ctx)
            d.deleteRecursively()
            d.mkdirs()
            val rnd = Random()
            val block = ByteArray(1 shl 20).also { rnd.nextBytes(it) }
            val stamp = System.currentTimeMillis().toString(36)
            return spec.split(',').map { it.trim() }.filter { it.isNotEmpty() }.mapIndexed { i, s ->
                val f = File(d, "$s-$stamp-${i + 1}.bin")
                var left = TestHooks.bytes(s)
                f.outputStream().buffered().use { out ->
                    val head = ByteArray(16).also { rnd.nextBytes(it) }
                    val first = Math.min(left, head.size.toLong()).toInt()
                    out.write(head, 0, first)
                    left -= first
                    while (left > 0) {
                        val n = Math.min(left, block.size.toLong()).toInt()
                        out.write(block, 0, n)
                        left -= n
                    }
                }
                Uri.parse("content://$AUTHORITY/${f.name}")
            }
        }
    }
}
