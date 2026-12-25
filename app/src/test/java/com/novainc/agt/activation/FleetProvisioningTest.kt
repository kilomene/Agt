package com.novainc.agt.activation

import com.google.gson.JsonObject
import com.novainc.agt.agent.DeviceIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Socket free proof of automatic provisioning. The canonical
 * lines are pinned to exact literals, and the seal helper
 * below mirrors the Phoenix provisioner backend road with
 * its own ephemeral key, ECDH, HKDF and AES GCM code, so the
 * phone opening road is checked against an independent
 * sealing implementation, not against itself.
 */
class FleetProvisioningTest {

    private val phoenixSeed = ByteArray(32) { (it + 41).toByte() }
    private val fingerprint = "abcdef0123456789".repeat(4)
    private val deviceId = "agt-1234abcd"
    private val familyId = "fam_0123456789abcdef"
    private val hostname = "agt-abcdef012345.novamail.store"
    private val nonce = "nonce-000000000001"
    private val issuedAt = 1_800_000_000L
    private val expiresAt = 1_800_003_600L
    private val nowMs = 1_800_000_000_000L

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun phoenixPublicKeyB64(): String =
        NodeActivation.encode64(
            DeviceIdentity.derivePublicKey(phoenixSeed)
        )

    @Test
    fun canonicalRequestBytesArePinnedWithInviteHash() {
        val invite = NodeActivation.Invite(
            familyId = familyId,
            inviterFingerprint = "b".repeat(64),
            inviteeFingerprint = fingerprint,
            expiresAtSec = issuedAt + 600,
            nonce = "invite-nonce-00000001",
            signatureB64 = "QUJD",
            inviterPublicKeyB64 = "REVG"
        )
        val inviteJson = FleetEnrollment.inviteJson(invite)
        val request = FleetProvisioning.Request(
            kind = "activate",
            deviceId = deviceId,
            fingerprint = fingerprint,
            publicKeyB64 = "QUJD",
            credentialPublicKeyB64 = "REVG",
            nonce = nonce,
            issuedAtSec = issuedAt,
            needTunnelToken = true,
            motherFingerprint = "b".repeat(64),
            inviteJson = inviteJson
        )
        assertEquals(
            listOf(
                "AGT_FLEET_PROVISION_1",
                "activate",
                deviceId,
                fingerprint,
                "QUJD",
                "REVG",
                nonce,
                issuedAt.toString(),
                "1",
                "b".repeat(64),
                sha256Hex(inviteJson)
            ).joinToString("\n"),
            request.canonical()
        )
        val payload = request.payload()
        assertEquals(2, payload.get("v").asInt)
        assertEquals("activate", payload.get("kind").asString)
        assertEquals(
            "REVG", payload.get("credentialPublicKey").asString
        )
        assertTrue(payload.get("needTunnelToken").asBoolean)
        assertEquals(
            familyId,
            payload.getAsJsonObject("invite").get("familyId").asString
        )
        assertFalse(payload.has("signature"))
    }

    @Test
    fun canonicalRenewalWithoutInviteUsesDashLines() {
        val request = FleetProvisioning.Request(
            kind = "renew",
            deviceId = deviceId,
            fingerprint = fingerprint,
            publicKeyB64 = "QUJD",
            credentialPublicKeyB64 = "REVG",
            nonce = nonce,
            issuedAtSec = issuedAt,
            needTunnelToken = false,
            motherFingerprint = "-",
            inviteJson = null
        )
        assertEquals(
            listOf(
                "AGT_FLEET_PROVISION_1",
                "renew",
                deviceId,
                fingerprint,
                "QUJD",
                "REVG",
                nonce,
                issuedAt.toString(),
                "0",
                "-",
                "-"
            ).joinToString("\n"),
            request.canonical()
        )
        assertTrue(request.payload().get("invite").isJsonNull)
    }

