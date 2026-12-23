package com.novainc.agt.mesh

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.core.ResidualCounters
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Semaphore

/** The one dashboard fleet road between Android nodes.
 *
 * A dashboard request is a signed mesh envelope addressed to one
 * peer fingerprint. It rides straight to that peer fleet door
 * when a reachable endpoint is known. When the direct road fails,
 * the exact signed envelope waits in the leader mailbox queue and
 * the peer collects it by polling the leader endpoint it learned
 * at pairing or hello time. No permanent connection per phone is
 * held. One selected peer receives one request.
 *
 * The envelope signature, sequence replay guard, family check,
 * recorded peer key check, expiry, request binding and trust
 * policy all stand before any local dashboard work runs.
 */
object FleetProtocol {
    const val VERSION = 1
    const val MAX_REQUEST_BYTES = 256 * 1024
    const val MAX_RESPONSE_BYTES = 1024 * 1024
    const val REQUEST_LIFE_MS = 15L * 60L * 1000L
    const val QUEUE_LIFE_MS = 24L * 60L * 60L * 1000L
    const val ONLINE_WINDOW_MS = 5L * 60L * 1000L

    val CAPABILITIES = listOf(
        "fleetOverview", "fleetDeployments", "fleetTerminal",
        "fleetFiles", "fleetResources", "fleetUsb", "fleetSd",
        "fleetExtension", "fleetSettings", "fleetAddons",
        "fleetDomains", "fleetDatabases", "fleetPrograms",
        "fleetMailbox"
    )

    val READ_OPERATIONS = setOf(
        "overview.read", "deployments.read", "deployments.logs",
        "programs.read", "resources.read", "storage.read",
        "files.read", "usb.read", "sd.read", "extension.read",
        "settings.read", "addons.read", "domains.read",
        "databases.read", "databases.tables", "databases.rows"
    )

    val TRUSTED_OPERATIONS = READ_OPERATIONS + setOf(
        "deployments.start", "deployments.stop",
        "deployments.restart"
    )

    val FAMILY_OPERATIONS = TRUSTED_OPERATIONS + setOf(
        "deployments.create", "deployments.remove",
        "terminal.run", "files.write", "files.delete",
        "addons.install", "addons.remove", "settings.write",
        "databases.query", "device.action"
    )

    val POWERFUL_OPERATIONS = setOf(
        "deployments.create", "deployments.remove",
        "terminal.run", "files.write", "files.delete",
        "addons.install", "addons.remove", "settings.write",
        "databases.query", "device.action"
    )

    fun allowed(trust: String, operation: String): Boolean =
        when (trust.lowercase()) {
            "family" -> operation in FAMILY_OPERATIONS
            "trusted" -> operation in TRUSTED_OPERATIONS
            else -> false
        }

    fun trustWords(trust: String): String = when (trust.lowercase()) {
        "family" -> "Family trust can operate every fleet section. Powerful work still needs the owner confirm step in the dashboard."
        "trusted" -> "Trusted trust can read sections and start, stop or restart deployments. It cannot use terminal, files write, addons, settings write, database query or device actions."
        else -> "Guest trust runs nothing and reads no fleet section."
    }

    /** A fleet endpoint is a bare origin. Credentials, query
     * words and fragments never ride in it. Plain http is allowed
     * only for loopback proof work. */
    fun cleanEndpoint(raw: String): String {
        val value = raw.trim().trimEnd('/')
        if (value.isEmpty() || value.length > 240) return ""
        return try {
            val uri = URI(value)
            val host = uri.host?.lowercase() ?: return ""
            val loopback = host == "127.0.0.1" || host == "localhost" ||
                host == "::1"
            if (uri.scheme != "https" &&
                !(uri.scheme == "http" && loopback)
            ) return ""
            if (uri.userInfo != null || uri.query != null ||
                uri.fragment != null
            ) return ""
            if (!uri.path.isNullOrEmpty() && uri.path != "/") return ""
            if (host.any { it.isWhitespace() }) return ""
            val port = if (uri.port > 0) ":" + uri.port else ""
            uri.scheme.lowercase() + "://" + host + port
        } catch (e: Exception) {
            ""
        }
    }

    fun online(lastSeenMs: Long, nowMs: Long): Boolean =
        lastSeenMs > 0L && nowMs - lastSeenMs in 0..ONLINE_WINDOW_MS

    fun stateWords(peer: MeshPeer, nowMs: Long): String = when {
        peer.trust == "guest" -> "Guest"
        online(peer.lastSeenMs, nowMs) -> "Online"
        peer.endpoint.isBlank() -> "Known, road not learned"
        peer.lastSeenMs > 0L -> "Offline"
        else -> "Known, not reached yet"
    }
}

class FleetRefusal(message: String) : Exception(message)

fun interface FleetExecutor {
    fun execute(
        operation: String,
        params: JsonObject,
        peer: MeshPeer,
        powerfulApproved: Boolean
    ): JsonObject
}

data class FleetHttpResult(
    val status: Int,
    val body: String
)

fun interface FleetTransport {
    fun post(endpoint: String, path: String, body: String): FleetHttpResult
}

/** Plain HTTPS transport with tight bounds. The signed envelope
 * is the gate. No session, cookie or bearer word is sent. */
