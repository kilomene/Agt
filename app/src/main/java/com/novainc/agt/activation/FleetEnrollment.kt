package com.novainc.agt.activation

import com.novainc.agt.agent.DeviceIdentity
import com.novainc.agt.features.StrictJson
import java.util.Base64

/**
 * The Join fleet enrollment code, the one time token a mother
 * phone hands to one named fleet phone.
 *
 * Shape: the fixed scheme word, a dot, then base64url of one
 * JSON envelope. The envelope carries the mother public key and
 * the signed family invite the Phoenix provisioner already
 * speaks. The invite signature covers the family, the mother
 * fingerprint, the one phone allowed to use it, the expiry and
 * the nonce, so no field can be swapped after the mother signs.
 *
 * This validator runs on the joining phone before anything is
 * stored. It refuses an expired code, a code for another phone,
 * a code from the wrong mother once a mother is pinned, a code
 * from a revoked mother, and a nonce this phone already spent.
 * The provisioner repeats every check with its registry and burns
 * the nonce globally after one use, so replay on a second phone
 * dies there even when this local check cannot see it.
 *
 * The code carries no tunnel token, no Firebase key and no
 * mother address. Those are issued to the joining node alone
 * by automatic provisioning, under the joining node own
 * hostname, sealed to that node credential key. Scan and
 * approve is the whole owner step. Nobody enters a secret.
 */
object FleetEnrollment {

    const val SCHEME = "AGT_FLEET_ENROLL_1"

    /** A minted code lives ten minutes. Validation allows two
     * minutes of clock difference between the two phones. */
    const val MAX_LIFE_SECONDS = 600L
    const val CLOCK_SLACK_SECONDS = 120L
    const val MAX_CODE_CHARS = 2400

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val FAMILY_ID = Regex("^[A-Za-z0-9_]{8,64}$")
    private val NONCE = Regex("^[A-Za-z0-9_-]{16,64}$")
    private val B64URL = Regex("^[A-Za-z0-9_-]+$")

    private val ENVELOPE_KEYS = setOf("v", "kind", "motherPublicKey", "invite")
    private val INVITE_KEYS = setOf(
        "familyId", "inviterFingerprint", "inviteeFingerprint",
        "expiresAt", "nonce", "signature"
    )
    private val INVITE_KEYS_WITH_KEY = INVITE_KEYS + "inviterPublicKey"

    /** One enrollment code that passed every local check. */
    data class Code(
        val invite: NodeActivation.Invite,
        val motherPublicKeyB64: String,
        /** The invite alone, in the one fixed key order the
         * provisioning request hashes and the provisioner rehashes. */
        val inviteJson: String
    ) {
        val motherFingerprint: String get() = invite.inviterFingerprint
        val familyId: String get() = invite.familyId
        val expiresAtSec: Long get() = invite.expiresAtSec
    }

    enum class Refusal(val message: String) {
        NOT_ENROLLMENT(
            "That is not a Join fleet enrollment code. Nothing " +
                "was opened and nothing joined."
        ),
        BAD_SHAPE(
            "That enrollment code is damaged or incomplete. Ask " +
                "the mother phone to show a fresh code. Nothing joined."
        ),
        BAD_SIGNATURE(
            "That enrollment code does not carry a true signature " +
                "from the mother phone it names. It was refused. " +
                "Nothing joined."
        ),
        MOTHER_KEY_MISMATCH(
            "That enrollment code names a mother key that does not " +
                "match its mother fingerprint. It was refused. " +
                "Nothing joined."
        ),
        WRONG_MOTHER(
            "That enrollment code comes from a different mother " +
                "phone than the one this phone already trusts. It " +
                "was refused. Nothing joined."
        ),
        REVOKED_MOTHER(
            "That enrollment code comes from a mother phone that " +
                "has been revoked. It was refused. Nothing joined."
        ),
        WRONG_PHONE(
            "That enrollment code was made for a different phone. " +
                "Ask the mother phone to scan this phone code and " +
                "make one for this phone. Nothing joined."
        ),
        OWN_CODE(
            "That is an enrollment code from this phone itself. " +
                "Scan the code on the mother phone instead. " +
                "Nothing joined."
        ),
        EXPIRED(
            "That enrollment code has expired. Ask the mother " +
                "phone to show a fresh code. Nothing joined."
        ),
        TOO_LONG_LIVED(
            "That enrollment code claims a life longer than ten " +
                "minutes, so it was refused. Ask the mother phone " +
                "to show a fresh code. Nothing joined."
        ),
        REPLAYED(
            "That enrollment code was already used on this phone. " +
                "It works once only. Ask the mother phone for a " +
                "fresh code if this phone still needs to join."
        ),
        ALREADY_ACTIVE(
            "This phone already stands in the fleet with its own " +
                "address, so it does not need an enrollment code. " +
                "Nothing changed."
        ),
        STORAGE_FAILED(
            "Enrollment could not be stored on this phone, so " +
                "nothing joined. Close and reopen AGT, then " +
                "scan a fresh code from the mother phone."
        )
    }

