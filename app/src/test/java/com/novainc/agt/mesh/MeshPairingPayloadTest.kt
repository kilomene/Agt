package com.novainc.agt.mesh

import com.novainc.agt.agent.DeviceIdentity
import com.novainc.agt.features.FeatureGrammar
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Family pairing code proof. Pure and socket free. Every case
 * runs the same validator the scan screen runs, with fixed keys
 * and a fixed clock, so a pass here is the door itself holding.
 */
class MeshPairingPayloadTest {

    private val now = 1_800_000_000L
    private val peerSeed = ByteArray(32) { (it + 3).toByte() }
    private val ownSeed = ByteArray(32) { (it + 90).toByte() }
    private val peerPublic = DeviceIdentity.derivePublicKey(peerSeed)
    private val ownPublic = DeviceIdentity.derivePublicKey(ownSeed)
    private val ownFingerprint =
        MeshPairingPayload.fingerprintOf(ownPublic)
    private val nonce = ByteArray(16) { (it * 7 + 1).toByte() }

    private fun peerCode(
        familyId: String = "",
        nodeName: String = "Studio PC",
        at: Long = now,
        publicKey: ByteArray = peerPublic,
        seed: ByteArray = peerSeed
    ): String = MeshPairingPayload.makeCode(
        familyId = familyId,
        nodeName = nodeName,
        publicKey = publicKey,
        nowSeconds = at,
        nonce = nonce,
        sign = { DeviceIdentity.sign(seed, it) }
    )

    private fun judge(
        raw: String,
        at: Long = now,
        ownFamilyId: String = ""
    ): MeshPairingPayload.Result = MeshPairingPayload.validate(
        raw = raw,
        nowSeconds = at,
        ownFamilyId = ownFamilyId,
        ownFingerprint = ownFingerprint
    )

    private fun refusalOf(result: MeshPairingPayload.Result):
        MeshPairingPayload.Refusal {
        assertTrue(result is MeshPairingPayload.Result.Refused)
        return (result as MeshPairingPayload.Result.Refused).refusal
    }

    @Test
    fun trueFamilyCodePassesWithIdentityIntact() {
        val result = judge(peerCode())
        assertTrue(result is MeshPairingPayload.Result.Accepted)
        val peer = (result as MeshPairingPayload.Result.Accepted).peer
        assertEquals("Studio PC", peer.nodeName)
        assertEquals(
            MeshPairingPayload.fingerprintOf(peerPublic),
            peer.fingerprint
        )
        assertEquals(peer.fingerprint.take(32), peer.nodeId)
        assertTrue(peer.publicKey.contentEquals(peerPublic))
        assertEquals(now + 600, peer.expiresAt)
    }

    @Test
    fun boundCodePassesInsideTheSameFamily() {
        val result = judge(
            peerCode(familyId = "nova_family_01"),
            ownFamilyId = "nova_family_01"
        )
        assertTrue(result is MeshPairingPayload.Result.Accepted)
    }

    @Test
    fun everyOtherCodeIsRefusedPlainly() {
        val foreign = listOf(
            "https://example.com/pair",
            "http://192.168.1.4:8080",
            "WIFI:T:WPA;S:HomeNet;P:secret;;",
            "BEGIN:VCARD\nFN:Someone\nEND:VCARD",
            "bitcoin:bc1qexample",
            "agt://screen/extension",
            "just some words",
            "",
            "AGT_FAMILY_PAIRING_2.abc.def"
        )
        for (raw in foreign) {
            assertEquals(
                raw,
                MeshPairingPayload.Refusal.NOT_FAMILY,
                refusalOf(judge(raw))
            )
        }
    }

    @Test
    fun refusalWordsCarryNoLinkAndNoPromise() {
        for (refusal in MeshPairingPayload.Refusal.entries) {
            assertTrue(refusal.message.contains("Nothing"))
            assertTrue(!refusal.message.contains("http"))
            assertTrue(!refusal.message.contains("-"))
        }
    }

    @Test
    fun expiredCodeIsRefused() {
        val code = peerCode(at = now - 601)
        assertEquals(
            MeshPairingPayload.Refusal.EXPIRED,
            refusalOf(judge(code))
        )
    }

    @Test
    fun futureCodeIsRefused() {
        val code = peerCode(at = now + 3600)
        assertEquals(
            MeshPairingPayload.Refusal.NOT_YET_VALID,
            refusalOf(judge(code))
        )
    }

    @Test
    fun tamperedBodyBreaksTheSignature() {
        val code = peerCode()
        val parts = code.split(".")
        val body = String(
            java.util.Base64.getUrlDecoder().decode(parts[1]),
            Charsets.UTF_8
        ).replace("Studio PC", "Studio PD")
        val forged = parts[0] + "." +
            MeshPairingPayload.encodeBase64Url(
                body.toByteArray(Charsets.UTF_8)
            ) + "." + parts[2]
        assertEquals(
            MeshPairingPayload.Refusal.BAD_SIGNATURE,
            refusalOf(judge(forged))
        )
    }

    @Test
    fun wrongSignerIsRefused() {
        val code = peerCode(seed = ownSeed)
        assertEquals(
            MeshPairingPayload.Refusal.BAD_SIGNATURE,
            refusalOf(judge(code))
        )
    }

