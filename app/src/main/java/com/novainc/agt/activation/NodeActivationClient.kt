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
            "Join fleet is ready on this phone. Activation " +
                "waits for the issuer service to be deployed " +
                "and its public key baked into a build. This " +
                "phone will not use the mother phone tunnel " +
                "or address meanwhile."
        } else {
            "Registering this node with the family."
        }
    )
    val detail: StateFlow<String> = _detail

    private var loop: Job? = null
    private var loopScope: CoroutineScope? = null

    /** True when this build carries the issuer public key, so
     * the activation loop can actually reach the issuer. The
     * Join fleet screens read this to name the exact blocker
     * instead of promising an activation that cannot start. */
    fun issuerConfigured(): Boolean =
        AgtConfig.ACTIVATION_ISSUER_PUBLIC_KEY.isNotBlank()

    fun fingerprint(): String =
        NodeActivation.fingerprint(identity.publicKeyBytes())

    fun start(scope: CoroutineScope) {
        loopScope = scope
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
                val issuerWord = try {
                    JsonParser.parseString(text).asJsonObject
                        .get("error")?.asString
                        ?.filter { it.code in 32..126 }?.take(80)
                } catch (e: Exception) {
                    null
                }
                val inviteDead = issuerWord != null &&
                    (issuerWord.contains("invite") ||
                        issuerWord.contains("mother"))
                if (inviteDead) {
                    // A dead enrollment code must not loop
                    // forever. Clear it, keep the mother pin,
                    // and the next round registers as pending
                    // for mother approval while the owner can
                    // also scan a fresh code from Join fleet.
                    try {
                        store.updateSettings { current ->
                            current.copy(activationInvite = null)
                        }
                    } catch (e: Exception) {
                    }
                }
                _state.value = NodeActivation.State.ERROR
                _detail.value = "Activation refused" +
                    (issuerWord?.let { ": $it" }
                        ?: " with HTTP ${response.code}") +
                    ". Nothing was stored." +
                    if (inviteDead) {
                        " Scan a fresh enrollment code from " +
                            "the mother phone in Join fleet, or " +
                            "wait for mother approval."
                    } else {
                        ""
                    }
                return if (inviteDead) {
                    NodeActivation.PENDING_POLL_MS
                } else {
                    NodeActivation.FAILURE_FIRST_MS
                }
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
            nowMs = System.currentTimeMillis(),
            expectedFamilyId = inviteFamilyId(inviteJson)
                ?: settings.nodeFamilyId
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
                    recordSpentInviteNonce(settings.activationInvite)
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

    private fun resolveFamilyId(familyIdOverride: String?): String? =
        familyIdOverride?.trim()?.takeIf {
            it.matches(Regex("^[A-Za-z0-9_]{8,64}$"))
        } ?: store.loadSettings().nodeFamilyId
            ?.takeIf { it.isNotBlank() }

    private fun mintInviteObject(
        inviteeFingerprint: String?,
        familyIdOverride: String?
    ): NodeActivation.Invite? {
        val familyId = resolveFamilyId(familyIdOverride) ?: return null
        val unsigned = NodeActivation.Invite(
            familyId = familyId,
            inviterFingerprint = fingerprint(),
            inviterPublicKeyB64 =
                NodeActivation.encode64(identity.publicKeyBytes()),
            inviteeFingerprint = inviteeFingerprint
                ?.takeIf { NodeActivation.isFingerprint(it) },
            expiresAtSec = System.currentTimeMillis() / 1000 +
                FleetEnrollment.MAX_LIFE_SECONDS,
            nonce = freshNonce()
        )
        val signature = identity.sign(
            unsigned.canonical().toByteArray(Charsets.UTF_8)
        )
        return unsigned.copy(
            signatureB64 = NodeActivation.encode64(signature)
        )
    }

    /** Mint a family invite signed by this node, for the fresh
     * node to present. Returns the invite JSON text, or null
     * when no family is known yet. The mother phone passes its
     * mesh family id as the override, because the mother stands
     * separate and never activates into the issuer itself. An
     * activated fleet phone passes nothing and its issued
     * family stands. The invite lives ten minutes and burns
     * after one use at the issuer. */
    fun mintInvite(
        inviteeFingerprint: String?,
        familyIdOverride: String? = null
    ): String? = mintInviteObject(inviteeFingerprint, familyIdOverride)
        ?.let { FleetEnrollment.inviteJson(it) }

    /** Mint the Join fleet enrollment code this phone shows to
     * one named joining phone. Bound to that phone fingerprint,
     * signed by this phone, alive ten minutes, spent after one
     * issuer use. Null when the joining fingerprint or the
     * family is not known, so the screen can say so plainly
     * instead of showing a code that cannot work. */
    fun mintEnrollmentCode(
        inviteeFingerprint: String,
        familyIdOverride: String? = null
    ): String? {
        if (!NodeActivation.isFingerprint(inviteeFingerprint)) return null
        if (inviteeFingerprint == fingerprint()) return null
        val invite = mintInviteObject(inviteeFingerprint, familyIdOverride)
            ?: return null
        return try {
            FleetEnrollment.makeCode(invite, identity.publicKeyBytes())
        } catch (e: Exception) {
            null
        }
    }

    /** Judge an enrollment code without storing anything, so
     * the owner can compare the mother fingerprint on screen
     * and confirm before this phone trusts it. */
    fun previewEnrollmentCode(raw: String): FleetEnrollment.Result {
        val settings = store.loadSettings()
        if (NodeActivation.isOwnNodeHostname(
                settings.nodeTunnelHostname, fingerprint()
            ) && !settings.nodeFamilyId.isNullOrBlank()
        ) {
            return FleetEnrollment.Result.Refused(
                FleetEnrollment.Refusal.ALREADY_ACTIVE
            )
        }
        return FleetEnrollment.validate(
            raw = raw,
            ownFingerprint = fingerprint(),
            nowSeconds = System.currentTimeMillis() / 1000,
            expectedMotherFingerprint =
                settings.activationMotherFingerprint,
            usedNonces = usedInviteNonces(settings)
        )
    }

    /** Accept one enrollment code the owner confirmed. The
     * invite and the mother pin are stored, the activation
     * loop wakes at once when the issuer is configured, and
     * when it is not, the stored code still stands ready for
     * the build that carries the issuer key, inside its ten
     * minute life or as a fresh scan after that. Nothing here
     * borrows the mother tunnel token or address. */
    fun acceptEnrollmentCode(raw: String): FleetEnrollment.Result {
        val verdict = previewEnrollmentCode(raw)
        if (verdict !is FleetEnrollment.Result.Accepted) return verdict
        val code = verdict.code
        try {
            store.updateSettings { current ->
                current.copy(
                    activationInvite = code.inviteJson,
                    activationMotherFingerprint = code.motherFingerprint,
                    activationState = "enrolled"
                )
            }
        } catch (e: Exception) {
            return FleetEnrollment.Result.Refused(
                FleetEnrollment.Refusal.BAD_SHAPE
            )
        }
        if (issuerConfigured()) {
            _state.value = NodeActivation.State.REGISTERING
            _detail.value =
                "Enrollment accepted. Registering this node " +
                    "for its own tunnel, address and Firebase key."
            loopScope?.let { start(it) }
        } else {
            _state.value = NodeActivation.State.DORMANT
            _detail.value =
                "Enrollment accepted and stored. Activation " +
                    "waits for the issuer service to be deployed " +
                    "and its public key baked into a build. " +
                    "This phone will not use the mother phone " +
                    "tunnel or address meanwhile."
        }
        return verdict
    }

    private fun usedInviteNonces(
        settings: com.novainc.agt.core.AgtSettings
    ): Set<String> =
        settings.activationUsedInviteNonces
            ?.split(",")?.map { it.trim() }
            ?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

    private fun recordSpentInviteNonce(storedInvite: String?) {
        val nonce = try {
            if (storedInvite.isNullOrBlank()) return
            JsonParser.parseString(storedInvite).asJsonObject
                .get("nonce")?.asString ?: return
        } catch (e: Exception) {
            return
        }
        try {
            store.updateSettings { current ->
                val kept = (usedInviteNonces(current) + nonce)
                    .toList().takeLast(32)
                current.copy(
                    activationUsedInviteNonces = kept.joinToString(",")
                )
            }
        } catch (e: Exception) {
        }
    }

    private fun inviteFamilyId(inviteJson: String?): String? = try {
        if (inviteJson.isNullOrBlank()) {
            null
        } else {
            JsonParser.parseString(inviteJson).asJsonObject
                .get("familyId")?.asString
                ?.takeIf { it.isNotBlank() }
        }
    } catch (e: Exception) {
        null
    }

    /** Approve one pending node by fingerprint, signed by this
     * node. True when the issuer accepted the approval. The
     * approved node activates itself on its next poll. */
    fun approveNode(
        subjectFingerprint: String,
        familyIdOverride: String? = null
    ): Boolean {
        val familyId = resolveFamilyId(familyIdOverride) ?: return false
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
            addProperty(
                "approverPublicKey",
                NodeActivation.encode64(identity.publicKeyBytes())
            )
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
    fun pendingNodes(
        familyIdOverride: String? = null
    ): List<Pair<String, String>> {
        val familyId = resolveFamilyId(familyIdOverride)
            ?: return emptyList()
        val nonce = freshNonce()
        val issuedAt = System.currentTimeMillis() / 1000
        val canonical = NodeActivation.pendingCanonical(
            familyId, fingerprint(), nonce, issuedAt
        )
        val body = JsonObject().apply {
            addProperty("v", 1)
            addProperty("familyId", familyId)
            addProperty("requesterFingerprint", fingerprint())
            addProperty(
                "requesterPublicKey",
                NodeActivation.encode64(identity.publicKeyBytes())
            )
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
            source.get("inviterPublicKey")
                ?.takeIf { !it.isJsonNull }?.let {
                    obj.addProperty("inviterPublicKey", it.asString)
                }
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
