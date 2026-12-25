package com.novainc.agt.legs

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.novainc.agt.core.AgtConfig
import com.novainc.agt.core.AgtStore
import com.novainc.agt.core.CadencePolicy
import com.novainc.agt.core.ResidualCounters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * The Firebase leg: realtime presence and the wake-up doorbell, over the
 * Realtime Database REST API. Firebase is presence and doorbell only,
 * never the database of record: Supabase Postgres stays the truth.
 *
 * Auth: the app uses a Firebase custom token for this node
 * alone. Automatic provisioning delivers it Phoenix signed and
 * sealed to this phone credential key after scan and approve
 * enrollment, and the activation loop renews it the same way
 * before it dies. A legacy signed Supabase job (kind
 * firebase_token) can still land one, verified against the
 * Phoenix public key baked into the build. Nobody enters a
 * secret on the phone. Until a token arrives the leg reports
 * NOT_CONFIGURED and the doorbell falls back to the poll.
 *
 * A custom token dies 1 hour after it is minted. The
 * provisioning loop asks for a fresh one well before that, and
 * JobEngine pokes refreshNow() the moment a new token is saved, so
 * the leg applies it instantly. A stored token whose own expiry has
 * passed is treated as no token at all: the leg waits for the fresh
 * one instead of failing against RTDB with a dead key.
 */
