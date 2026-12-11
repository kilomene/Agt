package com.novainc.agt.mesh

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.pc.PcNodeClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Socket free proof for the phone mesh core. A fake node
 * answers through the proof seam with its own signing key, so
 * greeting, trust and envelope proof are a real two party
 * exchange and never the phone agreeing with itself. */
class MeshCoreTest {

    private fun tempDir(): File =
        Files.createTempDirectory("mesh-test").toFile()

    private fun body(): JsonObject = JsonObject().apply {
        addProperty("words", "hello <family> & friends")
        addProperty("count", 3)
        add("nested", JsonObject().apply {
            addProperty("road", "wifi")
            addProperty("ready", true)
        })
    }

    @Test
    fun envelopeSignsVerifiesAndRefusesTamper() {
        val seed = ByteArray(32) { it.toByte() }
        val envelope = MeshEnvelopeCodec.sign(
            seed, "hello", "family.example", 1L,
            1_700_000_000_000L, body()
        )
        assertEquals(1, envelope.version)
        assertEquals(
            MeshProtocol.fingerprint(
                MeshProtocol.publicKeyFromSeed(seed)
            ),
            envelope.from
        )
        assertNull(MeshEnvelopeCodec.verify(envelope))

        val roundTrip = MeshEnvelope.fromJson(
            JsonParser.parseString(envelope.toJson().toString())
                .asJsonObject
        )
        assertNull(MeshEnvelopeCodec.verify(roundTrip))

        val tampered = envelope.copy(seq = 2L)
        assertNotNull(MeshEnvelopeCodec.verify(tampered))

        val wrongKind = envelope.copy(kind = "unknown")
        assertNotNull(MeshEnvelopeCodec.verify(wrongKind))

        val wrongVersion = envelope.copy(version = 2)
        assertNotNull(MeshEnvelopeCodec.verify(wrongVersion))
    }

    @Test
    fun signingBytesMatchTheComputerNodeShape() {
        val seed = ByteArray(32) { it.toByte() }
        val envelope = MeshEnvelopeCodec.sign(
            seed, "task", "node.example", 7L,
            1_700_000_000_000L, body()
        )
        val signing = String(
            MeshEnvelopeCodec.signingBytes(envelope),
            Charsets.UTF_8
        )
        assertTrue(signing.startsWith("{\"version\":1,\"kind\":\"task\""))
        assertTrue(signing.contains("\"seq\":7"))
        assertTrue(
            signing.contains(
                "hello \\u003cfamily\\u003e \\u0026 friends"
            )
        )
        assertTrue(signing.endsWith("\"signature\":\"\"}"))
    }

    @Test
    fun replayGuardRefusesSecondUse() {
        val seed = ByteArray(32) { (it + 1).toByte() }
        val envelope = MeshEnvelopeCodec.sign(
            seed, "audit", "family.example", 5L,
            1_700_000_000_000L, body()
        )
        val guard = MeshReplayGuard()
        assertNull(guard.checkAndRecord(envelope))
        assertNotNull(guard.checkAndRecord(envelope))
        val older = MeshEnvelopeCodec.sign(
            seed, "audit", "family.example", 4L,
            1_700_000_000_000L, body()
        )
        assertNotNull(guard.checkAndRecord(older))
    }

    @Test
    fun identityFamilyAndSequencePersist() {
        val dir = tempDir()
        val first = MeshStore(dir, "AGT on this phone")
        val fingerprint = first.fingerprint()
        val family = first.family()
        assertTrue(family.id.startsWith("family"))
        assertTrue(
            family.id.all { it.isLetterOrDigit() || it == '_' }
        )
        val one = first.signNext("hello", "family.example", body())
        val two = first.signNext("hello", "family.example", body())
        assertEquals(1L, one.seq)
        assertEquals(2L, two.seq)

        val second = MeshStore(dir, "AGT on this phone")
        assertEquals(fingerprint, second.fingerprint())
        assertEquals(family.id, second.family().id)
        val three = second.signNext("hello", "family.example", body())
        assertEquals(3L, three.seq)
        assertNull(MeshEnvelopeCodec.verify(three))
    }