    @Test
    fun canonicalAnswerBytesArePinned() {
        val result = FleetProvisioning.Result(
            status = "active",
            familyId = familyId,
            deviceId = deviceId,
            fingerprint = fingerprint,
            hostname = hostname,
            firebaseExpiresAtSec = expiresAt,
            nonce = nonce,
            issuedAtSec = issuedAt,
            sealed = FleetProvisioning.Sealed("RVBI", "SVY=", "Q1Q="),
            signatureB64 = ""
        )
        assertEquals(
            listOf(
                "AGT_FLEET_PROVISION_ANSWER_1",
                "active",
                familyId,
                deviceId,
                fingerprint,
                hostname,
                nonce,
                issuedAt.toString(),
                expiresAt.toString(),
                sha256Hex("RVBI.SVY=.Q1Q=")
            ).joinToString("\n"),
            result.canonical()
        )
    }

    @Test
    fun credentialKeyGeneratesUsableP256AndRejectsDamage() {
        val key = FleetProvisioning.generateCredentialKey()
        assertTrue(
            FleetProvisioning.isUsableCredentialKey(
                key.privatePkcs8B64, key.publicSpkiB64
            )
        )
        assertFalse(
            FleetProvisioning.isUsableCredentialKey(null, key.publicSpkiB64)
        )
        assertFalse(
            FleetProvisioning.isUsableCredentialKey(
                "not-base64!!", key.publicSpkiB64
            )
        )
        assertFalse(
            FleetProvisioning.isUsableCredentialKey(
                key.privatePkcs8B64, "QUJD"
            )
        )
    }

