package com.novainc.agt.core

import android.content.Context
import com.google.gson.JsonObject
import com.novainc.agt.agent.DeviceIdentity
import com.novainc.agt.agent.JobEngine
import com.novainc.agt.deploy.DeploymentEngine
import com.novainc.agt.legs.DeploymentLogSyncer
import com.novainc.agt.legs.DeskSupervisor
import com.novainc.agt.legs.LogOffsetStore
import com.novainc.agt.legs.FirebaseLeg
import com.novainc.agt.legs.NovaBaseLeg
import com.novainc.agt.legs.SupabaseLeg
import com.novainc.agt.legs.TunnelLeg
import com.novainc.agt.linux.NativeLinux
import com.novainc.agt.linux.ProcessSupervisor
import com.novainc.agt.linux.ShellSession
import com.novainc.agt.agent.AgentTrust
import com.novainc.agt.features.ActionExecutor
import com.novainc.agt.features.ActionLog
import com.novainc.agt.features.CapabilityRegistry
import com.novainc.agt.features.DeploymentOps
import com.novainc.agt.features.FeatureCache
import com.novainc.agt.features.FeatureFetcher
import com.novainc.agt.features.FeatureHost
import com.novainc.agt.features.FeatureTransport
import com.novainc.agt.features.FeatureValidator
import com.novainc.agt.features.FeatureVerifier
import com.novainc.agt.features.RemoteSpec
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The process-wide runtime: every component the app owns, built once and
 * shared by the service and the UI. The service starts it; the UI only
 * reads it. Nothing here is a placeholder: each leg reports its real
 * state, and a leg that is not configured says so instead of faking up.
 */
class AgtRuntime private constructor(private val context: Context) {
    val store = AgtStore(context.applicationContext)

    /** Persisted list display orders (grammar generation 2):
     * spec lists and the native Deploy list share this store. */
    val orderStore: OrderStore by lazy {
        OrderStore(java.io.File(context.applicationContext.filesDir, "features"))
    }
    val linux = NativeLinux(context.applicationContext, store)
    val vault = com.novainc.agt.vault.VaultStore(context.applicationContext)
    val supervisor = ProcessSupervisor(context.applicationContext, store, linux, vault)

    /** Desired state heartbeat. Ticks on the sync
     * cadence inside the service, so it survives road
     * gaps and heals deaths the watcher never saw. */
    val watchdog = WatchdogReconciler()
    /** Installation progress (deploy platform, item 20): the
     * store the three install paths (add-ons, runtimes, git
     * deploys) report their stages into and the
     * install_progress job reads, in files/agt/install
     * -progress.json beside the other state. Built before
     * every install path so each one is wired from birth. */
    val installProgressStore = com.novainc.agt.installs.InstallProgressStore(
        File(context.applicationContext.filesDir, "agt/install-progress.json")
    )
    val deployEngine = DeploymentEngine(
        context.applicationContext, store, supervisor, installProgressStore
    )
    /** The Supabase leg, compiled and dormant from the desk
     * stage on: no active path calls it. It stays in the tree
     * until the desk is proven live on the phone; its removal is
     * the stage after that. */
    val supabase = SupabaseLeg(store)

    /** The NovaBase desk: its supervisor (bundle, process,
     * first start setup, health) and the client the active job,
     * telemetry and spec paths now talk to. */
    val deskSupervisor = DeskSupervisor.create(context.applicationContext, linux)
    val desk = NovaBaseLeg(deskSupervisor)
    val tunnel = TunnelLeg(
        context.applicationContext,
        protocolProvider = {
            com.novainc.agt.legs.TunnelPlan.protocolFromWord(
                store.loadSettings().tunnelProtocol
            )
        },
        onDrop = { protocol -> recordTunnelDrop(protocol) },
        onReconnect = { protocol, waitMs ->
            recordTunnelReconnect(protocol, waitMs)
        },
        hostnameProvider = { nodeHostname() }
    )

    /** This node family dashboard hostname once activation
     * has issued one. The shared legacy hostname stands
     * only in the redmi10c owner flavor, where it is this
     * phone own address. A Universal node with no activated
     * hostname answers as nothing and waits: it must never
     * claim the owner Redmi tunnel routes. TunnelIdentity
     * holds the gate, unit tested. */
    fun nodeHostname(): String = nodeHostname(store.loadSettings())

    private fun nodeHostname(settings: AgtSettings): String =
        TunnelIdentity.hostname(
            nodeHostname = settings.nodeTunnelHostname,
            sharedHostname = AgtConfig.TUNNEL_HOSTNAME,
            flavorName = com.novainc.agt.BuildConfig.FLAVOR_NAME,
            isNodeHostname = {
                com.novainc.agt.activation.NodeActivation
                    .isNodeHostname(it)
            }
        )

    /** The tunnel credential to run: this node own tunnel
     * once activation has issued one. The baked shared
     * token is the owner Redmi tunnel identity, so it is
     * usable only in the redmi10c flavor; a fresh Universal
     * node gets empty here and TunnelLeg waits for pairing
     * instead of colliding with the owner phone routes. */
    fun tunnelToken(): String = TunnelIdentity.token(
        nodeToken = store.loadSettings().nodeTunnelToken,
        sharedToken = AgtConfig.TUNNEL_TOKEN,
        flavorName = com.novainc.agt.BuildConfig.FLAVOR_NAME
    )

    /** Node self activation. Dormant in a build with no mother key learned yet. Once an enrollment code teaches the mother key, this loop registers
     * the node, lands its Firebase key, its own tunnel and its
     * family dashboard hostname, and renews the key for the
     * life of the node with nobody else in the road. */
    val activation by lazy { com.novainc.agt.activation.NodeActivationClient(
        store = store,
        identity = identity,
        deviceId = { deviceId() },
        onBundle = { answer -> applyActivationBundle(answer) }
    ) }

    /** Mother local gate office. It lives inside this AGT
     * service and answers only through this phone existing
     * Cloudflare Tunnel dashboard door at /fleet/activate and
     * its signed sibling paths. Cloudflare carries Tunnel and
     * DNS only for AGT. No hosted activation service stands
     * between mother and fleet. The limited Cloudflare API
     * token and Firebase service account JSON are entered by
     * the owner in Family setup and stored in this phone
     * Android Keystore vault under mother-gate. They never
     * ship in the APK and never appear in a report. */
    val motherGate by lazy {
        val secretProvider: (String) -> String? = { name ->
            vault.get("mother-gate", name)
        }
        com.novainc.agt.activation.MotherGateOffice(
            identity = identity,
            registryFile = File(
                context.applicationContext.filesDir,
                "agt/mother-gate-registry.json"
            ),
            enabled = {
                com.novainc.agt.BuildConfig.FLAVOR_NAME ==
                    BuildGuard.FLAVOR_REDMI10C ||
                    store.loadSettings().motherGateEnabled == true
            },
            provisioner = com.novainc.agt.activation
                .CloudflareFleetProvisioner(secretProvider),
            firebaseMinter = com.novainc.agt.activation
                .FirebaseServiceAccountMinter(secretProvider)
        )
    }

    /** Save mother gate secrets from Family setup. Either
     * field may be blank to keep the stored value already on
     * this phone. Values go straight into the Android
     * Keystore vault and are never returned or logged. */
    fun saveMotherGateSecrets(
        cloudflareToken: String,
        firebaseServiceAccountJson: String
    ): Boolean {
        val token = cloudflareToken.trim()
        val firebase = firebaseServiceAccountJson.trim()
        if (token.isEmpty() && firebase.isEmpty()) return false
        if (firebase.isNotEmpty()) {
            val parsed = try {
                com.google.gson.JsonParser.parseString(firebase)
                    .asJsonObject
            } catch (e: Exception) {
                return false
            }
            val email = parsed.get("client_email")
                ?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val key = parsed.get("private_key")
                ?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            if (!email.contains("@") ||
                !key.contains("PRIVATE KEY")
            ) {
                return false
            }
        }
        var ok = true
        if (token.isNotEmpty()) {
            ok = vault.set(
                "mother-gate", "cloudflare-token", token
            ) && ok
        }
        if (firebase.isNotEmpty()) {
            ok = vault.set(
                "mother-gate", "firebase-service-account", firebase
            ) && ok
        }
        if (ok) {
            store.updateSettings {
                it.copy(motherGateEnabled = true)
            }
        }
        return ok
    }

    /** Setup state in plain words, names only. Stored secret
     * values are never shown back. */
    fun motherGateSetupStatus(): String {
        val names = vault.names("mother-gate").toSet()
        val cloudflare = "cloudflare-token" in names
        val firebase = "firebase-service-account" in names
        return when {
            cloudflare && firebase ->
                "Mother gate setup saved on this phone. " +
                    "Cloudflare limited token saved. Firebase " +
                    "service account saved. Values stay hidden."
            cloudflare ->
                "Cloudflare limited token saved. Firebase " +
                    "service account still needed before a " +
                    "fleet phone can receive its Firebase key."
            firebase ->
                "Firebase service account saved. Cloudflare " +
                    "limited token still needed before a fleet " +
                    "phone can receive its own tunnel and DNS " +
                    "record."
            else ->
                "Mother gate setup needed on this phone: " +
                    "enter the Cloudflare limited token and " +
                    "Firebase service account JSON once. They " +
                    "are encrypted on this phone and never " +
                    "shown again."
        }
    }

    /** Store one verified activation bundle and light the legs
     * with it in the same moment. The invite and the bootstrap
     * code are cleared here so no standing shared secret
     * survives activation on the phone. The tunnel restarts
     * only when its credential or hostname actually changed. */
    private fun applyActivationBundle(
        answer: com.novainc.agt.activation.NodeActivation.Answer
    ) {
        val before = store.loadSettings()
        store.updateSettings { s ->
            s.copy(
                firebaseToken = answer.firebaseToken ?: s.firebaseToken,
                nodeTunnelToken = answer.tunnelToken ?: s.nodeTunnelToken,
                nodeTunnelHostname = answer.hostname ?: s.nodeTunnelHostname,
                nodeFamilyId = answer.familyId ?: s.nodeFamilyId,
                activationState = "active",
                activationInvite = null,
                activationBootstrap = null
            )
        }
        firebase.refreshNow()
        val tunnelChanged =
            (answer.tunnelToken != null &&
                answer.tunnelToken != before.nodeTunnelToken) ||
                (answer.hostname != null &&
                    answer.hostname != before.nodeTunnelHostname)
        if (tunnelChanged) {
            tunnel.start(scope, tunnelToken())
        }
    }

    private fun recordTunnelDrop(
        protocol: com.novainc.agt.legs.TunnelPlan.Protocol
    ) {
        try {
            store.updateSettings { s ->
                when (protocol) {
                    com.novainc.agt.legs.TunnelPlan.Protocol.QUIC -> s.copy(
                        tunnelStatsQuic = com.novainc.agt.legs.TunnelPlan
                            .ProtocolStats.decode(s.tunnelStatsQuic)
                            .withDrop().encode()
                    )
                    com.novainc.agt.legs.TunnelPlan.Protocol.HTTP2 -> s.copy(
                        tunnelStatsHttp2 = com.novainc.agt.legs.TunnelPlan
                            .ProtocolStats.decode(s.tunnelStatsHttp2)
                            .withDrop().encode()
                    )
                }
            }
        } catch (e: Exception) {
        }
    }

    private fun recordTunnelReconnect(
        protocol: com.novainc.agt.legs.TunnelPlan.Protocol,
        waitMs: Long
    ) {
        try {
            store.updateSettings { s ->
                when (protocol) {
                    com.novainc.agt.legs.TunnelPlan.Protocol.QUIC -> s.copy(
                        tunnelStatsQuic = com.novainc.agt.legs.TunnelPlan
                            .ProtocolStats.decode(s.tunnelStatsQuic)
                            .withReconnect(waitMs).encode()
                    )
                    com.novainc.agt.legs.TunnelPlan.Protocol.HTTP2 -> s.copy(
                        tunnelStatsHttp2 = com.novainc.agt.legs.TunnelPlan
                            .ProtocolStats.decode(s.tunnelStatsHttp2)
                            .withReconnect(waitMs).encode()
                    )
                }
            }
        } catch (e: Exception) {
        }
    }
    val firebase = FirebaseLeg(store) { screenOn() }
    val identity = DeviceIdentity(context.applicationContext, store)
    val addons = com.novainc.agt.addons.AddonStore(
        context.applicationContext, installProgressStore
    )

    /** Instance groups (deploy platform, item 12): the balancer
     * manager holding one loopback listener per group on its
     * public port, and the group service the job plane's group
     * jobs run. The manager's target read is the supervisor's
     * own process state and nothing else: an instance is a
     * candidate exactly while its process handle is alive, its
     * record is live and it carries a port, resolved fresh from
     * the stored membership for every connection. Refusals and
     * bind failures are noted into the member deployments' own
     * logs, the records involved, through the supervisor's note
     * path. */
    val groupBalancers = com.novainc.agt.deploy.GroupBalancers(
        loadGroups = { store.loadGroups() },
        targetsFor = { groupId -> liveInstancePorts(groupId) },
        log = { groupId, line -> noteGroupLog(groupId, line) }
    )
    val groupService = com.novainc.agt.deploy.InstanceGroupService(
        loadDeployments = { store.loadDeployments() },
        loadGroups = { store.loadGroups() },
        saveGroups = { list -> store.saveGroups(list) },
        noteLog = { id, line -> supervisor.noteLog(id, line) },
        onGroupsChanged = { groupBalancers.reconcile() }
    )

    /** Runtime provisioning (deploy platform, item 13): the
     * manager that installs and manages language runtimes on
     * the native layer. Its seams are the native layer itself:
     * probes run one command line through NativeLinux's bash
     * with NativeLinux.environment() as the base environment
     * (stdout and stderr combined, because a version answer may
     * ride either stream), and fetches are the streaming,
     * hashing download both payload doors use. The runtimes
     * root is NativeLinux.runtimesDir, the one directory both
     * the manager writes and environment() reads. */
    val runtimeManager = com.novainc.agt.runtimes.RuntimeManager(
        rootDir = linux.runtimesDir,
        runner = { command, extra ->
            val r = linux.runOneShot(command, "", extra, 60)
            com.novainc.agt.runtimes.RuntimeManager.ProbeResult(
                r.exitCode, r.stdout + r.stderr
            )
        },
        fetch = { url, dest ->
            com.novainc.agt.runtimes.RuntimeDownloads.fetch(url, dest)
        },
        baseEnv = { linux.environment() },
        progress = installProgressStore
    )
    /** USB, SD card and RAM reliever services. Core health
     * reads the tunnel state and probes the dashboard,
     * intake and desk doors on loopback, so the reliever
     * can prove the core is standing before and after
     * every shed and abort the moment it is not. */
    val deviceServices = DeviceServices(
        context.applicationContext, store, supervisor,
        coreHealth = {
            fun door(port: Int): com.novainc.agt.ram.LegHealth = try {
                java.net.Socket().use { socket ->
                    socket.connect(
                        java.net.InetSocketAddress("127.0.0.1", port), 300
                    )
                }
                com.novainc.agt.ram.LegHealth.HEALTHY
            } catch (e: Exception) {
                com.novainc.agt.ram.LegHealth.UNHEALTHY
            }
            com.novainc.agt.ram.CoreHealthSnapshot(
                serviceAlive = com.novainc.agt.ram.LegHealth.HEALTHY,
                tunnelSane = when (tunnel.state.value) {
                    TunnelLeg.State.CONNECTED, TunnelLeg.State.STARTING ->
                        com.novainc.agt.ram.LegHealth.HEALTHY
                    else -> com.novainc.agt.ram.LegHealth.UNHEALTHY
                },
                dashboardLoopback = door(AgtConfig.DASHBOARD_PORT),
                intakeLoopback = door(AgtConfig.INTAKE_PORT),
                deskHealthy = door(18090),
                firebaseHealthy = when (firebase.state.value) {
                    FirebaseLeg.State.CONNECTED,
                    FirebaseLeg.State.NOT_CONFIGURED ->
                        com.novainc.agt.ram.LegHealth.HEALTHY
                    else -> com.novainc.agt.ram.LegHealth.UNHEALTHY
                },
                serviceShellAlive = com.novainc.agt.ram.LegHealth.HEALTHY
            )
        }
    )
    private var ramJob: Job? = null
    private var screenReceiver: android.content.BroadcastReceiver? = null

