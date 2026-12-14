package com.novainc.agt.dashboard

import com.novainc.agt.addons.AddonManifest
import com.novainc.agt.agent.AgentTrust
import com.novainc.agt.core.AgentKey
import com.novainc.agt.core.Deployment
import com.novainc.agt.core.JobFeedEntry
import com.novainc.agt.deploy.DeploymentEngine
import com.novainc.agt.deploy.Macro
import com.novainc.agt.deploy.Macros
import com.novainc.agt.features.ExitRecord
import com.novainc.agt.installs.AddonCandidateEntry
import com.novainc.agt.installs.InstallProgress
import com.novainc.agt.installs.InstallRecord
import com.novainc.agt.runtimes.InstalledRuntime

/** The host row of the dashboard home page: exactly the
 * values the spec hostTelemetry source carries (device,
 * deployments running and total, jobs recorded, addons
 * installed, spec version), read from the same stores. The
 * device figures (battery, memory, uptime and the rest)
 * ride the separate DeviceMetrics reading, whose sources
 * are the phone's own Android metric APIs. */
data class HostStatus(
    val deviceId: String,
    val deploymentsRunning: Int,
    val deploymentsTotal: Int,
    val jobsTotal: Int,
    val addonsTotal: Int,
    val specVersion: Long
)

/** One row of the deployments page: the record's own fields
 * plus the supervisor's live display status. */
data class DashboardDeployment(
    val id: String,
    val name: String,
    val status: String,
    val port: Int,
    val slug: String,
    val activeProfile: String,
    val lastTriggerSource: String?,
    val lastTriggerAt: Long?,
    val createdAt: Long
)

/** One deployment's recent log lines, newest content last,
 * exactly as the supervisor's log holds them (already
 * redacted on write and again on read by the supervisor). */
data class DeploymentLogBlock(
    val deploymentId: String,
    val name: String,
    val lines: List<String>
)

/** One line of the timeline page: an exit, or a deployment
 * event (created, redeployed by a trigger, profile switch),
 * newest first when the page renders. */
data class TimelineEvent(
    val at: Long,
    val title: String,
    val detail: String
)

/** One connection on the Overview's Connections row: the
 * three legs the app stands on (the Cloudflare tunnel,
 * Firebase, and the PocketBase desk), each with the state
 * its own leg reports at render time and a plain detail
 * line. An empty state means the leg did not answer, and
 * the page shows it as unknown rather than guessing. */
data class ConnectionView(
    val name: String,
    val state: String,
    val detail: String
)

/** Watchdog heartbeat truth for the dashboard. Every
 * field is a real reconciler reading. A zero tick means
 * the heartbeat has not run yet and the page says so. */
data class WatchdogView(
    val lastTickAtMs: Long = 0L,
    val tickCount: Long = 0L,
    val desiredCount: Int = 0,
    val runningCount: Int = 0,
    val missingNames: List<String> = emptyList(),
    val heldNames: List<String> = emptyList(),
    val lastHealName: String = "",
    val lastHealAtMs: Long = 0L,
    val watcherCount: Int = 0,
    val fleetPeers: Int = 0,
    val fleetOnline: Int = 0,
    val fleetQueued: Int = 0,
    val oomScoreAdj: Int? = null
)

/**
 * The dashboard's read seam over the app's own state: the
 * same stores the spec data sources read (deployments,
 * deployment logs, jobs, addons, exit records, host
 * telemetry, the feature action log), narrowed to what the
 * pages show. The server depends only on this interface, so
 * its tests run against a fake with fixed values and every
 * assertion about a rendered page is an assertion about real
 * store content, never about a mock of the server itself.
 */
interface DashboardData {
    fun hostStatus(): HostStatus
    fun deployments(): List<DashboardDeployment>
    fun deploymentLogs(): List<DeploymentLogBlock>
    fun actionLog(): List<String>
    fun timeline(): List<TimelineEvent>

