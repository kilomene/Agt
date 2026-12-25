package com.novainc.agt.activation

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.agent.DeviceIdentity
import com.novainc.agt.core.AgtConfig
import com.novainc.agt.core.AgtSettings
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
 * The activation loop: this node registering and renewing
 * itself with the mother gate office.
 *
 * The gate office runs inside the mother AGT. Fleet phones
 * reach it through the existing mother tunnel at
 * AgtConfig.ACTIVATION_BASE_URL under the fleet paths for
 * activate, renew, approve and pending. There is no hosted
 * activation service in the road.
 *
 * On a fresh phone the loop presents the stored family
 * invite from the enrollment code the owner confirmed. That
 * code also teaches this phone the mother public key, which
 * is stored in settings. The mother signs every answer with
 * the mother identity, and the answer, carrying the
 * Firebase key, the node tunnel token and the node own
 * hostname, verifies against the stored mother public key
 * before anything is stored. From then on the same loop
 * renews the Firebase key well before it dies, forever.
 *
 * The loop always starts. With no stored mother key it
 * stays dormant and says plainly to scan an enrollment
 * code from the mother phone. When the mother phone is
 * offline it retries on its own and says so plainly, while
 * deployments already running on this phone keep running
 * through its own tunnel. The loop never logs a token
 * value, and a refused answer stores nothing.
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
        NodeActivation.State.DORMANT
    )
    val state: StateFlow<NodeActivation.State> = _state

    private val _detail = MutableStateFlow(
        "Scan an enrollment code from the mother phone " +
            "in Join fleet. That code teaches this phone " +
            "the mother public key, and this phone then " +
            "registers with the mother gate office through " +
            "the mother phone own tunnel. This phone never " +
            "uses the mother phone tunnel or address."
    )
    val detail: StateFlow<String> = _detail

    private var loop: Job? = null
    private var loopScope: CoroutineScope? = null

    /** The mother public key this phone trusts for signed
     * answers: the key stored when the enrollment code was
     * accepted, or, on a phone enrolled before that field
     * existed, the inviter key inside the stored invite,
     * which came from the same enrollment code. Null when
     * this phone has learned no mother key yet. */
    private fun storedMotherPublicKey(
        settings: AgtSettings
    ): String? {
        settings.activationMotherPublicKey
            ?.takeIf { it.isNotBlank() }?.let { return it }
        val invite = settings.activationInvite ?: return null
        return try {
            JsonParser.parseString(invite).asJsonObject
                .get("inviterPublicKey")
                ?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }

    /** True when this phone can actually talk to the mother
     * gate office and verify its signed answers: this phone
     * is the mother gate itself, or it holds the stored
     * mother public key learned from an enrollment code
     * together with the invite, a pending or enrolled
     * state, or an active fleet place of its own. The Join
     * fleet screens read this to name the exact blocker,
     * scan an enrollment code or wait for the mother
     * phone, instead of promising an activation that
     * cannot start. */
    fun gateReady(): Boolean = gateReady(store.loadSettings())

    private fun gateReady(settings: AgtSettings): Boolean {
        if (settings.motherGateEnabled == true) return true
        if (storedMotherPublicKey(settings) == null) {
            return false
        }
        val active = !settings.nodeFamilyId.isNullOrBlank() &&
            NodeActivation.isNodeHostname(
                settings.nodeTunnelHostname
            )
        return active ||
            !settings.nodeFamilyId.isNullOrBlank() ||
            !settings.activationInvite.isNullOrBlank() ||
            settings.activationState == "enrolled" ||
            settings.activationState == "pending" ||
            settings.activationState == "active"
    }

    fun fingerprint(): String =
        NodeActivation.fingerprint(identity.publicKeyBytes())

    /** Start the loop. It always starts: dormant with a
     * plain scan an enrollment code detail until a mother
     * key is stored, retrying plainly while the mother
     * phone is offline, and renewing on its own once this
     * phone stands in the fleet. */
    fun start(scope: CoroutineScope) {
        loopScope = scope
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
                        "Mother phone offline or unreachable. " +
                            "The mother gate office did not " +
                            "answer, so this phone keeps " +
                            "retrying on its own. Deployments " +
                            "already running on this phone " +
                            "keep running through its own " +
                            "tunnel."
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

        if (settings.motherGateEnabled == true &&
            !alreadyActive
        ) {
            // This phone is the mother and does not
            // itself stand in a fleet as a member. The
            // gate office runs here and fleet phones
            // reach it through this phone own tunnel,
            // so this phone never registers with
            // itself. A phone that is already active in
            // a fleet and later sets up its own gate
            // office still renews below with the mother
            // key it stored at enrollment. The loop
            // stays awake on a slow check so a settings
            // change is picked up without a restart.
            _state.value = NodeActivation.State.ACTIVE
            _detail.value =
                "Mother gate office runs on this phone " +
                    "and answers fleet phones through " +
                    "this phone own tunnel. Fleet phones " +
                    "register, renew and wait for " +
                    "approval here. If this phone goes " +
                    "offline, deployments already " +
                    "running on fleet phones keep " +
                    "running through their own tunnels. " +
                    "Only new joins and key renewals wait."
            return NodeActivation.PENDING_POLL_MS
        }

        val motherPublicKey = storedMotherPublicKey(settings)
        if (motherPublicKey == null) {
            // No mother key learned yet, so no signed
            // answer could ever verify on this phone.
            // Stay dormant and name the one step that
            // teaches the key. Nothing is sent anywhere.
            _state.value = NodeActivation.State.DORMANT
            _detail.value = if (alreadyActive) {
                "This phone keeps running on its own " +
                    "tunnel and its deployments continue " +
                    "there. Firebase key renewal waits " +
                    "until the mother public key is " +
                    "stored from an enrollment code, " +
                    "because renewal answers are signed " +
                    "by the mother identity and must " +
                    "verify before anything is stored."
            } else {
                "Scan an enrollment code from the " +
                    "mother phone in Join fleet. That " +
                    "code teaches this phone the mother " +
                    "public key. This phone then " +
                    "registers with the mother gate " +
                    "office through the mother phone " +
                    "own tunnel and verifies every " +
                    "signed answer with the stored " +
                    "mother key. Nothing joins until " +
                    "you confirm the mother fingerprint, " +
                    "and this phone never uses the " +
                    "mother phone tunnel or address."
            }
            return NodeActivation.PENDING_POLL_MS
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
        val path = if (request.kind == "renew") {
            "/fleet/renew"
        } else {
            "/fleet/activate"
        }
        val httpRequest = Request.Builder()
            .url(AgtConfig.ACTIVATION_BASE_URL + path)
            .post(gson.toJson(body).toRequestBody("application/json".toMediaType()))
            .build()
        val answer = client.newCall(httpRequest).execute().use { response ->
            val text = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                if (response.code in listOf(502, 503, 504)) {
                    // The mother tunnel edge answered but
                    // the mother phone behind it did not.
                    // That is mother offline, not a
                    // refusal. Keep the enrollment code,
                    // say it plainly, and retry.
                    _state.value = NodeActivation.State.ERROR
                    _detail.value =
                        "Mother phone offline. The mother " +
                            "gate office cannot be reached " +
                            "through the mother tunnel right " +
                            "now, so this phone keeps " +
                            "retrying on its own. " +
                            "Deployments already running on " +
                            "this phone keep running " +
                            "through its own tunnel."
                    return NodeActivation.PENDING_POLL_MS
                }
                val gateWord = try {
                    JsonParser.parseString(text).asJsonObject
                        .get("error")?.asString
                        ?.filter { it.code in 32..126 }?.take(80)
                } catch (e: Exception) {
                    null
                }
                val inviteDead = gateWord != null &&
                    (gateWord.contains("invite") ||
                        gateWord.contains("enroll") ||
                        gateWord.contains("mother"))
                if (inviteDead) {
                    // A dead enrollment code must not loop
                    // forever. Clear it, keep the stored
                    // mother key and fingerprint pin, and
                    // the next round registers as pending
                    // for mother approval while the owner
                    // can also scan a fresh code from
                    // Join fleet.
                    try {
                        store.updateSettings { current ->
                            current.copy(
                                activationInvite = null,
                                activationState = "pending"
                            )
                        }
                    } catch (e: Exception) {
                    }
                }
                _state.value = NodeActivation.State.ERROR
                _detail.value = "Mother gate office refused" +
                    (gateWord?.let { ": $it" }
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
            _detail.value =
                "Mother gate office answer was unreadable. " +
                    "Nothing was stored."
            return NodeActivation.FAILURE_FIRST_MS
        }

        val verdict = NodeActivation.verifyAnswer(
            answer = answer,
            motherPublicKeyB64 = motherPublicKey,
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
                // Cement the mother key this answer just
                // verified against, so a phone enrolled
                // before the stored key field existed
                // keeps verifying renewals from settings
                // alone after its invite is spent.
                try {
                    store.updateSettings { current ->
                        if (current.activationMotherPublicKey
                                .isNullOrBlank()
                        ) {
                            current.copy(
                                activationMotherPublicKey =
                                    motherPublicKey
                            )
                        } else {
                            current
                        }
                    }
                } catch (e: Exception) {
                }
                if (accepted.status == "pending") {
                    _state.value = NodeActivation.State.PENDING
                    _detail.value =
                        "This phone is registered with the " +
                            "mother gate office and waiting " +
                            "for mother approval. It " +
                            "activates itself the moment " +
                            "approval lands. If the mother " +
                            "phone goes offline meanwhile, " +
                            "this phone keeps checking and " +
                            "deployments already running " +
                            "here keep running through its " +
                            "own tunnel."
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
     * mesh family id as the override, because the mother
     * stands separate and never registers with its own gate
     * office. An activated fleet phone passes nothing and
     * its family stands. The invite lives ten minutes and
     * burns after one use at the mother gate office. */
    fun mintInvite(
        inviteeFingerprint: String?,
        familyIdOverride: String? = null
    ): String? = mintInviteObject(inviteeFingerprint, familyIdOverride)
        ?.let { FleetEnrollment.inviteJson(it) }

    /** Mint the Join fleet enrollment code this phone shows to
     * one named joining phone. Bound to that phone
     * fingerprint, signed by this phone, alive ten minutes,
     * spent after one use at the mother gate office. The
     * code carries this phone public key, so the joining
     * phone learns and stores the mother public key from
     * the code itself and verifies every signed answer
     * against it. Null when the joining fingerprint or the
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
        val pinnedFingerprint =
            settings.activationMotherFingerprint
                ?.takeIf { it.isNotBlank() }
                ?: storedMotherPublicKey(settings)
                    ?.let { NodeActivation.decode64(it) }
                    ?.takeIf { it.size == 32 }
                    ?.let { NodeActivation.fingerprint(it) }
        return FleetEnrollment.validate(
            raw = raw,
            ownFingerprint = fingerprint(),
            nowSeconds = System.currentTimeMillis() / 1000,
            expectedMotherFingerprint = pinnedFingerprint,
            usedNonces = usedInviteNonces(settings)
        )
    }

    /** Accept one enrollment code the owner confirmed. The
     * invite, the mother fingerprint pin and the mother
     * public key learned from the code are stored together,
     * and the activation loop wakes at once to register
     * with the mother gate office through the mother phone
     * own tunnel. If the mother phone is offline the loop
     * keeps retrying plainly. Nothing here borrows the
     * mother tunnel token or address. */
    fun acceptEnrollmentCode(raw: String): FleetEnrollment.Result {
        val verdict = previewEnrollmentCode(raw)
        if (verdict !is FleetEnrollment.Result.Accepted) return verdict
        val code = verdict.code
        try {
            store.updateSettings { current ->
                current.copy(
                    activationInvite = code.inviteJson,
                    activationMotherFingerprint =
                        code.motherFingerprint,
                    activationMotherPublicKey =
                        code.motherPublicKeyB64,
                    activationState = "enrolled"
                )
            }
        } catch (e: Exception) {
            return FleetEnrollment.Result.Refused(
                FleetEnrollment.Refusal.BAD_SHAPE
            )
        }
        _state.value = NodeActivation.State.REGISTERING
        _detail.value =
            "Enrollment accepted. The mother public key " +
                "from the code is stored on this phone. " +
                "Registering with the mother gate office " +
                "through the mother phone own tunnel for " +
                "this phone own tunnel, address and " +
                "Firebase key. If the mother phone is " +
                "offline, this phone keeps retrying on " +
                "its own and deployments already running " +
                "here keep running through its own tunnel."
        loopScope?.let { start(it) }
        return verdict
    }

    private fun usedInviteNonces(
        settings: AgtSettings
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

    /** Approve one pending node by fingerprint, signed by
     * this node, sent to the mother gate office endpoint
     * through the mother phone own tunnel. On the mother
     * phone that request reaches the gate office running
     * on this same phone. True when the gate office
     * accepted the approval. The approved phone activates
     * itself on its next check. */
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
        return postSimple("/fleet/approve", body)
    }

    /** The pending registrations waiting at the mother gate
     * office, read from its endpoint through the mother
     * phone own tunnel. On the mother phone that is the
     * local gate office on this same phone. Fingerprints
     * and device ids only, never secrets. Empty when the
     * mother phone is offline or no phone is waiting. */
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
                .url(AgtConfig.ACTIVATION_BASE_URL + "/fleet/pending")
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
     * serialize it once. The request signature binds the
     * hash of exactly these bytes, and the mother gate
     * office hashes the invite it received, so both sides
     * must hash the same text. */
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
