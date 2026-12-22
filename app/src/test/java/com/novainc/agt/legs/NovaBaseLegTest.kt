package com.novainc.agt.legs

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.core.Deployment
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * The desk client against a fake local server that speaks the
 * NovaBase shapes the stage 1 bundle proved: superuser auth,
 * record lists with filters, record create, read and patch for
 * hosts, jobs and feature_specs. The fake keeps real state, so
 * submit, poll, claim, complete and read back are exercised as a
 * flow, not as isolated stubs.
 *
 * The fake is a raw socket server written for this test: the
 * Android unit test classpath has no jdk.httpserver module, so
 * com.sun.net.httpserver is not available here. Only java.net
 * and java.io are used, which the unit test runtime always has.
 */
class NovaBaseLegTest {

    private val gson = Gson()
    private lateinit var server: FakeDeskServer
    private lateinit var leg: NovaBaseLeg

    private val hosts = mutableListOf<JsonObject>()
    private val jobs = LinkedHashMap<String, JsonObject>()
    private val specs = mutableListOf<JsonObject>()
    private val deployments = mutableListOf<JsonObject>()
    private val deploymentLogs = mutableListOf<JsonObject>()
    private val ids = AtomicInteger(0)

    @Volatile
    private var failJobs = false

    @Volatile
    private var failSpecs = false

    @Volatile
    private var lastJobsSort: String? = null

    @Volatile
    private var failDeployments = false

    /** Last list query per collection, and request counts by
     * method and collection, so query shape and cache
     * behaviour are asserted, not assumed. */
    private val lastListQuery = mutableMapOf<String, Map<String, String>>()
    private val requestCounts = mutableMapOf<String, Int>()

    private fun countOf(method: String, collection: String): Int =
        synchronized(requestCounts) {
            requestCounts["$method $collection"] ?: 0
        }

    @Before
    fun startServer() {
        server = FakeDeskServer { request -> handle(request) }
        server.start()
        leg = NovaBaseLeg(
            baseUrl = "http://127.0.0.1:${server.port}",
            credentialProvider = {
                NovaBaseLeg.Credentials("desk@agt.local", "test-secret")
            },
            availability = { true }
        )
    }

    @After
    fun stopServer() {
        server.stop()
    }

    // ---- the fake desk transport ---------------------------------

    private class FakeRequest(
        val method: String,
        val path: String,
        val rawQuery: String?,
        private val headers: Map<String, String>,
        val bodyText: String
    ) {
        fun header(name: String): String? = headers[name.lowercase()]
    }

    private class FakeResponse(val code: Int, val bodyText: String)

