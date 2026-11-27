package com.novainc.agt.features

import com.google.gson.JsonObject
import com.novainc.agt.agent.DeviceIdentity
import com.novainc.agt.agent.JobEngine
import java.security.MessageDigest

/**
 * Canonical form, hash and signature verification for feature specs.
 *
 * The canonical form is exactly the existing [JobEngine.canonicalJson]:
 * keys sorted recursively, no whitespace, Gson string serialization
 * including its unicode escapes for & < > = and '. No second
 * canonicalization implementation exists; the publisher's Python mirror
 * of that same function is what signs.
 *
 * The signed bytes are the canonical form of the envelope object
 * itself (the signature travels separately, mirroring the job scheme's
 * payload/signature split). Because the envelope carries deviceId and
 * specVersion inside the signed content, a spec cannot be replayed
 * across devices or re-issued at another version under one signature.
 *
 * Verification is main-key only: the caller supplies the main agent's
 * public key (the paired main key or the baked Phoenix key, resolved
 * through AgentTrust at the call site). Admitted agent keys are never
 * accepted here; that is a deliberate tightening over job verification.
 */
object FeatureVerifier {

    /** Canonical bytes of a parsed spec body. */
    fun canonicalBytes(body: JsonObject): ByteArray =
        JobEngine.canonicalJson(body).toByteArray(Charsets.UTF_8)

    /** Lowercase hex SHA-256 of the canonical bytes. */
    fun sha256Hex(body: JsonObject): String = sha256Hex(canonicalBytes(body))

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** True when the body's canonical hash equals [expectedHex]. */
    fun hashMatches(body: JsonObject, expectedHex: String): Boolean =
        expectedHex.length == 64 && sha256Hex(body).equals(expectedHex, ignoreCase = true)

    /**
     * Verify [signatureB64] (base64 Ed25519, padding optional) over the
     * canonical bytes of [body] against the main public key
     * [mainPublicKeyB64]. Any malformed input is simply false.
     */
    fun verifyMainOnly(
        body: JsonObject,
        signatureB64: String,
        mainPublicKeyB64: String
    ): Boolean {
        val pub = DeviceIdentity.publicKeyBytesFromBase64(mainPublicKeyB64) ?: return false
        val sig = DeviceIdentity.signatureFromBase64(signatureB64) ?: return false
        return DeviceIdentity.verify(pub, canonicalBytes(body), sig)
    }
}
