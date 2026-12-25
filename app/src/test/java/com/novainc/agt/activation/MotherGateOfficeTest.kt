package com.novainc.agt.activation

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.agent.DeviceIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/**
 * Socket free proof of the mother local gate office. The
 * provisioner and Firebase minter are mocks, so no Cloudflare
 * or Firebase call leaves the test. The signed request and
 * invite shapes are the exact shapes the fleet phone client
 * already sends.
 */
class MotherGateOfficeTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private var nowSec = 1_800_000_000L
    private var nonceCounter = 0

    private val motherSeed = ByteArray(32) { (it + 11).toByte() }
    private val otherMotherSeed = ByteArray(32) { (it + 71).toByte() }
    private val familyId = "family_12345678"

    private class FakeProvisioner : FleetProvisioner {
        val ensured = mutableListOf<MotherGateNode>()
        val revoked = mutableListOf<MotherGateNode>()
        var failNextEnsure = false

        override fun ensure(node: MotherGateNode): ProvisionedTunnel {
            ensured.add(node)
            if (failNextEnsure) {
                failNextEnsure = false
                throw IllegalStateException("mock tunnel failure")
            }
            return ProvisionedTunnel(
                tunnelId = node.tunnelId
                    ?: "tun-" + node.fingerprint.take(12),
                token = "tunnel-secret-value"
            )
        }

        override fun revoke(node: MotherGateNode) {
            revoked.add(node)
        }
    }

    private class FakeMinter : FirebaseMinter {
        val mintedFor = mutableListOf<String>()

        override fun mint(
            deviceId: String,
            familyId: String,
            fingerprint: String,
            nowSec: Long
        ): MintedFirebase {
            mintedFor.add(deviceId)
            return MintedFirebase(
                token = "firebase-secret-value",
                expiresAtSec = nowSec + 3600
            )
        }
    }

    private data class TestNode(
        val seed: ByteArray,
        val deviceId: String
    ) {
        val publicKey: ByteArray =
            DeviceIdentity.derivePublicKey(seed)
        val publicKeyB64: String = NodeActivation.encode64(publicKey)
        val fingerprint: String =
            NodeActivation.fingerprint(publicKey)
    }

    private fun motherIdentity(seed: ByteArray = motherSeed): DeviceIdentity {
        // DeviceIdentity normally loads its seed from app
        // private storage through an Android Context. Unit
        // tests seed the same private cache fields directly so
        // the real signing code runs with no Android runtime.
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val identity = unsafeClass
            .getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, DeviceIdentity::class.java)
            as DeviceIdentity
        val seedField = DeviceIdentity::class.java
            .getDeclaredField("cachedSeed")
        seedField.isAccessible = true
        seedField.set(identity, seed.copyOf())
        val publicField = DeviceIdentity::class.java
            .getDeclaredField("cachedPublicKey")
        publicField.isAccessible = true
        publicField.set(
            identity,
            DeviceIdentity.derivePublicKey(seed)
        )
        return identity
    }

    private fun office(
        provisioner: FakeProvisioner = FakeProvisioner(),
        minter: FakeMinter = FakeMinter(),
        enabled: Boolean = true,
        registryName: String = "registry.json"
    ): MotherGateOffice = MotherGateOffice(
        identity = motherIdentity(),
        registryFile = File(temporaryFolder.root, registryName),
        enabled = { enabled },
        provisioner = provisioner,
        firebaseMinter = minter,
        nowMs = { nowSec * 1000 }
    )

    private fun node(number: Int): TestNode = TestNode(
        seed = ByteArray(32) { (it + number * 37 + 3).toByte() },
        deviceId = "agt-node" + number.toString().padStart(4, '0')
    )

    private fun freshNonce(prefix: String): String {
        nonceCounter += 1
        return prefix + "-" +
            nonceCounter.toString().padStart(12, '0')
    }

    private fun invite(
        invitee: TestNode,
        expiresAtSec: Long = nowSec + 600,
        signerSeed: ByteArray = motherSeed,
        presentedSeed: ByteArray = signerSeed,
        inviteFamilyId: String = familyId,
        nonce: String = freshNonce("invite")
    ): NodeActivation.Invite {
        val signerPublic = DeviceIdentity.derivePublicKey(signerSeed)
        val presentedPublic =
            DeviceIdentity.derivePublicKey(presentedSeed)
        val unsigned = NodeActivation.Invite(
            familyId = inviteFamilyId,
            inviterFingerprint =
                NodeActivation.fingerprint(signerPublic),
            inviteeFingerprint = invitee.fingerprint,
            expiresAtSec = expiresAtSec,
            nonce = nonce,
            inviterPublicKeyB64 =
                NodeActivation.encode64(presentedPublic)
        )
        val signature = DeviceIdentity.sign(
            signerSeed,
            unsigned.canonical().toByteArray(Charsets.UTF_8)
        )
        return unsigned.copy(
            signatureB64 = NodeActivation.encode64(signature)
        )
    }

    private fun activationBody(
        node: TestNode,
        kind: String = "activate",
        invite: NodeActivation.Invite? = null,
        needTunnelToken: Boolean = true,
        issuedAtSec: Long = nowSec,
        nonce: String = freshNonce("request"),
        deviceId: String = node.deviceId,
        signerSeed: ByteArray = node.seed
    ): String {
        val inviteJson = invite?.let {
            FleetEnrollment.inviteJson(it)
        }
        val request = NodeActivation.Request(
            kind = kind,
            deviceId = deviceId,
            fingerprint = node.fingerprint,
            publicKeyB64 = node.publicKeyB64,
            nonce = nonce,
            issuedAtSec = issuedAtSec,
            needTunnelToken = needTunnelToken,
            inviteJson = inviteJson
        )
        val signature = DeviceIdentity.sign(
            signerSeed,
            request.canonical().toByteArray(Charsets.UTF_8)
        )
        val body = JsonObject().apply {
            addProperty("v", 1)
            addProperty("kind", kind)
            addProperty("deviceId", deviceId)
            addProperty("fingerprint", node.fingerprint)
            addProperty("publicKey", node.publicKeyB64)
            addProperty("nonce", nonce)
            addProperty("issuedAt", issuedAtSec)
            addProperty("needTunnelToken", needTunnelToken)
            if (inviteJson != null) {
                add("invite", JsonParser.parseString(inviteJson))
            }
            addProperty(
                "signature",
                NodeActivation.encode64(signature)
            )
        }
        return body.toString()
    }

    private fun authorityBody(
        action: String,
        subject: TestNode? = null,
        signerSeed: ByteArray = motherSeed,
        signerFingerprint: String =
            NodeActivation.fingerprint(
                DeviceIdentity.derivePublicKey(signerSeed)
            ),
        nonce: String = freshNonce("authority")
    ): String {
        val signerPublic = DeviceIdentity.derivePublicKey(signerSeed)
        val canonical = when (action) {
            "approve" -> NodeActivation.approveCanonical(
                familyId,
                signerFingerprint,
                subject!!.fingerprint,
                nonce,
                nowSec
            )
            "pending" -> NodeActivation.pendingCanonical(
                familyId,
                signerFingerprint,
                nonce,
                nowSec
            )
            "revoke" -> listOf(
                "AGT_FAMILY_REVOKE_1",
                familyId,
                signerFingerprint,
                subject!!.fingerprint,
                nonce,
                nowSec.toString()
            ).joinToString("\n")
            else -> error("unknown action")
        }
        val signature = DeviceIdentity.sign(
            signerSeed,
            canonical.toByteArray(Charsets.UTF_8)
        )
        val signerField = when (action) {
            "approve" -> "approverFingerprint"
            "pending" -> "requesterFingerprint"
            else -> "adminFingerprint"
        }
        val keyField = when (action) {
            "approve" -> "approverPublicKey"
            "pending" -> "requesterPublicKey"
            else -> "adminPublicKey"
        }
        return JsonObject().apply {
            addProperty("v", 1)
            addProperty("familyId", familyId)
            addProperty(signerField, signerFingerprint)
            addProperty(
                keyField,
                NodeActivation.encode64(signerPublic)
            )
            if (subject != null) {
                addProperty("subjectFingerprint", subject.fingerprint)
            }
            addProperty("nonce", nonce)
            addProperty("issuedAt", nowSec)
            addProperty(
                "signature",
                NodeActivation.encode64(signature)
            )
        }.toString()
    }

    private fun json(text: String): JsonObject =
        JsonParser.parseString(text).asJsonObject

    private fun activateWithInvite(
        office: MotherGateOffice,
        node: TestNode,
        invite: NodeActivation.Invite = invite(node),
        needTunnelToken: Boolean = true
    ): Pair<Int, String> = office.handle(
        "/fleet/activate",
        activationBody(
            node = node,
            invite = invite,
            needTunnelToken = needTunnelToken
        )
    )

    @Test
    fun inviteActivationSucceedsAndReplayIsRefused() {
        val provisioner = FakeProvisioner()
        val minter = FakeMinter()
        val office = office(provisioner, minter)
        val joining = node(1)
        val invite = invite(joining)
        val body = activationBody(joining, invite = invite)

        val (status, answerText) = office.handle("/fleet/activate", body)
        assertEquals(200, status)
        val answer = json(answerText)
        assertEquals("active", answer.get("status").asString)
        assertEquals(familyId, answer.get("familyId").asString)
        assertEquals(
            NodeActivation.expectedHostname(joining.fingerprint),
            answer.get("hostname").asString
        )
        assertEquals(
            "firebase-secret-value",
            answer.get("firebaseToken").asString
        )
        assertEquals(
            "tunnel-secret-value",
            answer.get("tunnelToken").asString
        )
        assertEquals(1, provisioner.ensured.size)
        assertEquals(
            NodeActivation.expectedHostname(joining.fingerprint),
            provisioner.ensured[0].hostname
        )
        assertEquals(listOf(joining.deviceId), minter.mintedFor)

        val parsedAnswer = NodeActivation.Answer(
            status = answer.get("status").asString,
            familyId = answer.get("familyId").asString,
            deviceId = answer.get("deviceId").asString,
            fingerprint = answer.get("fingerprint").asString,
            hostname = answer.get("hostname").asString,
            firebaseToken = answer.get("firebaseToken").asString,
            firebaseExpiresAtSec =
                answer.get("firebaseExpiresAt").asLong,
            tunnelToken = answer.get("tunnelToken").asString,
            nonce = answer.get("nonce").asString,
            issuedAtSec = answer.get("issuedAt").asLong,
            signatureB64 = answer.get("signature").asString
        )
        val verdict = NodeActivation.verifyAnswer(
            answer = parsedAnswer,
            motherPublicKeyB64 = NodeActivation.encode64(
                DeviceIdentity.derivePublicKey(motherSeed)
            ),
            ownDeviceId = joining.deviceId,
            ownFingerprint = joining.fingerprint,
            requestNonce = parsedAnswer.nonce,
            nowMs = nowSec * 1000,
            expectedFamilyId = familyId
        )
        assertTrue(verdict is NodeActivation.Verdict.Accepted)

        val registryText = File(
            temporaryFolder.root,
            "registry.json"
        ).readText()
        assertTrue(registryText.contains("usedInviteNonces"))
        assertFalse(registryText.contains("tunnel-secret-value"))
        assertFalse(registryText.contains("firebase-secret-value"))

        val exactReplay = office.handle("/fleet/activate", body)
        assertEquals(409, exactReplay.first)
        assertTrue(exactReplay.second.contains("nonce already used"))

        val inviteReplay = office.handle(
            "/fleet/activate",
            activationBody(joining, invite = invite)
        )
        assertEquals(403, inviteReplay.first)
        assertTrue(inviteReplay.second.contains("invite already used"))
        assertEquals(1, provisioner.ensured.size)
    }

    @Test
    fun expiredAndTooLongLivedInvitesAreRefused() {
        val provisioner = FakeProvisioner()
        val office = office(provisioner)
        val joining = node(2)

        val expired = activateWithInvite(
            office,
            joining,
            invite(joining, expiresAtSec = nowSec - 1)
        )
        assertEquals(403, expired.first)
        assertTrue(expired.second.contains("invite expired"))

        val tooLong = activateWithInvite(
            office,
            joining,
            invite(joining, expiresAtSec = nowSec + 721)
        )
        assertEquals(403, tooLong.first)
        assertTrue(tooLong.second.contains("invite life too long"))
        assertEquals(0, provisioner.ensured.size)
    }

    @Test
    fun wrongMotherAndWrongPresentedKeyAreRefused() {
        val provisioner = FakeProvisioner()
        val office = office(provisioner)
        val joining = node(3)

        val wrongMother = activateWithInvite(
            office,
            joining,
            invite(joining, signerSeed = otherMotherSeed)
        )
        assertEquals(403, wrongMother.first)
        assertTrue(wrongMother.second.contains("wrong mother"))

        val wrongPresentedKey = activateWithInvite(
            office,
            joining,
            invite(
                joining,
                signerSeed = motherSeed,
                presentedSeed = otherMotherSeed
            )
        )
        assertEquals(403, wrongPresentedKey.first)
        assertTrue(
            wrongPresentedKey.second.contains(
                "mother key does not match"
            )
        )
        assertEquals(0, provisioner.ensured.size)
    }

    @Test
    fun inviteForAnotherPhoneIsRefused() {
        val provisioner = FakeProvisioner()
        val office = office(provisioner)
        val named = node(4)
        val presenting = node(5)

        val result = office.handle(
            "/fleet/activate",
            activationBody(presenting, invite = invite(named))
        )
        assertEquals(403, result.first)
        assertTrue(result.second.contains("invite names another phone"))
        assertEquals(0, provisioner.ensured.size)
    }

    @Test
    fun pendingCarriesNoSecretsThenLocalApproveActivates() {
        val provisioner = FakeProvisioner()
        val office = office(provisioner)
        val joining = node(6)

        val pending = office.handle(
            "/fleet/activate",
            activationBody(joining)
        )
        assertEquals(200, pending.first)
        val pendingAnswer = json(pending.second)
        assertEquals("pending", pendingAnswer.get("status").asString)
        assertFalse(pendingAnswer.has("firebaseToken"))
        assertFalse(pendingAnswer.has("tunnelToken"))
        assertFalse(pendingAnswer.has("hostname"))
        assertEquals(0, provisioner.ensured.size)
        assertEquals(
            listOf(joining.fingerprint to joining.deviceId),
            office.localPending()
        )

        assertTrue(office.localApprove(joining.fingerprint, familyId))
        assertTrue(office.localPending().isEmpty())

        val active = office.handle(
            "/fleet/activate",
            activationBody(joining)
        )
        assertEquals(200, active.first)
        assertEquals(
            "active",
            json(active.second).get("status").asString
        )
        assertEquals(1, provisioner.ensured.size)
    }

    @Test
    fun signedPendingApproveAndRevokeWork() {
        val provisioner = FakeProvisioner()
        val office = office(provisioner)
        val joining = node(7)

        val pending = office.handle(
            "/fleet/activate",
            activationBody(joining)
        )
        assertEquals(200, pending.first)

        val listed = office.handle(
            "/fleet/pending",
            authorityBody("pending")
        )
        assertEquals(200, listed.first)
        assertTrue(listed.second.contains(joining.fingerprint))
        assertFalse(listed.second.contains("firebase-secret-value"))
        assertFalse(listed.second.contains("tunnel-secret-value"))

        val approved = office.handle(
            "/fleet/approve",
            authorityBody("approve", subject = joining)
        )
        assertEquals(200, approved.first)
        assertTrue(office.localPending().isEmpty())

        val active = office.handle(
            "/fleet/activate",
            activationBody(joining)
        )
        assertEquals(200, active.first)

        val revoked = office.handle(
            "/fleet/revoke",
            authorityBody("revoke", subject = joining)
        )
        assertEquals(200, revoked.first)
        assertEquals(1, provisioner.revoked.size)
        assertEquals(
            "tun-" + joining.fingerprint.take(12),
            provisioner.revoked[0].tunnelId
        )

        val renewAfterRevoke = office.handle(
            "/fleet/renew",
            activationBody(joining, kind = "renew")
        )
        assertEquals(403, renewAfterRevoke.first)
        assertTrue(renewAfterRevoke.second.contains("node revoked"))
    }

    @Test
    fun localRevokeStopsRenewalAndCallsProvisioner() {
        val provisioner = FakeProvisioner()
        val office = office(provisioner)
        val joining = node(8)
        assertEquals(200, activateWithInvite(office, joining).first)

        assertTrue(office.localRevoke(joining.fingerprint, familyId))
        assertEquals(1, provisioner.revoked.size)
        assertEquals(
            NodeActivation.expectedHostname(joining.fingerprint),
            provisioner.revoked[0].hostname
        )

        val renew = office.handle(
            "/fleet/renew",
            activationBody(joining, kind = "renew")
        )
        assertEquals(403, renew.first)
        assertTrue(renew.second.contains("node revoked"))
    }

    @Test
    fun renewalWithholdsTunnelTokenUnlessRequested() {
        val provisioner = FakeProvisioner()
        val office = office(provisioner)
        val joining = node(9)
        val first = activateWithInvite(
            office,
            joining,
            needTunnelToken = false
        )
        assertEquals(200, first.first)
        assertFalse(json(first.second).has("tunnelToken"))

        val renewWithoutToken = office.handle(
            "/fleet/renew",
            activationBody(
                joining,
                kind = "renew",
                needTunnelToken = false
            )
        )
        assertEquals(200, renewWithoutToken.first)
        val renewAnswer = json(renewWithoutToken.second)
        assertEquals("active", renewAnswer.get("status").asString)
        assertEquals(
            "firebase-secret-value",
            renewAnswer.get("firebaseToken").asString
        )
        assertFalse(renewAnswer.has("tunnelToken"))
        assertFalse(renewAnswer.has("tunnelId"))

        val renewWithToken = office.handle(
            "/fleet/renew",
            activationBody(
                joining,
                kind = "renew",
                needTunnelToken = true
            )
        )
        assertEquals(200, renewWithToken.first)
        assertEquals(
            "tunnel-secret-value",
            json(renewWithToken.second).get("tunnelToken").asString
        )
        assertEquals(3, provisioner.ensured.size)
        assertEquals(
            "tun-" + joining.fingerprint.take(12),
            provisioner.ensured[2].tunnelId
        )
    }

    @Test
    fun provisioningFailureDoesNotBurnInvite() {
        val provisioner = FakeProvisioner()
        val office = office(provisioner)
        val joining = node(10)
        val invite = invite(joining)
        provisioner.failNextEnsure = true

        val failed = office.handle(
            "/fleet/activate",
            activationBody(joining, invite = invite)
        )
        assertEquals(500, failed.first)
        assertTrue(failed.second.contains("tunnel setup failed"))
        assertFalse(failed.second.contains("mock tunnel failure"))

        val registryAfterFailure = File(
            temporaryFolder.root,
            "registry.json"
        ).readText()
        assertFalse(
            registryAfterFailure.contains(invite.nonce)
        )

        val retry = office.handle(
            "/fleet/activate",
            activationBody(joining, invite = invite)
        )
        assertEquals(200, retry.first)
        assertEquals(
            "active",
            json(retry.second).get("status").asString
        )
        assertEquals(2, provisioner.ensured.size)
    }

    @Test
    fun staleBadSignatureAndDeviceBindingAreRefused() {
        val office = office()
        val joining = node(11)
        assertEquals(200, activateWithInvite(office, joining).first)

        val stale = office.handle(
            "/fleet/renew",
            activationBody(
                joining,
                kind = "renew",
                issuedAtSec = nowSec - 301
            )
        )
        assertEquals(400, stale.first)
        assertTrue(stale.second.contains("stale request"))

        val badSignature = office.handle(
            "/fleet/renew",
            activationBody(
                joining,
                kind = "renew",
                signerSeed = node(12).seed
            )
        )
        assertEquals(401, badSignature.first)
        assertTrue(badSignature.second.contains("signature refused"))

        val other = node(13)
        val deviceClash = office.handle(
            "/fleet/activate",
            activationBody(
                other,
                invite = invite(other),
                deviceId = joining.deviceId
            )
        )
        assertEquals(409, deviceClash.first)
        assertTrue(
            deviceClash.second.contains(
                "device id belongs to another node"
            )
        )
    }

    @Test
    fun disabledOfficeAndUnknownPathRefusePlainly() {
        val joining = node(14)
        val disabled = office(enabled = false)
        val refused = disabled.handle(
            "/fleet/activate",
            activationBody(joining, invite = invite(joining))
        )
        assertEquals(403, refused.first)
        assertTrue(refused.second.contains("gate office disabled"))
        assertTrue(disabled.localPending().isEmpty())
        assertFalse(disabled.localApprove(joining.fingerprint, familyId))
        assertFalse(disabled.localRevoke(joining.fingerprint, familyId))

        val enabledOffice = office(registryName = "other.json")
        val unknown = enabledOffice.handle("/fleet/nope", "{}")
        assertEquals(404, unknown.first)
    }

    @Test
    fun firebaseMinterSignsCustomTokenClaims() {
        val keyPair = KeyPairGenerator.getInstance("RSA")
            .apply { initialize(2048) }
            .generateKeyPair()
        val privateKeyPem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray())
                .encodeToString(keyPair.private.encoded) +
            "\n-----END PRIVATE KEY-----\n"
        val serviceAccount = JsonObject().apply {
            addProperty(
                "client_email",
                "fleet@example.iam.gserviceaccount.com"
            )
            addProperty("private_key", privateKeyPem)
        }.toString()
        val joining = node(15)
        val minter = FirebaseServiceAccountMinter { name ->
            assertEquals("firebase-service-account", name)
            serviceAccount
        }
        val minted = minter.mint(
            deviceId = joining.deviceId,
            familyId = familyId,
            fingerprint = joining.fingerprint,
            nowSec = nowSec
        )
        assertEquals(nowSec + 3600, minted.expiresAtSec)
        val parts = minted.token.split(".")
        assertEquals(3, parts.size)
        val header = json(
            String(
                Base64.getUrlDecoder().decode(parts[0]),
                Charsets.UTF_8
            )
        )
        assertEquals("RS256", header.get("alg").asString)
        val payload = json(
            String(
                Base64.getUrlDecoder().decode(parts[1]),
                Charsets.UTF_8
            )
        )
        assertEquals(joining.deviceId, payload.get("uid").asString)
        assertEquals(nowSec, payload.get("iat").asLong)
        assertEquals(nowSec + 3600, payload.get("exp").asLong)
        val claims = payload.getAsJsonObject("claims")
        assertTrue(claims.get("agt").asBoolean)
        assertEquals(familyId, claims.get("family").asString)
        assertEquals(
            joining.fingerprint,
            claims.get("node").asString
        )
        val verifier = Signature.getInstance("SHA256withRSA")
        verifier.initVerify(keyPair.public)
        verifier.update(
            (parts[0] + "." + parts[1]).toByteArray(Charsets.UTF_8)
        )
        assertTrue(
            verifier.verify(
                Base64.getUrlDecoder().decode(parts[2])
            )
        )
        assertFalse(minted.token.contains("PRIVATE KEY"))
    }
}