class HttpFleetTransport(
    private val timeoutMs: Int = 12_000
) : FleetTransport {
    override fun post(
        endpoint: String,
        path: String,
        body: String
    ): FleetHttpResult {
        val clean = FleetProtocol.cleanEndpoint(endpoint)
        if (clean.isEmpty()) throw FleetRefusal("That peer endpoint is not sound.")
        if (body.toByteArray(Charsets.UTF_8).size >
            FleetProtocol.MAX_REQUEST_BYTES
        ) throw FleetRefusal("That fleet request is too large.")
        val connection = URL(clean + path).openConnection()
            as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.doOutput = true
            connection.setRequestProperty(
                "Content-Type", "application/json; charset=utf-8"
            )
            connection.setRequestProperty("Accept", "application/json")
            val bytes = body.toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            val stream = if (status in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val text = if (stream == null) "" else stream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (out.size() + read >
                        FleetProtocol.MAX_RESPONSE_BYTES
                    ) {
                        throw FleetRefusal(
                            "That fleet answer is too large."
                        )
                    }
                    out.write(buffer, 0, read)
                }
                out.toString("UTF-8")
            }
            return FleetHttpResult(status, text)
        } finally {
            connection.disconnect()
        }
    }
}

data class FleetQueueItem(
    val id: String,
    val peerFingerprint: String,
    val operation: String,
    val envelope: JsonObject,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val attempts: Int = 0,
    val nextAttemptMs: Long = 0L,
    val state: String = "queued",
    val result: JsonObject? = null,
    val error: String = ""
) {
    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("id", id)
        addProperty("peerFingerprint", peerFingerprint)
        addProperty("operation", operation)
        add("envelope", envelope.deepCopy())
        addProperty("createdAtMs", createdAtMs)
        addProperty("expiresAtMs", expiresAtMs)
        addProperty("attempts", attempts)
        addProperty("nextAttemptMs", nextAttemptMs)
        addProperty("state", state)
        if (result != null) add("result", result.deepCopy())
        addProperty("error", error)
    }

    companion object {
        fun fromJson(obj: JsonObject): FleetQueueItem? {
            val id = obj.fleetText("id")
            val peer = obj.fleetText("peerFingerprint")
            val envelope = obj.get("envelope")
            if (id.isBlank() || peer.isBlank() ||
                envelope == null || !envelope.isJsonObject
            ) return null
            return FleetQueueItem(
                id = id,
                peerFingerprint = peer,
                operation = obj.fleetText("operation"),
                envelope = envelope.asJsonObject.deepCopy(),
                createdAtMs = obj.fleetLong("createdAtMs"),
                expiresAtMs = obj.fleetLong("expiresAtMs"),
                attempts = obj.fleetLong("attempts").toInt(),
                nextAttemptMs = obj.fleetLong("nextAttemptMs"),
                state = obj.fleetText("state").ifEmpty { "queued" },
                result = obj.get("result")
                    ?.takeIf { it.isJsonObject }
                    ?.asJsonObject?.deepCopy(),
                error = obj.fleetText("error")
            )
        }
    }
}

/** The leader mailbox and audit record. Queue entries hold the
 * signed envelope exactly as it will ride. Audit lines hold peer,
 * operation, request id, state and time only. Parameters and
 * results never enter audit. */
class FleetQueueStore(private val dir: File) {
    private val file = File(dir, "fleet_queue.json")
    private val auditFile = File(dir, "fleet_audit.jsonl")
    private var queueCache: Pair<String, List<FleetQueueItem>>? = null

    init { dir.mkdirs() }

    @Synchronized
    fun list(): List<FleetQueueItem> = read().sortedByDescending {
        it.createdAtMs
    }

    @Synchronized
    fun forPeer(fingerprint: String): List<FleetQueueItem> =
        list().filter { it.peerFingerprint == fingerprint }

    @Synchronized
    fun put(item: FleetQueueItem): FleetQueueItem {
        val items = read().toMutableList()
        val index = items.indexOfFirst { it.id == item.id }
        if (index >= 0) items[index] = item else items += item
        write(items.takeLast(MAX_ITEMS))
        return item
    }

    @Synchronized
    fun update(
        id: String,
        change: (FleetQueueItem) -> FleetQueueItem
    ): FleetQueueItem? {
        val items = read().toMutableList()
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return null
        val landed = change(items[index])
        items[index] = landed
        write(items)
        return landed
    }

    @Synchronized
    fun due(nowMs: Long, limit: Int = 4): List<FleetQueueItem> {
        expire(nowMs)
        return read()
            .filter {
                it.state == "queued" && it.nextAttemptMs <= nowMs &&
                    it.expiresAtMs > nowMs
            }
            .sortedBy { it.createdAtMs }
            .take(limit.coerceIn(1, 16))
    }

    @Synchronized
    fun expire(nowMs: Long): Int {
        val items = read().toMutableList()
        var changed = 0
        for (index in items.indices) {
            val item = items[index]
            if (item.state == "queued" && item.expiresAtMs <= nowMs) {
                items[index] = item.copy(
                    state = "expired",
                    error = "The peer did not collect this work before it expired."
                )
                changed++
            }
        }
        if (changed > 0) write(items)
        return changed
    }

    @Synchronized
    fun audit(
        peerFingerprint: String,
        operation: String,
        requestId: String,
        state: String,
        atMs: Long
    ) {
        try {
            val line = JsonObject().apply {
                addProperty("atMs", atMs)
                addProperty("peer", peerFingerprint.take(16))
                addProperty("operation", operation.take(80))
                addProperty("requestId", requestId.take(80))
                addProperty("state", state.take(40))
            }.toString()
            val old = if (auditFile.isFile) {
                auditFile.readLines().takeLast(MAX_AUDIT_LINES - 1)
            } else {
                emptyList()
            }
            val tmp = File(dir, auditFile.name + ".tmp")
            tmp.writeText((old + line).joinToString("\n") + "\n")
            ownerOnly(tmp)
            if (!tmp.renameTo(auditFile)) {
                auditFile.writeText((old + line).joinToString("\n") + "\n")
                tmp.delete()
            }
            ownerOnly(auditFile)
        } catch (e: Exception) {
        }
    }

