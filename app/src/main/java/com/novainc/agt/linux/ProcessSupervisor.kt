package com.novainc.agt.linux

import android.content.Context
import com.novainc.agt.agent.AgentOwnership
import com.novainc.agt.core.AgentQuotas
import com.novainc.agt.core.AgtStore
import com.novainc.agt.core.Deployment
import com.novainc.agt.core.ProcessRecord
import com.novainc.agt.deploy.DeploymentEngine
import com.novainc.agt.deploy.EnvProfiles
import com.novainc.agt.vault.SecretRedactor
import com.novainc.agt.vault.VaultNames
import com.novainc.agt.vault.VaultStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The deployment supervisor: starts, stops, restarts and watches every
 * deployment. A deployment is a supervised native process with its
 * own work directory and log file. On service start it restores every
 * deployment that was running, so the host comes back by itself.
 *
 * Status honesty: the stored status is DERIVED from what the process
 * actually did, never asserted at spawn time. A fresh process is
 * "starting"; it earns "running" only by staying alive past
 * EARNED_RUNNING_MS under the watcher's eye; a process that keeps
 * dying fast (CRASH_LOOP_FAST_EXITS consecutive exits, each alive less
 * than FAST_EXIT_MS) is "crash-looping". Every surface reads the same
 * stored status (the deployment screens, the sync upsert to Supabase,
 * the domain reconciler downstream of it), so a crash-looping
 * deployment can no longer read as running anywhere.
 */