    @Test
    fun peerTrustSurvivesLaterHello() {
        val dir = tempDir()
        val store = MeshStore(dir, "AGT on this phone")
        val peerSeed = ByteArray(32) { (it + 9).toByte() }
        val peerKey = MeshProtocol.publicKeyFromSeed(peerSeed)
        val peer = MeshPeer(
            fingerprint = MeshProtocol.fingerprint(peerKey),
            name = "Desk Computer",
            kind = "computer",
            publicKey = MeshProtocol.encode64(peerKey),
            trust = "family",
            computerName = "Desk Computer"
        )
        store.recordPeer(peer)
        store.setPeerTrust(peer.fingerprint, "guest")
        val again = store.recordPeer(
            peer.copy(lastSeenMs = 1234L)
        )
        assertEquals("guest", again.trust)
        assertEquals(1234L, again.lastSeenMs)
        assertEquals(
            "guest",
            MeshStore(dir, "AGT on this phone")
                .peer(peer.fingerprint)?.trust
        )
    }

    /** A fake computer node with its own mesh key. It answers
     * hello, trust and envelope verify, and it judges the phone
     * envelope with the shared codec and its own replay guard. */
    private class FakeNode {
        val seed = ByteArray(32) { (it + 40).toByte() }
        val publicKey = MeshProtocol.publicKeyFromSeed(seed)
        val fingerprint = MeshProtocol.fingerprint(publicKey)
        val guard = MeshReplayGuard()
        var trustOfPhone = "family"
        val methods = mutableListOf<String>()

        fun answer(
            computer: String, method: String, params: JsonObject
        ): JsonObject {
            methods += method
            return when (method) {
                "mesh.hello" -> JsonObject().apply {
                    addProperty("mesh", true)
                    addProperty("protocolVersion", 1)
                    addProperty("meshId", fingerprint)
                    addProperty(
                        "publicKey",
                        MeshProtocol.encode64(publicKey)
                    )
                    addProperty("name", "Desk Computer")
                    add("family", JsonObject().apply {
                        addProperty("id", "family.desk")
                        addProperty(
                            "name", "AGT family with the phone"
                        )
                    })
                }
                "mesh.trust.set" -> {
                    trustOfPhone = params.get("trust").asString
                    JsonObject().apply {
                        addProperty("trust", trustOfPhone)
                        addProperty(
                            "words",
                            "The paired phone now stands as " +
                                trustOfPhone + " in this family."
                        )
                    }
                }
                "mesh.envelope.verify" -> {
                    val envelope = MeshEnvelope.fromJson(
                        params.getAsJsonObject("envelope")
                    )
                    val refusal = MeshEnvelopeCodec.verify(envelope)
                        ?: guard.checkAndRecord(envelope)
                    if (refusal != null) {
                        throw MeshException(refusal)
                    }
                    JsonObject().apply {
                        addProperty("verified", true)
                        addProperty("kind", envelope.kind)
                        addProperty("from", envelope.from)
                        addProperty("seq", envelope.seq)
                    }
                }
                "mesh.family" -> JsonObject().apply {
                    add("family", JsonObject().apply {
                        addProperty("id", "family.desk")
                        addProperty(
                            "name", "AGT family with the phone"
                        )
                    })
                }
                else -> throw MeshException(
                    "That method is not known here."
                )
            }
        }
    }

