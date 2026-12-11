package com.novainc.agt.mesh

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import org.bouncycastle.math.ec.rfc8032.Ed25519
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

/**
 * Mesh on the phone, speaking the same version one words the
 * computer node speaks. Identity comes from an Ed25519 key this
 * phone holds, the fingerprint names the node by its public key,
 * and a signed envelope proves which node spoke while its
 * sequence number lets a receiver refuse a replay. Envelopes ride
 * the sealed pair channel that already stands, so this layer adds
 * proof of sender on top of sealing and never replaces it.
 *
 * All signing here runs on the BouncyCastle lightweight RFC 8032
 * API bundled in the app, the same pure math road the host
 * identity uses, never on a JCA provider. The signing bytes match
 * the computer node byte for byte: the same field order, the same
 * compact body and the same string escaping its JSON writer
 * uses, so an envelope signed here verifies there and an
 * envelope signed there verifies here.
 */
object MeshProtocol {
    const val VERSION = 1

    val KINDS = listOf(
        "hello", "membership", "resource", "workload", "placement",
        "task", "file", "coordination", "audit"
    )

    val TRUST_LEVELS = listOf("family", "trusted", "guest")

    val CAPABILITIES = listOf(
        "meshHello", "meshFamily", "meshWorkloadDeclare",
        "meshWorkloadMove", "meshTrust", "meshEnvelopeVerify",
        "meshPeerRegistry", "meshGreetAll"
    )

    fun validKind(kind: String): Boolean = kind in KINDS

    fun validTrust(trust: String): Boolean = trust in TRUST_LEVELS

    /** The fingerprint names a node by its public key. Identity
     * survives address changes and road changes because it comes
     * from the key alone. */
    fun fingerprint(publicKey: ByteArray): String {
        val sum = MessageDigest.getInstance("SHA-256").digest(publicKey)
        return sum.joinToString("") { "%02x".format(it) }
    }

    fun fingerprintWords(fingerprint: String): String =
        fingerprint.chunked(4).joinToString(" ")

    fun publicKeyFromSeed(seed: ByteArray): ByteArray {
        val publicKey = ByteArray(32)
        Ed25519.generatePublicKey(seed, 0, publicKey, 0)
        return publicKey
    }

    fun signBytes(seed: ByteArray, bytes: ByteArray): ByteArray {
        val publicKey = publicKeyFromSeed(seed)
        val signature = ByteArray(64)
        Ed25519.sign(
            seed, 0, publicKey, 0, bytes, 0, bytes.size, signature, 0
        )
        return signature
    }

    fun verifyBytes(
        publicKey: ByteArray, bytes: ByteArray, signature: ByteArray
    ): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        return try {
            Ed25519.verify(
                signature, 0, publicKey, 0, bytes, 0, bytes.size
            )
        } catch (e: Exception) {
            false
        }
    }

    fun encode64(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)

    fun decode64(text: String): ByteArray? = try {
        Base64.getDecoder().decode(text.trim())
    } catch (e: Exception) {
        null
    }

    private val timeFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
            .withZone(ZoneOffset.UTC)

    fun timeWords(atMillis: Long): String =
        timeFormat.format(Instant.ofEpochMilli(atMillis))

    fun timeSound(words: String): Boolean = try {
        Instant.parse(words)
        true
    } catch (e: Exception) {
        false
    }
}

/** One honest mesh failure in plain words. Key material never
 * rides in the message. */
class MeshException(message: String) : Exception(message)

/** One signed mesh envelope, in the exact record shape the
 * computer node writes and reads. */
data class MeshEnvelope(
    val version: Int,
    val kind: String,
    val from: String,
    val to: String,
    val seq: Long,
    val ts: String,
    val body: JsonElement,
    val publicKey: String,
    val signature: String
) {
    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("version", version)
        addProperty("kind", kind)
        addProperty("from", from)
        addProperty("to", to)
        addProperty("seq", seq)
        addProperty("ts", ts)
        add("body", body.deepCopy())
        addProperty("publicKey", publicKey)
        addProperty("signature", signature)
    }

    companion object {
        /** Read one envelope record. Anything unreadable is
         * refused in plain words and nothing runs. */
        fun fromJson(obj: JsonObject): MeshEnvelope {
            fun text(key: String): String = try {
                val value = obj.get(key)
                if (value != null && value.isJsonPrimitive) {
                    value.asString
                } else {
                    ""
                }
            } catch (e: Exception) {
                ""
            }
            val version = try {
                obj.get("version")?.asInt ?: 0
            } catch (e: Exception) {
                0
            }
            val seq = try {
                obj.get("seq")?.asLong ?: 0L
            } catch (e: Exception) {
                0L
            }
            val body = obj.get("body") ?: JsonNull.INSTANCE
            return MeshEnvelope(
                version = version,
                kind = text("kind"),
                from = text("from"),
                to = text("to"),
                seq = seq,
                ts = text("ts"),
                body = body.deepCopy(),
                publicKey = text("publicKey"),
                signature = text("signature")
            )
        }
    }
}

