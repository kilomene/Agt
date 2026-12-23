package com.novainc.agt.legs

import java.io.InputStream

/**
 * Pure builders for the tunnel's PRoot launch, separated from the
 * Android-facing leg so they can be unit tested without a device.
 *
 * Why PRoot at all: cloudflared's Go resolver, left to its defaults
 * on Android, asks [::1]:53 for the tunnel edge addresses and gets
 * SERVFAIL ("server misbehaving"), so the tunnel never connected
 * even with the internet up. --dns-resolver-addrs fixes only the
 * first stage (the SRV lookup); resolving the SRV targets
 * (region1/region2.v2.argotunnel.com) still uses the same broken
 * system resolver and dies the same way. Bench-proven on
 * 2026-11-15, twice over two 10 minute soak phases: run cloudflared
 * under PRoot rooted at the host "/" with an /etc/hosts that pins
 * the region hostnames to IPs the app resolved itself (Kotlin
 * resolves fine through Android netd) and an /etc/resolv.conf with
 * working nameservers, and every DNS stage passes.
 */
object TunnelPlan {
    const val REGION1 = "region1.v2.argotunnel.com"
    const val REGION2 = "region2.v2.argotunnel.com"

    /** Last-resort edge pins, used only when live resolution fails
     * and no earlier good set was persisted. The region addresses
     * are anycast inside these two /24s and change slowly; the set
     * below was read fresh from 1.1.1.1 on 2026-11-15. */
    val SEED_REGION1 = listOf("198.41.192.67", "198.41.192.77", "198.41.192.107")
    val SEED_REGION2 = listOf("198.41.200.193", "198.41.200.113", "198.41.200.63")

    /** /etc/hosts content for the PRoot view: localhost plus every
     * resolved IP pinned to its region hostname, so cloudflared's
     * stage-2 lookup is answered from the file and never reaches
     * the broken system resolver. */
    fun hostsContent(region1Ips: List<String>, region2Ips: List<String>): String {
        val sb = StringBuilder()
        sb.append("127.0.0.1 localhost\n")
        sb.append("::1 localhost ip6-localhost ip6-loopback\n")
        for (ip in region1Ips) sb.append(ip).append(' ').append(REGION1).append('\n')
        for (ip in region2Ips) sb.append(ip).append(' ').append(REGION2).append('\n')
        return sb.toString()
    }

    /** /etc/resolv.conf content for the PRoot view: the given DNS
     * servers (bare IPs, order preserved, duplicates dropped), then
     * 1.1.1.1 and 8.8.8.8 when not already present. This carries
     * the lookups the hosts file does not cover (the features and
     * API prechecks), which fail soft but noisy without it. */
    fun resolvContent(dnsServers: List<String>): String {
        val addrs = LinkedHashSet<String>()
        for (ip in dnsServers) {
            val clean = ip.trim().trim('[', ']')
            if (clean.isNotEmpty()) addrs.add(clean)
        }
        addrs.add("1.1.1.1")
        addrs.add("8.8.8.8")
        return addrs.joinToString("") { "nameserver $it\n" }
    }

    /** The full PRoot command that runs cloudflared on the host
     * root with the prepared hosts and resolv.conf bound over the
     * system ones. PRoot 5.3.0 rejects a "--" separator before the
     * command, so there is none. The --dns-resolver-addrs flags
     * stay: they cover the SRV stage, the binds cover the rest. */
    /** Edge protocol choice, explicit in the command so a
     * future measured flip is one value, never a rewrite.
     * QUIC stays the default in this build: the protocol
     * has not been measured against HTTP2 on this phone
     * and network yet, and an unmeasured flip could trade
     * one drop class for another. */
    enum class Protocol(val flagValue: String) {
        QUIC("quic"),
        HTTP2("http2")
    }

    val DEFAULT_PROTOCOL = Protocol.QUIC

    /** Quiet tunnel shape, measured target from the dark
     * window where cloudflared carried 2.025 percent of
     * one core. Two edge connections keep one live road
     * when the other drops, while halving the default
     * four connection keepalive and QUIC work. Metrics
     * refresh stretches from the five second default to
     * one minute because no AGT surface reads the metrics
     * endpoint. Autoupdate stays off because the binary
     * is bundled and updates only through a signed AGT
     * build. Log level stays info on purpose: registered
     * connection lines are info lines and the connection
     * tracker truth rides them, so warn would blind the
     * leg. Heartbeat timing stays default on purpose:
     * stretching it would delay dead edge detection and
     * weaken reconnect speed for a small saving. */
    const val HA_CONNECTIONS: Int = 2
    const val METRICS_UPDATE_FREQ: String = "60s"