    /** The device metrics reading behind the Overview and
     * Resources pages (dashboard redesign, 2026-12-08). A
     * default, so a data source with no metrics reader
     * wired answers the empty reading and those pages
     * render their store cards only; the production
     * implementation overrides it with the real reader. */
    fun deviceMetrics(): DeviceMetrics = DeviceMetrics.EMPTY

    // ---- the sections (dashboard redesign, sections build) ----
    // Every read below has an empty default in the same
    // style as deviceMetrics: a source with nothing wired
    // answers empty, and the production implementation
    // overrides each with its real store.

    /** Installed add ons with their candidate state. */
    fun libraryAddons(): List<LibraryAddon> = emptyList()

    /** The registered update candidates, installed or not. */
    fun addonCandidates(): List<CandidateView> = emptyList()

    /** Installed runtimes from the runtime registry. */
    fun libraryRuntimes(): List<LibraryRuntime> = emptyList()

    /** Deployments and add ons as registered services,
     * filtered server side by [query]. */
    fun registry(query: String): List<RegistryEntry> = emptyList()

    /** The admitted agents, with their counts. */
    fun agents(): List<AgentSummary> = emptyList()

    /** One agent's page, or null when no admitted agent
     * carries this id. */
    fun agentDetail(agentId: String): AgentDetail? = null

    /** Install progress records in the store's read order
     * (running and newest first). */
    fun installations(): List<InstallRecordView> = emptyList()

    /** The most recent completed update all run, as kept
     * by the dashboard store. */
    fun updateRun(): UpdateRunView? = null

    /** The macros the dashboard may list and run. */
    fun macros(): List<MacroView> = emptyList()

    /** The storage roots the explorer covers. */
    fun storageRoots(): List<StorageRoot> = emptyList()

    /** The entries under one storage root. */
    fun storageEntries(rootKey: String): List<StorageEntry> = emptyList()

    // ---- the reference build's sections ----

    /** The app version the Settings page shows, from the
     * build's own version name. */
    fun appVersion(): String = ""

    /** The deploy templates the New deployment form offers. */
    fun templates(): List<TemplateView> = emptyList()

    /** The environment profile names defined anywhere on
     * this phone, for the New deployment form's choice.
     * Names only: profile values never reach a page. */
    fun profileChoices(): List<String> = emptyList()

    /** The database files the scan found. */
    fun databases(): List<DatabaseFileView> = emptyList()

    /** One database's user tables, or null when it cannot
     * be opened as a database. */
    fun databaseTables(rootKey: String, path: String): List<String>? = null

    /** One bounded page of one table's rows. */
    fun databaseRows(
        rootKey: String, path: String, table: String, page: Int
    ): DatabaseRowsView? = null

    /** One guarded SELECT against one database. */
    fun databaseQuery(
        rootKey: String, path: String, sql: String
    ): DatabaseQueryResult = DatabaseQueryResult(null, "Databases are not wired.")

    /** The Domains page: tunnel state and every deployment
     * address, as the stores carry them. */
    fun domains(): DomainsView = DomainsView("", "", "", emptyList())

    /** The Overview's Connections row: the tunnel, Firebase
     * and the PocketBase desk, each in the state its own leg
     * reports. A data source with no legs wired answers an
     * empty list and the Overview renders no row. */
    fun connections(): List<ConnectionView> = emptyList()

    fun usbPage(volumeId: String, path: String): UsbPageView = UsbPageView(
        false, emptyList(), emptyList(),
        PcLinkView("Not connected to a computer", "No cable state is wired.", false, false, null),
        AccessView("Unknown", "", "", "")
    )

    fun sdPage(volumeId: String, path: String, query: String, biggest: Boolean): SdPageView =
        SdPageView(null, emptyList(), AccessView("Unknown", "", "", ""))

    fun ramPage(): RamPageView = RamPageView(0, 0, emptyList(), emptyList(), true, 30, null, null)

    fun deviceSignature(): String = ""

    /** The PC section page for one section word, shaped
     * from the paired node when one is paired. The default
     * answers the honest unpaired page. */
    fun pcPage(section: String, query: Map<String, String>): PcPageView =
        PcPageView.unpaired(section)

