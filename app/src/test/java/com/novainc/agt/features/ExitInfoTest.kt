package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The exit record behind exit.info: reason names, watermark dedupe,
 * the report file format, and the capability's field answers. The
 * platform collection itself (core/ExitWatch) is thin Android glue
 * and is covered by the phone proofs, not here.
 */
class ExitInfoTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun rec(
        ts: Long,
        reason: Int = 2,
        signal: Int? = 9,
        process: String? = "com.novainc.agt",
        importance: Int = 100,
        description: String? = null,
        pssKb: Long? = null
    ) = ExitRecord(
        timestampMs = ts,
        reason = reason,
        reasonName = ExitReasons.name(reason),
        description = description,
        processName = process,
        importance = importance,
        signal = signal,
        pssKb = pssKb,
        rssKb = null
    )

    @Test
    fun reasonNamesCoverThePlatformCodes() {
        assertEquals("EXIT_SELF", ExitReasons.name(1))
        assertEquals("SIGNALED", ExitReasons.name(2))
        assertEquals("LOW_MEMORY", ExitReasons.name(3))
        assertEquals("CRASH_NATIVE", ExitReasons.name(5))
        assertEquals("ANR", ExitReasons.name(6))
        assertEquals("USER_REQUESTED", ExitReasons.name(10))
        assertEquals("FREEZER", ExitReasons.name(14))
        assertEquals("UNKNOWN", ExitReasons.name(0))
        assertEquals("UNKNOWN", ExitReasons.name(99))
    }

    @Test
    fun selectNewWithNoWatermarkTakesAllSorted() {
        val out = ExitInfoStore.selectNew(
            listOf(rec(300), rec(100), rec(200)), null
        )
        assertEquals(listOf(100L, 200L, 300L), out.map { it.timestampMs })
    }

    @Test
    fun selectNewIsStrictlyNewerThanTheWatermark() {
        val out = ExitInfoStore.selectNew(
            listOf(rec(100), rec(200), rec(300)), 200L
        )
        assertEquals(listOf(300L), out.map { it.timestampMs })
    }

    @Test
    fun jsonRoundTripPreservesTheRecord() {
        val r = rec(
            1795857375000, reason = 2, signal = 9,
            description = "killed by signal", pssKb = 512000
        )
        val back = ExitInfoStore.parseLine(ExitInfoStore.toLine(r))
        assertEquals(r, back)
    }

    @Test
    fun parseLineToleratesGarbage() {
        assertNull(ExitInfoStore.parseLine("not json"))
        assertNull(ExitInfoStore.parseLine("{}"))
        assertNull(ExitInfoStore.parseLine(""))
    }

    @Test
    fun recordNewAppendsOnceAndAdvancesTheWatermark() {
        val store = ExitInfoStore(tmp.root)
        val first = store.recordNew(listOf(rec(100), rec(200)))
        assertEquals(2, first.size)
        // The same history read again at the next start: nothing new.
        val second = store.recordNew(listOf(rec(100), rec(200)))
        assertTrue(second.isEmpty())
        // A later death is new.
        val third = store.recordNew(listOf(rec(100), rec(200), rec(350)))
        assertEquals(listOf(350L), third.map { it.timestampMs })
        assertEquals(3, store.readRecords().size)
        assertEquals(350L, store.latest()?.timestampMs)
    }

    @Test
    fun logLineNamesTheDeathPlainly() {
        val line = ExitInfoStore.logLine(rec(1000, reason = 3, signal = null))
        assertTrue(line.startsWith("EXITWATCH prev exit: reason=LOW_MEMORY(3)"))
        assertTrue(line.contains("importance=100"))
    }

    @Test
    fun capabilityAnswersFieldsFromTheLatestRecord() {
        val store = ExitInfoStore(tmp.root)
        val cap = ExitInfoCapability(store)
        // Nothing recorded yet: unavailable, not an error.
        assertTrue(
            cap.invoke(emptyMap()) is CapabilityResult.Unavailable
        )
        store.recordNew(
            listOf(
                rec(100, reason = 3, signal = null),
                rec(200, reason = 2, signal = 9)
            )
        )
        val summary = cap.invoke(emptyMap()) as CapabilityResult.Value
        assertTrue(summary.text.contains("SIGNALED"))
        assertTrue(summary.text.contains("signal 9"))
        assertEquals(
            "SIGNALED",
            (cap.invoke(mapOf("field" to "reason")) as CapabilityResult.Value).text
        )
        assertEquals(
            "9",
            (cap.invoke(mapOf("field" to "signal")) as CapabilityResult.Value).text
        )
        assertEquals(
            "2",
            (cap.invoke(mapOf("field" to "count")) as CapabilityResult.Value).text
        )
        assertTrue(
            cap.invoke(mapOf("field" to "bogus")) is CapabilityResult.Failure
        )
    }

    @Test
    fun registryV2KnowsExitInfoAndV1DoesNot() {
        val v2 = CapabilityRegistry.v2(tmp.root, tmp.root) { true }
        assertEquals(
            "exit.info",
            v2.capability("exit.info")?.id
        )
        assertTrue(v2.capability("exit.info")?.sensitiveResult == false)
        assertNull(v2.capability("exit.info")?.requiredAddon)
        val v1 = CapabilityRegistry.v1(tmp.root)
        assertNull(v1.capability("exit.info"))
    }

    @Test
    fun reportFileIsCappedAtTheNewestLines() {
        val store = ExitInfoStore(tmp.root)
        val many = (1..250).map { rec(it.toLong() * 1000) }
        store.recordNew(many)
        val kept = store.readRecords()
        assertEquals(ExitInfoStore.MAX_REPORT_LINES, kept.size)
        assertEquals(250_000L, kept.last().timestampMs)
        assertEquals(51_000L, kept.first().timestampMs)
        // The file on disk agrees with the reader.
        val lines = File(tmp.root, ExitInfoStore.REPORTS_FILE)
            .readLines().filter { it.isNotBlank() }
        assertEquals(ExitInfoStore.MAX_REPORT_LINES, lines.size)
    }
}