object MeshEnvelopeCodec {

    /** The exact bytes both sides sign: the whole record with the
     * signature word blank, fields in the computer node order,
     * the body compact, and strings escaped the way its JSON
     * writer escapes them. Any tamper with kind, sender,
     * receiver, sequence, time or body breaks the signature. */
    fun signingBytes(env: MeshEnvelope): ByteArray {
        val out = StringBuilder()
        out.append("{\"version\":").append(env.version)
        out.append(",\"kind\":").append(goString(env.kind))
        out.append(",\"from\":").append(goString(env.from))
        out.append(",\"to\":").append(goString(env.to))
        out.append(",\"seq\":").append(env.seq)
        out.append(",\"ts\":").append(goString(env.ts))
        out.append(",\"body\":").append(goJson(env.body))
        out.append(",\"publicKey\":").append(goString(env.publicKey))
        out.append(",\"signature\":\"\"}")
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    fun sign(
        seed: ByteArray,
        kind: String,
        to: String,
        seq: Long,
        atMillis: Long,
        body: JsonElement
    ): MeshEnvelope {
        if (seed.size != 32) {
            throw MeshException(
                "This phone has no mesh signing key yet, so " +
                    "nothing was signed."
            )
        }
        return signWith(
            MeshProtocol.publicKeyFromSeed(seed),
            { bytes -> MeshProtocol.signBytes(seed, bytes) },
            kind, to, seq, atMillis, body
        )
    }

    /** Sign with a key held elsewhere, as the host identity
     * holds it. The private key never crosses this seam. Only
     * the public key and one signature come back. */
    fun signWith(
        publicKey: ByteArray,
        signer: (ByteArray) -> ByteArray,
        kind: String,
        to: String,
        seq: Long,
        atMillis: Long,
        body: JsonElement
    ): MeshEnvelope {
        if (publicKey.size != 32) {
            throw MeshException(
                "This phone has no mesh signing key yet, so " +
                    "nothing was signed."
            )
        }
        if (!MeshProtocol.validKind(kind)) {
            throw MeshException(
                "That mesh message kind is not known. " +
                    "Nothing was signed."
            )
        }
        if (to.isBlank()) {
            throw MeshException(
                "Name the node or the family this mesh message " +
                    "is for. Nothing was signed."
            )
        }
        if (seq <= 0L) {
            throw MeshException(
                "A mesh message needs a sequence number above " +
                    "zero. Nothing was signed."
            )
        }
        val unsigned = MeshEnvelope(
            version = MeshProtocol.VERSION,
            kind = kind,
            from = MeshProtocol.fingerprint(publicKey),
            to = to.trim(),
            seq = seq,
            ts = MeshProtocol.timeWords(atMillis),
            body = body.deepCopy(),
            publicKey = MeshProtocol.encode64(publicKey),
            signature = ""
        )
        val signature = signer(signingBytes(unsigned))
        if (signature.size != 64) {
            throw MeshException(
                "This phone could not sign that mesh message, " +
                    "so nothing was signed."
            )
        }
        return unsigned.copy(
            signature = MeshProtocol.encode64(signature)
        )
    }

    /** Prove the envelope is whole and truly came from the key
     * its sender name claims. Answers null when the proof holds,
     * or the plain refusal words when it does not. */
    fun verify(env: MeshEnvelope): String? {
        if (env.version != MeshProtocol.VERSION) {
            return "That mesh message speaks version " + env.version +
                " and this phone speaks version " +
                MeshProtocol.VERSION +
                ". It was refused and nothing ran."
        }
        if (!MeshProtocol.validKind(env.kind)) {
            return "That mesh message kind is not known. " +
                "It was refused and nothing ran."
        }
        if (env.from.isBlank() || env.to.isBlank()) {
            return "That mesh message names no sender or no " +
                "receiver. It was refused and nothing ran."
        }
        if (env.seq <= 0L) {
            return "That mesh message carries no sequence number. " +
                "It was refused and nothing ran."
        }
        if (!MeshProtocol.timeSound(env.ts)) {
            return "That mesh message carries a time this phone " +
                "cannot read. It was refused and nothing ran."
        }
        if (env.body.isJsonNull) {
            return "That mesh message body could not be read. " +
                "It was refused and nothing ran."
        }
        val publicKey = MeshProtocol.decode64(env.publicKey)
        if (publicKey == null || publicKey.size != 32) {
            return "That mesh message carries no sound sender " +
                "key. It was refused and nothing ran."
        }
        if (MeshProtocol.fingerprint(publicKey) != env.from) {
            return "That mesh message sender name does not match " +
                "its key. It was refused and nothing ran."
        }
        val signature = MeshProtocol.decode64(env.signature)
        if (signature == null || signature.size != 64) {
            return "That mesh message carries no sound signature. " +
                "It was refused and nothing ran."
        }
        if (!MeshProtocol.verifyBytes(
                publicKey, signingBytes(env), signature
            )
        ) {
            return "That mesh message signature does not hold. " +
                "It was changed on the road or it never came from " +
                "the named node. It was refused and nothing ran."
        }
        return null
    }

    /** Write one JSON value the way the computer node writer
     * writes it: compact, keys in the order they stand, number
     * words kept as they were read, and the same string
     * escaping. */
    fun goJson(element: JsonElement): String {
        val out = StringBuilder()
        writeJson(out, element)
        return out.toString()
    }

    private fun writeJson(out: StringBuilder, element: JsonElement) {
        when {
            element.isJsonNull -> out.append("null")
            element.isJsonObject -> {
                out.append('{')
                var first = true
                for ((key, value) in element.asJsonObject.entrySet()) {
                    if (!first) out.append(',')
                    first = false
                    out.append(goString(key)).append(':')
                    writeJson(out, value)
                }
                out.append('}')
            }
            element.isJsonArray -> {
                out.append('[')
                var first = true
                for (item in element.asJsonArray) {
                    if (!first) out.append(',')
                    first = false
                    writeJson(out, item)
                }
                out.append(']')
            }
            element.isJsonPrimitive -> {
                val primitive = element.asJsonPrimitive
                when {
                    primitive.isString ->
                        out.append(goString(primitive.asString))
                    primitive.isBoolean ->
                        out.append(if (primitive.asBoolean) "true" else "false")
                    else -> out.append(primitive.asString)
                }
            }
            else -> out.append("null")
        }
    }

    /** Escape one string the way the computer node JSON writer
     * escapes it, including its habit of writing the angle
     * brackets and the ampersand as unicode escapes. */
    fun goString(text: String): String {
        val out = StringBuilder()
        out.append('"')
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            when {
                ch == '"' -> out.append("\\\"")
                ch == '\\' -> out.append("\\\\")
                ch == '\n' -> out.append("\\n")
                ch == '\r' -> out.append("\\r")
                ch == '\t' -> out.append("\\t")
                ch == '<' -> out.append("\\u003c")
                ch == '>' -> out.append("\\u003e")
                ch == '&' -> out.append("\\u0026")
                ch == '\u2028' -> out.append("\\u2028")
                ch == '\u2029' -> out.append("\\u2029")
                ch < ' ' -> out.append(
                    "\\u%04x".format(ch.code)
                )
                ch.isHighSurrogate() -> {
                    val next = text.getOrNull(index + 1)
                    if (next != null && next.isLowSurrogate()) {
                        out.append(ch).append(next)
                        index += 1
                    } else {
                        out.append("\\ufffd")
                    }
                }
                ch.isLowSurrogate() -> out.append("\\ufffd")
                else -> out.append(ch)
            }
            index += 1
        }
        out.append('"')
        return out.toString()
    }
}

/** Refuse a sequence number a sender has already used. A plain
 * value with no socket and no clock, so the rule can be proven
 * in tests on its own. */
class MeshReplayGuard(
    val seen: MutableMap<String, Long> = mutableMapOf()
) {
    fun checkAndRecord(env: MeshEnvelope): String? {
        val last = seen[env.from]
        if (last != null && env.seq <= last) {
            return "That mesh message was already seen from this " +
                "sender. Replayed messages are refused and " +
                "nothing ran again."
        }
        seen[env.from] = env.seq
        return null
    }
}
