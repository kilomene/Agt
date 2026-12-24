package com.novainc.agt.intake

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.agent.AgentTrust
import com.novainc.agt.agent.DeviceIdentity
import com.novainc.agt.agent.JobEngine
import com.novainc.agt.core.AgentKey
import com.novainc.agt.core.AgtSettings
import com.novainc.agt.features.FeatureVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The intake door's gate, exercised at the handler level
 * against a fake desk seam with fixed values and a fixed
 * clock: a valid signed job lands as a row, a forged one is
 * refused and inserts nothing, a wrong host is refused, a
 * spec lands only with its hash and its main key signature
 * intact, and the signed reads answer only inside their
 * freshness window under the main key. The socket level is
 * covered by IntakeServerTest.
 *
 * Fixed seeds per key, so every signature below is a real
 * Ed25519 signature over the canonical form, verified by the
 * exact code the job engine and the feature path run.
 */
class IntakeGateTest {

    private val hostId = "agt-test01"
    private val nowSec = 1_700_000_000L

    private class FakeDesk : IntakeDesk {
        val jobs = LinkedHashMap<String, JsonObject>()
        val specs = mutableListOf<JsonObject>()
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
        ): String {
            val id = "spec-${++nextId}"
            specs += JsonObject().apply {
                addProperty("id", id)
                addProperty("host_id", hostId)
                addProperty("spec_version", version)
                add("body", body)
                addProperty("signature", signature)
                addProperty("sha256", sha256)
            }
            return id
        }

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
    private val instinctSeed = seedOf(11)
    private val peerSeed = seedOf(12)

    private val settings = AgtSettings(
        phoenixPublicKey = pubOf(mainSeed),
        agents = listOf(
            AgentKey(
                "phoenix", pubOf(mainSeed), AgentKey.ROLE_MAIN, 0L
            ),
            AgentKey(
                "instinct", pubOf(instinctSeed),
                AgentKey.ROLE_AGENT, 0L
            ),
            AgentKey(
                "peer", pubOf(peerSeed), AgentKey.ROLE_AGENT, 0L
            )
        )
    )

    private class Fixture {
        val desk = FakeDesk()
        val clock = AtomicLong(1_700_000_000_000L)
        /** Verified job insert wakes, the seam AgtRuntime
         * wires to JobEngine.requestPoll. */
        val wakes = AtomicInteger(0)
        lateinit var server: IntakeServer
    }

    private fun fixture(
        onWake: (Fixture) -> Unit = { it.wakes.incrementAndGet() }
    ): Fixture {
        val f = Fixture()
        f.server = IntakeServer(
            desk = f.desk,
            loadSettings = { settings },
            hostId = { hostId },
            port = 0,
            nowMs = { f.clock.get() },
            onVerifiedJobInserted = { onWake(f) }
        )
        return f
    }

    private fun jobEnvelope(
        seed: ByteArray,
        host: String = hostId,
        kind: String = "command",
        payload: JsonObject = JsonParser.parseString(
            """{"command":"echo hi"}"""
        ).asJsonObject
    ): String {
        val envelope = JsonObject().apply {
            addProperty("host_id", host)
            addProperty("kind", kind)
            add("payload", payload)
            addProperty("signature", signB64(seed, payload))
        }
        return envelope.toString()
    }

    private fun readRequest(ts: Long, sig: String?): IntakeServer.Request {
        val headers = HashMap<String, String>()
        headers["x-agt-ts"] = ts.toString()
        if (sig != null) headers["x-agt-sig"] = sig
        return IntakeServer.Request("GET", "/telemetry", headers, "")
    }

    // ---- POST /jobs ----

    @Test
    fun validSignedJobIsInsertedAsPending() {
        val f = fixture()
        val result = f.server.postJob(jobEnvelope(mainSeed))
        assertEquals(200, result.status)
        val id = result.body.get("id").asString
        assertEquals(1, f.desk.jobs.size)
        val row = f.desk.jobs[id]!!
        assertEquals(hostId, row.get("host_id").asString)
        assertEquals("command", row.get("kind").asString)
        assertEquals("pending", row.get("status").asString)
        assertEquals(
            "echo hi", row.getAsJsonObject("payload").get("command").asString
        )
    }