    /** Go runtime environment for cloudflared. One
     * scheduler thread matches the NovaBase quiet
     * wrappers and stops Go thread churn under PRoot on
     * the small phone. Door traffic is request work on
     * that thread, not parallel batch work. */
    fun tunnelEnvironment(): Map<String, String> = mapOf(
        "GOMAXPROCS" to "1"
    )

    fun prootCommand(
        prootPath: String,
        hostsPath: String,
        resolvPath: String,
        cloudflaredPath: String,
        dnsResolverAddrs: List<String>,
        protocol: Protocol = DEFAULT_PROTOCOL
    ): List<String> {
        val cmd = mutableListOf(
            prootPath,
            "-R", "/",
            "-b", "$hostsPath:/etc/hosts",
            "-b", "$resolvPath:/etc/resolv.conf",
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            cloudflaredPath,
            "tunnel",
            "--ha-connections", HA_CONNECTIONS.toString(),
            "--metrics-update-freq", METRICS_UPDATE_FREQ,
            "--no-autoupdate",
            "run",
            "--protocol", protocol.flagValue
        )
        for (addr in dnsResolverAddrs) {
            cmd += "--dns-resolver-addrs"
            cmd += addr
        }
        return cmd
    }

    /** What one cloudflared output line means for tunnel
     * truth (tunnel foundation build, 2026-12-10). The old
     * reader only ever moved state toward CONNECTED, so a
     * dropped edge read connected forever. Now a
     * disconnect or error line moves state out of
     * CONNECTED the moment it lands. */
    enum class LineMeaning { REGISTERED, DROPPED, TROUBLE, ORIGIN_ERROR, OTHER }

    fun classifyLine(line: String): LineMeaning {
        if (line.contains("Registered tunnel connection")) {
            return LineMeaning.REGISTERED
        }
        val lower = if (line.any { it.isUpperCase() }) {
            line.lowercase()
        } else {
            line
        }
        val localOrigin = lower.contains("127.0.0.1") ||
            lower.contains("localhost") ||
            lower.contains("[::1]")
        val originError = lower.contains("request error") ||
            (lower.contains("dial tcp") && localOrigin) ||
            (lower.contains("connection refused") && localOrigin) ||
            (lower.contains("origin") && (
                lower.contains("error") ||
                    lower.contains("failed") ||
                    lower.contains("refused") ||
                    lower.contains("unable to reach") ||
                    lower.contains("unreachable")
                ))
        return when {
            // A request that reached cloudflared and then found
            // nothing listening on a local origin port proves the
            // edge carried traffic. It says nothing bad about the
            // tunnel itself, so it must never move tunnel state.
            // This check runs before the generic trouble words
            // because live origin lines carry words like error,
            // failed and unable to reach.
            originError ->
                LineMeaning.ORIGIN_ERROR
            lower.contains("disconnected") ||
                lower.contains("connection terminated") ||
                lower.contains("lost connection") ||
                lower.contains("no more connections") ||
                lower.contains("failed to connect") ||
                lower.contains("unable to reach") ->
                LineMeaning.DROPPED
            lower.contains("error") || lower.contains("failed") ->
                LineMeaning.TROUBLE
            else -> LineMeaning.OTHER
        }
    }

    /** Pump process output lines into the handler until the
     * stream ends. A destroyed process closes the stream under a
     * blocked reader, and that close can surface as an
     * InterruptedIOException or another IOException. That is the
     * normal end of a process lifetime, never a reason to kill
     * the app, so every stream failure ends the pump quietly.
     * A handler failure on one line is contained the same way,
     * so a log append or state update that throws cannot kill
     * the reader or lose the lines after it. */
    fun pumpLines(input: InputStream, onLine: (String) -> Unit) {
        com.novainc.agt.linux.BoundedPump.pumpLines(input, onLine = onLine)
    }

    /** How long a fresh cloudflared may live without ever
     * registering before the watcher calls the start hung. */
    const val HUNG_START_LIMIT_MS = 90_000L

