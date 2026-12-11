package com.novainc.agt.deploy

import com.novainc.agt.core.InstanceGroup
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import com.novainc.agt.core.AcceptGuard
import com.novainc.agt.core.BoundedConnectionPool
import java.util.concurrent.atomic.AtomicInteger

/**
 * Round robin target selection for one balancer: each call
 * rotates the candidate list by one more place, so successive
 * connections start at successive candidates and, when every
 * candidate answers, land on successive instances in order.
 * Pure apart from the counter, and deterministic from a fresh
 * counter, which is what the rotation tests pin down.
 */
class RoundRobin {
    private val counter = AtomicInteger(0)

    fun <T> order(candidates: List<T>): List<T> {
        if (candidates.size <= 1) return candidates
        val start = Math.floorMod(counter.getAndIncrement(), candidates.size)
        if (start == 0) return candidates
        return candidates.drop(start) + candidates.take(start)
    }
}

/**
 * The local balancer for one instance group (deploy platform,
 * item 12): a plain loopback socket listener on the group's
 * public port that forwards each incoming connection to one
 * running instance, round robin.
 *
 * Plain sockets, not the native layer: the forwarding is a
 * byte stream copy between two TCP sockets, which the JVM
 * socket API does directly; the native layer exists to run
 * processes, and no process needs to exist for a proxy the app
 * itself can be. Keeping the balancer in process also keeps
 * its lifecycle exactly the listener's: no child process to
 * supervise, leak or orphan.
 *
 * The candidate set is read FRESH from [targets] for every
 * connection, and [targets] is wired by the runtime to the
 * supervisor's own process state (a live process handle or
 * not) filtered through the group's stored membership: an
 * instance whose process is down is simply absent from the
 * candidates, and a membership change takes effect on the very
 * next connection. The balancer itself never probes an
 * instance port to decide liveness; the only connects it makes
 * are the forwards themselves. A candidate whose port refuses
 * the forward (its process died between the state read and the
 * connect, or never listened) falls through to the next
 * candidate under a connect timeout, so a dead port can never
 * hang the caller. When no candidate can take the connection,
 * the accepted socket is closed at once and the refusal is
 * logged: a clean refusal, never a hang.
 *
 * Forwarding preserves the byte stream in both directions with
 * half-close discipline: when one direction reaches its end,
 * the peer socket's output is shut so the other side sees the
 * end of the stream, and both sockets close once both
 * directions are done (or at once on an I/O error).
 */
