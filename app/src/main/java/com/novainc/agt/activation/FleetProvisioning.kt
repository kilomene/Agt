package com.novainc.agt.activation

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.agent.DeviceIdentity
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Automatic fleet provisioning, the pure protocol half.
 *
 * A fleet phone never asks the owner for a secret and never
 * posts to the mother phone. After the scan and approve
 * enrollment step, the phone signs one provisioning request
 * with its Ed25519 fleet identity and leaves it as a job for
 * the Phoenix provisioner through the Supabase jobs intake.
 * Phoenix does the management work on its own side: Cloudflare
 * Tunnel and DNS only from Cloudflare, the Firebase key mint,
 * and the NovaBase desk link. No Cloudflare Worker takes any
 * part in fleet provisioning, pairing, issuing, registry or
 * node traffic.
 *
 * The answer comes back in the job result, signed by Phoenix
 * and sealed to a P256 credential key this phone generated
 * once and keeps. The sealed bundle carries this node own
 * Firebase token and tunnel token, so the shared jobs table
 * never holds a readable fleet secret. The phone verifies the
 * Phoenix signature, opens the seal, and checks every field
 * names this device, this fingerprint, this request nonce,
 * this node own hostname, the joined family and a Firebase
 * key still alive before a single value is stored. A wrong
 * key, a tampered seal or a bad signature stores nothing.
 *
 * Canonical bytes are fixed field lines, never JSON, so the
 * phone and the provisioner cannot drift on escaping or key
 * order. The unit tests pin the exact strings and mirror the
 * backend sealing road with an ephemeral encrypt helper.
 */
object FleetProvisioning {

    const val REQUEST_SCHEME = "AGT_FLEET_PROVISION_1"
    const val ANSWER_SCHEME = "AGT_FLEET_PROVISION_ANSWER_1"
    const val CREDENTIALS_SCHEME = "AGT_FLEET_CREDENTIALS_1"

    /** The jobs intake host row the provisioner claims from. */
    const val PROVISIONER_DEVICE_ID = "agt-fleet-provisioner"
    const val JOB_KIND = "fleet_provision_request"

    /** Poll the pending job this often, and for about this
     * long inside one runOnce, before the loop sleeps and
     * resumes polling the same job. */
    const val POLL_INTERVAL_MS = 2_000L
    const val POLL_WINDOW_MS = 100_000L

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** One provisioning request, before signing. The invite
     * rides as the exact FleetEnrollment.inviteJson text so
     * its hash in the canonical lines and the invite object in
     * the payload are the same bytes. A renewal from an active
     * node carries no invite. */
    data class Request(
        val kind: String,
        val deviceId: String,
        val fingerprint: String,
        val publicKeyB64: String,
        val credentialPublicKeyB64: String,
        val nonce: String,
        val issuedAtSec: Long,
        val needTunnelToken: Boolean,
        val motherFingerprint: String,
        val inviteJson: String? = null
    ) {
        fun canonical(): String {
            val inviteHash = inviteJson?.let { sha256Hex(it) } ?: "-"
            return listOf(
                REQUEST_SCHEME,
                kind,
                deviceId,
                fingerprint,
                publicKeyB64,
                credentialPublicKeyB64,
                nonce,
                issuedAtSec.toString(),
                if (needTunnelToken) "1" else "0",
                motherFingerprint,
                inviteHash
            ).joinToString("\n")
        }

        /** The jobs payload. The fleet signature over
         * [canonical] rides in the jobs signature column, not
         * in here. */
        fun payload(): JsonObject = JsonObject().apply {
            addProperty("v", 2)
            addProperty("kind", kind)
            addProperty("deviceId", deviceId)
            addProperty("fingerprint", fingerprint)
            addProperty("publicKey", publicKeyB64)
            addProperty("credentialPublicKey", credentialPublicKeyB64)
            addProperty("nonce", nonce)
            addProperty("issuedAt", issuedAtSec)
            addProperty("needTunnelToken", needTunnelToken)
            addProperty("motherFingerprint", motherFingerprint)
            if (inviteJson != null) {
                add("invite", JsonParser.parseString(inviteJson))
            } else {
                add("invite", JsonNull.INSTANCE)
            }
        }
    }

    /** The sealed credential bundle inside a result. All three
     * values are base64: the ephemeral P256 public key in SPKI
     * form, the AES GCM iv, and the ciphertext. */
    data class Sealed(
        val ephemeralPublicKeyB64: String,
        val ivB64: String,
        val ciphertextB64: String
    )