class ProcessSupervisor(
    private val context: Context,
    private val store: AgtStore,
    private val linux: NativeLinux,
    private val vault: VaultStore? = null
) {
    private val scope = CoroutineScope(Dispatchers.Default + Job())
    private val running = ConcurrentHashMap<String, Process>()
    private val watchers = ConcurrentHashMap<String, Job>()

    /** Fired on watcher-observed events only (a deployment died, a
     * deployment came back after a crash restart). Manual start and stop
     * from the UI or a job do not fire this: the owner caused those.
     * Wired by AgtRuntime to the phone's alert notifications. */
    var onEvent: ((title: String, text: String) -> Unit)? = null

    /**
     * The admitted agent ids, consulted by restoreAll only when
     * set (remediation P0.7): a deployment whose owner is a
     * non-empty agent id that is no longer admitted is not
     * restored. Null (the default) preserves the historical
     * behaviour of restoring everything not deliberately stopped,
     * so existing call sites and tests are unaffected until the
     * runtime wires a provider.
     */
    var admittedAgentIds: (() -> Set<String>)? = null

    /** Screen and charging truth for the restore budget,
     * wired by the runtime. Defaults preserve the old
     * restore everything behaviour until wired. */
    var screenOnProvider: () -> Boolean = { true }
    var chargingProvider: () -> Boolean = { false }

    /** Heavy deployments whose restore waits for screen
     * light or charging. Held by id, restored by
     * restoreDeferred when the budget allows. */
    private val deferredRestoreIds =
        java.util.Collections.synchronizedSet(HashSet<String>())

    fun deferredRestoreCount(): Int = deferredRestoreIds.size

    /** What one deployment's process actually did, kept by the
     * supervisor (in memory; an app restart starts the account fresh
     * and every status is re-earned). countedStart is the startedAt of
     * the process instance whose exit has already been accounted, so a
     * battery-guard hold re-entering the exit branch cannot count the
     * same death twice. */
    private class DepHealth {
        var fastExits: Int = 0
        var countedStart: Long = 0L
        var promotedStart: Long = 0L
        var awaitingRecovery: Boolean = false
        // Restart backoff lives here, across watcher
        // recreations. It used to live in the watcher
        // coroutine and reset at every spawn, so a crash
        // loop restarted at full pace forever.
        var backoffMs: Long = RESTART_FIRST_MS
    }

    private val health = ConcurrentHashMap<String, DepHealth>()

    companion object {
        /** A process earns "running" by staying alive this long. */
        const val EARNED_RUNNING_MS = 15_000L

        /** An exit after less than this alive counts as a fast exit. */
        const val FAST_EXIT_MS = 15_000L

        /** Consecutive fast exits that make a deployment crash-looping. */
        const val CRASH_LOOP_FAST_EXITS = 3

        const val RESTART_FIRST_MS = 1_000L
        const val RESTART_CAP_MS = 30_000L

        /** A run this long earns a backoff reset. Spawn
         * alone earns nothing. */
        const val STABLE_RUN_MS = 60_000L

        fun nextBackoffMs(currentMs: Long): Long =
            (currentMs * 2).coerceIn(RESTART_FIRST_MS, RESTART_CAP_MS)

        fun shouldResetBackoff(livedMs: Long): Boolean =
            livedMs >= STABLE_RUN_MS

        /** Heavy means a browser or desktop class load:
         * the deployments whose resurrection in the dark
         * can eat the whole screen off CPU budget alone.
         * Read from name, kind and command, the same words
         * the RAM reliever classifies browsers by. */
        fun isHeavy(deployment: Deployment): Boolean {
            val text = (deployment.name + " " + deployment.kind + " " +
                deployment.command).lowercase()
            return text.contains("chrom") || text.contains("browser") ||
                text.contains("playwright") || text.contains("puppeteer") ||
                text.contains("selenium") || text.contains("xfce") ||
                text.contains("electron")
        }

        /** The restore budget decision. Light deployments
         * restore always. Heavy deployments restore with
         * the screen lit or the phone charging, and wait
         * in the dark on battery. */
        fun shouldDeferRestore(
            deployment: Deployment,
            screenOn: Boolean,
            charging: Boolean
        ): Boolean = isHeavy(deployment) && !screenOn && !charging

        /**
         * The process identity check run before any signal
         * (remediation P0.6): the live process may be signalled
         * only when it is the recorded instance, same pid and a
         * recorded start time. A missing record, or a pid that was
         * never determined (0 on either side), falls back to the
         * historical behaviour because there is nothing to verify
         * against; a positive pid mismatch means the recorded pid
         * was reused or the record is stale, and the process must
         * never be signalled.
         */
        fun identityVerified(record: ProcessRecord?, actualPid: Long): Boolean {
            if (record == null) return true
            if (record.pid == 0L || actualPid == 0L) return true
            if (record.startedAt <= 0L) return false
            return record.pid == actualPid
        }
    }

    /** The status a deployment has right now by the supervisor's own
     * account: crash-looping once the fast-exit count reaches the
     * threshold, otherwise starting (running is only ever written by
     * the watcher's promotion, never here). */
    private fun derivedStatus(deploymentId: String): String {
        val h = health[deploymentId]
        return if ((h?.fastExits ?: 0) >= CRASH_LOOP_FAST_EXITS) {
            "crash-looping"
        } else {
            "starting"
        }
    }

    /** Write one status to both stores, so the process record and the
     * deployment row can never disagree. */
    private fun setStatuses(deploymentId: String, status: String) {
        updateProcessStatus(deploymentId, status)
        setDeploymentStatus(deploymentId, status)
    }

    /** Start a deployment (or restart it if it is already running). */
    @Synchronized
    fun start(deployment: Deployment): ProcessRecord {
        stop(deployment.id)
        val logFile = store.logFileFor(deployment.id)
        val hostDir = store.deploymentDir(deployment.id)
        // Native process: the deployment's own directory is its
        // working directory and (unless its env overrides it) its
        // HOME. In the guest era the same directory was bind
        // mounted into the rootfs at the deployment's workdir;
        // natively no mount is needed for the files to be exactly
        // where the process works.
        // Vault injection (per-agent Vault rule 3): the secrets
        // this deployment declares, by name only on its record,
        // are read out of the OWNING agent's vault and merged
        // into the process environment under their env var names.
        // They never touch the command line, so a process listing
        // shows nothing, and a deployment whose owner has no such
        // secret simply starts without it, with the miss noted in
        // its log by name only.
        // Environment profiles (item 8): the record env is the
        // base and the active profile's values go on top, the
        // same precedence discipline the vault merge below
        // already follows (base first, the more specific layer
        // overriding). EnvProfiles.effectiveEnv is the one place
        // that merge is defined. The vault secrets then merge
        // over the result, last and winning, exactly as they win
        // over the record env today: profiles compose with the
        // vault, they never bypass it.
        val effectiveEnv = EnvProfiles.effectiveEnv(deployment).toMutableMap()
        val v = vault
        if (v != null) {
            val owner = DeploymentEngine.storedOwner(deployment)
            if (owner.isNotEmpty()) {
                for (name in DeploymentEngine.storedSecrets(deployment)) {
                    val value = v.get(owner, name)
                    if (value != null) {
                        effectiveEnv[VaultNames.envVarName(name)] = value
                    } else {
                        appendLog(
                            deployment.id,
                            "[agt] secret $name is not in the owner's vault, not injected\n"
                        )
                    }
                }
            }
        }

        // The deployment's owner decides the process environment
        // namespace (per-agent workspace HOME and TMPDIR, P0.2) and
        // is recorded on the process record (P0.7).
        val owner = DeploymentEngine.storedOwner(deployment)
        val proc = linux.startBackground(
            deployment.command, hostDir, effectiveEnv, logFile,
            // Owner ruling: the saved log is complete for its
            // verified owner, own secret included. Shared reads
            // redact on the way out through readLog and the data
            // environment, peer log roads refuse outright.
            redact = null,
            ownerAgentId = owner.ifEmpty { null }
        )
        val spawnedPid = pidOf(proc)
        val record = ProcessRecord(
            id = deployment.id,
            deploymentId = deployment.id,
            name = deployment.name,
            command = deployment.command,
            pid = spawnedPid,
            startTicks = startTicksOf(spawnedPid),
            startedAt = System.currentTimeMillis(),
            restarts = 0,
            owner = owner,
            // Spawned is not running: the record carries the derived
            // status (starting, or crash-looping when the fast-exit
            // count says this deployment is in a loop) until the
            // watcher promotes it on earned uptime.
            status = derivedStatus(deployment.id),
            logPath = logFile.absolutePath
        )
        running[deployment.id] = proc
        upsertProcess(record)
        setDeploymentStatus(deployment.id, record.status)
        watch(deployment)
        return record
    }

    @Synchronized
    fun stop(deploymentId: String) {
        watchers.remove(deploymentId)?.cancel()
        val live = running[deploymentId]
        if (live != null) {
            // Re-verify the recorded process identity (pid plus
            // recorded start) before signalling (P0.6): a mismatch
            // means the pid was reused or the record is stale, and
            // that process is not ours to kill. The handle is
            // dropped without a signal in that case.
            val record = store.loadProcesses()
                .firstOrNull { it.deploymentId == deploymentId }
            if (!identityVerified(record, pidOf(live))) {
                running.remove(deploymentId)
                appendLog(
                    deploymentId,
                    "[agt] stop refused: recorded process identity does not match the live process\n"
                )
                return
            }
        }
        running.remove(deploymentId)?.let { proc ->
            try {
                proc.destroy()
                if (!proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
            } catch (e: Exception) {
            }
        }
        updateProcessStatus(deploymentId, "stopped")
        setDeploymentStatus(deploymentId, "stopped")
        // A deliberate stop ends any pending recovery: if the owner
        // starts it again later and it earns running, that is a fresh
        // start, not a comeback the watcher should announce.
        health[deploymentId]?.awaitingRecovery = false
    }

    @Synchronized
    fun restart(deployment: Deployment): ProcessRecord {
        val old = store.loadProcesses().firstOrNull { it.deploymentId == deployment.id }
        val record = start(deployment)
        if (old != null) {
            upsertProcess(record.copy(restarts = old.restarts + 1))
        }
        return record
    }

    /** The recorded owner of a deployment id: the deployment row
     * first, then the process record, else the phone owner. */
    fun ownerFor(deploymentId: String): String {
        val deployment = store.loadDeployments().firstOrNull { it.id == deploymentId }
        if (deployment != null) return DeploymentEngine.storedOwner(deployment)
        val record = store.loadProcesses().firstOrNull { it.deploymentId == deploymentId }
        if (record != null) return AgentOwnership.ownerOf(record)
        return ""
    }

    /**
     * Owner-checked stop for agent-facing callers (remediation
     * P0.5): refuses, returning false and sending no signal, when
     * the caller may not access the deployment's owner. The plain
     * stop(id) above remains for the phone owner's local UI, where
     * holding the phone is the authority.
     */
    @Synchronized
    fun stop(deploymentId: String, callerAgentId: String?, callerRole: String?): Boolean {
        if (!AgentOwnership.canAccess(callerAgentId, callerRole, ownerFor(deploymentId))) {
            return false
        }
        stop(deploymentId)
        return true
    }

    /**
     * Owner-checked restart for agent-facing callers: returns null
     * and starts nothing when the caller may not access the
     * deployment's owner.
     */
    @Synchronized
    fun restart(
        deployment: Deployment, callerAgentId: String?, callerRole: String?
    ): ProcessRecord? {
        if (!AgentOwnership.canAccess(callerAgentId, callerRole, deployment)) {
            return null
        }
        return restart(deployment)
    }

    fun isRunning(deploymentId: String): Boolean =
        running[deploymentId]?.isAlive == true

    /** True while a watcher coroutine stands for this
     * deployment. The desired state reconciler reads it
     * to tell a watcher owned restart from a death no
     * watcher will ever see. */
    fun watcherActive(deploymentId: String): Boolean =
        watchers[deploymentId]?.isActive == true

    fun watcherCount(): Int = watchers.values.count { it.isActive }

    fun fastExitsOf(deploymentId: String): Int =
        health[deploymentId]?.fastExits ?: 0

    fun batteryGuardHoldsNow(): Boolean = batteryGuardHolds()

    /** Kernel start identity for a pid, field 22 of the proc
     * stat file. Zero when the process is gone or the read
     * fails. The RAM reliever compares this against the
     * value recorded at spawn before shedding anything. */
    fun startTicksOf(pid: Long): Long {
        if (pid <= 0) return 0L
        return try {
            val text = java.io.File("/proc/$pid/stat").readText()
            val afterName = text.substringAfterLast(')')
            val fields = afterName.trim().split(Regex("\\s+"))
            // Field 3 is the first token after the name, so
            // field 22 sits at index 19 of this list.
            fields.getOrNull(19)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        }
    }

    /** The host pid of a child process. The Android SDK does not expose
     * Process.pid(), so read it from the runtime implementation
     * reflectively; 0 when it cannot be determined. */
    private fun pidOf(proc: Process): Long {
        return try {
            val field = proc.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            (field.get(proc) as Number).toLong()
        } catch (e: Exception) {
            try {
                val method = proc.javaClass.getMethod("pid")
                (method.invoke(proc) as Number).toLong()
            } catch (e2: Exception) {
                0L
            }
        }
    }

    /** The status to SHOW for a deployment, derived live at read
     * time from what the supervisor knows right now: the stored
     * status is the watcher's account, but the watcher ticks on a
     * delay the OS can stretch (the field case, 2026-11-16: the
     * list read STARTING at 2:30 of uptime while the detail read
     * RUNNING a minute later, because the promotion write landed
     * between the two reads). Every surface that displays or
     * publishes a status goes through here (both deployment
     * screens, the sync upsert, the telemetry running count), so
     * they can never disagree with each other again: a live
     * process past the earned-running threshold reads running the
     * moment it is true, not the moment a delayed write lands. */
    fun displayStatus(deployment: Deployment): String {
        if (deployment.status == "stopped") return "stopped"
        val h = health[deployment.id]
        if ((h?.fastExits ?: 0) >= CRASH_LOOP_FAST_EXITS) return "crash-looping"
        val proc = running[deployment.id]
        if (proc?.isAlive == true) {
            val rec = store.loadProcesses()
                .firstOrNull { it.deploymentId == deployment.id }
            val startedAt = rec?.startedAt ?: 0L
            return if (startedAt != 0L &&
                System.currentTimeMillis() - startedAt >= EARNED_RUNNING_MS
            ) {
                "running"
            } else {
                "starting"
            }
        }
        return deployment.status
    }

    /** Health: the process is alive, and its port answers when it has one. */
    fun healthy(deployment: Deployment): Boolean {
        if (!isRunning(deployment.id)) return false
        if (deployment.port <= 0) return true
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", deployment.port), 1500)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun watch(deployment: Deployment) {
        watchers[deployment.id]?.cancel()
        watchers[deployment.id] = scope.launch {
            while (isActive) {
                delay(5000)
                val proc = running[deployment.id] ?: break
                if (proc.isAlive) {
                    // Earned, not assumed: a process instance that
                    // stays alive past the threshold promotes its
                    // deployment to running, clears the fast-exit
                    // account, and is the only moment a "back up"
                    // event may fire (for an instance the watcher
                    // saw die). Before this change, start() asserted
                    // running at spawn and the back-up event fired at
                    // respawn, so a deployment dying inside a second,
                    // forever, read as running on every surface.
                    val h = health.getOrPut(deployment.id) { DepHealth() }
                    val rec = store.loadProcesses()
                        .firstOrNull { it.deploymentId == deployment.id }
                    val startedAt = rec?.startedAt ?: 0L
                    if (startedAt != 0L && startedAt != h.promotedStart &&
                        System.currentTimeMillis() - startedAt >= EARNED_RUNNING_MS
                    ) {
                        h.promotedStart = startedAt
                        h.fastExits = 0
                        setStatuses(deployment.id, "running")
                        if (h.awaitingRecovery) {
                            h.awaitingRecovery = false
                            onEvent?.invoke(
                                "Deployment back up: ${deployment.name}",
                                "${deployment.name} restarted and is running again."
                            )
                        }
                    }
                    if (startedAt != 0L &&
                        shouldResetBackoff(System.currentTimeMillis() - startedAt)
                    ) {
                        h.backoffMs = RESTART_FIRST_MS
                    }
                    continue
                }
                val exit = try { proc.exitValue() } catch (e: Exception) { -1 }
                appendLog(deployment.id, "\n[agt] process exited with code $exit\n")
                // Account this death once per process instance: how
                // long it lived decides whether it was a fast exit,
                // and the derived status is written BEFORE any
                // restart, so the deployment never passes through a
                // stored "running" on its way around the loop.
                val h = health.getOrPut(deployment.id) { DepHealth() }
                val rec = store.loadProcesses()
                    .firstOrNull { it.deploymentId == deployment.id }
                val startedAt = rec?.startedAt ?: 0L
                if (startedAt != 0L && startedAt != h.countedStart) {
                    h.countedStart = startedAt
                    val lived = System.currentTimeMillis() - startedAt
                    if (lived < FAST_EXIT_MS) h.fastExits++ else h.fastExits = 0
                    h.awaitingRecovery = true
                    setStatuses(deployment.id, derivedStatus(deployment.id))
                }
                if (deployment.batteryGuard && batteryGuardHolds()) {
                    // The guard the New Deployment form promises:
                    // a low, unplugged battery holds the restart
                    // (silently, no alert spam) until power returns.
                    appendLog(deployment.id, "[agt] battery guard: restart held, battery low and not charging\n")
                    delay(60_000)
                    continue
                }
                if (deployment.autoRestart) {
                    onEvent?.invoke(
                        "Deployment down: ${deployment.name}",
                        "${deployment.name} exited with code $exit. Restarting it now."
                    )
                    appendLog(deployment.id, "[agt] restarting in ${h.backoffMs / 1000}s\n")
                    delay(h.backoffMs)
                    h.backoffMs = nextBackoffMs(h.backoffMs)
                    val old = store.loadProcesses().firstOrNull { it.deploymentId == deployment.id }
                    val record = start(deployment)
                    upsertProcess(record.copy(restarts = (old?.restarts ?: 0) + 1))
                    // No reset at spawn. The new watcher
                    // resets only after the stable run
                    // window in the alive branch above.
                } else {
                    onEvent?.invoke(
                        "Deployment stopped: ${deployment.name}",
                        "${deployment.name} exited with code $exit and auto-restart is off."
                    )
                    setStatuses(deployment.id, "stopped")
                    break
                }
            }
        }
    }

    /** The battery guard test: battery under 25 percent and not
     * charging. Read live from the BatteryManager every time. */
    private fun batteryGuardHolds(): Boolean {
        return try {
            val bm = context.getSystemService(android.os.BatteryManager::class.java) ?: return false
            val level = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            level in 0 until 25 && !bm.isCharging
        } catch (e: Exception) {
            false
        }
    }

    /** Restore every deployment that was meant to be up when the
     * service last ran: anything not deliberately stopped. Running,
     * starting and crash-looping all restore; each re-earns its
     * status under the watcher like any fresh start. */
    /** Deployments eligible for restore, with the same
     * owner revalidation restoreAll always applied. */
    private fun restoreEligible(): List<Deployment> {
        if (!linux.isInstalled()) return emptyList()
        val admitted = admittedAgentIds
        val out = mutableListOf<Deployment>()
        for (d in store.loadDeployments()) {
            if (d.deletedAt != null) continue
            if (admitted != null) {
                val owner = DeploymentEngine.storedOwner(d)
                if (owner.isNotEmpty() &&
                    owner != com.novainc.agt.agent.AgentTrust.MAIN_AGENT_ID &&
                    owner !in admitted()
                ) {
                    appendLog(d.id, "[agt] restore skipped: owner $owner is no longer admitted\n")
                    continue
                }
            }
            if (d.status != "stopped") out.add(d)
        }
        return out
    }

    /** Split the eligible set by the restore budget.
     * Deferred heavy deployments are remembered and
     * logged in plain words; nothing is dropped. */
    private fun restoreNowSet(): List<Deployment> {
        val lit = try { screenOnProvider() } catch (e: Exception) { true }
        val charging = try { chargingProvider() } catch (e: Exception) { false }
        val now = mutableListOf<Deployment>()
        for (d in restoreEligible()) {
            if (shouldDeferRestore(d, lit, charging)) {
                if (deferredRestoreIds.add(d.id)) {
                    appendLog(
                        d.id,
                        "[agt] restore waiting: heavy deployment held " +
                            "while the screen is off and the phone is " +
                            "not charging. It starts when the screen " +
                            "lights or charging begins.\n"
                    )
                }
            } else {
                deferredRestoreIds.remove(d.id)
                now.add(d)
            }
        }
        return now
    }

    /** Restore whatever the budget deferred, when the
     * screen is lit or charging has begun. Called on the
     * screen and power events and on the sync cadence, so
     * a missed event still heals. Returns how many
     * started. */
    fun restoreDeferred(): Int {
        if (deferredRestoreIds.isEmpty()) return 0
        val lit = try { screenOnProvider() } catch (e: Exception) { true }
        val charging = try { chargingProvider() } catch (e: Exception) { false }
        if (!lit && !charging) return 0
        var started = 0
        for (d in restoreEligible()) {
            if (d.id !in deferredRestoreIds) continue
            if (isRunning(d.id)) {
                deferredRestoreIds.remove(d.id)
                continue
            }
            try {
                appendLog(
                    d.id,
                    "[agt] restore waiting over: starting now that " +
                        "the screen is lit or charging has begun.\n"
                )
                start(d)
                deferredRestoreIds.remove(d.id)
                started++
            } catch (e: Exception) {
                appendLog(d.id, "[agt] restore failed: ${e.message}\n")
            }
        }
        return started
    }

    fun restoreAll() {
        for (d in restoreNowSet()) {
            try {
                start(d)
            } catch (e: Exception) {
                appendLog(d.id, "[agt] restore failed: ${e.message}\n")
            }
        }
    }

    /** Staggered restore (tunnel foundation build): the
     * same eligible set, started one at a time with a
     * breath between, so a process restart does not spike
     * CPU and memory launching every deployment at once
     * while the tunnel and dashboard are still coming up.
     * No deployment is dropped; each start is attempted
     * and failures log exactly as restoreAll logs them. */
    fun restoreAllStaggered(staggerMs: Long = 2_000L) {
        val eligible = restoreNowSet()
        if (eligible.isEmpty()) return
        scope.launch {
            for ((index, d) in eligible.withIndex()) {
                if (index > 0) delay(staggerMs)
                try {
                    start(d)
                } catch (e: Exception) {
                    appendLog(d.id, "[agt] restore failed: ${e.message}\n")
                }
            }
        }
    }

    fun readLog(deploymentId: String, maxChars: Int = 200_000): String {
        val file = store.logFileFor(deploymentId)
        if (!file.exists()) return ""
        val text = file.readText()
        val tail = if (text.length > maxChars) text.takeLast(maxChars) else text
        // Every read of a deployment log leaves through here (the
        // logs job, the detail screen, the Supabase log upload),
        // and every one of them is scrubbed with a fresh vault
        // value list first (per-agent Vault rule 5): the saved
        // log was already redacted line by line as it was
        // written, and this second pass catches anything that
        // predates the vault or slipped a line boundary.
        val v = vault ?: return tail
        return SecretRedactor.redact(tail, v.allValues())
    }

    /**
     * Complete saved log, rotated backup then current file, no
     * redaction and no truncation. Callers must pass the
     * ownership gate first, verified owner or main admin only.
     * Shared surfaces keep using readLog, which redacts.
     */
    fun readLogComplete(deploymentId: String): String {
        val file = store.logFileFor(deploymentId)
        val rotated = java.io.File(file.parentFile, file.name + ".1")
        val parts = mutableListOf<String>()
        if (rotated.exists()) parts.add(rotated.readText())
        if (file.exists()) parts.add(file.readText())
        return parts.joinToString("")
    }

    /** Append one system note to a deployment's log: the audit
     * trail other components leave on the deployment itself
     * (deploy trigger landings and refusals), in the same
     * [agt] voice as the supervisor's own notes. The line is
     * the caller's; nothing secret may ride in it. */
    fun noteLog(deploymentId: String, line: String) {
        appendLog(deploymentId, "[agt] $line\n")
    }

    private fun appendLog(deploymentId: String, text: String) {
        try {
            val file = store.logFileFor(deploymentId)
            // Log rotation (P0.9): a file past the cap is rotated to
            // a single .1 backup before the next append, so logs
            // stay bounded instead of growing forever.
            AgentQuotas.rotateLogIfNeeded(file)
            file.appendText(text)
        } catch (e: Exception) {
        }
    }

    private fun upsertProcess(record: ProcessRecord) {
        val list = store.loadProcesses()
        val i = list.indexOfFirst { it.deploymentId == record.deploymentId }
        if (i >= 0) list[i] = record else list.add(record)
        store.saveProcesses(list)
    }

    private fun updateProcessStatus(deploymentId: String, status: String) {
        val list = store.loadProcesses()
        val i = list.indexOfFirst { it.deploymentId == deploymentId }
        if (i >= 0) {
            list[i] = list[i].copy(status = status)
            store.saveProcesses(list)
        }
    }

    private fun setDeploymentStatus(deploymentId: String, status: String) {
        val list = store.loadDeployments()
        val i = list.indexOfFirst { it.id == deploymentId }
        if (i >= 0) {
            list[i] = list[i].copy(status = status)
            store.saveDeployments(list)
        }
    }

    fun stopAll() {
        for (id in running.keys.toList()) stop(id)
        scope.launch { }
    }
}
