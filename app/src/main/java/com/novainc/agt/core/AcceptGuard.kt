package com.novainc.agt.core

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared hardening for every plain socket accept loop in
 * the tree: the dashboard, the intake door and the group
 * balancer. Three rules, one place.
 *
 * Accept failure backs off. A listener that throws on
 * accept must never spin tight against the same failure,
 * burning the screen off CPU budget in a hot loop. The
 * wait doubles from a small floor to a bounded cap and
 * resets on the next accepted connection.
 *
 * Connection work is bounded. A fixed pool with a bounded
 * queue carries connections, and work past the bound is
 * refused at once by closing the socket, never by growing
 * threads without limit.
 *
 * A dead accept thread is noticed. Each server checks its
 * accept thread on its supervisor cadence and raises a
 * fresh one on the same listener when the old one died,
 * so a silent accept death cannot leave a port that looks
 * open and answers nothing.
 */
object AcceptGuard {
    const val FIRST_BACKOFF_MS: Long = 50L
    const val MAX_BACKOFF_MS: Long = 5_000L

    /** Wait after the given count of accept failures in a
     * row. Zero failures waits nothing. */
    fun backoffMs(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 0) return 0L
        var wait = FIRST_BACKOFF_MS
        repeat(consecutiveFailures - 1) {
            wait = (wait * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
        return wait.coerceAtMost(MAX_BACKOFF_MS)
    }

    fun sleepBackoff(consecutiveFailures: Int) {
        val wait = backoffMs(consecutiveFailures)
        if (wait <= 0L) return
        try {
            Thread.sleep(wait)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}

/**
 * One bounded connection pool. Submit answers false when
 * the pool and its queue are both full or the pool is shut
 * down, and the caller closes that socket at once: a clean
 * refusal under load, never unbounded threads and never a
 * queue that grows until memory gives out.
 */
class BoundedConnectionPool(
    private val name: String,
    maxThreads: Int,
    queueCapacity: Int
) {
    private val counter = AtomicInteger(0)
    // Core size equals max size on purpose. A pool that
    // queues before it grows starves short requests behind
    // long polls: the queue fills only after every waiting
    // request has already waited too long. A fixed bounded
    // pool starts its threads as work arrives and refuses
    // past the bound, which is the honest shape here.
    private val executor = ThreadPoolExecutor(
        maxThreads.coerceAtLeast(2),
        maxThreads.coerceAtLeast(2),
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(queueCapacity.coerceAtLeast(1)),
        ThreadFactory { runnable ->
            Thread(runnable, name + "-" + counter.incrementAndGet()).apply {
                isDaemon = true
            }
        },
        ThreadPoolExecutor.AbortPolicy()
    )

    fun submit(task: () -> Unit): Boolean {
        return try {
            executor.execute {
                try {
                    task()
                } catch (e: Throwable) {
                    // One connection fault ends that
                    // connection only. The pool and the
                    // accept loop carry on.
                }
            }
            true
        } catch (e: RejectedExecutionException) {
            false
        } catch (e: Exception) {
            false
        }
    }

    fun activeCount(): Int = executor.activeCount
    fun queuedCount(): Int = executor.queue.size

    fun shutdown() {
        try {
            executor.shutdownNow()
        } catch (e: Exception) {
        }
    }
}