    private class FakeDeskServer(
        private val handler: (FakeRequest) -> FakeResponse
    ) {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

        @Volatile
        private var running = false

        val port: Int get() = socket.localPort

        fun start() {
            running = true
            Thread {
                while (running) {
                    try {
                        val conn = socket.accept()
                        Thread { serve(conn) }
                            .apply { isDaemon = true }
                            .start()
                    } catch (e: Exception) {
                        if (!running) break
                    }
                }
            }.apply { isDaemon = true }.start()
        }

        fun stop() {
            running = false
            try {
                socket.close()
            } catch (e: Exception) {
            }
        }

        private fun serve(conn: Socket) {
            try {
                val request = readRequest(BufferedInputStream(conn.getInputStream()))
                val response = if (request == null) {
                    FakeResponse(400, "{}")
                } else {
                    try {
                        handler(request)
                    } catch (e: Exception) {
                        FakeResponse(500, "{}")
                    }
                }
                writeResponse(conn, response)
            } catch (e: Exception) {
                // A broken connection is not a test failure; the
                // client side reports its own errors.
            } finally {
                try {
                    conn.close()
                } catch (e: Exception) {
                }
            }
        }

        private fun readRequest(input: BufferedInputStream): FakeRequest? {
            val headerBytes = readHeaderBlock(input) ?: return null
            val lines = headerBytes.toString(Charsets.ISO_8859_1)
                .split("\r\n")
            val requestLine = lines.firstOrNull()?.split(" ") ?: return null
            if (requestLine.size < 2) return null
            val headers = mutableMapOf<String, String>()
            var contentLength = 0
            var chunked = false
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx < 0) continue
                val name = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                headers[name] = value
                if (name == "content-length") {
                    contentLength = value.toIntOrNull() ?: 0
                }
                if (name == "transfer-encoding" &&
                    value.contains("chunked", ignoreCase = true)
                ) {
                    chunked = true
                }
            }
            val bodyBytes = when {
                chunked -> readChunked(input)
                contentLength > 0 -> readExactly(input, contentLength)
                else -> ByteArray(0)
            }
            val target = requestLine[1]
            val q = target.indexOf('?')
            val path = if (q < 0) target else target.substring(0, q)
            val rawQuery = if (q < 0) null else target.substring(q + 1)
            return FakeRequest(
                requestLine[0], path, rawQuery, headers,
                bodyBytes.toString(Charsets.UTF_8)
            )
        }

        private fun readHeaderBlock(input: InputStream): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            var matched = 0
            val terminator = byteArrayOf(13, 10, 13, 10)
            while (true) {
                val b = input.read()
                if (b < 0) return if (out.size() == 0) null else out.toByteArray()
                out.write(b)
                matched = if (b.toByte() == terminator[matched]) matched + 1 else 0
                if (matched == terminator.size) return out.toByteArray()
                if (out.size() > 64 * 1024) return out.toByteArray()
            }
        }

        private fun readExactly(input: InputStream, count: Int): ByteArray {
            val buf = ByteArray(count)
            var read = 0
            while (read < count) {
                val n = input.read(buf, read, count - read)
                if (n < 0) break
                read += n
            }
            return if (read == count) buf else buf.copyOf(read)
        }

        private fun readChunked(input: BufferedInputStream): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            while (true) {
                val sizeLine = readLine(input) ?: break
                val size = sizeLine.trim().split(";")[0]
                    .toIntOrNull(16) ?: break
                if (size == 0) {
                    // Trailer lines end with a blank line.
                    while (true) {
                        val line = readLine(input)
                        if (line.isNullOrEmpty()) break
                    }
                    break
                }
                out.write(readExactly(input, size))
                readLine(input) // trailing CRLF after the chunk
            }
            return out.toByteArray()
        }

        private fun readLine(input: InputStream): String? {
            val out = java.io.ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (out.size() == 0) null else out.toString("ISO-8859-1")
                if (b == 10) break
                if (b != 13) out.write(b)
            }
            return out.toString("ISO-8859-1")
        }

        private fun writeResponse(conn: Socket, response: FakeResponse) {
            val bytes = response.bodyText.toByteArray(Charsets.UTF_8)
            val reason = when (response.code) {
                200 -> "OK"
                400 -> "Bad Request"
                403 -> "Forbidden"
                404 -> "Not Found"
                405 -> "Method Not Allowed"
                500 -> "Internal Server Error"
                else -> "Status"
            }
            val head = "HTTP/1.1 ${response.code} $reason\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            val out = conn.getOutputStream()
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.write(bytes)
            out.flush()
        }
    }

    // ---- the fake desk -------------------------------------------

    private fun handle(request: FakeRequest): FakeResponse {
        try {
            val path = request.path
            val bodyText = request.bodyText
            val body = if (bodyText.isBlank()) JsonObject()
            else JsonParser.parseString(bodyText).asJsonObject
            return when {
                path == "/api/health" ->
                    respond(200, JsonObject().apply {
                        addProperty("message", "ok")
                    })
                path == "/api/collections/_superusers/auth-with-password" -> {
                    if (body.get("identity")?.asString == "desk@agt.local" &&
                        body.get("password")?.asString == "test-secret"
                    ) {
                        respond(200, JsonObject().apply {
                            addProperty("token", "test-token")
                        })
                    } else {
                        respond(403, JsonObject().apply {
                            addProperty("message", "forbidden")
                        })
                    }
                }
                request.header("Authorization") != "test-token" ->
                    respond(403, JsonObject().apply {
                        addProperty("message", "forbidden")
                    })
                path == "/api/collections" ->
                    respond(200, listResponse(
                        listOf(
                            "hosts", "jobs", "feature_specs",
                            "deployments", "deployment_logs"
                        ).map { name ->
                            JsonObject().apply { addProperty("name", name) }
                        },
                        skipTotal = parseQuery(request.rawQuery)
                            .containsKey("skipTotal")
                    ))
                path.startsWith("/api/collections/") ->
                    handleRecords(request, path, body)
                else -> respond(404, JsonObject())
            }
        } catch (e: Exception) {
            return respond(500, JsonObject().apply {
                addProperty("message", e.message ?: "fake server error")
            })
        }
    }

    private fun handleRecords(
        request: FakeRequest,
        path: String,
        body: JsonObject
    ): FakeResponse {
        val parts = path.removePrefix("/api/collections/").split("/")
        val collection = parts[0]
        val recordId = parts.getOrNull(2)
        val query = parseQuery(request.rawQuery)
        synchronized(requestCounts) {
            val key = request.method + " " + collection
            requestCounts[key] = (requestCounts[key] ?: 0) + 1
        }
        if (request.method == "GET" && recordId == null) {
            synchronized(lastListQuery) {
                lastListQuery[collection] = query
            }
        }
        when (collection) {
            "jobs" -> if (failJobs) {
                return respond(500, JsonObject().apply {
                    addProperty("message", "jobs are down")
                })
            }
            "feature_specs" -> if (failSpecs) {
                return respond(500, JsonObject().apply {
                    addProperty("message", "specs are down")
                })
            }
            "deployments", "deployment_logs" -> if (failDeployments) {
                return respond(500, JsonObject().apply {
                    addProperty("message", "deployments are down")
                })
            }
        }
        return when (request.method) {
            "GET" -> {
                if (recordId != null) {
                    val row = when (collection) {
                        "jobs" -> synchronized(jobs) { jobs[recordId] }
                        else -> null
                    }
                    if (row == null) respond(404, JsonObject())
                    else respond(200, project(row, query["fields"]))
                } else {
                    val filter = query["filter"] ?: ""
                    val sort = query["sort"]
                    if (collection == "jobs") lastJobsSort = sort
                    // The real desk refuses a list whose sort names
                    // a field the collection schema does not carry,
                    // with the generic 400 body below. The fake
                    // must do the same, or a bad sort passes here
                    // and strands jobs only on the phone, as
                    // "+created" did on 1.7.5.
                    if (sort != null && !sortFieldsValid(collection, sort)) {
                        return respond(400, JsonObject().apply {
                            add("data", JsonObject())
                            addProperty(
                                "message",
                                "Something went wrong while processing your request."
                            )
                            addProperty("status", 400)
                        })
                    }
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
                        "deployments" -> synchronized(deployments) {
                            deployments.filter {
                                deploymentMatches(it, filter)
                            }.map { it }
                        }
                        "deployment_logs" -> synchronized(deploymentLogs) {
                            deploymentLogs.filter {
                                deploymentMatches(it, filter)
                            }.map { it }
                        }
                        else -> emptyList()
                    }
                    val perPage = query["perPage"]?.toIntOrNull() ?: 100
                    respond(200, listResponse(
                        rows.take(perPage).map {
                            project(it, query["fields"])
                        },
                        skipTotal = query.containsKey("skipTotal")
                    ))
                }
            }
            "POST" -> {
                val row = body.deepCopy()
                row.addProperty("id", "rec-" + ids.incrementAndGet())
                when (collection) {
                    "hosts" -> synchronized(hosts) { hosts.add(row) }
                    "jobs" -> synchronized(jobs) { jobs[row.get("id").asString] = row }
                    "feature_specs" -> synchronized(specs) { specs.add(row) }
                    "deployments" -> synchronized(deployments) {
                        deployments.add(row)
                    }
                    "deployment_logs" -> synchronized(deploymentLogs) {
                        deploymentLogs.add(row)
                    }
                }
                respond(200, project(row, query["fields"]))
            }
            "PATCH" -> {
                val row = when (collection) {
                    "hosts" -> synchronized(hosts) {
                        hosts.firstOrNull { it.get("id")?.asString == recordId }
                    }
                    "jobs" -> synchronized(jobs) { jobs[recordId] }
                    "deployments" -> synchronized(deployments) {
                        deployments.firstOrNull {
                            it.get("id")?.asString == recordId
                        }
                    }
                    else -> null
                }
                if (row == null) {
                    respond(404, JsonObject())
                } else {
                    synchronized(row) {
                        for ((key, value) in body.entrySet()) row.add(key, value)
                    }
                    respond(200, project(row, query["fields"]))
                }
            }
            "DELETE" -> {
                val removed = when (collection) {
                    "deployments" -> synchronized(deployments) {
                        deployments.removeAll {
                            it.get("id")?.asString == recordId
                        }
                    }
                    else -> false
                }
                if (removed) FakeResponse(204, "") else respond(404, JsonObject())
            }
            else -> respond(405, JsonObject())
        }
    }

    /** The desk schema's real fields per collection, from the
     * stage 1 bundle migrations. No collection carries created
     * or updated, so a sort on either is refused by the desk. */
    private fun sortFieldsValid(collection: String, sort: String): Boolean {
        val known = when (collection) {
            "hosts" -> setOf(
                "id", "device_id", "name", "telemetry", "last_seen"
            )
            "jobs" -> setOf(
                "id", "host_id", "kind", "payload", "status",
                "signature", "result"
            )
            "feature_specs" -> setOf(
                "id", "host_id", "spec_version", "body", "signature",
                "sha256"
            )
            "deployments" -> setOf(
                "id", "host_id", "deployment_id", "name", "kind",
                "source", "command", "workdir", "env", "port",
                "auto_restart", "battery_guard", "status", "created_at",
                "slug", "owner", "secrets", "deleted_at",
                "deleted_window_days"
            )
            "deployment_logs" -> setOf(
                "id", "host_id", "deployment_id", "line"
            )
            else -> return false
        }
        return sort.split(",").all { raw ->
            val field = raw.trim().trimStart('-', '+')
            field.isNotEmpty() && field in known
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

    private fun deploymentMatches(row: JsonObject, filter: String): Boolean {
        val host = Regex("host_id='([^']*)'").find(filter)?.groupValues?.get(1)
        if (host != null && row.get("host_id")?.asString != host) return false
        val dep = Regex("deployment_id='([^']*)'").find(filter)
            ?.groupValues?.get(1)
        if (dep != null && row.get("deployment_id")?.asString != dep) {
            return false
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

    private fun listResponse(
        rows: List<JsonObject>,
        skipTotal: Boolean = false
    ): JsonObject {
        val items = JsonArray()
        rows.forEach { items.add(it) }
        return JsonObject().apply {
            addProperty("page", 1)
            addProperty("perPage", rows.size)
            if (!skipTotal) {
                addProperty("totalItems", rows.size)
                addProperty("totalPages", 1)
            }
            add("items", items)
        }
    }

    /** The desk fields projection: only the named fields ride
     * the response. No fields parameter means the whole row. */
    private fun project(row: JsonObject, fields: String?): JsonObject {
        if (fields.isNullOrBlank()) return row
        val out = JsonObject()
        for (name in fields.split(",")) {
            val key = name.trim()
            row.get(key)?.let { out.add(key, it) }
        }
        return out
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

    private fun respond(code: Int, body: JsonObject): FakeResponse {
        return FakeResponse(code, gson.toJson(body))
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
    fun pollJobsSendsNoSortTheDeskWouldRefuse() = runBlocking {
        val payload = JsonObject().apply { addProperty("command", "echo hi") }
        leg.submitJob("agt-test", "command", payload, "sig-1")
        val polled = leg.pollJobs("agt-test")
        assertEquals(1, polled.size)
        // The desk schema carries no created field: a sort on it
        // is refused with HTTP 400, which stranded every job on
        // 1.7.5 while the phone looked alive. The poll must reach
        // the desk with no sort at all.
        assertNull(lastJobsSort)
    }

    @Test
    fun sortOnUnknownFieldIsRefusedLikeTheRealDesk() {
        assertFalse(sortFieldsValid("jobs", "+created"))
        assertFalse(sortFieldsValid("jobs", "created"))
        assertFalse(sortFieldsValid("jobs", "-created"))
        assertTrue(sortFieldsValid("jobs", "host_id"))
        assertTrue(sortFieldsValid("feature_specs", "-spec_version"))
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

    private fun deployment(id: String, status: String = "running"): Deployment =
        Deployment(
            id = id,
            name = "web",
            kind = "git",
            source = "https://example.com/r.git",
            command = "run.sh",
            workdir = "/srv/web",
            env = mapOf("A" to "1"),
            port = 8080,
            status = status,
            slug = "web"
        )

    @Test
    fun deploymentUpsertCreatesThenUpdatesAndListsIds() = runBlocking {
        leg.upsertDeployment("agt-test", deployment("dep-1"))
        leg.upsertDeployment("agt-test", deployment("dep-1", status = "stopped"))
        synchronized(deployments) {
            assertEquals(1, deployments.size)
            val row = deployments[0]
            assertEquals("stopped", row.get("status").asString)
            assertEquals("agt-test", row.get("host_id").asString)
            assertEquals("dep-1", row.get("deployment_id").asString)
            assertEquals("web", row.get("name").asString)
            assertEquals("git", row.get("kind").asString)
            assertEquals("run.sh", row.get("command").asString)
            assertEquals("/srv/web", row.get("workdir").asString)
            assertEquals(8080, row.get("port").asInt)
            assertEquals(
                "1", row.getAsJsonObject("env").get("A").asString
            )
            assertTrue(row.get("auto_restart").asBoolean)
            assertFalse(row.get("battery_guard").asBoolean)
            assertEquals("web", row.get("slug").asString)
        }
        assertEquals(setOf("dep-1"), leg.listDeploymentIds("agt-test"))

        leg.upsertDeployment("agt-test", deployment("dep-2"))
        assertEquals(
            setOf("dep-1", "dep-2"), leg.listDeploymentIds("agt-test")
        )
        // Another host's rows are not listed for this host.
        assertTrue(leg.listDeploymentIds("agt-other").isEmpty())
    }

    @Test
    fun deploymentDeleteRemovesTheRowAndReports() = runBlocking {
        leg.upsertDeployment("agt-test", deployment("dep-1"))
        assertTrue(leg.deleteDeployment("agt-test", "dep-1"))
        assertTrue(leg.listDeploymentIds("agt-test").isEmpty())
        synchronized(deployments) { assertTrue(deployments.isEmpty()) }
        // A second delete is a no-op that reports false, not an
        // error: the ghost reconciliation relies on that shape.
        assertFalse(leg.deleteDeployment("agt-test", "dep-1"))
        // A row owned by another host is not this host's to delete.
        leg.upsertDeployment("agt-other", deployment("dep-1"))
        assertFalse(leg.deleteDeployment("agt-test", "dep-1"))
        assertEquals(setOf("dep-1"), leg.listDeploymentIds("agt-other"))
    }

    @Test
    fun logUploadWritesLinesScopedToHostAndDeployment() = runBlocking {
        leg.uploadLogs("agt-test", "dep-1", listOf("one", "two"))
        // An empty batch writes nothing.
        leg.uploadLogs("agt-test", "dep-1", emptyList())
        leg.uploadLogs("agt-test", "dep-2", listOf("three"))
        synchronized(deploymentLogs) {
            assertEquals(3, deploymentLogs.size)
            assertEquals("one", deploymentLogs[0].get("line").asString)
            assertEquals(
                "dep-1", deploymentLogs[0].get("deployment_id").asString
            )
            assertEquals(
                "agt-test", deploymentLogs[0].get("host_id").asString
            )
            assertEquals("two", deploymentLogs[1].get("line").asString)
            assertEquals("three", deploymentLogs[2].get("line").asString)
            assertEquals(
                "dep-2", deploymentLogs[2].get("deployment_id").asString
            )
        }
    }

    @Test
    fun deploymentErrorsThrowWithTheDeskStatus() = runBlocking {
        failDeployments = true
        val upsertError = assertThrows(IllegalStateException::class.java) {
            runBlocking { leg.upsertDeployment("agt-test", deployment("dep-1")) }
        }
        assertTrue(upsertError.message?.contains("500") == true)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { leg.listDeploymentIds("agt-test") }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { leg.deleteDeployment("agt-test", "dep-1") }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                leg.uploadLogs("agt-test", "dep-1", listOf("one"))
            }
        }
        failDeployments = false
    }

    @Test
    fun listsSkipTotalsAndProjectFields() = runBlocking {
        leg.upsertDeployment("agt-test", deployment("dep-1"))
        val ids = leg.listDeploymentIds("agt-test")
        assertEquals(setOf("dep-1"), ids)
        val query = synchronized(lastListQuery) {
            lastListQuery["deployments"]
        }
        assertEquals("1", query?.get("skipTotal"))
        assertEquals("deployment_id", query?.get("fields"))

        leg.pollJobs("agt-test")
        val jobsQuery = synchronized(lastListQuery) {
            lastListQuery["jobs"]
        }
        assertEquals("1", jobsQuery?.get("skipTotal"))
        // Job rows ride whole: the engine reads the payload.
        assertNull(jobsQuery?.get("fields"))
    }

    @Test
    fun hostRecordIdCacheSkipsLookupAndHealsOn404() = runBlocking {
        val telemetry = JsonObject().apply { addProperty("battery", 82) }
        val first = leg.upsertHost(
            "agt-test", "AGT host agt-test", "pubkey", telemetry
        )
        assertEquals(1, countOf("GET", "hosts"))
        // Second upsert patches the cached record id directly.
        val second = leg.upsertHost(
            "agt-test", "AGT host agt-test", "pubkey", telemetry
        )
        assertEquals(first, second)
        assertEquals(1, countOf("GET", "hosts"))
        // Heartbeat by device id also rides the cache.
        leg.heartbeat("agt-test", telemetry)
        assertEquals(1, countOf("GET", "hosts"))
        synchronized(hosts) { assertEquals(1, hosts.size) }

        // The row vanishes under the cache: the patch answers
        // 404, the cache clears, and the upsert recreates.
        synchronized(hosts) { hosts.clear() }
        val third = leg.upsertHost(
            "agt-test", "AGT host agt-test", "pubkey", telemetry
        )
        synchronized(hosts) {
            assertEquals(1, hosts.size)
            assertEquals(third, hosts[0].get("id").asString)
        }
    }

    @Test
    fun featureVersionProbeReadsVersionOnly() {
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
        }
        assertEquals(3L, leg.fetchLatestFeatureVersion("agt-test"))
        val query = synchronized(lastListQuery) {
            lastListQuery["feature_specs"]
        }
        assertEquals("spec_version", query?.get("fields"))
        assertEquals("1", query?.get("skipTotal"))
        assertNull(leg.fetchLatestFeatureVersion("agt-other"))
        failSpecs = true
        assertNull(leg.fetchLatestFeatureVersion("agt-test"))
        failSpecs = false
    }
}
