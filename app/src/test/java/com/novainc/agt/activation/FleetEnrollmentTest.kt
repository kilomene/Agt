package com.novainc.agt.activation

import com.novainc.agt.agent.DeviceIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Socket free proof of the Join fleet enrollment code on the
 * joining phone. Expiry, replay, wrong mother, revoked mother,
 * wrong phone and bad signature all refuse before anything is
 * stored. The mother gate repeats the checks with its registry and
 * burns the nonce globally, proven in the provisioning tests.
 */
class FleetEnrollmentTest {

    private val motherSeed = ByteArray(32) { (it + 41).toByte() }
    private val freshSeed = ByteArray(32) { (it + 71).toByte() }
    private val otherSeed = ByteArray(32) { (it + 131).toByte() }
    private val now = 1_800_000_000L
    private val familyId = "family0123456789abcdef01"

    private fun fingerprint(seed: ByteArray): String =
        NodeActivation.fingerprint(DeviceIdentity.derivePublicKey(seed))

    private fun invite(
        signerSeed: ByteArray = motherSeed,
        inviteeSeed: ByteArray = freshSeed,
        expiresAt: Long = now + 600,
        nonce: String = "enroll-nonce-00001",
        signSeed: ByteArray = signerSeed
    ): NodeActivation.Invite {
        val unsigned = NodeActivation.Invite(
            familyId = familyId,
            inviterFingerprint = fingerprint(signerSeed),
            inviteeFingerprint = fingerprint(inviteeSeed),
            expiresAtSec = expiresAt,
            nonce = nonce
        )
        return unsigned.copy(
            signatureB64 = NodeActivation.encode64(
                DeviceIdentity.sign(
                    signSeed,
                    unsigned.canonical().toByteArray(Charsets.UTF_8)
                )
            )
        )
    }

    private fun code(
        invite: NodeActivation.Invite = invite(),
        motherSeedForKey: ByteArray = motherSeed
    ): String = FleetEnrollment.makeCode(
        invite,
        DeviceIdentity.derivePublicKey(motherSeedForKey)
    )

    private fun judge(
        raw: String,
        ownSeed: ByteArray = freshSeed,
        at: Long = now,
        expectedMother: String? = null,
        used: Set<String> = emptySet(),
        revoked: Set<String> = emptySet()
    ): FleetEnrollment.Result = FleetEnrollment.validate(
        raw = raw,
        ownFingerprint = fingerprint(ownSeed),
        nowSeconds = at,
        expectedMotherFingerprint = expectedMother,
        usedNonces = used,
        revokedMotherFingerprints = revoked
    )

    private fun refusalOf(
        result: FleetEnrollment.Result
    ): FleetEnrollment.Refusal {
        assertTrue(result is FleetEnrollment.Result.Refused)
        return (result as FleetEnrollment.Result.Refused).refusal
    }

    @Test
    fun trueEnrollmentCodePassesForTheNamedPhoneOnly() {
        val result = judge(code())
        assertTrue(result is FleetEnrollment.Result.Accepted)
        val accepted = (result as FleetEnrollment.Result.Accepted).code
        assertEquals(fingerprint(motherSeed), accepted.motherFingerprint)
        assertEquals(familyId, accepted.familyId)
        assertEquals(
            fingerprint(freshSeed),
            accepted.invite.inviteeFingerprint
        )
        // The stored invite is the one fixed spelling the
        // activation request hashes and the mother gate rehashes.
        assertTrue(
            accepted.inviteJson.startsWith(
                "{\"familyId\":\"" + familyId +
                    "\",\"inviterFingerprint\":\""
            )
        )
        // No mother address and no credential rides in the code.
        // The presented mother key rides to the mother gate, which
        // trusts it only when its hash equals the pinned
        // mother fingerprint. No hand copied key in config.
        assertTrue(
            accepted.inviteJson.contains("\"inviterPublicKey\":\"")
        )
        assertEquals(
            accepted.motherPublicKeyB64,
            accepted.invite.inviterPublicKeyB64
        )
        assertFalse(accepted.inviteJson.contains("\"hostname\""))
        assertFalse(accepted.inviteJson.contains("\"tunnelToken\""))
        assertFalse(accepted.inviteJson.contains("\"firebaseToken\""))
    }

