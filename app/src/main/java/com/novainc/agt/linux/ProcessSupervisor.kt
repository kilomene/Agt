package com.novainc.agt.linux

import android.content.Context
import com.novainc.agt.agent.AgentOwnership
import com.novainc.agt.core.AgentQuotas
import com.novainc.agt.core.ResidualCounters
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

    private fun screenOn(): Boolean = try {
        val pm = context.getSystemService(Context.POWER_SERVICE)
            as android.os.PowerManager
        pm.isInteractive
    } catch (e: Exception) {
        true
    }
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

    /** Owner protected ids, wired by the runtime. Protected
     * heavy work follows the watchdog rule on every road:
     * it restores in the dark instead of waiting. */
    var protectedIdsProvider: () -> Set<String> = { emptySet() }

    private val startedAtById = ConcurrentHashMap<String, Long>()
    @Volatile private var teardownActive: Boolean = false
    private var restoreJob: Job? = null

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
        var spawnFailures: Int = 0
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
            charging: Boolean,
            protectedByOwner: Boolean = false
        ): Boolean = isHeavy(deployment) && !screenOn && !charging &&
            !protectedByOwner

        /** Desired state for one deployment row. Rows from
         * before the field existed carry null and derive
         * the legacy meaning from status once; every start
         * and deliberate stop since writes the field, so
         * the derivation only ever bridges old rows. */
        fun storedDesiredRunning(deployment: Deployment): Boolean =
            deployment.desiredRunning ?: (deployment.status != "stopped")

        /** Desire to persist beside a status transition.
         * Explicit desire never changes here. A legacy row
         * keeps the desire its old status meant when an
         * internal stop writes stopped, and a move to a
         * live status records true. This closes the
         * install teardown road where stopped status
         * silently turned meant running legacy work into
         * a deliberate stop. */
        fun materializedDesiredRunning(
            deployment: Deployment,
            newStatus: String
        ): Boolean = deployment.desiredRunning ?: if (
            newStatus == "stopped"
        ) {
            deployment.status != "stopped"
        } else {
            true
        }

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
        return if ((h?.fastExits ?: 0) >= CRASH_LOOP_FAST_EXITS ||
            (h?.spawnFailures ?: 0) >= CRASH_LOOP_FAST_EXITS
        ) {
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

    /** Persist desired state for one deployment, writing
     * only on change. Desire is recorded before any spawn
     * attempt, so a spawn that fails leaves a deployment
     * every automatic road still knows is meant to be up. */
    private fun setDesiredRunning(deploymentId: String, desired: Boolean) {
        store.updateDeployments { list ->
            val i = list.indexOfFirst { it.id == deploymentId }
            if (i >= 0 && list[i].desiredRunning != desired) {
                list[i] = list[i].copy(desiredRunning = desired)
            }
        }
    }

    /** Clear desire even when the process already died.
     * The RAM reliever rest decision rides here, so a
     * shed that finds no live child still rests the load
     * and no automatic road revives it. */
    @Synchronized
    fun restDeployment(deploymentId: String) {
        setDesiredRunning(deploymentId, false)
        health[deploymentId]?.let {
            it.backoffMs = RESTART_FIRST_MS
            it.fastExits = 0
            it.spawnFailures = 0
            it.awaitingRecovery = false
        }
        if (isRunning(deploymentId) || watcherActive(deploymentId)) {
            stopInternal(deploymentId)
        }
    }

    /** Stop for a redeploy swap. Desire stands exactly
     * as it was, so desired but dead work stays desired
     * and the watchdog policy owns its return. */
    @Synchronized
    fun stopForRedeploy(deploymentId: String) {
        stopInternal(deploymentId)
    }

    /** Manual start. Desire is recorded first, before
     * any internal stop can fail, and the heal account
     * clears so an old backoff never punishes a fresh
     * owner start. */
    @Synchronized
    fun start(deployment: Deployment): ProcessRecord {
        teardownActive = false
        setDesiredRunning(deployment.id, true)
        health[deployment.id]?.let {
            it.backoffMs = RESTART_FIRST_MS
            it.fastExits = 0
            it.spawnFailures = 0
        }
        return startLocked(deployment, cancelWatcher = true)
    }

    /** Automatic start. The stored row is reloaded and
     * rechecked under the supervisor lock at spawn time,
     * so a deliberate stop, delete, reliever rest or
     * owner revoke that landed after the caller snapshot
     * is never overwritten. Returns null when the row
     * no longer wants this start. */
    @Synchronized
    fun startIfDesired(
        deploymentId: String,
        requireAutoRestart: Boolean = false
    ): ProcessRecord? {
        if (teardownActive) return null
        if (isRunning(deploymentId)) return null
        val row = store.loadDeployments()
            .firstOrNull { it.id == deploymentId } ?: return null
        if (row.deletedAt != null) return null
        if (!storedDesiredRunning(row)) return null
        if (requireAutoRestart && !row.autoRestart) return null
        setDesiredRunning(deploymentId, true)
        val admitted = admittedAgentIds
        if (admitted != null) {
            val owner = DeploymentEngine.storedOwner(row)
            if (owner.isNotEmpty() &&
                owner != com.novainc.agt.agent.AgentTrust.MAIN_AGENT_ID &&
                owner !in admitted()
            ) return null
        }
        return startLocked(row, cancelWatcher = true)
    }

    /** Watcher owned restart. The current watcher is
     * never cancelled by its own retry, which was the
     * dead code shape that killed spawn retry. */
    @Synchronized
    private fun startFromWatcher(deployment: Deployment): ProcessRecord? {
        if (teardownActive) return null
        val row = store.loadDeployments()
            .firstOrNull { it.id == deployment.id } ?: return null
        if (row.deletedAt != null || !storedDesiredRunning(row) ||
            !row.autoRestart
        ) return null
        setDesiredRunning(deployment.id, true)
        return startLocked(row, cancelWatcher = false)
    }

    private fun startLocked(
        deployment: Deployment,
        cancelWatcher: Boolean
    ): ProcessRecord {
        // The internal stop before a spawn is not a
        // deliberate stop and must never clear desire.
        stopInternal(deployment.id, cancelWatcher = cancelWatcher)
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
        val proc = try {
            linux.startBackground(
                deployment.command, hostDir, effectiveEnv, logFile,
                // Owner ruling: the saved log is complete for its
                // verified owner, own secret included. Shared reads
                // redact on the way out through readLog and the data
                // environment, peer log roads refuse outright.
                redact = null,
                ownerAgentId = owner.ifEmpty { null }
            )
        } catch (e: Exception) {
            // A failed spawn is not a deliberate stop. Desire
            // was recorded before the attempt and stands, and
            // the observed status reads starting or crash
            // looping, never stopped, so the watcher account
            // and the watchdog reconciler keep healing.
            health.getOrPut(deployment.id) { DepHealth() }
                .spawnFailures += 1
            appendLog(
                deployment.id,
                "[agt] start failed: ${e.message ?: e.javaClass.simpleName}. " +
                    "Desired state stands, automatic recovery keeps trying.\n"
            )
            setStatuses(deployment.id, derivedStatus(deployment.id))
            throw e
        }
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
        startedAtById[deployment.id] = record.startedAt
        health[deployment.id]?.spawnFailures = 0
        upsertProcess(record)
        setDeploymentStatus(deployment.id, record.status)
        watch(deployment)
        return record
    }

    /** Deliberate stop: the owner, an admitted agent, the
     * RAM reliever resting a load, or a delete. Desire is
     * cleared first, so no automatic road revives it. */
    @Synchronized
    fun stop(deploymentId: String) {
        setDesiredRunning(deploymentId, false)
        health[deploymentId]?.let {
            it.backoffMs = RESTART_FIRST_MS
            it.fastExits = 0
            it.spawnFailures = 0
            it.awaitingRecovery = false
        }
        stopInternal(deploymentId)
    }

    /** Stop the process without touching desired state.
     * The internal pre spawn stop and the service teardown
     * both ride here: neither means the deployment is
     * meant to stay down. */
    @Synchronized
    private fun stopInternal(
        deploymentId: String,
        cancelWatcher: Boolean = true
    ) {
        if (cancelWatcher) watchers.remove(deploymentId)?.cancel()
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
                startedAtById.remove(deploymentId)
                appendLog(
                    deploymentId,
                    "[agt] stop refused: recorded process identity does not match the live process\n"
                )
                updateProcessStatus(deploymentId, "stopped")
                setDeploymentStatus(deploymentId, "stopped")
                return
            }
        }
        running.remove(deploymentId)?.let { proc ->
            // The command runs through a shell, so stopping
            // the launcher alone can leave children alive
            // while isRunning reads false. Descendants of
            // the verified launcher are captured first and
            // signalled deepest first, each rechecked by
            // kernel start identity before any signal.
            val rootPid = pidOf(proc)
            val descendants = descendantIdentities(rootPid)
            try {
                signalTree(descendants, android.system.OsConstants.SIGTERM)
                proc.destroy()
                if (!proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
                signalTree(descendants, android.system.OsConstants.SIGKILL)
            } catch (e: Exception) {
            }
        }
        startedAtById.remove(deploymentId)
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

    /** Descendants of one verified launcher, deepest
     * first, each with its kernel start identity. */
    private fun descendantIdentities(rootPid: Long): List<Pair<Long, Long>> {
        if (rootPid <= 0) return emptyList()
        val parentOf = HashMap<Long, Long>()
        try {
            val procDir = File("/proc")
            for (entry in procDir.listFiles() ?: emptyArray()) {
                val pid = entry.name.toLongOrNull() ?: continue
                try {
                    val text = File(entry, "stat").readText()
                    val fields = text.substringAfterLast(')').trim()
                        .split(Regex("\\s+"))
                    val ppid = fields.getOrNull(1)?.toLongOrNull() ?: continue
                    parentOf[pid] = ppid
                } catch (e: Exception) {
                }
            }
        } catch (e: Exception) {
            return emptyList()
        }
        val depth = HashMap<Long, Int>()
        var frontier = listOf(rootPid)
        var level = 0
        while (frontier.isNotEmpty()) {
            level += 1
            val next = mutableListOf<Long>()
            for ((pid, ppid) in parentOf) {
                if (ppid in frontier && pid !in depth && pid != rootPid) {
                    depth[pid] = level
                    next.add(pid)
                }
            }
            frontier = next
        }
        return depth.entries.sortedByDescending { it.value }
            .map { it.key to startTicksOf(it.key) }
    }

    private fun signalTree(
        descendants: List<Pair<Long, Long>>,
        signal: Int
    ) {
        for ((pid, ticks) in descendants) {
            try {
                if (ticks == 0L || startTicksOf(pid) == ticks) {
                    android.system.Os.kill(pid.toInt(), signal)
                }
            } catch (e: Exception) {
            }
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
        if (deployment.status == "stopped" &&
            !storedDesiredRunning(deployment)
        ) return "stopped"
        val h = health[deployment.id]
        if ((h?.fastExits ?: 0) >= CRASH_LOOP_FAST_EXITS) return "crash-looping"
        val proc = running[deployment.id]
        if (proc?.isAlive == true) {
            val startedAt = startedAtById[deployment.id] ?: 0L
            return if (startedAt != 0L &&
                System.currentTimeMillis() - startedAt >= EARNED_RUNNING_MS
            ) {
                "running"
            } else {
                "starting"
            }
        }
        // Dead but desired reads as recovering, never as a
        // deliberate stop nobody ordered. Dead and
        // undesired reads stopped, never a stale running.
        if (storedDesiredRunning(deployment)) return derivedStatus(deployment.id)
        return "stopped"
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
                val lit = screenOn()
                val watchMs = com.novainc.agt.core.CadencePolicy
                    .deploymentWatchMs(lit)
                delay(
                    if (lit) {
                        watchMs
                    } else {
                        com.novainc.agt.core.CadencePolicy
                            .alignedDelayMs(
                                System.currentTimeMillis(),
                                watchMs,
                                (deployment.id.hashCode() and 0x7fffffff)
                                    .toLong() % 5_000L
                            )
                    }
                )
                ResidualCounters.record("loop.deploymentWatcher")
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
                    val startedAt = startedAtById[deployment.id] ?: 0L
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
                val startedAt = startedAtById.remove(deployment.id) ?: 0L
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
                    val heldRow = store.loadDeployments()
                        .firstOrNull { it.id == deployment.id }
                    if (heldRow == null || heldRow.deletedAt != null ||
                        !storedDesiredRunning(heldRow)
                    ) break
                    continue
                }
                if (deployment.autoRestart) {
                    onEvent?.invoke(
                        "Deployment down: ${deployment.name}",
                        "${deployment.name} exited with code $exit. Restarting it now."
                    )
                    appendLog(deployment.id, "[agt] restarting in ${h.backoffMs / 1000}s\n")
                    // A spawn that throws must not kill the
                    // watcher. Retry here with the same
                    // backoff until a process stands or a
                    // deliberate stop cancels this watcher.
                    // Desire stands through every attempt, so
                    // the watchdog reconciler is a second
                    // road, never the only one left.
                    var restarted = false
                    while (isActive && !restarted) {
                        delay(h.backoffMs)
                        h.backoffMs = nextBackoffMs(h.backoffMs)
                        try {
                            val old = store.loadProcesses().firstOrNull { it.deploymentId == deployment.id }
                            val record = startFromWatcher(deployment)
                            if (record == null) break
                            upsertProcess(record.copy(restarts = (old?.restarts ?: 0) + 1))
                            restarted = true
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (!isActive) throw e
                            appendLog(
                                deployment.id,
                                "[agt] restart attempt failed, retrying in ${h.backoffMs / 1000}s\n"
                            )
                        }
                    }
                    // The fresh watcher owns the new process.
                    if (restarted) return@launch
                    // No reset at spawn. The new watcher
                    // resets only after the stable run
                    // window in the alive branch above.
                } else {
                    onEvent?.invoke(
                        "Deployment stopped: ${deployment.name}",
                        "${deployment.name} exited with code $exit and auto-restart is off."
                    )
                    setDesiredRunning(deployment.id, false)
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
            if (storedDesiredRunning(d)) out.add(d)
        }
        return out
    }

    /** Split the eligible set by the restore budget.
     * Deferred heavy deployments are remembered and
     * logged in plain words; nothing is dropped. */
    private fun restoreNowSet(): List<Deployment> {
        val lit = try { screenOnProvider() } catch (e: Exception) { true }
        val charging = try { chargingProvider() } catch (e: Exception) { false }
        val protectedIds = try { protectedIdsProvider() }
            catch (e: Exception) { emptySet() }
        val now = mutableListOf<Deployment>()
        for (d in restoreEligible()) {
            setDesiredRunning(d.id, true)
            if (shouldDeferRestore(d, lit, charging, d.id in protectedIds)) {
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
                if (startIfDesired(d.id) != null) started++
                deferredRestoreIds.remove(d.id)
            } catch (e: Exception) {
                appendLog(d.id, "[agt] restore failed: ${e.message}\n")
            }
        }
        return started
    }

    fun restoreAll() {
        teardownActive = false
        for (d in restoreNowSet()) {
            try {
                startIfDesired(d.id)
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
        teardownActive = false
        val eligible = restoreNowSet()
        if (eligible.isEmpty()) return
        restoreJob?.cancel()
        restoreJob = scope.launch {
            for ((index, d) in eligible.withIndex()) {
                if (index > 0) delay(staggerMs)
                if (!isActive || teardownActive) return@launch
                try {
                    startIfDesired(d.id)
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

    /** Appended log segment only. One stat when nothing
     * moved, then only the new bytes are read and
     * redacted. Returns the segment and the new byte
     * offset. A first read ships only the recent tail. */
    fun readLogSegment(
        deploymentId: String,
        fromByte: Long
    ): Pair<String, Long> {
        val file = store.logFileFor(deploymentId)
        if (!file.exists()) return "" to 0L
        val size = file.length()
        if (size < fromByte) return "" to size
        if (size == fromByte) return "" to size
        val start = if (fromByte == 0L && size > 4000L) {
            size - 4000L
        } else {
            fromByte
        }
        val count = (size - start).toInt()
        val bytes = ByteArray(count)
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            raf.readFully(bytes)
        }
        val text = String(bytes, Charsets.UTF_8)
        val v = vault ?: return text to size
        return SecretRedactor.redact(text, v.allValues()) to size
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
        ResidualCounters.record(
            "deployment.log", bytes = text.length.toLong()
        )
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
        store.updateDeployments { list ->
            val i = list.indexOfFirst { it.id == deploymentId }
            if (i >= 0) {
                val row = list[i]
                val desired = materializedDesiredRunning(row, status)
                if (row.status != status ||
                    row.desiredRunning != desired
                ) {
                    list[i] = row.copy(
                        status = status,
                        desiredRunning = desired
                    )
                }
            }
        }
    }

    /** Service teardown. Processes stop, desire stands,
     * so the next service start restores exactly what was
     * meant to be up. A deliberate stop is stop(id). */
    fun stopAll() {
        teardownActive = true
        restoreJob?.cancel()
        restoreJob = null
        deferredRestoreIds.clear()
        store.updateDeployments { list ->
            for (i in list.indices) {
                val row = list[i]
                if (row.desiredRunning == null) {
                    list[i] = row.copy(
                        desiredRunning = storedDesiredRunning(row)
                    )
                }
            }
        }
        val ids = (running.keys + watchers.keys).toSet()
        for (id in ids) stopInternal(id)
        for (job in watchers.values.toList()) job.cancel()
        watchers.clear()
    }
}