    fun auditLines(limit: Int = 100): List<String> = try {
        if (auditFile.isFile) {
            auditFile.readLines().takeLast(limit.coerceIn(1, 500))
        } else {
            emptyList()
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun queueStamp(): String =
        if (file.isFile) {
            file.length().toString() + ":" + file.lastModified()
        } else {
            "missing"
        }

    private fun copyItems(
        items: List<FleetQueueItem>
    ): List<FleetQueueItem> = items.map { item ->
        item.copy(
            envelope = item.envelope.deepCopy(),
            result = item.result?.deepCopy()
        )
    }

    private fun read(): List<FleetQueueItem> {
        val stamp = queueStamp()
        queueCache?.takeIf { it.first == stamp }?.let {
            return copyItems(it.second)
        }
        if (!file.isFile) {
            queueCache = stamp to emptyList()
            return emptyList()
        }
        val parsed = try {
            val root = JsonParser.parseString(file.readText())
            if (!root.isJsonArray) return emptyList()
            root.asJsonArray.mapNotNull {
                if (it.isJsonObject) {
                    FleetQueueItem.fromJson(it.asJsonObject)
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
        queueCache = stamp to copyItems(parsed)
        return parsed
    }

    private fun write(items: List<FleetQueueItem>) {
        dir.mkdirs()
        val array = JsonArray()
        items.forEach { array.add(it.toJson()) }
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeText(array.toString())
        ownerOnly(tmp)
        if (!tmp.renameTo(file)) {
            file.writeText(array.toString())
            tmp.delete()
        }
        ownerOnly(file)
        queueCache = queueStamp() to copyItems(items)
    }

    private fun ownerOnly(target: File) {
        try {
            target.setReadable(false, false)
            target.setReadable(true, true)
            target.setWritable(false, false)
            target.setWritable(true, true)
        } catch (e: Exception) {
        }
    }

    companion object {
        const val MAX_ITEMS = 500
        const val MAX_AUDIT_LINES = 1000
    }
}

data class FleetOutcome(
    val ok: Boolean,
    val queued: Boolean,
    val requestId: String,
    val message: String,
    val result: JsonObject? = null
)

class FleetService(
    private val store: MeshStore,
    private val queue: FleetQueueStore,
    private val ownName: String,
    private val ownEndpoint: () -> String,
    private val ownAppVersion: () -> String,
    private val ownDeviceId: () -> String,
    private val executor: FleetExecutor,
    private val transport: FleetTransport = HttpFleetTransport(),
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private val random = SecureRandom()
    private val permits = Semaphore(4)

    fun peers(): List<MeshPeer> = store.peers()
        .filter { it.computerName.isBlank() && it.computerId.isBlank() }

    /** Fleet counts for the watchdog heartbeat: peers,
     * online peers, queued work. Counts only. */
    fun summary(): Triple<Int, Int, Int> {
        val now = System.currentTimeMillis()
        val peers = peers()
        return Triple(
            peers.size,
            peers.count { FleetProtocol.online(it.lastSeenMs, now) },
            queue.list().count { it.state == "queued" }
        )
    }

    fun peer(fingerprint: String): MeshPeer? = store.peer(fingerprint)

    fun queueFor(fingerprint: String): List<FleetQueueItem> {
        queue.expire(nowMs())
        return queue.forPeer(fingerprint)
    }

    /** Greet one known peer and learn its live reading. The
     * pairing nonce is present only right after a confirmed scan,
     * so the showing phone can record the scanner as the mutual
     * half of the same owner confirmed pairing. */
    fun hello(
        peer: MeshPeer,
        pairingNonce: String = "",
        chosenTrust: String = ""
    ): FleetOutcome {
        val endpoint = FleetProtocol.cleanEndpoint(peer.endpoint)
        if (endpoint.isEmpty()) {
            return FleetOutcome(
                false, false, "",
                "No fleet road is known for ${peer.name} yet. Scan this phone code from that phone, or scan a fresh code from that phone."
            )
        }
        val requestId = newId()
        val nonce = newNonce()
        val body = helloBody(requestId, nonce).apply {
            if (pairingNonce.isNotBlank()) {
                addProperty("pairingNonce", pairingNonce)
            }
            if (chosenTrust.isNotBlank()) {
                addProperty("chosenTrust", chosenTrust)
            }
        }
        val envelope = store.signNext("hello", peer.fingerprint, body, nowMs())
        return try {
            val answer = postEnvelope(endpoint, "/fleet/hello", envelope)
            val result = verifyResponse(answer, peer, requestId, nonce)
            updatePeerFromReading(peer, result)
            FleetOutcome(
                true, false, requestId,
                "${peer.name} answered the fleet hello.", result
            )
        } catch (e: Exception) {
            markPeerError(peer, e)
            FleetOutcome(
                false, false, requestId,
                cleanError(e, "${peer.name} did not answer the fleet hello.")
            )
        }
    }

    /** Send one dashboard operation to one selected peer. A
     * transport failure queues the exact signed request for the
     * mailbox. A signed refusal from the peer never queues. */
    fun request(
        fingerprint: String,
        operation: String,
        params: JsonObject = JsonObject(),
        powerfulApproved: Boolean = false,
        queueWhenOffline: Boolean = true
    ): FleetOutcome {
        val peer = store.peer(fingerprint)
            ?: return FleetOutcome(
                false, false, "",
                "That phone is not in this family record."
            )
        if (!FleetProtocol.allowed(peer.trust, operation)) {
            return FleetOutcome(
                false, false, "",
                FleetProtocol.trustWords(peer.trust)
            )
        }
        if (operation in FleetProtocol.POWERFUL_OPERATIONS &&
            !powerfulApproved
        ) {
            return FleetOutcome(
                false, false, "",
                "Powerful fleet work needs the owner confirm step."
            )
        }
        if (params.toString().toByteArray(Charsets.UTF_8).size >
            FleetProtocol.MAX_REQUEST_BYTES / 2
        ) {
            return FleetOutcome(
                false, false, "", "That fleet request is too large."
            )
        }
        val requestId = newId()
        val nonce = newNonce()
        val now = nowMs()
        val body = JsonObject().apply {
            addProperty("fleetVersion", FleetProtocol.VERSION)
            addProperty("type", "request")
            addProperty("requestId", requestId)
            addProperty("nonce", nonce)
            addProperty("familyId", store.family().id)
            addProperty("operation", operation)
            addProperty("powerfulApproved", powerfulApproved)
            addProperty(
                "expiresAtMs",
                now + if (queueWhenOffline) {
                    FleetProtocol.QUEUE_LIFE_MS
                } else {
                    FleetProtocol.REQUEST_LIFE_MS
                }
            )
            add("params", params.deepCopy())
            add("sender", senderReading())
        }
        val envelope = store.signNext(
            "task", peer.fingerprint, body, now
        )
        val endpoint = FleetProtocol.cleanEndpoint(peer.endpoint)
        if (endpoint.isNotEmpty()) {
            try {
                val answer = postEnvelope(
                    endpoint, "/fleet/request", envelope
                )
                val result = verifyResponse(
                    answer, peer, requestId, nonce
                )
                updatePeerFromReading(peer, result)
                queue.audit(
                    peer.fingerprint, operation, requestId,
                    if (result.fleetBool("ok")) "done" else "refused",
                    nowMs()
                )
                return FleetOutcome(
                    result.fleetBool("ok"), false, requestId,
                    result.fleetText("message").ifEmpty {
                        if (result.fleetBool("ok")) {
                            "Work landed on ${peer.name}."
                        } else {
                            "Work was refused by ${peer.name}."
                        }
                    },
                    result.get("result")
                        ?.takeIf { it.isJsonObject }
                        ?.asJsonObject
                )
            } catch (e: FleetRefusal) {
                markPeerError(peer, e)
                val wrongPhone = (e.message ?: "").contains(
                    "addressed to another phone"
                )
                if (!wrongPhone || !queueWhenOffline) {
                    queue.audit(
                        peer.fingerprint, operation, requestId,
                        "refused", nowMs()
                    )
                    return FleetOutcome(
                        false, false, requestId,
                        cleanError(e, "Fleet work failed.")
                    )
                }
            } catch (e: Exception) {
                markPeerError(peer, e)
                if (!queueWhenOffline) {
                    return FleetOutcome(
                        false, false, requestId,
                        cleanError(e, "${peer.name} did not answer.")
                    )
                }
            }
        } else if (!queueWhenOffline) {
            return FleetOutcome(
                false, false, requestId,
                "No fleet road is known for ${peer.name} yet."
            )
        }
        val item = queue.put(
            FleetQueueItem(
                id = requestId,
                peerFingerprint = peer.fingerprint,
                operation = operation,
                envelope = envelope.toJson(),
                createdAtMs = now,
                expiresAtMs = now + FleetProtocol.QUEUE_LIFE_MS,
                nextAttemptMs = now + backoffMs(1),
                state = "queued",
                error = if (endpoint.isEmpty()) {
                    "Waiting for that phone to collect from this mailbox."
                } else {
                    "Direct road did not answer. Waiting in this mailbox."
                }
            )
        )
        queue.audit(
            peer.fingerprint, operation, requestId, "queued", nowMs()
        )
        return FleetOutcome(
            false, true, item.id,
            "Queued for ${peer.name}. It will run when that phone collects it or the direct road answers, and it expires in one day."
        )
    }

    /** Retry a bounded number of due direct roads. Mailbox
     * collection remains available while this runs. */
    fun retryDue(limit: Int = 4): Int {
        var landed = 0
        for (item in queue.due(nowMs(), limit)) {
            val peer = store.peer(item.peerFingerprint) ?: continue
            val endpoint = FleetProtocol.cleanEndpoint(peer.endpoint)
            if (endpoint.isEmpty()) continue
            val envelope = try {
                MeshEnvelope.fromJson(item.envelope)
            } catch (e: Exception) {
                queue.update(item.id) {
                    it.copy(state = "failed", error = "Queued envelope could not be read.")
                }
                continue
            }
            val body = envelope.body.takeIf { it.isJsonObject }
                ?.asJsonObject ?: continue
            val requestId = body.fleetText("requestId")
            val nonce = body.fleetText("nonce")
            try {
                val answer = postEnvelope(
                    endpoint, "/fleet/request", envelope
                )
                val result = verifyResponse(
                    answer, peer, requestId, nonce
                )
                queue.update(item.id) {
                    it.copy(
                        state = if (result.fleetBool("ok")) {
                            "done"
                        } else {
                            "failed"
                        },
                        attempts = it.attempts + 1,
                        result = result.get("result")
                            ?.takeIf { value -> value.isJsonObject }
                            ?.asJsonObject,
                        error = if (result.fleetBool("ok")) {
                            ""
                        } else {
                            result.fleetText("message")
                        }
                    )
                }
                updatePeerFromReading(peer, result)
                landed++
            } catch (e: FleetRefusal) {
                val wrongPhone = (e.message ?: "").contains(
                    "addressed to another phone"
                )
                val attempts = item.attempts + 1
                queue.update(item.id) {
                    it.copy(
                        state = if (wrongPhone) "queued" else "failed",
                        attempts = attempts,
                        nextAttemptMs = nowMs() + backoffMs(attempts),
                        error = cleanError(e, "Fleet work was refused.")
                    )
                }
            } catch (e: Exception) {
                val attempts = item.attempts + 1
                queue.update(item.id) {
                    it.copy(
                        attempts = attempts,
                        nextAttemptMs = nowMs() + backoffMs(attempts),
                        error = cleanError(e, "Direct road did not answer.")
                    )
                }
            }
        }
        return landed
    }

    /**
     * True when a dark fleet pass can do real work. A
     * known peer road can carry mailbox work or a stale
     * greeting. Queued direct work can retry. With
     * neither, the pass would only reread stores and
     * discover empty state, so dark sync parks it.
     * Incoming fleet doors stay instant event roads.
     */
    fun hasDarkWork(): Boolean {
        val peerRoad = peers().any {
            it.trust != "guest" &&
                FleetProtocol.cleanEndpoint(it.endpoint)
                    .isNotEmpty()
        }
        if (peerRoad) return true
        return queue.list().any { it.state == "queued" }
    }

    /** One bounded fleet pass for the sync cadence. Retry due
     * direct work, collect mailbox work, and greet a small
     * number of stale peers so readings stay honest. No
     * permanent connection is held for any phone. */
    fun tick() {
        try { retryDue(4) } catch (e: Exception) { }
        try { pollMailboxes(8) } catch (e: Exception) { }
        val stale = peers()
            .filter {
                it.trust != "guest" &&
                    FleetProtocol.cleanEndpoint(it.endpoint)
                        .isNotEmpty() &&
                    !FleetProtocol.online(it.lastSeenMs, nowMs())
            }
            .sortedBy { it.lastSeenMs }
            .take(2)
        for (peer in stale) {
            try { hello(peer) } catch (e: Exception) { }
        }
    }

    /** Poll every known family or trusted peer endpoint that can
     * act as a mailbox leader for this phone. The scan and hello
     * exchange teaches each side the other endpoint, so this is a
     * small bounded set in practice. Guest peers are not polled. */
    fun pollMailboxes(limit: Int = 8): Int {
        var executed = 0
        val leaders = peers()
            .filter {
                it.trust != "guest" &&
                    FleetProtocol.cleanEndpoint(it.endpoint).isNotEmpty()
            }
            .sortedByDescending { it.lastSeenMs }
            .take(limit.coerceIn(1, 32))
        for (leader in leaders) {
            executed += pollLeader(leader)
        }
        return executed
    }

    private fun pollLeader(leader: MeshPeer): Int {
        val requestId = newId()
        val nonce = newNonce()
        val body = helloBody(requestId, nonce).apply {
            addProperty("type", "poll")
        }
        val envelope = store.signNext(
            "coordination", leader.fingerprint, body, nowMs()
        )
        val answer = try {
            postEnvelope(
                FleetProtocol.cleanEndpoint(leader.endpoint),
                "/fleet/poll", envelope
            )
        } catch (e: Exception) {
            return 0
        }
        val result = try {
            verifyResponse(answer, leader, requestId, nonce)
        } catch (e: Exception) {
            return 0
        }
        updatePeerFromReading(leader, result)
        val inner = result.get("result")
            ?.takeIf { it.isJsonObject }?.asJsonObject
        val requests = inner?.get("requests")
            ?.takeIf { it.isJsonArray }?.asJsonArray ?: return 0
        var executed = 0
        for (entry in requests.take(8)) {
            if (!entry.isJsonObject) continue
            val queuedEnvelope = try {
                MeshEnvelope.fromJson(entry.asJsonObject)
            } catch (e: Exception) {
                continue
            }
            val response = handleRequest(queuedEnvelope)
            try {
                postEnvelope(
                    FleetProtocol.cleanEndpoint(leader.endpoint),
                    "/fleet/result", response
                )
                executed++
            } catch (e: Exception) {
            }
        }
        return executed
    }

    // Incoming doors. DashboardServer hands raw JSON here after
    // its body cap. Every answer is a signed envelope.

    fun handleHelloJson(raw: String): Pair<Int, String> =
        handleJson(raw) { handleHello(it) }

    fun handleRequestJson(raw: String): Pair<Int, String> =
        handleJson(raw) { handleRequest(it) }

    fun handlePollJson(raw: String): Pair<Int, String> =
        handleJson(raw) { handlePoll(it) }

    fun handleResultJson(raw: String): Pair<Int, String> =
        handleJson(raw) { handleResult(it) }

    private fun handleJson(
        raw: String,
        handle: (MeshEnvelope) -> MeshEnvelope
    ): Pair<Int, String> {
        if (raw.toByteArray(Charsets.UTF_8).size >
            FleetProtocol.MAX_REQUEST_BYTES
        ) return 413 to errorJson("That fleet message is too large.")
        val envelope = try {
            val parsed = JsonParser.parseString(raw)
            if (!parsed.isJsonObject) {
                return 400 to errorJson("That fleet message could not be read.")
            }
            MeshEnvelope.fromJson(parsed.asJsonObject)
        } catch (e: Exception) {
            return 400 to errorJson("That fleet message could not be read.")
        }
        return try {
            if (!permits.tryAcquire()) {
                return 429 to errorJson(
                    "This phone is already carrying fleet work. Try again shortly."
                )
            }
            try {
                200 to handle(envelope).toJson().toString()
            } finally {
                permits.release()
            }
        } catch (e: FleetRefusal) {
            403 to errorJson(e.message ?: "Fleet work was refused.")
        } catch (e: Exception) {
            500 to errorJson("Fleet work failed on this phone.")
        }
    }

    internal fun handleHello(envelope: MeshEnvelope): MeshEnvelope {
        val body = verifiedBody(envelope, recordReplay = true)
        val peer = peerForIncoming(envelope, body, allowPairing = true)
        updatePeerFromReading(peer, body)
        return responseEnvelope(
            peer, body, ok = true,
            message = "Fleet hello answered by $ownName.",
            result = senderReading()
        )
    }

    internal fun handleRequest(envelope: MeshEnvelope): MeshEnvelope {
        val body = verifiedBody(envelope, recordReplay = true)
        val peer = peerForIncoming(envelope, body, allowPairing = false)
        updatePeerFromReading(peer, body)
        val operation = body.fleetText("operation")
        val requestId = body.fleetText("requestId")
        if (!FleetProtocol.allowed(peer.trust, operation)) {
            queue.audit(
                peer.fingerprint, operation, requestId,
                "refused", nowMs()
            )
            return responseEnvelope(
                peer, body, ok = false,
                message = FleetProtocol.trustWords(peer.trust),
                result = JsonObject()
            )
        }
        val powerfulApproved = body.fleetBool("powerfulApproved")
        if (operation in FleetProtocol.POWERFUL_OPERATIONS &&
            !powerfulApproved
        ) {
            return responseEnvelope(
                peer, body, ok = false,
                message = "Powerful fleet work needs the owner confirm step.",
                result = JsonObject()
            )
        }
        val params = body.get("params")
            ?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        return try {
            val result = executor.execute(
                operation, params.deepCopy(), peer, powerfulApproved
            )
            if (result.toString().toByteArray(Charsets.UTF_8).size >
                FleetProtocol.MAX_RESPONSE_BYTES / 2
            ) {
                throw FleetRefusal("That fleet answer is too large.")
            }
            queue.audit(
                peer.fingerprint, operation, requestId, "done", nowMs()
            )
            responseEnvelope(
                peer, body, ok = true,
                message = "Work landed on $ownName.",
                result = result
            )
        } catch (e: FleetRefusal) {
            queue.audit(
                peer.fingerprint, operation, requestId,
                "refused", nowMs()
            )
            responseEnvelope(
                peer, body, ok = false,
                message = e.message ?: "Fleet work was refused.",
                result = JsonObject()
            )
        } catch (e: Exception) {
            queue.audit(
                peer.fingerprint, operation, requestId,
                "failed", nowMs()
            )
            responseEnvelope(
                peer, body, ok = false,
                message = "Fleet work failed on $ownName.",
                result = JsonObject()
            )
        }
    }

    internal fun handlePoll(envelope: MeshEnvelope): MeshEnvelope {
        val body = verifiedBody(envelope, recordReplay = true)
        val peer = peerForIncoming(envelope, body, allowPairing = false)
        updatePeerFromReading(peer, body)
        if (peer.trust == "guest") {
            throw FleetRefusal(FleetProtocol.trustWords(peer.trust))
        }
        queue.expire(nowMs())
        val due = queue.list()
            .filter {
                it.peerFingerprint == peer.fingerprint &&
                    it.state == "queued" &&
                    it.expiresAtMs > nowMs()
            }
            .sortedBy { it.createdAtMs }
            .take(8)
        val requests = JsonArray()
        for (item in due) {
            requests.add(item.envelope.deepCopy())
            queue.update(item.id) {
                it.copy(
                    attempts = it.attempts + 1,
                    nextAttemptMs = nowMs() + backoffMs(it.attempts + 1),
                    error = "Collected by that phone. Waiting for its signed result."
                )
            }
        }
        val result = senderReading().apply {
            add("requests", requests)
        }
        return responseEnvelope(
            peer, body, ok = true,
            message = if (due.isEmpty()) {
                "No queued fleet work waits here."
            } else {
                "Queued fleet work handed to ${peer.name}."
            },
            result = result
        )
    }

    internal fun handleResult(envelope: MeshEnvelope): MeshEnvelope {
        val body = verifiedBody(envelope, recordReplay = true)
        val peer = peerForIncoming(envelope, body, allowPairing = false)
        updatePeerFromReading(peer, body)
        val requestId = body.fleetText("requestId")
        val item = queue.list().firstOrNull {
            it.id == requestId &&
                it.peerFingerprint == peer.fingerprint
        } ?: throw FleetRefusal("That fleet result names no queued work here.")
        val queuedBody = MeshEnvelope.fromJson(item.envelope).body
            .takeIf { it.isJsonObject }?.asJsonObject
            ?: throw FleetRefusal("That queued fleet work could not be read.")
        if (body.fleetText("nonce") != queuedBody.fleetText("nonce")) {
            throw FleetRefusal("That fleet result does not bind to the queued request.")
        }
        val ok = body.fleetBool("ok")
        queue.update(item.id) {
            it.copy(
                state = if (ok) "done" else "failed",
                result = body.get("result")
                    ?.takeIf { value -> value.isJsonObject }
                    ?.asJsonObject,
                error = if (ok) "" else body.fleetText("message")
            )
        }
        queue.audit(
            peer.fingerprint, item.operation, requestId,
            if (ok) "done" else "failed", nowMs()
        )
        return responseEnvelope(
            peer, body, ok = true,
            message = "Fleet result recorded.",
            result = senderReading()
        )
    }

    private fun verifiedBody(
        envelope: MeshEnvelope,
        recordReplay: Boolean
    ): JsonObject {
        if (envelope.to != store.fingerprint()) {
            throw FleetRefusal("That fleet message is addressed to another phone.")
        }
        val body = envelope.body.takeIf { it.isJsonObject }
            ?.asJsonObject ?: throw FleetRefusal(
                "That fleet message body could not be read."
            )
        if (body.fleetLong("fleetVersion") !=
            FleetProtocol.VERSION.toLong()
        ) {
            throw FleetRefusal("That fleet message speaks an unknown version.")
        }
        val expires = body.fleetLong("expiresAtMs")
        if (expires > 0L && expires <= nowMs()) {
            throw FleetRefusal("That fleet message has expired. Nothing ran.")
        }
        val issued = try {
            java.time.Instant.parse(envelope.ts).toEpochMilli()
        } catch (e: Exception) {
            0L
        }
        if (issued <= 0L ||
            kotlin.math.abs(nowMs() - issued) >
            FleetProtocol.QUEUE_LIFE_MS + FleetProtocol.REQUEST_LIFE_MS
        ) {
            throw FleetRefusal("That fleet message time is outside the accepted window.")
        }
        val refusal = if (recordReplay) {
            store.verifyAndRecordFleet(envelope)
        } else {
            MeshEnvelopeCodec.verify(envelope)
        }
        if (refusal != null) throw FleetRefusal(refusal)
        return body
    }

    private fun peerForIncoming(
        envelope: MeshEnvelope,
        body: JsonObject,
        allowPairing: Boolean
    ): MeshPeer {
        var peer = store.peer(envelope.from)
        val familyId = body.fleetText("familyId")
        val ownFamily = store.family().id
        if (familyId.isNotBlank() && familyId != ownFamily) {
            throw FleetRefusal("That fleet message belongs to another family.")
        }
        if (peer == null && allowPairing) {
            val nonce = body.fleetText("pairingNonce")
            val trust = body.fleetText("chosenTrust").lowercase()
            if (nonce.isBlank() ||
                !store.consumePairingNonce(nonce, nowMs()) ||
                !MeshProtocol.validTrust(trust)
            ) {
                throw FleetRefusal(
                    "That phone is not paired here yet. Pair inside the family first."
                )
            }
            val sender = body.get("sender")
                ?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
            peer = store.recordPeer(
                MeshPeer(
                    fingerprint = envelope.from,
                    name = sender.fleetText("name")
                        .ifEmpty { "AGT phone" },
                    kind = "phone",
                    publicKey = envelope.publicKey,
                    trust = trust,
                    familyId = ownFamily,
                    familyName = store.family().name,
                    endpoint = FleetProtocol.cleanEndpoint(
                        sender.fleetText("endpoint")
                    ),
                    appVersion = sender.fleetText("appVersion"),
                    deviceId = sender.fleetText("deviceId"),
                    capabilities = sender.fleetStrings("capabilities"),
                    lastSeenMs = nowMs(),
                    lastState = "Online"
                )
            )
        }
        val known = peer ?: throw FleetRefusal(
            "That phone is not paired here yet. Pair inside the family first."
        )
        if (known.publicKey != envelope.publicKey) {
            throw FleetRefusal(
                "That fleet message key does not match the paired record."
            )
        }
        if (known.familyId.isNotBlank() &&
            known.familyId != ownFamily
        ) {
            throw FleetRefusal("That paired phone belongs to another family.")
        }
        return known
    }

    private fun responseEnvelope(
        peer: MeshPeer,
        requestBody: JsonObject,
        ok: Boolean,
        message: String,
        result: JsonObject
    ): MeshEnvelope {
        val body = JsonObject().apply {
            addProperty("fleetVersion", FleetProtocol.VERSION)
            addProperty("type", "response")
            addProperty("requestId", requestBody.fleetText("requestId"))
            addProperty("nonce", requestBody.fleetText("nonce"))
            addProperty("familyId", store.family().id)
            addProperty("operation", requestBody.fleetText("operation"))
            addProperty("ok", ok)
            addProperty("message", message.take(500))
            addProperty(
                "expiresAtMs",
                nowMs() + FleetProtocol.REQUEST_LIFE_MS
            )
            add("result", result.deepCopy())
            add("sender", senderReading())
        }
        return store.signNext("coordination", peer.fingerprint, body, nowMs())
    }

    private fun verifyResponse(
        envelope: MeshEnvelope,
        peer: MeshPeer,
        requestId: String,
        nonce: String
    ): JsonObject {
        if (envelope.from != peer.fingerprint) {
            throw FleetRefusal("That fleet answer came from another phone.")
        }
        val body = verifiedBody(envelope, recordReplay = true)
        if (body.fleetText("type") != "response" ||
            body.fleetText("requestId") != requestId ||
            body.fleetText("nonce") != nonce
        ) {
            throw FleetRefusal("That fleet answer does not bind to this request.")
        }
        val known = store.peer(peer.fingerprint)
        if (known == null || known.publicKey != envelope.publicKey) {
            throw FleetRefusal(
                "That fleet answer key does not match the paired record."
            )
        }
        return body
    }

    private fun postEnvelope(
        endpoint: String,
        path: String,
        envelope: MeshEnvelope
    ): MeshEnvelope {
        val answer = transport.post(
            endpoint, path, envelope.toJson().toString()
        )
        if (answer.status !in 200..299) {
            val message = try {
                JsonParser.parseString(answer.body)
                    .asJsonObject.fleetText("error")
            } catch (e: Exception) {
                ""
            }
            throw FleetRefusal(
                message.ifEmpty {
                    "That phone refused the fleet message."
                }
            )
        }
        val parsed = try {
            JsonParser.parseString(answer.body)
        } catch (e: Exception) {
            throw FleetRefusal("That fleet answer could not be read.")
        }
        if (!parsed.isJsonObject) {
            throw FleetRefusal("That fleet answer could not be read.")
        }
        return MeshEnvelope.fromJson(parsed.asJsonObject)
    }

    private fun helloBody(requestId: String, nonce: String): JsonObject =
        JsonObject().apply {
            addProperty("fleetVersion", FleetProtocol.VERSION)
            addProperty("type", "hello")
            addProperty("requestId", requestId)
            addProperty("nonce", nonce)
            addProperty("familyId", store.family().id)
            addProperty("operation", "fleet.hello")
            addProperty(
                "expiresAtMs",
                nowMs() + FleetProtocol.REQUEST_LIFE_MS
            )
            add("sender", senderReading())
        }

    private fun senderReading(): JsonObject = JsonObject().apply {
        addProperty("name", ownName.take(80))
        addProperty("kind", "phone")
        addProperty(
            "endpoint",
            FleetProtocol.cleanEndpoint(ownEndpoint())
        )
        addProperty("appVersion", ownAppVersion().take(40))
        addProperty("deviceId", ownDeviceId().take(80))
        addProperty("familyId", store.family().id)
        addProperty("familyName", store.family().name)
        val caps = JsonArray()
        FleetProtocol.CAPABILITIES.forEach { caps.add(it) }
        add("capabilities", caps)
        addProperty("atMs", nowMs())
    }

    private fun updatePeerFromReading(
        peer: MeshPeer,
        body: JsonObject
    ) {
        val sender = body.get("sender")
            ?.takeIf { it.isJsonObject }?.asJsonObject
            ?: body.get("result")
                ?.takeIf { it.isJsonObject }?.asJsonObject
            ?: JsonObject()
        val endpoint = FleetProtocol.cleanEndpoint(
            sender.fleetText("endpoint")
        )
        val updated = peer.copy(
            name = sender.fleetText("name").ifEmpty { peer.name },
            kind = "phone",
            endpoint = endpoint.ifEmpty { peer.endpoint },
            appVersion = sender.fleetText("appVersion")
                .ifEmpty { peer.appVersion },
            deviceId = sender.fleetText("deviceId")
                .ifEmpty { peer.deviceId },
            capabilities = sender.fleetStrings("capabilities")
                .ifEmpty { peer.capabilities },
            lastSeenMs = nowMs(),
            lastState = "Online",
            lastError = ""
        )
        try {
            store.recordPeer(updated)
        } catch (e: Exception) {
        }
    }

    private fun markPeerError(peer: MeshPeer, error: Exception) {
        try {
            store.recordPeer(
                peer.copy(
                    lastState = if (peer.endpoint.isBlank()) {
                        "Known, road not learned"
                    } else {
                        "Offline"
                    },
                    lastError = cleanError(
                        error, "Fleet road did not answer."
                    ).take(240)
                )
            )
        } catch (e: Exception) {
        }
    }

    private fun backoffMs(attempts: Int): Long {
        val shift = attempts.coerceIn(1, 6)
        return (30_000L shl (shift - 1)).coerceAtMost(30L * 60L * 1000L)
    }

    private fun newId(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun newNonce(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(bytes)
    }

    private fun cleanError(error: Exception, fallback: String): String {
        val words = (error.message ?: fallback)
            .replace(Regex("https?://\\S+"), "the fleet road")
            .take(400)
        return words.ifBlank { fallback }
    }

    private fun errorJson(message: String): String =
        JsonObject().apply {
            addProperty("error", message.take(400))
        }.toString()
}

fun JsonObject.fleetText(key: String): String = try {
    val value = get(key)
    if (value != null && value.isJsonPrimitive &&
        value.asJsonPrimitive.isString
    ) value.asString else ""
} catch (e: Exception) {
    ""
}

fun JsonObject.fleetLong(key: String): Long = try {
    get(key)?.asLong ?: 0L
} catch (e: Exception) {
    0L
}

fun JsonObject.fleetBool(key: String): Boolean = try {
    get(key)?.asBoolean ?: false
} catch (e: Exception) {
    false
}

fun JsonObject.fleetStrings(key: String): List<String> = try {
    val value = get(key)
    if (value != null && value.isJsonArray) {
        value.asJsonArray.mapNotNull {
            if (it.isJsonPrimitive && it.asJsonPrimitive.isString) {
                it.asString.take(80)
            } else {
                null
            }
        }.distinct().take(64)
    } else {
        emptyList()
    }
} catch (e: Exception) {
    emptyList()
}

fun fleetHashWords(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}
