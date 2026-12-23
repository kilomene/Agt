package com.novainc.agt.pc

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.core.ResidualCounters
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    val pendingNodeName: String,
    val addresses: List<PcAddressInfo> = emptyList(),
    val roadsAvailable: List<String> = emptyList(),
    val relayAvailable: Boolean = false,
    val relayConfigured: Boolean = false,
    val lastRelayPollMs: Long = 0L,
    val lastRelayResultMs: Long = 0L,
    val relayQueueDepth: Int = 0
)

/** One road address the node named for itself, with the
 * road word for that address. No key material rides here. */
data class PcAddressInfo(
    val address: String,
    val road: String
)

/** One paired computer as lists may know it. No key
 * material lives in this record. The state word is judged
 * from the last successful word and whether this computer
 * is the one work goes to. */
data class PcComputerInfo(
    val id: String,
    val name: String,
    val address: String,
    val linkRoad: String,
    val version: String,
    val os: String,
    val lastWordMs: Long,
    val selected: Boolean,
    val macAddresses: List<String>,
    val state: String,
    val addresses: List<PcAddressInfo> = emptyList(),
    val roadsAvailable: List<String> = emptyList(),
    val relayAvailable: Boolean = false,
    val relayConfigured: Boolean = false,
    val lastRelayPollMs: Long = 0L,
    val lastRelayResultMs: Long = 0L,
    val relayQueueDepth: Int = 0
)

/** Audit chain checking on the phone side, using exactly
 * the record shape and hash words the node writes, so a
 * tampered log is caught here even before its own verdict
 * is trusted. Secrets are scrubbed before anything renders. */
object PcAudit {
    const val GENESIS = "agt pc audit genesis"

    data class Verdict(val sound: Boolean, val words: String)

    fun verify(records: JsonArray): Verdict {
        var prev = GENESIS
        for (item in records) {
            if (!item.isJsonObject) {
                return Verdict(
                    false,
                    "The chain is broken. One record could not be read. " +
                        "Trust nothing after the break until you look."
                )
            }
            val rec = item.asJsonObject
            val seq = try {
                rec.get("seq")?.asLong ?: 0L
            } catch (e: Exception) {
                0L
            }
            if (rec.text("prevHash") != prev) {
                return Verdict(
                    false,
                    "The chain is broken. Record " + seq +
                        " does not link to the record before it. " +
                        "A record was removed or changed outside AGT. " +
                        "Trust nothing after the break until you look."
                )
            }
            val joined = listOf(
                seq.toString(), rec.text("at"), rec.text("action"),
                rec.text("target"), rec.text("outcome"),
                rec.text("approvalId"), rec.text("prevHash")
            ).joinToString("\n")
            val sum = MessageDigest.getInstance("SHA-256")
                .digest(joined.toByteArray(Charsets.UTF_8))
            val hash = sum.joinToString("") { "%02x".format(it) }
            if (hash != rec.text("hash")) {
                return Verdict(
                    false,
                    "The chain is broken. Record " + seq +
                        " does not match its own hash. " +
                        "It was changed outside AGT. " +
                        "Trust nothing after the break until you look."
                )
            }
            prev = rec.text("hash")
        }
        return Verdict(
            true,
            "The chain is sound. Every record links to the one " +
                "before it and matches its hash."
        )
    }