    /** True only for a process that is alive, not connected,
     * past the hung start limit, and has never registered a
     * connection in its own lifetime. Once a process has
     * registered even once, this guard never fires for it
     * again, even if state later reads STARTING. A healthy
     * tunnel that registered and then saw origin noise or a
     * brief edge wobble is not a hung start. */
    fun shouldRestartHungStart(
        procAlive: Boolean,
        connected: Boolean,
        everRegistered: Boolean,
        procStartMs: Long,
        nowMs: Long,
        limitMs: Long = HUNG_START_LIMIT_MS
    ): Boolean =
        procAlive && !connected && !everRegistered &&
            procStartMs > 0L && nowMs - procStartMs > limitMs

    /** Restart delay after a cloudflared exit: one second
     * first, doubling to a bounded thirty second cap, so
     * a dropped tunnel is back fast and a hard failure
     * still never thrashes. */
    const val RESTART_FIRST_MS = 1_000L
    const val RESTART_CAP_MS = 30_000L

    fun nextBackoffMs(currentMs: Long): Long =
        (currentMs * 2).coerceIn(RESTART_FIRST_MS, RESTART_CAP_MS)

    /** Failed edge probes in a row that prove the edge is
     * gone and earn a cloudflared restart. */
    const val PROBE_FAILURE_LIMIT = 3

    /** Parse a persisted protocol word. Anything unknown
     * reads as the default, so a damaged setting can never
     * pick a protocol nobody chose. */
    fun protocolFromWord(word: String?): Protocol = when (word?.trim()?.lowercase()) {
        "http2" -> Protocol.HTTP2
        else -> Protocol.QUIC
    }

