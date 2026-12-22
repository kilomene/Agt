package com.novainc.agt.legs

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.core.AgtConfig
import com.novainc.agt.core.Deployment
import com.novainc.agt.features.RemoteSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.Proxy
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * The NovaBase desk leg: the local desk the app itself runs
 * (see DeskSupervisor) is the truth for signed jobs, host telemetry
 * rows, FeatureHost specs, deployment rows and deployment log
 * lines. It speaks the desk's REST API on
 * loopback only, authenticated as the desk superuser whose secret
 * the supervisor generates on first start and keeps in the app's
 * private files. The token is cached in memory and refreshed once
 * on an auth refusal; neither the secret nor the token is logged.
 *
 * Job signing is untouched by this leg: Phoenix signs job payloads
 * with the same Ed25519 key as before, the rows carry that
 * signature, and JobEngine verifies it exactly as it always has.
 * This leg only moves rows.
 */
class NovaBaseLeg(
    private val baseUrl: String = AgtConfig.DESK_BASE_URL,
    private val credentialProvider: () -> Credentials?,
    private val availability: () -> Boolean = { true },
    private val httpClient: OkHttpClient = defaultClient()
) {
    /** Production wiring: the desk the supervisor runs, reachable
     * only while the supervisor reports it running. */
    constructor(supervisor: DeskSupervisor) : this(
        baseUrl = supervisor.baseUrl,
        credentialProvider = { supervisor.credentials() },
        availability = { supervisor.state.value == DeskSupervisor.State.RUNNING }
    )

    data class Credentials(val email: String, val password: String)

    private val gson = Gson()

    private val _latencyMs = MutableStateFlow<Long?>(null)
    val latencyMs: StateFlow<Long?> = _latencyMs

    fun noteLatency(ms: Long) {
        _latencyMs.value = ms
    }

    /** True when the desk can be asked for work: credentials exist
     * and the supervisor's desk is up. Fails closed, like the leg
     * it replaces: an unavailable desk is reported, never faked. */
    val configured: Boolean
        get() = availability() && credentialProvider() != null

    @Volatile
    private var token: String? = null

    private fun url(
        path: String,
        query: Map<String, String> = emptyMap()
    ): String {
        val builder = (baseUrl.trimEnd('/') + path).toHttpUrl().newBuilder()
        query.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        return builder.build().toString()
    }

    private fun execute(request: Request): Pair<Int, String> {
        httpClient.newCall(request).execute().use { resp ->
            return resp.code to (resp.body?.string() ?: "")
        }
    }

    private fun authenticate(): String {
        synchronized(this) {
            token?.let { return it }
            val creds = credentialProvider()
                ?: throw IllegalStateException("Desk credentials are not available")
            val body = JsonObject().apply {
                addProperty("identity", creds.email)
                addProperty("password", creds.password)
            }
            val request = Request.Builder()
                .url(url("/api/collections/_superusers/auth-with-password"))
                .post(gson.toJson(body).toRequestBody(JSON_MEDIA))
                .build()
            val (code, text) = execute(request)
            if (code !in 200..299) {
                throw IllegalStateException("Desk auth HTTP $code: ${text.take(200)}")
            }
            val parsed = parseObject(text, "Desk auth response was not a JSON object")
            val fresh = parsed.get("token")?.takeIf { it.isJsonPrimitive }?.asString
                ?: throw IllegalStateException("Desk auth response carried no token")
            token = fresh
            return fresh
        }
    }

    /**
     * One authenticated desk call. An auth refusal (the cached
     * token died with a desk restart) clears the token, signs in
     * again and retries exactly once; any other failure is the
     * caller's error, with the desk's own words truncated.
     */
    private fun call(
        method: String,
        path: String,
        query: Map<String, String> = emptyMap(),
        body: JsonObject? = null,
        retryAuth: Boolean = true
    ): JsonElement {
        val builder = Request.Builder()
            .url(url(path, query))
            .header("Authorization", authenticate())
        when (method) {
            "POST" -> builder.post(
                gson.toJson(body ?: JsonObject()).toRequestBody(JSON_MEDIA)
            )
            "PATCH" -> builder.patch(
                gson.toJson(body ?: JsonObject()).toRequestBody(JSON_MEDIA)
            )
            "DELETE" -> builder.delete()
            else -> builder.get()
        }
        val (code, text) = execute(builder.build())
        if ((code == 401 || code == 403) && retryAuth) {
            synchronized(this) { token = null }
            return call(method, path, query, body, retryAuth = false)
        }
        if (code !in 200..299) {
            throw IllegalStateException("Desk HTTP $code: ${text.take(200)}")
        }
        if (text.isBlank()) return JsonObject()
        return try {
            JsonParser.parseString(text)
        } catch (e: Exception) {
            throw IllegalStateException("Desk response was not JSON: ${text.take(200)}")
        }
    }

    private fun parseObject(text: String, error: String): JsonObject {
        val parsed = try {
            JsonParser.parseString(text)
        } catch (e: Exception) {
            throw IllegalStateException(error)
        }
        return parsed.takeIf { it.isJsonObject }?.asJsonObject
            ?: throw IllegalStateException(error)
    }

    private fun callObject(
        method: String,
        path: String,
        query: Map<String, String> = emptyMap(),
        body: JsonObject? = null
    ): JsonObject {
        val result = call(method, path, query, body)
        return result.takeIf { it.isJsonObject }?.asJsonObject
            ?: throw IllegalStateException("Desk response was not a JSON object")
    }

    private fun listRecords(
        collection: String,
        filter: String? = null,
        sort: String? = null,
        page: Int = 1,
        perPage: Int = 100
    ): List<JsonObject> {
        val query = mutableMapOf(
            "page" to page.coerceAtLeast(1).toString(),
            "perPage" to perPage.coerceIn(1, 500).toString()
        )
        if (!filter.isNullOrBlank()) query["filter"] = filter
        if (!sort.isNullOrBlank()) query["sort"] = sort
        val result = callObject("GET", "/api/collections/$collection/records", query)
        val items = result.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: throw IllegalStateException("Desk list response for $collection carried no items")
        return items.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
    }

    private fun createRecord(collection: String, body: JsonObject): JsonObject =
        callObject("POST", "/api/collections/$collection/records", body = body)

    private fun updateRecord(collection: String, id: String, body: JsonObject): JsonObject =
        callObject("PATCH", "/api/collections/$collection/records/$id", body = body)

    private fun getRecord(collection: String, id: String): JsonObject =
        callObject("GET", "/api/collections/$collection/records/$id")

    private fun deleteRecord(collection: String, id: String) {
        call("DELETE", "/api/collections/$collection/records/$id")
    }

    /** Filter literal quoting for the desk's filter language:
     * backslashes first, then single quotes doubled by escaping,
     * so an id can never break out of its literal. */
    private fun literal(value: String): String =
        "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"

    /** The desk's own health answer, unauthenticated by design.
     * Never throws: an unreachable desk is simply not healthy. */
    fun health(): Boolean {
        return try {
            val request = Request.Builder().url(url("/api/health")).get().build()
            val (code, _) = execute(request)
            code in 200..299
        } catch (e: Exception) {
            false
        }
    }

    /** The five desk collections exist: the first start setup's
     * verification, run by the supervisor once the desk is healthy. */
    fun verifyCollections(): Boolean {
        return try {
            val result = callObject(
                "GET", "/api/collections",
                mapOf("page" to "1", "perPage" to "100")
            )
            val items = result.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
                ?: return false
            val names = items.mapNotNull {
                it.takeIf { e -> e.isJsonObject }?.asJsonObject
                    ?.get("name")?.takeIf { n -> n.isJsonPrimitive }?.asString
            }.toSet()
            names.containsAll(
                listOf(
                    "hosts", "jobs", "feature_specs",
                    "deployments", "deployment_logs"
                )
            )
        } catch (e: Exception) {
            false
        }
    }

    // ---- Hosts ---------------------------------------------------

    /**
     * Create or update this device's host row and return the desk
     * record id. The stage 1 desk schema has no public_key field:
     * the device id is the row's identity there, and the public key
     * stays where it has always lived, in the device trust store.
     * The [publicKey] argument is accepted so the call keeps the
     * shape of the leg it replaces; it is not written to the desk.
     */
    suspend fun upsertHost(
        deviceId: String,
        name: String,
        publicKey: String,
        telemetry: JsonObject
    ): String = withContext(Dispatchers.IO) {
        val body = JsonObject().apply {
            addProperty("device_id", deviceId)
            addProperty("name", name)
            add("telemetry", telemetry)
            addProperty("last_seen", Instant.now().toString())
        }
        val existing = listRecords("hosts", "device_id=${literal(deviceId)}", perPage = 1)
        if (existing.isEmpty()) {
            val created = createRecord("hosts", body)
            created.get("id")?.takeIf { it.isJsonPrimitive }?.asString
                ?: throw IllegalStateException("Desk host insert returned no row id")
        } else {
            val id = existing[0].get("id")?.takeIf { it.isJsonPrimitive }?.asString
                ?: throw IllegalStateException("Desk host row carried no id")
            updateRecord("hosts", id, body)
            id
        }
    }

    /** Refresh one host row's telemetry and last_seen. [hostId] is
     * the record id upsertHost returned; a device id is accepted
     * too and resolved to its row, so a caller holding either id
     * lands on the same row. */
    suspend fun heartbeat(hostId: String, telemetry: JsonObject) = withContext(Dispatchers.IO) {
        val byId = listRecords("hosts", "id=${literal(hostId)}", perPage = 1)
        val row = byId.firstOrNull()
            ?: listRecords("hosts", "device_id=${literal(hostId)}", perPage = 1).firstOrNull()
            ?: throw IllegalStateException("Desk host row not found: $hostId")
        val id = row.get("id")?.takeIf { it.isJsonPrimitive }?.asString
            ?: throw IllegalStateException("Desk host row carried no id")
        // The write carries exactly the fields the desk schema
        // holds: telemetry and last_seen (there is no online field).
        val body = JsonObject().apply {
            addProperty("last_seen", Instant.now().toString())
            add("telemetry", telemetry)
        }
        updateRecord("hosts", id, body)
        Unit
    }

    // ---- Jobs ----------------------------------------------------

    /** Insert one signed job row as pending. The signature is the
     * caller's, produced by the existing Ed25519 signing; this leg
     * transports it unchanged. */
    suspend fun submitJob(
        hostId: String,
        kind: String,
        payload: JsonObject,
        signature: String
    ): JsonObject = withContext(Dispatchers.IO) {
        createRecord("jobs", JsonObject().apply {
            addProperty("host_id", hostId)
            addProperty("kind", kind)
            add("payload", payload)
            addProperty("status", "pending")
            addProperty("signature", signature)
        })
    }

    /** Read one job row back, result included. */
    suspend fun fetchJob(jobId: String): JsonObject = withContext(Dispatchers.IO) {
        getRecord("jobs", jobId)
    }

    /** The pending jobs for one host, oldest first. The desk's
     * pending status is "pending" (the stage 1 writer's word);
     * "queued" is accepted as well so rows written in the older
     * vocabulary are never stranded. No sort is sent: the desk
     * schema carries no created field, and the desk refuses the
     * whole list with HTTP 400 when asked to sort on a field it
     * does not know, which is what stranded every job on 1.7.5.
     * Without a sort the desk answers in insertion order, which
     * is oldest first, the order the engine wants. Never add a
     * sort here on a field the desk schema does not carry. */
    suspend fun pollJobs(hostId: String): List<JsonObject> = withContext(Dispatchers.IO) {
        listRecords(
            "jobs",
            filter = "host_id=${literal(hostId)} && " +
                "(status='pending' || status='queued')",
            perPage = 10
        )
    }

    /**
     * Claim a job: only a row still pending (or queued) may move
     * to claimed, and the move is verified by reading the row
     * back. Returns true only when this caller owns the job. The
     * desk's REST API has no conditional update, so the claim is
     * a checked read, update, read sequence; JobEngine's
     * in-process ownership set is the second lock, exactly as its
     * comment describes.
     */
    suspend fun claimJob(jobId: String): Boolean = withContext(Dispatchers.IO) {
        val row = getRecord("jobs", jobId)
        val status = row.get("status")?.takeIf { it.isJsonPrimitive }?.asString
        if (status != "pending" && status != "queued") return@withContext false
        updateRecord("jobs", jobId, JsonObject().apply {
            addProperty("status", "claimed")
        })
        val after = getRecord("jobs", jobId)
        after.get("status")?.takeIf { it.isJsonPrimitive }?.asString == "claimed"
    }

    /** Completion lands only from the claimed state this engine
     * owns, mirroring the leg it replaces: a row already terminal
     * is left exactly as it stands. */
    suspend fun completeJob(jobId: String, result: JsonObject) = withContext(Dispatchers.IO) {
        val row = getRecord("jobs", jobId)
        val status = row.get("status")?.takeIf { it.isJsonPrimitive }?.asString
        if (status == "claimed") {
            updateRecord("jobs", jobId, JsonObject().apply {
                addProperty("status", "done")
                add("result", result)
            })
        }
        Unit
    }

    suspend fun failJob(jobId: String, error: String) = withContext(Dispatchers.IO) {
        val row = getRecord("jobs", jobId)
        val status = row.get("status")?.takeIf { it.isJsonPrimitive }?.asString
        if (status == "claimed") {
            updateRecord("jobs", jobId, JsonObject().apply {
                addProperty("status", "failed")
                add("result", JsonObject().apply { addProperty("error", error) })
            })
        }
        Unit
    }

    // ---- Deployments ----------------------------------------------

    /**
     * Create or update one deployment row for this host, carrying
     * the app's full deployment record. The desk's own record id
     * is the desk row id; the app's deployment id rides in
     * deployment_id, the same discipline as hosts keying on
     * device_id, and the row is found by (host_id, deployment_id)
     * before it is written. The slug written is the effective one
     * and the owner and secret names are the stored ones, exactly
     * as the leg this replaces wrote them: secret VALUES never
     * leave the vault, only their names travel.
     */
    suspend fun upsertDeployment(hostId: String, deployment: Deployment) =
        withContext(Dispatchers.IO) {
            val body = JsonObject().apply {
                addProperty("host_id", hostId)
                addProperty("deployment_id", deployment.id)
                addProperty("name", deployment.name)
                addProperty("kind", deployment.kind)
                addProperty("source", deployment.source)
                addProperty("command", deployment.command)
                addProperty("workdir", deployment.workdir)
                add("env", JsonObject().apply {
                    deployment.env.forEach { (k, v) -> addProperty(k, v) }
                })
                addProperty("port", deployment.port)
                addProperty("auto_restart", deployment.autoRestart)
                addProperty("battery_guard", deployment.batteryGuard)
                addProperty("status", deployment.status)
                addProperty("created_at", deployment.createdAt)
                // The deployment's unique subdomain slug, the
                // same one the app shows, instead of a value
                // re-derived from a name another deployment may
                // share.
                addProperty(
                    "slug",
                    com.novainc.agt.deploy.DeploymentEngine.effectiveSlug(deployment)
                )
                addProperty(
                    "owner",
                    com.novainc.agt.deploy.DeploymentEngine.storedOwner(deployment)
                )
                add("secrets", com.google.gson.JsonArray().apply {
                    com.novainc.agt.deploy.DeploymentEngine.storedSecrets(deployment)
                        .forEach { add(it) }
                })
                deployment.deletedAt?.let { addProperty("deleted_at", it) }
                deployment.deletedWindowDays?.let {
                    addProperty("deleted_window_days", it)
                }
            }
            val existing = listRecords(
                "deployments",
                "host_id=${literal(hostId)} && " +
                    "deployment_id=${literal(deployment.id)}",
                perPage = 1
            )
            if (existing.isEmpty()) {
                createRecord("deployments", body)
            } else {
                val id = existing[0].get("id")
                    ?.takeIf { it.isJsonPrimitive }?.asString
                    ?: throw IllegalStateException(
                        "Desk deployment row carried no id"
                    )
                updateRecord("deployments", id, body)
            }
            Unit
        }

    /**
     * Delete one deployment row, scoped to this host. Returns
     * true only when a row was actually removed: a no-op (already
     * gone) returns false, not an error. This is the missing half
     * of upsertDeployment: without it a removed deployment's row
     * froze at its last status forever (ghost rows, 2026-11-19),
     * and the domain reconciler kept publishing its address.
     */
    suspend fun deleteDeployment(
        hostId: String,
        deploymentId: String
    ): Boolean = withContext(Dispatchers.IO) {
        val rows = listRecords(
            "deployments",
            "host_id=${literal(hostId)} && " +
                "deployment_id=${literal(deploymentId)}",
            perPage = 1
        )
        val row = rows.firstOrNull() ?: return@withContext false
        val id = row.get("id")?.takeIf { it.isJsonPrimitive }?.asString
            ?: throw IllegalStateException("Desk deployment row carried no id")
        deleteRecord("deployments", id)
        true
    }

    /** The deployment ids the desk currently holds for this host,
     * used by the sync reconciliation to find ghost rows. Pages
     * through the collection so a host with more rows than one
     * page still reconciles completely. */
    suspend fun listDeploymentIds(hostId: String): Set<String> =
        withContext(Dispatchers.IO) {
            val ids = LinkedHashSet<String>()
            var page = 1
            while (true) {
                val rows = listRecords(
                    "deployments",
                    "host_id=${literal(hostId)}",
                    page = page,
                    perPage = 500
                )
                rows.forEach { row ->
                    row.get("deployment_id")
                        ?.takeIf { it.isJsonPrimitive }?.asString
                        ?.let { ids.add(it) }
                }
                if (rows.size < 500) break
                page++
            }
            ids
        }

    // ---- Deployment logs ------------------------------------------

    /**
     * Append log lines for one deployment, scoped to this host.
     * The lines arrive already redacted: the supervisor redacts
     * secrets when it writes the local log the runtime reads
     * them from, and this leg transports them unchanged. An
     * empty batch is a no-op, mirroring the leg it replaces.
     * Lines are written one record each: the desk is on
     * loopback, and per record writes need no batch facility
     * enabled on the server.
     */
    suspend fun uploadLogs(
        hostId: String,
        deploymentId: String,
        lines: List<String>
    ) = withContext(Dispatchers.IO) {
        if (lines.isEmpty()) return@withContext
        for (line in lines) {
            createRecord("deployment_logs", JsonObject().apply {
                addProperty("host_id", hostId)
                addProperty("deployment_id", deploymentId)
                addProperty("line", line)
            })
        }
        Unit
    }

    // ---- Feature specs --------------------------------------------

    /** Fetch one published spec version for this host. Blocking
     * (the FeatureTransport contract is synchronous). Returns null
     * on any failure: transport problems degrade to unavailable,
     * never to an exception the fetcher could mistake for content. */
    fun fetchFeatureSpec(hostId: String, version: Long): RemoteSpec? {
        return try {
            val rows = listRecords(
                "feature_specs",
                filter = "host_id=${literal(hostId)} && spec_version=$version",
                sort = "-spec_version",
                perPage = 1
            )
            rows.firstOrNull()?.let { featureSpecRow(it) }
        } catch (e: Exception) {
            null
        }
    }

    /** Fetch the newest published spec for this host. */
    fun fetchLatestFeatureSpec(hostId: String): RemoteSpec? {
        return try {
            val rows = listRecords(
                "feature_specs",
                filter = "host_id=${literal(hostId)}",
                sort = "-spec_version",
                perPage = 1
            )
            rows.firstOrNull()?.let { featureSpecRow(it) }
        } catch (e: Exception) {
            null
        }
    }

    /** Fetch the newest [limit] published specs for this host,
     * newest first, so one invalid high version record cannot
     * hide the latest valid spec below it. Empty on any failure. */
    fun fetchRecentFeatureSpecs(hostId: String, limit: Int): List<RemoteSpec> {
        return try {
            val rows = listRecords(
                "feature_specs",
                filter = "host_id=${literal(hostId)}",
                sort = "-spec_version",
                perPage = limit.coerceIn(1, 50)
            )
            rows.mapNotNull { featureSpecRow(it) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Insert one published spec row for this host, exactly as
     * the publisher wrote it to the old store: the body as the
     * JSON value itself, its signature and the sha256 of its
     * canonical form beside it. Verification is the caller's
     * work (the intake door verifies before it calls this);
     * this leg transports the row unchanged, like submitJob.
     * Returns the created row.
     */
    suspend fun submitFeatureSpec(
        hostId: String,
        version: Long,
        body: JsonObject,
        signature: String,
        sha256: String
    ): JsonObject = withContext(Dispatchers.IO) {
        createRecord("feature_specs", JsonObject().apply {
            addProperty("host_id", hostId)
            addProperty("spec_version", version)
            add("body", body)
            addProperty("signature", signature)
            addProperty("sha256", sha256)
        })
    }

    /** This device's host row, or null when no sync cycle has
     * written one yet. The row carries the telemetry object and
     * last_seen the sync cycle upserts; the intake door's
     * telemetry read serves it to the signed caller. */
    suspend fun fetchHost(deviceId: String): JsonObject? =
        withContext(Dispatchers.IO) {
            listRecords(
                "hosts", "device_id=${literal(deviceId)}", perPage = 1
            ).firstOrNull()
        }

    private fun featureSpecRow(row: JsonObject): RemoteSpec? {
        val version = row.get("spec_version")?.takeIf { it.isJsonPrimitive }?.asLong
            ?: return null
        val bodyEl = row.get("body") ?: return null
        val bodyJson = when {
            bodyEl.isJsonObject -> gson.toJson(bodyEl)
            bodyEl.isJsonPrimitive && bodyEl.asJsonPrimitive.isString ->
                bodyEl.asString
            else -> return null
        }
        val signature = row.get("signature")?.takeIf { it.isJsonPrimitive }?.asString
            ?: return null
        val sha = row.get("sha256")?.takeIf { it.isJsonPrimitive }?.asString
            ?: return null
        return RemoteSpec(
            version = version,
            bodyJson = bodyJson,
            signatureB64 = signature,
            sha256Hex = sha
        )
    }

    companion object {
        private val JSON_MEDIA = "application/json".toMediaType()

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            // The desk is loopback only. A system proxy must never
            // carry desk traffic or reset it before the desk sees it.
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