    /** Remote device spaces beyond this phone, as the
     * last real reading named them. The default names
     * none: a space is only listed once a real device
     * stands behind it. */
    fun spaceDevices(): List<SpaceDeviceView> = emptyList()

    /** The whole fleet registry in one reading: this phone,
     * paired computers and Mesh Android peers, each from its
     * real record. The default names none beyond what the
     * caller composes, so an unwired source stays honest. */
    fun fleetDevices(): List<FleetDeviceView> = emptyList()

    /** One selected Android peer section, read through the
     * signed fleet road. Null means no such peer stands in
     * the family record. */
    fun fleetSection(
        fingerprint: String,
        section: String,
        query: Map<String, String>
    ): FleetSectionView? = null

    /** Queue state for the fleet page, visible and honest. */
    fun fleetQueue(): List<FleetQueueView> = emptyList()

    fun watchdog(): WatchdogView = WatchdogView()
}

/**
 * The production [DashboardData]: plain reads of the app's
 * stores, wired by AgtRuntime from the same components the
 * telemetry and the spec data layer read. Every seam is a
 * lambda so this class stays free of Android types and the
 * wiring stays visible in the runtime.
 */
class RuntimeDashboardData(
    private val loadDeployments: () -> List<Deployment>,
    private val displayStatus: (Deployment) -> String,
    private val readDeploymentLog: (deploymentId: String) -> String,
    private val jobsTotal: () -> Int,
    private val addonsTotal: () -> Int,
    private val specVersion: () -> Long,
    private val deviceId: () -> String,
    private val exitRecords: () -> List<ExitRecord>,
    private val actionLogLines: () -> List<String>,
    private val metricsReader: () -> DeviceMetrics = { DeviceMetrics.EMPTY },
    private val loadAddons: () -> List<AddonManifest.Installed> = { emptyList() },
    private val loadCandidates: () -> List<AddonCandidateEntry> = { emptyList() },
    private val loadRuntimes: () -> List<InstalledRuntime> = { emptyList() },
    private val loadAgents: () -> List<AgentKey> = { emptyList() },
    private val loadJobs: () -> List<JobFeedEntry> = { emptyList() },
    private val loadInstallations: () -> List<InstallRecord> = { emptyList() },
    private val loadUpdateRun: () -> UpdateRunView? = { null },
    private val loadMacros: () -> List<Macro> = { emptyList() },
    private val linkResolver: (capabilityId: String, agentId: String) -> String? =
        { _, _ -> null },
    private val storageReader: DashboardStorageReader? = null,
    private val loadAppVersion: () -> String = { "" },
    private val loadTemplates: () -> List<TemplateView> = { emptyList() },
    private val databaseScanner: DatabaseScanner? = null,
    private val databaseReader: DatabaseReader? = null,
    private val tunnelState: () -> String = { "" },
    private val tunnelHostname: () -> String = { "" },
    private val firebaseState: () -> String = { "" },
    private val deskState: () -> String = { "" },
    private val usbPageReader: (String, String) -> UsbPageView = { _, _ ->
        UsbPageView(false, emptyList(), emptyList(),
            PcLinkView("Not connected to a computer", "", false, false, null),
            AccessView("Unknown", "", "", ""))
    },
    private val sdPageReader: (String, String, String, Boolean) -> SdPageView =
        { _, _, _, _ -> SdPageView(null, emptyList(), AccessView("Unknown", "", "", "")) },
    private val ramPageReader: () -> RamPageView = {
        RamPageView(0, 0, emptyList(), emptyList(), true, 30, null, null)
    },
    private val deviceSignatureReader: () -> String = { "" },
    private val pcPageReader: (String, Map<String, String>) -> PcPageView =
        { section, _ -> PcPageView.unpaired(section) },
    private val spaceDevicesReader: () -> List<SpaceDeviceView> =
        { emptyList() },
    private val fleetDevicesReader: () -> List<FleetDeviceView> =
        { emptyList() },
    private val fleetSectionReader:
        (String, String, Map<String, String>) -> FleetSectionView? =
        { _, _, _ -> null },
    private val fleetQueueReader: () -> List<FleetQueueView> =
        { emptyList() },
    private val watchdogReader: () -> WatchdogView =
        { WatchdogView() }
) : DashboardData {

    /** The paired computers the last PC reading named,
     * kept so the device selector at the top of every
     * page can name them without a fresh call to a
     * computer on every page load. */
    @Volatile
    private var lastPcPage: PcPageView? = null

    override fun usbPage(volumeId: String, path: String): UsbPageView =
        try { usbPageReader(volumeId, path) } catch (e: Exception) {
            super.usbPage(volumeId, path)
        }

    override fun sdPage(volumeId: String, path: String, query: String, biggest: Boolean): SdPageView =
        try { sdPageReader(volumeId, path, query, biggest) } catch (e: Exception) {
            super.sdPage(volumeId, path, query, biggest)
        }

    override fun ramPage(): RamPageView =
        try { ramPageReader() } catch (e: Exception) { super.ramPage() }

    override fun deviceSignature(): String =
        try { deviceSignatureReader() } catch (e: Exception) { "" }

    override fun pcPage(
        section: String, query: Map<String, String>
    ): PcPageView {
        val view = try {
            pcPageReader(section, query)
        } catch (e: Exception) {
            PcPageView.unpaired(section)
        }
        if (view.computers.isNotEmpty() || view.paired) {
            lastPcPage = view
        }
        return view
    }

    override fun spaceDevices(): List<SpaceDeviceView> {
        val out = mutableListOf<SpaceDeviceView>()
        val seen = mutableSetOf<String>()
        val cached = lastPcPage
        if (cached != null) {
            val computers = DashboardDeviceSpace.devices(
                DashboardDeviceSpace.localDevice(null, ""), cached
            ).drop(1)
            for (device in computers) {
                if (seen.add(device.id)) out += device
            }
        }
        val extra = try {
            spaceDevicesReader()
        } catch (e: Exception) {
            emptyList()
        }
        for (device in extra) {
            if (device.id.isNotBlank() && seen.add(device.id)) {
                out += device
            }
        }
        return out
    }

    override fun fleetDevices(): List<FleetDeviceView> =
        try { fleetDevicesReader() } catch (e: Exception) {
            emptyList()
        }

    override fun fleetSection(
        fingerprint: String,
        section: String,
        query: Map<String, String>
    ): FleetSectionView? = try {
        fleetSectionReader(fingerprint, section, query)
    } catch (e: Exception) {
        null
    }

    override fun fleetQueue(): List<FleetQueueView> =
        try { fleetQueueReader() } catch (e: Exception) {
            emptyList()
        }

    override fun watchdog(): WatchdogView =
        try { watchdogReader() } catch (e: Exception) {
            WatchdogView()
        }


    /** The metrics reader's answer, guarded the way every
     * other read here is: a reader that throws answers the
     * empty reading, and the pages degrade to the store
     * cards rather than failing. */
    override fun deviceMetrics(): DeviceMetrics =
        try {
            metricsReader()
        } catch (e: Exception) {
            DeviceMetrics.EMPTY
        }

    override fun hostStatus(): HostStatus {
        val live = loadDeployments().filter { it.deletedAt == null }
        return HostStatus(
            deviceId = deviceId(),
            deploymentsRunning = live.count { displayStatus(it) == "running" },
            deploymentsTotal = live.size,
            jobsTotal = jobsTotal(),
            addonsTotal = addonsTotal(),
            specVersion = specVersion()
        )
    }

    private fun dashboardDeployment(d: Deployment): DashboardDeployment =
        DashboardDeployment(
            id = d.id,
            name = d.name,
            status = displayStatus(d),
            port = d.port,
            slug = DeploymentEngine.storedSlug(d),
            activeProfile = d.activeProfile?.takeIf { it.isNotBlank() } ?: "",
            lastTriggerSource = d.lastTriggerSource,
            lastTriggerAt = d.lastTriggerAt,
            createdAt = d.createdAt
        )

    override fun deployments(): List<DashboardDeployment> =
        loadDeployments()
            .filter { it.deletedAt == null }
            .map { d -> dashboardDeployment(d) }

    // ---- the sections ----

    override fun libraryAddons(): List<LibraryAddon> {
        val candidates = try {
            loadCandidates()
        } catch (e: Exception) {
            emptyList()
        }
        return try {
            loadAddons().map { inst ->
                LibraryAddon(
                    id = inst.manifest.id,
                    name = inst.manifest.name,
                    version = inst.manifest.version,
                    description = inst.manifest.description,
                    installedBy = inst.installedBy,
                    candidateVersion = candidates
                        .firstOrNull { it.id == inst.manifest.id }?.version
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    override fun addonCandidates(): List<CandidateView> =
        try {
            loadCandidates().map { CandidateView(it.id, it.version) }
        } catch (e: Exception) {
            emptyList()
        }

    override fun libraryRuntimes(): List<LibraryRuntime> =
        try {
            loadRuntimes().map {
                LibraryRuntime(it.name, it.version, it.installedBy)
            }
        } catch (e: Exception) {
            emptyList()
        }

    override fun registry(query: String): List<RegistryEntry> {
        val entries = mutableListOf<RegistryEntry>()
        for (d in deployments()) {
            entries += RegistryEntry(
                kind = "deployment",
                name = d.name,
                status = d.status,
                detail = if (d.port > 0) "port ${d.port}" else "no port"
            )
        }
        for (a in libraryAddons()) {
            entries += RegistryEntry(
                kind = "add on",
                name = a.name,
                status = "installed",
                detail = "version ${a.version}"
            )
        }
        return RegistryFilter.filter(entries, query)
    }

    private fun agentSummary(
        agent: AgentKey,
        deployments: List<Deployment>,
        jobs: List<JobFeedEntry>
    ): AgentSummary {
        val id = AgentTrust.storedAgentId(agent)
        val own = jobs.filter { AgentTrust.feedAgentOf(it) == id }
        return AgentSummary(
            agentId = id,
            role = AgentTrust.storedRole(agent),
            addedAt = agent.addedAt,
            lastActivityAt = own.maxOfOrNull { it.at },
            deploymentsOwned = deployments.count {
                it.deletedAt == null &&
                    DeploymentEngine.storedOwner(it) == id
            },
            jobsRun = own.size
        )
    }

    override fun agents(): List<AgentSummary> {
        // Phoenix main always appears on the Agents page, even
        // when the stored agent rows were wiped and the loader
        // hands back an empty list. ensureMain synthesizes the
        // MAIN entry the same way the effective trust list does.
        val agents = AgentTrust.ensureMain(
            try {
                loadAgents()
            } catch (e: Exception) {
                emptyList()
            }
        )
        val deployments = try {
            loadDeployments()
        } catch (e: Exception) {
            emptyList()
        }
        val jobs = try {
            loadJobs()
        } catch (e: Exception) {
            emptyList()
        }
        return agents.map { agentSummary(it, deployments, jobs) }
    }

    override fun agentDetail(agentId: String): AgentDetail? {
        val agents = AgentTrust.ensureMain(
            try {
                loadAgents()
            } catch (e: Exception) {
                emptyList()
            }
        )
        val agent = agents.firstOrNull {
            AgentTrust.storedAgentId(it) == agentId
        } ?: return null
        val deployments = try {
            loadDeployments()
        } catch (e: Exception) {
            emptyList()
        }
        val jobs = try {
            loadJobs()
        } catch (e: Exception) {
            emptyList()
        }
        val ownDeployments = deployments
            .filter {
                it.deletedAt == null &&
                    DeploymentEngine.storedOwner(it) == agentId
            }
            .map { dashboardDeployment(it) }
        val recentJobs = jobs
            .filter { AgentTrust.feedAgentOf(it) == agentId }
            .sortedByDescending { it.at }
            .take(AGENT_RECENT_JOBS)
            .map { AgentJobView(it.kind, it.status, it.summary, it.at) }
        // The links resolve through the app's own capability
        // registry, on the phone owner path its class doc
        // names: the dashboard's signed in owner is that
        // owner. A resolution that does not succeed (no live
        // session, add on absent) leaves the field null and
        // the page says so; the value, when it exists, lives
        // only in this page render.
        val desktop = try {
            linkResolver("xfce.link", agentId)
        } catch (e: Exception) {
            null
        }
        val watch = try {
            linkResolver("watch.link", agentId)
        } catch (e: Exception) {
            null
        }
        return AgentDetail(
            summary = agentSummary(agent, deployments, jobs),
            deployments = ownDeployments,
            recentJobs = recentJobs,
            desktopLink = desktop,
            watchLink = watch
        )
    }

    override fun installations(): List<InstallRecordView> =
        try {
            loadInstallations().map { r ->
                InstallRecordView(
                    kind = r.kind,
                    label = InstallProgress.storedLabel(r)
                        .ifEmpty { InstallProgress.storedTarget(r) },
                    target = InstallProgress.storedTarget(r),
                    status = InstallProgress.storedStatus(r),
                    percent = InstallProgress.percentOf(r),
                    stages = InstallProgress.storedStages(r).map { s ->
                        InstallStageView(
                            name = s.name,
                            status = InstallProgress.storedStageStatus(s),
                            percent = InstallProgress.stagePercent(s)
                        )
                    },
                    failure = r.failureReason
                        ?.takeIf { it.isNotBlank() }
                        ?.let { reason ->
                            val stage = r.failureStage
                                ?.takeIf { it.isNotBlank() }
                            if (stage != null) "$stage: $reason" else reason
                        },
                    startedAt = r.startedAt,
                    finishedAt = r.finishedAt
                )
            }
        } catch (e: Exception) {
            emptyList()
        }

    override fun updateRun(): UpdateRunView? =
        try {
            loadUpdateRun()
        } catch (e: Exception) {
            null
        }

    override fun macros(): List<MacroView> =
        try {
            loadMacros().map { MacroView(it.name, Macros.storedIcon(it)) }
        } catch (e: Exception) {
            emptyList()
        }

    override fun storageRoots(): List<StorageRoot> =
        storageReader?.roots() ?: emptyList()

    override fun storageEntries(rootKey: String): List<StorageEntry> =
        storageReader?.entries(rootKey) ?: emptyList()

    override fun appVersion(): String =
        try {
            loadAppVersion()
        } catch (e: Exception) {
            ""
        }

    override fun templates(): List<TemplateView> =
        try {
            loadTemplates()
        } catch (e: Exception) {
            emptyList()
        }

    override fun profileChoices(): List<String> =
        try {
            val names = sortedSetOf<String>()
            for (d in loadDeployments()) {
                if (d.deletedAt == null) {
                    names += com.novainc.agt.deploy.EnvProfiles
                        .storedProfiles(d).keys
                }
            }
            names.toList()
        } catch (e: Exception) {
            emptyList()
        }

    override fun databases(): List<DatabaseFileView> =
        databaseScanner?.scan() ?: emptyList()

    override fun databaseTables(rootKey: String, path: String): List<String>? =
        databaseReader?.tables(rootKey, path)

    override fun databaseRows(
        rootKey: String, path: String, table: String, page: Int
    ): DatabaseRowsView? = databaseReader?.rows(rootKey, path, table, page)

    override fun databaseQuery(
        rootKey: String, path: String, sql: String
    ): DatabaseQueryResult =
        databaseReader?.query(rootKey, path, sql)
            ?: DatabaseQueryResult(null, "Databases are not wired.")

    override fun domains(): DomainsView {
        val entries = deployments()
            .filter { it.slug.isNotEmpty() }
            .map {
                DomainEntry(
                    name = it.name,
                    address = "${it.slug}-agt.novamail.store",
                    status = it.status
                )
            }
        return DomainsView(
            tunnelHostname = try {
                tunnelHostname()
            } catch (e: Exception) {
                ""
            },
            tunnelState = try {
                tunnelState()
            } catch (e: Exception) {
                ""
            },
            dashboardAddress = "127.0.0.1:18790",
            entries = entries
        )
    }

    /** The three legs, each read from its own leg's state
     * at render time, guarded the way every read here is:
     * a leg that throws answers an empty state, which the
     * page shows as unknown. The leg enum names become
     * plain lowercase words (CONNECTED reads "connected",
     * NOT_CONFIGURED reads "not configured"). Supabase is
     * not among them: the PocketBase desk replaced it. */
    override fun connections(): List<ConnectionView> {
        fun legState(read: () -> String): String =
            try {
                read().lowercase().replace('_', ' ')
            } catch (e: Exception) {
                ""
            }
        val hostname = try {
            tunnelHostname()
        } catch (e: Exception) {
            ""
        }
        return listOf(
            ConnectionView(
                name = "Cloudflare tunnel",
                state = legState(tunnelState),
                detail = hostname.ifEmpty { "the tunnel to this phone" }
            ),
            ConnectionView(
                name = "Firebase",
                state = legState(firebaseState),
                detail = "wake, presence and the spec pointer"
            ),
            ConnectionView(
                name = "PocketBase",
                state = legState(deskState),
                detail = "the desk inside this app: mailbox, reports and specs"
            )
        )
    }

    override fun deploymentLogs(): List<DeploymentLogBlock> =
        loadDeployments()
            .filter { it.deletedAt == null }
            .mapNotNull { d ->
                val text = try {
                    readDeploymentLog(d.id)
                } catch (e: Exception) {
                    ""
                }
                if (text.isBlank()) {
                    null
                } else {
                    DeploymentLogBlock(
                        deploymentId = d.id,
                        name = d.name,
                        lines = text.lines()
                            .dropLastWhile { it.isEmpty() }
                            .takeLast(LOG_LINES_PER_DEPLOYMENT)
                    )
                }
            }

    override fun actionLog(): List<String> =
        try {
            actionLogLines().takeLast(ACTION_LOG_LINES).asReversed()
        } catch (e: Exception) {
            emptyList()
        }

    override fun timeline(): List<TimelineEvent> {
        val events = mutableListOf<TimelineEvent>()
        for (r in exitRecords()) {
            val detail = listOfNotNull(
                r.processName?.takeIf { it.isNotBlank() },
                r.description?.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            events += TimelineEvent(
                at = r.timestampMs,
                title = "App exit: ${r.reasonName}",
                detail = detail
            )
        }
        for (d in loadDeployments()) {
            events += TimelineEvent(
                at = d.createdAt,
                title = "Deployment created",
                detail = d.name
            )
            val triggerAt = d.lastTriggerAt
            if (triggerAt != null && triggerAt > 0) {
                events += TimelineEvent(
                    at = triggerAt,
                    title = "Redeployed by ${d.lastTriggerSource ?: "trigger"}",
                    detail = d.name
                )
            }
            val switchedAt = d.profileSwitchedAt
            if (switchedAt != null && switchedAt > 0) {
                val profile = d.activeProfile?.takeIf { it.isNotBlank() }
                val by = d.profileSwitchedBy?.takeIf { it.isNotBlank() }
                events += TimelineEvent(
                    at = switchedAt,
                    title = "Profile switched" + (profile?.let { " to $it" } ?: ""),
                    detail = d.name + (by?.let { " · by $it" } ?: "")
                )
            }
        }
        return events.sortedByDescending { it.at }.take(TIMELINE_EVENTS)
    }

    companion object {
        const val LOG_LINES_PER_DEPLOYMENT = 120
        const val ACTION_LOG_LINES = 100
        const val TIMELINE_EVENTS = 100
        const val AGENT_RECENT_JOBS = 20
    }
}
