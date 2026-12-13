package com.novainc.agt.mesh

import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Socket free two party proof for the one dashboard fleet
 * road. Two real MeshStore identities sign real envelopes.
 * A fake transport hands each envelope to the other service
 * door in memory. No socket opens and no reading is faked:
 * the executor records exactly which phone ran the work. */
class FleetCoreTest {

    private class Phone(
        val name: String,
        val endpoint: String,
        val trustForOther: String = "family"
    ) {
        val dir: File = Files.createTempDirectory("fleet-test").toFile()
        val store = MeshStore(dir, name)
        val queue = FleetQueueStore(dir)
        val ran = mutableListOf<String>()
        lateinit var service: FleetService
    }

    private class Road {
        val doors = mutableMapOf<String, FleetService>()
        val offline = mutableSetOf<String>()
        val transport = FleetTransport { endpoint, path, body ->
            if (endpoint in offline) {
                throw java.io.IOException("road down")
            }
            val service = doors[endpoint]
                ?: throw java.io.IOException("no door")
            val (status, answer) = when (path) {
                "/fleet/hello" -> service.handleHelloJson(body)
                "/fleet/request" -> service.handleRequestJson(body)
                "/fleet/poll" -> service.handlePollJson(body)
                "/fleet/result" -> service.handleResultJson(body)
                else -> 404 to "{\"error\":\"no door\"}"
            }
            FleetHttpResult(status, answer)
        }
    }

    private fun pair(
        road: Road,
        a: Phone,
        b: Phone,
        trustA: String = "family",
        trustB: String = "family",
        sameFamily: Boolean = true
    ) {
        if (sameFamily) {
            b.store.adoptFamily(a.store.family().id, a.store.family().name)
        }
        a.store.recordPeer(
            MeshPeer(
                fingerprint = b.store.fingerprint(),
                name = b.name,
                kind = "phone",
                publicKey = b.store.publicKeyBase64(),
                trust = trustA,
                familyId = a.store.family().id,
                familyName = a.store.family().name,
                endpoint = b.endpoint,
                appVersion = "1.7.25",
                deviceId = "agt-b",
                capabilities = FleetProtocol.CAPABILITIES
            )
        )
        b.store.recordPeer(
            MeshPeer(
                fingerprint = a.store.fingerprint(),
                name = a.name,
                kind = "phone",
                publicKey = a.store.publicKeyBase64(),
                trust = trustB,
                familyId = b.store.family().id,
                familyName = b.store.family().name,
                endpoint = a.endpoint,
                appVersion = "1.7.25",
                deviceId = "agt-a",
                capabilities = FleetProtocol.CAPABILITIES
            )
        )
    }

    private fun build(road: Road, phone: Phone) {
        phone.service = FleetService(
            store = phone.store,
            queue = phone.queue,
            ownName = phone.name,
            ownEndpoint = { phone.endpoint },
            ownAppVersion = { "1.7.25" },
            ownDeviceId = { "agt-" + phone.name.lowercase() },
            executor = FleetExecutor { operation, params, peer, _ ->
                phone.ran += operation
                JsonObject().apply {
                    addProperty("section", "overview")
                    addProperty("title", "Overview")
                    addProperty("ranOn", phone.name)
                    addProperty("from", peer.name)
                    addProperty(
                        "echo",
                        params.get("echo")?.asString ?: ""
                    )
                }
            },
            transport = road.transport
        )
        road.doors[phone.endpoint] = phone.service
    }

    private fun twoPhones(
        trustA: String = "family",
        trustB: String = "family"
    ): Triple<Road, Phone, Phone> {
        val road = Road()
        val a = Phone("Alpha", "https://alpha.example")
        val b = Phone("Beta", "https://beta.example")
        pair(road, a, b, trustA, trustB)
        build(road, a)
        build(road, b)
        return Triple(road, a, b)
    }

    @Test
    fun directRequestRunsOnSelectedPeerOnly() {
        val (_, a, b) = twoPhones()
        val outcome = a.service.request(
            b.store.fingerprint(), "overview.read",
            JsonObject().apply { addProperty("echo", "hello") }
        )
        assertTrue(outcome.message, outcome.ok)
        assertEquals(listOf("overview.read"), b.ran)
        assertTrue(a.ran.isEmpty())
        assertEquals(
            "Beta",
            outcome.result?.get("ranOn")?.asString
        )
        val peer = a.store.peer(b.store.fingerprint())
        assertEquals("Online", peer?.lastState)
        assertEquals("1.7.25", peer?.appVersion)
    }

    @Test
    fun guestRunsNothing() {
        val (_, a, b) = twoPhones(trustA = "guest", trustB = "guest")
        val outcome = a.service.request(
            b.store.fingerprint(), "overview.read"
        )
        assertFalse(outcome.ok)
        assertTrue(outcome.message.contains("Guest"))
        assertTrue(b.ran.isEmpty())
    }

