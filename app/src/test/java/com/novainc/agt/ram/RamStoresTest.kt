package com.novainc.agt.ram

import com.novainc.agt.core.CadencePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RamStoresTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun entry(
        atMs: Long,
        detail: String = "rested",
        loadId: String? = "app"
    ) = ReliefLogEntry(
        atMs = atMs,
        trigger = ReliefTrigger.MANUAL,
        action = ReliefAction.SHED,
        loadId = loadId,
        loadName = "App",
        unusedMs = 3_600_000L,
        detail = detail
    )

    @Test
    fun protectedMarksRoundTripThroughTheFile() {
        val file = File(folder.root, "protected.txt")
        val store = FileProtectedMarkStore(file)
        assertTrue(store.protectedIds().isEmpty())
        store.setProtected("web", true)
        store.setProtected("shell", true)
        val reread = FileProtectedMarkStore(file)
        assertEquals(setOf("web", "shell"), reread.protectedIds())
        assertTrue(reread.isProtected("web"))
        reread.setProtected("web", false)
        assertEquals(setOf("shell"), reread.protectedIds())
        assertFalse(reread.isProtected("web"))
    }

    @Test
    fun protectedFileToleratesCommentsAndBlankLines() {
        val file = File(folder.root, "protected.txt")
        file.writeText("# owner marks\n\nweb\n  shell  \n")
        val store = FileProtectedMarkStore(file)
        assertEquals(setOf("web", "shell"), store.protectedIds())
    }

    @Test
    fun protectedMarksReadFreshWhenTheFileMoves() {
        val file = File(folder.root, "protected.txt")
        file.writeText("web\n")
        val store = FileProtectedMarkStore(file)
        assertEquals(setOf("web"), store.protectedIds())
        // A mark written outside this store instance, by
        // any road, moves the stamp and the next read
        // sees it. The cache never hides a fresh mark.
        file.writeText("web\nshell\n")
        assertEquals(setOf("web", "shell"), store.protectedIds())
        assertTrue(store.isProtected("shell"))
        store.setProtected("shell", false)
        assertEquals(setOf("web"), store.protectedIds())
        file.delete()
        assertTrue(store.protectedIds().isEmpty())
    }

    @Test
    fun protectedStoreRejectsLineBreakingIds() {
        val store = InMemoryProtectedMarkStore()
        try {
            store.setProtected("bad\nid", true)
            fail("expected rejection")
        } catch (expected: IllegalArgumentException) {
            // Named rejection is the point.
        }
        try {
            store.setProtected("   ", true)
            fail("expected rejection")
        } catch (expected: IllegalArgumentException) {
            // Named rejection is the point.
        }
    }

    @Test
    fun logRoundTripsEveryField() {
        val file = File(folder.root, "relief.log")
        val store = FileReliefLogStore(file)
        val summary = ReliefLogEntry(
            atMs = 123L,
            trigger = ReliefTrigger.MEMORY_PRESSURE,
            action = ReliefAction.PASS_SUMMARY,
            detail = "rested 1, failed 0",
            memoryBeforeBytes = 1_000L,
            memoryAfterBytes = 400L,
            measuredDiffBytes = 600L
        )
        store.append(entry(100L))
        store.append(summary)
        val reread = FileReliefLogStore(file).entries()
        assertEquals(2, reread.size)
        assertEquals(entry(100L), reread[0])
        assertEquals(summary, reread[1])
        assertNull(reread[1].loadId)
    }

    @Test
    fun logEscapesTabsNewlinesAndBackslashes() {
        val file = File(folder.root, "relief.log")
        val store = FileReliefLogStore(file)
        val tricky = entry(7L, detail = "a\tb\nc\\d")
        store.append(tricky)
        assertEquals(tricky, FileReliefLogStore(file).entries().first())
    }

    @Test
    fun logIsBoundedToTheNewestEntries() {
        val file = File(folder.root, "relief.log")
        val store = FileReliefLogStore(file, maxEntries = 3)
        for (stamp in 1L..5L) store.append(entry(stamp))
        assertEquals(
            listOf(3L, 4L, 5L), store.entries().map { it.atMs }
        )
        assertEquals(3, file.readLines().size)
    }

    @Test
    fun inMemoryLogIsBoundedToo() {
        val store = InMemoryReliefLogStore(maxEntries = 2)
        store.appendAll(listOf(entry(1L), entry(2L), entry(3L)))
        assertEquals(listOf(2L, 3L), store.entries().map { it.atMs })
        store.clear()
        assertTrue(store.entries().isEmpty())
    }

    @Test
    fun corruptLogLinesAreSkippedNotFatal() {
        val file = File(folder.root, "relief.log")
        val store = FileReliefLogStore(file)
        store.append(entry(1L))
        file.appendText("garbage line with no fields\n")
        file.appendText("2\tNOPE\tSHED\t\t\t\t\t\t\t\n")
        store.append(entry(3L))
        assertEquals(listOf(1L, 3L), store.entries().map { it.atMs })
    }

    @Test
    fun missingFilesReadAsEmptyAndDefaults() {
        val missing = File(folder.root, "absent.txt")
        assertTrue(FileProtectedMarkStore(missing).protectedIds().isEmpty())
        assertTrue(FileReliefLogStore(missing).entries().isEmpty())
        assertEquals(
            RamReliefSettings(), FileRamSettingsStore(missing).load()
        )
    }

    @Test
    fun settingsRoundTripThroughTheFile() {
        val file = File(folder.root, "settings.txt")
        val store = FileRamSettingsStore(file)
        val settings = RamReliefSettings(
            autoEnabled = false,
            idleWindowMs = 45L * 60_000L,
            browserIdleWindowMs = 15L * 60_000L,
            screenOffGraceMs = 2L * 60_000L,
            pressureThresholdPercent = 90,
            maxShedPerPass = 5
        )
        store.save(settings)
        assertEquals(settings, FileRamSettingsStore(file).load())
    }

    @Test
    fun settingsFileToleratesUnknownAndBadValues() {
        val file = File(folder.root, "settings.txt")
        file.writeText(
            "futureKey=whatever\n" +
                "idleWindowMs=notanumber\n" +
                "pressureThresholdPercent=500\n" +
                "autoEnabled=false\n"
        )
        val loaded = FileRamSettingsStore(file).load()
        assertFalse(loaded.autoEnabled)
        assertEquals(
            RamDefaults.IDLE_WINDOW_MS, loaded.idleWindowMs
        )
        assertEquals(100, loaded.pressureThresholdPercent)
    }

    @Test
    fun storesCreateParentDirectories() {
        val nested = File(folder.root, "deep/nested/protected.txt")
        val store = FileProtectedMarkStore(nested)
        store.setProtected("web", true)
        assertTrue(nested.exists())
        assertEquals(setOf("web"), store.protectedIds())
    }

    @Test
    fun cadenceRidesOnTheHostPolicy() {
        assertEquals(
            CadencePolicy.syncMs(true) * 2L,
            RamCadence.checkIntervalMs(screenOn = true)
        )
        assertEquals(
            CadencePolicy.syncMs(false),
            RamCadence.checkIntervalMs(screenOn = false)
        )
        assertEquals(60_000L, RamCadence.checkIntervalMs(true))
        assertEquals(600_000L, RamCadence.checkIntervalMs(false))
    }

    @Test
    fun cadenceDelayCountsDownAndClamps() {
        val start = 1_000_000L
        assertEquals(
            60_000L, RamCadence.nextCheckDelayMs(true, start, start)
        )
        assertEquals(
            30_000L,
            RamCadence.nextCheckDelayMs(true, start, start + 30_000L)
        )
        assertEquals(
            0L, RamCadence.nextCheckDelayMs(true, start, start + 90_000L)
        )
        assertTrue(RamCadence.checkDue(true, start, start + 60_000L))
        assertFalse(RamCadence.checkDue(false, start, start + 60_000L))
        assertFalse(RamCadence.checkDue(false, start, start + 120_000L))
        assertFalse(RamCadence.checkDue(false, start, start + 300_000L))
        assertTrue(RamCadence.checkDue(false, start, start + 600_000L))
    }

    @Test
    fun cadenceSurvivesClockSkew() {
        val start = 1_000_000L
        assertEquals(
            600_000L,
            RamCadence.nextCheckDelayMs(false, start, start - 500_000L)
        )
        assertFalse(RamCadence.checkDue(false, start, start - 1L))
    }
}
