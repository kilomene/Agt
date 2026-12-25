package com.novainc.agt.mesh

import com.novainc.agt.agent.DeviceIdentity
import com.novainc.agt.features.StrictJson
import java.security.MessageDigest
import java.util.Base64

/**
 * The AGT family pairing code, and nothing else.
 *
 * A pairing code is one plain text string with three parts split
 * by dots. The first part is the fixed scheme word below. The
 * second part is the body, written as canonical JSON and carried
 * in base64url with no padding. The third part is an Ed25519
 * signature over the first two parts exactly as written, also in
 * base64url with no padding.
 *
 * The body names the family identity, the node identity and its
 * public key, the fingerprint of that key, the moment the code
 * was made, the moment it stops working, and a fresh nonce. The
 * signature proves the showing node holds the private key that
 * matches the public key in the body, so a copied fingerprint
 * alone can never stand in for a node.
 *
 * This validator is the only door a scanned code may pass. It
 * accepts the one scheme above and refuses every other code in
 * plain words. It never opens a link, never reads a code as an
 * address, and never calls any outside service. A code that
 * passes here still joins nothing. Joining waits for the owner
 * to pick a trust level and confirm on screen.
 *
 * Family identity rule. A code may carry an empty family id,
 * which means the showing node is ready to join the family of
 * the phone that scans it. A code that names a family id may
 * only be accepted by a phone already in that same family. A
 * phone with no family yet refuses a code bound to some other
 * family, because approving it here would pull that node toward
 * a family this phone does not belong to.
 */
object MeshPairingPayload {

    /** The one scheme word a family pairing code may carry. */
    const val SCHEME = "AGT_FAMILY_PAIRING_1"

    /** The family identity every pairing body must name. */
    const val FAMILY = "agt_family"

    /** The kind word every pairing body must name. */
    const val KIND = "pairing"

    /** The only body version this build reads. */
    const val VERSION = 1L

    /** A pairing code lives ten minutes at most. */
    const val MAX_LIFE_SECONDS = 600L

    /** Clock slack allowed on the issued moment, in seconds. */
    const val CLOCK_SLACK_SECONDS = 120L

    /** Whole code length cap. A real code is far below this. */
    const val MAX_CODE_CHARS = 2400

    private val B64URL = Regex("^[A-Za-z0-9_-]+$")
    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val FAMILY_ID = Regex("^[A-Za-z0-9_]{8,64}$")

    private val BODY_KEYS = setOf(
        "expiresAt", "family", "familyId", "fingerprint",
        "issuedAt", "kind", "nodeId", "nodeName", "nonce",
        "publicKey", "v"
    )
    private val BODY_KEYS_V2 = BODY_KEYS + setOf(
        "appVersion", "capabilities", "deviceId", "endpoint"
    )

