package com.novainc.agt.activation

import com.novainc.agt.agent.DeviceIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Socket free proof of the activation protocol half that runs on
 * the phone. The canonical byte strings are pinned to the exact
 * literals the mother gate core tests pin, so the two sides cannot
 * drift apart silently.
 */
class NodeActivationTest {

    private val seed = ByteArray(32) { (it + 1).toByte() }
    private val motherSeed = ByteArray(32) { (it + 101).toByte() }

    @Test
    fun hostnameDerivesFromFingerprint() {
        val fingerprint = "abcdef0123456789".repeat(4)
        assertEquals("agt-abcdef012345", NodeActivation.labelForFingerprint(fingerprint))
        assertEquals(
            "agt-abcdef012345.novamail.store",
            NodeActivation.expectedHostname(fingerprint)
        )
        assertTrue(NodeActivation.isNodeHostname("agt-abcdef012345.novamail.store"))
        assertFalse(NodeActivation.isNodeHostname("termux.novamail.store"))
        assertFalse(NodeActivation.isNodeHostname("evil-agt.novamail.store"))
        assertFalse(NodeActivation.isNodeHostname(null))
    }

    @Test
    fun canonicalRequestBytesArePinned() {
        val request = NodeActivation.Request(
            kind = "activate",
            deviceId = "agt-1234abcd",
            fingerprint = "a".repeat(64),
            publicKeyB64 = "QUJD",
            nonce = "nonce-000000000001",
            issuedAtSec = 1800000000,
            needTunnelToken = true
        )
        assertEquals(
            listOf(
                "AGT_NODE_ACTIVATION_1",
                "activate",
                "agt-1234abcd",
                "a".repeat(64),
                "QUJD",
                "nonce-000000000001",
                "1800000000",
                "1",
                "-"
            ).joinToString("\n"),
            request.canonical()
        )
    }

    @Test
    fun fingerprintMatchesPublicKey() {
        val publicKey = DeviceIdentity.derivePublicKey(seed)
        val fingerprint = NodeActivation.fingerprint(publicKey)
        assertTrue(NodeActivation.isFingerprint(fingerprint))
        assertEquals(fingerprint, NodeActivation.fingerprint(publicKey.copyOf()))
    }

    private fun signedAnswer(
        status: String = "active",
        hostname: String? = "agt-abcdef012345.novamail.store",
        firebaseToken: String? = "firebase-token-value",
        firebaseExpiresAtSec: Long = 1800003600,
        tunnelToken: String? = "tunnel-token-value",
        nonce: String = "nonce-000000000001",
        deviceId: String = "agt-1234abcd",
        fingerprint: String = "abcdef0123456789".repeat(4)
    ): NodeActivation.Answer {
        val unsigned = NodeActivation.Answer(
            status = status,
            familyId = "fam_0123456789abcdef",
            deviceId = deviceId,
            fingerprint = fingerprint,
            hostname = hostname,
            firebaseToken = firebaseToken,
            firebaseExpiresAtSec = firebaseExpiresAtSec,
            tunnelToken = tunnelToken,
            nonce = nonce,
            issuedAtSec = 1800000000,
            signatureB64 = ""
        )
        val signature = DeviceIdentity.sign(
            motherSeed,
            unsigned.canonical().toByteArray(Charsets.UTF_8)
        )
        return unsigned.copy(signatureB64 = NodeActivation.encode64(signature))
    }

    private fun motherPublicKeyB64(): String =
        NodeActivation.encode64(DeviceIdentity.derivePublicKey(motherSeed))

    @Test
    fun verifiedAnswerIsAccepted() {
        val verdict = NodeActivation.verifyAnswer(
            answer = signedAnswer(),
            motherPublicKeyB64 = motherPublicKeyB64(),
            ownDeviceId = "agt-1234abcd",
            ownFingerprint = "abcdef0123456789".repeat(4),
            requestNonce = "nonce-000000000001",
            nowMs = 1800000000_000
        )
        assertTrue(verdict is NodeActivation.Verdict.Accepted)
    }

    @Test
    fun swappedTokenFailsVerification() {
        val answer = signedAnswer().copy(firebaseToken = "swapped-token")
        val verdict = NodeActivation.verifyAnswer(
            answer = answer,
            motherPublicKeyB64 = motherPublicKeyB64(),
            ownDeviceId = "agt-1234abcd",
            ownFingerprint = "abcdef0123456789".repeat(4),
            requestNonce = "nonce-000000000001",
            nowMs = 1800000000_000
        )
        assertTrue(verdict is NodeActivation.Verdict.Refused)
        assertEquals(
            NodeActivation.Refusal.BAD_SIGNATURE,
            (verdict as NodeActivation.Verdict.Refused).refusal
        )
    }

    @Test
    fun wrongNonceAndWrongNodeAreRefused() {
        val wrongNonce = NodeActivation.verifyAnswer(
            answer = signedAnswer(nonce = "nonce-000000000099"),
            motherPublicKeyB64 = motherPublicKeyB64(),
            ownDeviceId = "agt-1234abcd",
            ownFingerprint = "abcdef0123456789".repeat(4),
            requestNonce = "nonce-000000000001",
            nowMs = 1800000000_000
        )
        assertEquals(
            NodeActivation.Refusal.WRONG_NONCE,
            (wrongNonce as NodeActivation.Verdict.Refused).refusal
        )
        val wrongNode = NodeActivation.verifyAnswer(
            answer = signedAnswer(deviceId = "agt-other999"),
            motherPublicKeyB64 = motherPublicKeyB64(),
            ownDeviceId = "agt-1234abcd",
            ownFingerprint = "abcdef0123456789".repeat(4),
            requestNonce = "nonce-000000000001",
            nowMs = 1800000000_000
        )
        assertEquals(
            NodeActivation.Refusal.WRONG_NODE,
            (wrongNode as NodeActivation.Verdict.Refused).refusal
        )
    }

