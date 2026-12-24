package com.novainc.agt.legs

import android.content.Context
import com.novainc.agt.core.CadencePolicy
import com.novainc.agt.core.DetailText
import com.novainc.agt.core.TunnelIdentity
import com.novainc.agt.core.ResidualCounters
import com.novainc.agt.linux.BoundedPump
import com.novainc.agt.linux.ProcessGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The tunnel leg: the same Cloudflare Tunnel and hostname the
 * Termux stack used, so the public address keeps working. The
 * cloudflared binary ships as a native library and runs under
 * PRoot with prepared resolver files, the bench proven road
 * described in TunnelPlan. The token arrives from
 * AgtRuntime.tunnelToken, which gates identity through
 * TunnelIdentity: this node own activated token, or the
 * baked shared owner token in the redmi10c flavor only.
 * A fresh Universal node hands this leg an empty token
 * and the leg waits for pairing. It never spawns
 * cloudflared on another phone tunnel identity. The
 * token passes through the environment, never printed.
 *
 * Identity and truth rules for this leg:
 * Every start takes a new generation number. The reader, the
 * watcher, the exit waiter and every retry capture it, and a
 * stale generation writes nothing at all.
 * State follows the live connection count. Connected stands
 * while at least one edge connection is registered. One drop
 * out of several and generic trouble words are detail only.
 * The count reaching zero is what returns state to starting.
 * Exit is event driven. A waiter thread blocks on the process
 * end, so a death in the dark restarts at once instead of
 * waiting out a stretched watcher delay.
 * Ending a process is proven. Destroy, wait, forcible
 * destroy, verify gone, and signal descendants below PRoot
 * that the proc scan can see for this app uid.
 * The probe tells the truth per protocol. QUIC truth is the
 * connection count, with a UDP reachability attempt as a
 * hint only. A healthy QUIC tunnel is never destroyed on a
 * TCP probe alone. HTTP2 walks TCP, so its probe counts.
 * Log writing rides a bounded queue off the reader thread.
 */
