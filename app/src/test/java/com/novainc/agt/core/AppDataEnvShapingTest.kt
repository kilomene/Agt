package com.novainc.agt.core

import com.novainc.agt.features.ActionLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * The Extension data shaping: deployment log lines with service
 * names in global time order, readable action lines, plain exit
 * titles, filled owner words and file parent fields.
 */
class AppDataEnvShapingTest {

    private val utc: ZoneId = ZoneId.of("UTC")

    private fun source(
        name: String,
        modified: Long,
        lines: List<String>,
        started: Long = 0L
    ) = DataRowShaping.LogSource(
        name = name,
        deploymentId = "dep-$name",
        processId = "proc-$name",
        startedAt = started,
        fileModifiedAt = modified,
        lines = lines
    )

    @Test
    fun stampedLinesMergeAcrossServicesInTimeOrder() {
        val rows = DataRowShaping.mergeLogLines(
            listOf(
                source(
                    "xfce-phoenix", 0L,
                    listOf("[05:03:40] stopped, exit 0")
                ),
                source(
                    "watch-gate", 0L,
                    listOf(
                        "[05:02:11] started, gate on 127.0.0.1:18788",
                        "[05:08:27] waiting page served"
                    )
                )
            ),
            maxRows = 2000,
            zone = utc
        )
        assertEquals(
            listOf(
                "[05:02:11] watch-gate started, gate on 127.0.0.1:18788",
                "[05:03:40] xfce-phoenix stopped, exit 0",
                "[05:08:27] watch-gate waiting page served"
            ),
            rows.map { it["text"] }
        )
        assertEquals("watch-gate", rows[0]["name"])
        assertEquals(true, rows[0]["timeKnown"])
        assertEquals("[05:02:11] started, gate on 127.0.0.1:18788", rows[0]["raw"])
    }

    @Test
    fun isoStampedLineKeepsTimeOnce() {
        val rows = DataRowShaping.mergeLogLines(
            listOf(
                source(
                    "watch-gate", 0L,
                    listOf("2026-12-09T05:02:11Z health ok")
                )
            ),
            maxRows = 10,
            zone = utc
        )
        assertEquals("[05:02:11] watch-gate health ok", rows[0]["text"])
    }

    @Test
    fun unstampedLinesShowPlaceholderAndSortByFileChange() {
        val early = 1_000_000L
        val late = 2_000_000L
        val rows = DataRowShaping.mergeLogLines(
            listOf(
                source("late-svc", late, listOf("second file line")),
                source("early-svc", early, listOf("first file one", "", "first file two"))
            ),
            maxRows = 10,
            zone = utc
        )
        assertEquals(
            listOf(
                "[--:--:--] early-svc first file one",
                "[--:--:--] early-svc first file two",
                "[--:--:--] late-svc second file line"
            ),
            rows.map { it["text"] }
        )
        assertEquals(false, rows[0]["timeKnown"])
        assertEquals(early.toDouble(), rows[0]["at"])
    }

    @Test
    fun mergeKeepsOnlyNewestRows() {
        val rows = DataRowShaping.mergeLogLines(
            listOf(
                source(
                    "svc", 0L,
                    listOf("[01:00:00] a", "[02:00:00] b", "[03:00:00] c")
                )
            ),
            maxRows = 2,
            zone = utc
        )
        assertEquals(
            listOf("[02:00:00] svc b", "[03:00:00] svc c"),
            rows.map { it["text"] }
        )
    }

    @Test
    fun actionLineReadsAsTimeActionTarget() {
        val ts = java.time.Instant.parse("2026-12-09T05:02:11Z").toEpochMilli()
        assertEquals(
            "05:02:11 nav.deployment shell",
            ActionLog.readableLine(ts, "shell", "nav.deployment", "completed", null, utc)
        )
        assertEquals(
            "05:02:11 deployment.start shell started",
            ActionLog.readableLine(ts, "shell", "deployment.start", "started", null, utc)
        )
        assertEquals(
            "05:02:11 url.open shell failed could not resolve",
            ActionLog.readableLine(ts, "shell", "url.open", "failed", "could not resolve", utc)
        )
        assertEquals(
            "--:--:-- nav.screen shell",
            ActionLog.readableLine(null, "shell", "nav.screen", "completed", null, utc)
        )
        assertFalse(
            ActionLog.readableLine(ts, "shell", "nav.screen", "completed", null, utc)
                .contains("{")
        )
    }

    @Test
    fun exitTitlesJoinCodeAndPlainWords() {
        assertEquals(
            "LOW_MEMORY \u00B7 system pressure",
            DataRowShaping.exitTitle("LOW_MEMORY", 3, null, "rss high")
        )
        assertEquals(
            "CRASH \u00B7 native",
            DataRowShaping.exitTitle("CRASH", 4, null, null)
        )
        assertEquals(
            "USER_REQUESTED \u00B7 swiped away",
            DataRowShaping.exitTitle("USER_REQUESTED", 10, null, null)
        )
        assertEquals(
            "SIGNALED \u00B7 killed by signal 9",
            DataRowShaping.exitTitle("SIGNALED", 2, 9, null)
        )
        assertEquals(
            "ANR \u00B7 not responding",
            DataRowShaping.exitTitle(null, 6, null, null)
        )
        assertEquals(
            "SOMETHING_NEW \u00B7 odd death",
            DataRowShaping.exitTitle("SOMETHING_NEW", 99, null, "odd death")
        )
        assertEquals(
            "UNKNOWN \u00B7 reason unknown",
            DataRowShaping.exitTitle("UNKNOWN", 0, null, null)
        )
    }

    @Test
    fun ownerWordIsNeverBlank() {
        assertEquals("phoenix", DataRowShaping.ownerLabel("phoenix"))
        assertEquals("phone owner", DataRowShaping.ownerLabel(""))
        assertEquals("phone owner", DataRowShaping.ownerLabel(null))
        assertEquals("phone owner", DataRowShaping.ownerLabel("  "))
        assertTrue(DataRowShaping.ownerLabel(" instinct ").isNotBlank())
        assertEquals("instinct", DataRowShaping.ownerLabel(" instinct "))
    }

    @Test
    fun fileParentFieldsNameFolderSegmentOnly() {
        assertEquals("exports", DataRowShaping.parentName("exports/backup.zip"))
        assertEquals("", DataRowShaping.parentName("notes.txt"))
        assertEquals("a/b", DataRowShaping.parentPath("a/b/c.txt"))
        assertEquals("b", DataRowShaping.parentName("a/b/c.txt"))
        assertEquals(
            listOf("a/b", "a"),
            DataRowShaping.ancestorPaths("a/b/c.txt")
        )
        assertEquals(emptyList<String>(), DataRowShaping.ancestorPaths("notes.txt"))
        assertEquals(1, DataRowShaping.depth("notes.txt"))
        assertEquals(3, DataRowShaping.depth("a/b/c.txt"))
    }

    @Test
    fun ancestorMembershipCountsExactDescendantsOnly() {
        val paths = listOf(
            "exports/a.zip",
            "exports/deep/b.zip",
            "exports-old/c.zip",
            "my-exports/d.zip"
        )
        val counted = paths.count { "exports" in DataRowShaping.ancestorPaths(it) }
        assertEquals(2, counted)
    }
}
