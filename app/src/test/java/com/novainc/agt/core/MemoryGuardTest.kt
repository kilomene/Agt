package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryGuardTest {
    @Test
    fun meminfoParsesAvailableAndSwapUsed() {
        val truth = MemoryGuard.parseMeminfo(
            "MemTotal: 3731236 kB\n" +
                "MemAvailable: 1290068 kB\n" +
                "SwapTotal: 4194300 kB\n" +
                "SwapFree: 2095656 kB\n"
        )
        assertEquals(1290068L * 1024L, truth.memAvailableBytes)
        assertEquals(
            (4194300L - 2095656L) * 1024L, truth.swapUsedBytes
        )
    }

    @Test
    fun treeRssCountsBrowserChildren() {
        val procs = listOf(
            MemoryGuard.ProcEntry(10, 1, 5_000_000, "bash"),
            MemoryGuard.ProcEntry(11, 10, 60_000_000, "agt-browser"),
            MemoryGuard.ProcEntry(12, 11, 40_000_000, "agt-browser"),
            MemoryGuard.ProcEntry(20, 1, 9_000_000, "other")
        )
        assertEquals(
            105_000_000L, MemoryGuard.treeRssBytes(10, procs)
        )
        val (count, bytes) = MemoryGuard.browserStats(procs)
        assertEquals(2, count)
        assertEquals(100_000_000L, bytes)
    }

    @Test
    fun pinCommandWritesScoreForEachPidOnce() {
        val cmd = MemoryGuard.pinCommand(listOf(10, 10, 11, 0))
        assertTrue(cmd.contains("/proc/10/oom_score_adj"))
        assertTrue(cmd.contains("/proc/11/oom_score_adj"))
        assertEquals(2, cmd.split("oom_score_adj").size - 1)
    }
}
