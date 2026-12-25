package com.novainc.agt.activation

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.novainc.agt.agent.DeviceIdentity
import com.novainc.agt.features.StrictJson
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * The retired mother local gate office core.
 *
 * Delivered Universal builds never run this office and never
 * ask the owner for a secret. Automatic provisioning rides
 * the jobs intake to the Phoenix provisioner, Cloudflare
 * carrying Tunnel and DNS only with no Worker in the road,
 * and FleetProvisioning is the live wire contract. This core
 * stays compiling, unused, with its fake seam tests, until a
 * later cleanup removes it whole.
 *
 * The registry is one app private JSON file on the mother
 * phone. It holds the claimed family, active and revoked
 * nodes, pending registrations, spent invite nonces, request
 * nonces with expiry, and revoked subjects. Secret tunnel and
 * Firebase values are never written to that file.
 *
 * A joining phone proves its own key by signature. A mother
 * invite proves family membership only when the presented
 * mother key hashes to this phone fingerprint and the invite
 * signature verifies with this phone key. The invite nonce is
 * burned only in the same registry save that records a fully
 * provisioned active node, so a provisioning failure can be
 * retried with a fresh signed request and the same invite.
 */
interface FleetProvisioner {
    fun ensure(node: MotherGateNode): ProvisionedTunnel
    fun revoke(node: MotherGateNode)
}

data class MotherGateNode(
    val fingerprint: String,
    val deviceId: String,
    val publicKeyB64: String,
    val familyId: String,
    val hostname: String,
    val tunnelId: String? = null
)

data class ProvisionedTunnel(
    val tunnelId: String,
    val token: String
)

interface FirebaseMinter {
    fun mint(
        deviceId: String,
        familyId: String,
        fingerprint: String,
        nowSec: Long
    ): MintedFirebase
}

data class MintedFirebase(
    val token: String,
    val expiresAtSec: Long
)