    /** Seal one bundle exactly as the backend contract says:
     * ephemeral P256, ECDH to the phone credential public key,
     * HKDF SHA256 with the scheme fingerprint nonce salt, AES
     * 256 GCM with fingerprint device nonce additional data. */
    private fun sealFor(
        credentialPublicSpkiB64: String,
        plaintext: String
    ): FleetProvisioning.Sealed {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val ephemeral = generator.generateKeyPair()
        val phonePublic = KeyFactory.getInstance("EC")
            .generatePublic(
                X509EncodedKeySpec(
                    NodeActivation.decode64(credentialPublicSpkiB64)!!
                )
            ) as ECPublicKey
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(ephemeral.private)
        agreement.doPhase(phonePublic, true)
        val shared = agreement.generateSecret()
        val salt = MessageDigest.getInstance("SHA-256").digest(
            "AGT_FLEET_CREDENTIALS_1\n$fingerprint\n$nonce"
                .toByteArray(Charsets.UTF_8)
        )
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(shared)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update("AGT_FLEET_CREDENTIALS_1".toByteArray(Charsets.UTF_8))
        mac.update(1.toByte())
        val key = mac.doFinal().copyOf(32)
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, iv)
        )
        cipher.updateAAD(
            "$fingerprint|$deviceId|$nonce".toByteArray(Charsets.UTF_8)
        )
        val ciphertext = cipher.doFinal(
            plaintext.toByteArray(Charsets.UTF_8)
        )
        return FleetProvisioning.Sealed(
            ephemeralPublicKeyB64 =
                NodeActivation.encode64(ephemeral.public.encoded),
            ivB64 = NodeActivation.encode64(iv),
            ciphertextB64 = NodeActivation.encode64(ciphertext)
        )
    }

    private fun bundleJson(
        firebaseToken: String = "firebase-token-value",
        tunnelToken: String? = "tunnel-token-value"
    ): String = JsonObject().apply {
        addProperty("firebaseToken", firebaseToken)
        if (tunnelToken != null) addProperty("tunnelToken", tunnelToken)
        addProperty("tunnelId", "tunnel-id-value")
        addProperty("hostname", hostname)
        addProperty("familyId", familyId)
        addProperty("deviceId", deviceId)
        addProperty("fingerprint", fingerprint)
        addProperty("nonce", nonce)
        addProperty("firebaseExpiresAt", expiresAt)
    }.toString()

    private fun signedResult(
        credential: FleetProvisioning.CredentialKey,
        plaintext: String = bundleJson()
    ): FleetProvisioning.Result {
        val unsigned = FleetProvisioning.Result(
            status = "active",
            familyId = familyId,
            deviceId = deviceId,
            fingerprint = fingerprint,
            hostname = hostname,
            firebaseExpiresAtSec = expiresAt,
            nonce = nonce,
            issuedAtSec = issuedAt,
            sealed = sealFor(credential.publicSpkiB64, plaintext),
            signatureB64 = ""
        )
        return resign(unsigned)
    }

    private fun resign(
        result: FleetProvisioning.Result
    ): FleetProvisioning.Result {
        val signature = DeviceIdentity.sign(
            phoenixSeed,
            result.canonical().toByteArray(Charsets.UTF_8)
        )
        return result.copy(
            signatureB64 = NodeActivation.encode64(signature)
        )
    }

    private fun open(
        result: FleetProvisioning.Result,
        credential: FleetProvisioning.CredentialKey,
        needTunnelToken: Boolean = true
    ): FleetProvisioning.Verdict = FleetProvisioning.verifyAndOpen(
        result = result,
        phoenixPublicKeyB64 = phoenixPublicKeyB64(),
        credentialPrivatePkcs8B64 = credential.privatePkcs8B64,
        ownDeviceId = deviceId,
        ownFingerprint = fingerprint,
        requestNonce = nonce,
        expectedFamilyId = familyId,
        needTunnelToken = needTunnelToken,
        nowMs = nowMs
    )

    @Test
    fun sealedRoundtripIsAccepted() {
        val credential = FleetProvisioning.generateCredentialKey()
        val verdict = open(signedResult(credential), credential)
        assertTrue(verdict is FleetProvisioning.Verdict.Accepted)
        val answer =
            (verdict as FleetProvisioning.Verdict.Accepted).answer
        assertEquals("active", answer.status)
        assertEquals(familyId, answer.familyId)
        assertEquals(hostname, answer.hostname)
        assertEquals("firebase-token-value", answer.firebaseToken)
        assertEquals("tunnel-token-value", answer.tunnelToken)
        assertEquals(expiresAt, answer.firebaseExpiresAtSec)
    }

    @Test
    fun renewalWithoutTunnelTokenIsAcceptedOnlyWhenNotNeeded() {
        val credential = FleetProvisioning.generateCredentialKey()
        val result = signedResult(
            credential, bundleJson(tunnelToken = null)
        )
        assertTrue(
            open(result, credential, needTunnelToken = false)
                is FleetProvisioning.Verdict.Accepted
        )
        assertTrue(
            open(result, credential, needTunnelToken = true)
                is FleetProvisioning.Verdict.Refused
        )
    }

    @Test
    fun wrongPrivateKeyIsRefused() {
        val credential = FleetProvisioning.generateCredentialKey()
        val other = FleetProvisioning.generateCredentialKey()
        val verdict = open(signedResult(credential), other)
        assertTrue(verdict is FleetProvisioning.Verdict.Refused)
    }

    @Test
    fun tamperedCiphertextIsRefusedEvenWhenResigned() {
        val credential = FleetProvisioning.generateCredentialKey()
        val result = signedResult(credential)
        val bytes = NodeActivation.decode64(result.sealed.ciphertextB64)!!
        bytes[0] = (bytes[0].toInt() xor 1).toByte()
        val tampered = resign(
            result.copy(
                sealed = result.sealed.copy(
                    ciphertextB64 = NodeActivation.encode64(bytes)
                )
            )
        )
        assertTrue(
            open(tampered, credential)
                is FleetProvisioning.Verdict.Refused
        )
    }

    @Test
    fun tamperedSignatureIsRefused() {
        val credential = FleetProvisioning.generateCredentialKey()
        val result = signedResult(credential)
        val bytes = NodeActivation.decode64(result.signatureB64)!!
        bytes[0] = (bytes[0].toInt() xor 1).toByte()
        val tampered = result.copy(
            signatureB64 = NodeActivation.encode64(bytes)
        )
        assertTrue(
            open(tampered, credential)
                is FleetProvisioning.Verdict.Refused
        )
        // A swapped sealed bundle under the old signature also
        // dies, because the signature binds the seal hash.
        val swapped = result.copy(
            sealed = sealFor(credential.publicSpkiB64, bundleJson())
        )
        assertTrue(
            open(swapped, credential)
                is FleetProvisioning.Verdict.Refused
        )
    }

    @Test
    fun wrongNonceHostnameFamilyAndDeadKeyAreRefused() {
        val credential = FleetProvisioning.generateCredentialKey()
        val result = signedResult(credential)
        assertTrue(
            open(
                resign(result.copy(nonce = "nonce-000000000099")),
                credential
            ) is FleetProvisioning.Verdict.Refused
        )
        assertTrue(
            open(
                resign(
                    result.copy(
                        hostname = "agt-0123456789ab.novamail.store"
                    )
                ),
                credential
            ) is FleetProvisioning.Verdict.Refused
        )
        assertTrue(
            open(
                resign(result.copy(familyId = "fam_ffffffffffffffff")),
                credential
            ) is FleetProvisioning.Verdict.Refused
        )
        assertTrue(
            open(
                resign(
                    result.copy(
                        firebaseExpiresAtSec = issuedAt - 60
                    )
                ),
                credential
            ) is FleetProvisioning.Verdict.Refused
        )
        assertTrue(
            open(
                resign(result.copy(deviceId = "agt-other999")),
                credential
            ) is FleetProvisioning.Verdict.Refused
        )
    }

    @Test
    fun pendingJobResumeDecisionIsPure() {
        assertEquals(
            FleetProvisioning.PendingAction.INSERT_NEW,
            FleetProvisioning.pendingAction(null, null, null)
        )
        assertEquals(
            FleetProvisioning.PendingAction.INSERT_NEW,
            FleetProvisioning.pendingAction("job-1", null, "queued")
        )
        assertEquals(
            FleetProvisioning.PendingAction.POLL_SAME_JOB,
            FleetProvisioning.pendingAction("job-1", nonce, "queued")
        )
        assertEquals(
            FleetProvisioning.PendingAction.POLL_SAME_JOB,
            FleetProvisioning.pendingAction("job-1", nonce, "claimed")
        )
        assertEquals(
            FleetProvisioning.PendingAction.OPEN_RESULT,
            FleetProvisioning.pendingAction("job-1", nonce, "done")
        )
        assertEquals(
            FleetProvisioning.PendingAction.CLEAR_FAILED,
            FleetProvisioning.pendingAction("job-1", nonce, "failed")
        )
        assertEquals(
            FleetProvisioning.PendingAction.CLEAR_STALE,
            FleetProvisioning.pendingAction("job-1", nonce, null)
        )
    }

    @Test
    fun deliveredSurfacesCarryNoOwnerPasteSecretPath() {
        var dir: File? = File(System.getProperty("user.dir"))
        var root: File? = null
        repeat(6) {
            val candidate = dir ?: return@repeat
            if (File(candidate, "provisioning/README.md").isFile &&
                File(
                    candidate,
                    "app/src/main/java/com/novainc/agt/ui/" +
                        "MeshPairingScreen.kt"
                ).isFile
            ) {
                root = candidate
            }
            dir = candidate.parentFile
        }
        val repo = root ?: throw AssertionError(
            "repo root not found from ${System.getProperty("user.dir")}"
        )
        val surfaces = listOf(
            "app/src/main/java/com/novainc/agt/ui/MeshPairingScreen.kt",
            "app/src/main/java/com/novainc/agt/ui/SettingsScreen.kt",
            "app/src/main/java/com/novainc/agt/core/AgtRuntime.kt",
            "app/src/main/java/com/novainc/agt/activation/" +
                "NodeActivationClient.kt",
            "provisioning/README.md",
            "docs/NODE-ACTIVATION.md"
        ).map { File(repo, it).readText() }
        val banned = listOf(
            "Paste the limited token",
            "Paste the whole service account",
            "Paste whole service account",
            "saveMotherGateSecrets",
            "motherGateSetupStatus",
            "SecureSecretField",
            "MotherGateSetupCard",
            "credentials are entered",
            "pendingNodes",
            "approveNode"
        )
        for (surface in surfaces) {
            for (phrase in banned) {
                assertFalse(
                    "banned phrase present: $phrase",
                    surface.contains(phrase)
                )
            }
        }
        val joined = surfaces.joinToString("\n")
        for (line in listOf(
            "Mother gate ready",
            "Cloudflare Tunnel and DNS linked",
            "Firebase linked",
            "NovaBase live",
            "Scan and approve"
        )) {
            assertTrue("automatic status line missing: $line", joined.contains(line))
        }
    }
}
