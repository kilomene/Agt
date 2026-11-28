package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Pass B Exit Watch tests (P2.1, P2.2, P2.3): identity beyond the
 * timestamp, crash-safe atomic persistence with the report-first,
 * watermark-second recovery rule, and the enablement gate.
 */
class ExitWatchRemediationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun rec(
        ts: Long,
        pid: Int? = null,
        reason: Int = 2,
        signal: Int? = 9,
        process: String? = "com.novainc.agt"
    ) = ExitRecord(
        timestampMs = ts,
        reason = reason,
        reasonName = ExitReasons.name(reason),
        description = null,
        processName = process,
        importance = 100,
        signal = signal,
        pssKb = null,
        rssKb = null,
        pid = pid
    )

    // ---------- P2.1: identity ----------

    @Test
    fun sameTimestampDifferentPidAreBothRecorded() {
        val store = ExitInfoStore(tmp.root)
        val fresh = store.recordNew(
            listOf(rec(500, pid = 111), rec(500, pid = 222))
        )
        assertEquals(2, fresh.size)
        assertEquals(2, store.readRecords().size)
        assertEquals(
            setOf(111, 222), store.readRecords().map { it.pid }.toSet()
        )
    }

    @Test
    fun sameEventRecollectedIsRecordedOnce() {
        val store = ExitInfoStore(tmp.root)
        store.recordNew(listOf(rec(500, pid = 111)))
        // The next start re-reads the same platform history, now
        // including a same-timestamp sibling that died alongside.
        val fresh = store.recordNew(
            listOf(rec(500, pid = 111), rec(500, pid = 222))
        )
        assertEquals(listOf(222), fresh.map { it.pid })
        assertEquals(2, store.readRecords().size)
        // And a third read of the identical history adds nothing.
        assertTrue(
            store.recordNew(
                listOf(rec(500, pid = 111), rec(500, pid = 222))
            ).isEmpty()
        )
        assertEquals(2, store.readRecords().size)
    }

    @Test
    fun pidRoundTripsAndOldLinesWithoutPidStillParse() {
        val withPid = rec(700, pid = 4321)
        val back = ExitInfoStore.parseLine(ExitInfoStore.toLine(withPid))
        assertEquals(withPid, back)
        // A line in the pre-pid format (no pid key) still loads.
        val oldLine = """{"ts":700,"reason":2,"reasonName":"SIGNALED",""" +
            """"process":"com.novainc.agt","importance":100,"signal":9}"""
        val old = ExitInfoStore.parseLine(oldLine)
        assertEquals(700L, old!!.timestampMs)
        assertNull(old.pid)
    }

    @Test
    fun capabilityAnswersThePidField() {
        val store = ExitInfoStore(tmp.root)
        store.recordNew(listOf(rec(900, pid = 777)))
        val cap = ExitInfoCapability(store)
        assertEquals(
            "777",
            (cap.invoke(mapOf("field" to "pid")) as CapabilityResult.Value).text
        )
    }

    // ---------- P2.2: crash-safe persistence ----------

    @Test
    fun crashBetweenReportAndWatermarkReplaysWithoutDuplicatesOrLoss() {
        val store = ExitInfoStore(tmp.root)
        store.recordNew(listOf(rec(100, pid = 1), rec(200, pid = 2)))
        // Simulate the crash window: the report rename landed but
        // the watermark rename did not, so the watermark on disk
        // still says 100 while the report already holds both.
        File(tmp.root, ExitInfoStore.WATERMARK_FILE).writeText("100")
        val fresh = store.recordNew(
            listOf(rec(100, pid = 1), rec(200, pid = 2), rec(300, pid = 3))
        )
        // The replayed records are not duplicated; only the truly
        // new one is fresh, and nothing already reported is lost.
        assertEquals(listOf(3), fresh.map { it.pid })
        assertEquals(3, store.readRecords().size)
        // The watermark recovers to the newest timestamp.
        assertEquals(
            "300",
            File(tmp.root, ExitInfoStore.WATERMARK_FILE).readText().trim()
        )
    }

    @Test
    fun staleTmpFilesAreIgnoredAndCleaned() {
        val store = ExitInfoStore(tmp.root)
        store.recordNew(listOf(rec(100, pid = 1)))
        // A crash mid-write leaves staged tmp files behind.
        File(tmp.root, ExitInfoStore.REPORTS_FILE + ".tmp")
            .writeText("truncated garbage")
        File(tmp.root, ExitInfoStore.WATERMARK_FILE + ".tmp")
            .writeText("999999")
        // Reads ignore them entirely.
        assertEquals(1, store.readRecords().size)
        // The next recordNew removes them and state stays correct.
        store.recordNew(listOf(rec(200, pid = 2)))
        assertFalse(File(tmp.root, ExitInfoStore.REPORTS_FILE + ".tmp").exists())
        assertFalse(File(tmp.root, ExitInfoStore.WATERMARK_FILE + ".tmp").exists())
        assertEquals(2, store.readRecords().size)
        assertEquals(
            "200",
            File(tmp.root, ExitInfoStore.WATERMARK_FILE).readText().trim()
        )
    }

    @Test
    fun truncatedReportLineIsSkippedAndLaterRecordsStillLand() {
        val store = ExitInfoStore(tmp.root)
        store.recordNew(listOf(rec(100, pid = 1)))
        // Corrupt the tail of the report, as a torn write would.
        val f = File(tmp.root, ExitInfoStore.REPORTS_FILE)
        f.appendText("{\"ts\":150,\"reason\":2,\"pro")
        assertEquals(1, store.readRecords().size)
        val fresh = store.recordNew(listOf(rec(200, pid = 2)))
        assertEquals(listOf(2), fresh.map { it.pid })
        assertEquals(2, store.readRecords().size)
    }

    @Test
    fun noTmpFilesRemainAfterACleanRecord() {
        val store = ExitInfoStore(tmp.root)
        store.recordNew(listOf(rec(100, pid = 1), rec(200, pid = 2)))
        val tmps = tmp.root.listFiles { file -> file.name.endsWith(".tmp") }
        assertTrue(tmps == null || tmps.isEmpty())
    }

    // ---------- P2.3: enablement gate ----------

    @Test
    fun gateFollowsTheSpecFeatureState() {
        fun specWith(features: String, disabled: String = "[]"): ValidatedSpec {
            val outcome = FeatureTestSupport.validator().validate(
                FeatureTestSupport.parse(
                    FeatureTestSupport.envelope(1, features, disabled = disabled)
                ),
                FeatureValidator.Mode.NETWORK, watermark = 0
            )
            return (outcome as FeatureValidator.Outcome.Accepted).spec
        }
        // No spec at all: disabled.
        assertFalse(ExitWatchGate.enabledFor(null))
        // Spec without the feature: disabled.
        assertFalse(ExitWatchGate.enabledFor(specWith("[]")))
        // Feature present and visible: enabled.
        assertTrue(
            ExitWatchGate.enabledFor(
                specWith("[${FeatureTestSupport.feature(id = "exit-watch")}]")
            )
        )
        // Feature present but disabled by the envelope: disabled.
        assertFalse(
            ExitWatchGate.enabledFor(
                specWith(
                    "[${FeatureTestSupport.feature(id = "exit-watch")}]",
                    disabled = "[\"exit-watch\"]"
                )
            )
        )
    }

    @Test
    fun enablementStoreDefaultsOffAndRoundTrips() {
        val store = ExitWatchEnablementStore(tmp.root)
        // Never written: disabled, so a fresh install collects
        // nothing before any spec enables the feature.
        assertFalse(store.read())
        store.write(true)
        assertTrue(ExitWatchEnablementStore(tmp.root).read())
        store.write(false)
        assertFalse(ExitWatchEnablementStore(tmp.root).read())
        // A corrupt flag reads as disabled, never as enabled.
        File(tmp.root, ExitWatchEnablementStore.FLAG_FILE).writeText("junk")
        assertFalse(store.read())
    }
}
