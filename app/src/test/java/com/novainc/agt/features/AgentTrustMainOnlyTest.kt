package com.novainc.agt.features

import com.novainc.agt.agent.AgentTrust
import com.novainc.agt.core.AgentKey
import com.novainc.agt.core.AgtSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The main-only verification door FeatureHost relies on: a spec
 * signed by the main key verifies; a spec signed by an admitted
 * agent's key does not, even though that same key verifies jobs
 * through verifySigner.
 */
class AgentTrustMainOnlyTest {

    private val payload = FeatureTestSupport.parse("""{"specVersion":1}""")

    @Test
    fun legacyPhoenixKeyIsTheMainKey() {
        val settings = AgtSettings(phoenixPublicKey = FeatureTestSupport.mainPubB64)
        assertEquals(
            FeatureTestSupport.mainPubB64, AgentTrust.mainPublicKey(settings)
        )
        assertTrue(
            AgentTrust.verifyMainOnly(
                settings, payload,
                FeatureTestSupport.signB64(FeatureTestSupport.mainSeed, payload)
            )
        )
        assertFalse(
            AgentTrust.verifyMainOnly(
                settings, payload,
                FeatureTestSupport.signB64(FeatureTestSupport.agentSeed, payload)
            )
        )
    }

    @Test
    fun agentKeyVerifiesJobsButNeverSpecs() {
        val settings = AgtSettings(
            agents = listOf(
                AgentKey(
                    AgentTrust.MAIN_AGENT_ID, FeatureTestSupport.mainPubB64,
                    AgentKey.ROLE_MAIN, 0L
                ),
                AgentKey(
                    "scout", FeatureTestSupport.agentPubB64,
                    AgentKey.ROLE_AGENT, 0L
                )
            )
        )
        val agentSig = FeatureTestSupport.signB64(FeatureTestSupport.agentSeed, payload)
        // The agent's signature is genuinely valid for jobs...
        assertNotNull(AgentTrust.verifySigner(settings, payload, agentSig))
        // ...and worthless for a feature spec.
        assertFalse(AgentTrust.verifyMainOnly(settings, payload, agentSig))
        assertTrue(
            AgentTrust.verifyMainOnly(
                settings, payload,
                FeatureTestSupport.signB64(FeatureTestSupport.mainSeed, payload)
            )
        )
    }

    @Test
    fun garbageSignatureIsRefused() {
        val settings = AgtSettings(phoenixPublicKey = FeatureTestSupport.mainPubB64)
        assertFalse(AgentTrust.verifyMainOnly(settings, payload, "not-a-signature"))
        assertFalse(AgentTrust.verifyMainOnly(settings, payload, ""))
    }
}
