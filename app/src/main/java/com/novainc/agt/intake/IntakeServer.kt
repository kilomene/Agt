package com.novainc.agt.intake

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.agent.AgentTrust
import com.novainc.agt.core.AgtConfig
import com.novainc.agt.core.AgtSettings
import com.novainc.agt.features.FeatureVerifier
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import com.novainc.agt.core.AcceptGuard
import com.novainc.agt.core.BoundedConnectionPool
import com.novainc.agt.core.ResidualCounters

/**
 * The desk intake door: a plain socket HTTP server inside
 * the app, bound to loopback on [port] (AgtConfig.INTAKE_PORT
 * in production), through which Phoenix delivers work into
 * the NovaBase desk now that the desk is the job plane,
 * the telemetry desk and the spec store. The old inbound
 * channel was the hosted database Phoenix wrote to directly;
 * the desk lives inside the app and its superuser secret
 * never leaves the phone, so this door is the one inbound
 * path the desk era has. The tunnel routes Phoenix to this
 * port the same way it routes every deployment's slug to
 * that deployment's port; the server itself never binds a
 * public interface.
 *
 * Plain sockets, no new dependencies, the DashboardServer's
 * in tree pattern: a daemon accept thread, one daemon thread
 * per connection, request and body caps, a ten second socket
 * timeout, and per connection failure isolation that answers
 * 500 and logs instead of reaching the service around it.
 *
 * The gate is Ed25519 signatures only: no passwords, no
 * sessions, nothing to steal and nothing to replay beyond
 * the signed reads' five minute window. Every verification
 * reuses the app's existing canonical form,
 * [com.novainc.agt.agent.JobEngine.canonicalJson] (keys
 * sorted recursively, no whitespace, Gson string escaping),
 * through the same verifiers the job plane and the feature
 * path already run:
 *
 * - POST /jobs carries the desk jobs envelope {host_id,
 *   kind, payload, signature}. The host_id must be this
 *   phone's, and the signature must verify over the payload
 *   through AgentTrust.verifySigner, exactly as JobEngine
 *   will verify it when it claims the job: a row this door
 *   accepts is a row the engine will run, and a signature
 *   the engine would refuse never becomes a row at all.
 * - POST /specs carries the feature_specs envelope
 *   {host_id, spec_version, body, signature, sha256}. The
 *   sha256 must match the body's canonical form and the
 *   signature must verify under the main key only, through
 *   FeatureVerifier, the feature path's own checks, before
 *   the row is inserted for the fetcher to find.
 * - GET /jobs/{id} and GET /telemetry are signed reads: the
 *   caller presents X-Agt-Ts and X-Agt-Sig headers, the
 *   signature over the canonical form of {"job_id": id,
 *   "ts": ts} (or {"purpose": "telemetry", "ts": ts}),
 *   verified against the trusted list through
 *   AgentTrust.verifySigner, with ts (epoch seconds) no
 *   more than 300 seconds from now in either direction, so
 *   a captured read cannot be replayed later. The main
 *   agent reads any job and telemetry. An admitted agent
 *   reads only jobs it submitted, proven by verifying the
 *   job row signature against the trusted list, never by
 *   a payload field. Peer agents never see each other
 *   work.
 *
 * Every refusal is a plain JSON {"error": reason} in the job
 * plane's voice, and a refused request inserts nothing.
 */