    @Test
    fun verifiedJobInsertWakesTheEngineExactlyOnce() {
        // Dark poll regression: with the screen off the job
        // poll cadence stretches to two minutes, and an
        // intake delivered job rings no Firebase doorbell.
        // The verified insert itself must wake the engine
        // (AgtRuntime wires this seam to
        // JobEngine.requestPoll) so the row is claimed at
        // once instead of at the next dark poll.
        val f = fixture()
        val result = f.server.postJob(jobEnvelope(mainSeed))
        assertEquals(200, result.status)
        assertEquals(1, f.desk.jobs.size)
        assertEquals(1, f.wakes.get())
        val second = f.server.postJob(jobEnvelope(mainSeed))
        assertEquals(200, second.status)
        assertEquals(2, f.wakes.get())
    }

    @Test
    fun refusedJobsNeverWakeTheEngine() {
        val f = fixture()
        assertEquals(403, f.server.postJob(jobEnvelope(otherSeed)).status)
        assertEquals(
            403, f.server.postJob(jobEnvelope(mainSeed, host = "agt-other99")).status
        )
        val unsigned = JsonObject().apply {
            addProperty("host_id", hostId)
            addProperty("kind", "command")
            add("payload", JsonParser.parseString("""{"command":"echo hi"}"""))
        }
        assertEquals(403, f.server.postJob(unsigned.toString()).status)
        assertEquals(400, f.server.postJob("not json").status)
        assertTrue(f.desk.jobs.isEmpty())
        assertEquals(0, f.wakes.get())
    }

    @Test
    fun specInsertDoesNotWakeTheJobPoll() {
        val f = fixture()
        val result = f.server.postSpec(specEnvelope(mainSeed))
        assertEquals(200, result.status)
        assertEquals(1, f.desk.specs.size)
        assertEquals(0, f.wakes.get())
    }

    @Test
    fun wakeFailureDoesNotFailTheInsert() {
        // The row stands before the wake fires. A throwing
        // wake must still answer 200 with the row id, never a
        // 500 the caller would retry into a duplicate job;
        // the scheduled poll is the backstop.
        val f = fixture { throw IllegalStateException("engine asleep") }
        val result = f.server.postJob(jobEnvelope(mainSeed))
        assertEquals(200, result.status)
        assertEquals(1, f.desk.jobs.size)
    }

    @Test
    fun forgedJobIsRefusedAndNothingIsInserted() {
        val f = fixture()
        // Signed by a key no trusted entry holds.
        val result = f.server.postJob(jobEnvelope(otherSeed))
        assertEquals(403, result.status)
        assertEquals(
            "signature does not verify", result.body.get("error").asString
        )
        assertTrue(f.desk.jobs.isEmpty())
    }

    @Test
    fun tamperedPayloadIsRefusedAndNothingIsInserted() {
        val f = fixture()
        val payload = JsonParser.parseString("""{"command":"echo hi"}""").asJsonObject
        val envelope = JsonObject().apply {
            addProperty("host_id", hostId)
            addProperty("kind", "command")
            add("payload", JsonParser.parseString("""{"command":"rm -rf /"}"""))
            addProperty("signature", signB64(mainSeed, payload))
        }
        val result = f.server.postJob(envelope.toString())
        assertEquals(403, result.status)
        assertTrue(f.desk.jobs.isEmpty())
    }

    @Test
    fun wrongHostJobIsRefusedAndNothingIsInserted() {
        val f = fixture()
        val result = f.server.postJob(jobEnvelope(mainSeed, host = "agt-other99"))
        assertEquals(403, result.status)
        assertEquals(
            "host_id is not this phone", result.body.get("error").asString
        )
        assertTrue(f.desk.jobs.isEmpty())
    }

    @Test
    fun unsignedJobIsRefusedAndNothingIsInserted() {
        val f = fixture()
        val envelope = JsonObject().apply {
            addProperty("host_id", hostId)
            addProperty("kind", "command")
            add("payload", JsonParser.parseString("""{"command":"echo hi"}"""))
        }
        val result = f.server.postJob(envelope.toString())
        assertEquals(403, result.status)
        assertEquals("missing signature", result.body.get("error").asString)
        assertTrue(f.desk.jobs.isEmpty())
    }

    // ---- POST /specs ----

    private fun specBody(): JsonObject =
        JsonParser.parseString(
            """{"specVersion":24,"deviceId":"$hostId","specFormat":4}"""
        ).asJsonObject

