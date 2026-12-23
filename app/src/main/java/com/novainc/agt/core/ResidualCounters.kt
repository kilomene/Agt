package com.novainc.agt.core

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Cheap bounded residual work counters.
 *
 * One atomic add on roads that already woke, no file
 * write, no timer, no thread, and a hard key bound so a
 * hostile path or action name cannot grow memory. The
 * snapshot rides telemetry and Settings Developer
 * Options only. Counts are process lifetime counts.
 */
object ResidualCounters {
    data class Row(
        val name: String,
        val count: Long,
        val totalMs: Long,
        val maxMs: Long,
        val bytes: Long
    )

    private class Counter {
        val count = AtomicLong(0L)
        val totalMs = AtomicLong(0L)
        val maxMs = AtomicLong(0L)
        val bytes = AtomicLong(0L)
    }

    private const val MAX_KEYS = 160
    private val counters = ConcurrentHashMap<String, Counter>()
    private val startedAtMs = System.currentTimeMillis()

    fun startedAtMs(): Long = startedAtMs

    private fun clean(name: String): String {
        val raw = name.trim()
        if (raw.isEmpty()) return "other"
        val out = StringBuilder(minOf(raw.length, 80))
        for (ch in raw) {
            if (out.length >= 80) break
            out.append(
                if (ch.isLetterOrDigit() || ch == '_' || ch == '.' ||
                    ch == '/' || ch == ':' || ch == ' ' || ch == '-'
                ) ch else '_'
            )
        }
        return out.toString().ifEmpty { "other" }
    }

    private fun counter(name: String): Counter {
        val key = clean(name)
        counters[key]?.let { return it }
        if (counters.size >= MAX_KEYS) {
            return counters.getOrPut("other") { Counter() }
        }
        return counters.getOrPut(key) { Counter() }
    }

    fun record(
        name: String,
        count: Long = 1L,
        durationMs: Long = 0L,
        bytes: Long = 0L
    ) {
        val counter = counter(name)
        if (count != 0L) counter.count.addAndGet(count)
        if (durationMs > 0L) {
            counter.totalMs.addAndGet(durationMs)
            var seen = counter.maxMs.get()
            while (durationMs > seen &&
                !counter.maxMs.compareAndSet(seen, durationMs)
            ) {
                seen = counter.maxMs.get()
            }
        }
        if (bytes != 0L) counter.bytes.addAndGet(bytes)
    }

    suspend inline fun <T> timedSuspend(
        name: String,
        block: suspend () -> T
    ): T {
        val started = System.nanoTime()
        try {
            return block()
        } finally {
            record(
                name,
                durationMs = (System.nanoTime() - started) / 1_000_000L
            )
        }
    }

    inline fun <T> timed(name: String, block: () -> T): T {
        val started = System.nanoTime()
        try {
            return block()
        } finally {
            record(
                name,
                durationMs = (System.nanoTime() - started) / 1_000_000L
            )
        }
    }

    fun snapshot(limit: Int = 40): List<Row> =
        counters.entries.map { (name, counter) ->
            Row(
                name = name,
                count = counter.count.get(),
                totalMs = counter.totalMs.get(),
                maxMs = counter.maxMs.get(),
                bytes = counter.bytes.get()
            )
        }.sortedWith(
            compareByDescending<Row> { it.totalMs }
                .thenByDescending { it.count }
                .thenBy { it.name }
        ).take(limit.coerceIn(0, MAX_KEYS))

    fun reset() {
        counters.clear()
    }
}
