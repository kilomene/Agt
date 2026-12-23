package com.novainc.agt.mesh

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.security.SecureRandom

/** One known mesh peer as the family record holds it. The
 * fingerprint is the identity. The computer fields name the
 * paired computer this peer was greeted through, when it was
 * greeted through one. Trust is the trust this phone holds for
 * the peer. The remote trust word is the trust that peer last
 * said it holds for this phone, kept apart so the two never
 * pretend to be each other. No private key material lives here. */
data class MeshPeer(
    val fingerprint: String,
    val name: String,
    val kind: String,
    val publicKey: String,
    val trust: String,
    val computerId: String = "",
    val computerName: String = "",
    val familyId: String = "",
    val familyName: String = "",
    val remoteTrustOfSelf: String = "",
    val protocolVersion: Int = MeshProtocol.VERSION,
    val lastSeenMs: Long = 0L,
    val endpoint: String = "",
    val appVersion: String = "",
    val deviceId: String = "",
    val capabilities: List<String> = emptyList(),
    val lastState: String = "",
    val lastError: String = ""
) {
    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("fingerprint", fingerprint)
        addProperty("fingerprintWords",
            MeshProtocol.fingerprintWords(fingerprint))
        addProperty("name", name)
        addProperty("kind", kind)
        addProperty("publicKey", publicKey)
        addProperty("trust", trust)
        addProperty("computerId", computerId)
        addProperty("computerName", computerName)
        addProperty("familyId", familyId)
        addProperty("familyName", familyName)
        addProperty("remoteTrustOfSelf", remoteTrustOfSelf)
        addProperty("protocolVersion", protocolVersion)
        addProperty("lastSeenMs", lastSeenMs)
        addProperty("endpoint", endpoint)
        addProperty("appVersion", appVersion)
        addProperty("deviceId", deviceId)
        val caps = JsonArray()
        capabilities.forEach { caps.add(it) }
        add("capabilities", caps)
        addProperty("lastState", lastState)
        addProperty("lastError", lastError)
    }
}

/** The family this phone stands in, as its own record holds it. */
data class MeshFamily(
    val id: String,
    val name: String
)

/**
 * The phone mesh record, kept in the app private folder the
 * caller hands in. The signing seed lives in its own owner only
 * file and never leaves it. The family record, the peer
 * registry, the outgoing sequence number and the seen sequence
 * numbers live beside it in one small record file, written whole
 * through a temporary file so a crash mid write never leaves a
 * torn record. Everything here only adds: pair keys and every
 * older record stand exactly as they stood.
 */
/** Where the mesh signing key lives. In the app this rides the
 * host identity AGT already holds, so the fingerprint in a
 * pairing code and the fingerprint on a signed envelope are one
 * identity. The key itself never crosses this seam. */
interface MeshIdentitySource {
    fun publicKeyBytes(): ByteArray
    fun sign(bytes: ByteArray): ByteArray
}