    @Test
    fun fingerprintThatLiesAboutTheKeyIsRefused() {
        val body = MeshPairingPayload.canonicalBody(
            familyId = "",
            nodeName = "Studio PC",
            publicKey = peerPublic,
            issuedAt = now,
            expiresAt = now + 600,
            nonce = nonce
        ).replace(
            MeshPairingPayload.fingerprintOf(peerPublic),
            MeshPairingPayload.fingerprintOf(ownPublic)
        )
        val head = MeshPairingPayload.SCHEME + "." +
            MeshPairingPayload.encodeBase64Url(
                body.toByteArray(Charsets.UTF_8)
            )
        val code = head + "." + MeshPairingPayload.encodeBase64Url(
            DeviceIdentity.sign(peerSeed, head.toByteArray(Charsets.US_ASCII))
        )
        assertEquals(
            MeshPairingPayload.Refusal.FINGERPRINT_MISMATCH,
            refusalOf(judge(code))
        )
    }

    @Test
    fun extraBodyFieldIsRefusedAsBadShape() {
        val body = MeshPairingPayload.canonicalBody(
            familyId = "",
            nodeName = "Studio PC",
            publicKey = peerPublic,
            issuedAt = now,
            expiresAt = now + 600,
            nonce = nonce
        ).dropLast(1) + ",\"road\":\"https://example.com\"}"
        val head = MeshPairingPayload.SCHEME + "." +
            MeshPairingPayload.encodeBase64Url(
                body.toByteArray(Charsets.UTF_8)
            )
        val code = head + "." + MeshPairingPayload.encodeBase64Url(
            DeviceIdentity.sign(peerSeed, head.toByteArray(Charsets.US_ASCII))
        )
        assertEquals(
            MeshPairingPayload.Refusal.BAD_SHAPE,
            refusalOf(judge(code))
        )
    }

    @Test
    fun shortSignatureIsRefusedAsBadShape() {
        val parts = peerCode().split(".")
        val code = parts[0] + "." + parts[1] + "." +
            MeshPairingPayload.encodeBase64Url(ByteArray(12))
        assertEquals(
            MeshPairingPayload.Refusal.BAD_SHAPE,
            refusalOf(judge(code))
        )
    }

    @Test
    fun codeBoundToAnotherFamilyIsRefused() {
        assertEquals(
            MeshPairingPayload.Refusal.WRONG_FAMILY,
            refusalOf(
                judge(
                    peerCode(familyId = "other_family_9"),
                    ownFamilyId = "nova_family_01"
                )
            )
        )
        // A fresh phone with no established family may judge
        // the code, because the owner confirm tap is where it
        // adopts that family. An established phone above is
        // still refused a code from another family.
        assertTrue(
            judge(peerCode(familyId = "other_family_9"))
                is MeshPairingPayload.Result.Accepted
        )
        // A fresh phone names no family yet. The established
        // mother phone scanning it accepts the empty family
        // code, because empty means ready to join her family.
        // Refusing it was the Join fleet dead end.
        assertTrue(
            judge(
                peerCode(familyId = ""),
                ownFamilyId = "nova_family_01"
            ) is MeshPairingPayload.Result.Accepted
        )
    }

    @Test
    fun ownCodeIsRefused() {
        val code = peerCode(
            nodeName = "This Phone",
            publicKey = ownPublic,
            seed = ownSeed
        )
        assertEquals(
            MeshPairingPayload.Refusal.OWN_CODE,
            refusalOf(judge(code))
        )
    }

    @Test
    fun trustLevelsRoundTripByWireWord() {
        assertEquals(
            MeshTrustLevel.FAMILY,
            MeshTrustLevel.fromWire("family")
        )
        assertEquals(
            MeshTrustLevel.TRUSTED,
            MeshTrustLevel.fromWire("trusted")
        )
        assertEquals(
            MeshTrustLevel.GUEST,
            MeshTrustLevel.fromWire("guest")
        )
        assertEquals(null, MeshTrustLevel.fromWire("admin"))
        for (level in MeshTrustLevel.entries) {
            assertTrue(!level.meaning.contains("-"))
        }
    }

    @Test
    fun peerRecordWaitsForConfirmAndKeepsTrust() {
        val dir = Files.createTempDirectory("meshPairing").toFile()
        try {
            val store = MeshStore(File(dir, "mesh"), "AGT phone")
            val port = CoreMeshPairingPort(store, "AGT phone")
            val result = judge(peerCode())
            val peer =
                (result as MeshPairingPayload.Result.Accepted).peer
            // Judging a code alone records nothing. The record
            // exists only after the confirm path writes it.
            assertTrue(port.peers().isEmpty())
            val outcome = port.joinPeer(peer, MeshTrustLevel.GUEST)
            assertTrue(outcome.saved)
            val peers = port.peers()
            assertEquals(1, peers.size)
            assertEquals("Studio PC", peers[0].nodeName)
            assertEquals(MeshTrustLevel.GUEST, peers[0].trust)
            assertEquals(peer.fingerprint, peers[0].fingerprint)
            // Confirming again at a new level replaces, never
            // duplicates, the peer row, and the owner choice
            // stands over the earlier one.
            port.joinPeer(peer, MeshTrustLevel.FAMILY)
            assertEquals(1, port.peers().size)
            assertEquals(MeshTrustLevel.FAMILY, port.peers()[0].trust)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun extensionEmbedTargetIsInTheClosedSet() {
        assertTrue("meshPairing" in FeatureGrammar.EMBED_TARGETS)
    }
}
