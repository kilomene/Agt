package com.novainc.agt.legs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelTruthTest {
    @Test
    fun oneDropOutOfFourStaysConnected() {
        val tracker = TunnelPlan.ConnectionTracker()
        for (i in 0..3) {
            val v = tracker.onLine(
                TunnelPlan.LineMeaning.REGISTERED,
                "INF Registered tunnel connection connIndex=$i", 1_000L
            )
            assertTrue(v.connected)
        }
        assertEquals(4, tracker.count())
        val dropped = tracker.onLine(
            TunnelPlan.LineMeaning.DROPPED,
            "ERR disconnected connIndex=1", 2_000L
        )
        assertEquals(3, dropped.count)
        assertTrue(dropped.connected)
        assertTrue(dropped.dropCounted)
        assertEquals(1L, tracker.dropCount())
    }

    @Test
    fun countReachingZeroIsTheStateChange() {
        val tracker = TunnelPlan.ConnectionTracker()
        tracker.onLine(
            TunnelPlan.LineMeaning.REGISTERED,
            "Registered tunnel connection connIndex=0", 1_000L
        )
        val trouble = tracker.onLine(
            TunnelPlan.LineMeaning.TROUBLE, "ERR failed something", 1_500L
        )
        assertTrue(trouble.connected)
        assertEquals(1, trouble.count)
        val dropped = tracker.onLine(
            TunnelPlan.LineMeaning.DROPPED,
            "ERR no more connections", 2_000L
        )
        assertEquals(0, dropped.count)
        assertFalse(dropped.connected)
        val back = tracker.onLine(
            TunnelPlan.LineMeaning.REGISTERED,
            "Registered tunnel connection connIndex=0", 5_500L
        )
        assertTrue(back.connected)
        assertEquals(3_500L, back.reconnectMs)
        assertEquals(3_500L, tracker.lastReconnectMs())
    }

    @Test
    fun staleGenerationWritesNothing() {
        val generation = TunnelPlan.Generation()
        val first = generation.next()
        assertTrue(generation.isCurrent(first))
        val second = generation.next()
        assertFalse(generation.isCurrent(first))
        assertTrue(generation.isCurrent(second))
        generation.invalidate()
        assertFalse(generation.isCurrent(second))
    }

    @Test
    fun boundedLogQueueDropsAndCounts() {
        val queue = TunnelPlan.BoundedLogQueue(capacity = 2)
        assertTrue(queue.offer("one"))
        assertTrue(queue.offer("two"))
        assertFalse(queue.offer("three"))
        assertEquals(1L, queue.droppedCount())
        assertEquals("one", queue.poll(10L))
        assertTrue(queue.offer("three"))
    }

    @Test
    fun quicNeverRestartsOnProbeAloneWhileConnected() {
        assertFalse(
            TunnelPlan.shouldRestartOnProbe(
                TunnelPlan.Protocol.QUIC, connectionCount = 4,
                consecutiveFailures = 99
            )
        )
        assertTrue(
            TunnelPlan.shouldRestartOnProbe(
                TunnelPlan.Protocol.QUIC, connectionCount = 0,
                consecutiveFailures = TunnelPlan.PROBE_FAILURE_LIMIT
            )
        )
        assertTrue(
            TunnelPlan.shouldRestartOnProbe(
                TunnelPlan.Protocol.HTTP2, connectionCount = 4,
                consecutiveFailures = TunnelPlan.PROBE_FAILURE_LIMIT
            )
        )
        assertFalse(
            TunnelPlan.shouldRestartOnProbe(
                TunnelPlan.Protocol.HTTP2, connectionCount = 4,
                consecutiveFailures = 1
            )
        )
    }

    @Test
    fun recoveryWhileStartingReadsCount() {
        assertTrue(TunnelPlan.recoveredWhileStarting(1))
        assertFalse(TunnelPlan.recoveredWhileStarting(0))
    }

    @Test
    fun protocolWordAndStatsRoundTrip() {
        assertEquals(
            TunnelPlan.Protocol.HTTP2, TunnelPlan.protocolFromWord("http2")
        )
        assertEquals(
            TunnelPlan.Protocol.QUIC, TunnelPlan.protocolFromWord("quic")
        )
        assertEquals(
            TunnelPlan.Protocol.QUIC, TunnelPlan.protocolFromWord("junk")
        )
        assertEquals(
            TunnelPlan.Protocol.QUIC, TunnelPlan.protocolFromWord(null)
        )
        val stats = TunnelPlan.ProtocolStats()
            .withDrop().withDrop().withReconnect(4_000L).withReconnect(9_000L)
        assertEquals(2L, stats.drops)
        assertEquals(2L, stats.reconnects)
        assertEquals(13_000L, stats.reconnectTotalMs)
        assertEquals(9_000L, stats.reconnectSlowestMs)
        assertEquals(stats, TunnelPlan.ProtocolStats.decode(stats.encode()))
        assertEquals(
            TunnelPlan.ProtocolStats(),
            TunnelPlan.ProtocolStats.decode("broken")
        )
    }
}