    @Test
    fun trustedLimitsArePlainAndEnforced() {
        val (_, a, b) = twoPhones(trustA = "trusted", trustB = "trusted")
        val read = a.service.request(
            b.store.fingerprint(), "deployments.read"
        )
        assertTrue(read.message, read.ok)
        val restart = a.service.request(
            b.store.fingerprint(), "deployments.restart",
            JsonObject().apply {
                addProperty("deploymentId", "dep1")
            }
        )
        assertTrue(restart.message, restart.ok)
        val terminal = a.service.request(
            b.store.fingerprint(), "terminal.run",
            JsonObject().apply { addProperty("command", "pwd") },
            powerfulApproved = true
        )
        assertFalse(terminal.ok)
        assertTrue(terminal.message.contains("Trusted"))
        assertFalse(b.ran.contains("terminal.run"))
    }

    @Test
    fun powerfulWorkNeedsConfirm() {
        val (_, a, b) = twoPhones()
        val refused = a.service.request(
            b.store.fingerprint(), "terminal.run",
            JsonObject().apply { addProperty("command", "pwd") },
            powerfulApproved = false
        )
        assertFalse(refused.ok)
        assertTrue(b.ran.isEmpty())
        val landed = a.service.request(
            b.store.fingerprint(), "terminal.run",
            JsonObject().apply { addProperty("command", "pwd") },
            powerfulApproved = true
        )
        assertTrue(landed.message, landed.ok)
        assertEquals(listOf("terminal.run"), b.ran)
    }

    @Test
    fun offlineWorkQueuesThenMailboxCollectsAndResultLands() {
        val (road, a, b) = twoPhones()
        road.offline += b.endpoint
        val outcome = a.service.request(
            b.store.fingerprint(), "deployments.restart",
            JsonObject().apply {
                addProperty("deploymentId", "dep1")
            }
        )
        assertTrue(outcome.queued)
        assertTrue(b.ran.isEmpty())
        val queued = a.service.queueFor(b.store.fingerprint())
        assertEquals(1, queued.size)
        assertEquals("queued", queued[0].state)
        road.offline -= b.endpoint
        val executed = b.service.pollMailboxes()
        assertEquals(1, executed)
        assertEquals(listOf("deployments.restart"), b.ran)
        assertTrue(a.ran.isEmpty())
        val after = a.service.queueFor(b.store.fingerprint())
        assertEquals("done", after[0].state)
    }

    @Test
    fun replayedEnvelopeIsRefused() {
        val (_, a, b) = twoPhones()
        val body = JsonObject().apply {
            addProperty("fleetVersion", 1)
            addProperty("type", "request")
            addProperty("requestId", "req1")
            addProperty("nonce", "nonce1")
            addProperty("familyId", a.store.family().id)
            addProperty("operation", "overview.read")
            addProperty("powerfulApproved", false)
            addProperty(
                "expiresAtMs",
                System.currentTimeMillis() + 60_000L
            )
            add("params", JsonObject())
            add("sender", JsonObject().apply {
                addProperty("name", "Alpha")
                addProperty("endpoint", a.endpoint)
            })
        }
        val envelope = a.store.signNext(
            "task", b.store.fingerprint(), body
        )
        val raw = envelope.toJson().toString()
        val first = b.service.handleRequestJson(raw)
        assertEquals(200, first.first)
        assertEquals(1, b.ran.size)
        val replay = b.service.handleRequestJson(raw)
        assertEquals(403, replay.first)
        assertEquals(1, b.ran.size)
    }

    @Test
    fun wrongFamilyIsRefused() {
        val road = Road()
        val a = Phone("Alpha", "https://alpha.example")
        val b = Phone("Beta", "https://beta.example")
        pair(road, a, b, sameFamily = false)
        build(road, a)
        build(road, b)
        val outcome = a.service.request(
            b.store.fingerprint(), "overview.read",
            queueWhenOffline = false
        )
        assertFalse(outcome.ok)
        assertTrue(b.ran.isEmpty())
    }

    @Test
    fun unknownPeerRequestIsRefused() {
        val road = Road()
        val a = Phone("Alpha", "https://alpha.example")
        val b = Phone("Beta", "https://beta.example")
        b.store.adoptFamily(a.store.family().id, "Family")
        a.store.recordPeer(
            MeshPeer(
                fingerprint = b.store.fingerprint(),
                name = b.name, kind = "phone",
                publicKey = b.store.publicKeyBase64(),
                trust = "family",
                familyId = a.store.family().id,
                endpoint = b.endpoint
            )
        )
        build(road, a)
        build(road, b)
        val outcome = a.service.request(
            b.store.fingerprint(), "overview.read",
            queueWhenOffline = false
        )
        assertFalse(outcome.ok)
        assertTrue(outcome.message.contains("not paired"))
        assertTrue(b.ran.isEmpty())
    }

