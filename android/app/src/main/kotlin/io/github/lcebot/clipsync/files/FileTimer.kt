package io.github.lcebot.clipsync.files

import io.github.lcebot.clipsync.base.Logger

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Where the work of file transfers runs that no connection's own thread may be held up by, delayed work
 * above all. **Not the main looper.**
 *
 * The step timeout and the busy retry of `RelayWaits` and the debounced re-ask of `Fetches` can end a
 * transfer or start another, and both read and write files, which the main thread must not wait for.
 *
 * One thread for all of them, because they are short and rare: a relay that had to fall back, a stream
 * that ended with the file incomplete. Reading a whole file to check it takes seconds, so that has
 * [verify], with a thread of its own.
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
            worker.schedule(Runnable {
                // The executor would keep it to itself, and a transfer that stops here would leave no trace.
                try { work() } catch (e: Exception) { Logger.w("delayed file work failed", e) }
            }, delayMs, TimeUnit.MILLISECONDS)
            return true
        } catch (e: RejectedExecutionException) {
            return false       // shutdown() ran, so there is no one left to do it for
        }
    }

    /** What [verify] was given and has not finished. */
    private val unverified = AtomicInteger()

    /** Is a file being read, or waiting to be, with something that depends on it? */
    internal fun verifying(): Boolean = unverified.get() > 0

    private val verifier: ExecutorService = Executors.newSingleThreadExecutor { r ->
        val t = Thread(r, "clipsync-verify")
        t.isDaemon = true
        t
    }

    /**
     * Run `work`, which reads a whole file, and whatever depends on the outcome. The thread that reads a
     * link must not do that itself: it would leave every other frame unread meanwhile, the PONG among them
     * that tells a second link to the same peer that this one is alive.
     */
    internal fun verify(work: () -> Unit) {
        unverified.incrementAndGet()
        try {
            verifier.execute {
                try {
                    work()
                } catch (e: Exception) {
                    Logger.i("after checking a file: $e")       // mostly a link that closed meanwhile
                } finally {
                    unverified.decrementAndGet()
                }
            }
        } catch (ignored: RejectedExecutionException) {
            unverified.decrementAndGet()        // shutdown() ran, so there is no one left to do it for
        }
    }

    internal fun shutdown() {
        worker.shutdownNow()
        verifier.shutdownNow()
    }
}