    @Test
    fun deadKeyAndBadHostnameAreRefused() {
        val dead = NodeActivation.verifyAnswer(
            answer = signedAnswer(firebaseExpiresAtSec = 1799990000),
            motherPublicKeyB64 = motherPublicKeyB64(),
            ownDeviceId = "agt-1234abcd",
            ownFingerprint = "abcdef0123456789".repeat(4),
            requestNonce = "nonce-000000000001",
            nowMs = 1800000000_000
        )
        assertEquals(
            NodeActivation.Refusal.STALE_KEY,
            (dead as NodeActivation.Verdict.Refused).refusal
        )
        val badHost = NodeActivation.verifyAnswer(
            answer = signedAnswer(hostname = "termux.novamail.store"),
            motherPublicKeyB64 = motherPublicKeyB64(),
            ownDeviceId = "agt-1234abcd",
            ownFingerprint = "abcdef0123456789".repeat(4),
            requestNonce = "nonce-000000000001",
            nowMs = 1800000000_000
        )
        assertEquals(
            NodeActivation.Refusal.BAD_HOSTNAME,
            (badHost as NodeActivation.Verdict.Refused).refusal
        )
    }

    @Test
    fun pendingAnswerCarriesNoSecretsAndVerifies() {
        val verdict = NodeActivation.verifyAnswer(
            answer = signedAnswer(
                status = "pending",
                hostname = null,
                firebaseToken = null,
                firebaseExpiresAtSec = 0,
                tunnelToken = null
            ),
            motherPublicKeyB64 = motherPublicKeyB64(),
            ownDeviceId = "agt-1234abcd",
            ownFingerprint = "abcdef0123456789".repeat(4),
            requestNonce = "nonce-000000000001",
            nowMs = 1800000000_000
        )
        assertTrue(verdict is NodeActivation.Verdict.Accepted)
    }

    @Test
    fun renewalDecisionHealsMissingAndDamagedKeys() {
        val now = 1800000000_000
        assertTrue(NodeActivation.firebaseNeedsRenewal(null, null, now))
        assertTrue(NodeActivation.firebaseNeedsRenewal("", now + 3600_000, now))
        assertTrue(NodeActivation.firebaseNeedsRenewal("token", null, now))
        assertTrue(
            NodeActivation.firebaseNeedsRenewal("token", now + 10 * 60_000, now)
        )
        assertFalse(
            NodeActivation.firebaseNeedsRenewal("token", now + 50 * 60_000, now)
        )
    }

    @Test
    fun sleepAndBackoffStayBounded() {
        val now = 1800000000_000
        val sleep = NodeActivation.activeSleepMs(1800003600, now)
        assertTrue(sleep in NodeActivation.FAILURE_FIRST_MS..NodeActivation.ACTIVE_CHECK_CAP_MS)
        assertEquals(
            NodeActivation.FAILURE_FIRST_MS,
            NodeActivation.activeSleepMs(1799990000, now)
        )
        var backoff = NodeActivation.FAILURE_FIRST_MS
        repeat(20) { backoff = NodeActivation.nextFailureMs(backoff) }
        assertEquals(NodeActivation.FAILURE_CAP_MS, backoff)
    }

    @Test
    fun answerForAnotherFamilyOrAnotherNodeAddressIsRefused() {
        val own = "abcdef0123456789".repeat(4)
        val wrongFamily = NodeActivation.verifyAnswer(
            answer = signedAnswer(),
            motherPublicKeyB64 = motherPublicKeyB64(),
            ownDeviceId = "agt-1234abcd",
            ownFingerprint = own,
            requestNonce = "nonce-000000000001",
            nowMs = 1800000000_000,
            expectedFamilyId = "family0123456789abcdef01"
        )
        assertEquals(
            NodeActivation.Refusal.WRONG_FAMILY,
            (wrongFamily as NodeActivation.Verdict.Refused).refusal
        )
        // A hostname in node shape that belongs to another
        // node is refused, exactly like the mother address.
        val otherAddress = NodeActivation.verifyAnswer(
            answer = signedAnswer(
                hostname = "agt-0123456789ab.novamail.store"
            ),
            motherPublicKeyB64 = motherPublicKeyB64(),
            ownDeviceId = "agt-1234abcd",
            ownFingerprint = own,
            requestNonce = "nonce-000000000001",
            nowMs = 1800000000_000
        )
        assertEquals(
            NodeActivation.Refusal.BAD_HOSTNAME,
            (otherAddress as NodeActivation.Verdict.Refused).refusal
        )
        assertTrue(
            NodeActivation.isOwnNodeHostname(
                "agt-abcdef012345.novamail.store", own
            )
        )
        assertFalse(
            NodeActivation.isOwnNodeHostname(
                "termux.novamail.store", own
            )
        )
    }

    @Test
    fun tunnelTokenAskedOnlyWhenMissing() {
        assertTrue(NodeActivation.needsTunnelToken(null, null))
        assertTrue(
            NodeActivation.needsTunnelToken("token", "termux.novamail.store")
        )
        assertFalse(
            NodeActivation.needsTunnelToken(
                "token", "agt-abcdef012345.novamail.store"
            )
        )
    }
}