class MeshStore(
    private val dir: File,
    private val phoneName: String,
    private val identitySource: MeshIdentitySource? = null,
    /** The family record mirror the pairing screens read. When
     * set, the family id and name are kept there beside the
     * main record, so a pairing code this phone shows names
     * the same family the core record holds. */
    private val familyMirrorFile: File? = null
) {
    private val seedFile = File(dir, "mesh_seed.bin")
    private val recordFile = File(dir, "mesh.json")
    private val random = SecureRandom()

    @Volatile
    private var cachedSeed: ByteArray? = null

    private var recordCache: Pair<String, Record>? = null

    init {
        dir.mkdirs()
    }

    private class Record(
        var familyId: String = "",
        var familyName: String = "",
        var seq: Long = 0L,
        val seen: MutableMap<String, Long> = mutableMapOf(),
        val peers: MutableList<MeshPeer> = mutableListOf(),
        val pairingNonces: MutableMap<String, Long> = mutableMapOf(),
        val fleetSeen: MutableList<String> = mutableListOf()
    )

    // Identity

    @Synchronized
    private fun seed(): ByteArray {
        cachedSeed?.let { return it }
        val loaded = loadOrCreateSeed()
        cachedSeed = loaded
        return loaded
    }

    private fun loadOrCreateSeed(): ByteArray {
        if (seedFile.isFile) {
            val raw = try {
                seedFile.readBytes()
            } catch (e: Exception) {
                ByteArray(0)
            }
            if (raw.size == 32) return raw
        }
        val seed = ByteArray(32)
        random.nextBytes(seed)
        dir.mkdirs()
        val tmp = File(dir, seedFile.name + ".tmp")
        tmp.writeBytes(seed)
        ownerOnly(tmp)
        if (!tmp.renameTo(seedFile)) {
            seedFile.writeBytes(seed)
            tmp.delete()
        }
        ownerOnly(seedFile)
        return seed
    }

    fun publicKeyBytes(): ByteArray =
        identitySource?.publicKeyBytes()
            ?: MeshProtocol.publicKeyFromSeed(seed())

    /** Sign plain bytes with the mesh key, for the pairing
     * code door. The key itself never leaves its holder. */
    fun signBytes(bytes: ByteArray): ByteArray =
        identitySource?.sign(bytes)
            ?: MeshProtocol.signBytes(seed(), bytes)

    fun publicKeyBase64(): String =
        MeshProtocol.encode64(publicKeyBytes())

    fun fingerprint(): String =
        MeshProtocol.fingerprint(publicKeyBytes())

    fun fingerprintWords(): String =
        MeshProtocol.fingerprintWords(fingerprint())

    /** Sign the next envelope from this phone. The sequence
     * number is kept on disk first, so a restart can never reuse
     * a number a receiver already accepted. */
    @Synchronized
    fun signNext(
        kind: String,
        to: String,
        body: JsonElement,
        atMillis: Long = System.currentTimeMillis()
    ): MeshEnvelope {
        val record = readRecord()
        val next = record.seq + 1
        val envelope = MeshEnvelopeCodec.signWith(
            publicKeyBytes(), { bytes -> signBytes(bytes) },
            kind, to, next, atMillis, body
        )
        record.seq = next
        try {
            writeRecord(record)
        } catch (e: Exception) {
            throw MeshException(
                "The mesh sequence could not be kept on this " +
                    "phone, so the message was not signed."
            )
        }
        return envelope
    }

    /** Verify one incoming envelope and record its sequence
     * number against replay, kept on disk before the answer
     * stands. Answers null when the envelope is fresh and sound,
     * or the plain refusal words. */
    @Synchronized
    fun verifyAndRecord(env: MeshEnvelope): String? {
        MeshEnvelopeCodec.verify(env)?.let { return it }
        val record = readRecord()
        val guard = MeshReplayGuard(record.seen)
        guard.checkAndRecord(env)?.let { return it }
        return try {
            writeRecord(record)
            null
        } catch (e: Exception) {
            "That envelope proof could not be kept on this " +
                "phone, so it was refused."
        }
    }

    /** Verify one fleet envelope and record its exact sender
     * and sequence pair against replay. Fleet work can arrive
     * out of order by design, because a queued mailbox envelope
     * was signed before later hello and poll answers. The exact
     * pair guard refuses a replay while still letting that
     * queued work land once. The record is bounded. */
    @Synchronized
    fun verifyAndRecordFleet(env: MeshEnvelope): String? {
        MeshEnvelopeCodec.verify(env)?.let { return it }
        val record = readRecord()
        val key = env.from + ":" + env.seq
        if (key in record.fleetSeen) {
            return "That fleet message was already seen from " +
                "this sender. Replayed messages are refused " +
                "and nothing ran again."
        }
        record.fleetSeen += key
        while (record.fleetSeen.size > 2000) {
            record.fleetSeen.removeAt(0)
        }
        return try {
            writeRecord(record)
            null
        } catch (e: Exception) {
            "That fleet proof could not be kept on this " +
                "phone, so it was refused."
        }
    }

    // Family

    @Synchronized
    fun family(): MeshFamily {
        val record = readRecord()
        ensureFamily(record)
        return MeshFamily(record.familyId, record.familyName)
    }

    private fun ensureFamily(record: Record) {
        var changed = false
        if (record.familyId.isBlank()) {
            val bytes = ByteArray(12)
            random.nextBytes(bytes)
            record.familyId = "family" +
                bytes.joinToString("") { "%02x".format(it) }
            changed = true
        } else if (!record.familyId.all {
                it.isLetterOrDigit() || it == '_'
            }
        ) {
            // The pairing code door reads family ids in plain
            // letters, numbers and underscores only. An early
            // record that carried a dot is folded to that shape
            // once, keeping the same letters and numbers.
            record.familyId = record.familyId.filter {
                it.isLetterOrDigit() || it == '_'
            }
            changed = true
        }
        if (record.familyName.isBlank()) {
            record.familyName = "AGT family on " +
                phoneName.ifBlank { "this phone" }
            changed = true
        }
        if (changed) {
            try {
                writeRecord(record)
            } catch (e: Exception) {
                // The family words still answer from memory this
                // once. The next write keeps them.
            }
        }
    }

    @Synchronized
    fun setFamilyName(name: String): MeshFamily {
        val clean = name.trim()
        if (clean.isEmpty() || clean.length > 80) {
            throw MeshException(
                "Give the family a plain name of eighty " +
                    "characters or fewer. Nothing changed."
            )
        }
        val record = readRecord()
        ensureFamily(record)
        record.familyName = clean
        writeRecord(record)
        return MeshFamily(record.familyId, record.familyName)
    }

    /** Adopt the family a confirmed pairing code names. This
     * is how a fresh phone joins the family it scanned: the
     * owner confirm tap is the consent, and adoption stands
     * only while this phone holds no peer from another family.
     * A phone already standing in a family with peers keeps
     * that family. Nothing is silently moved. */
    @Synchronized
    fun adoptFamily(familyId: String, familyName: String): Boolean {
        val cleanId = familyId.trim()
        if (cleanId.isEmpty() ||
            !cleanId.all { it.isLetterOrDigit() || it == '_' }
        ) return false
        val record = readRecord()
        ensureFamily(record)
        if (record.familyId == cleanId) return true
        if (record.peers.isNotEmpty()) return false
        record.familyId = cleanId
        if (familyName.isNotBlank()) {
            record.familyName = familyName.trim().take(80)
        }
        writeRecord(record)
        return true
    }

    /** True once this phone stands in a family with at least
     * one recorded peer, so a code from another family must
     * be refused instead of adopted. */
    @Synchronized
    fun familyEstablished(): Boolean =
        readRecord().peers.isNotEmpty()

    // Peer registry

    @Synchronized
    fun peers(): List<MeshPeer> =
        readRecord().peers.sortedBy { it.name.lowercase() }

    @Synchronized
    fun peer(fingerprint: String): MeshPeer? =
        readRecord().peers.firstOrNull {
            it.fingerprint == fingerprint.trim()
        }

    /** The peer greeted through one paired computer, found by
     * the computer id or its list name. */
    @Synchronized
    fun peerForComputer(computer: String): MeshPeer? {
        val wanted = computer.trim()
        if (wanted.isEmpty()) return null
        val peers = readRecord().peers
        return peers.firstOrNull { it.computerId == wanted }
            ?: peers.firstOrNull {
                it.computerName.equals(wanted, ignoreCase = true)
            }
    }

    /** Record one greeted peer. A trust choice already made for
     * this exact fingerprint stands through every later hello,
     * because trust belongs to the key and never to the road it
     * arrived on. A first greeting through a paired computer
     * stands as family, because pairing already took the owner
     * code from that computer screen. */
    @Synchronized
    fun recordPeer(peer: MeshPeer): MeshPeer {
        if (peer.fingerprint.isBlank()) {
            throw MeshException(
                "That peer names no fingerprint, so nothing " +
                    "was recorded."
            )
        }
        val publicKey = MeshProtocol.decode64(peer.publicKey)
        if (publicKey == null || publicKey.size != 32 ||
            MeshProtocol.fingerprint(publicKey) != peer.fingerprint
        ) {
            throw MeshException(
                "That peer name does not match its key, so " +
                    "nothing was recorded."
            )
        }
        val record = readRecord()
        ensureFamily(record)
        val index = record.peers.indexOfFirst {
            it.fingerprint == peer.fingerprint
        }
        val landed = if (index >= 0) {
            val old = record.peers[index]
            peer.copy(
                trust = old.trust,
                remoteTrustOfSelf = peer.remoteTrustOfSelf
                    .ifEmpty { old.remoteTrustOfSelf },
                computerId = peer.computerId.ifEmpty { old.computerId },
                computerName = peer.computerName
                    .ifEmpty { old.computerName },
                familyId = peer.familyId.ifEmpty { old.familyId },
                familyName = peer.familyName.ifEmpty { old.familyName },
                endpoint = peer.endpoint.ifEmpty { old.endpoint },
                appVersion = peer.appVersion.ifEmpty { old.appVersion },
                deviceId = peer.deviceId.ifEmpty { old.deviceId },
                capabilities = peer.capabilities.ifEmpty {
                    old.capabilities
                },
                lastSeenMs = maxOf(peer.lastSeenMs, old.lastSeenMs),
                lastState = peer.lastState.ifEmpty { old.lastState },
                lastError = peer.lastError
            )
        } else {
            peer.copy(
                trust = if (MeshProtocol.validTrust(peer.trust)) {
                    peer.trust
                } else {
                    "family"
                }
            )
        }
        if (index >= 0) {
            record.peers[index] = landed
        } else {
            record.peers += landed
        }
        writeRecord(record)
        return landed
    }

    /** Set the trust this phone holds for one known peer. An
     * unknown fingerprint changes nothing. */
    @Synchronized
    fun setPeerTrust(fingerprint: String, trust: String): MeshPeer {
        val clean = trust.trim().lowercase()
        if (!MeshProtocol.validTrust(clean)) {
            throw MeshException(
                "Trust stands as family, trusted or guest. " +
                    "Nothing changed."
            )
        }
        val record = readRecord()
        val index = record.peers.indexOfFirst {
            it.fingerprint == fingerprint.trim()
        }
        if (index < 0) {
            throw MeshException(
                "That peer is not known in this family record. " +
                    "Greet it first, then trust can be set. " +
                    "Nothing changed."
            )
        }
        val landed = record.peers[index].copy(trust = clean)
        record.peers[index] = landed
        writeRecord(record)
        return landed
    }

    /** Note the trust one peer said it holds for this phone,
     * kept apart from the trust this phone holds for it. */
    @Synchronized
    fun noteRemoteTrust(fingerprint: String, trust: String) {
        val clean = trust.trim().lowercase()
        if (!MeshProtocol.validTrust(clean)) return
        val record = readRecord()
        val index = record.peers.indexOfFirst {
            it.fingerprint == fingerprint.trim()
        }
        if (index < 0) return
        record.peers[index] =
            record.peers[index].copy(remoteTrustOfSelf = clean)
        try {
            writeRecord(record)
        } catch (e: Exception) {
            // The note is a record of words already exchanged.
            // Losing the note never undoes the exchange.
        }
    }

    /** Remember the hash of one pairing code nonce this phone
     * showed, so the scanner hello can prove it saw that exact
     * owner shown code and this phone can record the mutual half
     * of the pairing. The nonce itself is never stored. */
    @Synchronized
    fun rememberPairingNonce(nonce: String, expiresAtMs: Long) {
        if (nonce.isBlank() || expiresAtMs <= System.currentTimeMillis()) return
        val record = readRecord()
        ensureFamily(record)
        val now = System.currentTimeMillis()
        record.pairingNonces.entries.removeIf { it.value <= now }
        record.pairingNonces[fleetHashWords(nonce)] = expiresAtMs
        while (record.pairingNonces.size > 16) {
            val oldest = record.pairingNonces.minByOrNull { it.value } ?: break
            record.pairingNonces.remove(oldest.key)
        }
        writeRecord(record)
    }

    /** Consume one pairing nonce once. A replayed hello cannot
     * use the same shown code again. */
    @Synchronized
    fun consumePairingNonce(nonce: String, nowMs: Long): Boolean {
        if (nonce.isBlank()) return false
        val record = readRecord()
        val hash = fleetHashWords(nonce)
        val expiry = record.pairingNonces.remove(hash) ?: return false
        record.pairingNonces.entries.removeIf { it.value <= nowMs }
        try { writeRecord(record) } catch (e: Exception) { return false }
        return expiry > nowMs
    }

    // Record file

    private fun copyRecord(source: Record): Record = Record(
        familyId = source.familyId,
        familyName = source.familyName,
        seq = source.seq,
        seen = source.seen.toMutableMap(),
        peers = source.peers.toMutableList(),
        pairingNonces = source.pairingNonces.toMutableMap(),
        fleetSeen = source.fleetSeen.toMutableList()
    )

    private fun recordStamp(): String =
        if (recordFile.isFile) {
            recordFile.length().toString() + ":" +
                recordFile.lastModified()
        } else {
            "missing"
        }

    private fun readRecord(): Record {
        val stamp = recordStamp()
        recordCache?.takeIf { it.first == stamp }?.let {
            return copyRecord(it.second)
        }
        val record = Record()
        if (!recordFile.isFile) {
            recordCache = stamp to copyRecord(record)
            return record
        }
        val parsed = try {
            val obj = JsonParser.parseString(
                recordFile.readText()
            ).asJsonObject
            record.familyId = obj.text("familyId")
            record.familyName = obj.text("familyName")
            record.seq = try {
                obj.get("seq")?.asLong ?: 0L
            } catch (e: Exception) {
                0L
            }
            val seen = obj.get("seen")
            if (seen != null && seen.isJsonObject) {
                for ((key, value) in seen.asJsonObject.entrySet()) {
                    val seq = try {
                        value.asLong
                    } catch (e: Exception) {
                        0L
                    }
                    if (key.isNotBlank() && seq > 0L) {
                        record.seen[key] = seq
                    }
                }
            }
            val pairing = obj.get("pairingNonces")
            if (pairing != null && pairing.isJsonObject) {
                for ((key, value) in pairing.asJsonObject.entrySet()) {
                    val expiry = try { value.asLong } catch (e: Exception) { 0L }
                    if (key.isNotBlank() && expiry > 0L) {
                        record.pairingNonces[key] = expiry
                    }
                }
            }
            val fleetSeen = obj.get("fleetSeen")
            if (fleetSeen != null && fleetSeen.isJsonArray) {
                for (item in fleetSeen.asJsonArray) {
                    if (item.isJsonPrimitive &&
                        item.asJsonPrimitive.isString
                    ) {
                        val value = item.asString
                        if (value.isNotBlank() &&
                            value.length <= 160
                        ) {
                            record.fleetSeen += value
                        }
                    }
                }
            }
            val peers = obj.get("peers")
            if (peers != null && peers.isJsonArray) {
                for (item in peers.asJsonArray) {
                    if (!item.isJsonObject) continue
                    val peer = peerFrom(item.asJsonObject)
                    if (peer != null &&
                        record.peers.none {
                            it.fingerprint == peer.fingerprint
                        }
                    ) {
                        record.peers += peer
                    }
                }
            }
            record
        } catch (e: Exception) {
            Record()
        }
        recordCache = stamp to copyRecord(parsed)
        return parsed
    }

    private fun peerFrom(obj: JsonObject): MeshPeer? {
        val fingerprint = obj.text("fingerprint")
        val publicKey = obj.text("publicKey")
        val raw = MeshProtocol.decode64(publicKey) ?: return null
        if (raw.size != 32 ||
            MeshProtocol.fingerprint(raw) != fingerprint
        ) {
            return null
        }
        val trust = obj.text("trust").lowercase()
        return MeshPeer(
            fingerprint = fingerprint,
            name = obj.text("name").ifEmpty { "A mesh node" },
            kind = obj.text("kind").ifEmpty { "node" },
            publicKey = publicKey,
            trust = if (MeshProtocol.validTrust(trust)) {
                trust
            } else {
                "guest"
            },
            computerId = obj.text("computerId"),
            computerName = obj.text("computerName"),
            familyId = obj.text("familyId"),
            familyName = obj.text("familyName"),
            remoteTrustOfSelf = obj.text("remoteTrustOfSelf"),
            protocolVersion = try {
                obj.get("protocolVersion")?.asInt
                    ?: MeshProtocol.VERSION
            } catch (e: Exception) {
                MeshProtocol.VERSION
            },
            lastSeenMs = try {
                obj.get("lastSeenMs")?.asLong ?: 0L
            } catch (e: Exception) {
                0L
            },
            endpoint = obj.text("endpoint"),
            appVersion = obj.text("appVersion"),
            deviceId = obj.text("deviceId"),
            capabilities = obj.fleetStrings("capabilities"),
            lastState = obj.text("lastState"),
            lastError = obj.text("lastError")
        )
    }

    private fun writeRecord(record: Record) {
        dir.mkdirs()
        val obj = JsonObject().apply {
            addProperty("familyId", record.familyId)
            addProperty("familyName", record.familyName)
            addProperty("seq", record.seq)
            val seen = JsonObject()
            for ((key, value) in record.seen) {
                seen.addProperty(key, value)
            }
            add("seen", seen)
            val peers = JsonArray()
            for (peer in record.peers) peers.add(peer.toJson())
            add("peers", peers)
            val pairing = JsonObject()
            for ((key, value) in record.pairingNonces) {
                pairing.addProperty(key, value)
            }
            add("pairingNonces", pairing)
            val fleetSeen = JsonArray()
            for (value in record.fleetSeen.takeLast(2000)) {
                fleetSeen.add(value)
            }
            add("fleetSeen", fleetSeen)
        }
        val tmp = File(dir, recordFile.name + ".tmp")
        tmp.writeText(obj.toString())
        ownerOnly(tmp)
        if (!tmp.renameTo(recordFile)) {
            recordFile.writeText(obj.toString())
            tmp.delete()
        }
        ownerOnly(recordFile)
        recordCache = recordStamp() to copyRecord(record)
        val mirror = familyMirrorFile
        if (mirror != null && record.familyId.isNotBlank()) {
            try {
                mirror.parentFile?.mkdirs()
                val words = JsonObject().apply {
                    addProperty("familyId", record.familyId)
                    addProperty("familyName", record.familyName)
                }.toString()
                val mirrorTmp = File(
                    mirror.parentFile, mirror.name + ".tmp"
                )
                mirrorTmp.writeText(words)
                if (!mirrorTmp.renameTo(mirror)) {
                    mirror.writeText(words)
                    mirrorTmp.delete()
                }
            } catch (e: Exception) {
                // The main record stands. The mirror fills in
                // on the next write.
            }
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

    private fun JsonObject.text(key: String): String = try {
        val value = get(key)
        if (value != null && value.isJsonPrimitive) {
            value.asString
        } else {
            ""
        }
    } catch (e: Exception) {
        ""
    }
}