    @Test
    fun pairingNonceHelloRecordsMutualPeerOnce() {
        val road = Road()
        val shown = Phone("Shown", "https://shown.example")
        val scanner = Phone("Scanner", "https://scanner.example")
        scanner.store.adoptFamily(
            shown.store.family().id, shown.store.family().name
        )
        scanner.store.recordPeer(
            MeshPeer(
                fingerprint = shown.store.fingerprint(),
                name = shown.name, kind = "phone",
                publicKey = shown.store.publicKeyBase64(),
                trust = "family",
                familyId = shown.store.family().id,
                endpoint = shown.endpoint
            )
        )
        build(road, shown)
        build(road, scanner)
        val nonce = "pairingnoncevalue123"
        shown.store.rememberPairingNonce(
            nonce, System.currentTimeMillis() + 600_000L
        )
        val peer = scanner.store.peer(shown.store.fingerprint())!!
        val outcome = scanner.service.hello(peer, nonce, "trusted")
        assertTrue(outcome.message, outcome.ok)
        val mutual = shown.store.peer(scanner.store.fingerprint())
        assertEquals("trusted", mutual?.trust)
        assertEquals(scanner.endpoint, mutual?.endpoint)
        assertFalse(
            shown.store.consumePairingNonce(
                nonce, System.currentTimeMillis()
            )
        )
    }

    @Test
    fun pairingCodeVersionTwoCarriesEndpointAndVersionOneStillReads() {
        val road = Road()
        val a = Phone("Alpha", "https://alpha.example")
        val b = Phone("Beta", "https://beta.example")
        val now = System.currentTimeMillis() / 1000L
        val nonce = ByteArray(16) { it.toByte() }
        val code2 = MeshPairingPayload.makeCode(
            familyId = a.store.family().id,
            nodeName = a.name,
            publicKey = a.store.publicKeyBytes(),
            nowSeconds = now,
            nonce = nonce,
            sign = { a.store.signBytes(it) },
            endpoint = a.endpoint,
            appVersion = "1.7.25",
            deviceId = "agt-alpha",
            capabilities = FleetProtocol.CAPABILITIES
        )
        val accepted2 = MeshPairingPayload.validate(
            code2, now, "", b.store.fingerprint()
        )
        assertTrue(accepted2 is MeshPairingPayload.Result.Accepted)
        val peer2 = (accepted2 as MeshPairingPayload.Result.Accepted).peer
        assertEquals(a.endpoint, peer2.endpoint)
        assertEquals("1.7.25", peer2.appVersion)
        assertTrue(peer2.capabilities.contains("fleetMailbox"))

        val code1 = MeshPairingPayload.makeCode(
            familyId = a.store.family().id,
            nodeName = a.name,
            publicKey = a.store.publicKeyBytes(),
            nowSeconds = now,
            nonce = nonce,
            sign = { a.store.signBytes(it) }
        )
        val accepted1 = MeshPairingPayload.validate(
            code1, now, "", b.store.fingerprint()
        )
        assertTrue(accepted1 is MeshPairingPayload.Result.Accepted)
        val peer1 = (accepted1 as MeshPairingPayload.Result.Accepted).peer
        assertEquals("", peer1.endpoint)
    }

    @Test
    fun freshPhoneAdoptsScannedFamilyAndEstablishedPhoneRefusesSwitch() {
        val a = Phone("Alpha", "https://alpha.example")
        val b = Phone("Beta", "https://beta.example")
        assertTrue(
            b.store.adoptFamily(a.store.family().id, "Family")
        )
        assertEquals(a.store.family().id, b.store.family().id)
        b.store.recordPeer(
            MeshPeer(
                fingerprint = a.store.fingerprint(),
                name = a.name, kind = "phone",
                publicKey = a.store.publicKeyBase64(),
                trust = "family",
                familyId = a.store.family().id,
                endpoint = a.endpoint
            )
        )
        assertFalse(b.store.adoptFamily("familyother123", "Other"))
        assertEquals(a.store.family().id, b.store.family().id)
    }

    @Test
    fun auditHoldsNoParameters() {
        val (_, a, b) = twoPhones()
        a.service.request(
            b.store.fingerprint(), "terminal.run",
            JsonObject().apply {
                addProperty("command", "secretwordvalue")
            },
            powerfulApproved = true
        )
        val lines = a.queue.auditLines().joinToString("\n") +
            b.queue.auditLines().joinToString("\n")
        assertFalse(lines.contains("secretwordvalue"))
        assertTrue(lines.contains("terminal.run"))
    }

    @Test
    fun endpointCleaningRefusesCredentialsAndPaths() {
        assertEquals(
            "https://alpha.example",
            FleetProtocol.cleanEndpoint("https://alpha.example/")
        )
        assertEquals(
            "",
            FleetProtocol.cleanEndpoint(
                "https://user:pass@alpha.example"
            )
        )
        assertEquals(
            "",
            FleetProtocol.cleanEndpoint("https://alpha.example/fleet")
        )
        assertEquals(
            "",
            FleetProtocol.cleanEndpoint("http://alpha.example")
        )
        assertEquals(
            "http://127.0.0.1:18790",
            FleetProtocol.cleanEndpoint("http://127.0.0.1:18790")
        )
    }
}
