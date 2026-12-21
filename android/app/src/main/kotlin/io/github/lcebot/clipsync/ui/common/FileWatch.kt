package io.github.lcebot.clipsync.ui.common

import android.os.FileObserver
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.io.File

/**
 * Names of the files in [dir] that either process rewrites, as a flow: the watch starts when
 * collection starts and stops when it stops.
 *
 * The directory is watched rather than a file because every writer renames a temporary file over
 * the old one, so a watch on the file's inode would fire once and then hear nothing. Collect one
 * flow per directory and share it: Android keeps one FileObserver per watched path in a process, so
 * a second observer on the same directory silences the first. The flow's scope holds the observer,
 * because an unreferenced FileObserver is collected and stops delivering without any error.
 */
internal fun dirChanges(dir: File): Flow<String> = callbackFlow {
    val observer = object : FileObserver(dir, FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE) {
        override fun onEvent(event: Int, path: String?) {
            if (path != null) {
                val _ = trySend(path)
            }
        }
    }
    observer.startWatching()
    awaitClose { observer.stopWatching() }
}