class IntakeServer(
    private val desk: IntakeDesk,
    private val loadSettings: () -> AgtSettings,
    private val hostId: () -> String,
    val port: Int = AgtConfig.INTAKE_PORT,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val log: (String) -> Unit = {},
    /**
     * Fired once after a verified job row has actually been
     * inserted, and never for a refused envelope or a spec.
     * AgtRuntime wires this to JobEngine.requestPoll, so a
     * job delivered through this door wakes the poll loop at
     * once instead of waiting out the dark cadence (two
     * minutes screen off) for the next scheduled poll or a
     * Firebase doorbell ring that may never come for an
     * intake delivered job. The doorbell road is unchanged
     * and still rings the same requestPoll.
     */
    private val onVerifiedJobInserted: () -> Unit = {}
) {
    private val gson = Gson()

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var pool: BoundedConnectionPool? = null

    private val active: MutableSet<Socket> =
        Collections.synchronizedSet(HashSet())

    val isListening: Boolean
        get() = server?.isClosed == false && acceptThread?.isAlive == true

    /** Supervisor check: a listener whose accept thread
     * died is raised again on the same socket, and a
     * server that is down is started. Called on the sync
     * cadence so a dead accept road is noticed and healed
     * instead of leaving a port that answers nothing. */
    @Synchronized
    fun ensureAccepting(): Boolean {
        val socket = server
        if (socket != null && !socket.isClosed) {
            if (acceptThread?.isAlive == true) return true
            log("intake accept thread died; raising it again")
            raiseAcceptThread(socket)
            return acceptThread?.isAlive == true
        }
        return start()
    }

    private fun raiseAcceptThread(socket: ServerSocket) {
        if (pool == null) {
            pool = BoundedConnectionPool("agt-intake", 8, 16)
        }
        val thread = Thread({ acceptLoop(socket) }, "agt-intake")
        thread.isDaemon = true
        acceptThread = thread
        thread.start()
    }

    /** The port actually bound: the configured port, or the
     * ephemeral port the OS chose when built on port 0 (the
     * tests). */
    val localPort: Int
        get() = server?.localPort ?: port

    /** Bind and start accepting. False, with the reason
     * logged, when the port cannot be bound: the server
     * stays down and the failure never reaches the caller
     * as an exception. */
    @Synchronized
    fun start(): Boolean {
        if (isListening) return true
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress("127.0.0.1", port))
        } catch (e: Exception) {
            try { socket.close() } catch (ignored: Exception) { }
            log("intake server could not listen on port $port: ${e.message}")
            return false
        }
        server = socket
        raiseAcceptThread(socket)
        return true
    }

    /** Stop listening and drop every in flight connection. */
    @Synchronized
    fun stop() {
        val socket = server
        server = null
        acceptThread = null
        pool?.shutdown()
        pool = null
        if (socket != null) {
            try { socket.close() } catch (ignored: Exception) { }
        }
        val open = synchronized(active) { active.toList() }
        for (s in open) {
            try { s.close() } catch (ignored: Exception) { }
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        var failures = 0
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (e: Exception) {
                if (socket.isClosed) return
                failures++
                // Bounded backoff, never a tight spin
                // against a failing listener.
                AcceptGuard.sleepBackoff(failures)
                continue
            }
            failures = 0
            val accepted = pool?.submit { serve(client) } ?: false
            if (!accepted) {
                // Pool and queue full: a clean refusal
                // now, never unbounded connection threads.
                try { client.close() } catch (ignored: Exception) { }
            }
        }
    }

    // ---- request handling ----

    internal class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val bodyText: String
    ) {
        fun header(name: String): String? = headers[name.lowercase()]
    }

    internal class Result(val status: Int, val body: JsonObject) {
        constructor(status: Int, error: String) : this(
            status, JsonObject().apply { addProperty("error", error) }
        )
    }

    private fun serve(client: Socket) {
        active += client
        val counterStarted = System.nanoTime()
        var counterName = "intake.unknown"
        var counterBytes = 0L
        try {
            client.soTimeout = SOCKET_TIMEOUT_MS
            val request = readRequest(client.getInputStream()) ?: return
            counterName = "intake." + request.method + " " +
                request.path.take(48)
            counterBytes = request.bodyText.length.toLong()
            val result = try {
                route(request)
            } catch (e: Exception) {
                log("intake request failed: ${e.message}")
                Result(500, "intake request failed")
            }
            writeResponse(client, result)
        } catch (e: Exception) {
            // A dead or malformed connection ends quietly:
            // there is nobody left to answer.
        } finally {
            ResidualCounters.record(
                counterName,
                durationMs =
                    (System.nanoTime() - counterStarted) / 1_000_000L,
                bytes = counterBytes
            )
            try { client.close() } catch (ignored: Exception) { }
            active -= client
        }
    }

    /** Read one request: the request line, the headers and,
     * when a content length says so, the raw body. Anything
     * over the caps, or a request line that does not parse,
     * answers null and the connection closes. The body is
     * JSON on every route this door serves, so no form
     * parsing exists here. */
    private fun readRequest(input: InputStream): Request? {
        val buffered = BufferedInputStream(input)
        val requestLine = readLine(buffered, MAX_LINE_BYTES) ?: return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val target = parts[1]
        val headers = HashMap<String, String>()
        var headerBytes = 0
        while (true) {
            val line = readLine(buffered, MAX_LINE_BYTES) ?: return null
            if (line.isEmpty()) break
            headerBytes += line.length
            if (headerBytes > MAX_HEADER_BYTES) return null
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers[line.substring(0, colon).trim().lowercase()] =
                line.substring(colon + 1).trim()
        }
        var bodyText = ""
        if (method == "POST") {
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            if (length < 0 || length > MAX_BODY_BYTES) return null
            if (length > 0) {
                val body = ByteArray(length)
                var read = 0
                while (read < length) {
                    val n = buffered.read(body, read, length - read)
                    if (n < 0) return null
                    read += n
                }
                bodyText = String(body, Charsets.UTF_8)
            }
        }
        val path = target.substringBefore('?').ifEmpty { "/" }
        return Request(method, path, headers, bodyText)
    }

    /** One CRLF (or bare LF) terminated line, capped. */
    private fun readLine(input: InputStream, cap: Int): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                out.write(b)
                if (out.size() > cap) return null
            }
        }
        return out.toString("UTF-8")
    }

    private fun writeResponse(client: Socket, result: Result) {
        val body = gson.toJson(result.body).toByteArray(Charsets.UTF_8)
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(result.status).append(' ')
            .append(reasonFor(result.status)).append("\r\n")
        head.append("Content-Type: application/json; charset=utf-8\r\n")
        head.append("Content-Length: ").append(body.size).append("\r\n")
        head.append("Connection: close\r\n")
        head.append("X-Content-Type-Options: nosniff\r\n")
        head.append("\r\n")
        val out = client.getOutputStream()
        out.write(head.toString().toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    private fun reasonFor(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        else -> "Internal Server Error"
    }

    // ---- routing ----

    private fun route(request: Request): Result {
        return when {
            request.method == "POST" && request.path == "/jobs" ->
                postJob(request.bodyText)
            request.method == "POST" && request.path == "/specs" ->
                postSpec(request.bodyText)
            request.method == "GET" && request.path == "/telemetry" ->
                getTelemetry(request)
            request.method == "GET" && request.path.startsWith("/jobs/") -> {
                val id = request.path.removePrefix("/jobs/")
                if (id.isEmpty() || id.contains('/')) {
                    Result(404, "not found")
                } else {
                    getJob(id, request)
                }
            }
            request.path == "/jobs" || request.path == "/specs" ||
                request.path == "/telemetry" ||
                request.path.startsWith("/jobs/") ->
                Result(405, "method not allowed")
            else -> Result(404, "not found")
        }
    }

    // ---- the gates ----

    /** One string field of an envelope object, the tolerant
     * read every envelope in the app uses: a missing field
     * or a field that is not a string reads as empty, and
     * the validation downstream names the blank for what it
     * is. */
    private fun text(obj: JsonObject, key: String): String {
        val el = obj.get(key) ?: return ""
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
            el.asString
        } else {
            ""
        }
    }

    private fun parseEnvelope(bodyText: String): JsonObject? {
        if (bodyText.isBlank()) return null
        val parsed: JsonElement = try {
            JsonParser.parseString(bodyText)
        } catch (e: Exception) {
            return null
        }
        return parsed.takeIf { it.isJsonObject }?.asJsonObject
    }

    /** The signed read gate shared by both GET routes: the
     * ts header must parse and sit within the freshness
     * window, and the sig header must verify over the
     * canonical form of [signed]. */
    /** The verified reader of a signed read, or the refusal
     * to answer with. Identity comes from the signature
     * against the trusted list, main first, exactly as job
     * submission attribution works. */
    private fun signedReader(
        request: Request, signed: (Long) -> JsonObject
    ): Pair<Result?, com.novainc.agt.core.AgentKey?> {
        val tsText = request.header("x-agt-ts")
            ?: return Result(403, "timestamp missing") to null
        val ts = tsText.trim().toLongOrNull()
            ?: return Result(403, "bad timestamp") to null
        val nowSec = nowMs() / 1000
        if (ts < nowSec - TS_FRESHNESS_SECONDS ||
            ts > nowSec + TS_FRESHNESS_SECONDS
        ) {
            return Result(403, "stale timestamp") to null
        }
        val signature = request.header("x-agt-sig")
            ?: return Result(403, "missing signature") to null
        if (signature.isBlank()) {
            return Result(403, "missing signature") to null
        }
        val reader = AgentTrust.verifySigner(
            loadSettings(), signed(ts), signature
        ) ?: return Result(403, "signature does not verify") to null
        return null to reader
    }

    // ---- endpoints ----

    /** POST /jobs: verify the envelope, then insert the row
     * as pending through the desk seam. The desk row id is
     * the whole answer: the caller reads status and result
     * back through GET /jobs/{id}. */
    internal fun postJob(bodyText: String): Result {
        val envelope = parseEnvelope(bodyText)
            ?: return Result(400, "request body is not a JSON object")
        val host = text(envelope, "host_id")
        if (host.isEmpty()) return Result(400, "host_id missing")
        if (host != hostId()) return Result(403, "host_id is not this phone")
        val kind = text(envelope, "kind")
        if (kind.isEmpty()) return Result(400, "kind missing")
        val payloadEl = envelope.get("payload")
        if (payloadEl == null || !payloadEl.isJsonObject) {
            return Result(400, "payload missing")
        }
        val payload = payloadEl.asJsonObject
        val signature = text(envelope, "signature")
        if (signature.isEmpty()) return Result(403, "missing signature")
        // Exactly JobEngine's verification: the trusted list,
        // main first, over the canonical payload. A signature
        // that fails here is a job the engine would fail on
        // claim, so it never becomes a row.
        if (AgentTrust.verifySigner(loadSettings(), payload, signature) == null) {
            return Result(403, "signature does not verify")
        }
        val id = desk.submitJob(host, kind, payload, signature)
        // The row stands. Wake the job engine now, so the
        // queued job is claimed on this breath rather than
        // at the next dark cadence poll. A wake that throws
        // must not turn a landed insert into a 500 the caller
        // would retry into a duplicate row, so it is guarded
        // and the scheduled poll remains the backstop.
        try {
            onVerifiedJobInserted()
        } catch (e: Exception) {
            log("intake job wake failed: ${e.message}")
        }
        return Result(200, JsonObject().apply { addProperty("id", id) })
    }

    /** GET /jobs/{id}: the signed read of one job row's
     * status and result. */
    internal fun getJob(jobId: String, request: Request): Result {
        val (refusal, reader) = signedReader(request) { ts ->
            JsonObject().apply {
                addProperty("job_id", jobId)
                addProperty("ts", ts)
            }
        }
        refusal?.let { return it }
        val row = desk.fetchJob(jobId) ?: return Result(404, "no such job")
        // Scope: main reads any job. An admitted agent reads
        // only a job whose row signature verifies as its own
        // key. The payload never names the owner, so naming
        // another agent in a payload grants nothing.
        val settings = loadSettings()
        if (AgentTrust.storedRole(reader!!) !=
            com.novainc.agt.core.AgentKey.ROLE_MAIN
        ) {
            val payloadEl = row.get("payload")
            val jobSignature = text(row, "signature")
            val submitter = if (payloadEl != null &&
                payloadEl.isJsonObject && jobSignature.isNotEmpty()
            ) {
                AgentTrust.verifySigner(
                    settings, payloadEl.asJsonObject, jobSignature
                )
            } else {
                null
            }
            if (submitter == null ||
                AgentTrust.agentIdOf(submitter) !=
                AgentTrust.agentIdOf(reader)
            ) {
                return Result(403, "job belongs to another agent")
            }
        }
        val body = JsonObject().apply {
            addProperty(
                "id",
                row.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: jobId
            )
            addProperty(
                "status",
                row.get("status")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            )
            val result = row.get("result")
            if (result != null && !result.isJsonNull) {
                add("result", result)
            } else {
                add("result", com.google.gson.JsonNull.INSTANCE)
            }
        }
        return Result(200, body)
    }

    /** POST /specs: verify the envelope (host, hash, main
     * key signature over the body), then insert the row for
     * the feature fetcher to find on its next poll. */
    internal fun postSpec(bodyText: String): Result {
        val envelope = parseEnvelope(bodyText)
            ?: return Result(400, "request body is not a JSON object")
        val host = text(envelope, "host_id")
        if (host.isEmpty()) return Result(400, "host_id missing")
        if (host != hostId()) return Result(403, "host_id is not this phone")
        val versionEl = envelope.get("spec_version")
        if (versionEl == null || !versionEl.isJsonPrimitive ||
            !versionEl.asJsonPrimitive.isNumber
        ) {
            return Result(400, "spec_version missing")
        }
        val version = versionEl.asLong
        val body = specBody(envelope.get("body"))
            ?: return Result(400, "spec body missing")
        val signature = text(envelope, "signature")
        if (signature.isEmpty()) return Result(403, "missing signature")
        val sha256 = text(envelope, "sha256")
        if (sha256.isEmpty()) return Result(400, "sha256 missing")
        // The feature path's own checks, in its own order:
        // the hash over the body's canonical form first, then
        // the main key signature over the same bytes.
        if (!FeatureVerifier.hashMatches(body, sha256)) {
            return Result(403, "hash mismatch")
        }
        if (!FeatureVerifier.verifyMainOnly(
                body, signature, AgentTrust.mainPublicKey(loadSettings())
            )
        ) {
            return Result(403, "signature does not verify under the main key")
        }
        val id = desk.submitFeatureSpec(host, version, body, signature, sha256)
        return Result(200, JsonObject().apply {
            addProperty("id", id)
            addProperty("spec_version", version)
        })
    }

    /** The spec body as an object: the envelope carries it
     * as a JSON value (what the publisher writes); a string
     * carrying the JSON text is accepted too, so a sender
     * that transports the body as text lands on the same
     * verification. Anything else is not a spec body. */
    private fun specBody(el: JsonElement?): JsonObject? {
        if (el == null || el.isJsonNull) return null
        if (el.isJsonObject) return el.asJsonObject
        if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
            val parsed = try {
                JsonParser.parseString(el.asString)
            } catch (e: Exception) {
                return null
            }
            return parsed.takeIf { it.isJsonObject }?.asJsonObject
        }
        return null
    }

    /** GET /telemetry: the signed read of this device's desk
     * host row, telemetry and last_seen as the sync cycle
     * wrote them. */
    internal fun getTelemetry(request: Request): Result {
        val (refusal, reader) = signedReader(request) { ts ->
            JsonObject().apply {
                addProperty("purpose", "telemetry")
                addProperty("ts", ts)
            }
        }
        refusal?.let { return it }
        // Telemetry is the admin view of the whole phone and
        // stays main only, however trusted the reader is.
        if (AgentTrust.storedRole(reader!!) !=
            com.novainc.agt.core.AgentKey.ROLE_MAIN
        ) {
            return Result(403, "telemetry is main agent only")
        }
        val row = desk.fetchHost(hostId()) ?: return Result(404, "host row not found")
        return Result(200, row)
    }

    companion object {
        /** The signed reads' freshness window, in seconds:
         * a presented ts further than this from now, in
         * either direction, is refused as stale. */
        const val TS_FRESHNESS_SECONDS = 300L
        private const val SOCKET_TIMEOUT_MS = 10_000
        private const val MAX_LINE_BYTES = 8192
        private const val MAX_HEADER_BYTES = 16_384
        /** Sized for the largest honest envelope: a spec at
         * the grammar's own document cap (256 KiB) plus its
         * envelope, with room to spare. */
        private const val MAX_BODY_BYTES = 512 * 1024
    }
}