    /** Cut anything that looks like a secret out of one
     * audit field before it renders. The node never writes
     * secrets, and this stands guard anyway. */
    fun scrub(text: String): String {
        var out = text
        val patterns = listOf(
            Regex("(?i)(password|passwd|token|secret|api key|private key|authorization)\\s*[:=]\\s*\\S+"),
            Regex("(?i)\\bbearer\\s+\\S+"),
            Regex("\\b[A-Za-z0-9+/]{40,}={0,2}\\b")
        )
        for (pattern in patterns) {
            out = pattern.replace(out, "cut for safety")
        }
        return out.take(240)
    }
}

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

    /** Socket free proof seam. When set, one rpc road
     * attempt hands its sealed envelope here by address
     * word instead of opening a socket. Production
     * leaves this empty and the socket road stands. */
    internal var rpcTransportOverride:
        ((String, JsonObject) -> JsonObject)? = null

    /** How long one relay fallback waits for the node
     * to poll and answer. Bounded at 25 seconds in
     * production. Proof may shorten the wait. */
    internal var relayWaitMs: Long = 25_000L

    private class RelayWaiter(
        val jobId: String,
        val nodeId: String,
        val envelope: JsonObject,
        val deadlineMs: Long
    ) {
        val latch = CountDownLatch(1)
        @Volatile var answer: JsonObject? = null
        var claimed: Boolean = false
    }

    private val relayLock = Object()
    private val relayQueue = mutableListOf<RelayWaiter>()
    private val relaySeenNonces = LinkedHashMap<String, Long>()
    private val relayLastPollMs = mutableMapOf<String, Long>()
    private val relayLastResultMs = mutableMapOf<String, Long>()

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
        val claimId: String,
        val nodeId: String = "",
        val version: String = "",
        val os: String = "",
        val macAddresses: List<String> = emptyList(),
        val lastWordMs: Long = 0L,
        val addresses: List<PcAddressInfo> = emptyList()
    ) {
        val id: String
            get() = nodeId.ifEmpty { nodeName.lowercase() + "@" + address }
    }

    private val registryFile = File(dir, "computers.json")
    private val registryCacheLock = Object()
    private var registryCacheStamp: String = ""
    private var registryCache: Pair<List<Stored>, String>? = null
    private val derivedKeyCache =
        java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    private val cachedEcParams: ECParameterSpec by lazy {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), random)
        (generator.generateKeyPair().public as ECPublicKey).params
    }
    private var relayNoncePruneCounter: Int = 0

    private fun readStored(file: File): Stored? {
        if (!file.isFile) return null
        return try {
            val obj = JsonParser.parseString(file.readText()).asJsonObject
            storedFrom(obj).takeIf {
                it.address.isNotEmpty() && it.nodePublicKey.size == 65 &&
                    it.phonePublicKey.size == 65 &&
                    it.phonePrivateKey.isNotEmpty()
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun storedFrom(obj: JsonObject): Stored {
        val macs = mutableListOf<String>()
        val macArray = obj.get("macAddresses")
        if (macArray != null && macArray.isJsonArray) {
            for (item in macArray.asJsonArray) {
                if (item.isJsonPrimitive) macs += item.asString
            }
        }
        val address = obj.text("address")
        val linkRoad = obj.text("linkRoad").ifEmpty { "wifi" }
        val book = parseAddressEntries(obj.get("addresses"))
        return Stored(
            address = address,
            nodeName = obj.text("nodeName"),
            nodePublicKey = decode64(obj.text("nodePublicKey")),
            phonePublicKey = decode64(obj.text("phonePublicKey")),
            phonePrivateKey = decode64(obj.text("phonePrivateKey")),
            linkRoad = linkRoad,
            claimId = obj.text("claimId"),
            nodeId = obj.text("nodeId"),
            version = obj.text("version"),
            os = obj.text("os"),
            macAddresses = macs,
            lastWordMs = try {
                obj.get("lastWordMs")?.asLong ?: 0L
            } catch (e: Exception) {
                0L
            },
            addresses = book.ifEmpty {
                if (address.isEmpty()) {
                    emptyList()
                } else {
                    listOf(PcAddressInfo(address, linkRoad))
                }
            }
        )
    }

    /** Read one address book as the node names it in
     * status, or as this phone stored it. Entries may be
     * plain address words or records carrying address,
     * host or ip beside port and a road or kind word.
     * The book stays bounded, in the order given, with
     * repeats folded away. Anything that cannot be an
     * address word is dropped here, and the local road
     * check still stands at dial time. */
    private fun parseAddressEntries(
        node: com.google.gson.JsonElement?
    ): List<PcAddressInfo> {
        if (node == null || !node.isJsonArray) return emptyList()
        val out = mutableListOf<PcAddressInfo>()
        val seen = mutableSetOf<String>()
        for (item in node.asJsonArray) {
            if (out.size >= MAX_ADDRESS_BOOK) break
            var address = ""
            var road = ""
            var port = 0
            if (item.isJsonPrimitive) {
                address = try { item.asString } catch (e: Exception) { "" }
            } else if (item.isJsonObject) {
                val entry = item.asJsonObject
                address = entry.text("address")
                    .ifEmpty { entry.text("host") }
                    .ifEmpty { entry.text("ip") }
                road = entry.text("road")
                    .ifEmpty { entry.text("kind") }
                    .ifEmpty { entry.text("interface") }
                port = try {
                    entry.get("port")?.asInt ?: 0
                } catch (e: Exception) {
                    0
                }
            }
            address = address.trim()
            if (address.startsWith("http://", true)) {
                address = address.substring(7)
            }
            address = address.substringBefore('/').trim()
            if (port in 1..65535 && port != NODE_PORT &&
                !address.contains(':')
            ) {
                address = address + ":" + port
            }
            if (address.isEmpty() || address.length > 255 ||
                address.any { it.isWhitespace() } ||
                address.startsWith("https://", true)
            ) {
                continue
            }
            if (!seen.add(address.lowercase())) continue
            out += PcAddressInfo(address, cleanRoadWord(road))
        }
        return out
    }

    private fun cleanRoadWord(word: String): String {
        val clean = word.lowercase()
        return when {
            clean.contains("cord") || clean.contains("usb") ||
                clean.contains("tether") -> "cord"
            clean.contains("wifi") || clean.contains("wi fi") ||
                clean.contains("wireless") -> "wifi"
            clean.contains("loopback") -> "loopback"
            clean.contains("internet") || clean.contains("relay") ->
                "internet"
            else -> ""
        }
    }

    /** The road words this computer can be reached by,
     * in the order work prefers them. The internet word
     * stands only when the pair holds a node id the
     * relay can be keyed by. */
    private fun roadsOf(stored: Stored): List<String> {
        val found = mutableSetOf<String>()
        cleanRoadWord(stored.linkRoad).takeIf { it.isNotEmpty() }
            ?.let { found += it }
        for (entry in stored.addresses) {
            cleanRoadWord(entry.road).takeIf {
                it.isNotEmpty() && it != "internet"
            }?.let { found += it }
        }
        if (stored.nodeId.isNotEmpty()) found += "internet"
        return listOf("cord", "wifi", "loopback", "internet")
            .filter { it in found }
    }

    private fun storedJson(stored: Stored): JsonObject =
        JsonObject().apply {
            addProperty("address", stored.address)
            addProperty("nodeName", stored.nodeName)
            addProperty("nodePublicKey", encode64(stored.nodePublicKey))
            addProperty("phonePublicKey", encode64(stored.phonePublicKey))
            addProperty("phonePrivateKey", encode64(stored.phonePrivateKey))
            addProperty("linkRoad", stored.linkRoad)
            addProperty("claimId", stored.claimId)
            addProperty("nodeId", stored.nodeId)
            addProperty("version", stored.version)
            addProperty("os", stored.os)
            val macs = JsonArray()
            for (mac in stored.macAddresses) macs.add(mac)
            add("macAddresses", macs)
            val book = JsonArray()
            for (entry in stored.addresses) {
                book.add(JsonObject().apply {
                    addProperty("address", entry.address)
                    addProperty("road", entry.road)
                })
            }
            add("addresses", book)
            addProperty("lastWordMs", stored.lastWordMs)
        }

    private fun writeStored(file: File, stored: Stored) {
        dir.mkdirs()
        val obj = storedJson(stored)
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

    // ---- many computers registry ----

    /** Every paired computer, oldest pair first. The
     * registry file holds them all. A lone pair file from
     * an older build reads as the one computer it always
     * was, so upgrading never loses a pair. */
    private fun registryStamp(): String {
        fun part(file: File): String =
            if (file.isFile) {
                file.lastModified().toString() + ":" +
                    file.length().toString()
            } else {
                "none"
            }
        return part(registryFile) + "|" + part(pairFile)
    }

    /**
     * Registry reading with stamp discipline. Relay polls
     * can arrive often while the phone is dark, and each
     * one used to read and parse the whole registry. The
     * stamp covers both registry files, and every write
     * through this client clears the cache at once.
     */
    private fun readRegistry(): Pair<List<Stored>, String> {
        val stamp = registryStamp()
        synchronized(registryCacheLock) {
            val cached = registryCache
            if (cached != null && registryCacheStamp == stamp) {
                return cached
            }
        }
        val fresh = readRegistryUncached()
        synchronized(registryCacheLock) {
            if (registryStamp() == stamp) {
                registryCache = fresh
                registryCacheStamp = stamp
            }
        }
        return fresh
    }

    private fun readRegistryUncached(): Pair<List<Stored>, String> {
        if (registryFile.isFile) {
            try {
                val obj = JsonParser.parseString(
                    registryFile.readText()
                ).asJsonObject
                val list = mutableListOf<Stored>()
                val array = obj.get("computers")
                if (array != null && array.isJsonArray) {
                    for (item in array.asJsonArray) {
                        if (!item.isJsonObject) continue
                        val stored = try {
                            storedFrom(item.asJsonObject)
                        } catch (e: Exception) {
                            null
                        }
                        if (stored != null &&
                            stored.address.isNotEmpty() &&
                            stored.nodePublicKey.size == 65 &&
                            stored.phonePublicKey.size == 65 &&
                            stored.phonePrivateKey.isNotEmpty()
                        ) {
                            list += stored
                        }
                    }
                }
                val selected = obj.text("selected")
                return list to selected.ifEmpty {
                    list.firstOrNull()?.id ?: ""
                }
            } catch (e: Exception) {
                // A broken registry falls back to the pair
                // mirror below rather than claiming no pair.
            }
        }
        val legacy = readStored(pairFile)
        return if (legacy != null) {
            listOf(legacy) to legacy.id
        } else {
            emptyList<Stored>() to ""
        }
    }

    /** Write the registry and mirror the chosen computer
     * into the old pair file, so an older build still
     * finds the pair it expects. Owner only, like keys. */
    @Synchronized
    private fun writeRegistry(list: List<Stored>, selectedId: String) {
        synchronized(registryCacheLock) {
            registryCache = null
            registryCacheStamp = ""
        }
        dir.mkdirs()
        val selected = list.firstOrNull { it.id == selectedId }
            ?: list.firstOrNull()
        val obj = JsonObject().apply {
            addProperty("selected", selected?.id ?: "")
            val array = JsonArray()
            for (stored in list) array.add(storedJson(stored))
            add("computers", array)
        }
        val tmp = File(dir, registryFile.name + ".tmp")
        tmp.writeText(obj.toString())
        ownerOnly(tmp)
        if (!tmp.renameTo(registryFile)) {
            registryFile.writeText(obj.toString())
            tmp.delete()
        }
        ownerOnly(registryFile)
        if (selected != null) {
            writeStored(pairFile, selected)
        } else {
            pairFile.delete()
            registryFile.delete()
        }
    }

    private fun ownerOnly(file: File) {
        try {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        } catch (e: Exception) {
        }
    }

    private fun selectedStored(): Stored? {
        val (list, selectedId) = readRegistry()
        return list.firstOrNull { it.id == selectedId }
            ?: list.firstOrNull()
    }

    /** Resolve one computer by exact name or id. An
     * unknown name sends nothing, ever. */
    private fun resolve(computer: String): Stored {
        val (list, _) = readRegistry()
        val wanted = computer.trim()
        return list.firstOrNull { it.id == wanted }
            ?: list.firstOrNull {
                it.nodeName.equals(wanted, ignoreCase = true)
            }
            ?: throw PcNodeException(
                "unknown_computer",
                "No paired computer is named " + wanted +
                    ". Nothing was sent. Pick a computer from the list."
            )
    }

    private fun relayPolling(stored: Stored): Boolean {
        if (stored.nodeId.isEmpty()) return false
        val lastPoll = synchronized(relayLock) {
            relayLastPollMs[stored.nodeId] ?: 0L
        }
        return lastPoll > 0 &&
            System.currentTimeMillis() - lastPoll < 45_000L
    }

    private fun stateWord(stored: Stored, selected: Boolean): String {
        val now = System.currentTimeMillis()
        val age = now - stored.lastWordMs
        val polling = relayPolling(stored)
        return when {
            polling && selected -> "driving now"
            polling -> "holding"
            selected && stored.lastWordMs > 0 && age < 10 * 60_000L ->
                "driving now"
            stored.lastWordMs > 0 && age < 10 * 60_000L -> "holding"
            stored.lastWordMs > 0 -> "asleep"
            selected -> "asleep"
            else -> "asleep"
        }
    }

    fun computers(): List<PcComputerInfo> {
        val (list, selectedId) = readRegistry()
        return list.map { stored ->
            val selected = stored.id == selectedId ||
                (selectedId.isEmpty() && stored === list.firstOrNull())
            PcComputerInfo(
                id = stored.id,
                name = stored.nodeName,
                address = stored.address,
                linkRoad = stored.linkRoad,
                version = stored.version,
                os = stored.os,
                lastWordMs = stored.lastWordMs,
                selected = selected,
                macAddresses = stored.macAddresses,
                state = stateWord(stored, selected),
                addresses = stored.addresses,
                roadsAvailable = roadsOf(stored),
                relayAvailable = relayPolling(stored),
                relayConfigured = stored.nodeId.isNotEmpty(),
                lastRelayPollMs = synchronized(relayLock) {
                    relayLastPollMs[stored.nodeId] ?: 0L
                },
                lastRelayResultMs = synchronized(relayLock) {
                    relayLastResultMs[stored.nodeId] ?: 0L
                },
                relayQueueDepth = synchronized(relayLock) {
                    relayQueue.count { it.nodeId == stored.nodeId }
                }
            )
        }
    }

    fun info(): PcPairInfo {
        val pair = selectedStored()
        val pending = readStored(pendingFile)
        return PcPairInfo(
            paired = pair != null,
            nodeName = pair?.nodeName ?: "",
            address = pair?.address ?: pending?.address ?: "",
            linkRoad = pair?.linkRoad ?: "none",
            pendingState = if (pending != null) "pending" else "",
            pendingNodeName = pending?.nodeName ?: "",
            addresses = pair?.addresses ?: emptyList(),
            roadsAvailable = pair?.let { roadsOf(it) } ?: emptyList(),
            relayAvailable = pair?.let { relayPolling(it) } ?: false,
            relayConfigured = pair?.nodeId?.isNotEmpty() ?: false,
            lastRelayPollMs = pair?.let {
                synchronized(relayLock) {
                    relayLastPollMs[it.nodeId] ?: 0L
                }
            } ?: 0L,
            lastRelayResultMs = pair?.let {
                synchronized(relayLock) {
                    relayLastResultMs[it.nodeId] ?: 0L
                }
            } ?: 0L,
            relayQueueDepth = pair?.let {
                synchronized(relayLock) {
                    relayQueue.count { waiter ->
                        waiter.nodeId == it.nodeId
                    }
                }
            } ?: 0
        )
    }

    /** Pick which computer work goes to. The pick is
     * stored, and every later call without a name routes
     * to this computer and nowhere else. */
    @Synchronized
    fun selectComputer(computer: String): PcComputerInfo {
        val target = resolve(computer)
        val (list, _) = readRegistry()
        writeRegistry(list, target.id)
        return computers().first { it.id == target.id }
    }

    /** Rename one computer on the computer itself, then
     * here. A name another paired computer already holds
     * is refused before anything is sent. */
    @Synchronized
    fun renameComputer(computer: String, newName: String): JsonObject {
        val clean = newName.trim()
        if (clean.isEmpty() || clean.length > 48) {
            throw PcNodeException(
                "bad_name",
                "Give the computer a short name, up to 48 characters."
            )
        }
        val target = resolve(computer)
        val (list, selectedId) = readRegistry()
        if (list.any {
                it.id != target.id &&
                    it.nodeName.equals(clean, ignoreCase = true)
            }
        ) {
            throw PcNodeException(
                "name_taken",
                "Another paired computer already stands as " + clean +
                    ". Nothing was sent. Pick a different name."
            )
        }
        val answer = rpcOn(
            target, "computer.rename",
            JsonObject().apply { addProperty("name", clean) }
        )
        val landed = answer.text("computerName").ifEmpty { clean }
        val updated = list.map {
            if (it.id == target.id) {
                it.copy(
                    nodeName = landed,
                    nodeId = answer.text("nodeId").ifEmpty { it.nodeId },
                    lastWordMs = System.currentTimeMillis()
                )
            } else {
                it
            }
        }
        writeRegistry(updated, selectedId)
        return JsonObject().apply {
            addProperty("done", true)
            addProperty("computerName", landed)
            addProperty(
                "words",
                answer.text("words").ifEmpty {
                    "This computer now stands in the list as " + landed + "."
                }
            )
        }
    }

    /** Emergency revoke for one named computer. The word
     * goes to the computer when it can be reached, and
     * the phone keys wipe at once either way. When the
     * computer is unreachable the seven day pair lease is
     * the honest bound, and the words say so. */
    @Synchronized
    fun revokeComputer(computer: String): JsonObject {
        val target = resolve(computer)
        var reached = false
        var nodeWords = ""
        try {
            val answer = rpcOn(target, "pair.revoke", JsonObject())
            reached = true
            nodeWords = answer.text("words")
        } catch (e: Exception) {
            reached = false
        }
        val (list, selectedId) = readRegistry()
        val remaining = list.filter { it.id != target.id }
        val nextSelected = if (selectedId == target.id) {
            remaining.firstOrNull()?.id ?: ""
        } else {
            selectedId
        }
        writeRegistry(remaining, nextSelected)
        if (readStored(pendingFile)?.nodeId == target.nodeId &&
            target.nodeId.isNotEmpty()
        ) {
            pendingFile.delete()
        }
        return JsonObject().apply {
            addProperty("revoked", true)
            addProperty("computer", target.nodeName)
            addProperty("nodeReached", reached)
            addProperty("phoneKeysWiped", true)
            addProperty(
                "words",
                if (reached) {
                    nodeWords.ifEmpty {
                        "Revoked. Keys are wiped on this phone and on " +
                            target.nodeName +
                            ", and the old pair is refused from now on."
                    }
                } else {
                    "Revoked on this phone. Keys here are wiped at once, " +
                        "so this phone can no longer drive " +
                        target.nodeName +
                        ". That computer could not be reached, so its " +
                        "pair lease is the bound: renewals have stopped " +
                        "and within seven days it refuses and wipes the " +
                        "old pair on its own. Pairing again needs a " +
                        "fresh code on that computer screen, confirmed " +
                        "by you."
                }
            )
        }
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
        val offerNodeId = offer.text("nodeId")
        if (offerNodeId.isNotEmpty() &&
            readRegistry().first.any { it.nodeId == offerNodeId }
        ) {
            throw PcNodeException(
                "already_paired",
                nodeName + " is already paired to this phone. " +
                    "It stands in the computers list. Nothing was sent."
            )
        }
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
            claimId = claimId,
            nodeId = offerNodeId,
            version = offer.text("version"),
            addresses = listOf(
                PcAddressInfo(target.display, target.road)
            )
        )
        if (state == "confirmed") {
            promotePair(stored)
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
            val pair = selectedStored()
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
            "confirmed" -> promotePair(pending)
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

    /** A confirmed pair joins the registry beside the
     * others, never replacing them, and becomes the
     * computer work goes to. A display name another
     * computer already holds gains a number here, and
     * renaming settles it properly. */
    @Synchronized
    private fun promotePair(stored: Stored) {
        val (list, _) = readRegistry()
        val others = list.filter {
            stored.nodeId.isEmpty() || it.nodeId != stored.nodeId
        }
        var display = stored.nodeName
        if (others.any {
                it.nodeName.equals(display, ignoreCase = true)
            }
        ) {
            var count = 2
            while (others.any {
                    it.nodeName.equals(
                        display + " " + count, ignoreCase = true
                    )
                }
            ) {
                count += 1
            }
            display = display + " " + count
        }
        val landed = stored.copy(
            nodeName = display,
            lastWordMs = System.currentTimeMillis()
        )
        writeRegistry(others + landed, landed.id)
        pendingFile.delete()
        try {
            syncStatus(landed.nodeName)
        } catch (e: Exception) {
            // The pair stands. Readings fill in on the
            // next successful word.
        }
    }

    /** Read status from one named computer and store
     * what the list shows: version, system, wake
     * addresses, road and the time of this word. */
    fun syncStatus(computer: String): JsonObject {
        val target = resolve(computer)
        val status = rpcOn(target, "status", JsonObject())
        storeStatus(target.id, status)
        return status
    }

    @Synchronized
    private fun storeStatus(id: String, status: JsonObject) {
        val macs = mutableListOf<String>()
        val macArray = status.get("macAddresses")
        if (macArray != null && macArray.isJsonArray) {
            for (item in macArray.asJsonArray) {
                if (item.isJsonObject) {
                    val mac = item.asJsonObject.text("mac")
                    if (mac.isNotEmpty()) macs += mac
                } else if (item.isJsonPrimitive) {
                    macs += item.asString
                }
            }
        }
        val linkNode = status.get("link")
        val link = if (linkNode != null && linkNode.isJsonObject) {
            linkNode.asJsonObject.text("road").lowercase()
        } else {
            status.text("link").lowercase()
        }
        val bookNode = status.get("addresses")
        val refreshedBook = if (bookNode != null &&
            bookNode.isJsonArray
        ) {
            parseAddressEntries(bookNode)
        } else {
            null
        }
        val (list, selectedId) = readRegistry()
        val updated = list.map { stored ->
            if (stored.id != id) {
                stored
            } else {
                stored.copy(
                    nodeId = status.text("nodeId")
                        .ifEmpty { stored.nodeId },
                    version = status.text("version")
                        .ifEmpty { stored.version },
                    os = status.text("os").ifEmpty { stored.os },
                    macAddresses = macs.ifEmpty { stored.macAddresses },
                    addresses = refreshedBook ?: stored.addresses,
                    linkRoad = when {
                        stored.linkRoad == "internet" -> "internet"
                        link.contains("cord") -> "cord"
                        link.contains("wifi") -> "wifi"
                        link.contains("loopback") -> "loopback"
                        link.contains("internet") -> "internet"
                        else -> stored.linkRoad
                    },
                    lastWordMs = System.currentTimeMillis()
                )
            }
        }
        writeRegistry(updated, selectedId)
    }

    @Synchronized
    private fun touchLastWord(id: String) {
        val (list, selectedId) = readRegistry()
        if (list.none { it.id == id }) return
        writeRegistry(
            list.map {
                if (it.id == id) {
                    it.copy(lastWordMs = System.currentTimeMillis())
                } else {
                    it
                }
            },
            selectedId
        )
    }

    private fun dedupeBook(
        entries: List<PcAddressInfo>
    ): List<PcAddressInfo> {
        val seen = mutableSetOf<String>()
        val out = mutableListOf<PcAddressInfo>()
        for (entry in entries) {
            if (out.size >= MAX_ADDRESS_BOOK) break
            if (entry.address.isEmpty()) continue
            if (seen.add(entry.address.lowercase())) out += entry
        }
        return out
    }

    /** The road that just answered becomes the stored
     * road. The address book keeps every other road
     * behind it. A pair wiped while work was in flight
     * is never raised again by this write. */
    @Synchronized
    private fun promoteWorking(
        pair: Stored, address: String, road: String
    ) {
        val (list, selectedId) = readRegistry()
        if (list.none { it.id == pair.id }) return
        val updated = list.map { stored ->
            if (stored.id != pair.id) {
                stored
            } else {
                stored.copy(
                    address = address,
                    linkRoad = road,
                    addresses = if (road == "internet") {
                        stored.addresses
                    } else {
                        dedupeBook(
                            listOf(PcAddressInfo(address, road)) +
                                stored.addresses
                        )
                    },
                    lastWordMs = System.currentTimeMillis()
                )
            }
        }
        writeRegistry(updated, selectedId)
    }

    /** Point the standing pair at a new address, the cord
     * out road: same keys, same pair, new road word. The
     * node is asked for status first so a wrong address is
     * named before anything is stored. */
    @Synchronized
    fun updateAddress(address: String, computer: String = ""): JsonObject {
        val pair = if (computer.isBlank()) {
            selectedStored() ?: throw PcNodeException(
                "not_paired",
                "No computer is paired yet. Pair first, then the address can move."
            )
        } else {
            resolve(computer)
        }
        val target = parseAddress(address)
        val moved = pair.copy(
            address = target.display,
            linkRoad = target.road,
            addresses = dedupeBook(
                listOf(PcAddressInfo(target.display, target.road)) +
                    pair.addresses
            )
        )
        val status = rpcOn(
            moved, "status", JsonObject(), allowFallbacks = false
        )
        val (list, selectedId) = readRegistry()
        writeRegistry(
            list.map { if (it.id == pair.id) moved else it },
            selectedId
        )
        storeStatus(pair.id, status)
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
        val pair = selectedStored()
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
        if (pair != null) {
            val (list, selectedId) = readRegistry()
            val remaining = list.filter { it.id != pair.id }
            writeRegistry(
                remaining,
                if (selectedId == pair.id) {
                    remaining.firstOrNull()?.id ?: ""
                } else {
                    selectedId
                }
            )
        }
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
        val pair = selectedStored() ?: throw PcNodeException(
            "not_paired",
            "No computer is paired yet. Open the PC section and pair first."
        )
        val answer = rpcOn(pair, method, params)
        if (method == "status") {
            storeStatus(pair.id, answer)
        } else {
            touchLastWord(pair.id)
        }
        return answer
    }

    /** One encrypted call to a named computer. An unknown
     * name is refused before any socket opens, so work
     * can never land on the wrong computer. */
    fun rpcTo(
        computer: String, method: String, params: JsonObject
    ): JsonObject {
        val pair = resolve(computer)
        val answer = rpcOn(pair, method, params)
        if (method == "status") {
            storeStatus(pair.id, answer)
        } else {
            touchLastWord(pair.id)
        }
        return answer
    }

    /** One sealed call, many roads. The stored address
     * is tried first, then every address book entry in
     * order, but only while a road proves unreachable
     * before the call is sent. Once a road answers, or
     * the call may have run, no second road repeats it.
     * The road that answers is promoted and stored.
     * When every local road is unreachable the same
     * sealed envelope waits on the internet relay,
     * keyed by node id, for a bounded 25 seconds. */
    private fun rpcOn(
        pair: Stored,
        method: String,
        params: JsonObject,
        allowFallbacks: Boolean = true
    ): JsonObject {
        val id = UUID.randomUUID().toString()
        val plain = JsonObject().apply {
            addProperty("id", id)
            addProperty("method", method)
            add("params", params)
        }
        val key = deriveKey(pair)
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        val sealed = seal(
            key, nonce, plain.toString().toByteArray(Charsets.UTF_8)
        )
        val envelope = JsonObject().apply {
            addProperty("nonce", encode64(nonce))
            addProperty("ciphertext", encode64(sealed))
        }
        val candidates = if (allowFallbacks) {
            dedupeBook(
                listOf(PcAddressInfo(pair.address, pair.linkRoad)) +
                    pair.addresses
            )
        } else {
            listOf(PcAddressInfo(pair.address, pair.linkRoad))
        }
        var lastUnreachable: PcNodeException? = null
        for (candidate in candidates) {
            var answered = false
            var workingAddress = candidate.address
            var workingRoad = cleanRoadWord(candidate.road)
            try {
                val target = parseAddress(candidate.address)
                workingAddress = target.display
                if (workingRoad.isEmpty() ||
                    workingRoad == "internet"
                ) {
                    workingRoad = target.road
                }
                val answer = rpcTransportOverride?.invoke(
                    target.display, envelope
                ) ?: httpJson(target, "POST", "/rpc", envelope)
                answered = true
                val result = openReply(key, id, answer)
                promoteWorking(pair, workingAddress, workingRoad)
                return result
            } catch (e: PcApprovalRequired) {
                if (answered) {
                    promoteWorking(pair, workingAddress, workingRoad)
                }
                throw e
            } catch (e: PcNodeException) {
                if (answered) {
                    promoteWorking(pair, workingAddress, workingRoad)
                    throw e
                }
                if (allowFallbacks &&
                    (e.code == "node_unreachable" ||
                        e.code == "bad_address")
                ) {
                    lastUnreachable = e
                    continue
                }
                throw e
            }
        }
        if (!allowFallbacks || pair.nodeId.isEmpty()) {
            throw lastUnreachable ?: PcNodeException(
                "node_unreachable",
                "The computer could not be reached. Check that " +
                    "AGT on PC is open and that a road is up."
            )
        }
        val answer = relayRpc(pair, id, envelope)
        try {
            val result = openReply(key, id, answer)
            promoteWorking(pair, pair.address, "internet")
            return result
        } catch (e: PcApprovalRequired) {
            promoteWorking(pair, pair.address, "internet")
            throw e
        } catch (e: PcNodeException) {
            promoteWorking(pair, pair.address, "internet")
            throw e
        }
    }

    /** Open one sealed rpc reply and judge it. Shared
     * by every road so a reply means the same thing
     * however it arrived. */
    private fun openReply(
        key: ByteArray, id: String, answer: JsonObject
    ): JsonObject {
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
            JsonParser.parseString(
                String(opened, Charsets.UTF_8)
            ).asJsonObject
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

    /** Queue the sealed envelope for the node to poll
     * over the internet road and wait, bounded, for its
     * sealed reply. The queue is keyed by node id, so
     * one computer can never take another computer
     * work. A late reply finds no waiter and is dropped. */
    private fun relayRpc(
        pair: Stored, id: String, envelope: JsonObject
    ): JsonObject {
        if (envelope.toString().length > MAX_BODY_BYTES) {
            throw PcNodeException(
                "node_unreachable",
                "The computer could not be reached on a local " +
                    "road, and that call is too large for the " +
                    "internet fallback. Bring a local road up " +
                    "and try again."
            )
        }
        val waiter = RelayWaiter(
            jobId = id,
            nodeId = pair.nodeId,
            envelope = envelope,
            deadlineMs = System.currentTimeMillis() + relayWaitMs
        )
        synchronized(relayLock) {
            val now = System.currentTimeMillis()
            relayQueue.removeAll { it.deadlineMs <= now }
            val mine = relayQueue.count { it.nodeId == pair.nodeId }
            if (mine >= MAX_RELAY_PER_NODE ||
                relayQueue.size >= MAX_RELAY_TOTAL
            ) {
                throw PcNodeException(
                    "node_unreachable",
                    "The computer could not be reached, and the " +
                        "internet fallback line is full. Wait a " +
                        "moment and try again."
                )
            }
            relayQueue += waiter
        }
        try {
            waiter.latch.await(relayWaitMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            synchronized(relayLock) { relayQueue.remove(waiter) }
        }
        return waiter.answer ?: throw PcNodeException(
            "node_unreachable",
            "The computer could not be reached on the cord, " +
                "the WiFi or the internet fallback. Check " +
                "that AGT on PC is open and online, then " +
                "try again."
        )
    }

    /** The internet relay door. No dashboard session
     * stands here. The node proves itself with a word
     * sealed under the pair key: purpose relay, a fresh
     * time, and one action, poll or result. A poll
     * hands over the oldest queued sealed job for that
     * node id, once. A result carries the sealed rpc
     * reply envelope and completes the waiting call.
     * Every refusal reads the same, so this door tells
     * a stranger nothing about which pairs stand. */
    fun relayHandle(body: JsonObject): JsonObject {
        fun refuse(): Nothing = throw PcNodeException(
            "relay_auth",
            "The relay word could not be verified. Nothing " +
                "was handed over and nothing ran."
        )
        val nodeId = body.text("nodeId")
        if (nodeId.isEmpty() || nodeId.length > 128) refuse()
        val outerPurpose = body.text("purpose")
        if (outerPurpose.isNotEmpty() && outerPurpose != "relay") {
            refuse()
        }
        val stored = readRegistry().first
            .firstOrNull { it.nodeId == nodeId } ?: refuse()
        val nonceText = body.text("nonce")
        val cipherText = body.text("ciphertext")
        if (nonceText.isEmpty() || cipherText.isEmpty() ||
            cipherText.length > MAX_BODY_BYTES * 2
        ) {
            refuse()
        }
        val plain = try {
            val nonce = decode64(nonceText)
            if (nonce.size != 12) refuse()
            val opened = open(
                deriveKey(stored), nonce, decode64(cipherText)
            )
            JsonParser.parseString(
                String(opened, Charsets.UTF_8)
            ).asJsonObject
        } catch (e: PcNodeException) {
            throw e
        } catch (e: Exception) {
            refuse()
        }
        if (plain.text("purpose") != "relay") refuse()
        val ts = try {
            plain.get("ts")?.asLong ?: 0L
        } catch (e: Exception) {
            0L
        }
        val now = System.currentTimeMillis()
        if (ts <= 0 || kotlin.math.abs(now - ts) > RELAY_FRESH_MS) {
            refuse()
        }
        synchronized(relayLock) {
            val seenKey = nodeId + ":" + nonceText
            val expiry = relaySeenNonces[seenKey]
            if (expiry != null && expiry > now) refuse()
            relayNoncePruneCounter += 1
            if (relaySeenNonces.size >= 128 ||
                relayNoncePruneCounter >= 64
            ) {
                relayNoncePruneCounter = 0
                relaySeenNonces.entries.removeAll {
                    it.value <= now
                }
            }
            while (relaySeenNonces.size >= MAX_RELAY_SEEN) {
                val oldest = relaySeenNonces.keys.firstOrNull()
                    ?: break
                relaySeenNonces.remove(oldest)
            }
            relaySeenNonces[seenKey] = now + RELAY_FRESH_MS
        }
        ResidualCounters.record(
            "relay." + plain.text("action").take(32)
        )
        return when (plain.text("action")) {
            "heartbeat" -> {
                synchronized(relayLock) {
                    relayLastPollMs[nodeId] = now
                }
                JsonObject().apply {
                    addProperty("ok", true)
                    add("job", com.google.gson.JsonNull.INSTANCE)
                    addProperty("words", "Relay heartbeat received.")
                }
            }
            "poll" -> {
                synchronized(relayLock) {
                    relayLastPollMs[nodeId] = now
                }
                val waiter = synchronized(relayLock) {
                    relayQueue.removeAll { it.deadlineMs <= now }
                    val found = relayQueue.firstOrNull {
                        it.nodeId == nodeId && !it.claimed
                    }
                    found?.claimed = true
                    found
                }
                JsonObject().apply {
                    addProperty("ok", true)
                    if (waiter == null) {
                        add("job", com.google.gson.JsonNull.INSTANCE)
                        addProperty(
                            "words",
                            "No work is waiting on the relay."
                        )
                    } else {
                        add("job", JsonObject().apply {
                            addProperty("jobId", waiter.jobId)
                            addProperty("nodeId", waiter.nodeId)
                            add("envelope", waiter.envelope.deepCopy())
                        })
                    }
                }
            }
            "result" -> {
                val jobId = plain.text("jobId")
                val envelopeNode = plain.get("envelope")
                if (jobId.isEmpty() || envelopeNode == null ||
                    !envelopeNode.isJsonObject
                ) {
                    refuse()
                }
                val envelope = envelopeNode.asJsonObject
                if (envelope.text("nonce").isEmpty() ||
                    envelope.text("ciphertext").isEmpty() ||
                    envelope.text("ciphertext").length >
                    MAX_BODY_BYTES * 2
                ) {
                    refuse()
                }
                val waiter = synchronized(relayLock) {
                    relayLastResultMs[nodeId] = now
                    val found = relayQueue.firstOrNull {
                        it.nodeId == nodeId && it.jobId == jobId
                    }
                    if (found != null) relayQueue.remove(found)
                    found
                }
                if (waiter == null) {
                    JsonObject().apply {
                        addProperty("ok", true)
                        addProperty("accepted", false)
                        addProperty(
                            "words",
                            "That relay answer came after the " +
                                "wait ended, so it was dropped."
                        )
                    }
                } else {
                    waiter.answer = envelope.deepCopy()
                    waiter.latch.countDown()
                    JsonObject().apply {
                        addProperty("ok", true)
                        addProperty("accepted", true)
                    }
                }
            }
            else -> refuse()
        }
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

    private fun ecParams(): ECParameterSpec = cachedEcParams

    private fun deriveKey(stored: Stored): ByteArray {
        val cacheKey = MessageDigest.getInstance("SHA-256")
            .digest(
                stored.phonePrivateKey +
                    stored.nodePublicKey +
                    stored.phonePublicKey
            )
            .joinToString("") { "%02x".format(it) }
        derivedKeyCache[cacheKey]?.let { return it.copyOf() }
        val derived = deriveKeyUncached(stored)
        if (derivedKeyCache.size >= 16) derivedKeyCache.clear()
        derivedKeyCache[cacheKey] = derived.copyOf()
        return derived
    }

    private fun deriveKeyUncached(stored: Stored): ByteArray {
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
        // The connect phase stands apart on purpose. A
        // road that never connects proves unreachable
        // before anything was sent, so another road may
        // carry the call. A break after the call went
        // out proves nothing, so no other road repeats
        // work that may already have run.
        val raw: ByteArray = Socket().use { socket ->
            try {
                socket.connect(
                    InetSocketAddress(target.host, target.port),
                    connectTimeoutMs
                )
            } catch (e: Exception) {
                throw PcNodeException(
                    "node_unreachable",
                    "The computer could not be reached on that " +
                        "road. Check that AGT on PC is open."
                )
            }
            socket.soTimeout = readTimeoutMs
            try {
                val out = socket.getOutputStream()
                out.write(head.toString().toByteArray(Charsets.UTF_8))
                if (payload != null) out.write(payload)
                out.flush()
                readAll(socket)
            } catch (e: SocketTimeoutException) {
                throw PcNodeException(
                    "node_timeout",
                    "The computer did not answer in time. The " +
                        "call may or may not have run, so it " +
                        "was not sent again on another road. " +
                        "Check the computer, then try again."
                )
            } catch (e: PcNodeException) {
                throw e
            } catch (e: Exception) {
                throw PcNodeException(
                    "node_timeout",
                    "The road broke while the computer was " +
                        "answering. The call may or may not " +
                        "have run, so it was not sent again " +
                        "on another road. Check the computer, " +
                        "then try again."
                )
            }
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
        private const val MAX_ADDRESS_BOOK = 16
        private const val MAX_RELAY_PER_NODE = 8
        private const val MAX_RELAY_TOTAL = 32
        private const val MAX_RELAY_SEEN = 512
        private const val RELAY_FRESH_MS = 120_000L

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