class MotherGateOffice(
    private val identity: DeviceIdentity,
    private val registryFile: File,
    private val enabled: () -> Boolean,
    private val provisioner: FleetProvisioner,
    private val firebaseMinter: FirebaseMinter,
    private val nowMs: () -> Long = System::currentTimeMillis
) {

    private class GateFailure(
        val status: Int,
        message: String
    ) : Exception(message)

    private data class NodeRecord(
        val fingerprint: String,
        var deviceId: String,
        var publicKeyB64: String,
        val familyId: String,
        val hostname: String,
        var tunnelId: String?,
        val role: String,
        var status: String,
        val createdAtSec: Long,
        var lastSeenAtSec: Long
    )

    private data class PendingRecord(
        val fingerprint: String,
        var deviceId: String,
        var publicKeyB64: String,
        val firstSeenAtSec: Long,
        var lastSeenAtSec: Long
    )

    private data class RevokedRecord(
        val fingerprint: String,
        val familyId: String,
        val deviceId: String,
        val publicKeyB64: String,
        val hostname: String,
        val tunnelId: String?,
        val atSec: Long,
        val byFingerprint: String
    )

    private data class Registry(
        var familyId: String? = null,
        val nodes: MutableMap<String, NodeRecord> = linkedMapOf(),
        val pending: MutableMap<String, PendingRecord> = linkedMapOf(),
        val usedInviteNonces: MutableMap<String, Long> = linkedMapOf(),
        val requestNonces: MutableMap<String, Long> = linkedMapOf(),
        val revoked: MutableMap<String, RevokedRecord> = linkedMapOf()
    )

    private data class AuthorityRequest(
        val familyId: String,
        val signerFingerprint: String,
        val subjectFingerprint: String?,
        val nonce: String,
        val issuedAtSec: Long,
        val isMother: Boolean,
        val isAdmin: Boolean,
        val signerFamilyId: String?
    )

    private val motherPublicKey: ByteArray by lazy {
        identity.publicKeyBytes()
    }

    private val motherFingerprint: String by lazy {
        NodeActivation.fingerprint(motherPublicKey)
    }

    /**
     * Handle one signed fleet door request. The return pair is
     * the HTTP status and the JSON body for the existing mother
     * tunnel endpoint to send back.
     */
    fun handle(path: String, body: String): Pair<Int, String> =
        synchronized(REGISTRY_LOCK) {
            try {
                if (!enabled()) {
                    throw GateFailure(403, "gate office disabled")
                }
                if (body.length > MAX_BODY_CHARS) {
                    throw GateFailure(413, "request too large")
                }
                when (path) {
                    "/fleet/activate", "/fleet/renew" ->
                        handleActivation(path, body)
                    "/fleet/approve" -> handleApprove(body)
                    "/fleet/pending" -> handlePending(body)
                    "/fleet/revoke" -> handleRevoke(body)
                    else -> throw GateFailure(404, "unknown fleet path")
                }
            } catch (failure: GateFailure) {
                failure.status to errorJson(failure.message ?: "request refused")
            } catch (failure: Exception) {
                500 to errorJson("gate request failed")
            }
        }

    /** Pending registrations for the mother phone local screen.
     * Fingerprint and device id only. No secret values exist in
     * a pending record. */
    fun localPending(): List<Pair<String, String>> =
        synchronized(REGISTRY_LOCK) {
            try {
                if (!enabled()) return@synchronized emptyList()
                val registry = loadRegistry()
                prune(registry, nowSec())
                registry.pending.values
                    .sortedWith(
                        compareBy<PendingRecord> { it.firstSeenAtSec }
                            .thenBy { it.fingerprint }
                    )
                    .map { it.fingerprint to it.deviceId }
            } catch (failure: Exception) {
                emptyList()
            }
        }

    /** Approve one pending phone from the mother phone itself.
     * The approved phone provisions itself on its next signed
     * activation request. */
    fun localApprove(
        subjectFingerprint: String,
        familyId: String
    ): Boolean = synchronized(REGISTRY_LOCK) {
        try {
            if (!enabled()) return@synchronized false
            if (!NodeActivation.isFingerprint(subjectFingerprint) ||
                !FAMILY_ID.matches(familyId) ||
                subjectFingerprint == motherFingerprint
            ) {
                return@synchronized false
            }
            val now = nowSec()
            val registry = loadRegistry()
            prune(registry, now)
            if (subjectFingerprint in registry.revoked) {
                return@synchronized false
            }
            val existing = registry.nodes[subjectFingerprint]
            if (existing != null && existing.status == "active") {
                return@synchronized existing.familyId == familyId &&
                    (registry.familyId == null ||
                        registry.familyId == familyId)
            }
            if (registry.familyId != null &&
                registry.familyId != familyId
            ) {
                return@synchronized false
            }
            if (subjectFingerprint !in registry.pending) {
                return@synchronized false
            }
            approvePending(registry, subjectFingerprint, familyId, now)
            saveRegistry(registry)
            true
        } catch (failure: Exception) {
            false
        }
    }

    /** Revoke one phone from the mother phone itself. Local
     * revocation is saved before tunnel removal is attempted,
     * so renewal stops even when tunnel removal must be retried.
     * DNS is never deleted by this office. */
    fun localRevoke(
        subjectFingerprint: String,
        familyId: String
    ): Boolean = synchronized(REGISTRY_LOCK) {
        try {
            if (!enabled()) return@synchronized false
            if (!NodeActivation.isFingerprint(subjectFingerprint) ||
                !FAMILY_ID.matches(familyId) ||
                subjectFingerprint == motherFingerprint
            ) {
                return@synchronized false
            }
            val now = nowSec()
            val registry = loadRegistry()
            prune(registry, now)
            revokeSubject(
                registry = registry,
                subjectFingerprint = subjectFingerprint,
                familyId = familyId,
                byFingerprint = motherFingerprint,
                nowSec = now
            )
            true
        } catch (failure: Exception) {
            false
        }
    }

    private fun handleActivation(
        path: String,
        body: String
    ): Pair<Int, String> {
        val now = nowSec()
        val registry = loadRegistry()
        prune(registry, now)
        val obj = parseBody(body)
        requireKeys(
            obj,
            required = setOf(
                "v", "kind", "deviceId", "fingerprint", "publicKey",
                "nonce", "issuedAt", "needTunnelToken", "signature"
            ),
            allowed = setOf(
                "v", "kind", "deviceId", "fingerprint", "publicKey",
                "nonce", "issuedAt", "needTunnelToken", "invite",
                "bootstrap", "signature"
            )
        )
        if (longField(obj, "v") != 1L) badShape()
        val kind = stringField(obj, "kind")
        val expectedKind = if (path == "/fleet/renew") "renew" else "activate"
        if (kind != expectedKind) badShape()
        val deviceId = stringField(obj, "deviceId")
        val fingerprint = stringField(obj, "fingerprint")
        val publicKeyB64 = stringField(obj, "publicKey")
        val nonce = stringField(obj, "nonce")
        val issuedAt = longField(obj, "issuedAt")
        val needTunnelToken = booleanField(obj, "needTunnelToken")
        val signatureB64 = stringField(obj, "signature")
        val bootstrap = if (obj.has("bootstrap")) {
            stringField(obj, "bootstrap")
        } else {
            null
        }
        if (!DEVICE_ID.matches(deviceId) ||
            !NodeActivation.isFingerprint(fingerprint) ||
            publicKeyB64.length !in 40..100 ||
            !NONCE.matches(nonce) ||
            signatureB64.length !in 80..120
        ) {
            badShape()
        }
        requireFresh(issuedAt, now)
        val publicKey = decodeRawKey(publicKeyB64)
            ?: throw GateFailure(401, "public key refused")
        val signature = decodeSignature(signatureB64)
            ?: throw GateFailure(401, "signature refused")

        val invite = if (obj.has("invite")) {
            parseInvite(obj.get("invite"))
        } else {
            null
        }
        val inviteJson = invite?.let { FleetEnrollment.inviteJson(it) }
        val request = NodeActivation.Request(
            kind = kind,
            deviceId = deviceId,
            fingerprint = fingerprint,
            publicKeyB64 = publicKeyB64,
            nonce = nonce,
            issuedAtSec = issuedAt,
            needTunnelToken = needTunnelToken,
            inviteJson = inviteJson
        )
        val signed = DeviceIdentity.verify(
            publicKey,
            request.canonical().toByteArray(Charsets.UTF_8),
            signature
        )
        if (!signed) throw GateFailure(401, "signature refused")
        if (NodeActivation.fingerprint(publicKey) != fingerprint) {
            throw GateFailure(401, "fingerprint does not match key")
        }
        rememberRequestNonce(registry, fingerprint, nonce, issuedAt)
        saveRegistry(registry)

        if (!bootstrap.isNullOrBlank()) {
            throw GateFailure(403, "bootstrap refused")
        }
        if (fingerprint == motherFingerprint) {
            throw GateFailure(403, "mother phone stands separate")
        }
        if (fingerprint in registry.revoked) {
            throw GateFailure(403, "node revoked")
        }
        val deviceOwner = registry.nodes.values.firstOrNull {
            it.deviceId == deviceId && it.fingerprint != fingerprint
        } ?: registry.pending.values.firstOrNull {
            it.deviceId == deviceId && it.fingerprint != fingerprint
        }
        if (deviceOwner != null) {
            throw GateFailure(409, "device id belongs to another node")
        }

        val existing = registry.nodes[fingerprint]
        if (existing != null && existing.status == "revoked") {
            throw GateFailure(403, "node revoked")
        }
        if (existing != null) {
            val storedKey = decodeRawKey(existing.publicKeyB64)
            if (storedKey == null ||
                !storedKey.contentEquals(publicKey)
            ) {
                throw GateFailure(401, "key does not match registration")
            }
        }

        if (invite != null) {
            validateInvite(registry, invite, fingerprint, now)
            if (existing != null &&
                existing.familyId != invite.familyId
            ) {
                throw GateFailure(403, "invite family mismatch")
            }
        }

        val isActive = existing != null && existing.status == "active"
        if (!isActive && invite == null) {
            if (kind == "renew") {
                throw GateFailure(403, "node not active")
            }
            val pending = registry.pending[fingerprint]
            if (pending == null &&
                registry.pending.size >= PENDING_CAP
            ) {
                throw GateFailure(429, "pending list full")
            }
            if (pending == null) {
                registry.pending[fingerprint] = PendingRecord(
                    fingerprint = fingerprint,
                    deviceId = deviceId,
                    publicKeyB64 = publicKeyB64,
                    firstSeenAtSec = now,
                    lastSeenAtSec = now
                )
            } else {
                pending.deviceId = deviceId
                pending.publicKeyB64 = publicKeyB64
                pending.lastSeenAtSec = now
            }
            saveRegistry(registry)
            return 200 to signedAnswerJson(
                status = "pending",
                familyId = registry.familyId,
                deviceId = deviceId,
                fingerprint = fingerprint,
                hostname = null,
                firebaseToken = null,
                firebaseExpiresAtSec = 0,
                tunnelToken = null,
                tunnelId = null,
                nonce = nonce,
                issuedAtSec = now
            )
        }
        if (!isActive && kind == "renew") {
            throw GateFailure(403, "node not active")
        }

        val familyId = existing?.familyId ?: invite!!.familyId
        val hostname = existing?.hostname
            ?: allocateHostname(registry, fingerprint)
        if (!NodeActivation.isOwnNodeHostname(hostname, fingerprint)) {
            throw GateFailure(500, "node hostname refused")
        }
        val node = MotherGateNode(
            fingerprint = fingerprint,
            deviceId = deviceId,
            publicKeyB64 = publicKeyB64,
            familyId = familyId,
            hostname = hostname,
            tunnelId = existing?.tunnelId
        )
        val provisioned = try {
            provisioner.ensure(node)
        } catch (failure: Exception) {
            throw GateFailure(500, "tunnel setup failed; try again")
        }
        if (!TUNNEL_ID.matches(provisioned.tunnelId) ||
            provisioned.token.isBlank() ||
            provisioned.token.length > 4096 ||
            provisioned.token.any { it.isWhitespace() }
        ) {
            throw GateFailure(500, "tunnel setup failed; try again")
        }
        val minted = try {
            firebaseMinter.mint(deviceId, familyId, fingerprint, now)
        } catch (failure: Exception) {
            throw GateFailure(500, "firebase key setup failed; try again")
        }
        if (minted.token.isBlank() ||
            minted.token.length > 8192 ||
            minted.token.any { it.isWhitespace() } ||
            minted.expiresAtSec <= now ||
            minted.expiresAtSec > now + 3700
        ) {
            throw GateFailure(500, "firebase key setup failed; try again")
        }

        if (registry.familyId == null) {
            registry.familyId = familyId
        } else if (registry.familyId != familyId) {
            throw GateFailure(403, "invite family mismatch")
        }
        val record = existing ?: NodeRecord(
            fingerprint = fingerprint,
            deviceId = deviceId,
            publicKeyB64 = publicKeyB64,
            familyId = familyId,
            hostname = hostname,
            tunnelId = provisioned.tunnelId,
            role = "member",
            status = "active",
            createdAtSec = now,
            lastSeenAtSec = now
        )
        record.deviceId = deviceId
        record.publicKeyB64 = publicKeyB64
        record.tunnelId = provisioned.tunnelId
        record.status = "active"
        record.lastSeenAtSec = now
        registry.nodes[fingerprint] = record
        registry.pending.remove(fingerprint)
        if (invite != null) {
            registry.usedInviteNonces[
                inviteNonceKey(invite)
            ] = invite.expiresAtSec
        }
        saveRegistry(registry)

        return 200 to signedAnswerJson(
            status = "active",
            familyId = familyId,
            deviceId = deviceId,
            fingerprint = fingerprint,
            hostname = hostname,
            firebaseToken = minted.token,
            firebaseExpiresAtSec = minted.expiresAtSec,
            tunnelToken = if (needTunnelToken) provisioned.token else null,
            tunnelId = if (needTunnelToken) provisioned.tunnelId else null,
            nonce = nonce,
            issuedAtSec = now
        )
    }

    private fun handleApprove(body: String): Pair<Int, String> {
        val now = nowSec()
        val registry = loadRegistry()
        prune(registry, now)
        val request = parseAuthorityRequest(
            registry = registry,
            body = body,
            signerField = "approverFingerprint",
            keyField = "approverPublicKey",
            subjectRequired = true,
            canonical = { familyId, signer, subject, nonce, issuedAt ->
                NodeActivation.approveCanonical(
                    familyId,
                    signer,
                    subject ?: "",
                    nonce,
                    issuedAt
                )
            },
            nowSec = now
        )
        requireAdminAuthority(registry, request)
        val subject = request.subjectFingerprint!!
        if (subject == motherFingerprint) {
            throw GateFailure(403, "mother phone stands separate")
        }
        if (subject in registry.revoked) {
            throw GateFailure(403, "node revoked")
        }
        val existing = registry.nodes[subject]
        if (existing != null && existing.status == "active") {
            if (existing.familyId != request.familyId) {
                throw GateFailure(403, "approver not in family")
            }
        } else {
            if (subject !in registry.pending) {
                throw GateFailure(404, "no such pending node")
            }
            approvePending(registry, subject, request.familyId, now)
            saveRegistry(registry)
        }
        return 200 to signedActionJson(
            action = "approved",
            familyId = request.familyId,
            subjectFingerprint = subject,
            nonce = request.nonce,
            issuedAtSec = now
        )
    }

    private fun handlePending(body: String): Pair<Int, String> {
        val now = nowSec()
        val registry = loadRegistry()
        prune(registry, now)
        val request = parseAuthorityRequest(
            registry = registry,
            body = body,
            signerField = "requesterFingerprint",
            keyField = "requesterPublicKey",
            subjectRequired = false,
            canonical = { familyId, signer, _, nonce, issuedAt ->
                NodeActivation.pendingCanonical(
                    familyId,
                    signer,
                    nonce,
                    issuedAt
                )
            },
            nowSec = now
        )
        requireAdminAuthority(registry, request)
        val entries = registry.pending.values
            .sortedWith(
                compareBy<PendingRecord> { it.firstSeenAtSec }
                    .thenBy { it.fingerprint }
            )
        val pending = JsonArray()
        for (entry in entries) {
            pending.add(JsonObject().apply {
                addProperty("fingerprint", entry.fingerprint)
                addProperty("deviceId", entry.deviceId)
                addProperty("firstSeenAt", entry.firstSeenAtSec)
                addProperty("lastSeenAt", entry.lastSeenAtSec)
            })
        }
        val listText = entries.joinToString(",") {
            "${it.fingerprint}:${it.deviceId}"
        }
        val canonical = listOf(
            PENDING_ANSWER_SCHEME,
            request.familyId,
            request.signerFingerprint,
            request.nonce,
            now.toString(),
            NodeActivation.sha256Hex(listText)
        ).joinToString("\n")
        val obj = JsonObject().apply {
            addProperty("v", 1)
            addProperty("familyId", request.familyId)
            add("pending", pending)
            addProperty("nonce", request.nonce)
            addProperty("issuedAt", now)
            addProperty("signature", signMother(canonical))
        }
        return 200 to obj.toString()
    }

    private fun handleRevoke(body: String): Pair<Int, String> {
        val now = nowSec()
        val registry = loadRegistry()
        prune(registry, now)
        val request = parseAuthorityRequest(
            registry = registry,
            body = body,
            signerField = "adminFingerprint",
            keyField = "adminPublicKey",
            subjectRequired = true,
            canonical = { familyId, signer, subject, nonce, issuedAt ->
                listOf(
                    REVOKE_SCHEME,
                    familyId,
                    signer,
                    subject ?: "",
                    nonce,
                    issuedAt.toString()
                ).joinToString("\n")
            },
            nowSec = now
        )
        requireAdminAuthority(registry, request)
        val subject = request.subjectFingerprint!!
        if (subject == motherFingerprint) {
            throw GateFailure(400, "mother cannot be revoked here")
        }
        if (subject == request.signerFingerprint) {
            throw GateFailure(400, "admin cannot revoke itself")
        }
        revokeSubject(
            registry = registry,
            subjectFingerprint = subject,
            familyId = request.familyId,
            byFingerprint = request.signerFingerprint,
            nowSec = now
        )
        return 200 to signedActionJson(
            action = "revoked",
            familyId = request.familyId,
            subjectFingerprint = subject,
            nonce = request.nonce,
            issuedAtSec = now
        )
    }

    private fun parseAuthorityRequest(
        registry: Registry,
        body: String,
        signerField: String,
        keyField: String,
        subjectRequired: Boolean,
        canonical: (
            familyId: String,
            signer: String,
            subject: String?,
            nonce: String,
            issuedAt: Long
        ) -> String,
        nowSec: Long
    ): AuthorityRequest {
        val obj = parseBody(body)
        val required = mutableSetOf(
            "v", "familyId", signerField, keyField,
            "nonce", "issuedAt", "signature"
        )
        if (subjectRequired) required.add("subjectFingerprint")
        requireKeys(obj, required = required, allowed = required)
        if (longField(obj, "v") != 1L) badShape()
        val familyId = stringField(obj, "familyId")
        val signer = stringField(obj, signerField)
        val presentedKeyB64 = stringField(obj, keyField)
        val subject = if (subjectRequired) {
            stringField(obj, "subjectFingerprint")
        } else {
            null
        }
        val nonce = stringField(obj, "nonce")
        val issuedAt = longField(obj, "issuedAt")
        val signatureB64 = stringField(obj, "signature")
        if (!FAMILY_ID.matches(familyId) ||
            !NodeActivation.isFingerprint(signer) ||
            (subject != null && !NodeActivation.isFingerprint(subject)) ||
            presentedKeyB64.length !in 40..100 ||
            !NONCE.matches(nonce) ||
            signatureB64.length !in 80..120
        ) {
            badShape()
        }
        requireFresh(issuedAt, nowSec)
        val presentedKey = decodeRawKey(presentedKeyB64)
            ?: throw GateFailure(401, "public key refused")
        val signature = decodeSignature(signatureB64)
            ?: throw GateFailure(401, "signature refused")

        val isMother = signer == motherFingerprint
        val signerNode = registry.nodes[signer]
        val verifyKey: ByteArray
        val isAdmin: Boolean
        val signerFamilyId: String?
        when {
            isMother -> {
                if (NodeActivation.fingerprint(presentedKey) !=
                    motherFingerprint ||
                    !presentedKey.contentEquals(motherPublicKey)
                ) {
                    throw GateFailure(
                        403,
                        "mother key does not match this phone"
                    )
                }
                if (signer in registry.revoked) {
                    throw GateFailure(403, "signer revoked")
                }
                verifyKey = motherPublicKey
                isAdmin = true
                signerFamilyId = registry.familyId
            }
            signerNode != null && signerNode.status == "active" -> {
                val storedKey = decodeRawKey(signerNode.publicKeyB64)
                    ?: throw GateFailure(401, "public key refused")
                if (!presentedKey.contentEquals(storedKey) ||
                    NodeActivation.fingerprint(presentedKey) != signer
                ) {
                    throw GateFailure(401, "public key refused")
                }
                if (signer in registry.revoked) {
                    throw GateFailure(403, "signer revoked")
                }
                verifyKey = storedKey
                isAdmin = signerNode.role == "admin"
                signerFamilyId = signerNode.familyId
            }
            else -> {
                if (NodeActivation.fingerprint(presentedKey) != signer) {
                    throw GateFailure(401, "fingerprint does not match key")
                }
                verifyKey = presentedKey
                isAdmin = false
                signerFamilyId = null
            }
        }
        val signed = DeviceIdentity.verify(
            verifyKey,
            canonical(familyId, signer, subject, nonce, issuedAt)
                .toByteArray(Charsets.UTF_8),
            signature
        )
        if (!signed) throw GateFailure(401, "signature refused")
        rememberRequestNonce(registry, signer, nonce, issuedAt)
        saveRegistry(registry)
        return AuthorityRequest(
            familyId = familyId,
            signerFingerprint = signer,
            subjectFingerprint = subject,
            nonce = nonce,
            issuedAtSec = issuedAt,
            isMother = isMother,
            isAdmin = isAdmin,
            signerFamilyId = signerFamilyId
        )
    }

    private fun requireAdminAuthority(
        registry: Registry,
        request: AuthorityRequest
    ) {
        if (!request.isAdmin) {
            throw GateFailure(403, "mother or admin signature required")
        }
        if (registry.familyId != null &&
            registry.familyId != request.familyId
        ) {
            throw GateFailure(403, "family mismatch")
        }
        if (!request.isMother &&
            request.signerFamilyId != request.familyId
        ) {
            throw GateFailure(403, "signer not in family")
        }
    }

    private fun parseInvite(
        element: com.google.gson.JsonElement?
    ): NodeActivation.Invite {
        if (element == null || !element.isJsonObject) badShape()
        val obj = element.asJsonObject
        val keys = setOf(
            "familyId", "inviterFingerprint", "inviterPublicKey",
            "inviteeFingerprint", "expiresAt", "nonce", "signature"
        )
        requireKeys(obj, required = keys, allowed = keys)
        val invite = NodeActivation.Invite(
            familyId = stringField(obj, "familyId"),
            inviterFingerprint = stringField(obj, "inviterFingerprint"),
            inviteeFingerprint = stringField(obj, "inviteeFingerprint"),
            expiresAtSec = longField(obj, "expiresAt"),
            nonce = stringField(obj, "nonce"),
            signatureB64 = stringField(obj, "signature"),
            inviterPublicKeyB64 = stringField(obj, "inviterPublicKey")
        )
        if (!FAMILY_ID.matches(invite.familyId) ||
            !NodeActivation.isFingerprint(invite.inviterFingerprint) ||
            !NodeActivation.isFingerprint(invite.inviteeFingerprint) ||
            !NONCE.matches(invite.nonce) ||
            invite.signatureB64.length !in 80..120 ||
            invite.inviterPublicKeyB64.length !in 40..100
        ) {
            badShape()
        }
        return invite
    }

    private fun validateInvite(
        registry: Registry,
        invite: NodeActivation.Invite,
        requesterFingerprint: String,
        nowSec: Long
    ) {
        if (invite.inviterFingerprint != motherFingerprint) {
            throw GateFailure(403, "wrong mother")
        }
        val presentedKey = decodeRawKey(invite.inviterPublicKeyB64)
            ?: throw GateFailure(
                403,
                "mother key does not match this phone"
            )
        if (NodeActivation.fingerprint(presentedKey) !=
            motherFingerprint ||
            !presentedKey.contentEquals(motherPublicKey)
        ) {
            throw GateFailure(
                403,
                "mother key does not match this phone"
            )
        }
        if (motherFingerprint in registry.revoked) {
            throw GateFailure(403, "mother revoked")
        }
        if (invite.inviteeFingerprint != requesterFingerprint) {
            throw GateFailure(403, "invite names another phone")
        }
        if (invite.expiresAtSec <= nowSec) {
            throw GateFailure(403, "invite expired")
        }
        if (invite.expiresAtSec - nowSec > MAX_INVITE_LIFE_SEC) {
            throw GateFailure(403, "invite life too long")
        }
        if (registry.familyId != null &&
            registry.familyId != invite.familyId
        ) {
            throw GateFailure(403, "invite family mismatch")
        }
        if (inviteNonceKey(invite) in registry.usedInviteNonces) {
            throw GateFailure(403, "invite already used")
        }
        val signature = decodeSignature(invite.signatureB64)
            ?: throw GateFailure(403, "invite signature refused")
        val signed = DeviceIdentity.verify(
            motherPublicKey,
            invite.canonical().toByteArray(Charsets.UTF_8),
            signature
        )
        if (!signed) {
            throw GateFailure(403, "invite signature refused")
        }
    }

    private fun approvePending(
        registry: Registry,
        subjectFingerprint: String,
        familyId: String,
        nowSec: Long
    ) {
        val pending = registry.pending[subjectFingerprint]
            ?: throw GateFailure(404, "no such pending node")
        val deviceOwner = registry.nodes.values.firstOrNull {
            it.deviceId == pending.deviceId &&
                it.fingerprint != subjectFingerprint
        }
        if (deviceOwner != null) {
            throw GateFailure(409, "device id belongs to another node")
        }
        val hostname = allocateHostname(registry, subjectFingerprint)
        registry.nodes[subjectFingerprint] = NodeRecord(
            fingerprint = subjectFingerprint,
            deviceId = pending.deviceId,
            publicKeyB64 = pending.publicKeyB64,
            familyId = familyId,
            hostname = hostname,
            tunnelId = null,
            role = "member",
            status = "active",
            createdAtSec = nowSec,
            lastSeenAtSec = nowSec
        )
        registry.pending.remove(subjectFingerprint)
        if (registry.familyId == null) {
            registry.familyId = familyId
        }
    }

    private fun revokeSubject(
        registry: Registry,
        subjectFingerprint: String,
        familyId: String,
        byFingerprint: String,
        nowSec: Long
    ) {
        val node = registry.nodes[subjectFingerprint]
        val pending = registry.pending[subjectFingerprint]
        val alreadyRevoked = registry.revoked[subjectFingerprint]
        if (node == null && pending == null && alreadyRevoked == null) {
            throw GateFailure(404, "no such node")
        }
        if (node != null && node.familyId != familyId) {
            throw GateFailure(403, "family mismatch")
        }
        if (alreadyRevoked != null &&
            alreadyRevoked.familyId != familyId
        ) {
            throw GateFailure(403, "family mismatch")
        }
        if (pending != null && registry.familyId != null &&
            registry.familyId != familyId
        ) {
            throw GateFailure(403, "family mismatch")
        }

        val hostname = node?.hostname
            ?: alreadyRevoked?.hostname
            ?: NodeActivation.expectedHostname(subjectFingerprint)
        val deviceId = node?.deviceId
            ?: pending?.deviceId
            ?: alreadyRevoked!!.deviceId
        val publicKeyB64 = node?.publicKeyB64
            ?: pending?.publicKeyB64
            ?: alreadyRevoked!!.publicKeyB64
        val tunnelId = node?.tunnelId ?: alreadyRevoked?.tunnelId

        if (node != null) {
            node.status = "revoked"
            node.lastSeenAtSec = nowSec
        }
        registry.pending.remove(subjectFingerprint)
        registry.revoked[subjectFingerprint] = RevokedRecord(
            fingerprint = subjectFingerprint,
            familyId = familyId,
            deviceId = deviceId,
            publicKeyB64 = publicKeyB64,
            hostname = hostname,
            tunnelId = tunnelId,
            atSec = alreadyRevoked?.atSec ?: nowSec,
            byFingerprint = byFingerprint
        )
        saveRegistry(registry)

        try {
            provisioner.revoke(
                MotherGateNode(
                    fingerprint = subjectFingerprint,
                    deviceId = deviceId,
                    publicKeyB64 = publicKeyB64,
                    familyId = familyId,
                    hostname = hostname,
                    tunnelId = tunnelId
                )
            )
        } catch (failure: Exception) {
            throw GateFailure(
                500,
                "node revoked here; tunnel removal failed; try again"
            )
        }
    }

    private fun allocateHostname(
        registry: Registry,
        fingerprint: String
    ): String {
        val owners = registry.nodes.values.associateBy { it.hostname }
        for (length in listOf(12, 16, 20, 24, 32, 48, 64)) {
            val hostname = NodeActivation.hostnameForLabel(
                NodeActivation.labelForFingerprint(fingerprint, length)
            )
            val owner = owners[hostname]
            if (owner == null || owner.fingerprint == fingerprint) {
                return hostname
            }
        }
        throw GateFailure(500, "node hostname allocation failed")
    }

    private fun signedAnswerJson(
        status: String,
        familyId: String?,
        deviceId: String,
        fingerprint: String,
        hostname: String?,
        firebaseToken: String?,
        firebaseExpiresAtSec: Long,
        tunnelToken: String?,
        tunnelId: String?,
        nonce: String,
        issuedAtSec: Long
    ): String {
        val unsigned = NodeActivation.Answer(
            status = status,
            familyId = familyId,
            deviceId = deviceId,
            fingerprint = fingerprint,
            hostname = hostname,
            firebaseToken = firebaseToken,
            firebaseExpiresAtSec = firebaseExpiresAtSec,
            tunnelToken = tunnelToken,
            nonce = nonce,
            issuedAtSec = issuedAtSec,
            signatureB64 = ""
        )
        val obj = JsonObject().apply {
            addProperty("v", 1)
            addProperty("status", status)
            if (familyId != null) addProperty("familyId", familyId)
            addProperty("deviceId", deviceId)
            addProperty("fingerprint", fingerprint)
            if (hostname != null) {
                addProperty("hostname", hostname)
                addProperty("dashboardUrl", "https://$hostname")
            }
            if (firebaseToken != null) {
                addProperty("firebaseToken", firebaseToken)
            }
            addProperty("firebaseExpiresAt", firebaseExpiresAtSec)
            if (tunnelToken != null) {
                addProperty("tunnelToken", tunnelToken)
            }
            if (tunnelId != null) addProperty("tunnelId", tunnelId)
            addProperty("nonce", nonce)
            addProperty("issuedAt", issuedAtSec)
            addProperty("signature", signMother(unsigned.canonical()))
        }
        return obj.toString()
    }

    private fun signedActionJson(
        action: String,
        familyId: String,
        subjectFingerprint: String,
        nonce: String,
        issuedAtSec: Long
    ): String {
        val canonical = listOf(
            ACTION_ANSWER_SCHEME,
            action,
            familyId,
            subjectFingerprint,
            nonce,
            issuedAtSec.toString()
        ).joinToString("\n")
        return JsonObject().apply {
            addProperty("v", 1)
            addProperty("ok", true)
            addProperty(action, subjectFingerprint)
            addProperty("familyId", familyId)
            addProperty("nonce", nonce)
            addProperty("issuedAt", issuedAtSec)
            addProperty("signature", signMother(canonical))
        }.toString()
    }

    private fun signMother(canonical: String): String =
        NodeActivation.encode64(
            identity.sign(canonical.toByteArray(Charsets.UTF_8))
        )

    private fun rememberRequestNonce(
        registry: Registry,
        fingerprint: String,
        nonce: String,
        issuedAtSec: Long
    ) {
        val key = "$fingerprint:$nonce"
        if (key in registry.requestNonces) {
            throw GateFailure(409, "nonce already used")
        }
        registry.requestNonces[key] = issuedAtSec + NONCE_TTL_SEC
    }

    private fun inviteNonceKey(invite: NodeActivation.Invite): String =
        "${invite.inviterFingerprint}:${invite.nonce}"

    private fun prune(registry: Registry, nowSec: Long) {
        registry.requestNonces.entries.removeAll { it.value <= nowSec }
        registry.usedInviteNonces.entries.removeAll { it.value <= nowSec }
    }

    private fun loadRegistry(): Registry {
        if (!registryFile.exists()) return Registry()
        val text = try {
            if (registryFile.length() == 0L) return Registry()
            if (registryFile.length() > MAX_REGISTRY_BYTES) {
                throw GateFailure(500, "gate registry unreadable")
            }
            registryFile.readText(Charsets.UTF_8)
        } catch (failure: GateFailure) {
            throw failure
        } catch (failure: Exception) {
            throw GateFailure(500, "gate registry unreadable")
        }
        val root = try {
            StrictJson.parseObject(text)
        } catch (failure: Exception) {
            throw GateFailure(500, "gate registry unreadable")
        }
        try {
            if (registryLong(root, "v") != 1L) registryBad()
            val registry = Registry(
                familyId = registryNullableString(root, "familyId")
            )
            if (registry.familyId != null &&
                !FAMILY_ID.matches(registry.familyId!!)
            ) {
                registryBad()
            }
            val nodes = registryObject(root, "nodes")
            for ((fingerprint, element) in nodes.entrySet()) {
                if (!element.isJsonObject ||
                    !NodeActivation.isFingerprint(fingerprint)
                ) {
                    registryBad()
                }
                val item = element.asJsonObject
                val record = NodeRecord(
                    fingerprint = fingerprint,
                    deviceId = registryString(item, "deviceId"),
                    publicKeyB64 = registryString(item, "publicKey"),
                    familyId = registryString(item, "familyId"),
                    hostname = registryString(item, "hostname"),
                    tunnelId = registryNullableString(item, "tunnelId"),
                    role = registryString(item, "role"),
                    status = registryString(item, "status"),
                    createdAtSec = registryLong(item, "createdAt"),
                    lastSeenAtSec = registryLong(item, "lastSeenAt")
                )
                if (!DEVICE_ID.matches(record.deviceId) ||
                    !FAMILY_ID.matches(record.familyId) ||
                    !NodeActivation.isOwnNodeHostname(
                        record.hostname,
                        fingerprint
                    ) ||
                    record.role !in setOf("member", "admin") ||
                    record.status !in setOf("active", "revoked") ||
                    (record.tunnelId != null &&
                        !TUNNEL_ID.matches(record.tunnelId!!))
                ) {
                    registryBad()
                }
                val key = decodeRawKey(record.publicKeyB64)
                if (key == null ||
                    NodeActivation.fingerprint(key) != fingerprint
                ) {
                    registryBad()
                }
                registry.nodes[fingerprint] = record
            }
            val pending = registryObject(root, "pending")
            for ((fingerprint, element) in pending.entrySet()) {
                if (!element.isJsonObject ||
                    !NodeActivation.isFingerprint(fingerprint)
                ) {
                    registryBad()
                }
                val item = element.asJsonObject
                val record = PendingRecord(
                    fingerprint = fingerprint,
                    deviceId = registryString(item, "deviceId"),
                    publicKeyB64 = registryString(item, "publicKey"),
                    firstSeenAtSec = registryLong(item, "firstSeenAt"),
                    lastSeenAtSec = registryLong(item, "lastSeenAt")
                )
                if (!DEVICE_ID.matches(record.deviceId)) registryBad()
                val key = decodeRawKey(record.publicKeyB64)
                if (key == null ||
                    NodeActivation.fingerprint(key) != fingerprint
                ) {
                    registryBad()
                }
                registry.pending[fingerprint] = record
            }
            registry.usedInviteNonces.putAll(
                registryNonceMap(root, "usedInviteNonces")
            )
            registry.requestNonces.putAll(
                registryNonceMap(root, "requestNonces")
            )
            val revoked = registryObject(root, "revoked")
            for ((fingerprint, element) in revoked.entrySet()) {
                if (!element.isJsonObject ||
                    !NodeActivation.isFingerprint(fingerprint)
                ) {
                    registryBad()
                }
                val item = element.asJsonObject
                val record = RevokedRecord(
                    fingerprint = fingerprint,
                    familyId = registryString(item, "familyId"),
                    deviceId = registryString(item, "deviceId"),
                    publicKeyB64 = registryString(item, "publicKey"),
                    hostname = registryString(item, "hostname"),
                    tunnelId = registryNullableString(item, "tunnelId"),
                    atSec = registryLong(item, "at"),
                    byFingerprint = registryString(item, "by")
                )
                if (!FAMILY_ID.matches(record.familyId) ||
                    !DEVICE_ID.matches(record.deviceId) ||
                    !NodeActivation.isOwnNodeHostname(
                        record.hostname,
                        fingerprint
                    ) ||
                    !NodeActivation.isFingerprint(record.byFingerprint)
                ) {
                    registryBad()
                }
                registry.revoked[fingerprint] = record
            }
            return registry
        } catch (failure: GateFailure) {
            throw failure
        } catch (failure: Exception) {
            throw GateFailure(500, "gate registry unreadable")
        }
    }

    private fun saveRegistry(registry: Registry) {
        val root = JsonObject().apply {
            addProperty("v", 1)
            if (registry.familyId != null) {
                addProperty("familyId", registry.familyId)
            } else {
                add("familyId", com.google.gson.JsonNull.INSTANCE)
            }
            add("nodes", JsonObject().apply {
                for ((fingerprint, node) in registry.nodes) {
                    add(fingerprint, JsonObject().apply {
                        addProperty("deviceId", node.deviceId)
                        addProperty("publicKey", node.publicKeyB64)
                        addProperty("familyId", node.familyId)
                        addProperty("hostname", node.hostname)
                        if (node.tunnelId != null) {
                            addProperty("tunnelId", node.tunnelId)
                        } else {
                            add(
                                "tunnelId",
                                com.google.gson.JsonNull.INSTANCE
                            )
                        }
                        addProperty("role", node.role)
                        addProperty("status", node.status)
                        addProperty("createdAt", node.createdAtSec)
                        addProperty("lastSeenAt", node.lastSeenAtSec)
                    })
                }
            })
            add("pending", JsonObject().apply {
                for ((fingerprint, pending) in registry.pending) {
                    add(fingerprint, JsonObject().apply {
                        addProperty("deviceId", pending.deviceId)
                        addProperty("publicKey", pending.publicKeyB64)
                        addProperty("firstSeenAt", pending.firstSeenAtSec)
                        addProperty("lastSeenAt", pending.lastSeenAtSec)
                    })
                }
            })
            add("usedInviteNonces", nonceJson(registry.usedInviteNonces))
            add("requestNonces", nonceJson(registry.requestNonces))
            add("revoked", JsonObject().apply {
                for ((fingerprint, revoked) in registry.revoked) {
                    add(fingerprint, JsonObject().apply {
                        addProperty("familyId", revoked.familyId)
                        addProperty("deviceId", revoked.deviceId)
                        addProperty("publicKey", revoked.publicKeyB64)
                        addProperty("hostname", revoked.hostname)
                        if (revoked.tunnelId != null) {
                            addProperty("tunnelId", revoked.tunnelId)
                        } else {
                            add(
                                "tunnelId",
                                com.google.gson.JsonNull.INSTANCE
                            )
                        }
                        addProperty("at", revoked.atSec)
                        addProperty("by", revoked.byFingerprint)
                    })
                }
            })
        }
        val parent = registryFile.absoluteFile.parentFile
            ?: throw GateFailure(500, "gate registry save failed")
        val temp = File(
            parent,
            registryFile.name + ".tmp-" + UUID.randomUUID().toString()
        )
        try {
            parent.mkdirs()
            FileOutputStream(temp).use { stream ->
                stream.write(root.toString().toByteArray(Charsets.UTF_8))
                stream.flush()
                stream.fd.sync()
            }
            temp.setReadable(false, false)
            temp.setWritable(false, false)
            temp.setReadable(true, true)
            temp.setWritable(true, true)
            if (!temp.renameTo(registryFile)) {
                throw GateFailure(
                    500,
                    "gate registry save failed"
                )
            }
            registryFile.setReadable(false, false)
            registryFile.setWritable(false, false)
            registryFile.setReadable(true, true)
            registryFile.setWritable(true, true)
        } catch (failure: GateFailure) {
            temp.delete()
            throw failure
        } catch (failure: Exception) {
            temp.delete()
            throw GateFailure(500, "gate registry save failed")
        }
    }

    private fun nonceJson(values: Map<String, Long>): JsonObject =
        JsonObject().apply {
            for ((key, expiry) in values) {
                addProperty(key, expiry)
            }
        }

    private fun parseBody(body: String): JsonObject = try {
        StrictJson.parseObject(body)
    } catch (failure: Exception) {
        throw GateFailure(400, "bad request shape")
    }

    private fun requireKeys(
        obj: JsonObject,
        required: Set<String>,
        allowed: Set<String>
    ) {
        val keys = obj.keySet()
        if (!keys.containsAll(required) || !allowed.containsAll(keys)) {
            badShape()
        }
    }

    private fun stringField(obj: JsonObject, name: String): String {
        val element = obj.get(name)
        if (element == null || !element.isJsonPrimitive ||
            !element.asJsonPrimitive.isString
        ) {
            badShape()
        }
        return element.asString
    }

    private fun longField(obj: JsonObject, name: String): Long {
        val element = obj.get(name)
        if (element == null || !element.isJsonPrimitive ||
            !element.asJsonPrimitive.isNumber
        ) {
            badShape()
        }
        return try {
            element.asLong
        } catch (failure: Exception) {
            badShape()
        }
    }

    private fun booleanField(obj: JsonObject, name: String): Boolean {
        val element = obj.get(name)
        if (element == null || !element.isJsonPrimitive ||
            !element.asJsonPrimitive.isBoolean
        ) {
            badShape()
        }
        return element.asBoolean
    }

    private fun registryObject(
        obj: JsonObject,
        name: String
    ): JsonObject {
        val element = obj.get(name)
        if (element == null || !element.isJsonObject) registryBad()
        return element.asJsonObject
    }

    private fun registryString(obj: JsonObject, name: String): String {
        val element = obj.get(name)
        if (element == null || !element.isJsonPrimitive ||
            !element.asJsonPrimitive.isString
        ) {
            registryBad()
        }
        return element.asString
    }

    private fun registryNullableString(
        obj: JsonObject,
        name: String
    ): String? {
        val element = obj.get(name) ?: registryBad()
        if (element.isJsonNull) return null
        if (!element.isJsonPrimitive ||
            !element.asJsonPrimitive.isString
        ) {
            registryBad()
        }
        return element.asString
    }

    private fun registryLong(obj: JsonObject, name: String): Long {
        val element = obj.get(name)
        if (element == null || !element.isJsonPrimitive ||
            !element.asJsonPrimitive.isNumber
        ) {
            registryBad()
        }
        return element.asLong
    }

    private fun registryNonceMap(
        obj: JsonObject,
        name: String
    ): Map<String, Long> {
        val map = registryObject(obj, name)
        val result = linkedMapOf<String, Long>()
        for ((key, element) in map.entrySet()) {
            if (key.length > 160 || !element.isJsonPrimitive ||
                !element.asJsonPrimitive.isNumber
            ) {
                registryBad()
            }
            result[key] = element.asLong
        }
        return result
    }

    private fun requireFresh(issuedAtSec: Long, nowSec: Long) {
        if (issuedAtSec < nowSec - MAX_CLOCK_SKEW_SEC ||
            issuedAtSec > nowSec + MAX_CLOCK_SKEW_SEC
        ) {
            throw GateFailure(400, "stale request")
        }
    }

    private fun decodeRawKey(text: String): ByteArray? {
        val bytes = decodeFlexible64(text) ?: return null
        return if (bytes.size == 32) bytes else null
    }

    private fun decodeSignature(text: String): ByteArray? {
        val bytes = decodeFlexible64(text) ?: return null
        return if (bytes.size == 64) bytes else null
    }

    private fun decodeFlexible64(text: String): ByteArray? {
        val clean = text.trim()
        if (clean.isEmpty() || clean.any { it.isWhitespace() }) return null
        val standard = clean.replace('-', '+').replace('_', '/')
        val padded = standard.padEnd(
            ((standard.length + 3) / 4) * 4,
            '='
        )
        return try {
            java.util.Base64.getDecoder().decode(padded)
        } catch (failure: Exception) {
            null
        }
    }

    private fun nowSec(): Long = nowMs() / 1000

    private fun badShape(): Nothing =
        throw GateFailure(400, "bad request shape")

    private fun registryBad(): Nothing =
        throw GateFailure(500, "gate registry unreadable")

    private fun errorJson(message: String): String =
        JsonObject().apply {
            addProperty("error", message)
        }.toString()

    private companion object {
        val REGISTRY_LOCK = Any()
        const val MAX_BODY_CHARS = 32_768
        const val MAX_REGISTRY_BYTES = 1_048_576L
        const val MAX_CLOCK_SKEW_SEC = 300L
        const val MAX_INVITE_LIFE_SEC = 720L
        const val NONCE_TTL_SEC = 900L
        const val PENDING_CAP = 32
        const val REVOKE_SCHEME = "AGT_FAMILY_REVOKE_1"
        const val ACTION_ANSWER_SCHEME = "AGT_MOTHER_GATE_ACTION_ANSWER_1"
        const val PENDING_ANSWER_SCHEME = "AGT_MOTHER_GATE_PENDING_ANSWER_1"
        val DEVICE_ID = Regex("^agt-[A-Za-z0-9]{4,32}$")
        val FAMILY_ID = Regex("^[A-Za-z0-9_]{8,64}$")
        val NONCE = Regex("^[A-Za-z0-9_-]{16,64}$")
        val TUNNEL_ID = Regex("^[A-Za-z0-9-]{8,64}$")
    }
}