    /** The web dashboard (deploy platform, items 15 to 17):
     * its settings store (the password chain's output, the
     * theme choice, the live sessions, all in
     * files/agt/dashboard.json beside the other state), its
     * data seam over the same stores the telemetry and the
     * spec data layer read, and its loopback web server. The
     * server starts and stops with the runtime and is wrapped
     * so a dashboard failure can never take the foreground
     * service down; its own failures land in the heartbeat
     * log, where the Console screen shows them. */
    val dashboardStore = com.novainc.agt.dashboard.DashboardStore(
        File(context.applicationContext.filesDir, "agt/dashboard.json")
    )
    /** The dashboard Storage section's reader (dashboard
     * redesign, sections build): the downloads root and the
     * deployment and agent roots, the same roots the spec
     * files source covers, resolved against the live stores
     * on every read. */
    val dashboardStorageReader =
        com.novainc.agt.dashboard.DashboardStorageReader(
            rootsProvider = {
                val roots = mutableListOf(
                    com.novainc.agt.dashboard.StorageRoot(
                        "downloads", "Downloads"
                    )
                )
                for (d in store.loadDeployments()) {
                    if (d.deletedAt == null) {
                        roots += com.novainc.agt.dashboard.StorageRoot(
                            "deployment:${d.id}", "Deployment ${d.name}"
                        )
                    }
                }
                // Effective list, not the stored rows alone: after
                // a wipe the stored rows can be empty while Phoenix
                // main still exists, and its workspace root must
                // still be offered to the owner.
                for (a in com.novainc.agt.agent.AgentTrust.agentsOf(
                    store.loadSettings()
                )) {
                    val id = com.novainc.agt.agent.AgentTrust.storedAgentId(a)
                    roots += com.novainc.agt.dashboard.StorageRoot(
                        "agent:$id", "Agent $id"
                    )
                }
                roots
            },
            dirFor = { key ->
                val filesDir = context.applicationContext.filesDir
                when {
                    key == "downloads" ->
                        File(filesDir, "agt/downloads")
                    key.startsWith("deployment:") -> {
                        val id = key.removePrefix("deployment:")
                        if (store.loadDeployments().any {
                                it.id == id && it.deletedAt == null
                            }
                        ) {
                            store.deploymentDir(id)
                        } else {
                            null
                        }
                    }
                    key.startsWith("agent:") ->
                        com.novainc.agt.core.AgentWorkspace(
                            File(filesDir, "agt")
                        ).rootFor(key.removePrefix("agent:"))
                    else -> null
                }
            }
        )
    val dashboardData: com.novainc.agt.dashboard.DashboardData =
        com.novainc.agt.dashboard.RuntimeDashboardData(
            loadDeployments = { store.loadDeployments() },
            displayStatus = { d -> supervisor.displayStatus(d) },
            readDeploymentLog = { id -> supervisor.readLog(id) },
            jobsTotal = { store.loadJobs().size },
            addonsTotal = { addons.list().size },
            specVersion = { featureHost.current?.specVersion ?: 0L },
            deviceId = { store.loadSettings().deviceId },
            exitRecords = {
                com.novainc.agt.features.ExitInfoStore(
                    context.applicationContext.filesDir
                ).readRecords()
            },
            actionLogLines = { featureActionLog.readLines() },
            metricsReader = { deviceMetricsReader.read() },
            loadAddons = { addons.list() },
            loadCandidates = { addonCandidatesStore.read() },
            loadRuntimes = { runtimeManager.list() },
            loadAgents = {
                // Effective list, matching the app Agent screen:
                // Phoenix main is synthesized from the legacy or
                // baked key when the stored rows hold no MAIN row,
                // so the Agents page never reads empty after a wipe.
                com.novainc.agt.agent.AgentTrust.agentsOf(
                    store.loadSettings()
                )
            },
            loadJobs = { store.loadJobs() },
            loadInstallations = { installProgressStore.list() },
            loadUpdateRun = { dashboardStore.updateRun() },
            loadMacros = { macroStore.load() },
            linkResolver = { capabilityId, agentId ->
                when (
                    val result = featureRegistry.invoke(
                        capabilityId, mapOf("agent" to agentId)
                    )
                ) {
                    is com.novainc.agt.features.CapabilityResult.Value ->
                        result.text
                    else -> null
                }
            },
            storageReader = dashboardStorageReader,
            loadAppVersion = { com.novainc.agt.BuildConfig.VERSION_NAME },
            loadTemplates = {
                com.novainc.agt.deploy.Templates.all.map {
                    com.novainc.agt.dashboard.TemplateView(it.id, it.name)
                }
            },
            databaseScanner =
                com.novainc.agt.dashboard.DatabaseScanner(dashboardStorageReader),
            databaseReader = com.novainc.agt.dashboard.AndroidDatabaseReader(
                fileFor = { rootKey, path ->
                    dashboardStorageReader.fileFor(rootKey, path)
                }
            ),
            tunnelState = { tunnel.state.value.name },
            tunnelHostname = { nodeHostname() },
            firebaseState = { firebase.state.value.name },
            deskState = { deskSupervisor.state.value.name },
            usbPageReader = { volume, path -> deviceServices.usbPage(volume, path) },
            sdPageReader = { volume, path, query, biggest ->
                deviceServices.sdPage(volume, path, query, biggest)
            },
            ramPageReader = { deviceServices.ramPage() },
            deviceSignatureReader = { deviceServices.deviceSignature() },
            pcPageReader = { section, query ->
                deviceServices.pcPage(section, query)
            },
            spaceDevicesReader = { fleetSpaceDevices() },
            fleetDevicesReader = { fleetDevices() },
            fleetSectionReader = { fingerprint, section, query ->
                fleetSection(fingerprint, section, query)
            },
            fleetQueueReader = { fleetQueueViews() },
            watchdogReader = {
                val w = watchdog.state
                com.novainc.agt.dashboard.WatchdogView(
                    lastTickAtMs = w.lastTickAtMs,
                    tickCount = w.tickCount,
                    desiredCount = w.desiredCount,
                    runningCount = w.runningCount,
                    missingNames = w.missingNames,
                    heldNames = w.heldNames,
                    lastHealName = w.lastHealName,
                    lastHealAtMs = w.lastHealAtMs,
                    watcherCount = w.watcherCount,
                    fleetPeers = w.fleetPeers,
                    fleetOnline = w.fleetOnline,
                    fleetQueued = w.fleetQueued,
                    oomScoreAdj = w.oomScoreAdj
                )
            }
        )
    /** The dashboard's actions (dashboard redesign,
     * sections build): the same engine paths the job plane
     * uses, behind the dashboard's owner gate and attributed
     * "dashboard" wherever a store or a run log records who
     * acted (the macro run's signer id, the update walk's
     * source, an add on's installedBy). The deployment
     * actions call the supervisor's own start, stop and
     * restart: the signed in owner is the phone's owner,
     * not an agent signer, so the agent gated variants do
     * not apply and no agent identity is claimed. The macro
     * run passes the MAIN role with the "dashboard" signer
     * id through MacroService's own ownership gate, so the
     * owner reaches every macro on their own phone while the
     * run log names the dashboard as the runner. */
    val dashboardActions: com.novainc.agt.dashboard.DashboardActions =
        com.novainc.agt.dashboard.RuntimeDashboardActions(
            loadDeployment = { id ->
                store.loadDeployments()
                    .firstOrNull { it.id == id && it.deletedAt == null }
            },
            displayStatus = { d -> supervisor.displayStatus(d) },
            startDeployment = { d -> supervisor.start(d) },
            stopDeployment = { id -> supervisor.stop(id) },
            restartDeployment = { d -> supervisor.restart(d) },
            installAddonPath = { url, sha ->
                addons.installFromUrl(url, sha, "dashboard")
            },
            removeAddonPath = { id -> addons.remove(id) },
            runMacroPath = { name ->
                when (
                    val outcome = macroService.run(
                        name, "dashboard",
                        com.novainc.agt.core.AgentKey.ROLE_MAIN
                    )
                ) {
                    is com.novainc.agt.deploy.MacroRunOutcome.Ran ->
                        com.novainc.agt.dashboard.MacroRunView(
                            name, true,
                            "Ran ${outcome.macro.name}.",
                            outcome.exitCode, outcome.tail
                        )
                    is com.novainc.agt.deploy.MacroRunOutcome.StartFailed ->
                        com.novainc.agt.dashboard.MacroRunView(
                            name, false, outcome.reason, null, ""
                        )
                    is com.novainc.agt.deploy.MacroRunOutcome.Refused ->
                        com.novainc.agt.dashboard.MacroRunView(
                            name, false, outcome.reason, null, ""
                        )
                }
            },
            updateWalk = {
                kotlinx.coroutines.runBlocking {
                    updateAll.runAll("dashboard", System.currentTimeMillis())
                }
            },
            recordUpdateRun = { started, finished, report ->
                dashboardStore.setUpdateRun(started, finished, report.items)
            },
            createGitDeployment = { url, name, command, port, env ->
                kotlinx.coroutines.runBlocking {
                    deployEngine.createFromGit(
                        url, name, command, port, env = env, owner = ""
                    )
                }
            },
            createTemplateDeployment = { templateId, name ->
                val template = com.novainc.agt.deploy.Templates.byId(templateId)
                    ?: throw IllegalStateException("unknown template $templateId")
                deployEngine.createFromTemplate(
                    template,
                    name.ifEmpty { template.name },
                    owner = ""
                )
            },
            defineAndActivateProfile = { deploymentId, profileName, values ->
                deployEngine.setProfile(deploymentId, profileName, values)
                deployEngine.switchProfile(deploymentId, profileName, "dashboard")
            },
            profileEnv = { profileName ->
                store.loadDeployments()
                    .filter { it.deletedAt == null }
                    .firstOrNull {
                        com.novainc.agt.deploy.EnvProfiles
                            .storedProfiles(it).containsKey(profileName)
                    }
                    ?.let {
                        com.novainc.agt.deploy.EnvProfiles
                            .valuesOf(it, profileName)
                    }
            },
            runtimeNote = { deployment ->
                val detected = try {
                    com.novainc.agt.deploy.RuntimeDetector.detect(
                        store.deploymentDir(deployment.id)
                    )
                } catch (e: Exception) {
                    null
                }
                if (detected == null || detected.runtime == "unknown") {
                    ""
                } else {
                    val present = try {
                        runtimeManager.isPresent(detected.runtime)
                    } catch (e: Exception) {
                        false
                    }
                    if (!present) {
                        supervisor.noteLog(
                            deployment.id,
                            "detected runtime ${detected.runtime} " +
                                "(from ${detected.evidence}) is not " +
                                "provisioned on this host"
                        )
                    }
                    if (present) {
                        "Detected runtime ${detected.runtime}, " +
                            "provisioned on this host."
                    } else {
                        "Detected runtime ${detected.runtime}, not " +
                            "provisioned on this host; noted in the " +
                            "deployment log."
                    }
                }
            },
            deviceActionPath = { op, fields -> deviceServices.deviceAction(op, fields) },
            deviceUploadPath = { volume, dir, name, input, length ->
                deviceServices.deviceUpload(volume, dir, name, input, length)
            },
            deviceDownloadPath = { volume, path, zip, output ->
                deviceServices.deviceDownload(volume, path, zip, output)
            },
            deviceDownloadReadyPath = { volume, path, zip ->
                deviceServices.deviceDownloadReady(volume, path, zip)
            },
            pcActionPath = { op, fields ->
                deviceServices.pcAction(op, fields)
            },
            pcRelayPath = { body ->
                deviceServices.pcRelay(body)
            },
            fleetActionPath = { fingerprint, op, fields ->
                fleetAction(fingerprint, op, fields)
            },
            fleetDoorPath = { path, body ->
                fleetDoor(path, body)
            }
        )

    /** The one dashboard fleet road. The endpoint this phone
     * teaches at pairing is its own node hostname once
     * activation issued one. The legacy agt.novamail.store
     * dashboard hostname is an ingress on the owner Redmi
     * tunnel, so it stands only in the redmi10c owner
     * flavor. A fresh Universal node teaches no endpoint
     * yet instead of teaching another phone route: peers
     * read that as no fleet road known and a fresh code
     * after activation carries the node own endpoint. */
    fun fleetEndpoint(): String {
        val host = store.loadSettings().nodeTunnelHostname
            ?.takeIf {
                com.novainc.agt.activation.NodeActivation
                    .isNodeHostname(it)
            }
        return when {
            host != null -> "https://" + host
            com.novainc.agt.BuildConfig.FLAVOR_NAME ==
                BuildGuard.FLAVOR_REDMI10C ->
                "https://agt.novamail.store"
            else -> ""
        }
    }

    val fleetService: com.novainc.agt.mesh.FleetService by lazy {
        com.novainc.agt.mesh.FleetService(
            store = deviceServices.meshStore,
            queue = com.novainc.agt.mesh.FleetQueueStore(
                File(context.applicationContext.filesDir, "agt/mesh")
            ),
            ownName = "AGT on " +
                (android.os.Build.MODEL ?: "this phone"),
            ownEndpoint = { fleetEndpoint() },
            ownAppVersion = {
                com.novainc.agt.BuildConfig.VERSION_NAME + " " +
                    com.novainc.agt.BuildConfig.FLAVOR_NAME
            },
            ownDeviceId = { deviceId() },
            executor = com.novainc.agt.dashboard.FleetLocalExecutor(
                data = { dashboardData },
                actions = { dashboardActions },
                storageReader = { dashboardStorageReader },
                runCommand = { command ->
                    if (!linux.isInstalled()) {
                        throw com.novainc.agt.mesh.FleetRefusal(
                            "Linux is not installed on this phone yet, so the fleet terminal cannot run here."
                        )
                    }
                    val r = linux.runOneShot(
                        command, "", emptyMap(), 60
                    )
                    val clean = com.novainc.agt.vault
                        .SecretRedactor.redact(
                            r.stdout + r.stderr, vault.allValues()
                        )
                    r.exitCode to clean
                },
                removeDeployment = { id ->
                    val exists = store.loadDeployments().any {
                        it.id == id && it.deletedAt == null
                    }
                    if (!exists) {
                        false
                    } else {
                        deployEngine.delete(id)
                        true
                    }
                },
                readSettings = {
                    dashboardStore.theme() to dashboardStore.layout()
                },
                writeSettings = { theme, layout ->
                    var ok = true
                    if (theme.isNotEmpty()) {
                        ok = dashboardStore.setTheme(theme) && ok
                    }
                    if (layout.isNotEmpty()) {
                        ok = dashboardStore.setLayout(layout) && ok
                    }
                    ok
                },
                extensionRows = {
                    listOf(
                        "Feature spec" to (
                            "Version " +
                                (featureHost.current?.specVersion
                                    ?: 0L)
                            ),
                        "Family" to deviceServices.meshStore
                            .family().name,
                        "Fleet peers" to (
                            fleetService.peers().size.toString() +
                                " Android phones in the family record"
                            ),
                        "Add ons" to (
                            addons.list().size.toString() +
                                " installed on this phone"
                            )
                    )
                },
                appVersion = {
                    com.novainc.agt.BuildConfig.VERSION_NAME + " " +
                        com.novainc.agt.BuildConfig.FLAVOR_NAME
                },
                deviceId = { deviceId() }
            )
        )
    }