    sealed class Result {
        data class Accepted(val code: Code) : Result()
        data class Refused(val refusal: Refusal) : Result() {
            val message: String get() = refusal.message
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

    /** The invite in the one fixed key order. The activation
     * request signature binds the hash of exactly these bytes
     * and the provisioner hashes the invite it received, so this
     * spelling is the contract both sides keep. The
     * provisioning request binds the hash of exactly this
     * text. */
    fun inviteJson(invite: NodeActivation.Invite): String {
        val invitee = invite.inviteeFingerprint?.let {
            "\"inviteeFingerprint\":${jsonString(it)},"
        } ?: ""
        val inviterKey = invite.inviterPublicKeyB64
            .takeIf { it.isNotBlank() }?.let {
                "\"inviterPublicKey\":${jsonString(it)},"
            } ?: ""
        return "{" +
            "\"familyId\":${jsonString(invite.familyId)}," +
            "\"inviterFingerprint\":" +
            "${jsonString(invite.inviterFingerprint)}," +
            inviterKey +
            invitee +
            "\"expiresAt\":${invite.expiresAtSec}," +
            "\"nonce\":${jsonString(invite.nonce)}," +
            "\"signature\":${jsonString(invite.signatureB64)}" +
            "}"
    }

    /** Wrap one signed invite and the mother public key into
     * the code text the mother phone shows as a QR and as copy
     * text. The invite must already name the one phone allowed
     * to use it. A bearer code for any phone is never minted. */
    fun makeCode(
        invite: NodeActivation.Invite,
        motherPublicKey: ByteArray
    ): String {
        require(motherPublicKey.size == 32) { "mother key must be 32 bytes" }
        require(
            invite.inviteeFingerprint != null &&
                HEX64.matches(invite.inviteeFingerprint)
        ) { "enrollment code must name the joining phone" }
        require(
            NodeActivation.fingerprint(motherPublicKey) ==
                invite.inviterFingerprint
        ) { "mother key does not match the invite signer" }
        val envelope = "{" +
            "\"v\":1," +
            "\"kind\":\"fleet_enroll\"," +
            "\"motherPublicKey\":" +
            jsonString(NodeActivation.encode64(motherPublicKey)) +
            "," +
            "\"invite\":${inviteJson(invite)}" +
            "}"
        return SCHEME + "." + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(envelope.toByteArray(Charsets.UTF_8))
    }

