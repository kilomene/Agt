package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HeartbeatLogTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun tailReadReturnsNewestLinesOnly() {
        val file = File(folder.root, "heartbeat.log")
        file.writeText(
            (1..1000).joinToString("\n") { "line $it" } + "\n"
        )
        assertEquals(
            listOf("line 998", "line 999", "line 1000"),
            HeartbeatLog.tailLines(file, 3)
        )
        assertEquals(200, HeartbeatLog.tailLines(file, 200).size)
        assertEquals(
            "line 801", HeartbeatLog.tailLines(file, 200).first()
        )
    }

    @Test
    fun tailReadHandlesLongLinesAndMissingFiles() {
        val file = File(folder.root, "heartbeat.log")
        val longLine = "x".repeat(50_000)
        file.writeText("first\n$longLine\nlast\n")
        assertEquals(
            listOf(longLine, "last"),
            HeartbeatLog.tailLines(file, 2)
        )
        assertEquals(
            listOf("first", longLine, "last"),
            HeartbeatLog.tailLines(file, 10)
        )
        assertTrue(
            HeartbeatLog.tailLines(
                File(folder.root, "absent.log"), 5
            ).isEmpty()
        )
        val noTrailing = File(folder.root, "open.log")
        noTrailing.writeText("one\ntwo")
        assertEquals(
            listOf("one", "two"),
            HeartbeatLog.tailLines(noTrailing, 5)
        )
    }
}