    private fun fleetPeerView(
        peer: com.novainc.agt.mesh.MeshPeer
    ): com.novainc.agt.dashboard.FleetDeviceView {
        val now = System.currentTimeMillis()
        val queueCount = try {
            fleetService.queueFor(peer.fingerprint).count {
                it.state == "queued"
            }
        } catch (e: Exception) {
            0
        }
        return com.novainc.agt.dashboard.FleetDeviceView(
            id = peer.fingerprint,
            name = peer.name.ifBlank { "AGT phone" },
            kind = "Android phone",
            state = com.novainc.agt.mesh.FleetProtocol
                .stateWords(peer, now),
            detail = listOf(
                peer.deviceId.takeIf { it.isNotBlank() }
                    ?.let { "device " + it },
                peer.lastError.takeIf { it.isNotBlank() },
                if (peer.endpoint.isBlank()) {
                    "Scan a fresh pairing code from that phone so this dashboard learns its fleet road."
                } else {
                    "Fleet road learned at pairing or hello."
                }
            ).filterNotNull().joinToString(" · "),
            trust = peer.trust,
            version = peer.appVersion,
            deviceId = peer.deviceId,
            lastSeenMs = peer.lastSeenMs,
            endpointKnown = peer.endpoint.isNotBlank(),
            capabilities = peer.capabilities,
            queueCount = queueCount,
            href = com.novainc.agt.dashboard.DashboardFleet
                .deviceHref(peer.fingerprint, "overview"),
            group = "Android phones"
        )
    }

    private fun fleetSpaceDevices():
        List<com.novainc.agt.dashboard.SpaceDeviceView> =
        fleetService.peers().map { peer ->
            val view = fleetPeerView(peer)
            com.novainc.agt.dashboard.SpaceDeviceView(
                id = "fleet:" + peer.fingerprint,
                name = view.name,
                kind = "agt",
                detail = view.detail,
                state = view.state,
                working = view.state == "Online"
            )
        }

    private fun fleetDevices():
        List<com.novainc.agt.dashboard.FleetDeviceView> {
        val host = dashboardData.hostStatus()
        val metrics = dashboardData.deviceMetrics()
        val local = com.novainc.agt.dashboard.FleetDeviceView(
            id = "local",
            name = "This phone",
            kind = "This phone",
            state = "Online, this phone",
            detail = listOfNotNull(
                metrics.model,
                "device " + host.deviceId,
                host.deploymentsRunning.toString() +
                    " deployments running"
            ).joinToString(" · "),
            trust = "",
            version = com.novainc.agt.BuildConfig.VERSION_NAME +
                " " + com.novainc.agt.BuildConfig.FLAVOR_NAME,
            deviceId = host.deviceId,
            lastSeenMs = System.currentTimeMillis(),
            endpointKnown = true,
            capabilities =
                com.novainc.agt.mesh.FleetProtocol.CAPABILITIES,
            href = "/",
            group = "This phone"
        )
        val computers = try {
            dashboardData.spaceDevices()
                .filter { it.kind == "computer" }
                .map { device ->
                    com.novainc.agt.dashboard.FleetDeviceView(
                        id = device.id,
                        name = device.name,
                        kind = "Computer",
                        state = device.state,
                        detail = device.detail,
                        href = "/space?device=" +
                            java.net.URLEncoder.encode(
                                device.id, "UTF-8"
                            ),
                        group = "Computers"
                    )
                }
        } catch (e: Exception) {
            emptyList()
        }
        val phones = fleetService.peers()
            .sortedWith(
                compareByDescending<com.novainc.agt.mesh.MeshPeer> {
                    com.novainc.agt.mesh.FleetProtocol.online(
                        it.lastSeenMs, System.currentTimeMillis()
                    )
                }.thenBy { it.name.lowercase() }
            )
            .map { fleetPeerView(it) }
        return listOf(local) + computers + phones
    }

    private fun fleetQueueViews():
        List<com.novainc.agt.dashboard.FleetQueueView> {
        val names = fleetService.peers()
            .associate { it.fingerprint to it.name }
        val out = mutableListOf<
            com.novainc.agt.dashboard.FleetQueueView>()
        for (peer in fleetService.peers()) {
            for (item in fleetService.queueFor(peer.fingerprint)) {
                if (item.state != "queued" &&
                    item.state != "expired" &&
                    item.state != "failed"
                ) continue
                out += com.novainc.agt.dashboard.FleetQueueView(
                    peerName = names[item.peerFingerprint]
                        ?: "AGT phone",
                    operation = item.operation,
                    state = when (item.state) {
                        "queued" -> "Waiting"
                        "expired" -> "Expired"
                        else -> "Failed"
                    },
                    detail = item.error.ifBlank {
                        "Signed work held in this mailbox."
                    }
                )
            }
        }
        return out.sortedBy { it.peerName.lowercase() }.take(100)
    }

    private fun fleetSection(
        fingerprint: String,
        section: String,
        query: Map<String, String>
    ): com.novainc.agt.dashboard.FleetSectionView? {
        val peer = fleetService.peer(fingerprint) ?: return null
        val device = fleetPeerView(peer)
        val title = com.novainc.agt.dashboard.DashboardFleet
            .sectionTitle(section)
        val formKind = when {
            peer.trust == "guest" -> ""
            section == "deployments" -> "deployments"
            section == "terminal" && peer.trust == "family" ->
                "terminal"
            section == "files" && peer.trust == "family" -> "files"
            section == "addons" && peer.trust == "family" ->
                "addons"
            section == "settings" && peer.trust == "family" ->
                "settings"
            section == "databases" && peer.trust == "family" ->
                "databases"
            section == "usb" && peer.trust == "family" -> "device"
            else -> ""
        }
        if (peer.trust == "guest") {
            return com.novainc.agt.dashboard.FleetSectionView(
                device = device,
                section = section,
                title = title,
                state = "Guest",
                notice = "Guest trust runs nothing and reads " +
                    "no fleet section. Pair again and choose " +
                    "trusted or family trust on the owner word.",
                rows = emptyList(),
                formKind = ""
            )
        }
        val operation = when {
            section == "overview" -> "overview.read"
            section == "deployments" &&
                !query["log"].isNullOrBlank() -> "deployments.logs"
            section == "deployments" -> "deployments.read"
            section == "terminal" -> "terminal.run"
            section == "files" -> "files.read"
            section == "resources" -> "resources.read"
            section == "usb" -> "usb.read"
            section == "sd" -> "sd.read"
            section == "extension" -> "extension.read"
            section == "settings" -> "settings.read"
            section == "addons" -> "addons.read"
            section == "domains" -> "domains.read"
            section == "databases" -> "databases.read"
            section == "programs" -> "programs.read"
            else -> "overview.read"
        }
        if (section == "terminal") {
            return com.novainc.agt.dashboard.FleetSectionView(
                device = device,
                section = section,
                title = title,
                state = device.state,
                notice = if (peer.trust == "family") {
                    "Write one bounded command for " +
                        device.name + ". Output returns here " +
                        "from that phone only."
                } else {
                    com.novainc.agt.mesh.FleetProtocol
                        .trustWords(peer.trust)
                },
                rows = emptyList(),
                formKind = formKind
            )
        }
        val params = com.google.gson.JsonObject().apply {
            for ((key, value) in query) {
                if (key.length <= 40 && value.length <= 500) {
                    addProperty(key, value)
                }
            }
            if (!query["log"].isNullOrBlank()) {
                addProperty("deploymentId", query["log"])
            }
        }
        val outcome = fleetService.request(
            fingerprint, operation, params,
            powerfulApproved = false,
            queueWhenOffline = false
        )
        val result = outcome.result
        val rows = mutableListOf<
            com.novainc.agt.dashboard.FleetRowView>()
        val rawRows = result?.get("rows")
        if (rawRows != null && rawRows.isJsonArray) {
            for (entry in rawRows.asJsonArray.take(300)) {
                if (!entry.isJsonObject) continue
                val obj = entry.asJsonObject
                fun text(key: String): String {
                    val value = obj.get(key)
                    return if (value != null &&
                        value.isJsonPrimitive
                    ) {
                        try { value.asString } catch (
                            e: Exception
                        ) { "" }
                    } else {
                        ""
                    }
                }
                val href = text("href")
                rows += com.novainc.agt.dashboard.FleetRowView(
                    title = text("title"),
                    detail = text("detail"),
                    badge = text("badge"),
                    href = if (href.startsWith("?")) {
                        com.novainc.agt.dashboard.DashboardFleet
                            .deviceHref(fingerprint, section) + href
                    } else {
                        href
                    }
                )
            }
        }
        val pre = result?.get("pre")?.let {
            if (it.isJsonPrimitive) {
                try { it.asString } catch (e: Exception) { "" }
            } else {
                ""
            }
        } ?: ""
        return com.novainc.agt.dashboard.FleetSectionView(
            device = fleetPeerView(
                fleetService.peer(fingerprint) ?: peer
            ),
            section = section,
            title = title,
            state = when {
                outcome.ok -> "Online"
                outcome.queued -> "Waiting"
                else -> device.state
            },
            notice = if (outcome.ok) "" else outcome.message,
            rows = rows,
            pre = pre,
            formKind = formKind
        )
    }

    private fun fleetAction(
        fingerprint: String,
        op: String,
        fields: Map<String, String>
    ): com.novainc.agt.dashboard.ActionResult {
        val peer = fleetService.peer(fingerprint)
            ?: return com.novainc.agt.dashboard.ActionResult(
                false, "That phone is not in this family record."
            )
        val operation = if (op == "deployments.action") {
            when (fields["action"]?.lowercase()) {
                "start" -> "deployments.start"
                "stop" -> "deployments.stop"
                "restart" -> "deployments.restart"
                else -> return com.novainc.agt.dashboard
                    .ActionResult(
                        false,
                        "Pick start, stop or restart first."
                    )
            }
        } else {
            op
        }
        val powerful = operation in com.novainc.agt.mesh
            .FleetProtocol.POWERFUL_OPERATIONS
        val approved = fields["confirm"] == "yes"
        if (powerful && !approved) {
            return com.novainc.agt.dashboard.ActionResult(
                false,
                "Powerful fleet work needs your confirm tick " +
                    "for " + peer.name + " first. Nothing ran."
            )
        }
        val params = com.google.gson.JsonObject().apply {
            for ((key, value) in fields) {
                if (key in setOf("csrf", "op", "confirm")) continue
                if (key == "fields") continue
                if (key.length <= 40 && value.length <= 100_000) {
                    if (key == "port") {
                        addProperty(
                            key, value.toIntOrNull() ?: 0
                        )
                    } else {
                        addProperty(key, value)
                    }
                }
            }
            if (operation == "device.action") {
                val nested = com.google.gson.JsonObject()
                for (line in (fields["fields"] ?: "")
                    .lines().take(40)) {
                    val parts = line.split('=', limit = 2)
                    if (parts.size == 2 &&
                        parts[0].trim().length <= 80
                    ) {
                        nested.addProperty(
                            parts[0].trim(),
                            parts[1].trim().take(2000)
                        )
                    }
                }
                add("fields", nested)
            }
        }
        val outcome = fleetService.request(
            fingerprint, operation, params,
            powerfulApproved = approved,
            queueWhenOffline = true
        )
        return com.novainc.agt.dashboard.ActionResult(
            outcome.ok,
            outcome.message
        )
    }

    private fun fleetDoor(
        path: String,
        body: String
    ): com.novainc.agt.dashboard.ActionResult {
        val (status, answer) = when (path) {
            "/fleet/hello" -> fleetService.handleHelloJson(body)
            "/fleet/request" -> fleetService.handleRequestJson(body)
            "/fleet/poll" -> fleetService.handlePollJson(body)
            "/fleet/result" -> fleetService.handleResultJson(body)
            "/fleet/activate", "/fleet/renew",
            "/fleet/approve", "/fleet/pending",
            "/fleet/revoke" -> motherGate.handle(path, body)
            else -> 404 to
                "{\"ok\":false,\"error\":\"fleet_auth\"}"
        }
        return com.novainc.agt.dashboard.ActionResult(
            status in 200..299, answer
        )
    }