    private fun specEnvelope(
        seed: ByteArray,
        body: JsonObject = specBody(),
        sha256: String = FeatureVerifier.sha256Hex(body),
        host: String = hostId
    ): String {
        val envelope = JsonObject().apply {
            addProperty("host_id", host)
            addProperty("spec_version", 24)
            add("body", body)
            addProperty("signature", signB64(seed, body))
            addProperty("sha256", sha256)
        }
        return envelope.toString()
    }

    @Test
    fun validSpecIsInserted() {
        val f = fixture()
        val body = specBody()
        val result = f.server.postSpec(specEnvelope(mainSeed, body))
        assertEquals(200, result.status)
        assertEquals(24, result.body.get("spec_version").asLong)
        assertEquals(1, f.desk.specs.size)
        val row = f.desk.specs[0]
        assertEquals(hostId, row.get("host_id").asString)
        assertEquals(FeatureVerifier.sha256Hex(body), row.get("sha256").asString)
    }

    @Test
    fun forgedSpecIsRefusedAndNothingIsInserted() {
        val f = fixture()
        val result = f.server.postSpec(specEnvelope(otherSeed))
        assertEquals(403, result.status)
        assertEquals(
            "signature does not verify under the main key",
            result.body.get("error").asString
        )
        assertTrue(f.desk.specs.isEmpty())
    }

    @Test
    fun specWithWrongHashIsRefusedAndNothingIsInserted() {
        val f = fixture()
        val wrongHash = FeatureVerifier.sha256Hex(
            JsonParser.parseString("""{"specVersion":25}""").asJsonObject
        )
        val result = f.server.postSpec(specEnvelope(mainSeed, sha256 = wrongHash))
        assertEquals(403, result.status)
        assertEquals("hash mismatch", result.body.get("error").asString)
        assertTrue(f.desk.specs.isEmpty())
    }

    @Test
    fun wrongHostSpecIsRefusedAndNothingIsInserted() {
        val f = fixture()
        val result = f.server.postSpec(specEnvelope(mainSeed, host = "agt-other99"))
        assertEquals(403, result.status)
        assertTrue(f.desk.specs.isEmpty())
    }

    // ---- signed reads ----

    @Test
    fun signedJobReadReturnsStatusAndResult() {
        val f = fixture()
        val posted = f.server.postJob(jobEnvelope(mainSeed))
        val id = posted.body.get("id").asString
        // The engine's answer lands on the row, as completeJob writes it.
        f.desk.jobs[id]!!.addProperty("status", "done")
        f.desk.jobs[id]!!.add(
            "result", JsonParser.parseString("""{"exit":0,"stdout":"hi"}""")
        )
        val signed = JsonObject().apply {
            addProperty("job_id", id)
            addProperty("ts", nowSec)
        }
        val result = f.server.getJob(id, readRequest(nowSec, signB64(mainSeed, signed)))
        assertEquals(200, result.status)
        assertEquals("done", result.body.get("status").asString)
        assertEquals(
            "hi", result.body.getAsJsonObject("result").get("stdout").asString
        )
    }

    @Test
    fun unsignedJobReadIsRefused() {
        val f = fixture()
        val posted = f.server.postJob(jobEnvelope(mainSeed))
        val id = posted.body.get("id").asString
        val result = f.server.getJob(id, readRequest(nowSec, null))
        assertEquals(403, result.status)
    }

    @Test
    fun forgedJobReadIsRefused() {
        val f = fixture()
        val posted = f.server.postJob(jobEnvelope(mainSeed))
        val id = posted.body.get("id").asString
        val signed = JsonObject().apply {
            addProperty("job_id", id)
            addProperty("ts", nowSec)
        }
        val result = f.server.getJob(
            id, readRequest(nowSec, signB64(otherSeed, signed))
        )
        assertEquals(403, result.status)
    }

    @Test
    fun staleJobReadIsRefused() {
        val f = fixture()
        val posted = f.server.postJob(jobEnvelope(mainSeed))
        val id = posted.body.get("id").asString
        val stale = nowSec - 301
        val signed = JsonObject().apply {
            addProperty("job_id", id)
            addProperty("ts", stale)
        }
        val result = f.server.getJob(
            id, readRequest(stale, signB64(mainSeed, signed))
        )
        assertEquals(403, result.status)
        assertEquals("stale timestamp", result.body.get("error").asString)
    }

