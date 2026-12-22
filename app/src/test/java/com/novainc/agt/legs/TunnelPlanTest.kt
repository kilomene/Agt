package com.novainc.agt.legs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.Collections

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

    @Test
    fun quietTunnelShapeIsExplicit() {
        val cmd = TunnelPlan.prootCommand(
            "/proot", "/hosts", "/resolv", "/cloudflared",
            listOf("1.1.1.1:53")
        )
        // Two edge connections, metrics refresh stretched,
        // autoupdate off, all before the run word so the
        // bundled cloudflared parses them as tunnel flags.
        val run = cmd.indexOf("run")
        assertTrue(run > 0)
        assertEquals(
            "2", cmd[cmd.indexOf("--ha-connections") + 1]
        )
        assertTrue(cmd.indexOf("--ha-connections") < run)
        assertEquals(
            "60s",
            cmd[cmd.indexOf("--metrics-update-freq") + 1]
        )
        assertTrue(cmd.indexOf("--metrics-update-freq") < run)
        assertTrue(cmd.indexOf("--no-autoupdate") in 0 until run)
        // Log level stays info by omission: registered
        // lines are info lines and tracker truth rides
        // them. Heartbeat timing stays default by
        // omission so dead edge detection keeps its pace.
        assertFalse(cmd.contains("--loglevel"))
        assertFalse(cmd.contains("--heartbeat-interval"))
        assertEquals(
            "1", TunnelPlan.tunnelEnvironment()["GOMAXPROCS"]
        )
    }

    @Test
    fun originRequestErrorsDoNotFlipTunnelState() {
        // Live shaped lines from the field. A legacy port with
        // nothing listening, SSH among them, made cloudflared log
        // these while the tunnel itself was healthy. Every one
        // must land on ORIGIN_ERROR, which the leg handles by
        // leaving state and detail untouched.
        val originLines = listOf(
            "ERR Request error error=\"Unable to reach the origin service. " +
                "The service may be down or it may not be responding to " +
                "traffic from cloudflared: dial tcp 127.0.0.1:8022: " +
                "connect: connection refused\" connIndex=0 event=0 type=http",
            "ERR Request error error=\"dial tcp 127.0.0.1:22: connect: " +
                "connection refused\" connIndex=1 event=1 type=http",
            "ERR Request error error=\"dial tcp localhost:8080: connect: " +
                "connection refused\" connIndex=0 event=2 type=http",
            "ERR dial tcp [::1]:3000: connect: connection refused",
            "ERR connection refused by origin at 127.0.0.1:9000",
            "ERR failed to reach origin service at localhost:5000"
        )
        for (line in originLines) {
            assertEquals(
                line,
                TunnelPlan.LineMeaning.ORIGIN_ERROR,
                TunnelPlan.classifyLine(line)
            )
        }
        // Genuine edge trouble still moves state. The origin
        // carve out must not swallow these.
        assertEquals(
            TunnelPlan.LineMeaning.DROPPED,
            TunnelPlan.classifyLine("ERR disconnected from edge")
        )
        assertEquals(
            TunnelPlan.LineMeaning.DROPPED,
            TunnelPlan.classifyLine("ERR failed to connect to the edge")
        )
        assertEquals(
            TunnelPlan.LineMeaning.DROPPED,
            TunnelPlan.classifyLine("ERR unable to reach the edge")
        )
        assertEquals(
            TunnelPlan.LineMeaning.TROUBLE,
            TunnelPlan.classifyLine("ERR failed to dial edge")
        )
        assertEquals(
            TunnelPlan.LineMeaning.TROUBLE,
            TunnelPlan.classifyLine("ERR error registering connection with edge")
        )
    }

    @Test
    fun hungStartGuardOnlyFiresWhenNeverRegistered() {
        val start = 1_000_000L
        val pastLimit = start + TunnelPlan.HUNG_START_LIMIT_MS + 1L
        // Alive, not connected, never registered, past the limit.
        assertTrue(
            TunnelPlan.shouldRestartHungStart(
                procAlive = true, connected = false,
                everRegistered = false, procStartMs = start,
                nowMs = pastLimit
            )
        )
        // Registered once, then state read STARTING again far
        // past the limit. The guard must never fire.
        assertFalse(
            TunnelPlan.shouldRestartHungStart(
                procAlive = true, connected = false,
                everRegistered = true, procStartMs = start,
                nowMs = pastLimit + 600_000L
            )
        )
        // Still inside the limit, connected, dead, and unknown
        // start time all stay quiet.
        assertFalse(
            TunnelPlan.shouldRestartHungStart(
                procAlive = true, connected = false,
                everRegistered = false, procStartMs = start,
                nowMs = start + TunnelPlan.HUNG_START_LIMIT_MS
            )
        )
        assertFalse(
            TunnelPlan.shouldRestartHungStart(
                procAlive = true, connected = true,
                everRegistered = false, procStartMs = start,
                nowMs = pastLimit
            )
        )
        assertFalse(
            TunnelPlan.shouldRestartHungStart(
                procAlive = false, connected = false,
                everRegistered = false, procStartMs = start,
                nowMs = pastLimit
            )
        )
        assertFalse(
            TunnelPlan.shouldRestartHungStart(
                procAlive = true, connected = false,
                everRegistered = false, procStartMs = 0L,
                nowMs = pastLimit
            )
        )
    }

    @Test
    fun readerPumpEndsQuietlyWhenStreamClosesUnderIt() {
        val input = PipedInputStream()
        val output = PipedOutputStream(input)
        val lines = Collections.synchronizedList(mutableListOf<String>())
        var uncaught: Throwable? = null
        val reader = Thread {
            TunnelPlan.pumpLines(input) { lines.add(it) }
        }
        reader.setUncaughtExceptionHandler { _, e -> uncaught = e }
        reader.isDaemon = true
        reader.start()
        output.write("INF Registered tunnel connection connIndex=0\n".toByteArray())
        output.flush()
        val deadline = System.currentTimeMillis() + 5_000L
        while (lines.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
        }
        // Closing the stream under the blocked reader is what a
        // destroyed process does. The thread must end normally.
        output.close()
        input.close()
        reader.join(5_000L)
        assertFalse(reader.isAlive)
        assertNull(uncaught)
        assertEquals(
            listOf("INF Registered tunnel connection connIndex=0"),
            lines.toList()
        )
    }

    @Test
    fun readerPumpEndsQuietlyWhenDestroyedProcessClosesStream() {
        val proc = ProcessBuilder(
            "sh", "-c", "echo ready; exec sleep 30"
        ).redirectErrorStream(true).start()
        try {
            val lines = Collections.synchronizedList(mutableListOf<String>())
            var uncaught: Throwable? = null
            val reader = Thread {
                TunnelPlan.pumpLines(proc.inputStream) { lines.add(it) }
            }
            reader.setUncaughtExceptionHandler { _, e -> uncaught = e }
            reader.isDaemon = true
            reader.start()
            val deadline = System.currentTimeMillis() + 5_000L
            while (lines.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            assertEquals(listOf("ready"), lines.toList())
            proc.destroy()
            reader.join(5_000L)
            assertFalse(reader.isAlive)
            assertNull(uncaught)
        } finally {
            proc.destroyForcibly()
        }
    }

    @Test
    fun readerPumpSwallowsInterruptedStreamAndHandlerFailures() {
        // The exact field failure shape: the stream throws
        // InterruptedIOException out of a blocked read. The pump
        // returns normally instead of killing its thread.
        val broken = object : InputStream() {
            override fun read(): Int =
                throw InterruptedIOException("stream closed")
        }
        TunnelPlan.pumpLines(broken) { }
        // A handler that throws on one line, the way a log append
        // or state update could, loses neither the reader nor
        // the lines after it.
        val seen = mutableListOf<String>()
        TunnelPlan.pumpLines(
            ByteArrayInputStream("one\ntwo\nthree\n".toByteArray())
        ) { line ->
            if (line == "two") throw RuntimeException("update failed")
            seen.add(line)
        }
        assertEquals(listOf("one", "three"), seen)
    }
}
