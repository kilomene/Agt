package com.novainc.agt.agent

import com.novainc.agt.core.AgentKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class XfceSessionAccessTest {
    @Test fun ownSessionGranted() {
        val d = XfceSessionAccess.decide("instinct", AgentKey.ROLE_AGENT, "")
        assertEquals("instinct", d.agent); assertNull(d.error)
    }
    @Test fun peerSessionRefused() {
        val d = XfceSessionAccess.decide("instinct", AgentKey.ROLE_AGENT, "phoenix")
        assertNull(d.agent); assertNotNull(d.error)
    }
    @Test fun mainReadsAny() {
        val d = XfceSessionAccess.decide("phoenix", AgentKey.ROLE_MAIN, "instinct")
        assertEquals("instinct", d.agent); assertNull(d.error)
    }
    @Test fun unknownRefused() {
        val d = XfceSessionAccess.decide("", AgentKey.ROLE_AGENT, "instinct")
        assertNull(d.agent); assertNotNull(d.error)
    }
}
