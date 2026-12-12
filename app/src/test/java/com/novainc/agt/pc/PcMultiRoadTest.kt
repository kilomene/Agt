package com.novainc.agt.pc

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.dashboard.DashboardPcPages
import com.novainc.agt.dashboard.PcPageView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.nio.file.Files
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** Socket free proof for the multi road phone half and
 * the visual screen words. The node side key exchange
 * is written here again, the road transport is the
 * client proof seam, and no socket opens anywhere. */
class PcMultiRoadTest {

    private val random = SecureRandom()

    private fun keyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), random)
        return generator.generateKeyPair()
    }

    private fun pointBytes(pair: KeyPair): ByteArray {
        val point = (pair.public as ECPublicKey).w
        val out = ByteArray(65)
        out[0] = 4
        fun copy(value: BigInteger, offset: Int) {
            val raw = value.toByteArray()
            val start = maxOf(0, raw.size - 32)
            val length = minOf(32, raw.size)
            System.arraycopy(raw, start, out, offset + 32 - length, length)
        }
        copy(point.affineX, 1)
        copy(point.affineY, 33)
        return out
    }

    private inner class Seed(
        val dir: File,
        val node: KeyPair,
        val phone: KeyPair,
        val nodeId: String = "node sample one"
    ) {
        val nodePublic: ByteArray = pointBytes(node)
        val phonePublic: ByteArray = pointBytes(phone)
        val key: ByteArray = run {
            val factory = KeyFactory.getInstance("EC")
            val x = BigInteger(1, phonePublic.copyOfRange(1, 33))
            val y = BigInteger(1, phonePublic.copyOfRange(33, 65))
            val params = (node.public as ECPublicKey).params
            val phonePub = factory.generatePublic(
                ECPublicKeySpec(ECPoint(x, y), params)
            )
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(node.private)
            agreement.doPhase(phonePub, true)
            val secret = agreement.generateSecret()
            val salt = MessageDigest.getInstance("SHA-256")
                .digest(nodePublic + phonePublic)
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(salt, "HmacSHA256"))
            val prk = mac.doFinal(secret)
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update("agt pc pair v1".toByteArray(Charsets.UTF_8))
            mac.update(1.toByte())
            mac.doFinal().copyOf(32)
        }

        fun seal(plain: JsonObject): JsonObject {
            val nonce = ByteArray(12).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, nonce)
            )
            val sealed = cipher.doFinal(
                plain.toString().toByteArray(Charsets.UTF_8)
            )
            return JsonObject().apply {
                addProperty(
                    "nonce",
                    Base64.getEncoder().encodeToString(nonce)
                )
                addProperty(
                    "ciphertext",
                    Base64.getEncoder().encodeToString(sealed)
                )
            }
        }

        fun open(envelope: JsonObject): JsonObject {
            val nonce = Base64.getDecoder()
                .decode(envelope.get("nonce").asString)
            val sealed = Base64.getDecoder()
                .decode(envelope.get("ciphertext").asString)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, nonce)
            )
            return JsonParser.parseString(
                String(cipher.doFinal(sealed), Charsets.UTF_8)
            ).asJsonObject
        }

        fun reply(envelope: JsonObject, result: JsonObject): JsonObject {
            val plain = open(envelope)
            return seal(JsonObject().apply {
                addProperty("id", plain.get("id").asString)
                addProperty("ok", true)
                add("result", result)
            })
        }

        fun relayWord(
            action: String,
            purpose: String = "relay",
            ts: Long = System.currentTimeMillis(),
            extra: JsonObject = JsonObject()
        ): JsonObject {
            val plain = JsonObject().apply {
                addProperty("purpose", purpose)
                addProperty("action", action)
                addProperty("ts", ts)
                for ((name, value) in extra.entrySet()) {
                    add(name, value)
                }
            }
            val sealed = seal(plain)
            return JsonObject().apply {
                addProperty("nodeId", nodeId)
                addProperty("purpose", "relay")
                add("nonce", sealed.get("nonce"))
                add("ciphertext", sealed.get("ciphertext"))
            }
        }
    }

    private fun seed(
        address: String = "192.168.1.50",
        book: List<Pair<String, String>> = listOf(
            "192.168.1.50" to "wifi",
            "192.168.42.129" to "cord"
        )
    ): Pair<Seed, PcNodeClient> {
        val dir = Files.createTempDirectory("pcmulti").toFile()
        val seed = Seed(dir, keyPair(), keyPair())
        val addresses = JsonArray()
        for ((addr, road) in book) {
            addresses.add(JsonObject().apply {
                addProperty("address", addr)
                addProperty("road", road)
            })
        }
        val stored = JsonObject().apply {
            addProperty("address", address)
            addProperty("nodeName", "Sample Computer")
            addProperty(
                "nodePublicKey",
                Base64.getEncoder().encodeToString(seed.nodePublic)
            )
            addProperty(
                "phonePublicKey",
                Base64.getEncoder().encodeToString(seed.phonePublic)
            )
            addProperty(
                "phonePrivateKey",
                Base64.getEncoder()
                    .encodeToString(seed.phone.private.encoded)
            )
            addProperty("linkRoad", "wifi")
            addProperty("claimId", "claim sample")
            addProperty("nodeId", seed.nodeId)
            addProperty("version", "1.2.0")
            addProperty("os", "Windows")
            add("macAddresses", JsonArray())
            add("addresses", addresses)
            addProperty("lastWordMs", System.currentTimeMillis())
        }
        val registry = JsonObject().apply {
            addProperty("selected", seed.nodeId)
            add("computers", JsonArray().apply { add(stored) })
        }
        File(dir, "computers.json").writeText(registry.toString())
        return seed to PcNodeClient(dir, "AGT on Sample Phone")
    }

    private fun unreachable(): Nothing = throw PcNodeException(
        "node_unreachable", "That road is down."
    )

    @Test
    fun addressBookRefreshesAndWorkingRoadPromotes() {
        val (seed, client) = seed()
        val tried = mutableListOf<String>()
        client.rpcTransportOverride = { address, envelope ->
            tried += address
            val plain = seed.open(envelope)
            when (plain.get("method").asString) {
                "status" -> seed.reply(envelope, JsonObject().apply {
                    addProperty("nodeId", seed.nodeId)
                    addProperty("version", "1.2.0")
                    add("addresses", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("address", "192.168.1.60")
                            addProperty("road", "wifi")
                        })
                        add(JsonObject().apply {
                            addProperty("host", "192.168.42.129")
                            addProperty("kind", "usb tether")
                        })
                        add("192.168.1.60")
                    })
                })
                else -> {
                    if (address != "192.168.42.129") unreachable()
                    seed.reply(envelope, JsonObject().apply {
                        addProperty("output", "hello")
                    })
                }
            }
        }
        client.rpc("status", JsonObject())
        val afterStatus = client.computers().single()
        assertEquals(
            listOf("192.168.1.60", "192.168.42.129"),
            afterStatus.addresses.map { it.address }
        )
        assertEquals(
            listOf("wifi", "cord"),
            afterStatus.addresses.map { it.road }
        )
        assertTrue(
            File(seed.dir, "computers.json").readText()
                .contains("192.168.1.60")
        )
        tried.clear()
        val answer = client.rpc("terminal.run", JsonObject())
        assertEquals("hello", answer.get("output").asString)
        assertEquals(
            listOf("192.168.1.50", "192.168.1.60", "192.168.42.129"),
            tried
        )
        val promoted = client.computers().single()
        assertEquals("192.168.42.129", promoted.address)
        assertEquals("cord", promoted.linkRoad)
        assertEquals(
            listOf("cord", "wifi", "internet"),
            promoted.roadsAvailable
        )
        assertTrue(promoted.relayConfigured)
        assertFalse(promoted.relayAvailable)
    }

    @Test
    fun relayFallbackPollsAndResultCompletesTheCall() {
        val (seed, client) = seed()
        client.relayWaitMs = 8_000L
        client.rpcTransportOverride = { _, _ -> unreachable() }
        var result: JsonObject? = null
        var failure: Exception? = null
        val worker = thread {
            try {
                result = client.rpc("terminal.run", JsonObject())
            } catch (e: Exception) {
                failure = e
            }
        }
        var job: JsonObject? = null
        val deadline = System.currentTimeMillis() + 5_000L
        while (job == null && System.currentTimeMillis() < deadline) {
            val poll = client.relayHandle(seed.relayWord("poll"))
            val node = poll.get("job")
            if (node != null && node.isJsonObject) {
                job = node.asJsonObject
            } else {
                Thread.sleep(20)
            }
        }
        assertTrue("a relay job was queued", job != null)
        val envelope = job!!.getAsJsonObject("envelope")
        val plain = seed.open(envelope)
        assertEquals("terminal.run", plain.get("method").asString)
        val answer = client.relayHandle(
            seed.relayWord(
                "result",
                extra = JsonObject().apply {
                    addProperty("jobId", job.get("jobId").asString)
                    add(
                        "envelope",
                        seed.reply(envelope, JsonObject().apply {
                            addProperty("output", "over the relay")
                        })
                    )
                }
            )
        )
        assertTrue(answer.get("accepted").asBoolean)
        worker.join(5_000L)
        assertFalse(worker.isAlive)
        if (failure != null) throw failure!!
        assertEquals(
            "over the relay", result!!.get("output").asString
        )
        val computer = client.computers().single()
        assertEquals("internet", computer.linkRoad)
        assertEquals("192.168.1.50", computer.address)
        assertTrue(computer.relayConfigured)
        assertTrue(computer.relayAvailable)
        assertTrue(computer.lastRelayPollMs > 0)
        assertTrue(computer.lastRelayResultMs > 0)
        assertEquals(0, computer.relayQueueDepth)
    }

    @Test
    fun relayAuthRefusesStrangersStaleWordsAndReplays() {
        val (seed, client) = seed()
        fun refused(body: JsonObject) {
            try {
                client.relayHandle(body)
                fail("relay word must refuse")
            } catch (e: PcNodeException) {
                assertEquals("relay_auth", e.code)
            }
        }
        refused(JsonObject().apply {
            addProperty("nodeId", "some other node")
            addProperty("nonce", "AAAA")
            addProperty("ciphertext", "AAAA")
        })
        refused(seed.relayWord("poll", purpose = "something else"))
        refused(
            seed.relayWord(
                "poll",
                ts = System.currentTimeMillis() - 10 * 60_000L
            )
        )
        val good = seed.relayWord("poll")
        val first = client.relayHandle(good)
        assertTrue(first.get("ok").asBoolean)
        assertTrue(first.get("job").isJsonNull)
        refused(good)
    }

    @Test
    fun relayWaitIsBoundedWhenTheNodeNeverPolls() {
        val (_, client) = seed()
        client.relayWaitMs = 300L
        client.rpcTransportOverride = { _, _ -> unreachable() }
        val started = System.currentTimeMillis()
        try {
            client.rpc("status", JsonObject())
            fail("silent relay must refuse in bounded time")
        } catch (e: PcNodeException) {
            assertEquals("node_unreachable", e.code)
            assertTrue(
                System.currentTimeMillis() - started < 5_000L
            )
        }
    }

    @Test
    fun visualWordsRideThePairWithScaledPlaces() {
        val (seed, client) = seed()
        val plains = mutableListOf<JsonObject>()
        client.rpcTransportOverride = { _, envelope ->
            plains += seed.open(envelope)
            seed.reply(envelope, JsonObject())
        }
        val service = PcService(client)
        assertTrue(
            service.action(
                "input_mouse",
                mapOf(
                    "mouseAction" to "move_click",
                    "x" to "960", "y" to "540"
                )
            ).ok
        )
        assertTrue(
            service.action(
                "input_mouse",
                mapOf(
                    "mouseAction" to "drag",
                    "x" to "100", "y" to "120",
                    "toX" to "700", "toY" to "480"
                )
            ).ok
        )
        assertTrue(
            service.action(
                "input_mouse",
                mapOf(
                    "mouseAction" to "right",
                    "x" to "300", "y" to "200"
                )
            ).ok
        )
        assertTrue(
            service.action(
                "input_mouse",
                mapOf(
                    "mouseAction" to "scroll",
                    "direction" to "down", "amount" to "3",
                    "x" to "960", "y" to "540"
                )
            ).ok
        )
        assertTrue(
            service.action(
                "input_mouse",
                mapOf(
                    "mouseAction" to "move",
                    "x" to "1100", "y" to "620"
                )
            ).ok
        )
        assertTrue(
            service.action(
                "input_keys", mapOf("keys" to "hello computer")
            ).ok
        )
        assertTrue(
            service.action(
                "input_keys",
                mapOf("key" to "c", "modifiers" to "ctrl,shift")
            ).ok
        )
        assertFalse(
            service.action(
                "input_keys",
                mapOf("key" to "launch", "modifiers" to "ctrl")
            ).ok
        )
        val methods = plains.map { it.get("method").asString }
        assertEquals(
            listOf(
                "input.mouse", "input.mouse", "input.mouse",
                "input.mouse", "input.mouse", "input.mouse",
                "input.keys", "input.keys"
            ),
            methods
        )
        val actions = plains.dropLast(2).map {
            it.getAsJsonObject("params").get("action").asString
        }
        assertEquals(
            listOf("move", "click", "drag", "right", "scroll", "move"),
            actions
        )
        val drag = plains[2].getAsJsonObject("params")
        assertEquals(700, drag.get("toX").asInt)
        assertEquals(480, drag.get("toY").asInt)
        assertEquals(
            "hello computer",
            plains[plains.lastIndex - 1].getAsJsonObject("params")
                .get("text").asString
        )
        val chord = plains.last().getAsJsonObject("params")
        assertEquals("c", chord.get("key").asString)
        assertEquals(
            listOf("ctrl", "shift"),
            chord.getAsJsonArray("modifiers").map { it.asString }
        )
        assertFalse(
            service.action(
                "input_mouse",
                mapOf("mouseAction" to "click", "x" to "1")
            ).ok
        )
    }

    @Test
    fun screenPageShowsFullPictureAndNoCoordinateBoxes() {
        val view = PcPageView.unpaired("screen").copy(
            paired = true,
            nodeName = "Sample Computer",
            linkRoad = "internet",
            screenImage = "data:image/png;base64,AAAA",
            screenNote = "Screen 1920 by 1080, just captured.",
            screenWidth = 1920,
            screenHeight = 1080
        )
        val html = DashboardPcPages.page(view, "dark", "sidebar", "csrf sample")
        assertTrue(html.contains("id=\"pc-screen-img\""))
        assertTrue(html.contains("data-screen-width=\"1920\""))
        assertFalse(html.contains("id=\"pc-live-toggle\""))
        assertFalse(html.contains("Capture now"))
        assertFalse(html.contains("Scroll up"))
        assertFalse(html.contains("Scroll down"))
        assertTrue(html.contains("id=\"pc-live-state\""))
        assertTrue(html.contains("picture refreshes on its own"))
        assertFalse(html.contains("id=\"pc-keyboard\""))
        assertTrue(html.contains("id=\"pc-special-keys\""))
        assertTrue(html.contains("Type here with your phone keyboard"))
        assertTrue(html.contains("Every keystroke goes to the computer live"))
        assertFalse(html.contains("Send keys"))
        listOf("Esc", "Tab", "Ctrl", "Alt", "Win", "Enter").forEach {
            assertTrue(it, html.contains(">" + it + "<"))
        }
        assertTrue(html.contains("data-key=\"backspace\""))
        assertTrue(html.contains("data-key=\"left\""))
        assertTrue(html.contains("data-modifier=\"ctrl\""))
        assertTrue(html.contains("phone keyboard drives the computer"))
        assertTrue(html.contains("press and hold for right click"))
        assertTrue(html.contains("id=\"pc-mode-trackpad\""))
        assertTrue(html.contains("id=\"pc-mode-direct\""))
        assertTrue(html.contains("Direct touch"))
        assertTrue(html.contains("id=\"pc-cursor\""))
        assertTrue(html.contains("M3 2 L3 19 L7.5 14.8 L10.3 21.5 L13 20.4 L10.2 13.8 L16.5 13.8 Z"))
        assertFalse(html.contains("gold ring"))
        assertTrue(html.contains("width:25px;height:30px"))
        assertTrue(html.contains("stroke-width=\"1.3\""))
        assertTrue(html.contains("Trackpad mode"))
        assertTrue(html.contains("two fingers to scroll"))
        assertTrue(html.contains("mouse pointer on the picture is the cursor"))
        assertTrue(html.contains("dashboard sign in"))
        assertFalse(html.contains("Mouse x"))
        assertFalse(html.contains("name=\"x\""))
        assertFalse(html.contains("name=\"y\""))
    }
}