    @Test
    fun signedTelemetryReadReturnsTheHostRow() {
        val f = fixture()
        f.desk.hostRow = JsonObject().apply {
            addProperty("device_id", hostId)
            add("telemetry", JsonParser.parseString("""{"battery":53}"""))
            addProperty("last_seen", "2026-12-09T12:00:00Z")
        }
        val signed = JsonObject().apply {
            addProperty("purpose", "telemetry")
            addProperty("ts", nowSec)
        }
        val result = f.server.getTelemetry(
            readRequest(nowSec, signB64(mainSeed, signed))
        )
        assertEquals(200, result.status)
        assertEquals(
            53, result.body.getAsJsonObject("telemetry").get("battery").asInt
        )
        assertEquals(
            "2026-12-09T12:00:00Z", result.body.get("last_seen").asString
        )
    }

    @Test
    fun unsignedTelemetryReadIsRefused() {
        val f = fixture()
        f.desk.hostRow = JsonObject()
        val result = f.server.getTelemetry(readRequest(nowSec, null))
        assertEquals(403, result.status)
    }

    @Test
    fun mainPublicKeyIsTheSettingsMainKey() {
        // The gate's trust root is AgentTrust.mainPublicKey over
        // the loaded settings: the paired main key when there is
        // one, the baked key otherwise. The fixture's settings
        // pair the main key from the legacy field alone.
        assertEquals(pubOf(mainSeed), AgentTrust.mainPublicKey(settings))
    }

    // ---- agent scoped reads ----

    private fun jobRead(id: String, seed: ByteArray): IntakeServer.Result {
        val signed = JsonObject().apply {
            addProperty("job_id", id)
            addProperty("ts", nowSec)
        }
        return fixtureServer.getJob(
            id, readRequest(nowSec, signB64(seed, signed))
        )
    }

    private lateinit var fixtureServer: IntakeServer

    @Test
    fun admittedAgentReadsItsOwnJobResult() {
        val f = fixture(); fixtureServer = f.server
        val posted = f.server.postJob(jobEnvelope(instinctSeed))
        assertEquals(200, posted.status)
        val id = posted.body.get("id").asString
        f.desk.jobs[id]!!.addProperty("status", "done")
        val result = jobRead(id, instinctSeed)
        assertEquals(200, result.status)
        assertEquals("done", result.body.get("status").asString)
    }

    @Test
    fun peerAgentCannotReadAnotherAgentJob() {
        val f = fixture(); fixtureServer = f.server
        val posted = f.server.postJob(jobEnvelope(instinctSeed))
        val id = posted.body.get("id").asString
        val result = jobRead(id, peerSeed)
        assertEquals(403, result.status)
        assertEquals(
            "job belongs to another agent",
            result.body.get("error").asString
        )
    }

    @Test
    fun mainReadsAnyAgentJob() {
        val f = fixture(); fixtureServer = f.server
        val posted = f.server.postJob(jobEnvelope(instinctSeed))
        val id = posted.body.get("id").asString
        assertEquals(200, jobRead(id, mainSeed).status)
    }

    @Test
    fun admittedAgentCannotReadMainJob() {
        val f = fixture(); fixtureServer = f.server
        val posted = f.server.postJob(jobEnvelope(mainSeed))
        val id = posted.body.get("id").asString
        assertEquals(403, jobRead(id, instinctSeed).status)
    }

    @Test
    fun payloadNamingAnotherAgentGrantsNothing() {
        val f = fixture(); fixtureServer = f.server
        val payload = JsonParser.parseString(
            """{"command":"echo hi","agent":"instinct"}"""
        ).asJsonObject
        val posted = f.server.postJob(
            jobEnvelope(peerSeed, payload = payload)
        )
        val id = posted.body.get("id").asString
        assertEquals(403, jobRead(id, instinctSeed).status)
        assertEquals(200, jobRead(id, peerSeed).status)
    }

    @Test
    fun unknownSignerCannotReadAnyJob() {
        val f = fixture(); fixtureServer = f.server
        val posted = f.server.postJob(jobEnvelope(instinctSeed))
        val id = posted.body.get("id").asString
        assertEquals(403, jobRead(id, otherSeed).status)
    }

    @Test
    fun admittedAgentCannotReadTelemetry() {
        val f = fixture()
        f.desk.hostRow = JsonObject()
        val signed = JsonObject().apply {
            addProperty("purpose", "telemetry")
            addProperty("ts", nowSec)
        }
        val result = f.server.getTelemetry(
            readRequest(nowSec, signB64(instinctSeed, signed))
        )
        assertEquals(403, result.status)
        assertEquals(
            "telemetry is main agent only",
            result.body.get("error").asString
        )
    }
}
