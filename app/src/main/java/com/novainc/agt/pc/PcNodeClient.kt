package com.novainc.agt.pc

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One honest failure from the paired computer road. The
 * code word is stable for callers and the message is plain
 * words for people. Key material never rides in either. */
class PcNodeException(val code: String, message: String) :
    Exception(message)

/** The node refused to run a powerful action until the
 * owner decides. The approval record rides whole so the
 * dashboard and Phoenix can surface it plainly. */
class PcApprovalRequired(val approval: JsonObject) :
    Exception("approval_required")

/** The pair as the rest of the app may know it. No key
 * material lives in this record. */
data class PcPairInfo(
    val paired: Boolean,
    val nodeName: String,
    val address: String,
    val linkRoad: String,
    val pendingState: String,
    val pendingNodeName: String
)

/**
 * The phone side of AGT on PC.
 *
 * The node speaks plain HTTP on the local network and every
 * rpc payload is sealed with AES GCM under a key both sides
 * derive from the pairing exchange, so the road itself
 * carries no plain work. The HTTP client here is written on
 * raw sockets on purpose: the app target stays at 28, the
 * loopback network security config stays untouched, and no
 * cleartext permission is widened for any other road.
 *
 * Pairing follows the fixed protocol. The node offers its
 * name and public key, the phone claims with the eight
 * character code shown on the computer, the owner confirms
 * on the computer, and both sides derive the same AES 256
 * key from ECDH on P 256 through HKDF SHA256 with the info
 * words agt pc pair v1 and a salt made from the two public
 * keys in node then phone order.
 *
 * Keys live only in the app private directory handed in by
 * the caller, in files this class keeps owner only where
 * the platform allows. Nothing here logs, and no error
 * message carries key material, codes or file contents.
 */