    /** The dashboard's device metrics reader (dashboard
     * redesign, 2026-12-08): the phone's own Android metric
     * sources (battery sticky intent, MemoryInfo, StatFs,
     * /proc/stat and TrafficStats through its sampler)
     * behind the dashboard data seam. It holds the sampler,
     * so the CPU and network rates and series build up
     * across page renders; a render with no interval behind
     * it simply shows no rate yet. */
    val deviceMetricsReader = com.novainc.agt.dashboard.AndroidDeviceMetrics(
        context.applicationContext,
        seriesFile = java.io.File(
            context.applicationContext.filesDir, "metric-series.txt"
        )
    )
    /** The dashboard terminal's shells (deploy platform,
     * item 24): one keeper session per dashboard session,
     * raised by the native layer in the home directory, the
     * same ShellSession the Console screen uses. The server
     * owns their closing: sign out closes the signing out
     * session's shell and the server stopping closes them
     * all, so these sessions deliberately live outside the
     * console's registry above, whose shells answer to the
     * console's own rule (nothing but the service teardown
     * ends them). */
    val dashboardTerminal: com.novainc.agt.dashboard.DashboardTerminal =
        com.novainc.agt.dashboard.SessionTerminals(
            shellFactory = { linux.startShell(linux.homeDir) }
        )
    val dashboardServer = com.novainc.agt.dashboard.DashboardServer(
        dashboardStore, dashboardData, dashboardTerminal,
        actions = dashboardActions, port = AgtConfig.DASHBOARD_PORT,
        log = { line -> HeartbeatLog.append(context.applicationContext, line) }
    )
    /** The desk intake door: the loopback server Phoenix
     * delivers signed jobs and signed feature specs into the
     * desk through, and reads job results and host telemetry
     * back from, now that the desk inside the app has replaced
     * the hosted store Phoenix used to write to directly. Its
     * desk seam delegates to the same NovaBase leg the job
     * engine polls, its host id is this device's id (the key
     * job and spec rows carry), and its gate is the Ed25519
     * signature verification the job plane and the feature
     * path already run. It starts and stops with the runtime,
     * wrapped so an intake failure can never take the
     * foreground service down; its own failures land in the
     * heartbeat log beside the dashboard's. */
    val intakeDesk: com.novainc.agt.intake.IntakeDesk =
        com.novainc.agt.intake.NovaBaseIntakeDesk(desk)
    val intakeServer = com.novainc.agt.intake.IntakeServer(
        desk = intakeDesk,
        loadSettings = { store.loadSettings() },
        hostId = { deviceId() },
        port = AgtConfig.INTAKE_PORT,
        log = { line -> HeartbeatLog.append(context.applicationContext, line) },
        // A verified job inserted through the intake door
        // wakes the job engine at once. Without this the row
        // sat queued until the next scheduled poll, up to
        // the two minute dark cadence with the screen off,
        // because an intake delivered job rings no Firebase
        // doorbell. The lambda reads jobEngine when a job
        // lands, long after construction, so declaring the
        // server before the engine is safe. The doorbell
        // road (pollJobsOnce) rings the same requestPoll and
        // is unchanged.
        onVerifiedJobInserted = { jobEngine.requestPoll() }
    )
    /** Desktop MacroPads (deploy platform, item 31): the
     * macro store (records in files/agt/macros.json, one run
     * log per macro beside it) and the macro service the job
     * plane's macro jobs run. A run executes through the
     * native layer's one shot run with the command job's own
     * 120 second bound, in the native layer's home directory,
     * and its captured output passes the vault redactor
     * before it lands in the run log or a job result, the
     * per-agent Vault rule 5 discipline every other output
     * path follows. */
    val macroStore = com.novainc.agt.deploy.MacroStore(
        File(context.applicationContext.filesDir, "agt")
    )
    val macroService = com.novainc.agt.deploy.MacroService(
        loadMacros = { macroStore.load() },
        saveMacros = { list -> macroStore.save(list) },
        executor = { command ->
            val r = linux.runOneShot(command, "", emptyMap(), 120)
            com.novainc.agt.deploy.MacroRunResult(r.exitCode, r.stdout, r.stderr)
        },
        appendRunLog = { id, text -> macroStore.appendRunLog(id, text) },
        deleteRunLog = { id -> macroStore.deleteRunLog(id) },
        redact = { text ->
            com.novainc.agt.vault.SecretRedactor.redact(text, vault.allValues())
        }
    )
    /** Update all (deploy platform, item 21): the walk the
     * update_all job runs, over the same stores and install
     * paths everything else uses. Its decisions come from on
     * device information only: the add-on candidate registry
     * (files/addons/candidates.json, read fresh on every
     * walk through the candidate store below; the one door
     * that writes it is the addon_candidates_set job), the
     * runtime records' own sources, and the git deployments'
     * recorded heads against the same head read the auto
     * deploy watcher makes. Its redeploys land in
     * DeploymentEngine.redeployGit with the deployment's
     * prior run state restored, exactly as a trigger's do.
     * The head fetcher is its own instance because the
     * watcher's is declared with the watcher below; the
     * fetcher is stateless apart from its HTTP client. */
    private val updateHeadFetcher = com.novainc.agt.deploy.GitHeadFetcher()
    /** The add-on candidate registry's file
     * (files/addons/candidates.json, beside the add-on
     * registry itself): the store the addon_candidates_set
     * job writes through its validation and the
     * addon_candidates_list job reads, and the same store
     * the update all walk below reads its candidates from,
     * fresh on every walk. */
    val addonCandidatesStore = com.novainc.agt.installs.AddonCandidatesStore(
        File(addons.addonsDir, "candidates.json")
    )
    val updateAll = com.novainc.agt.installs.UpdateAllService(
        loadAddons = { addons.list() },
        addonCandidate = { id ->
            addonCandidatesStore.read()
                .firstOrNull { it.id == id }
                ?.let {
                    com.novainc.agt.installs.AddonCandidate(
                        it.version, it.url, it.sha256
                    )
                }
        },
        installAddon = { url, sha, by -> addons.installFromUrl(url, sha, by) },
        loadRuntimes = { runtimeManager.list() },
        fetchRuntimePayload = { url ->
            val tmp = File(
                context.applicationContext.cacheDir, "update-all-runtime.zip"
            )
            try {
                com.novainc.agt.runtimes.RuntimeDownloads.fetch(url, tmp)
            } finally {
                tmp.delete()
            }
        },
        installRuntime = { name, url, sha, by ->
            runtimeManager.install(name, url, sha, by)
        },
        loadDeployments = { store.loadDeployments() },
        saveDeployments = { list -> store.saveDeployments(list) },
        fetchHead = { ref -> updateHeadFetcher.head(ref) },
        redeployGit = { deployment, startAfter ->
            deployEngine.redeployGit(deployment, startAfter)
        },
        wasRunning = { d -> supervisor.displayStatus(d) == "running" },
        noteLog = { id, line -> supervisor.noteLog(id, line) }
    )
    val jobEngine = JobEngine(
        store, desk, linux, supervisor, deployEngine, identity, vault, addons,
        groupService, runtimeManager, dashboardStore, macroService,
        installProgressStore, updateAll, addonCandidatesStore,
        deviceJobs = { kind, payload -> deviceServices.deviceJob(kind, payload) },
        screenOn = { screenOn() }
    )

    /** The live candidate ports for one group's balancer, in
     * membership order: the stored instances whose deployment
     * is live (not soft-deleted), whose process the supervisor
     * reports running, and that carry a port. Read fresh on
     * every connection, so a process death, a restore and a
     * membership change all take effect on the next connection
     * with no reconcile in between. */
    private fun liveInstancePorts(groupId: String): List<Int> {
        val group = store.loadGroups().firstOrNull { it.id == groupId }
            ?: return emptyList()
        val deployments = store.loadDeployments()
        return com.novainc.agt.deploy.InstanceGroups
            .storedInstances(group).mapNotNull { id ->
                val d = deployments.firstOrNull { it.id == id }
                    ?: return@mapNotNull null
                if (d.deletedAt != null) return@mapNotNull null
                if (!supervisor.isRunning(id)) return@mapNotNull null
                if (d.port <= 0) return@mapNotNull null
                d.port
            }
    }

    /** Note one balancer line (a refusal, a bind failure) into
     * every current member's deployment log, so the record of
     * the group's behaviour lives on the records involved. A
     * group with no members has nowhere to note to and the line
     * is dropped. */
    private fun noteGroupLog(groupId: String, line: String) {
        val group = store.loadGroups().firstOrNull { it.id == groupId }
            ?: return
        for (id in com.novainc.agt.deploy.InstanceGroups.storedInstances(group)) {
            try { supervisor.noteLog(id, line) } catch (e: Exception) { }
        }
    }

    /** Deploy triggers (deploy platform, items 2, 3, 4 and 7):
     * the git auto deploy watcher over the same store and deploy
     * path everything else uses. Its redeploy callback routes
     * through DeploymentEngine.redeployGit, the one landing every
     * trigger road ends at, and restores the deployment's prior
     * run state: a running deployment restarts on the new tree,
     * a stopped one only has its files updated. */
    private val gitHeadFetcher = com.novainc.agt.deploy.GitHeadFetcher()
    val gitAutoDeploy = com.novainc.agt.deploy.GitAutoDeployWatcher(
        loadDeployments = { store.loadDeployments() },
        saveDeployments = { list -> store.saveDeployments(list) },
        fetchHead = { ref -> gitHeadFetcher.head(ref) },
        redeploy = { deployment, _ ->
            val wasRunning = supervisor.displayStatus(deployment) == "running"
            deployEngine.redeployGit(deployment, startAfter = wasRunning)
            supervisor.noteLog(
                deployment.id,
                "redeployed by ${com.novainc.agt.deploy.DeployTriggers.SOURCE_GIT_AUTO_DEPLOY}"
            )
        }
    )
    private var triggersJob: Job? = null

    // ---- FeatureHost -------------------------------------------------
    // The remotely published, main-key-signed feature system. The
    // components are lazy so constructing the runtime stays cheap;
    // startAll loads the cached spec, and the fetcher is built once
    // the host's device id is known (first sync cycle).

    val featureRegistry: CapabilityRegistry by lazy {
        CapabilityRegistry.v2(
            addons.addonsDir,
            context.applicationContext.filesDir,
            addonInstalled = { id -> addons.list().any { it.manifest.id == id } }
        )
    }

    val featureActionLog: ActionLog by lazy {
        ActionLog(File(context.applicationContext.filesDir, "features/action-log.jsonl"))
    }

    /** The generation 2 data layer: spec queries, lists and
     * bindings read through here. */
    val dataEnv: com.novainc.agt.features.DataEnv by lazy {
        AppDataEnv(context.applicationContext, this)
    }

    /** The generation 2 offline action queue (atomic file). */
    val featureOfflineQueue: OfflineActionQueue by lazy {
        OfflineActionQueue(File(context.applicationContext.filesDir, "features"))
    }

    /** The generation 2 declarative monitor runner. Banners land
     * on its StateFlow for the shell to show; notifications go
     * through the alert catalogue. */
    val featureMonitors: com.novainc.agt.features.MonitorRunner by lazy {
        com.novainc.agt.features.MonitorRunner(
            File(context.applicationContext.filesDir, "features"),
            dataEnv
        ) { title, text ->
            AlertNotifier.notify(
                context.applicationContext, title, text, NotifyKind.ALERT
            )
        }
    }

    val featureExecutor: ActionExecutor by lazy {
        ActionExecutor(
            featureRegistry,
            FeatureDeploymentOps(),
            featureActionLog,
            dataEnv = dataEnv,
            offlineQueue = featureOfflineQueue,
            online = {
                val cm = context.applicationContext.getSystemService(
                    android.content.Context.CONNECTIVITY_SERVICE
                ) as android.net.ConnectivityManager
                cm.activeNetwork != null
            },
            monitorToggle = { id, arm ->
                featureMonitors.toggle(
                    id, arm,
                    featureHost.current?.gen2?.monitors
                        ?.map { it.id }?.toSet() ?: emptySet()
                )
            }
        )
    }

    val featureCache: FeatureCache by lazy {
        FeatureCache(
            File(context.applicationContext.filesDir, "features"),
            deviceId()
        ) { body, sig ->
            FeatureVerifier.verifyMainOnly(
                body, sig, AgentTrust.mainPublicKey(store.loadSettings())
            )
        }
    }

    val featureValidator: FeatureValidator by lazy {
        FeatureValidator(
            expectedDeviceId = deviceId(),
            appVersionCode = com.novainc.agt.BuildConfig.VERSION_CODE.toLong(),
            iconNames = com.novainc.agt.ui.IconKind.entries.map { it.name }.toSet(),
            capabilities = featureRegistry,
            deploymentExists = { id -> store.loadDeployments().any { it.id == id } },
            addonExists = { id -> addons.list().any { it.manifest.id == id } }
        )
    }

    val featureHost: FeatureHost by lazy {
        FeatureHost(featureCache, featureValidator)
    }

    /**
     * The signed spec bundled in the APK, verified and validated,
     * or null when the bundle does not verify. This is the fresh
     * node floor: a new device id has no published spec addressed
     * to it, so without the bundle it would sit on the compiled
     * shell until Phoenix publishes for it. The validator here is
     * the one place allowBootstrapDeviceId is true; network and
     * cache validation never accept the sentinel envelope.
     */
    fun bundledBootstrapSpec(): com.novainc.agt.features.ValidatedSpec? {
        return try {
            val text = context.applicationContext.assets
                .open(com.novainc.agt.features.FeatureBootstrap.ASSET_NAME)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            val validator = FeatureValidator(
                expectedDeviceId = deviceId(),
                appVersionCode =
                    com.novainc.agt.BuildConfig.VERSION_CODE.toLong(),
                iconNames =
                    com.novainc.agt.ui.IconKind.entries.map { it.name }.toSet(),
                capabilities = featureRegistry,
                deploymentExists = { id ->
                    store.loadDeployments().any { it.id == id }
                },
                addonExists = { id -> addons.list().any { it.manifest.id == id } },
                allowBootstrapDeviceId = true
            )
            com.novainc.agt.features.FeatureBootstrap.load(
                text,
                AgentTrust.mainPublicKey(store.loadSettings()),
                validator
            )
        } catch (e: Exception) {
            null
        }
    }

    /** The fetch transport: Firebase pointer as the hint, the
     * desk's feature_specs as the content. Every failure reads
     * as null. */
    private val featureTransport = object : FeatureTransport {
        override fun pointerVersion(hostId: String): Long? =
            firebase.featurePointerVersion.takeIf { it > 0 }

        override fun fetchVersion(hostId: String, version: Long): RemoteSpec? =
            desk.fetchFeatureSpec(hostId, version)

        override fun fetchLatest(hostId: String): RemoteSpec? =
            desk.fetchLatestFeatureSpec(hostId)

        override fun fetchRecent(hostId: String, limit: Int): List<RemoteSpec> =
            desk.fetchRecentFeatureSpecs(hostId, limit)

        override fun latestVersion(hostId: String): Long? =
            desk.fetchLatestFeatureVersion(hostId)
    }

    @Volatile
    private var featureFetcher: FeatureFetcher? = null

    @Volatile
    private var featureFetcherKey: String = ""

    /** Build (or rebuild, when the main key changed) the fetcher
     * once the host id is known. Called from the sync cycle. */
    private fun ensureFeatureFetcher(hid: String) {
        val mainKey = AgentTrust.mainPublicKey(store.loadSettings())
        if (featureFetcher != null && featureFetcherKey == mainKey) return
        featureFetcherKey = mainKey
        featureFetcher = FeatureFetcher(
            hostId = hid,
            transport = featureTransport,
            cache = featureCache,
            validator = featureValidator,
            mainPublicKeyB64 = mainKey,
            onAccepted = { spec ->
                featureHost.onNetworkAccepted(spec)
                // P2.3: keep the persisted Exit Watch enablement
                // flag in step with the active spec, so the next
                // service start collects only while enabled.
                try {
                    com.novainc.agt.features.ExitWatchEnablementStore(
                        context.applicationContext.filesDir
                    ).write(
                        com.novainc.agt.features.ExitWatchGate.enabledFor(spec)
                    )
                } catch (e: Exception) { }
            }
        )
    }

