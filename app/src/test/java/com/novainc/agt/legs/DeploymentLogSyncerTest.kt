package com.novainc.agt.legs

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Log offset discipline against real files: durable offsets
 * across a simulated restart, rotation draining the backup,
 * truncation and rewrite resets, the dark cap with carry, and
 * partial line deferral. The upload side is a collecting
 * lambda, so what shipped is asserted exactly.
 */
class DeploymentLogSyncerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val shipped = mutableListOf<String>()
    private var failUploads = false

    private fun syncer(stateFile: File): DeploymentLogSyncer =
        DeploymentLogSyncer(
            store = LogOffsetStore(stateFile),
            upload = { _, _, lines ->
                if (failUploads) throw IllegalStateException("desk down")
                shipped.addAll(lines)
            }
        )

    private fun logFile(): File = File(tmp.root, "logdep1.txt")

    private fun stateFile(): File = File(tmp.root, "offsets.json")

    @Test
    fun offsetRestoresAcrossRestart() = runBlocking {
        val log = logFile()
        log.writeText("one\ntwo\n")
        val first = syncer(stateFile())
            .sync("host1", "dep1", log, litOrCharging = true)
        assertEquals(2, first.shippedLines)
        assertEquals(listOf("one", "two"), shipped)

        // A fresh store and syncer over the same state file is
        // the restart: only the appended line ships.
        log.appendText("three\n")
        val second = syncer(stateFile())
            .sync("host1", "dep1", log, litOrCharging = true)
        assertEquals(1, second.shippedLines)
        assertEquals(
            DeploymentLogSyncer.Reason.RESUMED, second.reason
        )
        assertEquals(listOf("one", "two", "three"), shipped)

        // Nothing new ships nothing.
        val third = syncer(stateFile())
            .sync("host1", "dep1", log, litOrCharging = true)
        assertEquals(0, third.shippedLines)
        assertEquals(
            DeploymentLogSyncer.Reason.UP_TO_DATE, third.reason
        )
    }

    @Test
    fun rotationDrainsBackupThenNewFile() = runBlocking {
        val log = logFile()
        log.writeText("a1\na2\n")
        syncer(stateFile()).sync("host1", "dep1", log, true)
        assertEquals(listOf("a1", "a2"), shipped)

        // Unread lines land, then the file rotates: the old
        // generation becomes the backup and a fresh file takes
        // the name.
        log.appendText("a3\na4\n")
        val backup = File(tmp.root, log.name + ".1")
        assertTrue(log.renameTo(backup))
        log.writeText("b1\n")

        val result = syncer(stateFile())
            .sync("host1", "dep1", log, litOrCharging = true)
        assertEquals(
            DeploymentLogSyncer.Reason.ROTATED, result.reason
        )
        assertEquals(
            listOf("a1", "a2", "a3", "a4", "b1"), shipped
        )

        log.appendText("b2\n")
        syncer(stateFile()).sync("host1", "dep1", log, true)
        assertEquals(
            listOf("a1", "a2", "a3", "a4", "b1", "b2"), shipped
        )
    }

    @Test
    fun truncationResetsToStart() = runBlocking {
        val log = logFile()
        log.writeText("one\ntwo\nthree\nfour\n")
        syncer(stateFile()).sync("host1", "dep1", log, true)
        shipped.clear()

        // Same file truncated and rewritten shorter than the
        // stored offset.
        log.writeText("new1\n")
        val result = syncer(stateFile())
            .sync("host1", "dep1", log, litOrCharging = true)
        assertEquals(
            DeploymentLogSyncer.Reason.TRUNCATED, result.reason
        )
        assertEquals(listOf("new1"), shipped)
    }

    @Test
    fun rewriteSameSizeResetsToStart() = runBlocking {
        val log = logFile()
        log.writeText("aaaa\nbbbb\n")
        syncer(stateFile()).sync("host1", "dep1", log, true)
        shipped.clear()

        // Same size, different bytes: the tail anchor breaks.
        log.writeText("cccc\ndddd\n")
        val result = syncer(stateFile())
            .sync("host1", "dep1", log, litOrCharging = true)
        assertEquals(
            DeploymentLogSyncer.Reason.REWRITTEN, result.reason
        )
        assertEquals(listOf("cccc", "dddd"), shipped)
    }

    @Test
    fun darkCapDefersAndCarries() = runBlocking {
        val log = logFile()
        val lines = (1..120).map { "line$it" }
        log.writeText(lines.joinToString("\n") + "\n")
        val syncer = syncer(stateFile())

        // First seen in the dark: the tail policy and the cap
        // both apply, so at most the cap ships.
        val first = syncer.sync("host1", "dep1", log, false)
        assertEquals(
            DeploymentLogSyncer.DEFAULT_DARK_CAP_LINES,
            first.shippedLines
        )
        assertTrue(first.deferredBytes > 0)

        val second = syncer.sync("host1", "dep1", log, false)
        assertEquals(
            DeploymentLogSyncer.DEFAULT_DARK_CAP_LINES,
            second.shippedLines
        )

        // Lit drains whatever remains, in order, no repeats.
        val third = syncer.sync("host1", "dep1", log, true)
        assertEquals(20, third.shippedLines)
        assertEquals(0L, third.deferredBytes)
        assertEquals(lines, shipped)
    }

    @Test
    fun partialLineWaitsForItsNewline() = runBlocking {
        val log = logFile()
        log.writeText("one\ntwo")
        val syncer = syncer(stateFile())
        val first = syncer.sync("host1", "dep1", log, true)
        assertEquals(1, first.shippedLines)
        assertEquals(listOf("one"), shipped)

        log.appendText("\nthree\n")
        val second = syncer.sync("host1", "dep1", log, true)
        assertEquals(2, second.shippedLines)
        assertEquals(listOf("one", "two", "three"), shipped)
    }

    @Test
    fun firstSeenShipsTailOnly() = runBlocking {
        val log = logFile()
        val lines = (1..400).map { "entry number $it padding" }
        log.writeText(lines.joinToString("\n") + "\n")
        assertTrue(log.length() > DeploymentLogSyncer.TAIL_BYTES)

        val result = syncer(stateFile())
            .sync("host1", "dep1", log, litOrCharging = true)
        assertEquals(
            DeploymentLogSyncer.Reason.FIRST_SEEN_TAIL,
            result.reason
        )
        assertTrue(result.shippedLines < lines.size)
        assertEquals(lines.last(), shipped.last())
        assertTrue(!shipped.contains(lines.first()))
    }

    @Test
    fun uploadFailureDoesNotAdvance() = runBlocking {
        val log = logFile()
        log.writeText("one\ntwo\n")
        failUploads = true
        var threw = false
        try {
            syncer(stateFile()).sync("host1", "dep1", log, true)
        } catch (e: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue(shipped.isEmpty())

        failUploads = false
        val result = syncer(stateFile())
            .sync("host1", "dep1", log, true)
        assertEquals(2, result.shippedLines)
        assertEquals(listOf("one", "two"), shipped)
    }

    @Test
    fun emptyLinesAreConsumedNotShipped() = runBlocking {
        val log = logFile()
        log.writeText("\n\none\n\n")
        val syncer = syncer(stateFile())
        val first = syncer.sync("host1", "dep1", log, true)
        assertEquals(1, first.shippedLines)
        assertEquals(listOf("one"), shipped)
        val second = syncer.sync("host1", "dep1", log, true)
        assertEquals(0, second.shippedLines)
    }

    @Test
    fun missingFileKeepsEntryAndShipsNothing() = runBlocking {
        val log = logFile()
        log.writeText("one\n")
        val syncer = syncer(stateFile())
        syncer.sync("host1", "dep1", log, true)
        shipped.clear()
        assertTrue(log.delete())
        val result = syncer.sync("host1", "dep1", log, true)
        assertEquals(
            DeploymentLogSyncer.Reason.MISSING, result.reason
        )
        assertEquals(0, result.shippedLines)
    }

    @Test
    fun storeRetainPrunesDeadDeployments() {
        val log = logFile()
        log.writeText("one\n")
        val store = LogOffsetStore(stateFile())
        store.record("dep1", log, 4L)
        store.record("dep2", log, 4L)
        store.retain(setOf("dep1"))
        val reloaded = LogOffsetStore(stateFile())
        assertEquals(4L, reloaded.entry("dep1")?.offset)
        assertEquals(null, reloaded.entry("dep2"))
    }
}
