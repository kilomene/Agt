package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProcessCpuTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun statTicksParsePastSpacedNames() {
        // Fields after the name: state, ppid, pgrp, session,
        // tty, tpgid, flags, minflt, cminflt, majflt,
        // cmajflt, utime, stime.
        val text = "4242 (cloud flared) S 1 2 3 4 5 6 7 8 9 10 111 22 0 0"
        assertEquals(133L, ProcessCpu.parseCpuTicks(text))
        assertNull(ProcessCpu.parseCpuTicks("garbage"))
        assertNull(ProcessCpu.parseCpuTicks("1 (x) S 1 2"))
    }

    @Test
    fun samplerSharesAreBoundedAndSorted() {
        val root = tmp.root
        fun writeStat(pid: Long, user: Long, system: Long) {
            val dir = File(root, pid.toString()).apply { mkdirs() }
            File(dir, "stat").writeText(
                "$pid (proc) S 1 2 3 4 5 6 7 8 9 10 $user $system 0 0"
            )
        }
        fun writeTotal(total: Long) {
            File(root, "stat").writeText("cpu $total 0 0 0 0 0 0 0 0 0\n")
        }
        writeTotal(10_000L)
        writeStat(11L, 100L, 0L)
        writeStat(12L, 100L, 0L)
        val sampler = ProcessCpu.Sampler()
        val first = sampler.sample(listOf("app" to 11L, "tunnel" to 12L), root)
        assertEquals(2, first.size)
        assertTrue(first.all { it.sharePercent == 0.0 })
        writeTotal(11_000L)
        writeStat(11L, 350L, 0L)
        writeStat(12L, 150L, 0L)
        val second = sampler.sample(
            listOf("app" to 11L, "tunnel" to 12L, "gone" to 99L), root
        )
        assertEquals(2, second.size)
        assertEquals("app", second[0].label)
        assertEquals(25.0, second[0].sharePercent, 0.001)
        assertEquals(5.0, second[1].sharePercent, 0.001)
        val json = ProcessCpu.rowsJson(second).toString()
        assertTrue(json.contains("sharePercent"))
        assertFalse(json.contains("command"))
    }

    @Test
    fun deploymentsListShapeForReconciler() {
        val running = Deployment(
            id = "dep-1", name = "site", kind = "bundle", source = "",
            command = "run", workdir = "", port = 8080,
            status = "running", slug = "site",
            env = mapOf("SECRET_WORD" to "never-in-telemetry")
        )
        val stopped = running.copy(
            id = "dep-2", name = "old", status = "stopped", slug = "old"
        )
        val rows = TelemetryDeployments.rowsJson(
            listOf(running, stopped),
            statusOf = { it.status },
            slugOf = { it.slug },
            nowMs = 123_456L
        )
        assertEquals(1, rows.size())
        val row = rows[0].asJsonObject
        assertEquals("dep-1", row.get("id").asString)
        assertEquals("site", row.get("name").asString)
        assertEquals(8080, row.get("port").asInt)
        assertEquals("running", row.get("status").asString)
        assertEquals("site", row.get("slug").asString)
        assertEquals(
            "site", row.getAsJsonObject("config").get("slug").asString
        )
        assertEquals(123_456L, row.get("last_seen").asLong)
        assertFalse(rows.toString().contains("never-in-telemetry"))
        assertFalse(rows.toString().contains("SECRET_WORD"))
    }

    @Test
    fun emptyDeploymentsListIsExplicit() {
        val rows = TelemetryDeployments.rowsJson(
            emptyList(), statusOf = { it.status },
            slugOf = { it.slug }, nowMs = 1L
        )
        assertEquals(0, rows.size())
        assertEquals("[]", rows.toString())
    }
}