    /** Deployment operations for feature actions, over the same
     * supervisor and snapshot engine the UI itself uses. This is
     * the phone owner's UI path: the caller is the owner acting
     * locally, not an agent, so no agent authorization applies
     * here. As defense in depth (remediation P0.5, local side),
     * every operation still loads the deployment's stored owner
     * record through DeploymentEngine.storedOwner and asserts it
     * is present before acting, so a deployment row with no
     * readable owner record is never acted on by id alone. At
     * this integration point neither ProcessSupervisor nor
     * DeploymentEngine exposes an overload that accepts an owner
     * argument, so the verified owner is recorded here and not
     * threaded further; when such overloads land, pass the owner
     * returned by findOwned through instead of dropping it. */
    private inner class FeatureDeploymentOps : DeploymentOps {
        override fun exists(id: String): Boolean =
            store.loadDeployments().any { it.id == id && it.deletedAt == null }

        private fun find(id: String) =
            store.loadDeployments().firstOrNull { it.id == id }
                ?: throw IllegalStateException("deployment not found: $id")

        /** Load a deployment together with its stored owner,
         * asserted non-null: a null owner record means the row
         * could not be read as stored, and the operation refuses
         * rather than acting on the id alone. An empty owner is
         * the stored record for a deployment the phone owner
         * created locally, and is a valid, present record. */
        private fun findOwned(id: String): Pair<Deployment, String> {
            val d = find(id)
            val owner: String? = DeploymentEngine.storedOwner(d)
            val checkedOwner = checkNotNull(owner) {
                "deployment $id has no stored owner record"
            }
            return d to checkedOwner
        }

        override fun start(id: String): String {
            val (d, _) = findOwned(id)
            supervisor.start(d)
            return "Started ${d.name}"
        }

        override fun stop(id: String): String {
            val (d, _) = findOwned(id)
            supervisor.stop(id)
            return "Stopped ${d.name}"
        }

        override fun restart(id: String): String {
            val (d, _) = findOwned(id)
            supervisor.restart(d)
            return "Restarted ${d.name}"
        }

        override fun snapshot(id: String): String {
            val (d, _) = findOwned(id)
            val file = deployEngine.snapshot(d)
            return "Snapshot saved: ${file.name}"
        }

        override fun delete(id: String, windowDays: Int): String {
            val (d, _) = findOwned(id)
            if (!deployEngine.softDelete(id, windowDays)) {
                throw IllegalStateException("deployment not found: $id")
            }
            return "Deleted ${d.name}. Restorable from Settings " +
                "for $windowDays days"
        }

        override fun createFromTemplate(
            templateId: String,
            params: Map<String, String>
        ): String {
            val template = com.novainc.agt.deploy.Templates.all
                .firstOrNull { it.id == templateId }
                ?: throw IllegalStateException("unknown template: $templateId")
            val taken = store.loadDeployments()
                .filter { it.deletedAt == null }
                .map { it.name }
                .toSet()
            var name = params["name"]?.takeIf { it.isNotBlank() }
                ?: template.name
            if (name in taken) {
                var suffix = 2
                while ("$name $suffix" in taken) suffix++
                name = "$name $suffix"
            }
            val port = params["port"]?.toIntOrNull() ?: template.port
            val env = template.env + params.filterKeys {
                it != "name" && it != "port"
            }
            val created = deployEngine.createFromTemplate(
                template, name, port = port, env = env
            )
            supervisor.start(created)
            return "Created and started $name from the ${template.name} template"
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var syncJob: Job? = null
    private var watchdogJob: Job? = null
    private var repinJob: Job? = null

    /** When a pin pass last ran, from either the watchdog
     * tick or the repin loop. The dark repin pass skips
     * while this stamp is fresh, because the watchdog
     * pins on the same dark cadence. See
     * CadencePolicy.shouldRepin for the full reasoning. */
    @Volatile
    private var lastPinAtMs: Long = 0L
    private var featurePollJob: Job? = null
    private var hostId: String? = null

    /** Durable per deployment log offsets with file identity,
     * so a restart resumes shipping instead of reshipping the
     * tail, and the syncer that caps dark lines per sync. */
    private val logOffsetStore = LogOffsetStore(
        java.io.File(
            context.applicationContext.filesDir,
            "agt/log-offsets.json"
        )
    )
    private val logSyncer = DeploymentLogSyncer(
        store = logOffsetStore,
        upload = { hostId, deploymentId, lines ->
            desk.uploadLogs(hostId, deploymentId, lines)
        },
        redact = { text ->
            com.novainc.agt.vault.SecretRedactor.redact(
                text, vault.allValues()
            )
        }
    )
    private val syncedDeploymentHashes = mutableMapOf<String, Int>()
    private var syncCycleCount: Long = 0L
    private var alertsWired = false

    /** Linux readiness, and it means exactly one thing: a real
     * native shell answered its echo probe. It starts false and is
     * set only by the self-test's verdict, never from file checks:
     * the file-based reading this replaces reported ready through
     * shipped builds whose shell could not start at all (the
     * false-alive reading). Whether the bootstrap is installed is
     * a separate question, and linux.isInstalled() answers it
     * where that is what is meant (the install flow). */
    private val _linuxReady = MutableStateFlow(false)
    val linuxReady: StateFlow<Boolean> = _linuxReady.asStateFlow()

    /** The self-test verdict: whether a real shell answered its
     * echo, proven once per service start and again after a fresh
     * install completes. Never inferred from file existence:
     * three shipped builds reported a ready tree whose bash could
     * not start. */
    private val _linuxConsoleOk = MutableStateFlow(false)
    val linuxConsoleOk: StateFlow<Boolean> = _linuxConsoleOk.asStateFlow()

    private val _linuxDetail = MutableStateFlow("")
    val linuxDetail: StateFlow<String> = _linuxDetail.asStateFlow()

    /** The native diagnostic report (NativeLinux.diagnose): the
     * bootstrap version, content hashes of the binaries the
     * shell's start depends on, and the probe's own words. Rides
     * telemetry as linuxLadder, the field name kept from the
     * guest era so existing readers keep working, so a shell that
     * cannot start explains itself from the phone. */
    private val _linuxLadder = MutableStateFlow("")
    val linuxLadder: StateFlow<String> = _linuxLadder.asStateFlow()

    private val _installProgress = MutableStateFlow(0f)
    val installProgress: StateFlow<Float> = _installProgress.asStateFlow()

    private val _installStatus = MutableStateFlow("")
    val installStatus: StateFlow<String> = _installStatus.asStateFlow()

    private val _installing = MutableStateFlow(false)
    val installing: StateFlow<Boolean> = _installing.asStateFlow()

    private val _setupPaused = MutableStateFlow(false)
    val setupPaused: StateFlow<Boolean> = _setupPaused.asStateFlow()

    @Volatile
    private var setupPauseRequested: Boolean = false

    @Volatile
    private var setupForceRepair: Boolean = false

    // Consecutive identical bootstrap failures. A
    // deterministic extraction or merge defect fails the
    // same way every attempt, so automatic retry stops
    // at the BootstrapAutoStart bound instead of
    // reextracting forever. Repair tap resets the count.
    private var bootstrapFailureSignature: String = ""
    private var bootstrapFailureCount: Int = 0

    /** Owner pause: the download stops at the next progress
     * tick, held bytes stay on disk, resume continues from
     * the held partial through the Range road. */
    fun pauseLinuxSetup() {
        if (!_installing.value) return
        setupPauseRequested = true
        _setupPaused.value = true
        _installStatus.value = "Linux setup pausing, " +
            "downloaded bytes are held for resume"
        refreshBootstrapState()
    }

    fun resumeLinuxSetup() {
        setupPauseRequested = false
        _setupPaused.value = false
        installLinux(forceRepair = setupForceRepair)
    }

    private val _bootstrapState = MutableStateFlow(
        com.novainc.agt.linux.NativeLinux.BootstrapState(
            com.novainc.agt.linux.NativeLinux.BootstrapStage.NOT_STARTED,
            0, "Linux setup has not started"
        )
    )
    val bootstrapState: StateFlow<
        com.novainc.agt.linux.NativeLinux.BootstrapState> =
        _bootstrapState.asStateFlow()

    @Volatile
    private var bootstrapRepairAttempted: Boolean = false

    fun refreshBootstrapState() {
        val next = linux.bootstrapState(
            installing = _installing.value,
            percent = (_installProgress.value * 100).toInt(),
            message = _installStatus.value
        )
        if (_bootstrapState.value != next) {
            _bootstrapState.value = next
        }
    }

    /** Exact gate message for Console and dashboard. Null
     * means shell preflight passes and a session may spawn. */
    fun linuxShellGateMessage(): String? {
        val missing = linux.shellPreflightMissing(linux.homeDir)
        if (missing.isEmpty() && linux.isInstalled()) return null
        refreshBootstrapState()
        val state = _bootstrapState.value
        return state.message + if (missing.isNotEmpty()) {
            " Missing " + missing.size + " Linux files. " +
                "Setup starts automatically, progress is " +
                "below, exact paths are in Settings."
        } else ""
    }

    /** The desk sync truth: the last cycle's error (null when the
     * last cycle landed) and when a cycle last landed. The legs card
     * reads these, so "Live" means a sync actually arrived, never just
     * that a key exists. */
    private val _syncError = MutableStateFlow<String?>(null)
    val syncError: StateFlow<String?> = _syncError.asStateFlow()

    private val _lastSyncOkMs = MutableStateFlow(0L)
    val lastSyncOkMs: StateFlow<Long> = _lastSyncOkMs.asStateFlow()

    private var tunnelDownAlerted = false

    /** Ensure a device id exists; the id is stable per phone, forever. */
    fun deviceId(): String =
        store.updateSettings { s ->
            if (s.deviceId.isNotEmpty()) s
            else s.copy(deviceId = "agt-" + UUID.randomUUID().toString().take(8))
        }.deviceId

    fun pairingCode(): String =
        store.updateSettings { s ->
            if (s.pairingCode.isNotEmpty()) s
            else s.copy(
                // A freshly minted code here is a main-agent
                // bootstrap code: it carries no agent label.
                pairingCode = (100000..999999).random().toString(),
                pairingAgentId = ""
            )
        }.pairingCode

    /** Mint the one outstanding pairing code for one agentId: a
     * pair job presenting this code plus that agent's public key
     * adds an AGENT entry for the id, leaving the main agent's key
     * untouched. Minting replaces any code already outstanding, the
     * same one-slot rule the pairing code has always had. */
    fun mintAgentPairingCode(agentId: String): String {
        val code = (100000..999999).random().toString()
        store.updateSettings { s -> s.copy(pairingCode = code, pairingAgentId = agentId.trim()) }
        return code
    }

    /** Revoke one admitted agent from the phone itself (the Agent
     * screen's revoke button). The main agent cannot be revoked;
     * AgentTrust refuses and this returns false. A landed revoke
     * also wipes the agent's vault: revocation ends its access to
     * its secrets along with its trust. */
    fun revokeAgent(agentId: String): Boolean {
        var change: com.novainc.agt.agent.AgentTrust.Change? = null
        store.updateSettings { s ->
            val ch = com.novainc.agt.agent.AgentTrust.revokeAgent(s, agentId)
            change = ch
            ch.settings ?: s
        }
        val revoked = change?.settings != null
        if (revoked) vault.wipe(agentId)
        return revoked
    }

    private val processCpuSampler = ProcessCpu.Sampler()

    private fun tunnelStatsJson(encoded: String?): JsonObject {
        val stats = com.novainc.agt.legs.TunnelPlan.ProtocolStats.decode(encoded)
        return JsonObject().apply {
            addProperty("drops", stats.drops)
            addProperty("reconnects", stats.reconnects)
            addProperty("reconnectTotalMs", stats.reconnectTotalMs)
            addProperty("reconnectSlowestMs", stats.reconnectSlowestMs)
            addProperty("lastReconnectMs", stats.lastReconnectMs)
        }
    }

    @Volatile
    private var lastFullTelemetry: JsonObject? = null

    @Volatile
    private var lastFullTelemetryAtMs: Long = 0L

    fun telemetryJson(): JsonObject = telemetryJson(null)

    /**
     * Firebase presence telemetry. Lit pace keeps the full
     * reading. Dark pace reuses a recent full snapshot
     * from desk sync when one stands, and otherwise builds
     * the light reading. Presence still carries version,
     * key state, tunnel state, deployment rows, counts,
     * watchdog truth and fresh seen stamps. Device detail,
     * process CPU rows and long log tails ride desk sync,
     * where their readers already look.
     */
    private fun firebaseTelemetryJson(): JsonObject {
        if (screenOn()) return telemetryJson()
        val cached = lastFullTelemetry
        val age = System.currentTimeMillis() -
            lastFullTelemetryAtMs
        if (cached != null && age in 0L..720_000L) {
            return cached.deepCopy().apply {
                val now = System.currentTimeMillis()
                addProperty("last_seen", now)
                addProperty("lastSeen", now)
                addProperty(
                    "firebaseKeySet",
                    firebase.hasUsableKey(store.loadSettings())
                )
                addProperty("tunnelState", tunnel.state.value.name)
                addProperty(
                    "tunnelConnections",
                    tunnel.connectionCount.value
                )
            }
        }
        return telemetryJson(null, light = true)
    }

    /** Telemetry against a deployments list the caller
     * already loaded this cycle, so the desk sync cycle
     * loads deployments once and shares the list between
     * the host row and the deployment upserts. Settings
     * load once here either way. Before this, one call
     * loaded settings four times and deployments twice. */
    private fun telemetryJson(
        knownDeployments: List<Deployment>?
    ): JsonObject = telemetryJson(knownDeployments, light = false)

    private fun telemetryJson(
        knownDeployments: List<Deployment>?,
        light: Boolean
    ): JsonObject {
        val settings = store.loadSettings()
        val t = Telemetry.read(context)
        val built = JsonObject().apply {
            addProperty("battery", t?.batteryPercent)
            addProperty("batteryCharging", t?.batteryCharging)
            addProperty("storageFreeGb", t?.storageFreeGb)
            addProperty("memoryAvailGb", t?.memoryAvailGb)
            addProperty("uptimeSec", (t?.deviceUptimeMs ?: 0L) / 1000)
            addProperty("fcmToken", settings.fcmToken)
            addProperty("linuxReady", _linuxReady.value)
            addProperty("linuxConsoleOk", _linuxConsoleOk.value)
            addProperty("linuxDetail", _linuxDetail.value.take(160))
            addProperty(
                "linuxLadder",
                _linuxLadder.value.take(if (light) 300 else 1800)
            )
            addProperty(
                "appVersion",
                com.novainc.agt.BuildConfig.VERSION_NAME + " " +
                    com.novainc.agt.BuildConfig.FLAVOR_NAME
            )
            addProperty(
                "appFlavor",
                com.novainc.agt.BuildConfig.FLAVOR_NAME
            )
            addProperty("firebaseKeySet", firebase.hasUsableKey(settings))
            addProperty("activationState", activation.state.value.name)
            addProperty("activationDetail", activation.detail.value.take(160))
            addProperty("nodeHostname", nodeHostname(settings))
            addProperty("nodeFingerprint", activation.fingerprint())
            addProperty("tunnelState", tunnel.state.value.name)
            addProperty("tunnelDetail", tunnel.detail.value.take(160))
            addProperty(
                "tunnelLog",
                tunnel.recentOutput().joinToString("\n")
                    .takeLast(if (light) 700 else 3500)
            )
            addProperty(
                "tunnelProtocol",
                com.novainc.agt.legs.TunnelPlan.protocolFromWord(
                    settings.tunnelProtocol
                ).flagValue
            )
            addProperty("tunnelConnections", tunnel.connectionCount.value)
            addProperty("tunnelDroppedLogLines", tunnel.droppedLogLines())
            add("tunnelStats", JsonObject().apply {
                add("quic", tunnelStatsJson(settings.tunnelStatsQuic))
                add("http2", tunnelStatsJson(settings.tunnelStatsHttp2))
            })
            addProperty("syncError", _syncError.value ?: jobEngine.lastPollError ?: "")
            addProperty("installStatus", _installStatus.value.take(120))
            try {
                val detected = detectedDevice()
                addProperty("deviceModel", detected.model)
                addProperty("deviceAbi", detected.arch?.abi ?: "")
                addProperty("deviceRamBytes", detected.totalRamBytes)
                addProperty("deviceProfile", detected.profileText())
                addProperty(
                    "bootstrapStage",
                    _bootstrapState.value.stage.name
                )
                addProperty(
                    "bootstrapPercent",
                    _bootstrapState.value.percent
                )
            } catch (e: Exception) { }
            // The deployments list the reconciler trusts:
            // running rows with id, name, port, status and
            // slug, an explicit empty list when none run,
            // and the counts kept beside it for older
            // readers. No env values or secrets in a row.
            val allDeployments = knownDeployments ?: store.loadDeployments()
            add(
                "deployments",
                TelemetryDeployments.rowsJson(
                    allDeployments,
                    statusOf = { supervisor.displayStatus(it) },
                    slugOf = {
                        com.novainc.agt.deploy.DeploymentEngine.storedSlug(it)
                            .ifBlank { com.novainc.agt.ui.slugify(it.name) }
                    },
                    nowMs = System.currentTimeMillis()
                )
            )
            addProperty("deploymentsCount", allDeployments.size)
            addProperty("last_seen", System.currentTimeMillis())
            addProperty("lastSeen", System.currentTimeMillis())
            // FeatureHost acceptance, reported so the publisher can
            // confirm delivery: the active spec version and the
            // network watermark (the highest version ever accepted).
            addProperty("featureSpecVersion", featureHost.current?.specVersion ?: 0)
            addProperty("featureWatermark", featureHost.watermark())
            // Exit Watch streams only while its feature is enabled
            // by the active spec: a kill-switch spec (the feature
            // disabled or absent) stops the stream with no rebuild.
            if (!light && featureHost.current?.visibleFeatures
                    ?.any { it.id == "exit-watch" } == true
            ) {
                add("exitWatch", ExitWatch.recentJson(context))
                addProperty("lastExitReason", ExitWatch.lastReasonName(context))
            }
            addProperty("running", allDeployments.count { supervisor.displayStatus(it) == "running" })
            try {
                val w = watchdog.state
                add("watchdog", JsonObject().apply {
                    addProperty("lastTickAtMs", w.lastTickAtMs)
                    addProperty("tickCount", w.tickCount)
                    addProperty("desired", w.desiredCount)
                    addProperty("running", w.runningCount)
                    add("missing", com.google.gson.JsonArray().apply {
                        w.missingNames.forEach { add(it) }
                    })
                    add("held", com.google.gson.JsonArray().apply {
                        w.heldNames.forEach { add(it) }
                    })
                    addProperty("lastHealName", w.lastHealName)
                    addProperty("lastHealAtMs", w.lastHealAtMs)
                    addProperty("watchers", w.watcherCount)
                    addProperty("fleetPeers", w.fleetPeers)
                    addProperty("fleetOnline", w.fleetOnline)
                    addProperty("fleetQueued", w.fleetQueued)
                    addProperty("oomScoreAdj", w.oomScoreAdj)
                    addProperty("pinDetail", w.pinDetail)
                    addProperty("pinnedCount", w.pinnedCount)
                    addProperty("memAvailableBytes", w.memAvailableBytes)
                    addProperty("swapUsedBytes", w.swapUsedBytes)
                    addProperty("browserCount", w.browserCount)
                    addProperty("browserBytes", w.browserBytes)
                    addProperty("lastDiedName", w.lastDiedName)
                    addProperty("lastDiedReason", w.lastDiedReason)
                    addProperty("lastDiedAtMs", w.lastDiedAtMs)
                })
            } catch (e: Exception) {
            }
            add("residualCounters", JsonObject().apply {
                addProperty("startedAtMs", ResidualCounters.startedAtMs())
                addProperty("shellSessions", shellSessions.size)
                addProperty(
                    "shellTranscriptChars",
                    shellSessions.values.sumOf { it.transcriptLength() }
                )
                add("rows", com.google.gson.JsonArray().apply {
                    ResidualCounters.snapshot(40).forEach { row ->
                        add(JsonObject().apply {
                            addProperty("name", row.name)
                            addProperty("count", row.count)
                            addProperty("totalMs", row.totalMs)
                            addProperty("maxMs", row.maxMs)
                            addProperty("bytes", row.bytes)
                        })
                    }
                })
            })
            if (!light) try {
                add("devices", deviceServices.telemetrySummary())
            } catch (e: Exception) { }
            // Per process CPU counters: counts and shares
            // only, bounded, heaviest first. Light presence
            // skips the sampler and process store load.
            if (!light) try {
                val labelled = mutableListOf<Pair<String, Long>>()
                labelled.add("app" to android.os.Process.myPid().toLong())
                labelled.add("tunnel" to tunnel.processPid())
                labelled.add("desk" to deskSupervisor.processPid())
                for (record in store.loadProcesses()) {
                    if (supervisor.isRunning(record.deploymentId)) {
                        labelled.add(record.deploymentId to record.pid)
                    }
                }
                add(
                    "processCpu",
                    ProcessCpu.rowsJson(processCpuSampler.sample(labelled))
                )
            } catch (e: Exception) {
            }
        }
        if (!light && !screenOn()) {
            lastFullTelemetry = built.deepCopy()
            lastFullTelemetryAtMs = System.currentTimeMillis()
        }
        return built
    }

    /** The detected phone facts and chosen profile. The
     * first launch surface and Settings show exactly this,
     * so the owner sees the RAM, CPU and profile the app
     * chose without knowing any of it beforehand. */
    fun detectedDevice(): DetectedDevice = linux.detectedDevice()

    /**
     * Apply the detected profile caps to the live knobs:
     * deployment quotas here, restore stagger at the
     * restore call, governor pressure in DeviceServices,
     * child heap in the Linux environment. Full profile
     * writes the long standing defaults back, so the main
     * phone is unchanged. A profile never flips an existing
     * deployment or a deliberate stop; caps govern new
     * work and restore pacing only.
     */
    fun applyDeviceProfile(): DetectedDevice {
        val detected = detectedDevice()
        AgentQuotas.maxDeploymentsPerAgent =
            detected.caps.maxDeploymentsPerAgent
        AgentQuotas.maxTotalDeployments =
            detected.caps.maxTotalDeployments
        return detected
    }

    /** Detection is informational only. It never gates
     * setup: a fresh or broken phone starts its Linux
     * setup on service start with the profile it chose,
     * and the owner can override the profile later in
     * Settings. The 1.7.42 Infinix sat at not started
     * 0 percent because this gate waited for a Continue
     * tap below the fold, and Repair and Retry funnelled
     * through the same gate, so both buttons were dead. */
    fun markDeviceProfileSeen() {
        store.updateSettings { it.copy(deviceProfileSeen = true) }
        if (!linux.isInstalled()) installLinux()
    }

    fun awaitingDeviceProfile(): Boolean = false

    /** First-run Linux install, with progress the UI can show. A
     * failed or interrupted install retries on its own after a
     * minute: the promise is that Linux is part of the app, so a
     * dead install never just sits there waiting for a human. */
    fun repairLinux() {
        // Broken sessions must not survive repair: their
        // keeper may already have stopped bounded, and a
        // fresh session is raised only after preflight.
        synchronized(shellSessionsLock) {
            shellSessions.values.forEach { it.close() }
            shellSessions.clear()
        }
        _linuxReady.value = false
        _linuxConsoleOk.value = false
        setupPauseRequested = false
        _setupPaused.value = false
        bootstrapFailureSignature = ""
        bootstrapFailureCount = 0
        installLinux(forceRepair = true)
    }

    fun installLinux(forceRepair: Boolean = false) {
        linux.ensureBaseDirs()
        // Auto start policy: missing or broken bootstrap
        // starts here on service start, upgrade, Repair
        // tap and Retry tap alike. Detection never gates.
        // Pause is the only owner stop.
        val action = com.novainc.agt.core.BootstrapAutoStart.decide(
            installed = linux.isInstalled(),
            missingCount = linux.missingBootstrapPaths().size,
            notShipped = linux.bootstrapNotShippedMessage() != null,
            installing = _installing.value,
            paused = setupPauseRequested,
            forceRepair = forceRepair,
            deviceProfileSeen =
                store.loadSettings().deviceProfileSeen == true
        )
        if (action ==
            com.novainc.agt.core.BootstrapAutoStart.Action.WAIT_INSTALLING
        ) return
        if (action ==
            com.novainc.agt.core.BootstrapAutoStart.Action.WAIT_PAUSED
        ) {
            _setupPaused.value = true
            _installStatus.value = "Linux setup paused. " +
                "Downloaded bytes are held, tap Resume " +
                "setup to continue from there."
            refreshBootstrapState()
            return
        }
        if (linux.isInstalled() && !forceRepair) {
            refreshBootstrapState()
            runLinuxSelfTest()
            return
        }
        // No confirmation gate, ever. Detection chose the
        // profile from this phone capacity and capability,
        // setup starts now, on WiFi or mobile data, with
        // the pack size named and pause in the owner hand.
        try {
            store.updateSettings { it.copy(deviceProfileSeen = true) }
        } catch (e: Exception) { }
        val notShipped = linux.bootstrapNotShippedMessage()
        if (notShipped != null) {
            // Plain honest state, no retry timer: waiting
            // cannot produce a bootstrap that is not in the
            // APK. Core shell, dashboard and fleet pairing
            // carry on. An update carrying this phone CPU
            // bootstrap clears this on its own first start.
            _installStatus.value = notShipped
            _linuxDetail.value = notShipped.take(160)
            refreshBootstrapState()
            return
        }
        setupForceRepair = forceRepair
        setupPauseRequested = false
        _setupPaused.value = false
        _installing.value = true
        if (_installProgress.value >= 1f) _installProgress.value = 0f
        val detected = try { detectedDevice() } catch (e: Exception) { null }
        _installStatus.value = (if (forceRepair) {
            "Repairing Linux, preserving identity, pairing, home, deployments and settings. "
        } else {
            "Setting up Linux automatically. "
        }) + if (detected != null) {
            "Detected " + detected.model + ", " +
                detected.ramText() + " RAM, " +
                (detected.arch?.abi ?: "unknown CPU") + ", " +
                detected.profileText() + " profile. " +
                "The signed Linux pack downloads once, about " +
                "57 MB on armv7, WiFi or mobile data, pause " +
                "anytime and resume keeps held bytes."
        } else {
            "The signed Linux pack downloads once, pause " +
                "anytime and resume keeps held bytes."
        }
        refreshBootstrapState()
        scope.launch {
            val result = linux.install({ p, status ->
                if (setupPauseRequested) {
                    throw IllegalStateException(
                        "Linux setup paused by owner. " +
                            "Downloaded bytes are held and " +
                            "resume continues from there."
                    )
                }
                _installProgress.value = p / 100f
                _installStatus.value = status
                refreshBootstrapState()
            }, forceRepair = forceRepair)
            var autoRetry = true
            result.onFailure { e ->
                val failureMessage =
                    e.message ?: e.javaClass.simpleName
                if (failureMessage == bootstrapFailureSignature) {
                    bootstrapFailureCount += 1
                } else {
                    bootstrapFailureSignature = failureMessage
                    bootstrapFailureCount = 1
                }
                autoRetry =
                    com.novainc.agt.core.BootstrapAutoStart
                        .shouldAutoRetry(
                            failureMessage, bootstrapFailureCount
                        )
                _installStatus.value = if (setupPauseRequested) {
                    "Linux setup paused. Downloaded bytes are " +
                        "held, tap Resume setup to continue " +
                        "from there."
                } else {
                    (if (forceRepair) {
                        "Linux repair failed: "
                    } else {
                        "Install failed: "
                    }) + failureMessage + if (autoRetry) {
                        " Retrying automatically, held bytes resume."
                    } else {
                        " Automatic retry stopped after " +
                            bootstrapFailureCount +
                            " identical failures, so the phone " +
                            "is not reextracting the same defect " +
                            "forever. The downloaded pack is " +
                            "kept on this phone. Tap Repair " +
                            "Linux to try again, or update AGT " +
                            "for a fixed setup road."
                    }
                }
                _linuxDetail.value = _installStatus.value.take(160)
            }
            if (result.isSuccess) {
                bootstrapFailureSignature = ""
                bootstrapFailureCount = 0
            }
            _installing.value = false
            refreshBootstrapState()
            // An installed bootstrap is not a ready Linux:
            // readiness is the self-test's verdict (a shell
            // actually answered), so a finished install goes
            // straight to the probe. A bootstrap that did not
            // install retries on its own.
            if (linux.isInstalled()) {
                _installProgress.value = 1f
                _installStatus.value = "Linux bootstrap ready"
                refreshBootstrapState()
                runLinuxSelfTest()
            } else if (!setupPauseRequested && autoRetry &&
                linux.bootstrapNotShippedMessage() == null) {
                // Transient failure, network drop or
                // manifest failure: retry on its own, held
                // partial bytes resume through the Range
                // road, no owner tap needed. A deterministic
                // extraction defect stops at the bound
                // above with its exact error standing.
                delay(20_000)
                if (!setupPauseRequested && !linux.isInstalled()) {
                    installLinux(forceRepair = forceRepair)
                }
            }
        }
    }

    /** True while the self-test retry loop is running. The loop is
     * the difference between a shell that failed one probe at
     * service start staying dead until the next start, and the
     * shell raising itself once whatever blocked the probe clears. */
    @Volatile
    private var selfTestRetrying: Boolean = false

    /** Run the Linux self-test in the background and cache its
     * verdict for telemetry. Async on purpose: service start never
     * waits on it, and a shell that cannot run reports itself
     * within seconds instead of being discovered by the owner. A
     * failed verdict is not final: the retry loop below re-runs
     * the probe on the CadencePolicy pace until the shell
     * answers, thirty seconds lit and five minutes dark,
     * because a shell that is not raised is a shell that does
     * not exist, and nothing else in the app asks again the
     * question. Screen on runs one attempt at once. */
    private fun runLinuxSelfTest() {
        scope.launch {
            runLinuxSelfTestAttempt()
            if (!_linuxConsoleOk.value && !selfTestRetrying) {
                selfTestRetrying = true
                try {
                    while (!_linuxConsoleOk.value) {
                        delay(
                            CadencePolicy.shellSelfTestRetryMs(
                                screenOn()
                            )
                        )
                        runLinuxSelfTestAttempt()
                    }
                } finally {
                    selfTestRetrying = false
                }
            }
        }
    }

    /** One self-test attempt: probe, cache the verdict, and raise
     * the primary shell on success. */
    private suspend fun runLinuxSelfTestAttempt() {
        if (!linux.isInstalled()) return
        try {
            val d = linux.diagnose()
            _linuxConsoleOk.value = d.consoleOk
            // Readiness is this same verdict: the probe
            // answered. The native shell has no start shapes:
            // it starts as a process of the app or the
            // failure is printed in the open.
            _linuxReady.value = d.consoleOk
            if (d.consoleOk) {
                bootstrapRepairAttempted = false
                refreshBootstrapState()
            } else if (!_installing.value &&
                !bootstrapRepairAttempted &&
                linux.bootstrapNotShippedMessage() == null) {
                // Broken partial state from an interrupted
                // download, extract or upgrade: marker may
                // claim installed while loader, real bash or
                // home paths are missing, or shell probe
                // fails. Self heal once through signed pack
                // repair, preserving identity and data.
                bootstrapRepairAttempted = true
                _installStatus.value =
                    "Linux shell probe failed, repairing signed bootstrap"
                refreshBootstrapState()
                repairLinux()
            }
            _linuxLadder.value = d.report
            _linuxDetail.value = d.detailLine.take(160)
            // Startup is not finished until the shell itself
            // is raised. Every road back to life (sticky
            // restart, the watchdog chain, boot, the comeback
            // alarm) funnels into startAll and therefore into
            // this self-test, so a shell that answers its
            // probe raises its primary shell here, with no
            // user action: the session takes its place in the
            // registry under the Console tab's own key
            // (host-0) and simply lives there, owned by this
            // runtime. The raise is gated on the service
            // running, because the shell's keeper lives and
            // dies with the foreground service: a shell is
            // never raised into a runtime whose service is
            // down (a settings-screen install retry can reach
            // this self-test with the service stopped, and
            // there the probe verdict is all that runs).
            if (d.consoleOk && AgtService.running.value) {
                try { shellSession("host-0", "/root") } catch (e: Exception) { }
            }
        } catch (e: Exception) {
            _linuxConsoleOk.value = false
            _linuxReady.value = false
            _linuxDetail.value = (e.message ?: "Linux self-test failed").take(160)
        }
    }

    /** Wire every real-time alert path once: supervisor events, tunnel
     * transitions, and Phoenix alerts pushed through the Firebase
     * doorbell node all land as phone notifications via AlertNotifier. */
    private fun wireAlerts() {
        if (alertsWired) return
        alertsWired = true
        val appContext = context.applicationContext
        supervisor.onEvent = { title, text ->
            val kind = when {
                title.contains("down") -> NotifyKind.CRITICAL
                title.contains("back up") -> NotifyKind.STATUS
                else -> NotifyKind.ALERT
            }
            AlertNotifier.notify(appContext, title, text, kind)
        }
        firebase.onAlert = { title, message, kind -> AlertNotifier.notify(appContext, title, message, kind) }
        jobEngine.onJobEvent = { kind, title, text -> AlertNotifier.notify(appContext, title, text, kind) }
        // P2.6: observe the tunnel state flow instead of polling
        // its value every second; the flow emits on change only.
        scope.launch {
            var prev: TunnelLeg.State? = null
            tunnel.state.collect { s ->
                val p = prev
                prev = s
                if (p != null && p != s) {
                    when {
                        // One alert per outage episode, on a stable
                        // notification id: the tunnel restarting itself
                        // every few seconds must not stack a fresh card
                        // for every attempt.
                        s == TunnelLeg.State.ERROR && !tunnelDownAlerted -> {
                            tunnelDownAlerted = true
                            AlertNotifier.notify(
                                appContext, "Tunnel down",
                                "The Cloudflare tunnel dropped. AGT is reconnecting on its own.",
                                NotifyKind.CRITICAL, stableKey = "tunnel"
                            )
                        }
                        s == TunnelLeg.State.CONNECTED && tunnelDownAlerted -> {
                            tunnelDownAlerted = false
                            AlertNotifier.notify(
                                appContext, "Tunnel back up",
                                "The Cloudflare tunnel reconnected. The host is reachable again.",
                                NotifyKind.STATUS, stableKey = "tunnel"
                            )
                        }
                    }
                }
            }
        }
    }

    /** One desk sync cycle: host upsert (timed, it feeds the
     * latency reading), heartbeat, deployment upserts with their
     * log upload, and ghost reconciliation of the desk's
     * deployment rows. Jobs and specs key their rows by the
     * device id, so the job engine and the feature fetcher are
     * handed the device id; the desk record id the upsert
     * returns is only the heartbeat's address. Deployment rows
     * and log lines key by the device id too, the desk's one
     * discipline for everything Phoenix reads. */
    private suspend fun runSyncCycle() {
        if (!desk.configured) return
        try {
            val id = deviceId()
            val t0 = System.currentTimeMillis()
            // The host name carries the device id, the same
            // uniqueness discipline as before: hosts.name was
            // unique in the old store, and a fixed name made
            // every fresh install collide with an earlier row.
            val deployments = store.loadDeployments()
            val telemetry = telemetryJson(deployments)
            val recordId = desk.upsertHost(
                id, "AGT host $id", identity.publicKeyBase64(), telemetry
            )
            desk.noteLatency(System.currentTimeMillis() - t0)
            hostId = recordId
            jobEngine.hostId = id
            ensureFeatureFetcher(id)
            // Soft-deleted deployments (grammar generation 2) are
            // absent for sync purposes: they are not upserted, and
            // because localIds below is built from the live set,
            // their desk rows are reconciled away as ghosts and
            // their routes drop. Restoring one re-upserts it on
            // the next cycle and its route returns.
            val liveDeployments = deployments.filter { it.deletedAt == null }
            syncCycleCount += 1
            for (d in liveDeployments) {
                val shown = d.copy(status = supervisor.displayStatus(d))
                val hash = shown.hashCode()
                if (syncedDeploymentHashes[d.id] != hash) {
                    try {
                        desk.upsertDeployment(id, shown)
                        syncedDeploymentHashes[d.id] = hash
                    } catch (e: Exception) { }
                }
                uploadNewLogLines(id, d.id)
            }
            syncedDeploymentHashes.keys.retainAll(
                liveDeployments.map { it.id }.toSet()
            )
            logOffsetStore.retain(
                liveDeployments.map { it.id }.toSet()
            )
            // True reconciliation (v1.6.20, ghost-row root fix): the
            // local store is the single source of truth, so any
            // desk deployment id with no local row is a ghost and
            // is deleted. A removed deployment's row froze at its
            // last status forever (2026-11-19) because the sync
            // only ever upserted; now the desk converges every
            // cycle and self-heals every existing ghost. A failed
            // delete is retried next cycle; one bad id never fails
            // the sync.
            // Ghost reconciliation rides every lit cycle
            // and every eighth dark cycle. A delete still
            // converges, without a list request every
            // dark sync.
            if (screenOn() || syncCycleCount % 8L == 0L) try {
                val localIds = liveDeployments.map { it.id }.toSet()
                val remoteIds = desk.listDeploymentIds(id)
                for (ghost in remoteIds - localIds) {
                    try { desk.deleteDeployment(id, ghost) } catch (e: Exception) { }
                }
            } catch (e: Exception) { }
            _lastSyncOkMs.value = System.currentTimeMillis()
            _syncError.value = null
            // Grammar generation 2 housekeeping on the same
            // cadence: purge soft deletes whose restore window
            // expired, drain the offline action queue (a
            // successful sync proves connectivity), and evaluate
            // the active spec's declarative monitors.
            try { deployEngine.purgeExpired() } catch (e: Exception) { }
            // Balancer convergence rides the sync loop wrapper
            // once per cycle, including cycles where desk sync
            // itself failed, so it is not repeated here.
            try {
                featureExecutor.drainQueue { featureHost.current }
            } catch (e: Exception) { }
            try {
                featureHost.current?.let { featureMonitors.evaluate(it) }
            } catch (e: Exception) { }
        } catch (e: Exception) {
            // Record the real error where the owner and Phoenix can see
            // it (legs card detail and telemetry), then let the caller
            // retry on its normal cadence.
            _syncError.value = (e.message ?: e.javaClass.simpleName).take(180)
            throw e
        }
    }

    /** Ship the deployment log lines that are new since the last
     * sync to the desk, so uploadLogs is a live path and the
     * deployment_logs collection is actually fed. The lines come
     * from the supervisor's local log, which redacts secrets on
     * write and on read. The offset advances only after a
     * successful upload, so a failed cycle retries the same lines
     * instead of losing them. A first sync ships only the recent
     * tail, never the whole log. A log failure never fails the
     * sync cycle itself. */
    private suspend fun uploadNewLogLines(hostId: String, deploymentId: String) {
        try {
            val charging = try {
                context.getSystemService(
                    android.os.BatteryManager::class.java
                )?.isCharging == true
            } catch (e: Exception) {
                false
            }
            logSyncer.sync(
                hostId,
                deploymentId,
                store.logFileFor(deploymentId),
                litOrCharging = screenOn() || charging
            )
        } catch (e: Exception) {
            // Offset untouched past the last landed chunk: the
            // same lines retry next cycle.
        }
    }

    /** Quick action: sync to the desk right now instead of
     * waiting out the 30 second cycle. */
    fun syncNow() {
        scope.launch {
            try { runSyncCycle() } catch (e: Exception) { }
        }
    }

    /** Quick action: restart the tunnel leg with this node token. */
    fun restartTunnel() {
        tunnel.start(scope, tunnelToken())
    }

    /** One watchdog heartbeat: compare desired state
     * with the supervisor truth and heal what is missing.
     * Deliberate stops and RAM reliever resting both read
     * as stopped, so neither is ever fought. Owner
     * protected core loads heal even in the dark. Every
     * heal writes a deployment log line and an audit line
     * with name, reason and time only. */

    /** Processes the root pin protects: tunnel, desk and
     * every running deployment launcher. MemoryGuard
     * expands descendants and leaves browser subtrees
     * killable, so Chromium sheds first and core never
     * does. Nothing is killed on this road, ever. */
    private fun criticalPids(): List<Long> {
        val pids = mutableListOf<Long>()
        try { pids.add(tunnel.processPid()) } catch (e: Exception) { }
        try { pids.add(deskSupervisor.processPid()) } catch (e: Exception) { }
        try {
            for (record in store.loadProcesses()) {
                if (supervisor.isRunning(record.deploymentId)) {
                    pids.add(record.pid)
                }
            }
        } catch (e: Exception) { }
        return pids
    }

    fun watchdogTick() {
        val counterStarted = System.nanoTime()
        try {
        val now = System.currentTimeMillis()
        val protectedIds = deviceServices.protectedIds()
        val admitted = try {
            AgentTrust.storedAgents(store.loadSettings())
                .filter { AgentTrust.storedRole(it) == AgentKey.ROLE_AGENT }
                .map { it.agentId }.toSet()
        } catch (e: Exception) {
            emptySet()
        }
        val charging = try {
            context.getSystemService(
                android.os.BatteryManager::class.java
            )?.isCharging == true
        } catch (e: Exception) {
            false
        }
        val batteryHolds = supervisor.batteryGuardHoldsNow()
        val lit = screenOn()
        val deployments = store.loadDeployments()
        val loads = deployments.map { d ->
            val owner = DeploymentEngine.storedOwner(d)
            WatchdogLoad(
                id = d.id, name = d.name, status = d.status,
                desiredRunning =
                    ProcessSupervisor.storedDesiredRunning(d),
                autoRestart = d.autoRestart,
                deleted = d.deletedAt != null,
                ownerAdmitted = owner.isEmpty() ||
                    owner == AgentTrust.MAIN_AGENT_ID ||
                    owner in admitted,
                protectedByOwner = d.id in protectedIds,
                heavy = ProcessSupervisor.isHeavy(d),
                running = supervisor.isRunning(d.id),
                watcherActive = supervisor.watcherActive(d.id),
                fastExits = supervisor.fastExitsOf(d.id),
                batteryGuard = d.batteryGuard,
                batteryGuardHolds = batteryHolds,
                screenOn = lit, charging = charging
            )
        }
        val fleet = try { fleetService.summary() }
            catch (e: Exception) { Triple(0, 0, 0) }
        val criticalPids = criticalPids()
        // One process snapshot for the whole tick. The pin
        // expansion and the memory truth browser count
        // each used to scan every pid stat and status
        // file, twice per tick, on top of the repin loop
        // scan this tick now also covers in the dark.
        val procs = try { MemoryGuard.readProcs() }
            catch (e: Exception) { emptyList() }
        val pin = try {
            val result =
                MemoryGuard.pinSelfAndCritical(criticalPids, procs)
            lastPinAtMs = System.currentTimeMillis()
            result
        } catch (e: Exception) {
            MemoryGuard.PinResult(true, null, 0, "pin failed")
        }
        val memory = try { MemoryGuard.memoryTruth(procs) }
            catch (e: Exception) { MemoryGuard.MemoryTruth() }
        val verdicts = watchdog.tick(
            loads, now, fleet.first, fleet.second, fleet.third,
            pin.selfScore, pin.detail, pin.pinnedCount, memory
        )
        for (verdict in verdicts) {
            if (verdict.decision != WatchdogDecision.HEAL) continue
            val deployment = deployments.firstOrNull {
                it.id == verdict.load.id
            } ?: continue
            var started = false
            var detail = ""
            try {
                supervisor.noteLog(
                    deployment.id,
                    "watchdog heal: " + verdict.reason +
                        ". Starting " + deployment.name + "."
                )
                supervisor.startIfDesired(
                    deployment.id, requireAutoRestart = true
                )
                started = supervisor.isRunning(deployment.id)
                detail = if (started) "started" else "start did not hold"
            } catch (e: Exception) {
                detail = "heal failed: " + (e.message ?: "unknown")
                try {
                    supervisor.noteLog(deployment.id, "watchdog " + detail)
                } catch (e2: Exception) {
                }
            }
            watchdog.noteHealOutcome(verdict.load, started, now)
            watchdogAudit(deployment.name, verdict.reason, detail, now)
        }
        } finally {
            ResidualCounters.record(
                "loop.watchdog",
                durationMs =
                    (System.nanoTime() - counterStarted) / 1_000_000L
            )
        }
    }

    private fun watchdogAudit(
        name: String, reason: String, detail: String, nowMs: Long
    ) {
        try {
            val dir = java.io.File(
                context.applicationContext.filesDir, "agt"
            )
            dir.mkdirs()
            val file = java.io.File(dir, "watchdog_audit.jsonl")
            val line = JsonObject().apply {
                addProperty("atMs", nowMs)
                addProperty("name", name.take(80))
                addProperty("reason", reason.take(120))
                addProperty("detail", detail.take(120))
            }.toString()
            val lines = if (file.exists()) {
                file.readLines().takeLast(499)
            } else {
                emptyList()
            }
            file.writeText(
                (lines + line).joinToString("\n") + "\n"
            )
        } catch (e: Exception) {
        }
    }

    private fun screenOn(): Boolean = try {
        val pm = context.getSystemService(Context.POWER_SERVICE)
            as android.os.PowerManager
        pm.isInteractive
    } catch (e: Exception) {
        true
    }

    /** Start everything the host needs. Order is the
     * foundation: tunnel, dashboard and intake first, so
     * the roads back in stand before the heavy restore
     * work begins; deployment restore staggers after. */
    fun startAll() {
        try { applyDeviceProfile() } catch (e: Exception) { }
        try { deviceServices.start() } catch (e: Exception) { }
        try {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(
                    ctx: android.content.Context?,
                    intent: android.content.Intent?
                ) {
                    when (intent?.action) {
                        android.content.Intent.ACTION_SCREEN_OFF ->
                            deviceServices.noteScreenOff(true)
                        android.content.Intent.ACTION_SCREEN_ON -> {
                            deviceServices.noteScreenOff(false)
                            // A shell probe that failed in the
                            // dark retries at once when the
                            // screen lights, so the stretched
                            // dark retry pace never delays a
                            // lit recovery.
                            if (!_linuxConsoleOk.value) {
                                runLinuxSelfTest()
                            }
                            scope.launch(Dispatchers.IO) {
                                try { supervisor.restoreDeferred() }
                                catch (e: Exception) { }
                                try { watchdogTick() } catch (e: Exception) { }
                                jobEngine.requestPoll()
                            }
                        }
                        android.content.Intent.ACTION_POWER_CONNECTED ->
                            scope.launch(Dispatchers.IO) {
                                try { supervisor.restoreDeferred() }
                                catch (e: Exception) { }
                                try { watchdogTick() } catch (e: Exception) { }
                                jobEngine.requestPoll()
                            }
                    }
                }
            }
            val filter = android.content.IntentFilter().apply {
                addAction(android.content.Intent.ACTION_SCREEN_OFF)
                addAction(android.content.Intent.ACTION_SCREEN_ON)
                addAction(android.content.Intent.ACTION_POWER_CONNECTED)
            }
            context.applicationContext.registerReceiver(receiver, filter)
            screenReceiver = receiver
        } catch (e: Exception) { }
        try {
            context.applicationContext.registerComponentCallbacks(
                object : android.content.ComponentCallbacks2 {
                    override fun onTrimMemory(level: Int) {
                        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                            scope.launch(Dispatchers.IO) {
                                try {
                                    deviceServices.relieve(
                                        com.novainc.agt.ram.ReliefTrigger.MEMORY_PRESSURE,
                                        trimLevel = level
                                    )
                                } catch (e: Exception) { }
                            }
                        }
                    }

                    override fun onLowMemory() {
                        scope.launch(Dispatchers.IO) {
                            try {
                                deviceServices.relieve(
                                    com.novainc.agt.ram.ReliefTrigger.MEMORY_PRESSURE,
                                    trimLevel = android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE
                                )
                            } catch (e: Exception) { }
                        }
                    }

                    override fun onConfigurationChanged(
                        newConfig: android.content.res.Configuration
                    ) {
                    }
                }
            )
        } catch (e: Exception) { }
        ramJob?.cancel()
        ramJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(
                    CadencePolicy.darkDelayMs(
                        screenOn(),
                        com.novainc.agt.ram.RamCadence
                            .checkIntervalMs(screenOn()),
                        13_000L,
                        System.currentTimeMillis()
                    )
                )
                try {
                    val trigger = if (screenOn()) {
                        com.novainc.agt.ram.ReliefTrigger.PERIODIC_IDLE
                    } else {
                        com.novainc.agt.ram.ReliefTrigger.SCREEN_OFF
                    }
                    ResidualCounters.timed("loop.ram") {
                        deviceServices.relieve(trigger)
                    }
                } catch (e: Exception) { }
            }
        }
        try { dashboardServer.start() } catch (e: Exception) { }
        try { intakeServer.start() } catch (e: Exception) { }
        tunnel.start(scope, tunnelToken())
        wireAlerts()
        // Vault migration (design rule 6): any plain interim
        // secret files left by the pre-vault secrets path are
        // imported into the main agent's vault and shredded,
        // once. Guarded inside VaultStore by its marker, and a
        // failure here must never hold up the host's start.
        try {
            vault.migrateInterimSecrets(
                context.applicationContext.filesDir,
                com.novainc.agt.agent.AgentTrust.MAIN_AGENT_ID
            )
        } catch (e: Exception) { }
        // Linux first, desk second: on a fresh phone the desk's
        // first start setup needs the bootstrap shell, so the
        // bootstrap install is kicked off before the desk
        // supervisor starts, and the supervisor additionally
        // gates that one step on the bootstrap being installed
        // (a named wait, never a cryptic failure). Linux is part
        // of the app, not an optional extra the owner installs
        // by hand: the bootstrap ships inside the APK, so first
        // start extracts it automatically in the background.
        linux.ensureBaseDirs()
        if (!_installing.value) {
            // Installed road goes straight to probe inside
            // installLinux; partial broken state repairs.
            installLinux()
        }
        // The desk: bundle install, first start setup and the
        // NovaBase desk process all start under their supervisor,
        // which catches its own failures and retries on its
        // backoff. A desk that cannot start never holds up the
        // host's start; the job engine and the sync cycle simply
        // find it unconfigured until it is running.
        try { deskSupervisor.start() } catch (e: Exception) { }
        // Unique subdomains: deployments stored by older builds
        // carry no slug and would share the name-derived address
        // with any same-named deployment. Fill the slugs in before
        // the first sync publishes them.
        try { deployEngine.backfillSlugs() } catch (e: Exception) { }
        // Add-on reconciliation: the registry and the shared
        // links are brought back into agreement, and the owner's
        // console tool is refreshed, on every start. A registry
        // changed from the console while the app was down heals
        // here with no human step. Never gates the start.
        try { addons.reconcile() } catch (e: Exception) { }
        // Remediation P0.7, restore-after-revoke: restoreAll
        // revalidates each deployment's stored owner against the
        // agents still admitted, so a revoked agent's deployments
        // are not restored. The provider reads the current
        // settings on every call, so a revoke that lands later is
        // honoured by the next restore.
        supervisor.admittedAgentIds = {
            AgentTrust.storedAgents(store.loadSettings())
                .filter { AgentTrust.storedRole(it) == AgentKey.ROLE_AGENT }
                .map { it.agentId }
                .toSet()
        }
        supervisor.protectedIdsProvider = {
            deviceServices.protectedIds()
        }
        supervisor.screenOnProvider = { screenOn() }
        supervisor.chargingProvider = {
            try {
                val bm = context.getSystemService(
                    android.os.BatteryManager::class.java
                )
                bm?.isCharging == true
            } catch (e: Exception) {
                false
            }
        }
        supervisor.restoreAllStaggered(
            detectedDevice().caps.restoreStaggerMs
        )
        // Instance group balancers (item 12): one listener per
        // stored group on its public port. Targets are read
        // live per connection, so starting the listeners after
        // the restore is ordering enough; a group whose port is
        // momentarily taken retries on the sync cadence below.
        try { groupBalancers.reconcile() } catch (e: Exception) { }
        // Dashboard, intake and tunnel already started at
        // the top of startAll, before the restore work, and the
        // Linux bootstrap install was kicked off before the desk
        // supervisor above.
        // Prove the console on every service start, in the
        // background: the verdict rides telemetry as linuxConsoleOk.
        runLinuxSelfTest()
        refreshFcmToken()
        // A fresh Firebase key applies the instant its job lands:
        // JobEngine pokes the leg, the leg reconnects with the new
        // key in the same second.
        jobEngine.onFirebaseTokenSaved = { firebase.refreshNow() }
        firebase.onWake = { scope.launch { pollJobsOnce() } }
        // FeatureHost startup: reconcile any action left open by a
        // dead process (recorded as interrupted, never retried),
        // then load the cached spec through the recovery ladder. A
        // fresh node has no cached spec, so the signed spec bundled
        // in the APK is the floor it starts from, verified before
        // adoption and never cached. A hostile or corrupt cache or
        // bundle shrinks the feature set and changes nothing else
        // about the start.
        try { featureActionLog.reconcileOnStart() } catch (e: Exception) { }
        try {
            featureHost.loadStartup { bundledBootstrapSpec() }
        } catch (e: Exception) { }
        // The fetcher is built now, at first start, not after the
        // first desk sync cycle: the first run fetch below must be
        // able to verify and adopt a spec already published for
        // this device the moment the service comes up.
        try { ensureFeatureFetcher(deviceId()) } catch (e: Exception) { }
        // P2.3: the startup spec also refreshes the persisted Exit
        // Watch enablement flag (a null spec means disabled).
        try {
            com.novainc.agt.features.ExitWatchEnablementStore(
                context.applicationContext.filesDir
            ).write(
                com.novainc.agt.features.ExitWatchGate.enabledFor(
                    featureHost.current
                )
            )
        } catch (e: Exception) { }
        // The Firebase feature pointer is the fast delivery path;
        // the poll loop below is the fallback that needs nothing
        // from Firebase at all.
        firebase.onFeaturePointer = {
            scope.launch(Dispatchers.IO) {
                try { featureFetcher?.onPointerChanged() } catch (e: Exception) { }
            }
        }
        firebase.start(scope, deviceId()) { firebaseTelemetryJson() }
        try { activation.start(scope) } catch (e: Exception) { }
        featurePollJob?.cancel()
        featurePollJob = scope.launch {
            while (isActive) {
                // First run fetch first, then the cadence: a fresh
                // node verifies and adopts any spec already
                // published for it at once instead of waiting out
                // the first poll interval on the bundled floor.
                try {
                    ResidualCounters.timed("loop.feature") {
                        featureFetcher?.poll()
                    }
                } catch (e: Exception) { }
                delay(
                    CadencePolicy.darkDelayMs(
                        screenOn(),
                        CadencePolicy.featurePollMs(screenOn()),
                        11_000L,
                        System.currentTimeMillis()
                    )
                )
            }
        }
        jobEngine.hostId = deviceId()
        jobEngine.start(scope)
        // The git auto deploy watcher rides its own slow loop:
        // the pass itself is cheap (every deployment decides its
        // own due time from its recorded last check and its own
        // poll interval), so a minute's cadence here never means
        // a minute's polling of any remote.
        triggersJob?.cancel()
        triggersJob = scope.launch {
            while (isActive) {
                try {
                    ResidualCounters.timedSuspend("loop.git") {
                        gitAutoDeploy.checkOnce()
                    }
                } catch (e: Exception) {
                    // A watcher failure is not fatal: the next
                    // pass retries on its normal cadence.
                }
                delay(
                    CadencePolicy.darkDelayMs(
                        screenOn(),
                        CadencePolicy.gitWatchMs(screenOn()),
                        12_000L,
                        System.currentTimeMillis()
                    )
                )
            }
        }
        // Continuous root pin guard, its own short loop.
        // Lit, this loop checks scores every few seconds
        // and reapplies the pin only on drift, so a held
        // pin costs proc reads alone. Dark, the watchdog
        // tick pins on the same two minute cadence, so
        // this loop skips its pass while the watchdog pin
        // stamp is fresh and pins only when the stamp
        // ages out, which covers a stalled watchdog tick.
        // The pin cadence on the phone is unchanged. The
        // duplicate whole proc scan is what goes away.
        repinJob?.cancel()
        repinJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    if (CadencePolicy.shouldRepin(
                            screenOn(), lastPinAtMs,
                            System.currentTimeMillis()
                        )
                    ) {
                        MemoryGuard.pinSelfAndCritical(
                            criticalPids()
                        )
                        lastPinAtMs =
                            System.currentTimeMillis()
                    }
                } catch (e: Exception) {
                    // Pin failure never reaches the service.
                    // The next pass retries on cadence and
                    // watchdog telemetry names the score.
                }
                delay(
                    CadencePolicy.darkDelayMs(
                        screenOn(),
                        CadencePolicy.repinMs(screenOn()),
                        7_000L,
                        System.currentTimeMillis()
                    )
                )
            }
        }
        syncJob?.cancel()
        syncJob = scope.launch {
            var darkSampleCount = 0L
            while (isActive) {
                try {
                    ResidualCounters.timedSuspend("loop.sync") {
                        runSyncCycle()
                    }
                } catch (e: Exception) {
                    // Sync failure is not fatal: the next cycle retries.
                }
                // The metric series build in the background
                // on the sync cadence, not only when a
                // dashboard page happens to be viewed.
                try {
                    val lit = screenOn()
                    if (!lit) darkSampleCount += 1
                    ResidualCounters.timed("loop.metrics") {
                        deviceMetricsReader.sampleBackground(
                            persist = lit ||
                                darkSampleCount % 3L == 0L
                        )
                    }
                } catch (e: Exception) { }
                // Dead accept threads are noticed and
                // healed on this cadence, and the group
                // balancers reconcile with them.
                try { dashboardServer.ensureAccepting() } catch (e: Exception) { }
                try { intakeServer.ensureAccepting() } catch (e: Exception) { }
                try { groupBalancers.reconcile() } catch (e: Exception) { }
                if (screenOn() || fleetService.hasDarkWork()) {
                    scope.launch(Dispatchers.IO) {
                        try {
                            ResidualCounters.timed("loop.fleet") {
                                fleetService.tick()
                            }
                        }
                        catch (e: Exception) { }
                    }
                }
                delay(
                    CadencePolicy.darkDelayMs(
                        screenOn(),
                        CadencePolicy.syncMs(screenOn()),
                        10_000L,
                        System.currentTimeMillis()
                    )
                )
            }
        }
        // Desired state healing rides its own loop, never
        // the sync loop. A sync cycle that hangs on a dead
        // road must not starve the watchdog, because the
        // watchdog is the road that brings deployments
        // back when every other road is having a bad day.
        watchdogJob?.cancel()
        watchdogJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                try { watchdogTick() } catch (e: Exception) { }
                try { supervisor.restoreDeferred() } catch (e: Exception) { }
                delay(
                    CadencePolicy.darkDelayMs(
                        screenOn(),
                        CadencePolicy.watchdogMs(screenOn()),
                        0L,
                        System.currentTimeMillis()
                    )
                )
            }
        }
    }

    /** Ask FCM for this device's registration token and store it. The
     * token also rides every desk heartbeat inside telemetry, which is
     * how Phoenix learns where to push. Rotations are handled by
     * AgtMessagingService.onNewToken. */
    private fun refreshFcmToken() {
        try {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token
                .addOnSuccessListener { token ->
                    if (!token.isNullOrBlank()) {
                        store.updateSettings { s ->
                            if (s.fcmToken == token) s else s.copy(fcmToken = token)
                        }
                    }
                }
        } catch (e: Exception) {
            // Firebase not initialized (local build without
            // google-services.json): the RTDB doorbell and desk poll
            // still cover wake-ups, and the state is visible in Settings.
        }
    }

    private suspend fun pollJobsOnce() {
        // A doorbell ring cuts the job poll loop's sleep short: queued
        // jobs are picked up within about 250ms of the ring instead of
        // waiting out the 15 second cycle.
        jobEngine.requestPoll()
    }

    /** Console shell sessions, owned here: by the runtime, which
     * the foreground service starts and stops, and never by any
     * screen. A shell is a long-lived process, the way a Termux
     * session is: it is created the first time a console tab asks
     * for it and then it simply lives, at its prompt, across tab
     * switches, screen exits, sync cycles and idle days. Opening
     * the Console tab attaches the view to the session that is
     * already running; leaving it detaches the view and nothing
     * else. No screen lifecycle event, timeout or sync cycle
     * starts, stops or restarts a shell; the session's own keeper
     * is the only restart path, and it fires only if the shell
     * process itself exits. The one legitimate end of a shell's
     * life is the service's own teardown, in stopAll() below. */
    private val shellSessions = ConcurrentHashMap<String, ShellSession>()
    private val shellSessionsLock = Any()

    /** The living shell session for a console tab key, started on
     * first ask and returned as-is on every later ask. The
     * workdir/binds arguments are a calling shape left over from
     * the console's proot era, translated here: a deployment
     * tab's bind named the host directory its session was mounted
     * at under the guest, and that directory is simply the native
     * session's working directory now, because the native layer
     * runs the shell directly in the app's own directories, with
     * no guest and nothing mounted; the host tab's "/root" is the
     * home directory. */
    fun shellSession(
        key: String,
        workdir: String = "/root",
        binds: List<Pair<String, String>> = emptyList()
    ): ShellSession {
        shellSessions[key]?.let { return it }
        return synchronized(shellSessionsLock) {
            linuxShellGateMessage()?.let { message ->
                throw IllegalStateException(message)
            }
            shellSessions.getOrPut(key) {
                val dir = binds.firstOrNull()
                    ?.let { java.io.File(it.first) }
                    ?.takeIf { it.isDirectory }
                    ?: linux.resolveWorkdir(workdir)
                linux.startShell(dir)
            }
        }
    }

    fun stopAll() {
        ramJob?.cancel()
        try {
            screenReceiver?.let {
                context.applicationContext.unregisterReceiver(it)
            }
        } catch (e: Exception) { }
        screenReceiver = null
        try { deviceServices.stop() } catch (e: Exception) { }
        featurePollJob?.cancel()
        syncJob?.cancel()
        watchdogJob?.cancel()
        triggersJob?.cancel()
        jobEngine.stop()
        try { groupBalancers.stopAll() } catch (e: Exception) { }
        try { dashboardServer.stop() } catch (e: Exception) { }
        try { intakeServer.stop() } catch (e: Exception) { }
        try { deskSupervisor.stop() } catch (e: Exception) { }
        try { activation.stop() } catch (e: Exception) { }
        firebase.stop()
        tunnel.stop()
        supervisor.stopAll()
        // The shells end with the service that owns them, and only
        // there: this is the foreground service's onDestroy path.
        synchronized(shellSessionsLock) {
            shellSessions.values.forEach { it.close() }
            shellSessions.clear()
        }
    }

    fun destroy() {
        scope.cancel()
    }

    companion object {
        @Volatile
        private var instance: AgtRuntime? = null

        fun get(context: Context): AgtRuntime {
            return instance ?: synchronized(this) {
                instance ?: AgtRuntime(context.applicationContext).also { instance = it }
            }
        }

        /** The existing instance without creating one (widget reads). */
        fun peek(): AgtRuntime? = instance
    }
}
