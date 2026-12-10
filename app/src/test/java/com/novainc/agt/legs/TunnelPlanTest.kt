package com.novainc.agt.legs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelPlanTest {
    @Test
    fun disconnectLinesLeaveConnected() {
        assertEquals(
            TunnelPlan.LineMeaning.REGISTERED,
            TunnelPlan.classifyLine("INF Registered tunnel connection connIndex=0")
        )
        assertEquals(
            TunnelPlan.LineMeaning.DROPPED,
            TunnelPlan.classifyLine("ERR disconnected from edge")
        )
        assertEquals(
            TunnelPlan.LineMeaning.DROPPED,
            TunnelPlan.classifyLine("connection terminated")
        )
        assertEquals(
            TunnelPlan.LineMeaning.TROUBLE,
            TunnelPlan.classifyLine("ERR failed to dial edge")
        )
        assertEquals(
            TunnelPlan.LineMeaning.OTHER,
            TunnelPlan.classifyLine("INF Starting tunnel")
        )
    }

    @Test
    fun backoffStartsFastAndCaps() {
        assertEquals(1_000L, TunnelPlan.RESTART_FIRST_MS)
        assertEquals(2_000L, TunnelPlan.nextBackoffMs(1_000L))
        assertEquals(
            TunnelPlan.RESTART_CAP_MS,
            TunnelPlan.nextBackoffMs(TunnelPlan.RESTART_CAP_MS)
        )
    }

    @Test
    fun protocolIsExplicitAndDefaultsQuic() {
        val cmd = TunnelPlan.prootCommand(
            "/proot", "/hosts", "/resolv", "/cloudflared",
            listOf("1.1.1.1:53")
        )
        val i = cmd.indexOf("--protocol")
        assertTrue(i >= 0)
        assertEquals("quic", cmd[i + 1])
        val h2 = TunnelPlan.prootCommand(
            "/proot", "/hosts", "/resolv", "/cloudflared",
            listOf("1.1.1.1:53"), TunnelPlan.Protocol.HTTP2
        )
        assertEquals("http2", h2[h2.indexOf("--protocol") + 1])
    }
}
