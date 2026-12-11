package com.novainc.agt.pc

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** A fake node speaking the fixed protocol from the other
 * side, with its own key exchange written here, so the
 * client proof is a real two party exchange and never the
 * client agreeing with itself. */
class FakeNode {
    val code = "ABCD1234"
    @Volatile var confirmOnPoll = true
    @Volatile var approved = false
    @Volatile var unpaired = false
    @Volatile var revoked = false
    @Volatile var powerRuns = 0
    @Volatile var lastMethod = ""
    @Volatile var nodeName = "Test Computer"
    private val nodeId = "node" + java.util.UUID.randomUUID()
        .toString().replace("-", "").take(12)
    private val auditRecords = mutableListOf<JsonObject>()
    private var auditHead = PcAudit.GENESIS
    @Volatile private var powerApproved = false
    @Volatile private var powerConsumed = false

    @Synchronized
    private fun audit(action: String, target: String, outcome: String) {
        val seq = (auditRecords.size + 1).toLong()
        val at = "2026-12-11T10:00:00Z"
        val joined = listOf(
            seq.toString(), at, action, target, outcome, "", auditHead
        ).joinToString("\n")
        val sum = MessageDigest.getInstance("SHA-256")
            .digest(joined.toByteArray(Charsets.UTF_8))
        val hash = sum.joinToString("") { "%02x".format(it) }
        auditRecords += JsonObject().apply {
            addProperty("seq", seq)
            addProperty("at", at)
            addProperty("action", action)
            addProperty("target", target)
            addProperty("outcome", outcome)
            addProperty("prevHash", auditHead)
            addProperty("hash", hash)
        }
        auditHead = hash
    }