    @Test
    fun expiredAndTooLongLivedCodesAreRefused() {
        assertEquals(
            FleetEnrollment.Refusal.EXPIRED,
            refusalOf(judge(code(invite(expiresAt = now))))
        )
        assertEquals(
            FleetEnrollment.Refusal.EXPIRED,
            refusalOf(judge(code(), at = now + 600))
        )
        assertEquals(
            FleetEnrollment.Refusal.TOO_LONG_LIVED,
            refusalOf(judge(code(invite(expiresAt = now + 3600))))
        )
    }

    @Test
    fun replayedNonceIsRefusedOnThisPhone() {
        assertEquals(
            FleetEnrollment.Refusal.REPLAYED,
            refusalOf(judge(code(), used = setOf("enroll-nonce-00001")))
        )
    }

    @Test
    fun wrongMotherAndRevokedMotherAreRefused() {
        assertEquals(
            FleetEnrollment.Refusal.WRONG_MOTHER,
            refusalOf(
                judge(
                    code(),
                    expectedMother = fingerprint(otherSeed)
                )
            )
        )
        assertEquals(
            FleetEnrollment.Refusal.REVOKED_MOTHER,
            refusalOf(
                judge(
                    code(),
                    revoked = setOf(fingerprint(motherSeed))
                )
            )
        )
        // A code signed by a stranger mother is a true code
        // for that stranger, and the pinned mother check is
        // what refuses it here. The mother gate pin refuses it
        // there as the wrong mother.
        val strangerCode = code(
            invite(signerSeed = otherSeed),
            motherSeedForKey = otherSeed
        )
        assertEquals(
            FleetEnrollment.Refusal.WRONG_MOTHER,
            refusalOf(
                judge(
                    strangerCode,
                    expectedMother = fingerprint(motherSeed)
                )
            )
        )
    }

    @Test
    fun wrongPhoneOwnCodeAndBadSignatureAreRefused() {
        assertEquals(
            FleetEnrollment.Refusal.WRONG_PHONE,
            refusalOf(judge(code(), ownSeed = otherSeed))
        )
        assertEquals(
            FleetEnrollment.Refusal.OWN_CODE,
            refusalOf(judge(code(), ownSeed = motherSeed))
        )
        assertEquals(
            FleetEnrollment.Refusal.BAD_SIGNATURE,
            refusalOf(judge(code(invite(signSeed = otherSeed))))
        )
    }

    @Test
    fun swappedMotherKeyIsRefused() {
        val parts = code().split(".")
        val envelope = String(
            Base64.getUrlDecoder().decode(parts[1]),
            Charsets.UTF_8
        )
        val motherKey = NodeActivation.encode64(
            DeviceIdentity.derivePublicKey(motherSeed)
        )
        val otherKey = NodeActivation.encode64(
            DeviceIdentity.derivePublicKey(otherSeed)
        )
        val swapped = FleetEnrollment.SCHEME + "." +
            Base64.getUrlEncoder().withoutPadding().encodeToString(
                envelope.replace(motherKey, otherKey)
                    .toByteArray(Charsets.UTF_8)
            )
        assertEquals(
            FleetEnrollment.Refusal.MOTHER_KEY_MISMATCH,
            refusalOf(judge(swapped))
        )
    }

    @Test
    fun foreignCodesAreRefusedPlainly() {
        for (raw in listOf(
            "https://example.com/join",
            "AGT_FAMILY_PAIRING_1.abc.def",
            "just some words",
            ""
        )) {
            assertEquals(
                FleetEnrollment.Refusal.NOT_ENROLLMENT,
                refusalOf(judge(raw))
            )
        }
    }

    @Test
    fun ownHostnameDerivesFromOwnFingerprintOnly() {
        val fresh = fingerprint(freshSeed)
        val own = NodeActivation.expectedHostname(fresh)
        assertTrue(NodeActivation.isOwnNodeHostname(own, fresh))
        // The mother address and another node address both
        // fail the own address check, in every shape.
        assertFalse(
            NodeActivation.isOwnNodeHostname(
                "termux.novamail.store", fresh
            )
        )
        assertFalse(
            NodeActivation.isOwnNodeHostname(
                NodeActivation.expectedHostname(
                    fingerprint(motherSeed)
                ),
                fresh
            )
        )
        // A lengthened label on a collision still belongs to
        // this node when it stays a fingerprint prefix.
        val longer = NodeActivation.hostnameForLabel(
            NodeActivation.labelForFingerprint(fresh, 16)
        )
        assertTrue(NodeActivation.isOwnNodeHostname(longer, fresh))
    }
}