class LoadBalancer(
    val groupName: String,
    val publicPort: Int,
    private val targets: () -> List<Int>,
    private val log: (String) -> Unit,
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS
) {
    private val rotation = RoundRobin()
    private val active: MutableSet<Socket> =
        Collections.synchronizedSet(HashSet())

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var pool: BoundedConnectionPool? = null

    val isListening: Boolean
        get() = server?.isClosed == false && acceptThread?.isAlive == true

    /** Supervisor check: a listener whose accept thread
     * died is raised again on the same socket, and a
     * server that is down is started. Called on the sync
     * cadence so a dead accept road is noticed and healed
     * instead of leaving a port that answers nothing. */
    @Synchronized
    fun ensureAccepting(): Boolean {
        val socket = server
        if (socket != null && !socket.isClosed) {
            if (acceptThread?.isAlive == true) return true
            log("balancer accept thread died; raising it again")
            raiseAcceptThread(socket)
            return acceptThread?.isAlive == true
        }
        return start()
    }

    private fun raiseAcceptThread(socket: ServerSocket) {
        if (pool == null) {
            pool = BoundedConnectionPool("agt-balancer", 16, 32)
        }
        val thread = Thread({ acceptLoop(socket) }, "agt-balancer")
        thread.isDaemon = true
        acceptThread = thread
        thread.start()
    }

    /** The port the listener is actually bound to (the public
     * port, unless the balancer was built on port 0 in a test,
     * in which case the ephemeral port the OS chose). */
    val localPort: Int
        get() = server?.localPort ?: publicPort

    /**
     * Bind the listener and start accepting. Returns false,
     * with the reason logged, when the port cannot be bound
     * (another listener holds it): the balancer stays down and
     * the manager's next reconcile retries, so a port freed
     * later is picked up without a restart.
     */
    @Synchronized
    fun start(): Boolean {
        if (isListening) return true
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress("127.0.0.1", publicPort))
        } catch (e: Exception) {
            try { socket.close() } catch (ignored: Exception) { }
            log(
                "instance group $groupName balancer could not listen " +
                    "on port $publicPort: ${e.message}"
            )
            return false
        }
        server = socket
        raiseAcceptThread(socket)
        return true
    }

    /** Stop listening and drop every in-flight connection. */
    @Synchronized
    fun stop() {
        val socket = server
        server = null
        acceptThread = null
        pool?.shutdown()
        pool = null
        if (socket != null) {
            try { socket.close() } catch (ignored: Exception) { }
        }
        val open = synchronized(active) { active.toList() }
        for (s in open) {
            try { s.close() } catch (ignored: Exception) { }
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        var failures = 0
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (e: Exception) {
                if (socket.isClosed) return
                failures++
                // Bounded backoff, never a tight spin
                // against a failing listener.
                AcceptGuard.sleepBackoff(failures)
                continue
            }
            failures = 0
            val accepted = pool?.submit { handle(client) } ?: false
            if (!accepted) {
                // Pool and queue full: a clean refusal
                // now, never unbounded connection threads.
                try { client.close() } catch (ignored: Exception) { }
            }
        }
    }

    private fun handle(client: Socket) {
        active += client
        var upstream: Socket? = null
        try {
            val candidates = try {
                targets()
            } catch (e: Exception) {
                emptyList()
            }
            val ordered = rotation.order(candidates)
            if (ordered.isEmpty()) {
                log(
                    "connection to instance group $groupName refused: " +
                        "no instance is running"
                )
                return
            }
            for (port in ordered) {
                val attempt = Socket()
                try {
                    attempt.connect(
                        InetSocketAddress("127.0.0.1", port), connectTimeoutMs
                    )
                    upstream = attempt
                    break
                } catch (e: Exception) {
                    // This candidate cannot take the connection:
                    // fall through to the next one rather than
                    // hanging or failing the caller.
                    try { attempt.close() } catch (ignored: Exception) { }
                }
            }
            val up = upstream
            if (up == null) {
                log(
                    "connection to instance group $groupName refused: " +
                        "every running instance refused a connection"
                )
                return
            }
            active += up
            pipe(client, up)
        } finally {
            // pipe() owns the sockets once it starts; on every
            // earlier exit (refusal, all candidates dead) this
            // closes what handle opened. Closing an already
            // closed socket is a no-op, so the refusal path and
            // the piped path share this safely ONLY because pipe
            // blocks until the connection is over.
            closeQuietly(client)
            upstream?.let { closeQuietly(it) }
            active -= client
            upstream?.let { active -= it }
        }
    }

    /**
     * Copy bytes in both directions until both are done. Each
     * direction, on reaching the end of its stream, shuts the
     * peer's output so the far side sees the end cleanly; an
     * I/O error closes both sockets at once, which unblocks the
     * other direction's read. Returns when the connection is
     * fully over.
     */
    private fun pipe(a: Socket, b: Socket) {
        val remaining = AtomicInteger(2)
        fun oneDone() {
            if (remaining.decrementAndGet() == 0) {
                closeQuietly(a)
                closeQuietly(b)
            }
        }
        fun pump(from: Socket, to: Socket) {
            try {
                val input: InputStream = from.getInputStream()
                val output: OutputStream = to.getOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    output.flush()
                }
                // Clean end of this direction: tell the peer no
                // more bytes are coming, and let the other
                // direction finish on its own schedule.
                try { to.shutdownOutput() } catch (ignored: Exception) { }
            } catch (e: Exception) {
                closeQuietly(a)
                closeQuietly(b)
            } finally {
                oneDone()
            }
        }
        val t1 = Thread({ pump(a, b) }, "agt-balancer-$groupName-up")
        val t2 = Thread({ pump(b, a) }, "agt-balancer-$groupName-down")
        t1.isDaemon = true
        t2.isDaemon = true
        t1.start()
        t2.start()
        // A join interrupted by shutdown must not throw out
        // of the connection thread. The sockets close in
        // the caller finally either way.
        for (t in listOf(t1, t2)) {
            try {
                t.join()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                closeQuietly(a)
                closeQuietly(b)
            } catch (e: Exception) {
            }
        }
    }

    private fun closeQuietly(socket: Socket) {
        try { socket.close() } catch (ignored: Exception) { }
    }

    companion object {
        /** How long a forward connect may take before the
         * balancer falls through to the next candidate: the
         * same 1500ms the supervisor allows its own port
         * connect, so a dead instance port costs a caller at
         * most that per dead candidate, never a hang. */
        const val CONNECT_TIMEOUT_MS = 1500
    }
}

/**
 * The set of live balancers, one per stored instance group,
 * kept in agreement with the group records by [reconcile]:
 * a group that appears gets a listener, a group that vanishes
 * loses it, a group whose public port changed is rebound. The
 * runtime reconciles at start, on every group change, and on
 * its sync cadence, so the listeners converge on the records
 * the way the desk's deployment rows converge on the local
 * store. Membership and process state are NOT reconciled here:
 * they are read fresh per connection through [targetsFor],
 * which the runtime wires to the group's stored membership
 * filtered by the supervisor's live process state.
 */
class GroupBalancers(
    private val loadGroups: () -> List<InstanceGroup>,
    private val targetsFor: (groupId: String) -> List<Int>,
    private val log: (groupId: String, line: String) -> Unit
) {
    private class Live(val name: String, val port: Int, val balancer: LoadBalancer)

    private val live = HashMap<String, Live>()

    @Synchronized
    fun reconcile() {
        val groups = try {
            loadGroups()
        } catch (e: Exception) {
            return
        }
        val wanted = groups.associateBy { it.id }
        for ((id, entry) in live.entries.toList()) {
            val g = wanted[id]
            if (g == null || g.publicPort != entry.port || g.name != entry.name) {
                entry.balancer.stop()
                live.remove(id)
            }
        }
        for (g in groups) {
            val existing = live[g.id]
            if (existing != null) {
                // A live listener with a dead accept
                // thread is healed here, on the reconcile
                // cadence, instead of answering nothing.
                try { existing.balancer.ensureAccepting() } catch (e: Exception) { }
                continue
            }
            if (!InstanceGroups.isValidPort(g.publicPort)) continue
            val balancer = LoadBalancer(
                groupName = g.name,
                publicPort = g.publicPort,
                targets = { targetsFor(g.id) },
                log = { line -> log(g.id, line) }
            )
            if (balancer.start()) {
                live[g.id] = Live(g.name, g.publicPort, balancer)
            }
        }
    }

    @Synchronized
    fun stopAll() {
        for ((_, entry) in live) entry.balancer.stop()
        live.clear()
    }

    /** The group ids with a live listener right now. */
    @Synchronized
    fun listeningGroupIds(): Set<String> = live.keys.toSet()

    /** The ports currently being listened on. */
    @Synchronized
    fun listeningPorts(): Set<Int> =
        live.values.map { it.port }.toSet()
}
