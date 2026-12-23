package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResidualCountersTest {
    @Test
    fun countersBoundKeysAndKeepTotals() {
        ResidualCounters.reset()
        ResidualCounters.record(
            "loop.watchdog", durationMs = 12L, bytes = 30L
        )
        ResidualCounters.record(
            "loop.watchdog", durationMs = 5L, bytes = 2L
        )
        repeat(300) { index ->
            ResidualCounters.record("road." + index)
        }
        val rows = ResidualCounters.snapshot(200)
        assertTrue(rows.size <= 161)
        val watchdog = rows.first { it.name == "loop.watchdog" }
        assertEquals(2L, watchdog.count)
        assertEquals(17L, watchdog.totalMs)
        assertEquals(12L, watchdog.maxMs)
        assertEquals(32L, watchdog.bytes)
        ResidualCounters.reset()
        assertTrue(ResidualCounters.snapshot().isEmpty())
    }
}