    /** A pairing body that passed every check. */
    data class Peer(
        val familyId: String,
        val nodeId: String,
        val nodeName: String,
        val publicKey: ByteArray,
        val fingerprint: String,
        val issuedAt: Long,
        val expiresAt: Long,
        val nonce: String,
        val endpoint: String = "",
        val appVersion: String = "",
        val deviceId: String = "",
        val capabilities: List<String> = emptyList()
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Peer) return false
            return familyId == other.familyId &&
                nodeId == other.nodeId &&
                nodeName == other.nodeName &&
                publicKey.contentEquals(other.publicKey) &&
                fingerprint == other.fingerprint &&
                issuedAt == other.issuedAt &&
                expiresAt == other.expiresAt &&
                nonce == other.nonce &&
                endpoint == other.endpoint &&
                appVersion == other.appVersion &&
                deviceId == other.deviceId &&
                capabilities == other.capabilities
        }

        override fun hashCode(): Int {
            var r = familyId.hashCode()
            r = 31 * r + nodeId.hashCode()
            r = 31 * r + nodeName.hashCode()
            r = 31 * r + publicKey.contentHashCode()
            r = 31 * r + fingerprint.hashCode()
            r = 31 * r + issuedAt.hashCode()
            r = 31 * r + expiresAt.hashCode()
            r = 31 * r + nonce.hashCode()
            r = 31 * r + endpoint.hashCode()
            r = 31 * r + appVersion.hashCode()
            r = 31 * r + deviceId.hashCode()
            r = 31 * r + capabilities.hashCode()
            return r
        }
    }

    /** Why a code was refused, in words the owner can read. */
    enum class Refusal(val message: String) {
        NOT_FAMILY(
            "That code is not an AGT family pairing code. " +
                "Nothing was opened and nothing joined."
        ),
        BAD_SHAPE(
            "That family pairing code is damaged or incomplete. " +
                "Ask the other device to show a fresh code. " +
                "Nothing joined."
        ),
        BAD_SIGNATURE(
            "That family pairing code does not carry a true " +
                "signature from the device it names. It was " +
                "refused. Nothing joined."
        ),
        FINGERPRINT_MISMATCH(
            "That family pairing code names a fingerprint that " +
                "does not match its key. It was refused. " +
                "Nothing joined."
        ),
        EXPIRED(
            "That family pairing code has expired. Ask the " +
                "other device to show a fresh code. Nothing joined."
        ),
        NOT_YET_VALID(
            "That family pairing code is dated in the future. " +
                "Check the clock on both devices, then show a " +
                "fresh code. Nothing joined."
        ),
        WRONG_FAMILY(
            "That code belongs to a different family. This " +
                "phone only pairs inside its own family. " +
                "Nothing joined."
        ),
        OWN_CODE(
            "That is this phone showing its own code. Scan the " +
                "code on the other device instead. Nothing joined."
        )
    }

    sealed class Result {
        data class Accepted(val peer: Peer) : Result()
        data class Refused(val refusal: Refusal) : Result() {
            val message: String get() = refusal.message
        }
    }

    /** The fingerprint of a raw public key, as lowercase hex. */
    fun fingerprintOf(publicKey: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKey)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** The node id carried in a code: the first half of the
     * fingerprint, enough to name the node on screen while the
     * full fingerprint stays the identity that gets checked. */
    fun nodeIdOf(fingerprint: String): String = fingerprint.take(32)

    /** The fingerprint in short groups for human eyes. */
    fun fingerprintForEyes(fingerprint: String): String =
        fingerprint.uppercase().chunked(4).joinToString(" ")

    fun encodeBase64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun decodeBase64Url(text: String): ByteArray? {
        if (text.isEmpty() || !B64URL.matches(text)) return null
        return try {
            val bytes = Base64.getUrlDecoder().decode(text)
            // Canonical form only: the same bytes must come back
            // as the same text, with no padding and no spare bits.
            if (encodeBase64Url(bytes) != text) null else bytes
        } catch (e: Exception) {
            null
        }
    }

    private fun jsonString(value: String): String {
        val sb = StringBuilder()
        sb.append('"')
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (c.code < 0x20) {
                        sb.append("\\u%04x".format(c.code))
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /** The canonical body text. Keys stand in sorted order and
     * every value renders one way only, so the signature covers
     * exactly the words the validator later reads back. */
    fun canonicalBody(
        familyId: String,
        nodeName: String,
        publicKey: ByteArray,
        issuedAt: Long,
        expiresAt: Long,
        nonce: ByteArray,
        endpoint: String = "",
        appVersion: String = "",
        deviceId: String = "",
        capabilities: List<String> = emptyList()
    ): String {
        val fingerprint = fingerprintOf(publicKey)
        val cleanEndpoint = FleetProtocol.cleanEndpoint(endpoint)
        val cleanCaps = capabilities.map { it.trim() }
            .filter { it.isNotEmpty() && it.length <= 80 }
            .distinct().sorted().take(64)
        val fleet = cleanEndpoint.isNotEmpty() ||
            appVersion.isNotBlank() || deviceId.isNotBlank() ||
            cleanCaps.isNotEmpty()
        if (!fleet) {
            return "{" +
                "\"expiresAt\":$expiresAt," +
                "\"family\":${jsonString(FAMILY)}," +
                "\"familyId\":${jsonString(familyId)}," +
                "\"fingerprint\":${jsonString(fingerprint)}," +
                "\"issuedAt\":$issuedAt," +
                "\"kind\":${jsonString(KIND)}," +
                "\"nodeId\":${jsonString(nodeIdOf(fingerprint))}," +
                "\"nodeName\":${jsonString(nodeName)}," +
                "\"nonce\":${jsonString(encodeBase64Url(nonce))}," +
                "\"publicKey\":${jsonString(encodeBase64Url(publicKey))}," +
                "\"v\":$VERSION" +
                "}"
        }
        val caps = cleanCaps.joinToString(",") { jsonString(it) }
        return "{" +
            "\"appVersion\":${jsonString(appVersion.trim().take(40))}," +
            "\"capabilities\":[$caps]," +
            "\"deviceId\":${jsonString(deviceId.trim().take(80))}," +
            "\"endpoint\":${jsonString(cleanEndpoint)}," +
            "\"expiresAt\":$expiresAt," +
            "\"family\":${jsonString(FAMILY)}," +
            "\"familyId\":${jsonString(familyId)}," +
            "\"fingerprint\":${jsonString(fingerprint)}," +
            "\"issuedAt\":$issuedAt," +
            "\"kind\":${jsonString(KIND)}," +
            "\"nodeId\":${jsonString(nodeIdOf(fingerprint))}," +
            "\"nodeName\":${jsonString(nodeName)}," +
            "\"nonce\":${jsonString(encodeBase64Url(nonce))}," +
            "\"publicKey\":${jsonString(encodeBase64Url(publicKey))}," +
            "\"v\":2" +
            "}"
    }

    /**
     * Make this node pairing code. [sign] is the node private
     * key door from the mesh core seam, so the private key never
     * enters this file. The code lives [MAX_LIFE_SECONDS] at
     * most, counted from [nowSeconds].
     */
    fun makeCode(
        familyId: String,
        nodeName: String,
        publicKey: ByteArray,
        nowSeconds: Long,
        nonce: ByteArray,
        sign: (ByteArray) -> ByteArray,
        endpoint: String = "",
        appVersion: String = "",
        deviceId: String = "",
        capabilities: List<String> = emptyList()
    ): String {
        require(publicKey.size == 32) { "public key must be 32 bytes" }
        require(nonce.size == 16) { "nonce must be 16 bytes" }
        require(familyId.isEmpty() || FAMILY_ID.matches(familyId)) {
            "family id has a bad shape"
        }
        val cleanName = nodeName.trim().take(48).ifEmpty { "AGT device" }
        val body = canonicalBody(
            familyId = familyId,
            nodeName = cleanName,
            publicKey = publicKey,
            issuedAt = nowSeconds,
            expiresAt = nowSeconds + MAX_LIFE_SECONDS,
            nonce = nonce,
            endpoint = endpoint,
            appVersion = appVersion,
            deviceId = deviceId,
            capabilities = capabilities
        )
        val head = SCHEME + "." +
            encodeBase64Url(body.toByteArray(Charsets.UTF_8))
        val signature = sign(head.toByteArray(Charsets.US_ASCII))
        require(signature.size == 64) { "signature must be 64 bytes" }
        return head + "." + encodeBase64Url(signature)
    }

    /**
     * Judge one scanned or pasted code. [ownFamilyId] is empty
     * when this phone has no family yet. [ownFingerprint] is
     * this node fingerprint, used to refuse its own code.
     * Nothing here opens, fetches or sends anything.
     */
    fun validate(
        raw: String,
        nowSeconds: Long,
        ownFamilyId: String,
        ownFingerprint: String
    ): Result {
        val text = raw.trim()
        if (text.isEmpty() || text.length > MAX_CODE_CHARS) {
            return Result.Refused(Refusal.NOT_FAMILY)
        }
        val parts = text.split(".")
        if (parts.size != 3 || parts[0] != SCHEME) {
            return Result.Refused(Refusal.NOT_FAMILY)
        }
        val bodyBytes = decodeBase64Url(parts[1])
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        val signature = decodeBase64Url(parts[2])
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        if (signature.size != 64) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        val bodyText = try {
            String(bodyBytes, Charsets.UTF_8)
        } catch (e: Exception) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        val body = try {
            StrictJson.parseObject(bodyText)
        } catch (e: Exception) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        if (body.keySet() != BODY_KEYS &&
            body.keySet() != BODY_KEYS_V2
        ) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }

        fun stringField(name: String): String? {
            val el = body.get(name) ?: return null
            if (!el.isJsonPrimitive || !el.asJsonPrimitive.isString) {
                return null
            }
            return el.asString
        }

        fun longField(name: String): Long? {
            val el = body.get(name) ?: return null
            if (!el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) {
                return null
            }
            return try {
                el.asLong
            } catch (e: Exception) {
                null
            }
        }

        val version = longField("v")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        val family = stringField("family")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        val kind = stringField("kind")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        if ((version != VERSION && version != 2L) ||
            family != FAMILY || kind != KIND ||
            (version == VERSION && body.keySet() != BODY_KEYS) ||
            (version == 2L && body.keySet() != BODY_KEYS_V2)
        ) {
            return Result.Refused(Refusal.NOT_FAMILY)
        }
        val familyId = stringField("familyId")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        if (familyId.isNotEmpty() && !FAMILY_ID.matches(familyId)) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        val nodeNameRaw = stringField("nodeName")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        val nodeName = nodeNameRaw.trim()
        if (nodeName.isEmpty() || nodeName.length > 48 ||
            nodeName != nodeNameRaw ||
            nodeName.any { it.code < 0x20 || it.code == 0x7f }
        ) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        val publicKeyText = stringField("publicKey")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        val publicKey = decodeBase64Url(publicKeyText)
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        if (publicKey.size != 32) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        val fingerprint = stringField("fingerprint")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        if (!HEX64.matches(fingerprint)) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        if (fingerprint != fingerprintOf(publicKey)) {
            return Result.Refused(Refusal.FINGERPRINT_MISMATCH)
        }
        val nodeId = stringField("nodeId")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        if (nodeId != nodeIdOf(fingerprint)) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        val nonce = stringField("nonce")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        val nonceBytes = decodeBase64Url(nonce)
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        if (nonceBytes.size != 16) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        val issuedAt = longField("issuedAt")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        val expiresAt = longField("expiresAt")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        if (expiresAt <= issuedAt ||
            expiresAt - issuedAt > MAX_LIFE_SECONDS
        ) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        val endpoint = if (version == 2L) {
            val rawEndpoint = stringField("endpoint")
                ?: return Result.Refused(Refusal.BAD_SHAPE)
            val clean = FleetProtocol.cleanEndpoint(rawEndpoint)
            if (rawEndpoint.isNotEmpty() && clean != rawEndpoint) {
                return Result.Refused(Refusal.BAD_SHAPE)
            }
            clean
        } else {
            ""
        }
        val appVersion = if (version == 2L) {
            stringField("appVersion")
                ?: return Result.Refused(Refusal.BAD_SHAPE)
        } else {
            ""
        }
        val deviceId = if (version == 2L) {
            stringField("deviceId")
                ?: return Result.Refused(Refusal.BAD_SHAPE)
        } else {
            ""
        }
        val capabilities = if (version == 2L) {
            val rawCaps = body.get("capabilities")
            if (rawCaps == null || !rawCaps.isJsonArray ||
                rawCaps.asJsonArray.size() > 64
            ) {
                return Result.Refused(Refusal.BAD_SHAPE)
            }
            val values = rawCaps.asJsonArray.map { item ->
                if (!item.isJsonPrimitive ||
                    !item.asJsonPrimitive.isString
                ) {
                    return Result.Refused(Refusal.BAD_SHAPE)
                }
                item.asString
            }
            if (values.any { it.isBlank() || it.length > 80 } ||
                values.distinct() != values ||
                values.sorted() != values
            ) {
                return Result.Refused(Refusal.BAD_SHAPE)
            }
            values
        } else {
            emptyList()
        }
        if (appVersion.length > 40 || deviceId.length > 80 ||
            appVersion.any { it.code < 0x20 || it.code == 0x7f } ||
            deviceId.any { it.code < 0x20 || it.code == 0x7f }
        ) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        // The body must be the canonical words for its own
        // values. Any other spelling of the same facts is a
        // shape this door does not accept, however the signature
        // over it may look.
        val canonical = canonicalBody(
            familyId = familyId,
            nodeName = nodeName,
            publicKey = publicKey,
            issuedAt = issuedAt,
            expiresAt = expiresAt,
            nonce = nonceBytes,
            endpoint = endpoint,
            appVersion = appVersion,
            deviceId = deviceId,
            capabilities = capabilities
        )
        if (canonical != bodyText) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        val head = parts[0] + "." + parts[1]
        val signed = DeviceIdentity.verify(
            publicKey,
            head.toByteArray(Charsets.US_ASCII),
            signature
        )
        if (!signed) {
            return Result.Refused(Refusal.BAD_SIGNATURE)
        }
        if (fingerprint == ownFingerprint) {
            return Result.Refused(Refusal.OWN_CODE)
        }
        // An empty family id means the showing phone is ready
        // to join the family of the phone scanning it, so an
        // established mother accepts it. Only a code bound to
        // a different named family is refused here.
        if (familyId.isNotEmpty() && ownFamilyId.isNotEmpty() &&
            familyId != ownFamilyId
        ) {
            return Result.Refused(Refusal.WRONG_FAMILY)
        }
        if (issuedAt > nowSeconds + CLOCK_SLACK_SECONDS) {
            return Result.Refused(Refusal.NOT_YET_VALID)
        }
        if (nowSeconds >= expiresAt) {
            return Result.Refused(Refusal.EXPIRED)
        }
        return Result.Accepted(
            Peer(
                familyId = familyId,
                nodeId = nodeId,
                nodeName = nodeName,
                publicKey = publicKey,
                fingerprint = fingerprint,
                issuedAt = issuedAt,
                expiresAt = expiresAt,
                nonce = nonce,
                endpoint = endpoint,
                appVersion = appVersion,
                deviceId = deviceId,
                capabilities = capabilities
            )
        )
    }
}

/**
 * The three trust levels a peer may join with, matching the
 * family plan. The owner picks one on the confirm screen before
 * anything joins. The wire word is what the mesh core record
 * carries, so it never changes spelling once shipped.
 */
enum class MeshTrustLevel(
    val wire: String,
    val title: String,
    val meaning: String
) {
    FAMILY(
        wire = "family",
        title = "Family",
        meaning = "Full member. Runs family work, holds family " +
            "records and may help lead the family."
    ),
    TRUSTED(
        wire = "trusted",
        title = "Trusted",
        meaning = "Runs named work only. Holds no family copies " +
            "beyond its work and never approves new devices."
    ),
    GUEST(
        wire = "guest",
        title = "Guest",
        meaning = "Sees only the shared folders you pick. " +
            "Runs nothing for the family."
    );

    companion object {
        fun fromWire(wire: String?): MeshTrustLevel? =
            entries.firstOrNull { it.wire == wire }
    }
}