    private val random = SecureRandom()
    private val keys = run {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), random)
        generator.generateKeyPair()
    }
    private val nodePublic: ByteArray =
        pointBytes((keys.public as ECPublicKey).w)
    @Volatile private var phonePublic: ByteArray = ByteArray(0)
    @Volatile private var claimState = "pending"

    private val server = ServerSocket(0)
    val port: Int = server.localPort
    @Volatile private var running = true

    init {
        thread(isDaemon = true) {
            while (running) {
                try {
                    val socket = server.accept()
                    thread(isDaemon = true) { serve(socket) }
                } catch (e: Exception) {
                    if (!running) break
                }
            }
        }
    }

    fun close() {
        running = false
        try { server.close() } catch (e: Exception) { }
    }

    private fun pointBytes(point: ECPoint): ByteArray {
        val out = ByteArray(65)
        out[0] = 4
        fun copy(value: BigInteger, offset: Int) {
            val raw = value.toByteArray()
            val start = maxOf(0, raw.size - 32)
            val length = minOf(32, raw.size)
            System.arraycopy(raw, start, out, offset + 32 - length, length)
        }
        copy(point.affineX, 1)
        copy(point.affineY, 33)
        return out
    }

    private fun deriveKey(): ByteArray {
        val factory = KeyFactory.getInstance("EC")
        val x = BigInteger(1, phonePublic.copyOfRange(1, 33))
        val y = BigInteger(1, phonePublic.copyOfRange(33, 65))
        val params = (keys.public as ECPublicKey).params
        val phone = factory.generatePublic(
            ECPublicKeySpec(ECPoint(x, y), params)
        )
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(keys.private)
        agreement.doPhase(phone, true)
        val secret = agreement.generateSecret()
        val salt = MessageDigest.getInstance("SHA-256")
            .digest(nodePublic + phonePublic)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(secret)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update("agt pc pair v1".toByteArray(Charsets.UTF_8))
        mac.update(1.toByte())
        return mac.doFinal().copyOf(32)
    }

    private fun seal(key: ByteArray, nonce: ByteArray, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, nonce)
        )
        return cipher.doFinal(plain)
    }

    private fun open(key: ByteArray, nonce: ByteArray, sealed: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, nonce)
        )
        return cipher.doFinal(sealed)
    }

    private fun serve(socket: Socket) {
        socket.use {
            val input = it.getInputStream().bufferedReader()
            val requestLine = input.readLine() ?: return
            val parts = requestLine.split(' ')
            val method = parts.getOrNull(0) ?: ""
            val path = parts.getOrNull(1) ?: ""
            var length = 0
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", true)) {
                    length = line.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }
            val bodyChars = CharArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(bodyChars, read, length - read)
                if (n < 0) break
                read += n
            }
            val bodyText = String(bodyChars, 0, read)
            val body = if (bodyText.isBlank()) {
                JsonObject()
            } else {
                JsonParser.parseString(bodyText).asJsonObject
            }
            val (status, answer) = route(method, path, body)
            val payload = answer.toString().toByteArray(Charsets.UTF_8)
            val out = it.getOutputStream()
            out.write(
                ("HTTP/1.1 " + status + " OK\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: " + payload.size + "\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
            )
            out.write(payload)
            out.flush()
        }
    }

    private fun route(
        method: String, path: String, body: JsonObject
    ): Pair<Int, JsonObject> {
        return when {
            method == "GET" && path == "/pair/offer" -> 200 to JsonObject().apply {
                addProperty("nodeId", nodeId)
                addProperty("nodeName", nodeName)
                addProperty("version", "1.1.0")
                addProperty("paired", phonePublic.isNotEmpty())
                addProperty(
                    "nodePublicKey",
                    Base64.getEncoder().encodeToString(nodePublic)
                )
            }
            method == "POST" && path == "/pair/claim" -> {
                if (body.get("code")?.asString != code) {
                    403 to JsonObject().apply {
                        addProperty("error", "wrong_code")
                    }
                } else {
                    phonePublic = Base64.getDecoder().decode(
                        body.get("phonePublicKey").asString
                    )
                    claimState = "pending"
                    200 to JsonObject().apply {
                        addProperty("claimId", "claim one")
                        addProperty("state", "pending")
                    }
                }
            }
            method == "GET" && path.startsWith("/pair/status") -> {
                if (confirmOnPoll && claimState != "confirmed") {
                    claimState = "confirmed"
                    audit(
                        "pair.confirmed", "AGT on Test Phone",
                        "paired, keys made on the spot"
                    )
                }
                200 to JsonObject().apply {
                    addProperty("state", claimState)
                }
            }
            method == "POST" && path == "/rpc" -> rpc(body)
            else -> 404 to JsonObject().apply {
                addProperty("error", "not_found")
            }
        }
    }

    private fun rpc(envelope: JsonObject): Pair<Int, JsonObject> {
        val key = deriveKey()
        val nonce = Base64.getDecoder().decode(envelope.get("nonce").asString)
        val cipher = Base64.getDecoder()
            .decode(envelope.get("ciphertext").asString)
        val plain = JsonParser.parseString(
            String(open(key, nonce, cipher), Charsets.UTF_8)
        ).asJsonObject
        val id = plain.get("id").asString
        val rpcMethod = plain.get("method").asString
        lastMethod = rpcMethod
        val params = plain.get("params")?.asJsonObject ?: JsonObject()
        val reply = JsonObject()
        reply.addProperty("id", id)
        when (rpcMethod) {
            "status" -> {
                reply.addProperty("ok", true)
                reply.add("result", JsonObject().apply {
                    addProperty("computerName", nodeName)
                    addProperty("nodeId", nodeId)
                    addProperty("version", "1.1.0")
                    addProperty("os", "Windows")
                    addProperty("nodeWords", "Ready, waiting for work")
                    add("link", JsonObject().apply {
                        addProperty("road", "cord")
                        addProperty("words", "Cord road")
                    })
                    val macs = com.google.gson.JsonArray()
                    macs.add(JsonObject().apply {
                        addProperty("interface", "Ethernet")
                        addProperty("mac", "3c:7a:9f:10:22:8b")
                        addProperty("up", true)
                    })
                    add("macAddresses", macs)
                    addProperty("autostartOn", true)
                    addProperty(
                        "autostartWords", "On, sits in the tray"
                    )
                    add("update", JsonObject().apply {
                        addProperty(
                            "words",
                            "On, signature and hash checked"
                        )
                    })
                    addProperty("nodeName", nodeName)
                    addProperty("state", "Ready")
                    addProperty("cpuPercent", 25.0)
                    addProperty("memoryFreeBytes", 8_000_000_000L)
                    addProperty("memoryTotalBytes", 16_000_000_000L)
                })
            }
            "files.list" -> {
                reply.addProperty("ok", true)
                reply.add("result", JsonObject().apply {
                    val entries = com.google.gson.JsonArray()
                    entries.add(JsonObject().apply {
                        addProperty("name", "notes.txt")
                        addProperty("path", "notes.txt")
                        addProperty("directory", false)
                        addProperty("sizeBytes", 12L)
                    })
                    add("entries", entries)
                })
            }
            "files.delete" -> {
                if (params.get("approvalId")?.asString == "ap one" && approved) {
                    reply.addProperty("ok", true)
                    reply.add("result", JsonObject().apply {
                        addProperty("deleted", true)
                    })
                } else {
                    reply.addProperty("ok", false)
                    reply.addProperty("error", "approval_required")
                    reply.add("approval", JsonObject().apply {
                        addProperty("id", "ap one")
                        addProperty("action", "Delete notes.txt")
                        addProperty("target", "notes.txt")
                        addProperty("consequence", "The file is gone")
                        addProperty("expiresAt", "soon")
                    })
                }
            }
            "approvals.decide" -> {
                approved = params.get("approve")?.asBoolean ?: false
                if (params.get("approvalId")?.asString == "power one") {
                    powerApproved = approved
                }
                reply.addProperty("ok", true)
                reply.add("result", JsonObject().apply {
                    addProperty("decided", true)
                })
            }
            "terminal.run" -> {
                reply.addProperty("ok", true)
                reply.add("result", JsonObject().apply {
                    addProperty("output", "hello from the computer")
                    addProperty("exitCode", 0)
                })
            }
            "programs.list" -> {
                reply.addProperty("ok", true)
                reply.add("result", JsonObject().apply {
                    val programs = com.google.gson.JsonArray()
                    programs.add(JsonObject().apply {
                        addProperty("pid", "42")
                        addProperty("name", "Editor")
                        addProperty("state", "running")
                    })
                    add("programs", programs)
                })
            }
            "usb.list" -> {
                reply.addProperty("ok", true)
                reply.add("result", JsonObject().apply {
                    val devices = com.google.gson.JsonArray()
                    devices.add(JsonObject().apply {
                        addProperty("name", "Phone on the cord")
                        addProperty("kind", "phone")
                        addProperty("driver", "ready")
                    })
                    add("devices", devices)
                })
            }
            "tools.check" -> {
                reply.addProperty("ok", true)
                reply.add("result", JsonObject().apply {
                    addProperty("adb", "present")
                    addProperty("fastboot", "present")
                })
            }
            "root.status" -> {
                reply.addProperty("ok", true)
                reply.add("result", JsonObject().apply {
                    val steps = com.google.gson.JsonArray()
                    listOf("done", "done", "now", "waiting", "waiting", "waiting")
                        .forEach { state ->
                            steps.add(JsonObject().apply {
                                addProperty("state", state)
                            })
                        }
                    add("steps", steps)
                })
            }
            "approvals.list" -> {
                reply.addProperty("ok", true)
                reply.add("result", JsonObject().apply {
                    val approvals = com.google.gson.JsonArray()
                    if (!approved) {
                        approvals.add(JsonObject().apply {
                            addProperty("id", "ap one")
                            addProperty("action", "Delete notes.txt")
                            addProperty("target", "notes.txt")
                            addProperty("consequence", "The file is gone")
                            addProperty("expiresAt", "soon")
                        })
                    }
                    add("approvals", approvals)
                })
            }
            "computer.rename" -> {
                nodeName = params.get("name")?.asString ?: nodeName
                audit(
                    "computer.rename", "new name " + nodeName, "done"
                )
                reply.addProperty("ok", true)
                reply.add("result", JsonObject().apply {
                    addProperty("done", true)
                    addProperty("computerName", nodeName)
                    addProperty("nodeId", nodeId)
                    addProperty(
                        "words",
                        "This computer now stands in the phone list as " +
                            nodeName + "."
                    )
                })
            }
            "power.sleep", "power.restart", "power.shutdown",
            "power.wake" -> {
                val action = rpcMethod.removePrefix("power.")
                val approvalId = params.get("approvalId")?.asString
                when {
                    approvalId == "power one" && powerApproved &&
                        !powerConsumed -> {
                        powerConsumed = true
                        powerRuns += 1
                        audit(rpcMethod, nodeName, "done")
                        reply.addProperty("ok", true)
                        reply.add("result", JsonObject().apply {
                            addProperty("done", true)
                            addProperty("action", action)
                            addProperty(
                                "words",
                                "Done. That approval is spent."
                            )
                        })
                    }
                    approvalId == "power one" && powerConsumed -> {
                        reply.addProperty("ok", false)
                        reply.addProperty(
                            "error",
                            "That approval was already used. " +
                                "One approval covers one action only."
                        )
                    }
                    else -> {
                        reply.addProperty("ok", false)
                        reply.addProperty("error", "approval_required")
                        reply.add("approval", JsonObject().apply {
                            addProperty("id", "power one")
                            addProperty("action", rpcMethod)
                            addProperty("target", nodeName)
                            addProperty(
                                "consequence",
                                "This computer will " + action +
                                    " now. This approval covers " +
                                    "this one " + action + " only."
                            )
                            addProperty("expiresAt", "soon")
                            addProperty("status", "pending")
                        })
                    }
                }
            }
            "audit.list" -> {
                audit("audit.list", "", "done")
                reply.addProperty("ok", true)
                reply.add("result", JsonObject().apply {
                    val records = com.google.gson.JsonArray()
                    synchronized(this@FakeNode) {
                        for (record in auditRecords) {
                            records.add(record.deepCopy())
                        }
                    }
                    add("records", records)
                    addProperty("count", records.size())
                    addProperty("chainSound", true)
                    addProperty(
                        "chainWords",
                        "The chain is sound. Every record links " +
                            "to the one before it and matches " +
                            "its hash."
                    )
                    addProperty("headHash", auditHead)
                })
            }
            "pair.revoke" -> {
                revoked = true
                audit(
                    "pair.revoked", "AGT on Test Phone",
                    "revoked, keys wiped on this computer"
                )
                reply.addProperty("ok", true)
                reply.add("result", JsonObject().apply {
                    addProperty("done", true)
                    addProperty(
                        "words",
                        "Revoked. Keys are wiped on this computer, " +
                            "and the old pair is refused from now on."
                    )
                })
            }
            "unpair" -> {
                unpaired = true
                reply.addProperty("ok", true)
                reply.add("result", JsonObject().apply {
                    addProperty("unpaired", true)
                })
            }
            else -> {
                reply.addProperty("ok", false)
                reply.addProperty("error", "unknown_method")
            }
        }
        val answerNonce = ByteArray(12).also { random.nextBytes(it) }
        val sealed = seal(
            key, answerNonce, reply.toString().toByteArray(Charsets.UTF_8)
        )
        return 200 to JsonObject().apply {
            addProperty(
                "nonce", Base64.getEncoder().encodeToString(answerNonce)
            )
            addProperty(
                "ciphertext", Base64.getEncoder().encodeToString(sealed)
            )
        }
    }
}