    @Test
    fun helloTrustAndEnvelopeRideTheSeam() {
        val dir = tempDir()
        val store = MeshStore(File(dir, "mesh"), "AGT on this phone")
        val pc = PcNodeClient(File(dir, "pc"), "AGT on this phone")
        val node = FakeNode()
        val client = MeshClient(pc, store, "AGT on this phone") {
                computer, method, params ->
            node.answer(computer, method, params)
        }
        val jobs = MeshJobs(client, store)

        val hello = jobs.job(
            "mesh_hello",
            JsonObject().apply {
                addProperty("computer", "Desk Computer")
            }
        )
        assertFalse(hello.has("error"))
        assertEquals(
            node.fingerprint,
            hello.getAsJsonObject("peer")
                .get("fingerprint").asString
        )
        assertEquals(
            "family",
            hello.getAsJsonObject("peer").get("trust").asString
        )

        val verified = jobs.job(
            "mesh_envelope_verify",
            JsonObject().apply {
                addProperty("computer", "Desk Computer")
            }
        )
        assertFalse(verified.has("error"))
        assertTrue(
            verified.getAsJsonObject("answer")
                .get("verified").asBoolean
        )

        val trust = jobs.job(
            "mesh_trust_set",
            JsonObject().apply {
                addProperty("computer", "Desk Computer")
                addProperty("trust", "trusted")
            }
        )
        assertFalse(trust.has("error"))
        assertEquals("trusted", node.trustOfPhone)
        assertEquals(
            "trusted",
            store.peer(node.fingerprint)?.remoteTrustOfSelf
        )
        assertEquals(
            "family", store.peer(node.fingerprint)?.trust
        )

        val peerTrust = jobs.job(
            "mesh_peer_trust",
            JsonObject().apply {
                addProperty("computer", "Desk Computer")
                addProperty("trust", "guest")
            }
        )
        assertFalse(peerTrust.has("error"))
        assertEquals("guest", store.peer(node.fingerprint)?.trust)

        assertEquals(
            listOf(
                "mesh.hello", "mesh.envelope.verify",
                "mesh.trust.set"
            ),
            node.methods
        )
    }

    @Test
    fun incomingEnvelopeStandingIsJudged() {
        val dir = tempDir()
        val store = MeshStore(File(dir, "mesh"), "AGT on this phone")
        val pc = PcNodeClient(File(dir, "pc"), "AGT on this phone")
        val node = FakeNode()
        val client = MeshClient(pc, store, "AGT on this phone") {
                computer, method, params ->
            node.answer(computer, method, params)
        }

        val stranger = MeshEnvelopeCodec.sign(
            node.seed, "hello", store.fingerprint(), 1L,
            System.currentTimeMillis(), body()
        )
        val unknown = client.verifyIncoming(stranger.toJson())
        assertTrue(unknown.get("verified").asBoolean)
        assertFalse(unknown.get("accepted").asBoolean)

        client.hello("Desk Computer")
        val replayed = client.verifyIncoming(stranger.toJson())
        assertFalse(replayed.get("verified").asBoolean)

        val fresh = MeshEnvelopeCodec.sign(
            node.seed, "task", store.fingerprint(), 2L,
            System.currentTimeMillis(), body()
        )
        val accepted = client.verifyIncoming(fresh.toJson())
        assertTrue(accepted.get("verified").asBoolean)
        assertTrue(accepted.get("accepted").asBoolean)
    }

    @Test
    fun standaloneRecordIsHonestWithNoPair() {
        val dir = tempDir()
        val store = MeshStore(File(dir, "mesh"), "AGT on this phone")
        val pc = PcNodeClient(File(dir, "pc"), "AGT on this phone")
        val client = MeshClient(pc, store, "AGT on this phone")
        val record = client.localRecord()
        assertEquals(0, record.get("peerCount").asInt)
        assertEquals(0, record.get("computerCount").asInt)
        assertTrue(
            record.getAsJsonObject("family")
                .get("standalone").asBoolean
        )
        val greet = client.greetAll()
        assertEquals(0, greet.get("greeted").asInt)
    }

    @Test
    fun kindsAndTrustWordsMatchTheProtocol() {
        assertEquals(9, MeshProtocol.KINDS.size)
        assertEquals(
            listOf("family", "trusted", "guest"),
            MeshProtocol.TRUST_LEVELS
        )
        assertTrue(MeshProtocol.validKind("coordination"))
        assertFalse(MeshProtocol.validKind("unknown"))
        assertTrue(MeshJobs.JOB_KINDS.contains("mesh_hello"))
        assertTrue(MeshJobs.JOB_KINDS.contains("mesh_greet_all"))
    }
}