class FirebaseLeg(
    private val store: AgtStore,
    private val screenOn: () -> Boolean = { true }
) {
    enum class State { OFF, NOT_CONFIGURED, CONNECTED, ERROR }

    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(State.OFF)
    val state: StateFlow<State> = _state

    private val _detail = MutableStateFlow("")
    val detail: StateFlow<String> = _detail

    /** Last measured presence write round trip in milliseconds.
     * Null until the first real write lands. */
    private val _latencyMs = MutableStateFlow<Long?>(null)
    val latencyMs: StateFlow<Long?> = _latencyMs

    private var loop: Job? = null
    var onWake: (() -> Unit)? = null

    /** Phoenix can push an instant alert to this phone by writing
     * {"at": <ms>, "title": "...", "message": "..."} to the alert node.
     * It lands as a high importance notification via AlertNotifier. */
    var onAlert: ((title: String, message: String, kind: String) -> Unit)? = null

    /** The FeatureHost publisher points at new spec versions by
     * writing {"version": <n>, "sha256": "..."} to the feature node.
     * The pointer is a delivery hint only, never a trust source:
     * the fetcher downloads the spec from Supabase and verifies its
     * signature before anything is accepted. */
    var onFeaturePointer: ((version: Long) -> Unit)? = null

    /** The newest feature pointer version this leg has seen, or 0
     * when none has been seen. Read by the fetch transport. */
    @Volatile
    var featurePointerVersion: Long = 0
        private set

    private var lastPresenceAtMs: Long = 0
    private var lastWake: Long = 0
    private var lastAlert: Long = 0
    private var lastFeaturePointer: Long = 0

    @Volatile private var idToken: String = ""
    @Volatile private var idTokenExpiryMs: Long = 0

    /** ETag of the last dark host node answer. The dark
     * read asks for the whole host node, which carries
     * the telemetry this leg itself wrote, so an
     * unchanged node is the common case between presence
     * writes. A conditional request lets the server
     * answer with no body at all in that case, and the
     * signals from the last full answer stand, since
     * every signal apply is already guarded by its own
     * newest stamp. A server that ignores the condition
     * simply answers in full, exactly as before. */
    @Volatile private var hostNodeEtag: String = ""

    // Start parameters, kept so refreshNow() can restart the loop the
    // instant a fresh token is saved by JobEngine.
    private var startScope: CoroutineScope? = null
    private var startDeviceId: String = ""
    private var startTelemetry: (() -> JsonObject)? = null
    @Volatile private var lastCustomToken: String = ""

    /** The last custom token that completed a full presence cycle.
     * Once a token has connected successfully it is proven usable;
     * later transient state changes (a failed cycle, or the restart
     * that every fresh key triggers) must not un-prove it. */
    @Volatile private var provenCustomToken: String = ""

    /** Consecutive failed cycles in the current loop. A proven key
     * tolerates the first failures without flipping the leg to
     * ERROR: one network drop must not read as a dead key. Reset to
     * zero by every successful cycle. */
    @Volatile private var consecutiveFailures: Int = 0

    /** Record a token as proven: in memory for this process, and
     * persisted in settings so the proof survives a restart (the
     * process can die mid-outage, and on the way back the flag must
     * still know this key worked). Persisted only when it changes,
     * so the presence cadence does not rewrite settings forever. */
    private fun markProven(custom: String) {
        // Already proven in this process means the
        // persisted copy was written when the proof first
        // landed, so the settings update below would only
        // reload settings to learn nothing changed. It
        // ran on every cycle, every two seconds lit.
        if (provenCustomToken == custom) return
        provenCustomToken = custom
        try {
            store.updateSettings { s ->
                if (s.provenFirebaseToken == custom) s else s.copy(provenFirebaseToken = custom)
            }
        } catch (e: Exception) {
            // Persistence is a hardening copy; the in-memory proof
            // above still holds for this process.
        }
    }

    /** Whether the current custom token has a proof anywhere:
     * in memory, persisted from an earlier process, or connected
     * right now. */
    private fun hasProof(custom: String, persistedProven: String): Boolean =
        _state.value == State.CONNECTED || provenCustomToken == custom || persistedProven == custom

    /** The stored token is a Firebase custom token minted by Phoenix.
     * RTDB REST wants an ID token, so exchange the custom token at the
     * Identity Toolkit endpoint (cached for 50 minutes). If the exchange
     * fails, fall back to the stored token itself so behaviour never
     * regresses below the original direct use. */
    private fun authToken(customToken: String): String {
        val now = System.currentTimeMillis()
        if (idToken.isNotEmpty() && now < idTokenExpiryMs) return idToken
        return try {
            val body = JsonObject().apply {
                addProperty("token", customToken)
                addProperty("returnSecureToken", true)
            }
            val req = Request.Builder()
                .url("https://identitytoolkit.googleapis.com/v1/accounts:signInWithCustomToken?key=${AgtConfig.FIREBASE_API_KEY}")
                .post(gson.toJson(body).toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return customToken
                val obj = com.google.gson.JsonParser.parseString(resp.body?.string() ?: "").asJsonObject
                val id = obj.get("idToken")?.asString ?: return customToken
                idToken = id
                idTokenExpiryMs = now + 50 * 60 * 1000
                id
            }
        } catch (e: Exception) {
            customToken
        }
    }

    private fun firebaseDelayMs(cycle: Int): Long {
        val lit = screenOn()
        val interval = CadencePolicy.firebaseCycleMs(lit, cycle)
        return if (lit || cycle < CadencePolicy.FIREBASE_LAUNCH_FAST_CYCLES) {
            interval
        } else {
            CadencePolicy.darkDelayMs(
                false, interval, 9_000L,
                System.currentTimeMillis()
            )
        }
    }

    fun start(scope: CoroutineScope, deviceId: String, telemetry: () -> JsonObject) {
        startScope = scope
        startDeviceId = deviceId
        startTelemetry = telemetry
        // Restarting the loop must not blank the state: every fresh
        // key delivery lands here via refreshNow(), and a restart
        // that passes through OFF is exactly what made the
        // firebaseKeySet flag flap on deliveries that worked.
        cancelLoop()
        loop = scope.launch(Dispatchers.IO) {
            var cycle = 0
            while (isActive) {
                ResidualCounters.record("loop.firebase")
                val settings = store.loadSettings()
                val custom = settings.firebaseToken
                if (custom != lastCustomToken) {
                    // A fresh key landed: drop the cached ID token so
                    // the next exchange uses the new key, not the old.
                    lastCustomToken = custom
                    idToken = ""
                    idTokenExpiryMs = 0
                }
                val expiry = if (custom.isBlank()) null else tokenExpiryMs(custom)
                if (custom.isBlank() || (expiry != null && System.currentTimeMillis() > expiry)) {
                    _state.value = State.NOT_CONFIGURED
                    _detail.value = "Waiting for this node own " +
                        "Firebase key. Join this phone to the " +
                        "fleet from Join fleet. Activation " +
                        "then issues and renews its own key. " +
                        "FCM push can already be registered " +
                        "while this key waits. Poll road " +
                        "carries jobs meanwhile."
                    // Waiting for a key follows the same
                    // screen aware cadence. The key itself
                    // still lands instantly through
                    // refreshNow when its job saves it, so
                    // the stretched dark wait costs nothing.
                    delay(firebaseDelayMs(cycle))
                    cycle++
                    continue
                }
                try {
                    val token = authToken(custom)
                    val lit = screenOn()
                    // Presence pace and cycle pace both read
                    // the screen fresh. Screen on keeps the
                    // two second doorbell and ten second
                    // presence. The dark cycle stretches,
                    // presence stretches with it, one
                    // combined host read carries wake, alert
                    // and feature pointer together, and the
                    // push wake road carries instant rings
                    // while the phone sleeps.
                    val nowMs = System.currentTimeMillis()
                    val presenceCycle = lastPresenceAtMs == 0L ||
                        nowMs - lastPresenceAtMs >=
                        CadencePolicy.firebasePresenceMs(lit)
                    if (presenceCycle) {
                        lastPresenceAtMs = nowMs
                        val t0 = System.currentTimeMillis()
                        ResidualCounters.timed("firebase.presence") {
                            writePresence(
                                deviceId, token, telemetry(),
                                settings.nodeTunnelHostname
                            )
                        }
                        _latencyMs.value = System.currentTimeMillis() - t0
                        // The write landed: the key is proven right
                        // now, before the doorbell and alert reads
                        // below get any chance to fail the cycle.
                        markProven(custom)
                    }
                    val cycleIndex = cycle
                    cycle++
                    // The signal reads are best effort extras
                    // on top of the presence proof: a failed
                    // read must never fail the cycle, block
                    // the proof, or flip the state.
                    if (CadencePolicy.firebaseReadsPerCycle(lit, cycleIndex) == 2) {
                        try { checkDarkSignals(deviceId, token) } catch (e: Exception) { }
                    } else {
                        try { checkWake(deviceId, token) } catch (e: Exception) { }
                        try { checkAlert(deviceId, token) } catch (e: Exception) { }
                        try { checkFeaturePointer(deviceId, token) } catch (e: Exception) { }
                    }
                    if (!presenceCycle) markProven(custom)
                    consecutiveFailures = 0
                    _state.value = State.CONNECTED
                    _detail.value = "Presence live, doorbell listening"
                } catch (e: Exception) {
                    consecutiveFailures++
                    // The cycle start settings snapshot
                    // carries the persisted proof. A proof
                    // landed during this cycle is already
                    // in memory, so the snapshot is enough
                    // and no second settings load runs on
                    // the failure road.
                    val persisted = settings.provenFirebaseToken
                    val proven = hasProof(custom, persisted)
                    if (shouldReportError(consecutiveFailures, proven)) {
                        _state.value = State.ERROR
                    }
                    // Below the tolerance threshold with a proven
                    // key, the state stays CONNECTED: the error is
                    // recorded in the detail, not promoted to a
                    // dead-leg reading.
                    _detail.value = e.message ?: "Firebase error"
                }
                delay(firebaseDelayMs(cycle))
            }
        }
    }

    /** Cancel the loop job only, leaving state and detail exactly
     * as they are. start() uses this on every restart; stop() is
     * the deliberate teardown below. */
    private fun cancelLoop() {
        loop?.cancel()
        loop = null
    }

    fun stop() {
        cancelLoop()
        _state.value = State.OFF
        _detail.value = ""
    }

    /** Restart the loop right now. Called by JobEngine the moment a
     * fresh firebase_token job saves a new key, so the leg connects
     * with it instantly instead of waiting out a poll interval. */
    fun refreshNow() {
        val scope = startScope ?: return
        val telemetry = startTelemetry ?: return
        if (startDeviceId.isEmpty()) return
        start(scope, startDeviceId, telemetry)
    }

    /** True while the leg holds a key that is actually usable:
     * a token is stored, its own expiry has not passed, and the
     * token has proven itself by completing a full presence cycle
     * (or is connected right now). Telemetry reports this as
     * firebaseKeySet, so Phoenix's keeper mints the moment it turns
     * false instead of trusting that a token string merely exists.
     *
     * The proof is deliberately sticky. An earlier version also
     * required the state at the sampling instant to be CONNECTED,
     * which made the flag flap false on any single failed cycle and
     * on every key delivery (each fresh key restarts the leg, and
     * the restart passes through OFF). The keeper read those flaps
     * as a missing key and re-minted against a key that worked,
     * and phase gates failed on a two-second network hiccup. A
     * token that has never completed a cycle still reads false, so
     * a stored-but-dead key is still caught. The proof is read from
     * memory and from the persisted copy in settings, so it also
     * survives the process dying mid-outage and restarting. */
    fun hasUsableKey(): Boolean = hasUsableKey(store.loadSettings())

    /** The same verdict against a settings value the
     * caller already loaded this cycle, so telemetry
     * loads settings once for the whole host row. */
    fun hasUsableKey(
        settings: com.novainc.agt.core.AgtSettings
    ): Boolean {
        val custom = settings.firebaseToken
        if (custom.isBlank()) return false
        val expiry = tokenExpiryMs(custom)
        if (expiry != null && System.currentTimeMillis() > expiry) return false
        return hasProof(custom, settings.provenFirebaseToken)
    }

    private fun writePresence(
        deviceId: String, token: String,
        telemetry: JsonObject, nodeHostname: String?
    ) {
        val body = JsonObject().apply {
            addProperty("online", true)
            addProperty("lastSeen", System.currentTimeMillis())
            // Presence carries this node own hostname only.
            // The shared legacy hostname is the owner Redmi
            // tunnel identity: redmi10c flavor only, through
            // the same TunnelIdentity gate the tunnel leg
            // runs, never a fresh Universal node claim.
            addProperty(
                "hostname",
                com.novainc.agt.core.TunnelIdentity.hostname(
                    nodeHostname = nodeHostname,
                    sharedHostname = AgtConfig.TUNNEL_HOSTNAME,
                    flavorName =
                        com.novainc.agt.BuildConfig.FLAVOR_NAME,
                    isNodeHostname = {
                        com.novainc.agt.activation.NodeActivation
                            .isNodeHostname(it)
                    }
                )
            )
            add("telemetry", telemetry)
        }
        val req = Request.Builder()
            .url("${AgtConfig.FIREBASE_RTDB_URL}/agt/hosts/$deviceId.json?auth=$token")
            .put(gson.toJson(body).toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("RTDB presence HTTP ${resp.code}")
        }
    }


    private fun applyWake(at: Long) {
        if (at > lastWake) {
            lastWake = at
            onWake?.invoke()
        }
    }

    private fun applyAlert(alert: Alert) {
        if (alert.at > lastAlert) {
            lastAlert = alert.at
            onAlert?.invoke(alert.title, alert.message, alert.kind)
        }
    }

    private fun applyFeaturePointer(version: Long) {
        if (version > lastFeaturePointer) {
            lastFeaturePointer = version
            featurePointerVersion = version
            onFeaturePointer?.invoke(version)
        }
    }

    /** The dark cycle read, shrunk. The whole host node
     * carries the telemetry body this leg itself wrote,
     * so reading it back every dark cycle paid a large
     * download and parse for three small signals. Now
     * the wake node reads alone and one key range read
     * takes alert through feature, the two signal keys
     * that sort before hostname and telemetry. Two small
     * answers replace one large answer, and the ETag
     * road still skips unchanged range bodies. */
    private fun checkDarkSignals(deviceId: String, token: String) {
        checkWake(deviceId, token)
        val builder = Request.Builder()
            .url(darkSignalRangeUrl(AgtConfig.FIREBASE_RTDB_URL, deviceId, token))
            .get()
        builder.header("X-Firebase-ETag", "true")
        val etag = hostNodeEtag
        if (etag.isNotEmpty()) {
            builder.header("If-None-Match", etag)
        }
        client.newCall(builder.build()).execute().use { resp ->
            if (resp.code == 304) return
            if (!resp.isSuccessful) return
            resp.header("ETag")?.takeIf { it.isNotBlank() }
                ?.let { hostNodeEtag = it }
            val signals = parseHostNode(resp.body?.string() ?: "") ?: return
            signals.alert?.let { applyAlert(it) }
            signals.featureVersion?.let { applyFeaturePointer(it) }
        }
    }

    private fun checkWake(deviceId: String, token: String) {
        val req = Request.Builder()
            .url("${AgtConfig.FIREBASE_RTDB_URL}/agt/hosts/$deviceId/wake.json?auth=$token")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return
            val text = (resp.body?.string() ?: "").trim()
            if (text == "null" || text.isEmpty()) return
            val at = text.toLongOrNull() ?: return
            applyWake(at)
        }
    }

    private fun checkAlert(deviceId: String, token: String) {
        val req = Request.Builder()
            .url("${AgtConfig.FIREBASE_RTDB_URL}/agt/hosts/$deviceId/alert.json?auth=$token")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return
            val text = (resp.body?.string() ?: "").trim()
            val alert = parseAlert(text) ?: return
            applyAlert(alert)
        }
    }

    private fun checkFeaturePointer(deviceId: String, token: String) {
        val req = Request.Builder()
            .url("${AgtConfig.FIREBASE_RTDB_URL}/agt/hosts/$deviceId/feature.json?auth=$token")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return
            val text = (resp.body?.string() ?: "").trim()
            val version = parseFeaturePointer(text) ?: return
            applyFeaturePointer(version)
        }
    }

    data class Alert(val at: Long, val title: String, val message: String, val kind: String = "alert")

    data class HostSignals(
        val wakeAt: Long?,
        val alert: Alert?,
        val featureVersion: Long?
    )

    companion object {
        /** Dark signal range address. RTDB key order puts
         * alert and feature before hostname, lastSeen,
         * online, telemetry and wake, so this range takes
         * exactly the two small signal nodes and leaves
         * the telemetry body on the server. */
        fun darkSignalRangeUrl(
            baseUrl: String,
            deviceId: String,
            token: String
        ): String =
            "$baseUrl/agt/hosts/$deviceId.json?auth=$token" +
                "&orderBy=%22%24key%22" +
                "&startAt=%22alert%22&endAt=%22feature%22"

        /** Parse one combined host node answer into its
         * three signals. Wake may ride as a bare number or
         * an object carrying at. Alert and feature pointer
         * keep their node shapes. Anything malformed reads
         * as absent, never as a crash. Pure and unit tested. */
        fun parseHostNode(text: String): HostSignals? {
            if (text.isBlank() || text.trim() == "null") return null
            return try {
                val obj = com.google.gson.JsonParser.parseString(text).asJsonObject
                val wakeEl = obj.get("wake")
                val wakeAt = when {
                    wakeEl == null || wakeEl.isJsonNull -> null
                    wakeEl.isJsonPrimitive && wakeEl.asJsonPrimitive.isNumber ->
                        wakeEl.asLong
                    wakeEl.isJsonObject ->
                        wakeEl.asJsonObject.get("at")
                            ?.takeIf { it.isJsonPrimitive }?.asLong
                    else -> null
                }
                val alertEl = obj.get("alert")
                val alert = if (alertEl != null && alertEl.isJsonObject) {
                    parseAlert(alertEl.toString())
                } else {
                    null
                }
                val featureEl = obj.get("feature")
                val featureVersion = if (featureEl != null && featureEl.isJsonObject) {
                    parseFeaturePointer(featureEl.toString())
                } else {
                    null
                }
                HostSignals(wakeAt, alert, featureVersion)
            } catch (e: Exception) {
                null
            }
        }

        /** The failure-tolerance decision for one failed cycle:
         * report ERROR only once failures reach the threshold, or
         * immediately when the current token has no proof at all
         * (a never-proven key failing is a dead key, not a hiccup).
         * Pure and unit tested. */
        fun shouldReportError(failures: Int, hasProven: Boolean): Boolean =
            failures >= 3 || !hasProven

        /** The expiry instant (epoch millis) carried inside a Firebase
         * custom token, read from its JWT payload without verifying
         * the signature: the leg only needs to know when the key dies,
         * authenticity is JobEngine's job. Null for anything that is
         * not a JWT with an exp claim. Pure and unit tested. */
        fun tokenExpiryMs(jwt: String): Long? {
            return try {
                val parts = jwt.split(".")
                if (parts.size != 3) return null
                var seg = parts[1].replace('-', '+').replace('_', '/')
                while (seg.length % 4 != 0) seg += "="
                val payload = String(java.util.Base64.getDecoder().decode(seg), Charsets.UTF_8)
                val obj = com.google.gson.JsonParser.parseString(payload).asJsonObject
                val exp = obj.get("exp")?.takeIf { it.isJsonPrimitive }?.asLong ?: return null
                exp * 1000
            } catch (e: Exception) {
                null
            }
        }

        /** Parse a feature pointer node body; the version it names,
         * or null for empty or malformed input. Pure and unit
         * tested: a bad node must never crash the leg, and the
         * version is only ever a hint to fetch, never trusted. */
        fun parseFeaturePointer(text: String): Long? {
            if (text.isEmpty() || text == "null") return null
            return try {
                val obj = com.google.gson.JsonParser.parseString(text).asJsonObject
                val el = obj.get("version")?.takeIf {
                    it.isJsonPrimitive && it.asJsonPrimitive.isNumber
                } ?: return null
                val version = el.asLong
                if (version < 1) null else version
            } catch (e: Exception) {
                null
            }
        }

        /** Parse an alert node body; null for empty or malformed input.
         * Pure and unit tested: a bad node must never crash the leg. */
        fun parseAlert(text: String): Alert? {
            if (text.isEmpty() || text == "null") return null
            return try {
                val obj = com.google.gson.JsonParser.parseString(text).asJsonObject
                val at = obj.get("at")?.takeIf { it.isJsonPrimitive }?.asLong ?: return null
                val title = obj.get("title")?.takeIf { it.isJsonPrimitive }?.asString ?: "AGT alert"
                val message = obj.get("message")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                val kind = obj.get("kind")?.takeIf { it.isJsonPrimitive }?.asString ?: "alert"
                Alert(at, title, message, kind)
            } catch (e: Exception) {
                null
            }
        }
    }
}