    /** The connection index a cloudflared line names, when
     * it names one. Registered and dropped lines both carry
     * it in the field shape, and the tracker below keys on
     * it so one connection dropping out of four is counted
     * as exactly that. */
    fun connIndexOf(line: String): Int? =
        Regex("connIndex=(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull()

    /**
     * Live edge connection count for one cloudflared
     * generation. The tunnel is connected while the count
     * stands above zero. One dropped connection out of
     * several is a detail, never a state change, and a
     * generic trouble word changes nothing while traffic
     * still has a road. Only the count reaching zero moves
     * the state back to starting.
     */
    class ConnectionTracker {
        private val lock = Any()
        private val indexed = HashSet<Int>()
        private var anonymous: Int = 0
        private var drops: Long = 0L
        private var firstDropAtMs: Long = 0L
        private var lastReconnectMs: Long = 0L

        data class Verdict(
            val count: Int,
            val connected: Boolean,
            val dropCounted: Boolean,
            val reconnectMs: Long
        )

        fun count(): Int = synchronized(lock) { indexed.size + anonymous }
        fun dropCount(): Long = synchronized(lock) { drops }
        fun lastReconnectMs(): Long = synchronized(lock) { lastReconnectMs }

        fun onLine(
            meaning: LineMeaning,
            line: String,
            nowMs: Long
        ): Verdict {
            synchronized(lock) {
                var dropCounted = false
                var reconnectMs = 0L
                when (meaning) {
                    LineMeaning.REGISTERED -> {
                        val wasZero = indexed.isEmpty() && anonymous == 0
                        val index = connIndexOf(line)
                        if (index != null) {
                            indexed.add(index)
                        } else if (anonymous < MAX_CONNECTIONS) {
                            anonymous++
                        }
                        if (wasZero && firstDropAtMs > 0L) {
                            reconnectMs = (nowMs - firstDropAtMs).coerceAtLeast(0L)
                            lastReconnectMs = reconnectMs
                            firstDropAtMs = 0L
                        }
                    }
                    LineMeaning.DROPPED -> {
                        val lower = line.lowercase()
                        val before = indexed.size + anonymous
                        if (lower.contains("no more connections")) {
                            indexed.clear()
                            anonymous = 0
                        } else {
                            val index = connIndexOf(line)
                            if (index != null) {
                                indexed.remove(index)
                            } else if (anonymous > 0) {
                                anonymous--
                            } else if (indexed.isNotEmpty()) {
                                indexed.remove(indexed.first())
                            }
                        }
                        val after = indexed.size + anonymous
                        if (after < before) {
                            drops++
                            dropCounted = true
                            if (after == 0 && firstDropAtMs == 0L) {
                                firstDropAtMs = nowMs
                            }
                        }
                    }
                    else -> {
                    }
                }
                val total = indexed.size + anonymous
                return Verdict(total, total > 0, dropCounted, reconnectMs)
            }
        }
    }

    const val MAX_CONNECTIONS: Int = 8

    /**
     * Generation identity across start, stop, reader,
     * watcher, exit waiter and retry. Every start takes the
     * next number and every worker captures it. A worker
     * whose number is no longer current writes nothing: no
     * state, no detail, no log line, no restart. A stale
     * generation can therefore never resurrect beside its
     * replacement or overwrite the replacement truth.
     */
    class Generation {
        private val current = java.util.concurrent.atomic.AtomicLong(0L)
        fun next(): Long = current.incrementAndGet()
        fun invalidate(): Long = current.incrementAndGet()
        fun isCurrent(generation: Long): Boolean = current.get() == generation
        fun current(): Long = current.get()
    }

    /**
     * Bounded tunnel log queue. The reader thread only
     * offers a line and moves on, so a slow disk can never
     * stall the reader or back up into cloudflared. When
     * the queue is full the line is dropped and counted,
     * and the count is readable so the loss stays visible.
     */
    class BoundedLogQueue(private val capacity: Int = 256) {
        private val queue = java.util.concurrent.ArrayBlockingQueue<String>(
            capacity.coerceAtLeast(1)
        )
        private val dropped = java.util.concurrent.atomic.AtomicLong(0L)

        fun offer(line: String): Boolean {
            val accepted = queue.offer(line)
            if (!accepted) dropped.incrementAndGet()
            return accepted
        }

        fun take(): String = queue.take()
        fun drainTo(out: MutableCollection<String>, max: Int): Int =
            queue.drainTo(out, max.coerceAtLeast(0))
        fun poll(waitMs: Long): String? =
            queue.poll(waitMs.coerceAtLeast(0L), java.util.concurrent.TimeUnit.MILLISECONDS)
        fun droppedCount(): Long = dropped.get()
        fun size(): Int = queue.size
    }

    /**
     * Whether failed edge probes earn a restart. For QUIC
     * the connection count is the truth and a TCP probe
     * says nothing about a UDP road, so a tunnel with live
     * connections is never destroyed on probe evidence
     * alone. For HTTP2 the TCP probe walks the same road
     * the tunnel uses, so repeated failure counts even
     * while the count still stands. With no live
     * connections either protocol earns a restart once the
     * failures reach the limit.
     */
    fun shouldRestartOnProbe(
        protocol: Protocol,
        connectionCount: Int,
        consecutiveFailures: Int,
        limit: Int = PROBE_FAILURE_LIMIT
    ): Boolean {
        if (consecutiveFailures < limit) return false
        if (connectionCount <= 0) return true
        return protocol == Protocol.HTTP2
    }

    /**
     * Recovery while starting. A live connection count
     * restores connected at once, whatever the probe said,
     * because registered connections are the tunnel truth.
     * A reachable edge with no connections yet means
     * cloudflared is still working and the state stays
     * starting. Repeated probe failure with no connections
     * and a past registration earns a restart through
     * shouldRestartOnProbe.
     */
    fun recoveredWhileStarting(connectionCount: Int): Boolean =
        connectionCount > 0

    /**
     * Per protocol measurement counters: drops seen,
     * reconnects timed, and the total and slowest reconnect
     * wait. Persisted as one plain line per protocol so the
     * choice between QUIC and HTTP2 can one day be made
     * from evidence on this phone and network. Nothing
     * here flips the protocol on its own.
     */
    data class ProtocolStats(
        val drops: Long = 0L,
        val reconnects: Long = 0L,
        val reconnectTotalMs: Long = 0L,
        val reconnectSlowestMs: Long = 0L,
        val lastReconnectMs: Long = 0L
    ) {
        fun withDrop(): ProtocolStats = copy(drops = drops + 1L)
        fun withReconnect(waitMs: Long): ProtocolStats = copy(
            reconnects = reconnects + 1L,
            reconnectTotalMs = reconnectTotalMs + waitMs.coerceAtLeast(0L),
            reconnectSlowestMs = maxOf(reconnectSlowestMs, waitMs.coerceAtLeast(0L)),
            lastReconnectMs = waitMs.coerceAtLeast(0L)
        )
        fun encode(): String =
            listOf(drops, reconnects, reconnectTotalMs, reconnectSlowestMs, lastReconnectMs)
                .joinToString(",")
        companion object {
            fun decode(text: String?): ProtocolStats {
                val parts = text?.split(",")?.map { it.trim().toLongOrNull() ?: 0L }
                    ?: return ProtocolStats()
                fun at(i: Int): Long = parts.getOrElse(i) { 0L }.coerceAtLeast(0L)
                return ProtocolStats(at(0), at(1), at(2), at(3), at(4))
            }
        }
    }
}
