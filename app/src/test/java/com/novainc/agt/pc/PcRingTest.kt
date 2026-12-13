package com.novainc.agt.pc

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/** Many computers, power, audit and revoke on the phone
 * side, proven against two fake nodes standing side by
 * side so routing mistakes would show at once. */
class PcRingTest {

    private fun tempDir(): File =
        Files.createTempDirectory("pcring").toFile()

    private fun pair(client: PcNodeClient, node: FakeNode) {
        client.pairBegin("127.0.0.1:" + node.port, node.code)
        val status = client.pairStatus()
        assertEquals("confirmed", status.get("state").asString)
    }

    @Test
    fun twoComputersStandSideBySideAndRouteByName() {
        val first = FakeNode()
        val second = FakeNode()
        try {
            val dir = tempDir()
            val client = PcNodeClient(dir, "AGT on Test Phone")
            pair(client, first)
            pair(client, second)
            val computers = client.computers()
            assertEquals(2, computers.size)
            // Same node name twice: the second gains a number
            // here so work can never land on the wrong one.
            assertEquals("Test Computer", computers[0].name)
            assertEquals("Test Computer 2", computers[1].name)
            assertTrue(computers[1].selected)
            client.rpcTo("Test Computer", "status", JsonObject())
            assertEquals("status", first.lastMethod)
            val before = first.lastMethod
            client.rpcTo("Test Computer 2", "usb.list", JsonObject())
            assertEquals("usb.list", second.lastMethod)
            assertEquals(before, first.lastMethod)
            val picked = client.selectComputer("Test Computer")
            assertTrue(picked.selected)
            client.rpc("tools.check", JsonObject())
            assertEquals("tools.check", first.lastMethod)
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun unknownComputerSendsNothing() {
        val node = FakeNode()
        try {
            val client = PcNodeClient(tempDir(), "AGT on Test Phone")
            pair(client, node)
            val before = node.lastMethod
            try {
                client.rpcTo("No Such Computer", "status", JsonObject())
                fail("unknown computer must refuse")
            } catch (e: PcNodeException) {
                assertEquals("unknown_computer", e.code)
                assertTrue(e.message!!.contains("Nothing was sent"))
            }
            assertEquals(before, node.lastMethod)
            val service = PcService(client)
            val answer = service.job(
                "pc_power",
                JsonObject().apply {
                    addProperty("computer", "Ghost")
                    addProperty("action", "sleep")
                }
            )
            assertEquals("unknown_computer", answer.get("error").asString)
            assertEquals(before, node.lastMethod)
        } finally {
            node.close()
        }
    }

    @Test
    fun renameLandsOnTheComputerAndHere() {
        val node = FakeNode()
        try {
            val client = PcNodeClient(tempDir(), "AGT on Test Phone")
            pair(client, node)
            val answer = client.renameComputer(
                "Test Computer", "Study PC"
            )
            assertEquals("Study PC", answer.get("computerName").asString)
            assertEquals("Study PC", client.computers()[0].name)
            assertEquals("computer.rename", node.lastMethod)
        } finally {
            node.close()
        }
    }

    @Test
    fun powerWaitsForApprovalThenRunsOnce() {
        val node = FakeNode()
        try {
            val client = PcNodeClient(tempDir(), "AGT on Test Phone")
            pair(client, node)
            val service = PcService(client)
            val held = service.job(
                "pc_power",
                JsonObject().apply {
                    addProperty("computer", "Test Computer")
                    addProperty("action", "sleep")
                }
            )
            assertEquals(
                "approval_required", held.get("error").asString
            )
            val approval = held.getAsJsonObject("approval")
            assertTrue(
                approval.get("consequence").asString
                    .contains("one sleep only")
            )
            assertEquals(0, node.powerRuns)
            val decided = service.job(
                "pc_approval_decide",
                JsonObject().apply {
                    addProperty("computer", "Test Computer")
                    addProperty(
                        "approvalId", approval.get("id").asString
                    )
                    addProperty("approve", true)
                }
            )
            assertTrue(decided.get("decided").asBoolean)
            val done = service.job(
                "pc_power",
                JsonObject().apply {
                    addProperty("computer", "Test Computer")
                    addProperty("action", "sleep")
                    addProperty(
                        "approvalId", approval.get("id").asString
                    )
                }
            )
            assertTrue(done.get("done").asBoolean)
            assertEquals(1, node.powerRuns)
            val reuse = service.job(
                "pc_power",
                JsonObject().apply {
                    addProperty("computer", "Test Computer")
                    addProperty("action", "sleep")
                    addProperty(
                        "approvalId", approval.get("id").asString
                    )
                }
            )
            assertTrue(reuse.has("error"))
            assertEquals(1, node.powerRuns)
        } finally {
            node.close()
        }
    }

    @Test
    fun auditChainVerifiesAndTamperShows() {
        val node = FakeNode()
        try {
            val client = PcNodeClient(tempDir(), "AGT on Test Phone")
            pair(client, node)
            val service = PcService(client)
            val answer = service.job(
                "pc_audit",
                JsonObject().apply {
                    addProperty("computer", "Test Computer")
                }
            )
            assertTrue(answer.get("chainSound").asBoolean)
            assertTrue(
                answer.get("chainWords").asString
                    .contains("chain is sound")
            )
            val records = answer.getAsJsonArray("records")
            assertTrue(records.size() >= 2)
            val tampered = JsonArray()
            for (item in records) {
                tampered.add(item.deepCopy())
            }
            tampered[0].asJsonObject.addProperty(
                "outcome", "changed in secret"
            )
            val verdict = PcAudit.verify(tampered)
            assertFalse(verdict.sound)
            assertTrue(verdict.words.contains("chain is broken"))
        } finally {
            node.close()
        }
    }

    @Test
    fun auditScrubCutsSecrets() {
        val scrubbed = PcAudit.scrub(
            "token=abc123 password: hunter2 plain words stay"
        )
        assertFalse(scrubbed.contains("abc123"))
        assertFalse(scrubbed.contains("hunter2"))
        assertTrue(scrubbed.contains("plain words stay"))
    }

    @Test
    fun revokeReachableWipesPhoneKeysAndNodeAgrees() {
        val first = FakeNode()
        val second = FakeNode()
        try {
            val dir = tempDir()
            val client = PcNodeClient(dir, "AGT on Test Phone")
            pair(client, first)
            pair(client, second)
            val answer = client.revokeComputer("Test Computer 2")
            assertTrue(answer.get("revoked").asBoolean)
            assertTrue(answer.get("nodeReached").asBoolean)
            assertTrue(second.revoked)
            assertEquals(1, client.computers().size)
            assertEquals("Test Computer", client.computers()[0].name)
            assertTrue(client.computers()[0].selected)
            try {
                client.rpcTo("Test Computer 2", "status", JsonObject())
                fail("revoked computer must be gone")
            } catch (e: PcNodeException) {
                assertEquals("unknown_computer", e.code)
            }
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun revokeUnreachableWipesPhoneKeysAndNamesLease() {
        val node = FakeNode()
        val dir = tempDir()
        val client = PcNodeClient(dir, "AGT on Test Phone")
        pair(client, node)
        node.close()
        client.relayWaitMs = 300L
        // Hold the dead port with a plain socket that
        // accepts and closes, so no other fake node in a
        // parallel test can take the port and answer the
        // revoke in this node place.
        val blocker = java.net.ServerSocket()
        blocker.reuseAddress = true
        blocker.bind(
            java.net.InetSocketAddress("127.0.0.1", node.port)
        )
        val blockerThread = Thread {
            try {
                while (!blocker.isClosed) {
                    blocker.accept().close()
                }
            } catch (e: Exception) {
            }
        }
        blockerThread.isDaemon = true
        blockerThread.start()
        val answer = try {
            client.revokeComputer("Test Computer")
        } finally {
            blocker.close()
        }
        assertTrue(answer.get("revoked").asBoolean)
        assertFalse(answer.get("nodeReached").asBoolean)
        assertTrue(answer.get("phoneKeysWiped").asBoolean)
        assertTrue(
            answer.get("words").asString.contains("seven days")
        )
        assertEquals(0, client.computers().size)
        assertFalse(File(dir, "pair.json").exists())
        assertFalse(File(dir, "computers.json").exists())
    }

    @Test
    fun chainHashShapeMatchesNodeWords() {
        val joined = listOf(
            "1", "2026-12-11T10:00:00Z", "pair.confirmed",
            "AGT on Test Phone", "paired, keys made on the spot",
            "", PcAudit.GENESIS
        ).joinToString("\n")
        val sum = MessageDigest.getInstance("SHA-256")
            .digest(joined.toByteArray(Charsets.UTF_8))
        val hash = sum.joinToString("") { "%02x".format(it) }
        val records = JsonArray()
        records.add(JsonObject().apply {
            addProperty("seq", 1)
            addProperty("at", "2026-12-11T10:00:00Z")
            addProperty("action", "pair.confirmed")
            addProperty("target", "AGT on Test Phone")
            addProperty("outcome", "paired, keys made on the spot")
            addProperty("prevHash", PcAudit.GENESIS)
            addProperty("hash", hash)
        })
        assertTrue(PcAudit.verify(records).sound)
    }
}
