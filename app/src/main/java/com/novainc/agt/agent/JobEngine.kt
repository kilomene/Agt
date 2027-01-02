package com.novainc.agt.agent

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.novainc.agt.core.AgentKey
import com.novainc.agt.core.AgentQuotas
import com.novainc.agt.core.AgentWorkspace
import com.novainc.agt.core.AgtSettings
import com.novainc.agt.core.AgtStore
import com.novainc.agt.core.InstanceGroup
import com.novainc.agt.core.NotifyKind
import com.novainc.agt.core.ResidualCounters
import com.novainc.agt.core.JobFeedEntry
import com.novainc.agt.addons.AddonManifest
import com.novainc.agt.addons.AddonStore
import com.novainc.agt.deploy.DeploymentEngine
import com.novainc.agt.deploy.EnvProfiles
import com.novainc.agt.deploy.GroupOutcome
import com.novainc.agt.deploy.InstanceGroupService
import com.novainc.agt.deploy.InstanceGroups
import com.novainc.agt.deploy.Macro
import com.novainc.agt.deploy.MacroOutcome
import com.novainc.agt.deploy.MacroRunOutcome
import com.novainc.agt.deploy.MacroService
import com.novainc.agt.deploy.Macros
import com.novainc.agt.deploy.Templates
import com.novainc.agt.installs.AddonCandidateEntry
import com.novainc.agt.installs.AddonCandidates
import com.novainc.agt.installs.AddonCandidatesStore
import com.novainc.agt.installs.InstallProgress
import com.novainc.agt.installs.InstallProgressStore
import com.novainc.agt.installs.UpdateAll
import com.novainc.agt.installs.UpdateAllService
import com.novainc.agt.legs.NovaBaseLeg
import com.novainc.agt.linux.ProcessSupervisor
import com.novainc.agt.linux.NativeLinux
import com.novainc.agt.runtimes.RuntimeCatalog
import com.novainc.agt.runtimes.RuntimeManager
import com.novainc.agt.runtimes.RuntimeRecords
import com.novainc.agt.vault.SecretRedactor
import com.novainc.agt.vault.VaultNames
import com.novainc.agt.vault.VaultStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * The agent connection: Phoenix writes signed jobs to the desk, the phone
 * polls them, verifies the Ed25519 signature against the trusted agents
 * list (the main agent first, then each admitted agent's own key),
 * executes, and writes the result back. No inbound port, no SSH:
 * everything rides the local desk channel. A job with a bad
 * or missing signature is refused and marked failed, never run.
 * Every verified job is attributed to the agent whose key signed it:
 * the agentId lands on the job feed entry and in the result JSON.
 */
class JobEngine(
    private val store: AgtStore,
    private val desk: NovaBaseLeg,
    private val linux: NativeLinux,
    private val supervisor: ProcessSupervisor,
    private val deployEngine: DeploymentEngine,
    private val identity: DeviceIdentity,
    private val vault: VaultStore,
    private val addons: AddonStore,
    private val groups: InstanceGroupService,
    private val runtimes: RuntimeManager,
    private val dashboard: com.novainc.agt.dashboard.DashboardStore,
    private val macros: MacroService,
    private val installProgress: InstallProgressStore,
    private val updates: UpdateAllService,
    private val candidates: AddonCandidatesStore,
    private val deviceJobs: ((String, JsonObject) -> JsonObject)? = null,
    private val screenOn: () -> Boolean = { true }
) {
    private val gson = Gson()
    private var loop: Job? = null
    var hostId: String? = null

    /** The most recent job poll failure in words, cleared by the
     * next successful poll. The runtime folds it into telemetry,
     * so a dead poll is visible from outside instead of silent. */
    @Volatile
    var lastPollError: String? = null
        private set

    /** Job lifecycle events for the notification catalogue, wired by
     * the runtime: (kind, title, text). */
    var onJobEvent: ((kind: String, title: String, text: String) -> Unit)? = null

    /** Fired the moment a firebase_token job has saved the new key,
     * so the Firebase leg applies it instantly instead of noticing
     * it on a later poll. Wired by AgtRuntime. */
    var onFirebaseTokenSaved: (() -> Unit)? = null

    private val pollRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pollSignal = Channel<Unit>(Channel.CONFLATED)

    /**
     * Job ids this process has already taken ownership of. The
     * checked desk claim is the real guard; this set is the
     * in-process second lock, so a job id handed to handle() twice
     * in one process lifetime (overlapping poll loops around a leg
     * restart) is executed exactly once here as well. Bounded: the
     * oldest ids fall out past the cap, and by then the row's
     * terminal state in the desk is the standing guard.
     */
    private val ownedJobIds: MutableSet<String> =
        java.util.Collections.synchronizedSet(
            object : java.util.LinkedHashSet<String>() {
                override fun add(element: String): Boolean {
                    val added = super.add(element)
                    if (added) {
                        while (size > 512) remove(iterator().next())
                    }
                    return added
                }
            }
        )

    /** Wake the poll loop NOW instead of waiting out the 15 second
     * cycle: a doorbell ring or an FCM wake lands here and the queued
     * jobs are picked up within a quarter second. */
    fun requestPoll() {
        pollRequested.set(true)
        pollSignal.trySend(Unit)
    }

    fun start(scope: CoroutineScope) {
        loop?.cancel()
        loop = scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    val hid = hostId
                    if (hid != null && desk.configured) {
                        val jobs = ResidualCounters.timedSuspend("jobs.poll") {
                            desk.pollJobs(hid)
                        }
                        ResidualCounters.record(
                            "jobs.picked", count = jobs.size.toLong()
                        )
                        lastPollError = null
                        for (job in jobs) handle(job)
                    }
                } catch (e: Exception) {
                    // Poll failure is not fatal: the next cycle
                    // retries, and the failure is kept in words so
                    // telemetry can show it instead of hiding it.
                    lastPollError =
                        (e.message ?: e.javaClass.simpleName).take(180)
                }
                // Signal wait, never slice polling. A doorbell
                // ring or FCM wake cuts the wait at once.
                // Unrung fallback pickup is 15 seconds lit
                // and two minutes dark, the hard power diet
                // pace, with zero wakes between.
                val lit = screenOn()
                val pollMs = com.novainc.agt.core.CadencePolicy
                    .darkDelayMs(
                        lit,
                        com.novainc.agt.core.CadencePolicy
                            .jobPollMs(lit),
                        8_000L,
                        System.currentTimeMillis()
                    )
                if (!pollRequested.get()) {
                    withTimeoutOrNull(pollMs) { pollSignal.receive() }
                }
                pollRequested.set(false)
            }
        }
    }

    fun stop() {
        loop?.cancel()
        loop = null
    }

    private suspend fun handle(job: JsonObject) {
        val jobId = job.get("id").asString
        val kind = job.get("kind").asString
        ResidualCounters.record("jobs.kind." + kind)
        val payload = job.getAsJsonObject("payload")
        val signature = job.get("signature")?.takeIf { !it.isJsonNull }?.asString
        // Idempotency gate: a job executes exactly once. If this
        // process already owns the id, or the atomic claim finds
        // the row no longer queued (another loop claimed it, or it
        // already finished), skip it silently: never re-execute,
        // never write a second result over the first one. (Field
        // proof 2026-11-17: an agent_revoke executed twice this
        // way, and the second pass overwrote {revoked: true} with
        // "no such agent" even though the revoke had landed.)
        if (!ownedJobIds.add(jobId)) return
        try {
            if (!desk.claimJob(jobId)) {
                // A refused claim leaves the row pending for a
                // later poll, so the guard is released here: a
                // plain return inside the try never reaches the
                // catch below, and a job refused once would
                // otherwise be skipped by this process forever.
                ownedJobIds.remove(jobId)
                return
            }
            val settings = store.loadSettings()
            // Trust root: the trusted agents list. Verification tries
            // the main agent's key first (the paired key when there is
            // one, otherwise the Phoenix key baked into the build, so
            // setup jobs like firebase_token verify on a fresh install
            // with no pairing step in the way), then each admitted
            // agent's key. The entry that verifies is the job's
            // signer, and its agentId is the attribution stamped on
            // the feed entry and into the result.
            var feedAgent = ""
            val result = when {
                kind == "pair" -> {
                    val pairResult = handlePair(payload, settings)
                    feedAgent = pairResult.get("agent")?.takeIf { !it.isJsonNull }?.asString ?: ""
                    pairResult
                }
                signature.isNullOrEmpty() -> fail("missing signature")
                else -> {
                    val matched = AgentTrust.verifySigner(settings, payload, signature)
                    if (matched == null) {
                        fail("signature does not verify")
                    } else {
                        feedAgent = AgentTrust.agentIdOf(matched)
                        AgentTrust.stampAgent(execute(kind, payload, matched), matched)
                    }
                }
            }
            desk.completeJob(jobId, result)
            store.addJob(
                JobFeedEntry(
                    UUID.randomUUID().toString(), kind, "done",
                    summarize(kind, result), agent = feedAgent
                )
            )
            val err = result.get("error")?.takeIf { !it.isJsonNull }?.asString
            when {
                err != null && kind == "pair" -> onJobEvent?.invoke(
                    NotifyKind.SECURITY, "Pairing failed", err)
                err != null -> onJobEvent?.invoke(
                    NotifyKind.ALERT, "Job failed: $kind", err)
                kind == "pair" && feedAgent.isNotEmpty() && feedAgent != AgentTrust.MAIN_AGENT_ID ->
                    onJobEvent?.invoke(
                        NotifyKind.SECURITY, "Agent paired",
                        "$feedAgent is paired with this phone.")
                kind == "pair" -> onJobEvent?.invoke(
                    NotifyKind.SECURITY, "Phone paired", "Phoenix is paired with this phone.")
                else -> onJobEvent?.invoke(
                    NotifyKind.JOB, "Job done: $kind", summarize(kind, result))
            }
        } catch (e: Exception) {
            // Release the in-process guard so a failure at the claim
            // step (row still queued) can be retried by a later poll.
            // A failure after the claim is safe either way: the row
            // is claimed or terminal by then, never queued again, so
            // the atomic claim refuses any second execution.
            ownedJobIds.remove(jobId)
            try {
                desk.failJob(jobId, e.message ?: "job failed")
            } catch (ignored: Exception) {
            }
            store.addJob(JobFeedEntry(UUID.randomUUID().toString(), kind, "failed", e.message ?: "job failed"))
            onJobEvent?.invoke(NotifyKind.ALERT, "Job failed: $kind", e.message ?: "job failed")
        }
    }

    private fun fail(message: String): JsonObject =
        JsonObject().apply { addProperty("error", message) }

    /** One string field of a job payload object, the
     * candidate parser's tolerance: a missing field or a
     * field that is not a string reads as empty, and the
     * validation downstream names the blank for what it is. */
    private fun payloadText(obj: JsonObject, key: String): String {
        val el = obj.get(key) ?: return ""
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
            el.asString
        } else {
            ""
        }
    }

    /** The group job result: the group as recorded (its name,
     * slug, public port and ordered instance list). A group
     * record holds no values that could need redaction. */
    private fun groupResult(group: InstanceGroup): JsonObject =
        JsonObject().apply {
            addProperty("group", group.name)
            addProperty("slug", InstanceGroups.storedSlug(group))
            addProperty("publicPort", group.publicPort)
            val arr = com.google.gson.JsonArray()
            InstanceGroups.storedInstances(group).forEach { arr.add(it) }
            add("instances", arr)
        }

    /** The macro job result: the macro as recorded (its name,
     * icon, command and stamps). A macro record holds no values
     * that could need redaction: the command is the button's
     * own definition, set by the main agent. */
    private fun macroResult(macro: Macro): JsonObject =
        JsonObject().apply {
            addProperty("macro", macro.name)
            addProperty("icon", Macros.storedIcon(macro))
            addProperty("command", Macros.storedCommand(macro))
            addProperty("createdBy", Macros.storedCreatedBy(macro))
            addProperty("createdAt", macro.createdAt)
            addProperty("updatedAt", Macros.storedUpdatedAt(macro))
        }

    /**
     * Pairing, two doors over the one outstanding code. A code the
     * owner minted for an agentId (on the Agent screen) admits that
     * agent: the presented key becomes its AGENT entry and the main
     * agent's trust is untouched. A code with no label, or a pair
     * payload with an empty agentId, keeps the original bootstrap
     * behaviour: the presented key replaces the main agent's key.
     * A payload that names a different agentId than the code's label
     * is refused, so a code minted for one agent cannot be spent by
     * another. The presented key rides in the payload's
     * phoenixPublicKey field, as it always has; publicKey is
     * accepted as the same value under the agent-neutral name.
     */
    private fun handlePair(payload: JsonObject, settings: AgtSettings): JsonObject {
        val code = payload.get("code")?.asString ?: ""
        val key = payload.get("phoenixPublicKey")?.asString
            ?: payload.get("publicKey")?.asString ?: ""
        val expectedCode = AgentTrust.storedPairingCode(settings)
        if (expectedCode.isEmpty() || code != expectedCode) {
            return fail("pairing code does not match")
        }
        if (DeviceIdentity.publicKeyBytesFromBase64(key) == null) {
            return fail("bad Phoenix public key")
        }
        val labelled = AgentTrust.storedPairingAgentId(settings)
        val named = payload.get("agentId")?.asString ?: ""
        if (labelled.isNotEmpty() && named.isNotEmpty() && named != labelled) {
            return fail("pairing code is for a different agent")
        }
        val agentId = labelled.ifEmpty { named }
        return if (agentId.isEmpty()) {
            store.updateSettings { current -> AgentTrust.pairAsMain(current, key) }
            JsonObject().apply {
                addProperty("paired", true)
                addProperty("agent", AgentTrust.MAIN_AGENT_ID)
                addProperty("devicePublicKey", identity.publicKeyBase64())
            }
        } else {
            var change: AgentTrust.Change? = null
            store.updateSettings { current ->
                val ch = AgentTrust.pairAsAgent(current, agentId, key)
                change = ch
                ch.settings ?: current
            }
            if (change?.settings == null) return fail(change?.error ?: "pairing refused")
            JsonObject().apply {
                addProperty("paired", true)
                addProperty("agent", agentId)
                addProperty("devicePublicKey", identity.publicKeyBase64())
            }
        }
    }

    private suspend fun execute(kind: String, payload: JsonObject, signer: AgentKey): JsonObject {
        return when (kind) {
            "command" -> {
                // Arbitrary shell runs as the app UID, so the
                // command job is MAIN only (remediation P0.1): an
                // AGENT signer gets no shell at all, because no
                // confinement inside one UID can be proven.
                if (!AgentOwnership.canRunCommand(AgentTrust.storedRole(signer))) {
                    return fail("command requires the main agent")
                }
                val command = payload.get("command")?.asString ?: ""
                // Even for MAIN, the working directory is confined
                // to the main agent's own workspace: a payload
                // workdir resolves inside that workspace and an
                // escape is refused, never run.
                val workspace = store.agentWorkspace(AgentTrust.MAIN_AGENT_ID)
                val requested = payload.get("workdir")?.asString
                val resolved = if (requested.isNullOrEmpty() || requested == "/root") {
                    workspace.home
                } else {
                    AgentWorkspace.resolveInside(workspace.root, requested)
                } ?: return fail("workdir is outside the main agent workspace")
                val run = linux.runOneShot(
                    command, resolved.absolutePath,
                    mapOf(
                        "HOME" to workspace.home.absolutePath,
                        "TMPDIR" to workspace.tmp.absolutePath
                    ),
                    120
                )
                // Command output is a job result, so it passes
                // the vault redactor before it is written back
                // (per-agent Vault rule 5): a command that prints
                // a secret cannot leak it through its own result.
                val values = vault.allValues()
                JsonObject().apply {
                    addProperty("exit", run.exitCode)
                    addProperty("stdout", SecretRedactor.redact(run.stdout, values).take(4000))
                    addProperty("stderr", SecretRedactor.redact(run.stderr, values).take(4000))
                }
            }
            "browser_watch" -> {
                val agent = AgentTrust.agentIdOf(signer)
                val action = payload.get("action")?.asString ?: "status"
                if (action !in setOf("start", "stop", "status", "login")) {
                    return fail("browser_watch action must be start, stop, status or login")
                }
                val url = payload.get("url")?.asString ?: ""
                if ((action == "start" || action == "login") && !(url.startsWith("https://") || url.startsWith("http://"))) {
                    return fail("browser_watch needs an http url")
                }
                val safeAgent = agent.replace(Regex("[^A-Za-z0-9_-]"), "")
                val safeUrl = url.replace("'", "")
                val env = mutableMapOf<String, String>()
                val command = when (action) {
                    "start" -> "agt-playwright watch start --agent $safeAgent --url '$safeUrl'"
                    "login" -> {
                        val userName = payload.get("usernameSecret")?.asString ?: ""
                        val passName = payload.get("passwordSecret")?.asString ?: ""
                        val userVal = vault.get(agent, userName) ?: return fail("username secret not found in signer vault")
                        val passVal = vault.get(agent, passName) ?: return fail("password secret not found in signer vault")
                        env["AGT_LOGIN_USERNAME"] = userVal
                        env["AGT_LOGIN_PASSWORD"] = passVal
                        val directCode = payload.get("code")?.asString ?: payload.get("otp")?.asString ?: payload.get("verificationCode")?.asString ?: ""
                        val codeName = payload.get("codeSecret")?.asString ?: ""
                        if (directCode.isNotBlank()) env["AGT_LOGIN_CODE"] = directCode else if (codeName.isNotBlank()) env["AGT_LOGIN_CODE"] = vault.get(agent, codeName) ?: ""
                        "agt-playwright watch login --agent $safeAgent --url '$safeUrl'"
                    }
                    else -> "agt-playwright watch $action --agent $safeAgent"
                }
                val workspace = store.agentWorkspace(AgentTrust.MAIN_AGENT_ID)
                env["HOME"] = workspace.home.absolutePath
                env["TMPDIR"] = workspace.tmp.absolutePath
                val run = linux.runOneShot(command, workspace.home.absolutePath, env, 180)
                val values = vault.allValues() + listOfNotNull(env["AGT_LOGIN_CODE"]?.takeIf { it.isNotBlank() })
                JsonObject().apply {
                    addProperty("agent", agent)
                    addProperty("action", action)
                    addProperty("exit", run.exitCode)
                    addProperty("stdout", SecretRedactor.redact(run.stdout, values).take(4000))
                    addProperty("stderr", SecretRedactor.redact(run.stderr, values).take(4000))
                }
            }
            "deploy" -> {
                // The deployment's owner is the verified signer,
                // never a payload field: ownership decides whose
                // vault its declared secrets come from. The
                // payload declares secret NAMES only; values are
                // never in a job, they are injected by the
                // supervisor from the owner's vault at start.
                val owner = AgentTrust.agentIdOf(signer)
                // Per-agent deploy quota (P0.9): refuse the new
                // work for the offending owner only, before any
                // directory or download is created.
                if (!AgentQuotas.canDeploy(store.loadDeployments(), owner)) {
                    return fail("deployment quota reached")
                }
                val secretNames = mutableListOf<String>()
                val secretsEl = payload.get("secrets")
                if (secretsEl != null && secretsEl.isJsonArray) {
                    for (el in secretsEl.asJsonArray) {
                        if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
                            val n = el.asString
                            if (VaultNames.isValidName(n)) secretNames.add(n)
                        }
                    }
                }
                val templateId = payload.get("template")?.asString
                val deployment = if (templateId != null) {
                    val template = Templates.byId(templateId)
                        ?: return fail("unknown template $templateId")
                    val name = payload.get("name")?.asString ?: template.name
                    deployEngine.createFromTemplate(
                        template, name, owner = owner, secrets = secretNames
                    )
                } else {
                    val git = payload.get("git")?.asString ?: return fail("deploy needs template or git")
                    val name = payload.get("name")?.asString ?: git.substringAfterLast("/").removeSuffix(".git")
                    val command = payload.get("command")?.asString ?: "python3 -m http.server 8080"
                    val port = payload.get("port")?.asInt ?: 0
                    deployEngine.createFromGit(
                        git, name, command, port, owner = owner, secrets = secretNames,
                        branch = payload.get("branch")?.asString ?: "",
                        autoDeploy = payload.get("autoDeploy")?.asBoolean ?: false,
                        gitPollSeconds = payload.get("gitPollSeconds")?.asInt
                            ?: DeploymentEngine.DEFAULT_GIT_POLL_SECONDS
                    )
                }
                supervisor.start(deployment)
                val result = JsonObject().apply {
                    addProperty("deploymentId", deployment.id)
                    addProperty("name", deployment.name)
                    // The stored status the supervisor derived, not
                    // an assertion: a fresh process is starting
                    // until it earns running by staying up.
                    addProperty(
                        "status",
                        store.loadDeployments()
                            .firstOrNull { it.id == deployment.id }?.status ?: "starting"
                    )
                }
                // Runtime provisioning (deploy platform, item
                // 13): report the runtime this deployment's own
                // files call for, and whether the host has it
                // provisioned, through the two paths that already
                // carry such facts: fields on this result, and a
                // note in the deployment's own log when the
                // runtime is missing. The deploy is never gated
                // on it: the deployment stands or falls on its
                // own start, and this report is how the missing
                // runtime becomes visible (and provisionable)
                // instead of surfacing as a dead process later.
                // Detection and the presence probe are both
                // best-effort here: a failure to look must never
                // fail a deploy that already landed.
                val detected = try {
                    com.novainc.agt.deploy.RuntimeDetector.detect(
                        store.deploymentDir(deployment.id)
                    )
                } catch (e: Exception) {
                    null
                }
                if (detected != null && detected.runtime != "unknown") {
                    val present = try {
                        runtimes.isPresent(detected.runtime)
                    } catch (e: Exception) {
                        false
                    }
                    result.addProperty("runtime", detected.runtime)
                    result.addProperty("runtimePresent", present)
                    if (!present) {
                        supervisor.noteLog(
                            deployment.id,
                            "detected runtime ${detected.runtime} " +
                                "(from ${detected.evidence}) is not " +
                                "provisioned on this host"
                        )
                    }
                }
                result
            }
            "restart" -> {
                val id = payload.get("deploymentId")?.asString ?: return fail("deploymentId missing")
                // Ownership gate (P0.1, P0.5): a missing deployment
                // and another agent's deployment answer identically,
                // so ids are not an oracle.
                val d = store.loadDeployments().firstOrNull { it.id == id }
                if (d == null || !AgentOwnership.canAccess(
                        AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer), d
                    )
                ) {
                    return fail("no such deployment")
                }
                supervisor.restart(
                    d, AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer)
                ) ?: return fail("no such deployment")
                JsonObject().apply {
                    addProperty(
                        "status",
                        store.loadDeployments()
                            .firstOrNull { it.id == id }?.status ?: "starting"
                    )
                }
            }
            "stop" -> {
                val id = payload.get("deploymentId")?.asString ?: return fail("deploymentId missing")
                val d = store.loadDeployments().firstOrNull { it.id == id }
                if (d == null || !AgentOwnership.canAccess(
                        AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer), d
                    )
                ) {
                    return fail("no such deployment")
                }
                if (!supervisor.stop(
                        id, AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer)
                    )
                ) {
                    return fail("no such deployment")
                }
                JsonObject().apply { addProperty("status", "stopped") }
            }
            "profile_set" -> {
                // Define one environment profile's values on a
                // deployment the signer may access (deploy
                // platform, item 8). Same ownership gate as stop
                // and restart: a missing, soft-deleted or foreign
                // deployment answers identically. The result
                // carries the profile name and its key NAMES
                // only: profile values, like secret values, never
                // ride in a job result.
                val id = payload.get("deploymentId")?.asString ?: return fail("deploymentId missing")
                val d = store.loadDeployments().firstOrNull { it.id == id }
                if (d == null || d.deletedAt != null || !AgentOwnership.canAccess(
                        AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer), d
                    )
                ) {
                    return fail("no such deployment")
                }
                val profile = payload.get("profile")?.asString
                    ?: return fail("profile missing")
                if (!EnvProfiles.isValidName(profile)) {
                    return fail("bad profile name")
                }
                val values = LinkedHashMap<String, String>()
                val valuesEl = payload.get("values")
                if (valuesEl != null && valuesEl.isJsonObject) {
                    for ((k, v) in valuesEl.asJsonObject.entrySet()) {
                        if (v.isJsonPrimitive && v.asJsonPrimitive.isString) {
                            values[k] = v.asString
                        }
                    }
                }
                val updated = deployEngine.setProfile(id, profile, values)
                    ?: return fail("no such deployment")
                JsonObject().apply {
                    addProperty("deploymentId", id)
                    addProperty("profile", profile)
                    val keys = com.google.gson.JsonArray()
                    EnvProfiles.valuesOf(updated, profile).keys.sorted()
                        .forEach { keys.add(it) }
                    add("keys", keys)
                    addProperty(
                        "active",
                        EnvProfiles.storedActiveProfile(updated) == profile
                    )
                    addProperty(
                        "status",
                        store.loadDeployments()
                            .firstOrNull { it.id == id }?.status ?: "stopped"
                    )
                }
            }
            "profile_switch" -> {
                // Switch a deployment's active environment
                // profile (item 8). The switch is recorded on
                // the deployment record with the VERIFIED SIGNER
                // as its source, never a payload field; a running
                // deployment restarts onto the new values, a
                // stopped one picks them up on its next start.
                // An unknown or invalid profile is refused by
                // the engine before anything is saved, and the
                // refusal is the result.
                val id = payload.get("deploymentId")?.asString ?: return fail("deploymentId missing")
                val d = store.loadDeployments().firstOrNull { it.id == id }
                if (d == null || d.deletedAt != null || !AgentOwnership.canAccess(
                        AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer), d
                    )
                ) {
                    return fail("no such deployment")
                }
                val profile = payload.get("profile")?.asString ?: ""
                val updated = try {
                    deployEngine.switchProfile(
                        id, profile, AgentTrust.agentIdOf(signer)
                    )
                } catch (e: IllegalArgumentException) {
                    return fail(e.message ?: "profile switch refused")
                } ?: return fail("no such deployment")
                JsonObject().apply {
                    addProperty("deploymentId", id)
                    addProperty(
                        "profile", EnvProfiles.storedActiveProfile(updated)
                    )
                    addProperty(
                        "status",
                        store.loadDeployments()
                            .firstOrNull { it.id == id }?.status ?: "stopped"
                    )
                }
            }
            "group_create" -> {
                // Create an instance group (deploy platform, item
                // 12): several deployments fronted by one local
                // balancer on the group's public port. The
                // group's owner is the verified signer, never a
                // payload field, and every named instance passes
                // the ownership gate inside the group service: a
                // missing, soft-deleted or foreign deployment
                // answers "no such deployment", exactly as the
                // other deployment jobs answer. The result
                // carries the group's name, slug, public port and
                // instance list as recorded.
                val name = payload.get("group")?.asString
                    ?: return fail("group missing")
                val portEl = payload.get("publicPort")
                val publicPort = if (portEl != null && portEl.isJsonPrimitive &&
                    portEl.asJsonPrimitive.isNumber
                ) {
                    portEl.asInt
                } else {
                    0
                }
                val ids = mutableListOf<String>()
                val idsEl = payload.get("instances")
                if (idsEl != null && idsEl.isJsonArray) {
                    for (el in idsEl.asJsonArray) {
                        if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
                            ids.add(el.asString)
                        }
                    }
                }
                when (val outcome = groups.create(
                    name, publicPort, ids,
                    AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer)
                )) {
                    is GroupOutcome.Refused -> fail(outcome.reason)
                    is GroupOutcome.Done -> groupResult(outcome.group)
                }
            }
            "group_add_instance" -> {
                // Add one instance to a group the signer may
                // access; the instance passes the same gate as
                // every deployment job (item 12).
                val name = payload.get("group")?.asString
                    ?: return fail("group missing")
                val id = payload.get("deploymentId")?.asString
                    ?: return fail("deploymentId missing")
                when (val outcome = groups.addInstance(
                    name, id,
                    AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer)
                )) {
                    is GroupOutcome.Refused -> fail(outcome.reason)
                    is GroupOutcome.Done -> groupResult(outcome.group)
                }
            }
            "group_remove_instance" -> {
                // Remove one instance from a group the signer
                // may access (item 12). The group record keeps
                // the removal (membership, time, source) and the
                // instance's own log keeps the note.
                val name = payload.get("group")?.asString
                    ?: return fail("group missing")
                val id = payload.get("deploymentId")?.asString
                    ?: return fail("deploymentId missing")
                when (val outcome = groups.removeInstance(
                    name, id,
                    AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer)
                )) {
                    is GroupOutcome.Refused -> fail(outcome.reason)
                    is GroupOutcome.Done -> groupResult(outcome.group)
                }
            }
            "group_delete" -> {
                // Delete a group the signer may access (item
                // 12): the record goes, its balancer stops, and
                // the instances keep running under their own
                // addresses, untouched.
                val name = payload.get("group")?.asString
                    ?: return fail("group missing")
                when (val outcome = groups.deleteGroup(
                    name,
                    AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer)
                )) {
                    is GroupOutcome.Refused -> fail(outcome.reason)
                    is GroupOutcome.Done -> JsonObject().apply {
                        addProperty("group", outcome.group.name)
                        addProperty("deleted", true)
                    }
                }
            }
            "macro_define" -> {
                // Define a desktop macro pad button (deploy
                // platform, item 31). Defining a button is the
                // main agent's act alone, at the same trust
                // level as addon_install: a macro is a stored
                // shell command, so an admitted agent can run
                // the macros it may access and can never write
                // one. The record's creator is the verified
                // signer, never a payload field. Validation
                // (name shape, icon in the vocabulary, command
                // present and within its cap) runs inside the
                // service and refuses whole.
                if (AgentTrust.storedRole(signer) != AgentKey.ROLE_MAIN) {
                    return fail("macro_define requires the main agent")
                }
                val name = payload.get("macro")?.asString
                    ?: return fail("macro missing")
                val icon = payload.get("icon")?.asString
                    ?: Macros.DEFAULT_ICON
                val command = payload.get("command")?.asString
                    ?: return fail("command missing")
                when (val outcome = macros.define(
                    name, icon, command, AgentTrust.agentIdOf(signer)
                )) {
                    is MacroOutcome.Refused -> fail(outcome.reason)
                    is MacroOutcome.Done -> macroResult(outcome.macro)
                    is MacroOutcome.Listed -> fail("unexpected macro outcome")
                }
            }
            "macro_delete" -> {
                // Delete a macro pad button: same main agent
                // gate as macro_define. The record goes and its
                // run log goes with it; a macro with a run in
                // flight refuses until the run settles.
                if (AgentTrust.storedRole(signer) != AgentKey.ROLE_MAIN) {
                    return fail("macro_delete requires the main agent")
                }
                val name = payload.get("macro")?.asString
                    ?: return fail("macro missing")
                when (val outcome = macros.delete(name)) {
                    is MacroOutcome.Refused -> fail(outcome.reason)
                    is MacroOutcome.Done -> JsonObject().apply {
                        addProperty("macro", outcome.macro.name)
                        addProperty("deleted", true)
                    }
                    is MacroOutcome.Listed -> fail("unexpected macro outcome")
                }
            }
            "macro_run" -> {
                // Run one macro (item 31), behind the same
                // ownership gate as stop and restart, applied
                // inside the service: a missing macro and
                // another agent's macro answer identically. A
                // run answers with its real exit code and the
                // output tail; a macro already running refuses
                // the second run with that reason.
                val name = payload.get("macro")?.asString
                    ?: return fail("macro missing")
                when (val outcome = macros.run(
                    name,
                    AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer)
                )) {
                    is MacroRunOutcome.Refused -> fail(outcome.reason)
                    is MacroRunOutcome.StartFailed -> fail(outcome.reason)
                    is MacroRunOutcome.Ran -> JsonObject().apply {
                        addProperty("macro", outcome.macro.name)
                        addProperty("exit", outcome.exitCode)
                        addProperty("output", outcome.tail)
                    }
                }
            }
            "macro_list" -> {
                // The macros this signer may see (item 31):
                // the ownership gate applied per record inside
                // the service, so the main agent lists every
                // macro and an admitted agent lists only its
                // own.
                when (val outcome = macros.list(
                    AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer)
                )) {
                    is MacroOutcome.Refused -> fail(outcome.reason)
                    is MacroOutcome.Done -> fail("unexpected macro outcome")
                    is MacroOutcome.Listed -> JsonObject().apply {
                        val arr = com.google.gson.JsonArray()
                        outcome.macros.forEach { arr.add(macroResult(it)) }
                        add("macros", arr)
                    }
                }
            }
            "xfce_session" -> {
                // Scoped viewer road: admitted agent reads own
                // permanent XFCE link and status, main reads any,
                // peer and unknown refused. Signer identity decides,
                // payload naming grants nothing.
                val decision = XfceSessionAccess.decide(
                    AgentTrust.agentIdOf(signer),
                    AgentTrust.storedRole(signer),
                    payloadText(payload, "agent")
                )
                val target = decision.agent
                    ?: return fail(decision.error ?: "xfce session refused")
                val xfceState = java.io.File(
                    java.io.File(addons.addonsDir, "xfce"), "state"
                )
                fun readJson(file: java.io.File): JsonObject? = try {
                    if (!file.isFile) null else
                        com.google.gson.JsonParser.parseString(
                            file.readText(Charsets.UTF_8)
                        ).takeIf { it.isJsonObject }?.asJsonObject
                } catch (e: Exception) { null }
                var token: String? = null
                val mirror = java.io.File(
                    java.io.File(addons.addonsDir.parentFile, "home"),
                    ".agt-xfce-links.json"
                )
                for (file in listOf(
                    java.io.File(xfceState, "agt-xfce-links.json"), mirror
                )) {
                    val links = readJson(file) ?: continue
                    val value = links.get(target)
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                        ?.asString
                    if (!value.isNullOrEmpty() && "/" !in value) {
                        token = value; break
                    }
                }
                val byAgent = readJson(
                    java.io.File(java.io.File(xfceState, "by-agent"), "$target.json")
                )
                if (token == null) {
                    token = byAgent?.get("token")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                        ?.asString?.takeIf { it.isNotEmpty() && "/" !in it }
                }
                var live = false
                if (token != null) {
                    val session = readJson(
                        java.io.File(java.io.File(xfceState, "sessions"), "$token.json")
                    )
                    val sessionAgent = session?.get("agent")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                        ?.asString
                    val pid = session?.get("pid")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                        ?.asLong
                    live = session != null &&
                        (sessionAgent == null || sessionAgent == target) &&
                        pid != null && java.io.File("/proc/$pid").exists()
                }
                val occupancy = readJson(java.io.File(xfceState, "occupancy.json"))
                val holder = occupancy?.get("agent")
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString ?: ""
                JsonObject().apply {
                    addProperty("agent", target)
                    addProperty("live", live)
                    addProperty("waiting", !live)
                    addProperty("occupancyHolder", holder)
                    addProperty("holdsRoom", holder == target)
                    if (token != null) {
                        addProperty(
                            "viewerLink",
                            "https://x-agt.novamail.store/$token"
                        )
                    } else {
                        addProperty("viewerLink", "")
                        addProperty(
                            "note",
                            "no permanent viewer link minted yet, start your xfce session once"
                        )
                    }
                }
            }
            "deployments_list" -> {
                // Own deployments only, main all, peer and unknown
                // see none of another agent work. Signer decides,
                // payload naming grants nothing. Own environment
                // returns complete to its verified owner.
                val visible = AgentLogAccess.visible(
                    AgentTrust.agentIdOf(signer),
                    AgentTrust.storedRole(signer),
                    store.loadDeployments()
                )
                val arr = com.google.gson.JsonArray()
                for (d in visible) {
                    arr.add(JsonObject().apply {
                        addProperty("id", d.id)
                        addProperty("name", d.name)
                        addProperty("kind", d.kind)
                        addProperty("status", supervisor.displayStatus(d))
                        addProperty("port", d.port)
                        addProperty("slug", d.slug)
                        addProperty("owner", AgentOwnership.ownerOf(d))
                        addProperty("command", d.command)
                        val env = JsonObject()
                        for ((k, v) in d.env) env.addProperty(k, v)
                        add("env", env)
                    })
                }
                JsonObject().apply {
                    add("deployments", arr)
                    addProperty("count", visible.size)
                }
            }
            "logs" -> {
                // Own log complete and unredacted, including own
                // secret values the owner placed there. Peer,
                // unknown and missing answer identically. Main
                // admin reads any. Offset and limit only page
                // the complete text.
                val id = payload.get("deploymentId")?.asString ?: return fail("deploymentId missing")
                val d = store.loadDeployments().firstOrNull { it.id == id }
                if (d == null || !AgentOwnership.canAccess(
                        AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer), d
                    )
                ) {
                    return fail("no such deployment")
                }
                fun intField(name: String): Int {
                    val el = payload.get(name)
                    return if (el != null && el.isJsonPrimitive &&
                        el.asJsonPrimitive.isNumber
                    ) el.asInt else 0
                }
                val completeLog = supervisor.readLogComplete(id)
                val tailLines = intField("tailLines")
                val page = if (tailLines > 0 && intField("offset") == 0) {
                    AgentLogAccess.tail(completeLog, tailLines)
                } else {
                    AgentLogAccess.page(
                        completeLog, intField("offset"), intField("limit")
                    )
                }
                JsonObject().apply {
                    addProperty("deploymentId", id)
                    addProperty("logs", page.text)
                    addProperty("offset", page.offset)
                    addProperty("totalChars", page.totalChars)
                    addProperty("nextOffset", page.nextOffset)
                    addProperty("complete", page.nextOffset < 0)
                    addProperty("followOffset", page.totalChars)
                }
            }
            "remove" -> {
                val id = payload.get("deploymentId")?.asString ?: return fail("deploymentId missing")
                val d = store.loadDeployments().firstOrNull { it.id == id }
                if (d == null || !AgentOwnership.canAccess(
                        AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer), d
                    )
                ) {
                    return fail("no such deployment")
                }
                deployEngine.delete(id)
                // The desk has no deployments collection in this
                // stage (its schema is hosts, jobs and feature
                // specs), so there is no remote deployment row to
                // delete here: the local delete is the whole act,
                // and the dormant Supabase sync that used to
                // reconcile ghost rows no longer runs.
                JsonObject().apply { addProperty("removed", true) }
            }
            "deploy_hook" -> {
                // The webhook and pipeline hook receiver. The app
                // serves no inbound HTTP listener of its own, so a
                // GitHub or GitLab webhook, or an external
                // pipeline's deploy call, reaches the phone as a
                // job on this signed plane, forwarded by Phoenix
                // or the pipeline integration. The job's signature
                // is the plane's own gate; the payload's hook
                // token is the second, narrower gate: it is scoped
                // to this one deployment and the deploy action
                // only, it lives on the record as a hash alone,
                // and a wrong, stale or cross-deployment token
                // does nothing but leave its refusal in the
                // deployment's log.
                val id = payload.get("deploymentId")?.asString
                    ?: return fail("deploymentId missing")
                val d = store.loadDeployments().firstOrNull { it.id == id }
                if (d == null || d.deletedAt != null || !AgentOwnership.canAccess(
                        AgentTrust.agentIdOf(signer), AgentTrust.storedRole(signer), d
                    )
                ) {
                    return fail("no such deployment")
                }
                if (d.kind != "git") return fail("deployment is not a git deployment")
                val token = payload.get("token")?.asString
                if (!com.novainc.agt.deploy.HookTokens.verify(
                        token, DeploymentEngine.storedHookTokenHash(d)
                    )
                ) {
                    supervisor.noteLog(
                        id, "deploy hook refused: the presented token does not verify"
                    )
                    return fail("hook token refused")
                }
                val source = com.novainc.agt.deploy.DeployTriggers.hookSourceName(
                    d, payload.get("provider")?.asString
                )
                val wasRunning = supervisor.displayStatus(d) == "running"
                deployEngine.redeployGit(d, startAfter = wasRunning)
                val now = System.currentTimeMillis()
                val head = payload.get("sha")?.asString
                val list = store.loadDeployments()
                val fresh = list.firstOrNull { it.id == id }
                if (fresh != null) {
                    store.saveDeployments(list.map {
                        if (it.id == id) {
                            com.novainc.agt.deploy.DeployTriggers.recordTrigger(
                                it, source, now, head
                            )
                        } else {
                            it
                        }
                    })
                }
                supervisor.noteLog(id, "redeployed by $source")
                JsonObject().apply {
                    addProperty("deploymentId", id)
                    addProperty("trigger", source)
                    addProperty(
                        "status",
                        store.loadDeployments()
                            .firstOrNull { it.id == id }?.status ?: "starting"
                    )
                }
            }
            "firebase_token" -> {
                val token = payload.get("token")?.asString ?: return fail("token missing")
                store.updateSettings { s -> s.copy(firebaseToken = token) }
                onFirebaseTokenSaved?.invoke()
                JsonObject().apply { addProperty("saved", true) }
            }
            "agent_add" -> {
                // Admitting a new trusted agent is the main agent's
                // act alone: AgentTrust refuses any other signer,
                // so an admitted agent can never admit another.
                val agentId = payload.get("agentId")?.asString ?: return fail("agentId missing")
                val key = payload.get("publicKey")?.asString ?: return fail("publicKey missing")
                var change: AgentTrust.Change? = null
                store.updateSettings { current ->
                    val ch = AgentTrust.applyAgentAdd(current, signer, agentId, key)
                    change = ch
                    ch.settings ?: current
                }
                if (change?.settings == null) return fail(change?.error ?: "agent_add refused")
                JsonObject().apply {
                    addProperty("added", true)
                    addProperty("addedAgent", agentId)
                }
            }
            "agent_revoke" -> {
                // Same gate as agent_add, and the main agent's own
                // entry is unrevocable inside AgentTrust.
                val agentId = payload.get("agentId")?.asString ?: return fail("agentId missing")
                var change: AgentTrust.Change? = null
                store.updateSettings { current ->
                    val ch = AgentTrust.applyAgentRevoke(current, signer, agentId)
                    change = ch
                    ch.settings ?: current
                }
                if (change?.settings == null) return fail(change?.error ?: "agent_revoke refused")
                // Revocation ends the agent's access whole: its
                // vault is wiped with its trust (per-agent Vault
                // rule 0), so a revoked agent leaves no secrets
                // behind on the phone.
                vault.wipe(agentId)
                JsonObject().apply {
                    addProperty("revoked", true)
                    addProperty("revokedAgent", agentId)
                }
            }
            "secret_set" -> {
                // Write one secret into the SIGNER's own vault.
                // The vault is chosen by the verified signature,
                // never by the payload: an agent can only ever
                // write its own vault, and the result carries the
                // name and a stored flag, never the value.
                val name = payload.get("name")?.asString ?: return fail("name missing")
                val value = payload.get("value")?.asString ?: return fail("value missing")
                if (!VaultNames.isValidName(name)) return fail("bad secret name")
                val me = AgentTrust.agentIdOf(signer)
                if (!vault.set(me, name, value)) return fail("secret not stored")
                JsonObject().apply {
                    addProperty("stored", true)
                    addProperty("name", name)
                }
            }
            "secret_list" -> {
                // The NAMES in the signer's own vault. There is
                // deliberately no variant that names another
                // agent: an agent cannot even learn what names
                // live in someone else's vault.
                val me = AgentTrust.agentIdOf(signer)
                val arr = com.google.gson.JsonArray()
                for (n in vault.names(me)) arr.add(n)
                JsonObject().apply { add("names", arr) }
            }
            "secret_delete" -> {
                // Delete one secret from the signer's own vault.
                val name = payload.get("name")?.asString ?: return fail("name missing")
                val me = AgentTrust.agentIdOf(signer)
                if (!vault.delete(me, name)) return fail("no such secret")
                JsonObject().apply {
                    addProperty("deleted", true)
                    addProperty("name", name)
                }
            }
            "addon_list" -> {
                // The public list: ANY verified agent may read
                // what is installed. The registry is a shared
                // space by the owner's order: listing is open to
                // everyone admitted, installing is not (see
                // addon_install). The result is the registry
                // itself, so any agent asked "what is installed"
                // answers with the same list Phoenix would give.
                val arr = com.google.gson.JsonArray()
                for (inst in addons.list()) arr.add(AddonManifest.installedToJson(inst))
                JsonObject().apply { add("addons", arr) }
            }
            "addon_install" -> {
                // Installing an add-on is the main agent's act
                // alone, at the same trust level as agent_add:
                // an admitted agent can use every add-on on the
                // phone and can never put one there. The payload
                // carries the package url and its sha256 pin; the
                // signature over that payload is what makes the
                // pin trustworthy.
                if (AgentTrust.storedRole(signer) != AgentKey.ROLE_MAIN) {
                    return fail("addon_install requires the main agent")
                }
                val url = payload.get("url")?.asString ?: return fail("url missing")
                val sha = payload.get("sha256")?.asString ?: return fail("sha256 missing")
                try {
                    val installed = addons.installFromUrl(
                        url, sha, AgentTrust.agentIdOf(signer)
                    )
                    JsonObject().apply {
                        addProperty("installed", true)
                        addProperty("id", installed.manifest.id)
                        addProperty("name", installed.manifest.name)
                        addProperty("version", installed.manifest.version)
                    }
                } catch (e: Exception) {
                    fail(e.message ?: "add-on install failed")
                }
            }
            "addon_remove" -> {
                // Same gate as addon_install: removal is the main
                // agent's act alone.
                if (AgentTrust.storedRole(signer) != AgentKey.ROLE_MAIN) {
                    return fail("addon_remove requires the main agent")
                }
                val id = payload.get("id")?.asString ?: return fail("id missing")
                if (!addons.remove(id)) return fail("no such add-on")
                JsonObject().apply {
                    addProperty("removed", true)
                    addProperty("id", id)
                }
            }
            "runtime_list" -> {
                // The provisioned runtimes: ANY verified agent
                // may read what the host carries (the addon_list
                // discipline: listing is open, installing is
                // not). Each record rides with its live presence,
                // probed at this moment by the manager: the
                // record says what was proven at install, the
                // present flag says whether the runtime still
                // answers now, so a runtime whose files were
                // lost never coasts on its paperwork.
                val arr = com.google.gson.JsonArray()
                for (rec in runtimes.list()) {
                    val obj = RuntimeRecords.recordToJson(rec)
                    val present = try {
                        runtimes.isPresent(rec.name)
                    } catch (e: Exception) {
                        false
                    }
                    obj.addProperty("present", present)
                    arr.add(obj)
                }
                JsonObject().apply { add("runtimes", arr) }
            }
            "runtime_install" -> {
                // Installing a runtime is the main agent's act
                // alone, at the same trust level as addon_install:
                // a runtime is executable code every deployment
                // on the phone may end up running, so an admitted
                // agent can use every provisioned runtime and can
                // never put one there. The payload carries the
                // runtime name (RuntimeDetector's vocabulary),
                // the payload url and its sha256 pin; the
                // signature over that payload is what makes the
                // pin trustworthy, and the manager verifies the
                // pin before anything is unpacked and probes the
                // staged tree before anything is installed.
                if (AgentTrust.storedRole(signer) != AgentKey.ROLE_MAIN) {
                    return fail("runtime_install requires the main agent")
                }
                val name = payload.get("runtime")?.asString
                    ?: return fail("runtime missing")
                val url = payload.get("url")?.asString ?: return fail("url missing")
                val sha = payload.get("sha256")?.asString ?: return fail("sha256 missing")
                try {
                    val rec = runtimes.install(
                        name, url, sha, AgentTrust.agentIdOf(signer)
                    )
                    JsonObject().apply {
                        addProperty("installed", true)
                        addProperty("runtime", rec.name)
                        addProperty("version", rec.version)
                    }
                } catch (e: Exception) {
                    fail(e.message ?: "runtime install failed")
                }
            }
            "runtime_remove" -> {
                // Same gate as runtime_install: removal is the
                // main agent's act alone. An unknown runtime name
                // and a runtime that is not installed answer with
                // their own refusals, and neither reveals anything
                // about any other runtime.
                if (AgentTrust.storedRole(signer) != AgentKey.ROLE_MAIN) {
                    return fail("runtime_remove requires the main agent")
                }
                val name = payload.get("runtime")?.asString
                    ?: return fail("runtime missing")
                if (!RuntimeCatalog.isKnown(name)) {
                    return fail("unknown runtime $name")
                }
                if (!runtimes.remove(name)) return fail("no such runtime")
                JsonObject().apply {
                    addProperty("removed", true)
                    addProperty("runtime", name)
                }
            }
            "dashboard_password" -> {
                // Setting the dashboard password is the main
                // agent's act alone, at the same trust level
                // as addon_install: the password gates the
                // dashboard the tunnel exposes, so an admitted
                // agent can never choose it. The payload's
                // password arrives once over this signed job
                // plane and runs straight through the password
                // chain in the dashboard store: only the
                // chain's output (salt, iteration count, final
                // encoded hash) is kept, and the result carries
                // a set flag, never the password.
                if (AgentTrust.storedRole(signer) != AgentKey.ROLE_MAIN) {
                    return fail("dashboard_password requires the main agent")
                }
                val password = payload.get("password")?.asString
                    ?: return fail("password missing")
                if (password.isBlank()) return fail("password missing")
                dashboard.setPassword(password)
                JsonObject().apply {
                    addProperty("set", true)
                }
            }
            "install_progress" -> {
                // Installation progress (deploy platform,
                // item 20): ANY verified agent may read it,
                // the addon_list discipline (listing is open,
                // installing is not). The result is the
                // progress store's retained records in its
                // read order: live installs first, then the
                // recent ones, each with its stages and an
                // honest percent only where a real denominator
                // exists.
                InstallProgress.resultJson(installProgress.list())
            }
            "update_all" -> {
                // Update all (deploy platform, item 21): the
                // main agent's act alone, at the same trust
                // level as addon_install, because the walk
                // installs add-on and runtime payloads and
                // redeploys deployments. The walk decides
                // every item from on device information only
                // and reports the full per item list: updated,
                // already current, not checkable with the
                // reason, or failed with the reason. One
                // item's failure never stops the rest, and the
                // walk itself does not fail the job.
                if (AgentTrust.storedRole(signer) != AgentKey.ROLE_MAIN) {
                    return fail("update_all requires the main agent")
                }
                val report = updates.runAll(AgentTrust.agentIdOf(signer))
                UpdateAll.resultJson(report)
            }
            "addon_candidates_set" -> {
                // Writing the add-on candidate registry is
                // the main agent's act alone, at the same
                // trust level as addon_install: the registry
                // is what the update all walk installs from,
                // so an admitted agent can never stock it.
                // The payload carries the full candidate list
                // and the write is all or nothing: every
                // entry is validated first (a non blank id,
                // version and https url, a sha256 of exactly
                // 64 hex characters, no duplicate id), and
                // one bad entry refuses the whole write with
                // the entry and the reason named, changing
                // nothing on disk. An empty list is valid and
                // clears the registry. What is stored is
                // exactly what this signed job sent, validated;
                // the writer fetches nothing and invents
                // nothing.
                if (AgentTrust.storedRole(signer) != AgentKey.ROLE_MAIN) {
                    return fail("addon_candidates_set requires the main agent")
                }
                val arr = payload.get("addons")
                    ?.takeIf { it.isJsonArray }?.asJsonArray
                    ?: return fail("addons missing")
                val entries = ArrayList<AddonCandidateEntry>()
                for (el in arr) {
                    if (!el.isJsonObject) {
                        return fail("candidate entry is not an object")
                    }
                    val obj = el.asJsonObject
                    entries += AddonCandidateEntry(
                        id = payloadText(obj, "id"),
                        version = payloadText(obj, "version"),
                        url = payloadText(obj, "url"),
                        sha256 = payloadText(obj, "sha256")
                    )
                }
                val problem = AddonCandidates.validate(entries)
                if (problem != null) return fail(problem)
                try {
                    candidates.replace(entries)
                } catch (e: Exception) {
                    return fail(
                        e.message ?: "candidate registry write failed"
                    )
                }
                JsonObject().apply {
                    addProperty("set", true)
                    addProperty("count", entries.size)
                }
            }
            "addon_candidates_list" -> {
                // The candidate registry as stored: ANY
                // verified agent may read it, the addon_list
                // discipline (listing is open, writing is
                // not). The result is the registry itself, in
                // stored order, so any agent asked what
                // candidates the phone carries answers with
                // the same list the update all walk reads.
                AddonCandidates.resultJson(candidates.read())
            }
            "usb_list", "usb_permission", "usb_files", "usb_copy",
            "sd_list", "sd_files", "sd_search", "sd_biggest", "sd_copy",
            "sd_mkdir", "sd_rename", "sd_delete",
            "ram_free", "ram_state", "ram_wake", "ram_protect",
            "pc_status", "pc_pair_begin", "pc_pair_status",
            "pc_files_list", "pc_files_read", "pc_files_write",
            "pc_files_search", "pc_files_delete", "pc_terminal",
            "pc_programs", "pc_program_stop", "pc_usb", "pc_tools",
            "pc_root_status", "pc_root_begin", "pc_root_step",
            "pc_approvals", "pc_approval_decide", "pc_unpair",
            "pc_computers", "pc_select", "pc_rename", "pc_power",
            "pc_audit", "pc_revoke", "pc_hosting",
            "mesh_identity", "mesh_hello", "mesh_greet_all",
            "mesh_family", "mesh_peers", "mesh_peer_trust",
            "mesh_family_name", "mesh_workload_declare",
            "mesh_workload_move", "mesh_trust_set",
            "mesh_envelope_verify", "mesh_envelope_check" -> {
                if (AgentTrust.storedRole(signer) != AgentKey.ROLE_MAIN) {
                    fail("device jobs are main only")
                } else {
                    deviceJobs?.invoke(kind, payload)
                        ?: fail("device services are not wired")
                }
            }
            else -> fail("unknown job kind $kind")
        }
    }

    private fun summarize(kind: String, result: JsonObject): String {
        if (result.has("error")) return result.get("error").asString
        return when (kind) {
            "command" -> "exit ${result.get("exit")?.asInt}"
            "deploy" -> "deployed ${result.get("name")?.asString}"
            "deploy_hook" -> "redeployed by ${result.get("trigger")?.asString ?: "deploy hook"}"
            "restart" -> "restarted"
            "stop" -> "stopped"
            "profile_set" -> "profile ${result.get("profile")?.asString ?: ""} set"
            "profile_switch" -> "profile switched to " +
                (result.get("profile")?.asString?.ifEmpty { "none" } ?: "none")
            "group_create" -> "group created: ${result.get("group")?.asString ?: ""}"
            "group_add_instance" -> "instance added to ${result.get("group")?.asString ?: ""}"
            "group_remove_instance" -> "instance removed from ${result.get("group")?.asString ?: ""}"
            "group_delete" -> "group deleted: ${result.get("group")?.asString ?: ""}"
            "macro_define" -> "macro defined: ${result.get("macro")?.asString ?: ""}"
            "macro_delete" -> "macro deleted: ${result.get("macro")?.asString ?: ""}"
            "macro_run" -> "macro ran: ${result.get("macro")?.asString ?: ""} " +
                "exit ${result.get("exit")?.asInt}"
            "macro_list" -> "macros listed"
            "xfce_session" -> "xfce session read"
            "deployments_list" -> "deployments listed"
            "logs" -> "logs pulled"
            "remove" -> "removed"
            "firebase_token" -> "token saved"
            "agent_add" -> "agent added"
            "agent_revoke" -> "agent revoked"
            "secret_set" -> "secret stored"
            "secret_list" -> "secret names listed"
            "secret_delete" -> "secret deleted"
            "addon_list" -> "add-ons listed"
            "addon_install" -> "add-on installed: ${result.get("id")?.asString ?: ""}"
            "addon_remove" -> "add-on removed"
            "runtime_list" -> "runtimes listed"
            "runtime_install" -> "runtime installed: " +
                "${result.get("runtime")?.asString ?: ""} " +
                (result.get("version")?.asString ?: "")
            "runtime_remove" -> "runtime removed: ${result.get("runtime")?.asString ?: ""}"
            "dashboard_password" -> "dashboard password set"
            "install_progress" -> "install progress listed"
            "addon_candidates_set" -> "add-on candidates set: " +
                "${result.get("count")?.asInt ?: 0}"
            "addon_candidates_list" -> "add-on candidates listed"
            "usb_list" -> "usb devices listed"
            "usb_permission" -> "usb permission asked"
            "usb_files", "sd_list", "sd_files" -> "storage files listed"
            "usb_copy", "sd_copy" -> "file copied"
            "sd_search" -> "card searched"
            "sd_biggest" -> "biggest card files listed"
            "sd_mkdir" -> "folder created on card"
            "sd_rename" -> "card entry renamed"
            "sd_delete" -> "card entry deleted"
            "ram_free" -> "ram relief ran"
            "ram_state" -> "ram state listed"
            "ram_wake" -> "deployment waking"
            "ram_protect" -> "protection updated"
            "pc_status" -> "paired computer status read"
            "pc_pair_begin" -> "computer pairing begun"
            "pc_pair_status" -> "computer pairing checked"
            "pc_files_list" -> "computer files listed"
            "pc_files_read" -> "computer file read"
            "pc_files_write" -> "computer file written"
            "pc_files_search" -> "computer files searched"
            "pc_files_delete" -> "computer file deleted"
            "pc_terminal" -> "computer terminal ran"
            "pc_programs" -> "computer programs listed"
            "pc_program_stop" -> "computer program stop sent"
            "pc_usb" -> "computer usb devices listed"
            "pc_tools" -> "computer tools checked"
            "pc_root_status" -> "root ceremony status read"
            "pc_root_begin" -> "root ceremony begun"
            "pc_root_step" -> "root ceremony step sent"
            "pc_approvals" -> "computer approvals listed"
            "pc_approval_decide" -> "computer approval decided"
            "pc_unpair" -> "computer unpaired"
            "pc_computers" -> "paired computers listed"
            "pc_select" -> "computer picked for work"
            "pc_rename" -> "computer renamed"
            "pc_power" -> "computer power action sent"
            "pc_audit" -> "computer audit log read"
            "pc_hosting" -> "computer hosting section operated"
            "pc_revoke" -> "computer pair revoked"
            "update_all" -> "update all: " +
                "${result.get("updated")?.asInt ?: 0} updated, " +
                "${result.get("alreadyCurrent")?.asInt ?: 0} current, " +
                "${result.get("notCheckable")?.asInt ?: 0} not checkable, " +
                "${result.get("failed")?.asInt ?: 0} failed"
            else -> kind
        }
    }

    companion object {
        /**
         * Canonical JSON: keys sorted recursively, no whitespace. Phoenix
         * signs exactly this form (json.dumps sort_keys separators ,:).
         */
        fun canonicalJson(el: JsonElement): String {
            val sb = StringBuilder()
            writeCanonical(el, sb)
            return sb.toString()
        }

        private fun writeCanonical(el: JsonElement, sb: StringBuilder) {
            when {
                el.isJsonObject -> {
                    sb.append('{')
                    val obj = el.asJsonObject
                    val keys = obj.keySet().sorted()
                    keys.forEachIndexed { i, k ->
                        if (i > 0) sb.append(',')
                        sb.append(Gson().toJson(k))
                        sb.append(':')
                        writeCanonical(obj.get(k), sb)
                    }
                    sb.append('}')
                }
                el.isJsonArray -> {
                    sb.append('[')
                    el.asJsonArray.forEachIndexed { i, v ->
                        if (i > 0) sb.append(',')
                        writeCanonical(v, sb)
                    }
                    sb.append(']')
                }
                el.isJsonNull -> sb.append("null")
                el.isJsonPrimitive -> {
                    val p = el.asJsonPrimitive
                    when {
                        p.isString -> sb.append(Gson().toJson(p.asString))
                        p.isBoolean -> sb.append(p.asBoolean.toString())
                        else -> sb.append(p.asNumber.toString())
                    }
                }
            }
        }
    }
}
