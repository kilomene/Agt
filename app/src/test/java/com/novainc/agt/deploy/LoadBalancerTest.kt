package com.novainc.agt.deploy

import com.novainc.agt.core.InstanceGroup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections

/**
 * The instance group balancer (deploy platform, item 12) over
 * real loopback sockets: ephemeral ports throughout, one
 * connection in flight at a time, so every assertion is
 * deterministic. The candidate list each balancer sees is
 * exactly what the runtime wires in production: the group's
 * stored membership filtered by which instances are running,
 * read fresh for every connection.
 */
class LoadBalancerTest {

    private val closables = mutableListOf<AutoCloseable>()

    @After fun tearDown() {
        for (c in closables) {
            try { c.close() } catch (e: Exception) { }
        }
    }

    /** A throwaway backend server: answers each line with its
     * own label prefixed, so a test can see WHICH instance a
     * connection landed on, then keeps reading until the peer
     * closes, like a well-behaved server. */
    private class EchoBackend(val label: String) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort

        @Volatile private var closed = false
        private val thread = Thread({
            while (!closed) {
                val conn = try {
                    server.accept()
                } catch (e: Exception) {
                    break
                }
                val handler = Thread {
                    try {
                        val reader = conn.getInputStream().bufferedReader()
                        val out = conn.getOutputStream()
                        var first = true
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (first) {
                                out.write("$label:$line\n".toByteArray())
                                out.flush()
                                first = false
                            }
                        }
                    } catch (e: Exception) {
                    } finally {
                        try { conn.close() } catch (e: Exception) { }
                    }
                }
                handler.isDaemon = true
                handler.start()
            }
        }, "echo-$label")

        init {
            thread.isDaemon = true
            thread.start()
        }

        override fun close() {
            closed = true
            try { server.close() } catch (e: Exception) { }
        }
    }

    private fun backend(label: String): EchoBackend {
        val b = EchoBackend(label)
        closables += b
        return b
    }

    private fun balancer(
        name: String = "svc",
        port: Int = 0,
        targets: () -> List<Int>,
        logs: MutableList<String>
    ): LoadBalancer {
        val lb = LoadBalancer(
            groupName = name,
            publicPort = port,
            targets = targets,
            log = { line -> synchronized(logs) { logs += line } }
        )
        closables += AutoCloseable { lb.stop() }
        assertTrue("balancer should bind", lb.start())
        return lb
    }

    private fun newLogs(): MutableList<String> =
        Collections.synchronizedList(mutableListOf())

    /** One full request through a port: connect, send, read the
     * one-line reply, close. */
    private fun roundTrip(port: Int, message: String): String {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 3000)
            s.soTimeout = 5000
            val out = s.getOutputStream()
            out.write("$message\n".toByteArray())
            out.flush()
            return s.getInputStream().bufferedReader().readLine() ?: ""
        }
    }

    /** A port nothing listens on: bound for a moment, read,
     * released. */
    private fun deadPort(): Int {
        val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = socket.localPort
        socket.close()
        return port
    }

    // ---- Rotation ------------------------------------------------

    @Test fun rotationRunsAcrossThreeRunningInstancesInOrder() {
        val a = backend("A")
        val b = backend("B")
        val c = backend("C")
        val lb = balancer(targets = { listOf(a.port, b.port, c.port) }, logs = newLogs())
        val landed = (1..6).map { roundTrip(lb.localPort, "ping$it").substringBefore(":") }
        assertEquals(listOf("A", "B", "C", "A", "B", "C"), landed)
    }

    @Test fun aDownInstanceIsSkippedAndTheRestKeepRotating() {
        val a = backend("A")
        backend("B") // Up and listening, but never a candidate (see below).
        val c = backend("C")
        // B's process is down, so the supervisor's state read
        // the runtime wires in leaves it out of the candidates
        // entirely: rotation runs over A and C alone.
        val lb = balancer(targets = { listOf(a.port, c.port) }, logs = newLogs())
        val landed = (1..4).map { roundTrip(lb.localPort, "ping$it").substringBefore(":") }
        assertEquals(listOf("A", "C", "A", "C"), landed)
    }

    // ---- Refusals ---------------------------------------------------

    @Test fun allInstancesDownRefusesCleanlyAndLogsTheRefusal() {
        val logs = newLogs()
        val lb = balancer(targets = { emptyList() }, logs = logs)
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", lb.localPort), 3000)
            s.soTimeout = 5000
            // The refusal is a clean close, not a hang and not a
            // reset the client has to guess at.
            assertEquals(-1, s.getInputStream().read())
        }
        // The refusal is logged before the socket closes, so by
        // the time the client sees the end of the stream the
        // line is already recorded.
        assertTrue(
            "refusal should be logged: $logs",
            logs.any { it.contains("no instance is running") }
        )
    }

    @Test fun instancesThatRefuseConnectionsFallThroughAndThenRefuse() {
        val dead1 = deadPort()
        val dead2 = deadPort()
        val logs = newLogs()
        val lb = balancer(targets = { listOf(dead1, dead2) }, logs = logs)
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", lb.localPort), 3000)
            s.soTimeout = 5000
            assertEquals(-1, s.getInputStream().read())
        }
        assertTrue(
            "refusal should be logged: $logs",
            logs.any { it.contains("every running instance refused") }
        )
    }

    @Test fun aDeadCandidateFallsThroughToTheNextInstance() {
        val dead = deadPort()
        val live = backend("LIVE")
        val lb = balancer(targets = { listOf(dead, live.port) }, logs = newLogs())
        // First connection starts its pass at the dead port and
        // must still land on the live instance; the second
        // starts at the live one directly.
        assertEquals("LIVE:one", roundTrip(lb.localPort, "one"))
        assertEquals("LIVE:two", roundTrip(lb.localPort, "two"))
    }

    // ---- Membership changes ------------------------------------------

    @Test fun membershipChangesTakeEffectOnTheNextConnection() {
        val a = backend("A")
        val b = backend("B")
        val ports = mapOf("dA" to a.port, "dB" to b.port)
        // The runtime's own wiring, reproduced: the group's
        // stored membership, filtered by which instances are
        // running, resolved fresh per connection.
        val membership = mutableListOf("dA")
        val running = mutableSetOf("dA", "dB")
        val logs = newLogs()
        val lb = balancer(
            targets = {
                synchronized(membership) { membership.toList() }
                    .filter { it in running }
                    .map { ports.getValue(it) }
            },
            logs = logs
        )
        assertEquals("A:one", roundTrip(lb.localPort, "one"))
        // B joins the group: rotation now reaches both.
        synchronized(membership) { membership += "dB" }
        val pair = setOf(
            roundTrip(lb.localPort, "two").substringBefore(":"),
            roundTrip(lb.localPort, "three").substringBefore(":")
        )
        assertEquals(setOf("A", "B"), pair)
        // A leaves the group: every connection lands on B.
        synchronized(membership) { membership -= "dA" }
        assertEquals("B:four", roundTrip(lb.localPort, "four"))
        assertEquals("B:five", roundTrip(lb.localPort, "five"))
        // B's process dies: the group has no running instance
        // and the next connection is refused, logged.
        running -= "dB"
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", lb.localPort), 3000)
            s.soTimeout = 5000
            assertEquals(-1, s.getInputStream().read())
        }
        assertTrue(logs.any { it.contains("no instance is running") })
    }

    // ---- The manager ---------------------------------------------------

    @Test fun reconcileStartsAndStopsListenersWithTheRecords() {
        val a = backend("A")
        val publicPort = deadPort()
        var groups: List<InstanceGroup> = listOf(
            InstanceGroup(
                id = "g1", name = "svc", slug = "svc",
                publicPort = publicPort, instanceIds = listOf("dA"),
                owner = "phoenix"
            )
        )
        val manager = GroupBalancers(
            loadGroups = { groups },
            targetsFor = { listOf(a.port) },
            log = { _, _ -> }
        )
        closables += AutoCloseable { manager.stopAll() }
        manager.reconcile()
        assertEquals(setOf(publicPort), manager.listeningPorts())
        assertEquals("A:hello", roundTrip(publicPort, "hello"))
        // The group record goes: the next reconcile stops the
        // listener, and the port refuses at the TCP level.
        groups = emptyList()
        manager.reconcile()
        assertEquals(emptySet<Int>(), manager.listeningPorts())
        // The port refuses at the TCP level once the listener is
        // gone. Poll briefly instead of a single connect: on a
        // shared runner a just freed ephemeral port can still
        // answer one stray connect while the close propagates,
        // and a listener that is genuinely still up answers
        // every attempt, so polling keeps the assertion honest
        // instead of flaky. CI run 48148503164 failed here on
        // one such connect while the same code passed the two
        // runs before it.
        val refusedBy = System.currentTimeMillis() + 2000
        while (true) {
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress("127.0.0.1", publicPort), 200)
                }
            } catch (expected: ConnectException) {
                break
            }
            if (System.currentTimeMillis() >= refusedBy) {
                fail("connecting to a deleted group's port should be refused")
            }
            Thread.sleep(100)
        }
    }
}
