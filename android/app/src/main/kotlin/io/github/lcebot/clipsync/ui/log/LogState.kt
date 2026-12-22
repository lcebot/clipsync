package io.github.lcebot.clipsync.ui.log

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.lcebot.clipsync.base.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The log as the screen shows it: the lines, and the reader's place in [Logger]'s buffer.
 *
 * Outlives the Log page, so switching tabs does not rebuild the list from nothing. Main thread only,
 * like the cursor it wraps.
 */
@Stable
class LogState {
    private val cursor = Logger.Cursor()
    val lines = mutableStateListOf<Logger.Line>()

    /** The lines the log held before it was last emptied, for the page to fade out; none while it has any. */
    var emptied by mutableStateOf(emptyList<Logger.Line>())
        private set

    enum class Content { UNREAD, EMPTY, LINES }

    val content: Content
        get() = when {
            lines.isNotEmpty() -> Content.LINES
            pulled -> Content.EMPTY
            else -> Content.UNREAD
        }

    private var pulled by mutableStateOf(false)

    /**
     * Catches up with the buffer: usually an append, a full replace when the buffer has been rebuilt
     * or has dropped more than this reader can bridge.
     *
     * @return whether anything changed
     */
    fun pull(): Boolean {
        pulled = true
        val tail = Logger.read(cursor)
        if (tail.isEmpty()) return false
        val before = lines.toList()
        if (tail.replace) lines.clear()
        lines.addAll(tail.lines)
        emptied = if (lines.isEmpty()) before.ifEmpty { emptied } else emptyList()
        return true
    }

    /** Empties the log files off the main thread, then catches up with the emptied buffer on it. */
    suspend fun clear() {
        withContext(Dispatchers.IO) { Logger.clear() }
        pull()
    }

    fun text(): String = lines.joinToString("\n") { it.text }
}
