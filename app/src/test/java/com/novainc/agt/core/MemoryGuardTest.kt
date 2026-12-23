package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun statLineCarriesParentAndResidentBytes() {
        val fields = mutableListOf("S", "42")
        repeat(19) { fields.add("0") }
        fields.add("250")
        val entry = MemoryGuard.parseStat(
            99L,
            "99 (cloud flared) " + fields.joinToString(" ")
        )
        assertEquals(42L, entry?.ppid)
        assertEquals(250L * 4096L, entry?.rssBytes)
        assertEquals("cloud flared", entry?.comm)
        assertNull(MemoryGuard.parseStat(99L, "garbage"))
        assertNull(MemoryGuard.parseStat(0L, "0 (x) S 1"))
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
    fun suChoiceFindsRamdiskHomeAndFallsBackToBareName() {
        assertEquals(
            "/debug_ramdisk/su",
            MemoryGuard.chooseSu { it == "/debug_ramdisk/su" }
        )
        assertEquals(
            "/system/bin/su",
            MemoryGuard.chooseSu {
                it == "/system/bin/su" ||
                    it == "/debug_ramdisk/su"
            }
        )
        assertEquals("su", MemoryGuard.chooseSu { false })
    }

    @Test
    fun criticalExpansionPinsDesktopChildrenNotBrowser() {
        val procs = listOf(
            MemoryGuard.ProcEntry(10, 1, 1, "bash"),
            MemoryGuard.ProcEntry(11, 10, 1, "Xvfb"),
            MemoryGuard.ProcEntry(12, 10, 1, "x11vnc"),
            MemoryGuard.ProcEntry(13, 10, 1, "agt-browser"),
            MemoryGuard.ProcEntry(14, 13, 1, "helper"),
            MemoryGuard.ProcEntry(20, 1, 1, "cloudflared")
        )
        val expanded = MemoryGuard.expandCriticalPids(
            listOf(10, 20), procs
        )
        assertEquals(setOf(10L, 11L, 12L, 20L), expanded.toSet())
    }

    @Test
    fun allPinnedNeedsEveryPidAtPinScore() {
        val scores = mapOf(10L to -1000, 11L to 200)
        assertTrue(
            MemoryGuard.allPinned(listOf(10)) { scores[it] }
        )
        assertEquals(
            false,
            MemoryGuard.allPinned(listOf(10, 11)) { scores[it] }
        )
        assertEquals(
            false,
            MemoryGuard.allPinned(listOf(10, 99)) { scores[it] }
        )
        assertEquals(
            false, MemoryGuard.allPinned(emptyList()) { -1000 }
        )
    }

    @Test
    fun pinCommandWritesScoreForEachPidOnce() {
        val cmd = MemoryGuard.pinCommand(listOf(10, 10, 11, 0))
        assertTrue(cmd.contains("/proc/10/oom_score_adj"))
        assertTrue(cmd.contains("/proc/11/oom_score_adj"))
        assertEquals(2, cmd.split("oom_score_adj").size - 1)
    }
}
