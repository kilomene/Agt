package com.novainc.agt.features

import com.novainc.agt.agent.DeviceIdentity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Signature verification: main key only, over the exact canonical
 * bytes. A spec signed by an admitted agent key must fail, and a
 * signature made over any non-canonical serialization must fail.
 */
class FeatureVerifierTest {

    private val body = FeatureTestSupport.parse(
        FeatureTestSupport.envelope(3, "[${FeatureTestSupport.feature()}]")
    )

    @Test
    fun mainKeySignatureVerifies() {
        val sig = FeatureTestSupport.signB64(FeatureTestSupport.mainSeed, body)
        assertTrue(
            FeatureVerifier.verifyMainOnly(body, sig, FeatureTestSupport.mainPubB64)
        )
    }

    @Test
    fun tamperedBodyFails() {
        val sig = FeatureTestSupport.signB64(FeatureTestSupport.mainSeed, body)
        val tampered = FeatureTestSupport.parse(
            FeatureTestSupport.envelope(
                3, "[${FeatureTestSupport.feature(title = "Evil")}]"
            )
        )
        assertFalse(
            FeatureVerifier.verifyMainOnly(tampered, sig, FeatureTestSupport.mainPubB64)
        )
    }

    @Test
    fun agentKeySignatureRejected() {
        val sig = FeatureTestSupport.signB64(FeatureTestSupport.agentSeed, body)
        // The signature itself is well formed: it verifies against the
        // agent key that made it.
        assertTrue(
            FeatureVerifier.verifyMainOnly(body, sig, FeatureTestSupport.agentPubB64)
        )
        // But FeatureHost verifies only against the main key, and
        // there the very same signature is rejected.
        assertFalse(
            FeatureVerifier.verifyMainOnly(body, sig, FeatureTestSupport.mainPubB64)
        )
    }

    @Test
    fun signatureOverNonCanonicalBytesRejected() {
        // Sign the raw text with spaces and unsorted keys instead of
        // the canonical form: verification over canonical bytes fails.
        val raw = """{ "specVersion": 3, "specFormat": 1 }"""
        val sig = Base64.getEncoder().withoutPadding().encodeToString(
            DeviceIdentity.sign(
                FeatureTestSupport.mainSeed, raw.toByteArray(Charsets.UTF_8)
            )
        )
        assertFalse(
            FeatureVerifier.verifyMainOnly(body, sig, FeatureTestSupport.mainPubB64)
        )
    }

    @Test
    fun hashMatchesCanonicalForm() {
        val hex = FeatureVerifier.sha256Hex(body)
        assertTrue(FeatureVerifier.hashMatches(body, hex))
        assertTrue(FeatureVerifier.hashMatches(body, hex.uppercase()))
        assertFalse(FeatureVerifier.hashMatches(body, "0".repeat(64)))
        assertFalse(FeatureVerifier.hashMatches(body, "abcd"))
    }

    @Test
    fun malformedInputsReturnFalse() {
        assertFalse(
            FeatureVerifier.verifyMainOnly(body, "not-base64!!", FeatureTestSupport.mainPubB64)
        )
        assertFalse(
            FeatureVerifier.verifyMainOnly(body, "", FeatureTestSupport.mainPubB64)
        )
        assertFalse(
            FeatureVerifier.verifyMainOnly(
                body,
                FeatureTestSupport.signB64(FeatureTestSupport.mainSeed, body),
                "garbage-key"
            )
        )
    }
}