class PcNodeClient(
    private val dir: File,
    private val phoneName: String,
    private val connectTimeoutMs: Int = 5000,
    private val readTimeoutMs: Int = 30000
) {
    private val pairFile = File(dir, "pair.json")
    private val pendingFile = File(dir, "pending.json")
    private val random = SecureRandom()

    init {
        dir.mkdirs()
    }

    // ---- stored records ----

    private data class Stored(
        val address: String,
        val nodeName: String,
        val nodePublicKey: ByteArray,
        val phonePublicKey: ByteArray,
        val phonePrivateKey: ByteArray,
        val linkRoad: String,
        val claimId: String
    )

    private fun readStored(file: File): Stored? {
        if (!file.isFile) return null
        return try {
            val obj = JsonParser.parseString(file.readText()).asJsonObject
            Stored(
                address = obj.text("address"),
                nodeName = obj.text("nodeName"),
                nodePublicKey = decode64(obj.text("nodePublicKey")),
                phonePublicKey = decode64(obj.text("phonePublicKey")),
                phonePrivateKey = decode64(obj.text("phonePrivateKey")),
                linkRoad = obj.text("linkRoad").ifEmpty { "wifi" },
                claimId = obj.text("claimId")
            ).takeIf {
                it.address.isNotEmpty() && it.nodePublicKey.size == 65 &&
                    it.phonePublicKey.size == 65 &&
                    it.phonePrivateKey.isNotEmpty()
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun writeStored(file: File, stored: Stored) {
        dir.mkdirs()
        val obj = JsonObject().apply {
            addProperty("address", stored.address)
            addProperty("nodeName", stored.nodeName)
            addProperty("nodePublicKey", encode64(stored.nodePublicKey))
            addProperty("phonePublicKey", encode64(stored.phonePublicKey))
            addProperty("phonePrivateKey", encode64(stored.phonePrivateKey))
            addProperty("linkRoad", stored.linkRoad)
            addProperty("claimId", stored.claimId)
        }
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeText(obj.toString())
        try {
            tmp.setReadable(false, false)
            tmp.setReadable(true, true)
            tmp.setWritable(false, false)
            tmp.setWritable(true, true)
        } catch (e: Exception) {
        }
        if (!tmp.renameTo(file)) {
            file.writeText(obj.toString())
            tmp.delete()
        }
        try {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        } catch (e: Exception) {
        }
    }

    fun info(): PcPairInfo {
        val pair = readStored(pairFile)
        val pending = readStored(pendingFile)
        return PcPairInfo(
            paired = pair != null,
            nodeName = pair?.nodeName ?: "",
            address = pair?.address ?: pending?.address ?: "",
            linkRoad = pair?.linkRoad ?: "none",
            pendingState = if (pending != null) "pending" else "",
            pendingNodeName = pending?.nodeName ?: ""
        )
    }

    // ---- pairing ----

    /** Begin pairing with the node at [address] using the
     * code shown on the computer. Answers the claim state.
     * A wrong or stale code is named plainly and nothing is
     * stored. */
    @Synchronized
    fun pairBegin(address: String, code: String): JsonObject {
        val cleanCode = code.trim().uppercase().replace(" ", "")
        if (cleanCode.length != 8) {
            throw PcNodeException(
                "bad_code",
                "The pairing code is eight characters. Check the computer screen and type it again."
            )
        }
        val target = parseAddress(address)
        val offer = httpJson(target, "GET", "/pair/offer", null)
        val nodeName = offer.text("nodeName").ifEmpty { "Paired computer" }
        val nodePublicKey = try {
            decode64(offer.text("nodePublicKey"))
        } catch (e: Exception) {
            throw PcNodeException(
                "bad_node_reply",
                "The computer answered, but its pairing offer could not be read."
            )
        }
        if (nodePublicKey.size != 65 || nodePublicKey[0].toInt() != 4) {
            throw PcNodeException(
                "bad_node_reply",
                "The computer answered, but its pairing offer could not be read."
            )
        }
        val keys = newKeyPair()
        val claimBody = JsonObject().apply {
            addProperty("code", cleanCode)
            addProperty("phoneName", phoneName)
            addProperty("phonePublicKey", encode64(keys.second))
        }
        val claim = httpJson(target, "POST", "/pair/claim", claimBody)
        val claimId = claim.text("claimId")
        val state = claim.text("state").ifEmpty { claim.text("status") }
            .ifEmpty { "pending" }
        if (claimId.isEmpty()) {
            throw PcNodeException(
                "bad_node_reply",
                "The computer answered, but no pairing claim came back."
            )
        }
        val stored = Stored(
            address = target.display,
            nodeName = nodeName,
            nodePublicKey = nodePublicKey,
            phonePublicKey = keys.second,
            phonePrivateKey = keys.first,
            linkRoad = target.road,
            claimId = claimId
        )
        if (state == "confirmed") {
            writeStored(pairFile, stored)
            pendingFile.delete()
        } else {
            writeStored(pendingFile, stored)
        }
        return JsonObject().apply {
            addProperty("state", state)
            addProperty("claimId", claimId)
            addProperty("nodeName", nodeName)
            addProperty("linkRoad", target.road)
            addProperty("paired", state == "confirmed")
        }
    }

    /** Poll the outstanding claim once. Confirmed moves the
     * pair into place. Refused and expired clear the claim
     * and say so. With no claim outstanding the answer
     * names the standing pair state. */
    @Synchronized
    fun pairStatus(): JsonObject {
        val pending = readStored(pendingFile)
        if (pending == null) {
            val pair = readStored(pairFile)
            return JsonObject().apply {
                addProperty("state", if (pair != null) "confirmed" else "unpaired")
                addProperty("paired", pair != null)
                addProperty("nodeName", pair?.nodeName ?: "")
                addProperty("linkRoad", pair?.linkRoad ?: "none")
            }
        }
        val target = parseAddress(pending.address)
        val path = "/pair/status?claimId=" +
            URLEncoder.encode(pending.claimId, "UTF-8")
        val answer = httpJson(target, "GET", path, null)
        val state = answer.text("state").ifEmpty { answer.text("status") }
            .ifEmpty { "pending" }
        when (state) {
            "confirmed" -> {
                writeStored(pairFile, pending)
                pendingFile.delete()
            }
            "refused", "expired" -> pendingFile.delete()
        }
        return JsonObject().apply {
            addProperty("state", state)
            addProperty("claimId", pending.claimId)
            addProperty("nodeName", pending.nodeName)
            addProperty("linkRoad", pending.linkRoad)
            addProperty("paired", state == "confirmed")
        }
    }

    /** Point the standing pair at a new address, the cord
     * out road: same keys, same pair, new road word. The
     * node is asked for status first so a wrong address is
     * named before anything is stored. */
    @Synchronized
    fun updateAddress(address: String): JsonObject {
        val pair = readStored(pairFile) ?: throw PcNodeException(
            "not_paired",
            "No computer is paired yet. Pair first, then the address can move."
        )
        val target = parseAddress(address)
        val moved = pair.copy(address = target.display, linkRoad = target.road)
        val status = rpcOn(moved, "status", JsonObject())
        writeStored(pairFile, moved)
        return JsonObject().apply {
            addProperty("address", target.display)
            addProperty("linkRoad", target.road)
            add("status", status)
        }
    }

    /** End the pair. The node is told first when it can be
     * reached, and the local keys are wiped either way. */
    @Synchronized
    fun unpair(): JsonObject {
        val pair = readStored(pairFile)
        var nodeReached = false
        var nodeNote = ""
        if (pair != null) {
            try {
                rpcOn(pair, "unpair", JsonObject())
                nodeReached = true
            } catch (e: PcApprovalRequired) {
                nodeNote = "The computer asked for approval to unpair. " +
                    "The phone keys are wiped, so this phone can no longer drive it."
            } catch (e: Exception) {
                nodeNote = "The computer could not be reached. " +
                    "The phone keys are wiped, so this phone can no longer drive it."
            }
        }
        pairFile.delete()
        pendingFile.delete()
        return JsonObject().apply {
            addProperty("unpaired", true)
            addProperty("nodeReached", nodeReached)
            if (nodeNote.isNotEmpty()) addProperty("note", nodeNote)
        }
    }

    // ---- rpc ----

    /** One encrypted call to the paired node. Answers the
     * result object. A powerful action the node holds for
     * the owner throws [PcApprovalRequired] with the whole
     * approval record. */
    fun rpc(method: String, params: JsonObject): JsonObject {
        val pair = readStored(pairFile) ?: throw PcNodeException(
            "not_paired",
            "No computer is paired yet. Open the PC section and pair first."
        )
        return rpcOn(pair, method, params)
    }

    private fun rpcOn(
        pair: Stored, method: String, params: JsonObject
    ): JsonObject {
        val id = UUID.randomUUID().toString()
        val plain = JsonObject().apply {
            addProperty("id", id)
            addProperty("method", method)
            add("params", params)
        }
        val key = deriveKey(pair)
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        val sealed = seal(key, nonce, plain.toString().toByteArray(Charsets.UTF_8))
        val envelope = JsonObject().apply {
            addProperty("nonce", encode64(nonce))
            addProperty("ciphertext", encode64(sealed))
        }
        val target = parseAddress(pair.address)
        val answer = httpJson(target, "POST", "/rpc", envelope)
        val answerNonce = try {
            decode64(answer.text("nonce"))
        } catch (e: Exception) {
            throw PcNodeException(
                "bad_node_reply",
                "The computer answered, but the reply could not be opened."
            )
        }
        val answerCipher = try {
            decode64(answer.text("ciphertext"))
        } catch (e: Exception) {
            throw PcNodeException(
                "bad_node_reply",
                "The computer answered, but the reply could not be opened."
            )
        }
        val opened = try {
            open(key, answerNonce, answerCipher)
        } catch (e: Exception) {
            throw PcNodeException(
                "bad_node_reply",
                "The computer answered, but the reply could not be opened. " +
                    "The pair keys may no longer match. Unpair and pair again."
            )
        }
        val reply = try {
            JsonParser.parseString(String(opened, Charsets.UTF_8)).asJsonObject
        } catch (e: Exception) {
            throw PcNodeException(
                "bad_node_reply",
                "The computer answered, but the reply could not be read."
            )
        }
        val replyId = reply.text("id")
        if (replyId.isNotEmpty() && replyId != id) {
            throw PcNodeException(
                "bad_node_reply",
                "The computer reply did not match the call that was sent."
            )
        }
        val ok = try {
            reply.get("ok")?.asBoolean ?: false
        } catch (e: Exception) {
            false
        }
        if (ok) {
            val result = reply.get("result")
            return if (result != null && result.isJsonObject) {
                result.asJsonObject
            } else {
                JsonObject().apply {
                    if (result != null) add("value", result)
                }
            }
        }
        val error = reply.text("error").ifEmpty { "node_error" }
        if (error == "approval_required") {
            val approval = reply.get("approval")
            throw PcApprovalRequired(
                if (approval != null && approval.isJsonObject) {
                    approval.asJsonObject
                } else {
                    JsonObject()
                }
            )
        }
        throw PcNodeException(error, nodeErrorWords(error))
    }

    private fun nodeErrorWords(error: String): String = when (error) {
        "not_paired" ->
            "The computer no longer holds this pair. Pair again from the PC section."
        "unknown_method" ->
            "The computer does not know that action. Its node may be older than this app."
        "bad_params" ->
            "The computer refused the details sent with that action."
        "approval_expired" ->
            "That approval has expired. Ask for the action again."
        "approval_refused" ->
            "That action was refused, so nothing ran."
        else -> "The computer refused that action: " + error.replace('_', ' ') + "."
    }

    // ---- keys and sealing ----

    private fun newKeyPair(): Pair<ByteArray, ByteArray> {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), random)
        val pair = generator.generateKeyPair()
        val pub = pair.public as ECPublicKey
        return pair.private.encoded to encodePoint(pub.w)
    }

    private fun encodePoint(point: ECPoint): ByteArray {
        val out = ByteArray(65)
        out[0] = 4
        copyPadded(point.affineX, out, 1)
        copyPadded(point.affineY, out, 33)
        return out
    }

    private fun copyPadded(value: BigInteger, out: ByteArray, offset: Int) {
        val raw = value.toByteArray()
        val start = maxOf(0, raw.size - 32)
        val length = minOf(32, raw.size)
        System.arraycopy(raw, start, out, offset + 32 - length, length)
    }

    private fun ecParams(): ECParameterSpec {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), random)
        return (generator.generateKeyPair().public as ECPublicKey).params
    }

    private fun deriveKey(stored: Stored): ByteArray {
        val factory = KeyFactory.getInstance("EC")
        val privateKey: PrivateKey = factory.generatePrivate(
            PKCS8EncodedKeySpec(stored.phonePrivateKey)
        )
        val x = BigInteger(1, stored.nodePublicKey.copyOfRange(1, 33))
        val y = BigInteger(1, stored.nodePublicKey.copyOfRange(33, 65))
        val nodePublic = factory.generatePublic(
            ECPublicKeySpec(ECPoint(x, y), ecParams())
        )
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(nodePublic, true)
        val secret = agreement.generateSecret()
        val salt = MessageDigest.getInstance("SHA-256").digest(
            stored.nodePublicKey + stored.phonePublicKey
        )
        return hkdf(secret, salt, "agt pc pair v1".toByteArray(Charsets.UTF_8), 32)
    }

    private fun hkdf(
        secret: ByteArray, salt: ByteArray, info: ByteArray, length: Int
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(secret)
        val out = ByteArrayOutputStream()
        var block = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(block)
            mac.update(info)
            mac.update(counter.toByte())
            block = mac.doFinal()
            out.write(block)
            counter += 1
        }
        return out.toByteArray().copyOf(length)
    }

    private fun seal(key: ByteArray, nonce: ByteArray, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, nonce)
        )
        return cipher.doFinal(plain)
    }

    private fun open(key: ByteArray, nonce: ByteArray, sealed: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, nonce)
        )
        return cipher.doFinal(sealed)
    }

    // ---- address and road ----

    private class Target(
        val host: String,
        val port: Int,
        val display: String,
        val road: String
    )

    /** Accepts a bare host, a host with port, or a plain
     * http address. Only local network addresses are
     * allowed, judged on the resolved address, and the
     * socket goes to that resolved address so a name can
     * never swing to a public road between check and use. */
    private fun parseAddress(address: String): Target {
        var text = address.trim()
        if (text.startsWith("http://", true)) text = text.substring(7)
        if (text.startsWith("https://", true)) {
            throw PcNodeException(
                "bad_address",
                "Use the plain local address the computer shows, without https."
            )
        }
        text = text.substringBefore('/').trim()
        if (text.isEmpty()) {
            throw PcNodeException(
                "bad_address",
                "The computer address is empty. Type the address AGT on PC shows."
            )
        }
        var host = text
        var port = NODE_PORT
        val colon = text.lastIndexOf(':')
        if (colon > 0 && !text.startsWith("[")) {
            val maybePort = text.substring(colon + 1).toIntOrNull()
            if (maybePort != null) {
                host = text.substring(0, colon)
                port = maybePort
            }
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length - 1)
        }
        if (port !in 1..65535) {
            throw PcNodeException(
                "bad_address",
                "That port cannot be right. The node listens on port 18792."
            )
        }
        val resolved = try {
            InetAddress.getAllByName(host)
        } catch (e: Exception) {
            throw PcNodeException(
                "node_unreachable",
                "That computer address could not be found on this network."
            )
        }
        val local = resolved.firstOrNull { isLocal(it) }
            ?: throw PcNodeException(
                "bad_address",
                "That address is not on the local network. " +
                    "The pair only travels the cord or the home WiFi."
            )
        val display = if (port == NODE_PORT) host else host + ":" + port
        return Target(
            host = local.hostAddress ?: host,
            port = port,
            display = display,
            road = roadOf(local)
        )
    }

    private fun isLocal(address: InetAddress): Boolean =
        address.isLoopbackAddress || address.isSiteLocalAddress ||
            address.isLinkLocalAddress

    /** The road word for one resolved address. The cord
     * tethering subnet Android hands the computer reads as
     * cord, loopback reads as this device, and every other
     * local address reads as WiFi. The node may also name
     * its own road in status, and that word wins on the
     * page when it does. */
    private fun roadOf(address: InetAddress): String {
        if (address.isLoopbackAddress) return "loopback"
        val bytes = address.address
        if (bytes.size == 4) {
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            if (a == 192 && b == 168) {
                val c = bytes[2].toInt() and 0xFF
                if (c == 42 || c == 43) return "cord"
            }
        }
        return "wifi"
    }

    // ---- socket HTTP ----

    private fun httpJson(
        target: Target, method: String, path: String, body: JsonObject?
    ): JsonObject {
        val payload = body?.toString()?.toByteArray(Charsets.UTF_8)
        val head = StringBuilder()
        head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
        head.append("Host: ").append(target.host).append(':')
            .append(target.port).append("\r\n")
        head.append("Accept: application/json\r\n")
        if (payload != null) {
            head.append("Content-Type: application/json\r\n")
            head.append("Content-Length: ").append(payload.size).append("\r\n")
        }
        head.append("Connection: close\r\n\r\n")
        val raw: ByteArray = try {
            Socket().use { socket ->
                socket.connect(
                    InetSocketAddress(target.host, target.port),
                    connectTimeoutMs
                )
                socket.soTimeout = readTimeoutMs
                val out = socket.getOutputStream()
                out.write(head.toString().toByteArray(Charsets.UTF_8))
                if (payload != null) out.write(payload)
                out.flush()
                readAll(socket)
            }
        } catch (e: SocketTimeoutException) {
            throw PcNodeException(
                "node_timeout",
                "The computer did not answer in time. Check the cord or the WiFi and try again."
            )
        } catch (e: PcNodeException) {
            throw e
        } catch (e: Exception) {
            throw PcNodeException(
                "node_unreachable",
                "The computer could not be reached. Check that AGT on PC is open " +
                    "and that the cord or the WiFi road is up."
            )
        }
        return parseHttpJson(raw)
    }

    private fun readAll(socket: Socket): ByteArray {
        val input = BufferedInputStream(socket.getInputStream())
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16384)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
            if (out.size() > MAX_BODY_BYTES + MAX_HEAD_BYTES) {
                throw PcNodeException(
                    "bad_node_reply",
                    "The computer reply was larger than this phone accepts."
                )
            }
        }
        return out.toByteArray()
    }

    private fun parseHttpJson(raw: ByteArray): JsonObject {
        val split = indexOfHeadEnd(raw)
        if (split < 0) {
            throw PcNodeException(
                "bad_node_reply",
                "The computer answered, but the reply could not be read."
            )
        }
        val head = String(raw, 0, split, Charsets.UTF_8)
        val lines = head.split("\r\n")
        val status = lines.firstOrNull()
            ?.split(' ')?.getOrNull(1)?.toIntOrNull()
            ?: throw PcNodeException(
                "bad_node_reply",
                "The computer answered, but the reply could not be read."
            )
        var body = raw.copyOfRange(split + 4, raw.size)
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] =
                    line.substring(colon + 1).trim()
            }
        }
        if (headers["transfer-encoding"]?.contains("chunked", true) == true) {
            body = decodeChunked(body)
        } else {
            val length = headers["content-length"]?.toIntOrNull()
            if (length != null && body.size > length) {
                body = body.copyOf(length)
            }
        }
        if (body.size > MAX_BODY_BYTES) {
            throw PcNodeException(
                "bad_node_reply",
                "The computer reply was larger than this phone accepts."
            )
        }
        val obj = try {
            val parsed = JsonParser.parseString(String(body, Charsets.UTF_8))
            if (parsed.isJsonObject) parsed.asJsonObject else JsonObject()
        } catch (e: Exception) {
            JsonObject()
        }
        if (status !in 200..299) {
            val error = obj.text("error")
            throw PcNodeException(
                error.ifEmpty { "node_http_" + status },
                httpErrorWords(status, error)
            )
        }
        return obj
    }

    private fun httpErrorWords(status: Int, error: String): String =
        when {
            error == "wrong_code" || error == "bad_code" ->
                "That code does not match the computer. Read the fresh code on its screen and try again."
            error == "code_expired" || error == "expired" ->
                "That pairing code has expired. Ask the computer for a fresh code."
            error == "pairing_refused" || error == "refused" ->
                "The computer refused the pairing."
            status == 401 || status == 403 ->
                "The computer refused that request. The code may be wrong or stale."
            status == 404 ->
                "The computer answered, but no AGT node is listening there."
            else ->
                "The computer answered with an error, status " + status + "."
        }

    private fun indexOfHeadEnd(raw: ByteArray): Int {
        var i = 0
        while (i + 3 < raw.size && i < MAX_HEAD_BYTES) {
            if (raw[i] == '\r'.code.toByte() &&
                raw[i + 1] == '\n'.code.toByte() &&
                raw[i + 2] == '\r'.code.toByte() &&
                raw[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
            i += 1
        }
        return -1
    }

    private fun decodeChunked(body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var pos = 0
        while (pos < body.size) {
            var end = pos
            while (end + 1 < body.size &&
                !(body[end] == '\r'.code.toByte() &&
                    body[end + 1] == '\n'.code.toByte())
            ) {
                end += 1
            }
            if (end + 1 >= body.size) break
            val sizeText = String(body, pos, end - pos, Charsets.UTF_8)
                .substringBefore(';').trim()
            val size = sizeText.toIntOrNull(16) ?: break
            if (size == 0) break
            val start = end + 2
            val stop = minOf(body.size, start + size)
            out.write(body, start, stop - start)
            pos = stop + 2
            if (out.size() > MAX_BODY_BYTES) break
        }
        return out.toByteArray()
    }

    companion object {
        const val NODE_PORT = 18792
        private const val MAX_BODY_BYTES = 16 * 1024 * 1024
        private const val MAX_HEAD_BYTES = 32 * 1024

        internal fun encode64(bytes: ByteArray): String =
            Base64.getEncoder().encodeToString(bytes)

        internal fun decode64(text: String): ByteArray =
            Base64.getDecoder().decode(text.trim())
    }
}

/** One text field of a JSON object, empty when absent or
 * not text. Shared by the PC road so node replies are read
 * one way everywhere. */
internal fun JsonObject.text(key: String): String = try {
    get(key)?.takeIf { it.isJsonPrimitive }?.asString ?: ""
} catch (e: Exception) {
    ""
}