    /**
     * Judge one scanned enrollment code on the joining
     * phone. [expectedMotherFingerprint] is the mother this
     * phone already pinned, or null on first join, where the
     * owner compares the mother fingerprint on screen before
     * confirming. [usedNonces] holds nonces this phone already
     * spent. [revokedMotherFingerprints] holds mothers known
     * revoked to this phone. The provisioner registry stays
     * the final word on replay and revocation.
     */
    fun validate(
        raw: String,
        ownFingerprint: String,
        nowSeconds: Long,
        expectedMotherFingerprint: String? = null,
        usedNonces: Set<String> = emptySet(),
        revokedMotherFingerprints: Set<String> = emptySet()
    ): Result {
        val text = raw.trim()
        if (text.isEmpty() || text.length > MAX_CODE_CHARS) {
            return Result.Refused(Refusal.NOT_ENROLLMENT)
        }
        val parts = text.split(".")
        if (parts.size != 2 || parts[0] != SCHEME ||
            !B64URL.matches(parts[1])
        ) {
            return Result.Refused(Refusal.NOT_ENROLLMENT)
        }
        val envelopeBytes = try {
            val bytes = Base64.getUrlDecoder().decode(parts[1])
            val again = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(bytes)
            if (again != parts[1]) null else bytes
        } catch (e: Exception) {
            null
        } ?: return Result.Refused(Refusal.BAD_SHAPE)
        val envelope = try {
            StrictJson.parseObject(String(envelopeBytes, Charsets.UTF_8))
        } catch (e: Exception) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        if (envelope.keySet() != ENVELOPE_KEYS) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        val version = envelope.get("v")
        val kind = envelope.get("kind")
        if (version == null || !version.isJsonPrimitive ||
            !version.asJsonPrimitive.isNumber || version.asLong != 1L ||
            kind == null || !kind.isJsonPrimitive ||
            !kind.asJsonPrimitive.isString ||
            kind.asString != "fleet_enroll"
        ) {
            return Result.Refused(Refusal.NOT_ENROLLMENT)
        }
        val motherKeyText = envelope.get("motherPublicKey")
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString ?: return Result.Refused(Refusal.BAD_SHAPE)
        val motherKey = NodeActivation.decode64(motherKeyText)
            ?.takeIf { it.size == 32 }
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        val inviteObj = envelope.get("invite")
            ?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        if (inviteObj.keySet() != INVITE_KEYS &&
            inviteObj.keySet() != INVITE_KEYS_WITH_KEY
        ) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        fun stringField(name: String): String? =
            inviteObj.get(name)
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString
        val familyId = stringField("familyId")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        val inviter = stringField("inviterFingerprint")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        val invitee = stringField("inviteeFingerprint")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        val nonce = stringField("nonce")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        val signatureText = stringField("signature")
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        val expiresEl = inviteObj.get("expiresAt")
        if (expiresEl == null || !expiresEl.isJsonPrimitive ||
            !expiresEl.asJsonPrimitive.isNumber
        ) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        val expiresAt = try {
            expiresEl.asLong
        } catch (e: Exception) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        if (!FAMILY_ID.matches(familyId) ||
            !HEX64.matches(inviter) ||
            !HEX64.matches(invitee) ||
            !NONCE.matches(nonce)
        ) {
            return Result.Refused(Refusal.BAD_SHAPE)
        }
        val signature = NodeActivation.decode64(signatureText)
            ?.takeIf { it.size == 64 }
            ?: return Result.Refused(Refusal.BAD_SHAPE)
        if (NodeActivation.fingerprint(motherKey) != inviter) {
            return Result.Refused(Refusal.MOTHER_KEY_MISMATCH)
        }
        // The presented mother key rides inside the invite
        // to the provisioner, which trusts it only when its hash
        // equals the pinned mother fingerprint. Codes minted
        // before this field fall back to the envelope key,
        // already hash checked against the inviter below.
        val presentedKey = stringField("inviterPublicKey")
            ?: motherKeyText
        if (presentedKey != motherKeyText) {
            return Result.Refused(Refusal.MOTHER_KEY_MISMATCH)
        }
        val invite = NodeActivation.Invite(
            familyId = familyId,
            inviterFingerprint = inviter,
            inviteeFingerprint = invitee,
            expiresAtSec = expiresAt,
            nonce = nonce,
            signatureB64 = signatureText,
            inviterPublicKeyB64 = presentedKey
        )
        val signed = DeviceIdentity.verify(
            motherKey,
            invite.canonical().toByteArray(Charsets.UTF_8),
            signature
        )
        if (!signed) return Result.Refused(Refusal.BAD_SIGNATURE)
        if (inviter == ownFingerprint) {
            return Result.Refused(Refusal.OWN_CODE)
        }
        if (!expectedMotherFingerprint.isNullOrBlank() &&
            expectedMotherFingerprint != inviter
        ) {
            return Result.Refused(Refusal.WRONG_MOTHER)
        }
        if (inviter in revokedMotherFingerprints) {
            return Result.Refused(Refusal.REVOKED_MOTHER)
        }
        if (invitee != ownFingerprint) {
            return Result.Refused(Refusal.WRONG_PHONE)
        }
        if (nowSeconds >= expiresAt) {
            return Result.Refused(Refusal.EXPIRED)
        }
        if (expiresAt - nowSeconds >
            MAX_LIFE_SECONDS + CLOCK_SLACK_SECONDS
        ) {
            return Result.Refused(Refusal.TOO_LONG_LIVED)
        }
        if (nonce in usedNonces) {
            return Result.Refused(Refusal.REPLAYED)
        }
        return Result.Accepted(
            Code(
                invite = invite,
                motherPublicKeyB64 = motherKeyText,
                inviteJson = inviteJson(invite)
            )
        )
    }
}
