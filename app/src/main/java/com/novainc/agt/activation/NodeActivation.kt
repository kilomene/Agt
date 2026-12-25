package com.novainc.agt.activation

import com.novainc.agt.agent.DeviceIdentity
import java.security.MessageDigest
import java.util.Base64

/**
 * Node self activation, the pure protocol half.
 *
 * A fresh phone used to wait on Phoenix for its Firebase key,
 * because the key was minted on another machine by a keeper that
 * knew one device id, and every install shared one baked tunnel
 * token and hostname. This protocol ends both waits. The node
 * signs a registration request with the Ed25519 identity it
 * generated on device, proves family membership with a signed
 * invite from an active family node or a family approval of its
 * pending registration, and the mother gate office answers with a
 * short lived Firebase token for this node alone, this node's
 * own tunnel token, and this node's own family dashboard
 * hostname. Renewal is the same signed request, so the Firebase
 * key refreshes itself for the life of the node.
 *
 * Nothing secret is baked into the app for this road. The app
 * carries the mother gate office public key only, and every answer is
 * verified against it, nonce echo and secret hashes included,
 * before a single value is stored. The Firebase service account
 * and the Cloudflare API token live in the mother gate office alone, so
 * extracting the APK yields no credential that can mint keys or
 * create tunnels.
 *
 * The canonical bytes here match the mother gate office core in
 * provisioning/src/core.mjs line for line. Fixed field lines,
 * never JSON, so the two sides cannot drift on escaping or key
 * order. The unit tests pin the exact strings on both sides.
 */
object NodeActivation {
    const val REQUEST_SCHEME = "AGT_NODE_ACTIVATION_1"
    const val INVITE_SCHEME = "AGT_FAMILY_INVITE_1"
    const val ANSWER_SCHEME = "AGT_NODE_ACTIVATION_ANSWER_1"
    const val APPROVE_SCHEME = "AGT_FAMILY_APPROVE_1"
    const val PENDING_SCHEME = "AGT_FAMILY_PENDING_1"

    /** Renew the Firebase key this long before it dies. The key
     * lives one hour, so renewal at fifteen minutes of remaining
     * life keeps a wide margin for a sleeping phone. */
    const val RENEW_BEFORE_EXPIRY_MS = 15 * 60 * 1000L

    /** The longest the activation loop ever sleeps between
     * checks while active, so a revoked or rotated state is
     * noticed inside the hour even when the key is fresh. */
    const val ACTIVE_CHECK_CAP_MS = 40 * 60 * 1000L

    const val PENDING_POLL_MS = 60 * 1000L
    const val FAILURE_FIRST_MS = 30 * 1000L
    const val FAILURE_CAP_MS = 15 * 60 * 1000L

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val NODE_HOSTNAME = Regex("^agt-[0-9a-f]{12,60}\\.novamail\\.store$")

    /** Where this node stands with the mother gate office. DORMANT is the
     * honest state of a build that carries no mother public key
     * yet: the legacy roads carry the phone exactly as before. */
    enum class State { DORMANT, REGISTERING, PENDING, ACTIVE, ERROR }