class PcNodeClientTest {

    private fun tempDir(): File =
        Files.createTempDirectory("pcnode").toFile()

    private fun pairedClient(node: FakeNode, dir: File): PcNodeClient {
        val client = PcNodeClient(dir, "AGT on Test Phone")
        val begun = client.pairBegin("127.0.0.1:" + node.port, node.code)
        assertEquals("pending", begun.get("state").asString)
        val status = client.pairStatus()
        assertEquals("confirmed", status.get("state").asString)
        assertTrue(client.info().paired)
        return client
    }

    @Test
    fun pairingAndEncryptedRoundTrip() {
        val node = FakeNode()
        try {
            val client = pairedClient(node, tempDir())
            val status = client.rpc("status", JsonObject())
            assertEquals("Test Computer", status.get("nodeName").asString)
            assertEquals("Ready", status.get("state").asString)
            val files = client.rpc("files.list", JsonObject())
            assertEquals(
                "notes.txt",
                files.getAsJsonArray("entries")[0].asJsonObject
                    .get("name").asString
            )
        } finally {
            node.close()
        }
    }

    @Test
    fun wrongCodeIsNamedAndNothingStored() {
        val node = FakeNode()
        try {
            val dir = tempDir()
            val client = PcNodeClient(dir, "AGT on Test Phone")
            try {
                client.pairBegin("127.0.0.1:" + node.port, "ZZZZ9999")
                fail("wrong code must refuse")
            } catch (e: PcNodeException) {
                assertEquals("wrong_code", e.code)
            }
            assertFalse(client.info().paired)
            assertEquals("", client.info().pendingState)
        } finally {
            node.close()
        }
    }

