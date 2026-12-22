package io.github.lcebot.clipsync.network

import android.os.SystemClock
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The frames one link still has to write, in order, on a thread of the link's own.
 *
 * A write to a peer that has gone blocks once the socket's buffer is full, until the socket gives
 * up. With a queue per link, that holds up the link's own frames and nothing else: whoever has
 * something to say to several peers hands it over and goes on. The thread ends by itself after a
 * quiet while, so an idle link costs none.
 *
 * @param failed told of the error when a piece of work throws, on this queue's thread
 */
internal class Outbox(private val failed: (Exception) -> Unit) {
    private companion object {
        /** Longer than the gap between two frames of an exchange, shorter than the heartbeat. */
        private const val IDLE_S = 5L
    }

    private val worker = ThreadPoolExecutor(1, 1, IDLE_S, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
        val t = Thread(r, "clipsync-send")
        t.isDaemon = true
        t
    }.apply { allowCoreThreadTimeOut(true) }

    /** What was handed over and is not done yet, the piece being worked on included. */
    private val waiting = AtomicInteger()

    /** When this queue last got anywhere. It stands still while the device is suspended, as the peer does not. */
    @Volatile
    private var movedAt = 0L

    /**
     * Run `work` after everything handed over before it.
     *
     * @throws IOException once the queue takes nothing more, see [finish] and [drop]
     */
    fun post(work: () -> Unit) {
        // The clock first: the heartbeat may look in between, and would see something waiting since the
        // last frame went out.
        if (isIdle()) progressed()
        waiting.incrementAndGet()
        try {
            worker.execute {
                progressed()
                try {
                    work()
                } catch (e: Exception) {
                    failed(e)
                } finally {
                    progressed()
                    waiting.decrementAndGet()
                }
            }
        } catch (e: RejectedExecutionException) {
            waiting.decrementAndGet()
            throw IOException("the connection is closing", e)
        }
    }

    /** Part of a frame went out. Called for each piece of one, because a large text takes long on a slow link. */
    fun progressed() {
        movedAt = SystemClock.uptimeMillis()
    }

    fun isIdle(): Boolean = waiting.get() == 0

    /** How long there has been something to write without any of it getting out. */
    fun stuckFor(): Long = if (isIdle()) 0 else SystemClock.uptimeMillis() - movedAt

    /** Take nothing more. What is queued still goes out. */
    fun finish() {
        worker.shutdown()
    }

    /** After [finish]: wait until everything is out, for `ms` at most. */
    fun awaitDrained(ms: Long) {
        try {
            worker.awaitTermination(ms, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** Take nothing more and forget what is queued. A write that is blocked ends with its socket. */
    fun drop() {
        worker.shutdown()
        worker.queue.clear()
    }
}