class TunnelLeg(
    private val context: Context,
    private val protocolProvider: () -> TunnelPlan.Protocol = {
        TunnelPlan.DEFAULT_PROTOCOL
    },
    private val onDrop: ((TunnelPlan.Protocol) -> Unit)? = null,
    private val onReconnect: ((TunnelPlan.Protocol, Long) -> Unit)? = null,
    // The hostname this node's tunnel answers as, supplied
    // gated by the caller through TunnelIdentity: the node
    // own activated hostname, the shared legacy hostname in
    // the redmi10c owner flavor only, else empty. The safe
    // default is empty, never the shared owner hostname, so
    // a construction site that forgets the provider cannot
    // claim another phone address.
    private val hostnameProvider: () -> String = { "" }
) {
    enum class State {
        OFF, STARTING, CONNECTED, ERROR, NOT_CONFIGURED,
        /** This CPU tunnel build is not in the APK. A plain
         * waiting state, never an error and never retried. */
        NOT_SHIPPED
    }

    private val _state = MutableStateFlow(State.OFF)
    val state: StateFlow<State> = _state

    private val _detail = MutableStateFlow("")
    val detail: StateFlow<String> = _detail

    /** Last measured edge reachability time in milliseconds.
     * Null until a real measurement lands. */
    private val _latencyMs = MutableStateFlow<Long?>(null)
    val latencyMs: StateFlow<Long?> = _latencyMs

    private val _connectionCount = MutableStateFlow(0)
    val connectionCount: StateFlow<Int> = _connectionCount

    private val generation = TunnelPlan.Generation()

    @Volatile
    private var process: Process? = null

    @Volatile
    private var watcher: Job? = null

    @Volatile
    private var stopped: Boolean = true

    @Volatile
    private var restartBackoffMs = TunnelPlan.RESTART_FIRST_MS

    @Volatile
    private var probeFailures = 0

    @Volatile
    private var activeProtocol: TunnelPlan.Protocol = TunnelPlan.DEFAULT_PROTOCOL

    private val recentLines = ArrayDeque<String>()
    private val logQueue = TunnelPlan.BoundedLogQueue(capacity = 256)

    @Volatile
    private var logWriterStarted: Boolean = false

    fun recentOutput(): List<String> =
        synchronized(recentLines) { recentLines.toList() }

    fun droppedLogLines(): Long = logQueue.droppedCount()

    fun currentGeneration(): Long = generation.current()

    /** The live cloudflared pid for CPU counters, or zero
     * when no process stands. */
    fun processPid(): Long {
        val proc = process ?: return 0L
        return if (proc.isAlive) ProcessGuard.pidOf(proc) else 0L
    }

    /** Queue one tunnel log line. The reader never touches
     * the disk, so a slow write can never stall it. */
    private fun appendTunnelLog(line: String) {
        ResidualCounters.record(
            "tunnel.log", bytes = line.length.toLong() + 1L
        )
        ensureLogWriter()
        logQueue.offer(line)
    }

    private fun ensureLogWriter() {
        synchronized(this) {
            if (logWriterStarted) return
            logWriterStarted = true
        }
        BoundedPump.guardedThread("agt-tunnel-log") {
            while (true) {
                val first = try {
                    logQueue.take()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                val batch = mutableListOf(first)
                logQueue.drainTo(batch, 63)
                writeTunnelLogLines(batch)
            }
        }
    }

    private var tunnelLogBytes: Long = -1L
    private var tunnelLogBatches: Int = 0

    private fun writeTunnelLogLines(lines: List<String>) {
        try {
            val file = File(tunnelDir, "tunnel.log")
            tunnelLogBatches += 1
            if (tunnelLogBytes < 0L || tunnelLogBatches >= 64) {
                tunnelLogBatches = 0
                tunnelLogBytes =
                    if (file.isFile) file.length() else 0L
            }
            if (tunnelLogBytes > 256_000L) {
                val old = File(tunnelDir, "tunnel.log.1")
                old.delete()
                file.renameTo(old)
                tunnelLogBytes = 0L
            }
            val stamp = java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", java.util.Locale.US
            ).format(java.util.Date())
            val text = buildString {
                for (line in lines) {
                    append(stamp).append(' ')
                        .append(line).append('\n')
                }
            }
            file.appendText(text)
            tunnelLogBytes += text.toByteArray(
                Charsets.UTF_8
            ).size.toLong()
        } catch (e: Exception) {
            tunnelLogBytes = -1L
        }
    }

    private fun screenOn(): Boolean = try {
        val pm = context.getSystemService(Context.POWER_SERVICE)
            as android.os.PowerManager
        pm.isInteractive
    } catch (e: Exception) {
        true
    }

    fun binary(): File = File(context.applicationInfo.nativeLibraryDir, "libcloudflared.so")

    fun prootBinary(): File = File(context.applicationInfo.nativeLibraryDir, "libproot.so")

    /** Where the prepared resolver files live, and PRoot's scratch
     * dir. Both are created on access and never deleted: a missing
     * PROOT_TMP_DIR was one of the console errors in the field. */
    private val tunnelDir: File by lazy {
        File(context.filesDir, "tunnel").apply { mkdirs() }
    }

    private val prootTmpDir: File
        get() = File(context.filesDir, "proot-tmp").apply { mkdirs() }

    /** The active network's DNS servers as Android sees them. */
    private fun networkDnsServers(): List<InetAddress> {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            val props = cm.getLinkProperties(cm.activeNetwork)
            props?.dnsServers ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Resolver addresses for cloudflared's SRV stage, as
     * --dns-resolver-addrs values: the active network's DNS
     * servers, then 1.1.1.1 and 8.8.8.8. Never empty. */
    private fun dnsResolverAddrs(): List<String> {
        val addrs = LinkedHashSet<String>()
        for (addr in networkDnsServers()) {
            val host = addr.hostAddress ?: continue
            addrs.add(if (host.contains(':')) "[$host]:53" else "$host:53")
        }
        addrs.add("1.1.1.1:53")
        addrs.add("8.8.8.8:53")
        return addrs.toList()
    }

    /** IPv4 addresses for a hostname, resolved through Android
     * netd (the resolver that actually works on the phone). */
    private fun resolveIpv4(host: String): List<String> {
        return try {
            InetAddress.getAllByName(host)
                .mapNotNull { it.hostAddress }
                .filter { !it.contains(':') }
                .distinct()
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Write the hosts and resolv.conf files cloudflared will see
     * inside PRoot, and return them. Fresh resolution wins; when
     * resolution fails, the last good hosts set is reused; when
     * there is none, the built-in seed pins are used, so the tunnel
     * always starts with a complete hosts file. */
    private fun prepareResolverFiles(): Pair<File, File> {
        val dir = tunnelDir
        val hostsFile = File(dir, "hosts")
        val resolvFile = File(dir, "resolv.conf")
        val lastGood = File(dir, "hosts.last-good")
        val r1 = resolveIpv4(TunnelPlan.REGION1)
        val r2 = resolveIpv4(TunnelPlan.REGION2)
        when {
            r1.isNotEmpty() && r2.isNotEmpty() -> {
                val content = TunnelPlan.hostsContent(r1, r2)
                hostsFile.writeText(content)
                try { lastGood.writeText(content) } catch (e: Exception) { }
            }
            lastGood.exists() -> {
                try { hostsFile.writeText(lastGood.readText()) } catch (e: Exception) { }
            }
            else -> hostsFile.writeText(
                TunnelPlan.hostsContent(TunnelPlan.SEED_REGION1, TunnelPlan.SEED_REGION2)
            )
        }
        val dnsIps = networkDnsServers().mapNotNull { it.hostAddress }
        resolvFile.writeText(TunnelPlan.resolvContent(dnsIps))
        return hostsFile to resolvFile
    }


    fun start(scope: CoroutineScope, token: String) {
        val gen = generation.next()
        stopped = false
        watcher?.cancel()
        watcher = null
        val old = process
        process = null
        if (old != null) destroyProven(old)
        if (!generation.isCurrent(gen)) return
        if (token.isBlank()) {
            // No tunnel of this node own yet. No cloudflared
            // spawn and no retry loop: pairing and activation
            // restart this leg with the node own token the
            // moment one is issued. The baked shared token
            // is never substituted here, TunnelIdentity
            // already refused it for this flavor.
            _state.value = State.NOT_CONFIGURED
            _detail.value = TunnelIdentity.WAITING_DETAIL
            _connectionCount.value = 0
            return
        }
        val bin = binary()
        val prootBin = prootBinary()
        // Fresh install proof, not a bare exists() check: the
        // binaries must be present, executable and really
        // this phone CPU ELF, and the architecture must be
        // one the
        // build carries. A failure here used to be terminal
        // (state ERROR, nothing ever re-asked), so a fresh
        // install whose native extraction had not landed, or an
        // update that repaired the install, stayed dead until a
        // human restarted the leg. Now the exact verdict is
        // reported and the start retries on the same backoff a
        // cloudflared exit earns.
        val proof = NativeProvisioning.assessNativeLibraryDir(
            File(context.applicationInfo.nativeLibraryDir),
            android.os.Build.SUPPORTED_ABIS?.toList() ?: emptyList(),
            NativeProvisioning.TUNNEL_BINARIES
        )
        if (!NativeProvisioning.allOk(proof)) {
            if (proof.any {
                    it.problem ==
                        NativeProvisioning.Problem.NOT_SHIPPED_FOR_ARCH ||
                        it.problem ==
                        NativeProvisioning.Problem.UNSUPPORTED_ABI
                }
            ) {
                // This phone CPU tunnel build is not in the
                // APK yet. Retrying cannot change that, so
                // the leg waits in plain words and burns no
                // battery. Not shipped is a waiting state,
                // never Error. Core shell and fleet pairing
                // are unaffected. An update carrying this CPU
                // native build starts the tunnel on its own.
                _state.value = State.NOT_SHIPPED
                _detail.value = NativeProvisioning.summary(proof)
                appendTunnelLog(_detail.value)
                return
            }
            _state.value = State.ERROR
            _detail.value = DetailText.cap(
                NativeProvisioning.summary(proof)
                    .removeSuffix(".") + "; retrying."
            )
            appendTunnelLog(_detail.value)
            val waitMs = restartBackoffMs
            restartBackoffMs = TunnelPlan.nextBackoffMs(restartBackoffMs)
            scope.launch {
                delay(waitMs)
                if (generation.isCurrent(gen) && !stopped) start(scope, token)
            }
            return
        }
        val protocol = try {
            protocolProvider()
        } catch (e: Exception) {
            TunnelPlan.DEFAULT_PROTOCOL
        }
        activeProtocol = protocol
        _connectionCount.value = 0
        probeFailures = 0
        _state.value = State.STARTING
        _detail.value = startingDetail()
        scope.launch(Dispatchers.IO) {
            launchGeneration(scope, token, gen, protocol, bin, prootBin)
        }
    }

    private fun launchGeneration(
        scope: CoroutineScope,
        token: String,
        gen: Long,
        protocol: TunnelPlan.Protocol,
        bin: File,
        prootBin: File
    ) {
        try {
            val (hostsFile, resolvFile) = prepareResolverFiles()
            if (!generation.isCurrent(gen) || stopped) return
            val cmd = TunnelPlan.prootCommand(
                prootBin.absolutePath,
                hostsFile.absolutePath,
                resolvFile.absolutePath,
                bin.absolutePath,
                dnsResolverAddrs(),
                protocol
            )
            val pb = ProcessBuilder(cmd)
            pb.environment()["TUNNEL_TOKEN"] = token
            pb.environment().putAll(TunnelPlan.tunnelEnvironment())
            pb.environment()["PROOT_TMP_DIR"] = prootTmpDir.absolutePath
            pb.environment()["HOME"] = tunnelDir.absolutePath
            pb.redirectErrorStream(true)
            val proc = pb.start()
            if (!generation.isCurrent(gen) || stopped) {
                destroyProven(proc)
                return
            }
            process = proc
            val procStartMs = System.currentTimeMillis()
            val tracker = TunnelPlan.ConnectionTracker()
            val everRegistered = AtomicBoolean(false)
            val exitHandled = AtomicBoolean(false)

            BoundedPump.guardedThread("agt-tunnel-reader") {
                TunnelPlan.pumpLines(proc.inputStream) { line ->
                    if (!generation.isCurrent(gen)) return@pumpLines
                    synchronized(recentLines) {
                        recentLines.addLast(line)
                        while (recentLines.size > 40) recentLines.removeFirst()
                    }
                    appendTunnelLog(line)
                    val meaning = TunnelPlan.classifyLine(line)
                    val verdict = tracker.onLine(
                        meaning, line, System.currentTimeMillis()
                    )
                    if (!generation.isCurrent(gen)) return@pumpLines
                    _connectionCount.value = verdict.count
                    when (meaning) {
                        TunnelPlan.LineMeaning.REGISTERED -> {
                            everRegistered.set(true)
                            restartBackoffMs = TunnelPlan.RESTART_FIRST_MS
                            probeFailures = 0
                            _state.value = State.CONNECTED
                            _detail.value = connectedDetail()
                            if (verdict.reconnectMs > 0L) {
                                try {
                                    onReconnect?.invoke(protocol, verdict.reconnectMs)
                                } catch (e: Exception) {
                                }
                            }
                        }
                        TunnelPlan.LineMeaning.DROPPED -> {
                            if (verdict.dropCounted) {
                                try {
                                    onDrop?.invoke(protocol)
                                } catch (e: Exception) {
                                }
                            }
                            if (verdict.connected) {
                                // One road closed, others still
                                // carry traffic. State stands.
                                _state.value = State.CONNECTED
                                _detail.value =
                                    "One tunnel connection dropped, " +
                                        "${verdict.count} still connected"
                            } else {
                                _state.value = State.STARTING
                                _detail.value = line.take(200)
                            }
                        }
                        TunnelPlan.LineMeaning.TROUBLE -> {
                            if (verdict.connected) {
                                // Generic trouble words never
                                // wedge a working tunnel. The
                                // line is in the log and the
                                // recent lines; state and
                                // detail keep telling the
                                // connected truth.
                            } else {
                                _state.value = State.STARTING
                                _detail.value = line.take(200)
                            }
                        }
                        TunnelPlan.LineMeaning.ORIGIN_ERROR -> {
                            // A local origin with nothing
                            // listening proves the edge carried
                            // traffic. State stays untouched.
                        }
                        TunnelPlan.LineMeaning.OTHER -> {
                        }
                    }
                }
            }

            // Event driven exit waiting. This thread blocks
            // on the process end, so death is noticed the
            // moment it happens even with the screen dark
            // and watcher delays stretched by the system.
            BoundedPump.guardedThread("agt-tunnel-exit") {
                try {
                    proc.waitFor()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (e: Exception) {
                }
                onProcessExit(scope, token, gen, proc, exitHandled)
            }

            watcher = scope.launch {
                while (isActive && generation.isCurrent(gen) && !stopped) {
                    val probeMs = CadencePolicy.tunnelProbeMs(screenOn())
                    val waitMs = if (!everRegistered.get()) {
                        val untilHung = procStartMs +
                            TunnelPlan.HUNG_START_LIMIT_MS + 1L -
                            System.currentTimeMillis()
                        minOf(probeMs, untilHung.coerceAtLeast(250L))
                    } else {
                        probeMs
                    }
                    delay(waitMs)
                    if (!isActive || !generation.isCurrent(gen) || stopped) break
                    if (!proc.isAlive) {
                        onProcessExit(scope, token, gen, proc, exitHandled)
                        break
                    }
                    if (TunnelPlan.shouldRestartHungStart(
                            procAlive = proc.isAlive,
                            connected = _state.value == State.CONNECTED,
                            everRegistered = everRegistered.get(),
                            procStartMs = procStartMs,
                            nowMs = System.currentTimeMillis()
                        )
                    ) {
                        _detail.value =
                            "cloudflared alive but never connected in 90s; restarting it"
                        appendTunnelLog(_detail.value)
                        destroyProven(proc)
                        continue
                    }
                    // The probe runs while starting as well
                    // as while connected. Recovery is read
                    // from the connection count first, so a
                    // tunnel that registered again while the
                    // state read starting returns to
                    // connected without waiting for a fresh
                    // line.
                    if (TunnelPlan.recoveredWhileStarting(tracker.count()) &&
                        _state.value == State.STARTING
                    ) {
                        _state.value = State.CONNECTED
                        _detail.value = connectedDetail()
                        probeFailures = 0
                    }
                    val probe = ResidualCounters.timed("tunnel.probe") {
                        probeEdge(protocol)
                    }
                    if (!generation.isCurrent(gen) || stopped) break
                    if (probe.reachable) {
                        probe.latencyMs?.let { _latencyMs.value = it }
                        probeFailures = 0
                        if (TunnelPlan.recoveredWhileStarting(tracker.count())) {
                            _state.value = State.CONNECTED
                        }
                    } else if (probe.conclusive) {
                        probeFailures += 1
                        if (TunnelPlan.shouldRestartOnProbe(
                                protocol, tracker.count(), probeFailures
                            )
                        ) {
                            probeFailures = 0
                            _state.value = State.STARTING
                            _detail.value =
                                "edge probe failed " +
                                    "${TunnelPlan.PROBE_FAILURE_LIMIT} times; " +
                                    "restarting cloudflared"
                            appendTunnelLog(_detail.value)
                            destroyProven(proc)
                            continue
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (!generation.isCurrent(gen) || stopped) return
            _state.value = State.ERROR
            _detail.value = e.message ?: "tunnel failed to start"
            val waitMs = restartBackoffMs
            restartBackoffMs = TunnelPlan.nextBackoffMs(restartBackoffMs)
            scope.launch {
                delay(waitMs)
                if (generation.isCurrent(gen) && !stopped) start(scope, token)
            }
        }
    }

    /** One exit, handled once per generation, whichever
     * road notices first. The restart is scheduled on the
     * doubling backoff and rechecks generation and stopped
     * before it fires, so a deliberate stop or a newer
     * start always wins over a pending restart. */
    private fun onProcessExit(
        scope: CoroutineScope,
        token: String,
        gen: Long,
        proc: Process,
        exitHandled: AtomicBoolean
    ) {
        if (!exitHandled.compareAndSet(false, true)) return
        if (!generation.isCurrent(gen) || stopped) return
        if (process === proc) process = null
        _connectionCount.value = 0
        _state.value = State.ERROR
        val code = try {
            proc.exitValue()
        } catch (e: Exception) {
            -1
        }
        val lastLine = synchronized(recentLines) { recentLines.lastOrNull() } ?: ""
        _detail.value = "cloudflared exited (code $code); restarting" +
            if (lastLine.isNotEmpty()) ". Last output: ${lastLine.take(140)}" else ""
        appendTunnelLog(_detail.value)
        val waitMs = restartBackoffMs
        restartBackoffMs = TunnelPlan.nextBackoffMs(restartBackoffMs)
        scope.launch {
            delay(waitMs)
            if (generation.isCurrent(gen) && !stopped) start(scope, token)
        }
    }

    private data class ProbeResult(
        val reachable: Boolean,
        val conclusive: Boolean,
        val latencyMs: Long?
    )

    /**
     * Edge reachability, truthful per protocol. HTTP2 walks
     * TCP, so a TCP connect to the edge port is a real
     * measurement and a real failure. QUIC walks UDP, so
     * the attempt sends a QUIC long header packet with a
     * reserved version, which a QUIC server answers with a
     * version negotiation packet. An answer proves the UDP
     * road and times it. Silence proves nothing, because a
     * server may simply drop the packet, so silence is
     * reported as inconclusive and never counts toward a
     * restart. The connection count remains the QUIC truth.
     */
    private fun probeEdge(protocol: TunnelPlan.Protocol): ProbeResult {
        return when (protocol) {
            TunnelPlan.Protocol.HTTP2 -> try {
                val t0 = System.currentTimeMillis()
                java.net.Socket().use { s ->
                    s.connect(
                        InetSocketAddress(TunnelPlan.REGION1, 7844), 3_000
                    )
                }
                ProbeResult(true, true, System.currentTimeMillis() - t0)
            } catch (e: Exception) {
                ProbeResult(false, true, null)
            }
            TunnelPlan.Protocol.QUIC -> try {
                val address = InetAddress.getByName(TunnelPlan.REGION1)
                DatagramSocket().use { socket ->
                    socket.soTimeout = 1_200
                    socket.connect(address, 7844)
                    val packet = quicVersionProbePacket()
                    val t0 = System.currentTimeMillis()
                    socket.send(
                        DatagramPacket(packet, packet.size, address, 7844)
                    )
                    val buffer = ByteArray(2_048)
                    val reply = DatagramPacket(buffer, buffer.size)
                    socket.receive(reply)
                    ProbeResult(
                        true, true, System.currentTimeMillis() - t0
                    )
                }
            } catch (e: Exception) {
                // Silence or a local failure is inconclusive
                // for UDP. It never counts as a failed probe.
                ProbeResult(false, false, null)
            }
        }
    }

    /** A QUIC long header packet carrying a reserved
     * version. A QUIC server that receives it answers with
     * version negotiation, which is exactly the reachability
     * proof needed and nothing more. */
    private fun quicVersionProbePacket(): ByteArray {
        val packet = ByteArray(64)
        packet[0] = 0xC0.toByte()
        // Reserved version pattern from the QUIC spec.
        packet[1] = 0x0A
        packet[2] = 0x0A
        packet[3] = 0x0A
        packet[4] = 0x0A
        packet[5] = 8
        val random = java.security.SecureRandom()
        val dcid = ByteArray(8)
        random.nextBytes(dcid)
        System.arraycopy(dcid, 0, packet, 6, 8)
        packet[14] = 0
        return packet
    }

    /** End a tunnel process and prove it, descendants
     * below PRoot included as far as the proc scan and the
     * platform kill call allow for this app uid. */
    private fun destroyProven(proc: Process) {
        try {
            ProcessGuard.destroyWithProof(proc) { pid ->
                try {
                    android.system.Os.kill(pid.toInt(), 9)
                } catch (e: Exception) {
                }
            }
        } catch (e: Exception) {
        }
    }

    private fun startingDetail(): String {
        val hostname = hostnameProvider()
        return if (hostname.isBlank()) {
            "Starting tunnel"
        } else {
            "Starting tunnel to $hostname"
        }
    }

    private fun connectedDetail(): String {
        val hostname = hostnameProvider()
        return if (hostname.isBlank()) {
            "Connected"
        } else {
            "Connected as $hostname"
        }
    }

    fun stop() {
        stopped = true
        generation.invalidate()
        watcher?.cancel()
        watcher = null
        val old = process
        process = null
        if (old != null) destroyProven(old)
        _connectionCount.value = 0
        if (_state.value != State.NOT_CONFIGURED &&
            _state.value != State.NOT_SHIPPED
        ) {
            _state.value = State.OFF
            _detail.value = ""
        }
    }
}