    /** The provisioner answer, as parsed from the job result.
     * Secret values live only inside [sealed] until this phone
     * opens it with its credential private key. */
    data class Result(
        val status: String,
        val familyId: String?,
        val deviceId: String,
        val fingerprint: String,
        val hostname: String?,
        val firebaseExpiresAtSec: Long,
        val nonce: String,
        val issuedAtSec: Long,
        val sealed: Sealed,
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
            sha256Hex(
                sealed.ephemeralPublicKeyB64 + "." +
                    sealed.ivB64 + "." + sealed.ciphertextB64
            )
        ).joinToString("\n")
    }

    /** This phone credential key pair, generated once. The
     * private half is PKCS8 base64 and the public half SPKI
     * base64, stored in settings beside the other node state.
     * Only the public half ever leaves the phone, inside the
     * signed provisioning request. */
    data class CredentialKey(
        val privatePkcs8B64: String,
        val publicSpkiB64: String
    )

    fun generateCredentialKey(): CredentialKey {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()
        return CredentialKey(
            privatePkcs8B64 = NodeActivation.encode64(pair.private.encoded),
            publicSpkiB64 = NodeActivation.encode64(pair.public.encoded)
        )
    }

    /** True only when both stored halves parse as a P256 pair
     * shape. A damaged stored value reads false and the client
     * mints a fresh key instead of sending a public key whose
     * private half cannot open the answer. */
    fun isUsableCredentialKey(
        privatePkcs8B64: String?,
        publicSpkiB64: String?
    ): Boolean {
        if (privatePkcs8B64.isNullOrBlank() ||
            publicSpkiB64.isNullOrBlank()
        ) {
            return false
        }
        return try {
            val factory = KeyFactory.getInstance("EC")
            val privateKey = factory.generatePrivate(
                PKCS8EncodedKeySpec(
                    NodeActivation.decode64(privatePkcs8B64) ?: return false
                )
            ) as? ECPrivateKey ?: return false
            val publicKey = factory.generatePublic(
                X509EncodedKeySpec(
                    NodeActivation.decode64(publicSpkiB64) ?: return false
                )
            ) as? ECPublicKey ?: return false
            privateKey.params.curve.field.fieldSize == 256 &&
                publicKey.params.curve.field.fieldSize == 256
        } catch (e: Exception) {
            false
        }
    }

    /** What the client does about a pending provisioning job.
     * Pure, so the resume road is pinned by tests: a stored
     * job id is always polled again, never replaced by a
     * duplicate request, and only a terminal or vanished job
     * clears the stored pointer. */
    enum class PendingAction {
        INSERT_NEW,
        POLL_SAME_JOB,
        OPEN_RESULT,
        CLEAR_FAILED,
        CLEAR_STALE
    }

    fun pendingAction(
        pendingJobId: String?,
        pendingNonce: String?,
        observedStatus: String?
    ): PendingAction {
        if (pendingJobId.isNullOrBlank() || pendingNonce.isNullOrBlank()) {
            return PendingAction.INSERT_NEW
        }
        return when (observedStatus) {
            null -> PendingAction.CLEAR_STALE
            "done" -> PendingAction.OPEN_RESULT
            "failed" -> PendingAction.CLEAR_FAILED
            else -> PendingAction.POLL_SAME_JOB
        }
    }

    sealed class Verdict {
        data class Accepted(val answer: NodeActivation.Answer) : Verdict()
        data class Refused(val message: String) : Verdict()
    }

    private fun refused(reason: String): Verdict =
        Verdict.Refused(
            "Automatic provisioning answer refused: $reason. " +
                "Nothing was stored."
        )

    /**
     * Verify one provisioner result end to end and open its
     * sealed bundle. [phoenixPublicKeyB64] is the baked Phoenix
     * Ed25519 public key, raw or SPKI base64. Every check must
     * pass: Phoenix signature, status, this device, this
     * fingerprint, this request nonce, this node own hostname,
     * the expected family when one is known, a Firebase expiry
     * still in the future, the seal opening under this phone
     * credential private key, and every plaintext field naming
     * the same node, family, hostname, nonce and expiry as the
     * signed result around it.
     */
    fun verifyAndOpen(
        result: Result,
        phoenixPublicKeyB64: String,
        credentialPrivatePkcs8B64: String,
        ownDeviceId: String,
        ownFingerprint: String,
        requestNonce: String,
        expectedFamilyId: String?,
        needTunnelToken: Boolean,
        nowMs: Long
    ): Verdict {
        val phoenixKey = DeviceIdentity
            .publicKeyBytesFromBase64(phoenixPublicKeyB64)
            ?: return refused("the Phoenix trust key is unreadable")
        val signature = NodeActivation.decode64(result.signatureB64)
            ?: return refused("the signature is unreadable")
        val signed = DeviceIdentity.verify(
            phoenixKey,
            result.canonical().toByteArray(Charsets.UTF_8),
            signature
        )
        if (!signed) return refused("the Phoenix signature did not verify")
        if (result.status != "active" && result.status != "done") {
            return refused("the status is not an active answer")
        }
        if (result.deviceId != ownDeviceId ||
            result.fingerprint != ownFingerprint
        ) {
            return refused("it names another node")
        }
        if (result.nonce != requestNonce) {
            return refused("it does not echo this request")
        }
        if (!expectedFamilyId.isNullOrBlank() &&
            result.familyId != expectedFamilyId
        ) {
            return refused("it names a different family")
        }
        if (result.familyId.isNullOrBlank()) {
            return refused("it names no family")
        }
        if (!NodeActivation.isOwnNodeHostname(
                result.hostname, ownFingerprint
            )
        ) {
            return refused("the hostname is not this node own address")
        }
        if (result.firebaseExpiresAtSec * 1000 <= nowMs) {
            return refused("the Firebase key is already dead")
        }
        val plaintext = openSealed(
            sealed = result.sealed,
            credentialPrivatePkcs8B64 = credentialPrivatePkcs8B64,
            fingerprint = ownFingerprint,
            deviceId = ownDeviceId,
            nonce = requestNonce
        ) ?: return refused("the sealed bundle did not open on this phone")
        val bundle = try {
            JsonParser.parseString(plaintext).asJsonObject
        } catch (e: Exception) {
            return refused("the sealed bundle is unreadable")
        }
        fun string(name: String): String? =
            bundle.get(name)?.takeIf {
                it.isJsonPrimitive && it.asJsonPrimitive.isString
            }?.asString
        val firebaseToken = string("firebaseToken")
        if (firebaseToken.isNullOrBlank()) {
            return refused("it carries no Firebase key")
        }
        val tunnelToken = string("tunnelToken")?.takeIf { it.isNotBlank() }
        if (needTunnelToken && tunnelToken == null) {
            return refused("it carries no tunnel token for this node")
        }
        val bundleExpiry = bundle.get("firebaseExpiresAt")
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.let {
                try {
                    it.asLong
                } catch (e: Exception) {
                    null
                }
            }
        if (string("deviceId") != ownDeviceId ||
            string("fingerprint") != ownFingerprint ||
            string("nonce") != requestNonce ||
            string("hostname") != result.hostname ||
            string("familyId") != result.familyId ||
            bundleExpiry != result.firebaseExpiresAtSec
        ) {
            return refused("the sealed bundle does not match its signed result")
        }
        return Verdict.Accepted(
            NodeActivation.Answer(
                status = "active",
                familyId = result.familyId,
                deviceId = result.deviceId,
                fingerprint = result.fingerprint,
                hostname = result.hostname,
                firebaseToken = firebaseToken,
                firebaseExpiresAtSec = result.firebaseExpiresAtSec,
                tunnelToken = tunnelToken,
                nonce = result.nonce,
                issuedAtSec = result.issuedAtSec,
                signatureB64 = result.signatureB64
            )
        )
    }

    /** Open one sealed bundle: ECDH P256 against the ephemeral
     * public key, HKDF SHA256 with the salt binding scheme,
     * fingerprint and nonce, then AES 256 GCM with the
     * fingerprint, device id and nonce as additional data.
     * Null on any failure, so a wrong key or a tampered byte
     * reads exactly like a refusal and stores nothing. */
    private fun openSealed(
        sealed: Sealed,
        credentialPrivatePkcs8B64: String,
        fingerprint: String,
        deviceId: String,
        nonce: String
    ): String? {
        return try {
            val factory = KeyFactory.getInstance("EC")
            val privateKey = factory.generatePrivate(
                PKCS8EncodedKeySpec(
                    NodeActivation.decode64(credentialPrivatePkcs8B64)
                        ?: return null
                )
            ) as? ECPrivateKey ?: return null
            val ephemeralPublic = factory.generatePublic(
                X509EncodedKeySpec(
                    NodeActivation.decode64(sealed.ephemeralPublicKeyB64)
                        ?: return null
                )
            ) as? ECPublicKey ?: return null
            if (privateKey.params.curve.field.fieldSize != 256 ||
                ephemeralPublic.params.curve.field.fieldSize != 256
            ) {
                return null
            }
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(privateKey)
            agreement.doPhase(ephemeralPublic, true)
            val shared = agreement.generateSecret()
            val salt = MessageDigest.getInstance("SHA-256").digest(
                "$CREDENTIALS_SCHEME\n$fingerprint\n$nonce"
                    .toByteArray(Charsets.UTF_8)
            )
            val key = hkdfSha256(
                ikm = shared,
                salt = salt,
                info = CREDENTIALS_SCHEME.toByteArray(Charsets.UTF_8),
                length = 32
            )
            val iv = NodeActivation.decode64(sealed.ivB64) ?: return null
            val ciphertext = NodeActivation.decode64(sealed.ciphertextB64)
                ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, iv)
            )
            cipher.updateAAD(
                "$fingerprint|$deviceId|$nonce"
                    .toByteArray(Charsets.UTF_8)
            )
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    private fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val take = minOf(previous.size, length - offset)
            System.arraycopy(previous, 0, out, offset, take)
            offset += take
            counter++
        }
        return out
    }
}
