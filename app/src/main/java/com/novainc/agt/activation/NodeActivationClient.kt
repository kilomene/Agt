package com.novainc.agt.activation

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.agent.DeviceIdentity
import com.novainc.agt.core.AgtConfig
import com.novainc.agt.core.AgtStore
import com.novainc.agt.legs.FirebaseLeg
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
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * The activation loop: this node registering and renewing itself
 * with the issuer, with nobody else in the road.
 *
 * On a fresh phone the loop presents the stored family invite
 * (or the one time bootstrap code for the very first node, or
 * nothing, which registers a pending node a family member can
 * approve). The signed answer carries the Firebase key, the node
 * tunnel token and the family dashboard hostname, verified
 * against the issuer public key before anything is stored. From
 * then on the same loop renews the Firebase key well before it
 * dies, forever, which replaces the keeper that used to mint
 * keys from another machine for one known device.
 *
 * A build with no issuer public key keeps this loop dormant and
 * the legacy roads carry the phone exactly as before. The loop
 * never logs a token value, and a refused answer stores nothing.
 */
class NodeActivationClient(
    private val store: AgtStore,
    private val identity: DeviceIdentity,
    private val deviceId: () -> String,
    private val onBundle: (NodeActivation.Answer) -> Unit
) {
    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(
        if (AgtConfig.ACTIVATION_ISSUER_PUBLIC_KEY.isBlank()) {
            NodeActivation.State.DORMANT
        } else {
            NodeActivation.State.REGISTERING
        }
    )
    val state: StateFlow<NodeActivation.State> = _state

    private val _detail = MutableStateFlow(
        if (AgtConfig.ACTIVATION_ISSUER_PUBLIC_KEY.isBlank()) {
            "Self activation waits for the issuer key in this build. " +
                "The current roads carry this phone meanwhile."
        } else {
            "Registering this node with the family."
        }
    )
    val detail: StateFlow<String> = _detail

    private var loop: Job? = null

    fun fingerprint(): String =
        NodeActivation.fingerprint(identity.publicKeyBytes())

    fun start(scope: CoroutineScope) {
        if (AgtConfig.ACTIVATION_ISSUER_PUBLIC_KEY.isBlank()) {
            _state.value = NodeActivation.State.DORMANT
            return
        }
        loop?.cancel()
        loop = scope.launch(Dispatchers.IO) {
            var failureMs = NodeActivation.FAILURE_FIRST_MS
            while (isActive) {
                val sleepMs = try {
                    val outcome = runOnce()
                    failureMs = NodeActivation.FAILURE_FIRST_MS
                    outcome
                } catch (e: Exception) {
                    _state.value = NodeActivation.State.ERROR
                    _detail.value =
                        "Activation road unreachable. Retrying on its own."
                    val wait = failureMs
                    failureMs = NodeActivation.nextFailureMs(failureMs)
                    wait
                }
                delay(sleepMs)
            }
        }
    }

    fun stop() {
        loop?.cancel()
        loop = null
    }

    /** One registration or renewal round. Returns how long the
     * loop may sleep before the next round. Throws only on
     * transport failure, which the loop turns into backoff. */
    fun runOnce(): Long {
        val settings = store.loadSettings()
        val nowMs = System.currentTimeMillis()
        val expiryMs = settings.firebaseToken
            .takeIf { it.isNotBlank() }
            ?.let { FirebaseLeg.tokenExpiryMs(it) }
        val alreadyActive = !settings.nodeFamilyId.isNullOrBlank() &&
            NodeActivation.isNodeHostname(settings.nodeTunnelHostname)
        val needKey = NodeActivation.firebaseNeedsRenewal(
            settings.firebaseToken, expiryMs, nowMs
        )
        val needTunnel = NodeActivation.needsTunnelToken(
            settings.nodeTunnelToken, settings.nodeTunnelHostname
        )
        if (alreadyActive && !needKey && !needTunnel) {
            _state.value = NodeActivation.State.ACTIVE
            _detail.value =
                "Active as ${settings.nodeTunnelHostname}. " +
                    "The Firebase key renews itself."
            val expiresAtSec = (expiryMs ?: nowMs) / 1000
            return NodeActivation.activeSleepMs(expiresAtSec, nowMs)
        }

        val inviteJson = canonicalInviteJson(settings.activationInvite)
        val nonce = freshNonce()
        val request = NodeActivation.Request(
            kind = if (alreadyActive) "renew" else "activate",
            deviceId = deviceId(),
            fingerprint = fingerprint(),
            publicKeyB64 = NodeActivation.encode64(identity.publicKeyBytes()),
            nonce = nonce,
            issuedAtSec = nowMs / 1000,
            needTunnelToken = needTunnel,
            inviteJson = inviteJson,
            bootstrap = settings.activationBootstrap?.takeIf { it.isNotBlank() }
        )
        val signature = identity.sign(
            request.canonical().toByteArray(Charsets.UTF_8)
        )
        val body = JsonObject().apply {
            addProperty("v", 1)
            addProperty("kind", request.kind)
            addProperty("deviceId", request.deviceId)
            addProperty("fingerprint", request.fingerprint)
            addProperty("publicKey", request.publicKeyB64)
            addProperty("nonce", request.nonce)
            addProperty("issuedAt", request.issuedAtSec)
            addProperty("needTunnelToken", request.needTunnelToken)
            if (inviteJson != null) {
                add("invite", JsonParser.parseString(inviteJson))
            }
            if (request.bootstrap != null) {
                addProperty("bootstrap", request.bootstrap)
            }
            addProperty("signature", NodeActivation.encode64(signature))
        }
        val path = if (request.kind == "renew") "/v1/renew" else "/v1/activate"
        val httpRequest = Request.Builder()
            .url(AgtConfig.ACTIVATION_BASE_URL + path)
            .post(gson.toJson(body).toRequestBody("application/json".toMediaType()))
            .build()
        val answer = client.newCall(httpRequest).execute().use { response ->
            val text = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                _state.value = NodeActivation.State.ERROR
                _detail.value = "Activation refused with HTTP ${response.code}."
                return NodeActivation.FAILURE_FIRST_MS
            }
            parseAnswer(text)
        } ?: run {
            _state.value = NodeActivation.State.ERROR
            _detail.value = "Activation answer was unreadable. Nothing was stored."
            return NodeActivation.FAILURE_FIRST_MS
        }

        val verdict = NodeActivation.verifyAnswer(
            answer = answer,
            issuerPublicKeyB64 = AgtConfig.ACTIVATION_ISSUER_PUBLIC_KEY,
            ownDeviceId = request.deviceId,
            ownFingerprint = request.fingerprint,
            requestNonce = nonce,
            nowMs = System.currentTimeMillis()
        )
        return when (verdict) {
            is NodeActivation.Verdict.Refused -> {
                _state.value = NodeActivation.State.ERROR
                _detail.value = verdict.refusal.message
                NodeActivation.FAILURE_FIRST_MS
            }
            is NodeActivation.Verdict.Accepted -> {
                val accepted = verdict.answer
                if (accepted.status == "pending") {
                    _state.value = NodeActivation.State.PENDING
                    _detail.value =
                        "This node is registered and waiting for a family " +
                            "approval. It activates itself the moment one lands."
                    persistState("pending", accepted.familyId)
                    NodeActivation.PENDING_POLL_MS
                } else {
                    _state.value = NodeActivation.State.ACTIVE
                    _detail.value =
                        "Active as ${accepted.hostname}. " +
                            "The Firebase key renews itself."
                    onBundle(accepted)
                    NodeActivation.activeSleepMs(
                        accepted.firebaseExpiresAtSec,
                        System.currentTimeMillis()
                    )
                }
            }
        }
    }

    /** Mint a family invite signed by this node, for the fresh
     * node to present. Returns the invite JSON text, or null
     * when this node has not activated into a family yet. The
     * invite lives ten minutes and burns after one use. */
    fun mintInvite(inviteeFingerprint: String?): String? {
        val familyId = store.loadSettings().nodeFamilyId
            ?.takeIf { it.isNotBlank() } ?: return null
        val invite = NodeActivation.Invite(
            familyId = familyId,
            inviterFingerprint = fingerprint(),
            inviteeFingerprint = inviteeFingerprint
                ?.takeIf { NodeActivation.isFingerprint(it) },
            expiresAtSec = System.currentTimeMillis() / 1000 + 600,
            nonce = freshNonce()
        )
        val signature = identity.sign(
            invite.canonical().toByteArray(Charsets.UTF_8)
        )
        val obj = JsonObject().apply {
            addProperty("familyId", invite.familyId)
            addProperty("inviterFingerprint", invite.inviterFingerprint)
            if (invite.inviteeFingerprint != null) {
                addProperty("inviteeFingerprint", invite.inviteeFingerprint)
            }
            addProperty("expiresAt", invite.expiresAtSec)
            addProperty("nonce", invite.nonce)
            addProperty("signature", NodeActivation.encode64(signature))
        }
        return gson.toJson(obj)
    }

    /** Approve one pending node by fingerprint, signed by this
     * node. True when the issuer accepted the approval. The
     * approved node activates itself on its next poll. */
    fun approveNode(subjectFingerprint: String): Boolean {
        val familyId = store.loadSettings().nodeFamilyId
            ?.takeIf { it.isNotBlank() } ?: return false
        if (!NodeActivation.isFingerprint(subjectFingerprint)) return false
        val nonce = freshNonce()
        val issuedAt = System.currentTimeMillis() / 1000
        val canonical = NodeActivation.approveCanonical(
            familyId, fingerprint(), subjectFingerprint, nonce, issuedAt
        )
        val body = JsonObject().apply {
            addProperty("v", 1)
            addProperty("familyId", familyId)
            addProperty("approverFingerprint", fingerprint())
            addProperty("subjectFingerprint", subjectFingerprint)
            addProperty("nonce", nonce)
            addProperty("issuedAt", issuedAt)
            addProperty(
                "signature",
                NodeActivation.encode64(
                    identity.sign(canonical.toByteArray(Charsets.UTF_8))
                )
            )
        }
        return postSimple("/v1/approve", body)
    }

    /** The pending registrations a family member can approve.
     * Fingerprints and device ids only, never secrets. */
    fun pendingNodes(): List<Pair<String, String>> {
        val familyId = store.loadSettings().nodeFamilyId
            ?.takeIf { it.isNotBlank() } ?: return emptyList()
        val nonce = freshNonce()
        val issuedAt = System.currentTimeMillis() / 1000
        val canonical = NodeActivation.pendingCanonical(
            familyId, fingerprint(), nonce, issuedAt
        )
        val body = JsonObject().apply {
            addProperty("v", 1)
            addProperty("familyId", familyId)
            addProperty("requesterFingerprint", fingerprint())
            addProperty("nonce", nonce)
            addProperty("issuedAt", issuedAt)
            addProperty(
                "signature",
                NodeActivation.encode64(
                    identity.sign(canonical.toByteArray(Charsets.UTF_8))
                )
            )
        }
        return try {
            val request = Request.Builder()
                .url(AgtConfig.ACTIVATION_BASE_URL + "/v1/pending")
                .post(
                    gson.toJson(body)
                        .toRequestBody("application/json".toMediaType())
                )
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val obj = JsonParser.parseString(response.body?.string() ?: "")
                    .asJsonObject
                val pending = obj.getAsJsonArray("pending") ?: return emptyList()
                pending.mapNotNull { element ->
                    val entry = element.asJsonObject
                    val fp = entry.get("fingerprint")?.asString
                    val id = entry.get("deviceId")?.asString
                    if (fp != null && id != null) fp to id else null
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun postSimple(path: String, body: JsonObject): Boolean = try {
        val request = Request.Builder()
            .url(AgtConfig.ACTIVATION_BASE_URL + path)
            .post(gson.toJson(body).toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute().use { it.isSuccessful }
    } catch (e: Exception) {
        false
    }

    private fun persistState(state: String, familyId: String?) {
        try {
            store.updateSettings { s ->
                s.copy(
                    activationState = state,
                    nodeFamilyId = familyId ?: s.nodeFamilyId
                )
            }
        } catch (e: Exception) {
        }
    }

    /** Rebuild a stored invite in one fixed key order and
     * serialize it once. The request signature binds the hash of
     * exactly these bytes, and the issuer hashes the invite it
     * received, so both sides must hash the same text. */
    private fun canonicalInviteJson(stored: String?): String? {
        if (stored.isNullOrBlank()) return null
        return try {
            val source = JsonParser.parseString(stored).asJsonObject
            val obj = JsonObject()
            obj.addProperty("familyId", source.get("familyId").asString)
            obj.addProperty(
                "inviterFingerprint", source.get("inviterFingerprint").asString
            )
            source.get("inviteeFingerprint")?.takeIf { !it.isJsonNull }?.let {
                obj.addProperty("inviteeFingerprint", it.asString)
            }
            obj.addProperty("expiresAt", source.get("expiresAt").asLong)
            obj.addProperty("nonce", source.get("nonce").asString)
            obj.addProperty("signature", source.get("signature").asString)
            gson.toJson(obj)
        } catch (e: Exception) {
            null
        }
    }

    private fun parseAnswer(text: String): NodeActivation.Answer? {
        return try {
            val obj = JsonParser.parseString(text).asJsonObject
            fun string(name: String): String? =
                obj.get(name)?.takeIf { it.isJsonPrimitive }?.asString
            NodeActivation.Answer(
                status = string("status") ?: return null,
                familyId = string("familyId"),
                deviceId = string("deviceId") ?: return null,
                fingerprint = string("fingerprint") ?: return null,
                hostname = string("hostname"),
                firebaseToken = string("firebaseToken"),
                firebaseExpiresAtSec = obj.get("firebaseExpiresAt")
                    ?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L,
                tunnelToken = string("tunnelToken"),
                nonce = string("nonce") ?: return null,
                issuedAtSec = obj.get("issuedAt")
                    ?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L,
                signatureB64 = string("signature") ?: return null
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun freshNonce(): String {
        val bytes = ByteArray(18)
        SecureRandom().nextBytes(bytes)
        return NodeActivation.encode64(bytes)
            .replace('+', '-').replace('/', '_').trimEnd('=')
    }
}
