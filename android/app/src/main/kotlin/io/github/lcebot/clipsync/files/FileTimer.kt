package io.github.lcebot.clipsync.files

import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Where the delayed work of file transfers runs. **Not the main looper.**
 *
 * The step timeout and the busy retry of `RelayWaits` and the debounced re-ask of `Fetches` all end in
 * a socket write, and a socket write on the main thread throws NetworkOnMainThreadException. A relay
 * that had to retry or fall back at all would otherwise fail silently right when the fallback path is
 * what it needs most.
 *
 * One thread for all of them, because they are short and rare: a relay that had to fall back, a stream
 * that ended with the file incomplete.
 */
internal class FileTimer {
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        val t = Thread(r, "clipsync-files")
        t.isDaemon = true
        t
    }

    /**
     * Run `work` after `delayMs`.
     *
     * @return false when the timer is gone (the service is being destroyed), so a caller that keeps
     *         a "one timer armed for this file" flag can drop it again instead of leaving a flag
     *         behind that nothing will ever clear.
     */
    internal fun schedule(delayMs: Long, work: () -> Unit): Boolean {
        try {
            worker.schedule(Runnable(work), delayMs, TimeUnit.MILLISECONDS)
            return true
        } catch (e: RejectedExecutionException) {
            return false       // shutdown() ran, so there is no one left to do it for
        }
    }

    internal fun shutdown() {
        worker.shutdownNow()
    }
}
