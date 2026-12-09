package com.novainc.agt.intake

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.agent.DeviceIdentity
import com.novainc.agt.agent.JobEngine
import com.novainc.agt.core.AgtConfig
import com.novainc.agt.core.AgtSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/**
 * The intake door over real loopback sockets on an ephemeral
 * port, against a fake desk seam with fixed values and a
 * fixed clock: a signed job post lands and answers its row
 * id, an unsigned telemetry read is refused, a forged job
 * post is refused and inserts nothing, and an unknown path
 * answers 404. One request in flight at a time, so every
 * assertion is deterministic. (This sandbox's loopback
 * accept never returns, so this suite is CI proven; the
 * gate itself is covered locally by IntakeGateTest.)
 */
class IntakeServerTest {

    private val hostId = "agt-test01"
    private val nowSec = 1_700_000_000L

    private class FakeDesk : IntakeDesk {
        val jobs = LinkedHashMap<String, JsonObject>()
        var hostRow: JsonObject? = null
        private var nextId = 0

        override fun submitJob(
            hostId: String, kind: String, payload: JsonObject, signature: String
        ): String {
            val id = "job-${++nextId}"
            jobs[id] = JsonObject().apply {
                addProperty("id", id)
                addProperty("host_id", hostId)
                addProperty("kind", kind)
                add("payload", payload)
                addProperty("status", "pending")
                addProperty("signature", signature)
            }
            return id
        }

        override fun fetchJob(jobId: String): JsonObject? = jobs[jobId]

        override fun submitFeatureSpec(
            hostId: String, version: Long, body: JsonObject,
            signature: String, sha256: String
        ): String = "spec-${++nextId}"

        override fun fetchHost(deviceId: String): JsonObject? = hostRow
    }

    private fun seedOf(fill: Int): ByteArray = ByteArray(32) { fill.toByte() }

    private fun pubOf(seed: ByteArray): String =
        DeviceIdentity.encodePublicKeyBase64(DeviceIdentity.derivePublicKey(seed))

    private fun signB64(seed: ByteArray, payload: JsonObject): String {
        val sig = DeviceIdentity.sign(
            seed, JobEngine.canonicalJson(payload).toByteArray(Charsets.UTF_8)
        )
        return Base64.getEncoder().withoutPadding().encodeToString(sig)
    }

    private val mainSeed = seedOf(7)
    private val otherSeed = seedOf(42)
    private val settings = AgtSettings(phoenixPublicKey = pubOf(mainSeed))

    private fun fixture(settings: AgtSettings): Pair<IntakeServer, FakeDesk> {
        val desk = FakeDesk()
        val clock = AtomicLong(1_700_000_000_000L)
        val server = IntakeServer(
            desk = desk,
            loadSettings = { settings },
            hostId = { hostId },
            port = 0,
            nowMs = { clock.get() }
        )
        assertTrue(server.start())
        return server to desk
    }

    private data class HttpResult(val status: Int, val body: String)

    /** One raw HTTP exchange over a fresh socket. */
    private fun exchange(
        port: Int, method: String, path: String,
        headers: Map<String, String> = emptyMap(), body: String = ""
    ): HttpResult {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 10_000
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            val head = StringBuilder()
            head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            head.append("Host: 127.0.0.1\r\n")
            for ((k, v) in headers) head.append(k).append(": ").append(v).append("\r\n")
            if (method == "POST") {
                head.append("Content-Type: application/json\r\n")
                head.append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            }
            head.append("\r\n")
            val out = socket.getOutputStream()
            out.write(head.toString().toByteArray(Charsets.UTF_8))
            out.write(bodyBytes)
            out.flush()
            val input = BufferedInputStream(socket.getInputStream())
            val statusLine = readLine(input)
            val status = statusLine.split(' ')[1].toInt()
            var length = 0
            while (true) {
                val line = readLine(input)
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0 && line.substring(0, colon).trim()
                        .equals("Content-Length", ignoreCase = true)
                ) {
                    length = line.substring(colon + 1).trim().toInt()
                }
            }
            val bytes = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(bytes, read, length - read)
                if (n < 0) break
                read += n
            }
            return HttpResult(status, String(bytes, 0, read, Charsets.UTF_8))
        }
    }

    private fun readLine(input: BufferedInputStream): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString("UTF-8")
    }

    private fun jobEnvelope(seed: ByteArray): String {
        val payload = JsonParser.parseString("""{"command":"echo hi"}""").asJsonObject
        val envelope = JsonObject().apply {
            addProperty("host_id", hostId)
            addProperty("kind", "command")
            add("payload", payload)
            addProperty("signature", signB64(seed, payload))
        }
        return envelope.toString()
    }

    @Test
    fun productionPortIsTheConfigPort() {
        assertEquals(18791, AgtConfig.INTAKE_PORT)
        assertEquals(AgtConfig.INTAKE_PORT, IntakeServer(
            desk = FakeDesk(), loadSettings = { settings }, hostId = { hostId }
        ).port)
    }

    @Test
    fun signedJobPostLandsAndAnswersItsRowId() {
        val (server, desk) = fixture(settings)
        try {
            val result = exchange(
                server.localPort, "POST", "/jobs", body = jobEnvelope(mainSeed)
            )
            assertEquals(200, result.status)
            val id = JsonParser.parseString(result.body).asJsonObject
                .get("id").asString
            assertEquals(1, desk.jobs.size)
            assertEquals("pending", desk.jobs[id]!!.get("status").asString)
        } finally {
            server.stop()
        }
    }

    @Test
    fun forgedJobPostIsRefusedAndInsertsNothing() {
        val (server, desk) = fixture(settings)
        try {
            val result = exchange(
                server.localPort, "POST", "/jobs", body = jobEnvelope(otherSeed)
            )
            assertEquals(403, result.status)
            assertTrue(desk.jobs.isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun signedTelemetryReadAnswersAndUnsignedIsRefused() {
        val (server, desk) = fixture(settings)
        try {
            desk.hostRow = JsonObject().apply {
                addProperty("device_id", hostId)
                add("telemetry", JsonParser.parseString("""{"battery":53}"""))
                addProperty("last_seen", "2026-12-09T12:00:00Z")
            }
            val unsigned = exchange(server.localPort, "GET", "/telemetry")
            assertEquals(403, unsigned.status)
            val signed = JsonObject().apply {
                addProperty("purpose", "telemetry")
                addProperty("ts", nowSec)
            }
            val ok = exchange(
                server.localPort, "GET", "/telemetry",
                headers = mapOf(
                    "X-Agt-Ts" to nowSec.toString(),
                    "X-Agt-Sig" to signB64(mainSeed, signed)
                )
            )
            assertEquals(200, ok.status)
            assertTrue(ok.body.contains("\"battery\":53"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun unknownPathAnswers404() {
        val (server, _) = fixture(settings)
        try {
            val result = exchange(server.localPort, "GET", "/nope")
            assertEquals(404, result.status)
        } finally {
            server.stop()
        }
    }
}