    @Test
    fun approvalPassesThroughAndRetryRuns() {
        val node = FakeNode()
        try {
            val service = PcService(pairedClient(node, tempDir()))
            val held = service.job(
                "pc_files_delete",
                JsonObject().apply { addProperty("path", "notes.txt") }
            )
            assertEquals(
                "approval_required", held.get("error").asString
            )
            val approval = held.getAsJsonObject("approval")
            assertEquals("ap one", approval.get("id").asString)
            assertEquals(
                "Delete notes.txt", approval.get("action").asString
            )
            val decided = service.job(
                "pc_approval_decide",
                JsonObject().apply {
                    addProperty("approvalId", "ap one")
                    addProperty("approve", true)
                }
            )
            assertTrue(decided.get("decided").asBoolean)
            val done = service.job(
                "pc_files_delete",
                JsonObject().apply {
                    addProperty("path", "notes.txt")
                    addProperty("approvalId", "ap one")
                }
            )
            assertTrue(done.get("deleted").asBoolean)
        } finally {
            node.close()
        }
    }

    @Test
    fun unpairWipesLocalKeysAndTellsNode() {
        val node = FakeNode()
        try {
            val dir = tempDir()
            val client = pairedClient(node, dir)
            val answer = client.unpair()
            assertTrue(answer.get("unpaired").asBoolean)
            assertTrue(answer.get("nodeReached").asBoolean)
            assertTrue(node.unpaired)
            assertFalse(client.info().paired)
            assertFalse(File(dir, "pair.json").exists())
        } finally {
            node.close()
        }
    }

    @Test
    fun jobValidationNamesMissingFields() {
        val service = PcService(PcNodeClient(tempDir(), "AGT on Test Phone"))
        val missing = service.job("pc_files_read", JsonObject())
        assertEquals("path is required", missing.get("error").asString)
        val status = service.job("pc_status", JsonObject())
        assertFalse(status.get("paired").asBoolean)
        assertEquals("none", status.get("linkRoad").asString)
    }

    @Test
    fun publicAddressIsRefused() {
        val client = PcNodeClient(tempDir(), "AGT on Test Phone")
        try {
            client.pairBegin("8.8.8.8", "ABCD1234")
            fail("public address must refuse")
        } catch (e: PcNodeException) {
            assertEquals("bad_address", e.code)
        }
    }
}
