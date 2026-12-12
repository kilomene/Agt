package com.novainc.agt.pc

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.novainc.agt.dashboard.PcPageView
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hosting sections of the picked computer, proved
 * without sockets: the section list is closed, the job
 * kind validates before anything is sent, and a node
 * answer shapes into lines and rows with only the verbs
 * the node offered. */
class PcHostingTest {

    private fun service(): PcService {
        val dir = Files.createTempDirectory("pc-hosting").toFile()
        return PcService(PcNodeClient(dir, "AGT on Test Phone"))
    }

    @Test
    fun hostingSectionsAreTheNineNamedParts() {
        assertEquals(
            listOf(
                "deployments", "logs", "resources", "storage",
                "extension", "settings", "addons", "domains",
                "databases"
            ),
            PcService.HOSTING_SECTIONS
        )
        assertTrue(PcService.JOB_KINDS.contains("pc_hosting"))
        assertTrue(PcService.JOB_KINDS.contains("pc_terminal"))
    }

    @Test
    fun hostingJobRefusesSectionsOutsideTheList() {
        val service = service()
        for (section in listOf("", "terminal", "files", "power")) {
            val answer = service.job(
                "pc_hosting",
                JsonObject().apply {
                    addProperty("section", section)
                }
            )
            assertTrue(
                section,
                answer.get("error").asString
                    .contains("section must be one of")
            )
        }
    }

    @Test
    fun hostingActionRefusesUnknownSectionAndVerb() {
        val service = service()
        val badSection = service.action(
            "hosting_action",
            mapOf("section" to "power", "action" to "sleep")
        )
        assertFalse(badSection.ok)
        assertTrue(badSection.message.contains("Nothing was sent"))
        val badVerb = service.action(
            "hosting_action",
            mapOf("section" to "deployments", "action" to "")
        )
        assertFalse(badVerb.ok)
        assertTrue(badVerb.message.contains("Nothing was sent"))
    }

    @Test
    fun nodeAnswerShapesIntoRowsLinesAndOfferedVerbsOnly() {
        val service = service()
        val answer = JsonObject().apply {
            addProperty("words", "Two deployments on this host")
            addProperty("running", 1)
            add("deployments", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("name", "shop")
                    addProperty("state", "running")
                    addProperty("port", 8080)
                    add("actions", JsonArray().apply {
                        add("stop")
                        add("restart")
                        add("bad verb with spaces")
                    })
                })
                add(JsonObject().apply {
                    addProperty("name", "blog")
                    addProperty("status", "stopped")
                })
            })
        }
        val view = service.hostingView(
            PcPageView.unpaired("deployments").copy(paired = true),
            "deployments", answer
        )
        assertEquals(2, view.hostingRows.size)
        assertEquals("shop", view.hostingRows[0].title)
        assertEquals("running", view.hostingRows[0].state)
        assertEquals("shop", view.hostingRows[0].target)
        assertEquals(
            listOf("stop", "restart"),
            view.hostingRows[0].actions
        )
        assertTrue(
            view.hostingRows[0].detail.contains("port 8080")
        )
        assertEquals(
            emptyList<String>(), view.hostingRows[1].actions
        )
        assertTrue(
            view.hostingLines.contains(
                "Two deployments on this host"
            )
        )
        assertTrue(view.hostingLines.contains("running 1"))
    }

    @Test
    fun logLinesStayLinesAndSecretsAreScrubbed() {
        val service = service()
        val answer = JsonObject().apply {
            add("lines", JsonArray().apply {
                add("shop started")
                add("token=abc123secretvalue")
            })
        }
        val view = service.hostingView(
            PcPageView.unpaired("logs").copy(paired = true),
            "logs", answer
        )
        assertTrue(view.hostingRows.isEmpty())
        assertTrue(view.hostingLines.contains("shop started"))
        assertFalse(
            view.hostingLines.joinToString(" ")
                .contains("abc123secretvalue")
        )
    }

    @Test
    fun fallbackLinesComeOnlyFromTheStatusReading() {
        val service = service()
        val base = PcPageView.unpaired("resources").copy(
            paired = true,
            nodeName = "Studio PC",
            nodeState = "Ready",
            cpuPercent = 25.0,
            memoryFreeBytes = 4_000_000_000L,
            memoryTotalBytes = 8_000_000_000L,
            driveFreeBytes = 100_000_000_000L,
            driveTotalBytes = 200_000_000_000L
        )
        val resources = service.hostingFallbackLines(
            base, "resources"
        )
        assertTrue(resources.any { it.contains("Processor 25") })
        assertTrue(resources.any { it.contains("Memory free") })
        assertTrue(
            service.hostingFallbackLines(base, "deployments")
                .isEmpty()
        )
        assertTrue(
            service.hostingFallbackLines(base, "databases")
                .isEmpty()
        )
    }
}
