package io.github.lcebot.clipsync

import android.content.Context
import java.io.File

/**
 * The test build's hooks, set over adb through [TestHooksReceiver]. The release build has a stand-in
 * in src/release whose calls do nothing, so removing the test build takes src/hooks, src/release, the
 * hooks build type and the calls to this object.
 *
 * Its one effect on the sync itself: links to chosen peers count as over the internet although they
 * are on one LAN, which is how several devices on a desk test what only a real internet link would
 * show. Both ends of a link have to be told, as each judges the link for itself.
 */
internal object TestHooks {
    @Volatile private var internet: Set<String> = emptySet()

    fun init(ctx: Context) {
        internet = try { parse(file(ctx).readText()) } catch (e: Exception) { emptySet() }
        if (internet.isNotEmpty()) Logger.i("test hooks: links to ${spec()} count as internet")
    }

    /**
     * Whether the link to this peer counts as over the internet. Matched on the device name, since the
     * node id changes with every process, or on the start of the id.
     */
    fun internet(peerId: String?, name: String?): Boolean {
        val s = internet
        if (s.isEmpty()) return false
        if ("all" in s) return true
        return s.any { (name != null && name.equals(it, ignoreCase = true)) || (peerId != null && peerId.startsWith(it)) }
    }

    fun setInternet(ctx: Context, spec: String) {
        internet = parse(spec)
        file(ctx).writeText(spec())
        Logger.i("test hooks: links to ${spec().ifEmpty { "nobody" }} count as internet")
    }

    fun spec(): String = internet.joinToString(",")

    /** "180M", "2K", "3G" or a plain count of bytes. */
    fun bytes(s: String): Long {
        val t = s.trim().uppercase()
        val unit = when (t.lastOrNull()) {
            'K' -> 1L shl 10
            'M' -> 1L shl 20
            'G' -> 1L shl 30
            else -> 1L
        }
        val n = if (unit == 1L) t else t.dropLast(1)
        return (n.toDouble() * unit).toLong()
    }

    private fun parse(spec: String): Set<String> =
            spec.split(',').map { it.trim() }.filter { it.isNotEmpty() && it != "none" }.toSet()

    private fun file(ctx: Context) = File(ctx.filesDir, "testhooks.txt")
}