    /** The fingerprint names the node by its public key, the same
     * rule the mesh layer already speaks. */
    fun fingerprint(publicKey: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(publicKey)
            .joinToString("") { "%02x".format(it) }

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** The short label this fingerprint earns, and the family
     * dashboard hostname built from it. The mother gate office confirms the
     * label is unclaimed and may lengthen it on the rare
     * collision, so the stored hostname from the answer is the
     * truth and this derivation is the expectation. */
    fun labelForFingerprint(fingerprint: String, length: Int = 12): String =
        "agt-" + fingerprint.take(length)

    fun hostnameForLabel(label: String): String = "$label.novamail.store"

    fun expectedHostname(fingerprint: String): String =
        hostnameForLabel(labelForFingerprint(fingerprint))

    fun isNodeHostname(hostname: String?): Boolean =
        hostname != null && NODE_HOSTNAME.matches(hostname)

    /** True only when the hostname is this node own address:
     * the label is agt plus a prefix of this node
     * fingerprint, twelve hex characters at least. A hostname
     * in node shape that belongs to another node, and the
     * mother phone address in every shape, both fail here, so
     * an answer can never seat this phone on an address that
     * is not its own. */
    fun isOwnNodeHostname(hostname: String?, fingerprint: String): Boolean {
        if (hostname == null || !isFingerprint(fingerprint)) return false
        if (!NODE_HOSTNAME.matches(hostname)) return false
        val label = hostname.removeSuffix(".novamail.store")
        val hexPart = label.drop(4)
        return hexPart.length in 12..60 &&
            fingerprint.startsWith(hexPart)
    }

    fun isFingerprint(text: String?): Boolean =
        text != null && HEX64.matches(text)

    /** One activation or renewal request, before signing. */
    data class Request(
        val kind: String,
        val deviceId: String,
        val fingerprint: String,
        val publicKeyB64: String,
        val nonce: String,
        val issuedAtSec: Long,
        val needTunnelToken: Boolean,
        val inviteJson: String? = null,
        val bootstrap: String? = null
    ) {
        fun canonical(): String {
            val inviteHash = inviteJson?.let { sha256Hex(it) } ?: "-"
            return listOf(
                REQUEST_SCHEME,
                kind,
                deviceId,
                fingerprint,
                publicKeyB64,
                nonce,
                issuedAtSec.toString(),
                if (needTunnelToken) "1" else "0",
                inviteHash
            ).joinToString("\n")
        }
    }

    /** A family invite, signed by an active family node. The
     * invitee fingerprint may be empty for a code shown before
     * the fresh node exists, and the mother gate office still burns the
     * nonce after one use either way. */
    data class Invite(
        val familyId: String,
        val inviterFingerprint: String,
        val inviteeFingerprint: String?,
        val expiresAtSec: Long,
        val nonce: String,
        val signatureB64: String = "",
        /** Presented signer public key. The mother gate office trusts it
         * only when its hash equals the pinned mother
         * fingerprint, so no key value is copied by hand
         * into mother gate config. */
        val inviterPublicKeyB64: String = ""
    ) {
        fun canonical(): String = listOf(
            INVITE_SCHEME,
            familyId,
            inviterFingerprint,
            inviteeFingerprint ?: "-",
            expiresAtSec.toString(),
            nonce
        ).joinToString("\n")
    }

    fun approveCanonical(
        familyId: String,
        approverFingerprint: String,
        subjectFingerprint: String,
        nonce: String,
        issuedAtSec: Long
    ): String = listOf(
        APPROVE_SCHEME,
        familyId,
        approverFingerprint,
        subjectFingerprint,
        nonce,
        issuedAtSec.toString()
    ).joinToString("\n")

    fun pendingCanonical(
        familyId: String,
        requesterFingerprint: String,
        nonce: String,
        issuedAtSec: Long
    ): String = listOf(
        PENDING_SCHEME,
        familyId,
        requesterFingerprint,
        nonce,
        issuedAtSec.toString()
    ).joinToString("\n")

    /** The mother gate office answer, as parsed from the wire. Secret fields
     * are present only on an active answer, and the tunnel token
     * only when this node asked for it. */
    data class Answer(
        val status: String,
        val familyId: String?,
        val deviceId: String,
        val fingerprint: String,
        val hostname: String?,
        val firebaseToken: String?,
        val firebaseExpiresAtSec: Long,
        val tunnelToken: String?,
        val nonce: String,
        val issuedAtSec: Long,
        val signatureB64: String
    ) {
        fun canonical(): String = listOf(
            ANSWER_SCHEME,
            status,
            familyId ?: "-",
            deviceId,
            fingerprint,
            hostname ?: "-",
            nonce,
            issuedAtSec.toString(),
            firebaseExpiresAtSec.toString(),
            firebaseToken?.let { sha256Hex(it) } ?: "-",
            tunnelToken?.let { sha256Hex(it) } ?: "-"
        ).joinToString("\n")
    }

    /** Why an answer was refused, in plain words. A refused
     * answer stores nothing. */
    enum class Refusal(val message: String) {
        BAD_SIGNATURE("The activation answer did not verify. Nothing was stored."),
        WRONG_NODE("The activation answer names another node. Nothing was stored."),
        WRONG_NONCE("The activation answer does not echo this request. Nothing was stored."),
        BAD_HOSTNAME("The activation answer carries a hostname that is not this node own address. Nothing was stored."),
        WRONG_FAMILY("The activation answer names a different family than this phone joined. Nothing was stored."),
        STALE_KEY("The activation answer carries an already dead Firebase key. Nothing was stored."),
        MISSING_KEY("The activation answer is active but carries no Firebase key. Nothing was stored.")
    }

    sealed class Verdict {
        data class Accepted(val answer: Answer) : Verdict()
        data class Refused(val refusal: Refusal) : Verdict()
    }

    /** Verify one answer end to end before anything is stored:
     * mother signature, this node, this request nonce, hostname
     * shape, and a Firebase key that is present and alive on an
     * active answer. The mother gate office public key is the raw 32 byte
     * form, base64, exactly as baked in the build config. */
    fun verifyAnswer(
        answer: Answer,
        motherPublicKeyB64: String,
        ownDeviceId: String,
        ownFingerprint: String,
        requestNonce: String,
        nowMs: Long,
        expectedFamilyId: String? = null
    ): Verdict {
        val motherKey = decode64(motherPublicKeyB64)
            ?: return Verdict.Refused(Refusal.BAD_SIGNATURE)
        val signature = decode64(answer.signatureB64)
            ?: return Verdict.Refused(Refusal.BAD_SIGNATURE)
        val signed = DeviceIdentity.verify(
            motherKey,
            answer.canonical().toByteArray(Charsets.UTF_8),
            signature
        )
        if (!signed) return Verdict.Refused(Refusal.BAD_SIGNATURE)
        if (answer.deviceId != ownDeviceId || answer.fingerprint != ownFingerprint) {
            return Verdict.Refused(Refusal.WRONG_NODE)
        }
        if (answer.nonce != requestNonce) {
            return Verdict.Refused(Refusal.WRONG_NONCE)
        }
        if (!expectedFamilyId.isNullOrBlank() &&
            answer.familyId != expectedFamilyId
        ) {
            return Verdict.Refused(Refusal.WRONG_FAMILY)
        }
        if (answer.status == "active") {
            if (!isOwnNodeHostname(answer.hostname, ownFingerprint)) {
                return Verdict.Refused(Refusal.BAD_HOSTNAME)
            }
            if (answer.firebaseToken.isNullOrBlank()) {
                return Verdict.Refused(Refusal.MISSING_KEY)
            }
            if (answer.firebaseExpiresAtSec * 1000 <= nowMs) {
                return Verdict.Refused(Refusal.STALE_KEY)
            }
        }
        return Verdict.Accepted(answer)
    }

    /** Whether the stored Firebase key needs renewal now. A key
     * with no readable expiry is treated as needing renewal, so
     * a damaged value heals itself instead of waiting forever,
     * which was the fresh phone failure in the first place. */
    fun firebaseNeedsRenewal(
        storedToken: String?,
        expiryMs: Long?,
        nowMs: Long
    ): Boolean {
        if (storedToken.isNullOrBlank()) return true
        if (expiryMs == null) return true
        return nowMs >= expiryMs - RENEW_BEFORE_EXPIRY_MS
    }

    /** How long the loop may sleep after an active answer, from
     * the key expiry the answer carried. Bounded on both ends so
     * the loop neither spins nor sleeps past the key death. */
    fun activeSleepMs(firebaseExpiresAtSec: Long, nowMs: Long): Long {
        val untilRenew = firebaseExpiresAtSec * 1000 - RENEW_BEFORE_EXPIRY_MS - nowMs
        return untilRenew.coerceIn(FAILURE_FIRST_MS, ACTIVE_CHECK_CAP_MS)
    }

    /** Failure backoff, doubling to a bounded cap. A dead network
     * costs a few requests an hour, never a spin. */
    fun nextFailureMs(currentMs: Long): Long =
        (currentMs * 2).coerceIn(FAILURE_FIRST_MS, FAILURE_CAP_MS)

    /** Whether this node should ask for its tunnel token on the
     * next request: only when it holds none, so the long lived
     * tunnel credential crosses the wire rarely. */
    fun needsTunnelToken(storedTunnelToken: String?, storedHostname: String?): Boolean =
        storedTunnelToken.isNullOrBlank() || !isNodeHostname(storedHostname)

    fun encode64(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)

    fun decode64(text: String): ByteArray? = try {
        Base64.getDecoder().decode(text.trim())
    } catch (e: Exception) {
        try {
            Base64.getUrlDecoder().decode(text.trim())
        } catch (inner: Exception) {
            null
        }
    }
}
