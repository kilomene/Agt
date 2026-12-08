package com.novainc.agt.legs

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * The desk client against a fake local server that speaks the
 * PocketBase shapes the stage 1 bundle proved: superuser auth,
 * record lists with filters, record create, read and patch for
 * hosts, jobs and feature_specs. The fake keeps real state, so
 * submit, poll, claim, complete and read back are exercised as a
 * flow, not as isolated stubs.
 */
class PocketBaseLegTest {

    private val gson = Gson()
    private lateinit var server: HttpServer
    private lateinit var leg: PocketBaseLeg

    private val hosts = mutableListOf<JsonObject>()
    private val jobs = LinkedHashMap<String, JsonObject>()
    private val specs = mutableListOf<JsonObject>()
    private val ids = AtomicInteger(0)

    @Volatile
    private var failJobs = false

    @Volatile
    private var failSpecs = false

    @Before
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api") { exchange -> handle(exchange) }
        server.start()
        leg = PocketBaseLeg(
            baseUrl = "http://127.0.0.1:${server.address.port}",
            credentialProvider = {
                PocketBaseLeg.Credentials("desk@agt.local", "test-secret")
            },
            availability = { true }
        )
    }

    @After
    fun stopServer() {
        server.stop(0)
    }

    // ---- the fake desk -------------------------------------------

    private fun handle(exchange: HttpExchange) {
        try {
            val path = exchange.requestURI.path
            val bodyText = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val body = if (bodyText.isBlank()) JsonObject()
            else JsonParser.parseString(bodyText).asJsonObject
            when {
                path == "/api/health" ->
                    respond(exchange, 200, JsonObject().apply {
                        addProperty("message", "ok")
                    })
                path == "/api/collections/_superusers/auth-with-password" -> {
                    if (body.get("identity")?.asString == "desk@agt.local" &&
                        body.get("password")?.asString == "test-secret"
                    ) {
                        respond(exchange, 200, JsonObject().apply {
                            addProperty("token", "test-token")
                        })
                    } else {
                        respond(exchange, 403, JsonObject().apply {
                            addProperty("message", "forbidden")
                        })
                    }
                }
                exchange.requestHeaders.getFirst("Authorization") != "test-token" ->
                    respond(exchange, 403, JsonObject().apply {
                        addProperty("message", "forbidden")
                    })
                path == "/api/collections" ->
                    respond(exchange, 200, listResponse(
                        listOf("hosts", "jobs", "feature_specs").map { name ->
                            JsonObject().apply { addProperty("name", name) }
                        }
                    ))
                path.startsWith("/api/collections/") ->
                    handleRecords(exchange, path, body)
                else -> respond(exchange, 404, JsonObject())
            }
        } catch (e: Exception) {
            respond(exchange, 500, JsonObject().apply {
                addProperty("message", e.message ?: "fake server error")
            })
        }
    }

    private fun handleRecords(exchange: HttpExchange, path: String, body: JsonObject) {
        val parts = path.removePrefix("/api/collections/").split("/")
        val collection = parts[0]
        val recordId = parts.getOrNull(2)
        val query = parseQuery(exchange.requestURI.rawQuery)
        when (collection) {
            "jobs" -> if (failJobs) {
                respond(exchange, 500, JsonObject().apply {
                    addProperty("message", "jobs are down")
                })
                return
            }
            "feature_specs" -> if (failSpecs) {
                respond(exchange, 500, JsonObject().apply {
                    addProperty("message", "specs are down")
                })
                return
            }
        }
        when (exchange.requestMethod) {
            "GET" -> {
                if (recordId != null) {
                    val row = when (collection) {
                        "jobs" -> synchronized(jobs) { jobs[recordId] }
                        else -> null
                    }
                    if (row == null) respond(exchange, 404, JsonObject())
                    else respond(exchange, 200, row)
                    return
                }
                val filter = query["filter"] ?: ""
                val rows: List<JsonObject> = when (collection) {
                    "hosts" -> synchronized(hosts) {
                        hosts.filter { hostMatches(it, filter) }.map { it }
                    }
                    "jobs" -> synchronized(jobs) {
                        jobs.values.filter { jobMatches(it, filter) }.map { it }
                    }
                    "feature_specs" -> synchronized(specs) {
                        specs.filter { specMatches(it, filter) }
                            .sortedByDescending {
                                it.get("spec_version")?.asLong ?: 0L
                            }
                            .map { it }
                    }
                    else -> emptyList()
                }
                val perPage = query["perPage"]?.toIntOrNull() ?: 100
                respond(exchange, 200, listResponse(rows.take(perPage)))
            }
            "POST" -> {
                val row = body.deepCopy()
                row.addProperty("id", "rec-" + ids.incrementAndGet())
                when (collection) {
                    "hosts" -> synchronized(hosts) { hosts.add(row) }
                    "jobs" -> synchronized(jobs) { jobs[row.get("id").asString] = row }
                    "feature_specs" -> synchronized(specs) { specs.add(row) }
                }
                respond(exchange, 200, row)
            }
            "PATCH" -> {
                val row = when (collection) {
                    "hosts" -> synchronized(hosts) {
                        hosts.firstOrNull { it.get("id")?.asString == recordId }
                    }
                    "jobs" -> synchronized(jobs) { jobs[recordId] }
                    else -> null
                }
                if (row == null) {
                    respond(exchange, 404, JsonObject())
                    return
                }
                synchronized(row) {
                    for ((key, value) in body.entrySet()) row.add(key, value)
                }
                respond(exchange, 200, row)
            }
            else -> respond(exchange, 405, JsonObject())
        }
    }

    private fun hostMatches(row: JsonObject, filter: String): Boolean {
        val device = Regex("device_id='([^']*)'").find(filter)?.groupValues?.get(1)
        if (device != null) return row.get("device_id")?.asString == device
        val id = Regex("id='([^']*)'").find(filter)?.groupValues?.get(1)
        if (id != null) return row.get("id")?.asString == id
        return true
    }

    private fun jobMatches(row: JsonObject, filter: String): Boolean {
        val host = Regex("host_id='([^']*)'").find(filter)?.groupValues?.get(1)
        if (host != null && row.get("host_id")?.asString != host) return false
        if (filter.contains("status='pending'")) {
            val status = row.get("status")?.asString
            if (status != "pending" && status != "queued") return false
        }
        return true
    }

    private fun specMatches(row: JsonObject, filter: String): Boolean {
        val host = Regex("host_id='([^']*)'").find(filter)?.groupValues?.get(1)
        if (host != null && row.get("host_id")?.asString != host) return false
        val version = Regex("spec_version=(\\d+)").find(filter)?.groupValues?.get(1)
        if (version != null) {
            return row.get("spec_version")?.asLong == version.toLong()
        }
        return true
    }

    private fun listResponse(rows: List<JsonObject>): JsonObject {
        val items = JsonArray()
        rows.forEach { items.add(it) }
        return JsonObject().apply {
            addProperty("page", 1)
            addProperty("perPage", rows.size)
            addProperty("totalItems", rows.size)
            add("items", items)
        }
    }

    private fun parseQuery(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return raw.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx < 0) null
            else URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        }.toMap()
    }

    private fun respond(exchange: HttpExchange, code: Int, body: JsonObject) {
        val bytes = gson.toJson(body).toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    // ---- tests -----------------------------------------------------

    @Test
    fun collectionsVerifyAgainstTheFakeDesk() {
        assertTrue(leg.verifyCollections())
        assertTrue(leg.health())
    }

    @Test
    fun jobSubmitPollClaimCompleteAndResultRead() = runBlocking {
        val payload = JsonObject().apply { addProperty("command", "echo hi") }
        val submitted = leg.submitJob("agt-test", "command", payload, "sig-1")
        val jobId = submitted.get("id").asString
        assertEquals("pending", submitted.get("status").asString)
        assertEquals("sig-1", submitted.get("signature").asString)

        val polled = leg.pollJobs("agt-test")
        assertEquals(1, polled.size)
        assertEquals(jobId, polled[0].get("id").asString)
        assertEquals(
            "echo hi",
            polled[0].getAsJsonObject("payload").get("command").asString
        )

        assertTrue(leg.claimJob(jobId))
        // A second claim finds the row no longer pending.
        assertFalse(leg.claimJob(jobId))
        assertTrue(leg.pollJobs("agt-test").isEmpty())

        val result = JsonObject().apply {
            addProperty("exit", 0)
            addProperty("stdout", "hi")
        }
        leg.completeJob(jobId, result)
        val readBack = leg.fetchJob(jobId)
        assertEquals("done", readBack.get("status").asString)
        assertEquals(
            "hi",
            readBack.getAsJsonObject("result").get("stdout").asString
        )
    }

    @Test
    fun jobFailWritesTheErrorResult() = runBlocking {
        val submitted = leg.submitJob(
            "agt-test", "command", JsonObject(), "sig-2"
        )
        val jobId = submitted.get("id").asString
        assertTrue(leg.claimJob(jobId))
        leg.failJob(jobId, "it broke")
        val readBack = leg.fetchJob(jobId)
        assertEquals("failed", readBack.get("status").asString)
        assertEquals(
            "it broke",
            readBack.getAsJsonObject("result").get("error").asString
        )
    }

    @Test
    fun hostUpsertCreatesOnceThenUpdatesAndHeartbeatLands() = runBlocking {
        val telemetry = JsonObject().apply { addProperty("battery", 82) }
        val first = leg.upsertHost("agt-test", "AGT host agt-test", "pubkey", telemetry)
        val second = leg.upsertHost("agt-test", "AGT host agt-test", "pubkey", telemetry)
        assertEquals(first, second)
        synchronized(hosts) { assertEquals(1, hosts.size) }

        val fresher = JsonObject().apply { addProperty("battery", 79) }
        leg.heartbeat(first, fresher)
        synchronized(hosts) {
            assertEquals(79, hosts[0].getAsJsonObject("telemetry")
                .get("battery").asInt)
            assertTrue(hosts[0].has("last_seen"))
        }
        // The device id resolves to the same row as the record id.
        leg.heartbeat("agt-test", telemetry)
        synchronized(hosts) { assertEquals(1, hosts.size) }
    }

    @Test
    fun featureSpecsFetchByVersionLatestAndRecent() {
        fun spec(version: Long): JsonObject = JsonObject().apply {
            addProperty("id", "spec-$version")
            addProperty("host_id", "agt-test")
            addProperty("spec_version", version)
            add("body", JsonObject().apply {
                addProperty("specVersion", version)
            })
            addProperty("signature", "sig-$version")
            addProperty("sha256", "sha-$version")
        }
        synchronized(specs) {
            specs.add(spec(1))
            specs.add(spec(3))
            specs.add(spec(2))
        }
        val one = leg.fetchFeatureSpec("agt-test", 2)
        assertEquals(2L, one?.version)
        assertEquals("sig-2", one?.signatureB64)
        assertEquals("sha-2", one?.sha256Hex)
        assertTrue(one?.bodyJson?.contains("\"specVersion\":2") == true)

        assertEquals(3L, leg.fetchLatestFeatureSpec("agt-test")?.version)
        assertEquals(
            listOf(3L, 2L),
            leg.fetchRecentFeatureSpecs("agt-test", 2).map { it.version }
        )
        assertNull(leg.fetchFeatureSpec("agt-other", 2))
    }

    @Test
    fun deskErrorsThrowForJobsAndDegradeForSpecs() = runBlocking {
        failJobs = true
        val pollError = assertThrows(IllegalStateException::class.java) {
            runBlocking { leg.pollJobs("agt-test") }
        }
        assertTrue(pollError.message?.contains("500") == true)
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                leg.submitJob("agt-test", "command", JsonObject(), "sig")
            }
        }
        failJobs = false

        failSpecs = true
        // Spec fetches follow the transport contract: failure is
        // unavailable (null or empty), never an exception.
        assertNull(leg.fetchLatestFeatureSpec("agt-test"))
        assertTrue(leg.fetchRecentFeatureSpecs("agt-test", 5).isEmpty())
        failSpecs = false
    }
}
