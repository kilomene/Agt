package com.novainc.agt.core

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.novainc.agt.dashboard.AccessView
import com.novainc.agt.dashboard.ActionResult
import com.novainc.agt.dashboard.PcLinkView
import com.novainc.agt.dashboard.RamLoadView
import com.novainc.agt.dashboard.RamLogView
import com.novainc.agt.dashboard.RamPageView
import com.novainc.agt.dashboard.SdPageView
import com.novainc.agt.dashboard.UsbDeviceView
import com.novainc.agt.dashboard.UsbPageView
import com.novainc.agt.dashboard.VolumeEntryView
import com.novainc.agt.dashboard.PcPageView
import com.novainc.agt.dashboard.VolumeView
import com.novainc.agt.agent.DeviceIdentity
import com.novainc.agt.mesh.MeshClient
import com.novainc.agt.mesh.MeshIdentitySource
import com.novainc.agt.mesh.MeshJobs
import com.novainc.agt.mesh.MeshStore
import com.novainc.agt.pc.PcNodeClient
import com.novainc.agt.pc.PcService
import com.novainc.agt.linux.ProcessSupervisor
import com.novainc.agt.ram.ActionOutcome
import com.novainc.agt.ram.CoreHealthProvider
import com.novainc.agt.ram.CoreHealthSnapshot
import com.novainc.agt.ram.FileCircuitBreakerStore
import com.novainc.agt.ram.LegHealth
import com.novainc.agt.ram.ObservedProcess
import com.novainc.agt.ram.PressureProbe
import com.novainc.agt.ram.PressureSample
import com.novainc.agt.ram.ProcessIdentity
import com.novainc.agt.ram.ProcessIdentityDoubtCheck
import com.novainc.agt.ram.ReliefCircuitBreaker
import com.novainc.agt.ram.DeploymentLoad
import com.novainc.agt.ram.FileProtectedMarkStore
import com.novainc.agt.ram.FileRamSettingsStore
import com.novainc.agt.ram.FileReliefLogStore
import com.novainc.agt.ram.LoadKind
import com.novainc.agt.ram.LoadState
import com.novainc.agt.ram.LoadStateTracker
import com.novainc.agt.ram.RamReliefSettings
import com.novainc.agt.ram.RamRelieverEngine
import com.novainc.agt.ram.ReliefExecutor
import com.novainc.agt.ram.ReliefRequest
import com.novainc.agt.ram.ReliefResult
import com.novainc.agt.ram.ReliefRunner
import com.novainc.agt.ram.ReliefTrigger
import com.novainc.agt.ram.StopOutcome
import com.novainc.agt.usb.PathGuard
import com.novainc.agt.usb.StorageEntry
import com.novainc.agt.usb.StorageVolumeInfo
import com.novainc.agt.usb.UsbCore
import com.novainc.agt.usb.UsbResult
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * The device services behind the USB, SD card and RAM
 * reliever sections: one door the dashboard, the job plane
 * and telemetry all read, so every surface tells the same
 * truth. Storage work rides the mounted volume engine.
 * Relief work rides the reliever engine with the supervisor
 * as its only stop road, so the reliever can only ever rest
 * deployments the supervisor itself started and can never
 * touch the app, the service or the core legs.
 */
class DeviceServices(
    private val context: Context,
    private val store: AgtStore,
    private val supervisor: ProcessSupervisor,
    private val coreHealth: () -> CoreHealthSnapshot = {
        CoreHealthSnapshot(
            LegHealth.UNKNOWN, LegHealth.UNKNOWN, LegHealth.UNKNOWN,
            LegHealth.UNKNOWN, LegHealth.UNKNOWN, LegHealth.UNKNOWN,
            LegHealth.UNKNOWN
        )
    }
) {
    private val appContext = context.applicationContext
    private val filesDir = appContext.filesDir
    val usb = UsbCore(appContext, File(filesDir, "agt/downloads"))

    /** The paired computer door. Keys live in the app
     * private folder and never leave it in plain words.
     * The phone name the computer sees names this device
     * model only. */
    val pcClient = PcNodeClient(
        File(filesDir, "agt/pc"),
        "AGT on " + (android.os.Build.MODEL ?: "this phone")
    )

    val pc = PcService(pcClient)

    /** The mesh door. Identity, family record and peer
     * registry live in the app private folder, and mesh calls
     * ride the same sealed pair roads as every other computer
     * call through the one paired computer client above. */
    val meshStore = MeshStore(
        File(filesDir, "agt/mesh"),
        "AGT on " + (android.os.Build.MODEL ?: "this phone"),
        identitySource = object : MeshIdentitySource {
            private val identity = DeviceIdentity(appContext, store)
            override fun publicKeyBytes(): ByteArray =
                identity.publicKeyBytes()
            override fun sign(bytes: ByteArray): ByteArray =
                identity.sign(bytes)
        },
        familyMirrorFile = File(filesDir, "agt/mesh_family.json")
    )

    val mesh = MeshJobs(
        MeshClient(
            pcClient, meshStore,
            "AGT on " + (android.os.Build.MODEL ?: "this phone")
        ),
        meshStore
    )

    fun pcPage(section: String, query: Map<String, String>): PcPageView =
        pc.page(section, query)

    fun pcAction(op: String, fields: Map<String, String>): ActionResult =
        pc.action(op, fields)

    fun pcRelay(body: String): ActionResult = pc.relay(body)

    private val ramDir = File(filesDir, "agt/ram").apply { mkdirs() }
    private val protectedStore = FileProtectedMarkStore(File(ramDir, "protected.txt"))
    private val logStore = FileReliefLogStore(File(ramDir, "relief-log.txt"))
    private val settingsStore = FileRamSettingsStore(File(ramDir, "settings.txt"))
    private val circuitBreaker = ReliefCircuitBreaker(
        FileCircuitBreakerStore(File(ramDir, "breaker.txt"))
    )
    private val tracker = LoadStateTracker()
    private val activityStamps = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Volatile
    var lastRelief: ReliefResult? = null
        private set

    @Volatile
    private var screenOffSinceMs: Long = 0L

    fun start() {
        try {
            usb.host.start(object : com.novainc.agt.usb.UsbHostController.Listener {
                override fun onDeviceAttached(
                    device: com.novainc.agt.usb.UsbDeviceInfo
                ) {
                    HeartbeatLog.append(
                        appContext, "usb attached " + device.kind.label
                    )
                }

                override fun onDeviceDetached(deviceId: String) {
                    HeartbeatLog.append(appContext, "usb detached")
                }

                override fun onPermissionResult(
                    device: com.novainc.agt.usb.UsbDeviceInfo, granted: Boolean
                ) {
                    HeartbeatLog.append(
                        appContext,
                        "usb permission " + if (granted) "granted" else "denied"
                    )
                }
            })
        } catch (e: Exception) {
        }
        try {
            usb.volumes.startWatching(object :
                com.novainc.agt.usb.MountedVolumes.Listener {
                override fun onVolumesChanged(
                    volumes: List<StorageVolumeInfo>
                ) {
                }
            })
        } catch (e: Exception) {
        }
    }

    fun stop() {
        try { usb.host.stop() } catch (e: Exception) { }
        try { usb.volumes.stopWatching() } catch (e: Exception) { }
    }

    fun noteActivity(deploymentId: String) {
        activityStamps[deploymentId] = System.currentTimeMillis()
        try { tracker.noteRequest(deploymentId, System.currentTimeMillis()) }
        catch (e: Exception) { }
    }

    fun noteScreenOff(off: Boolean) {
        screenOffSinceMs = if (off) System.currentTimeMillis() else 0L
    }

    // ---- view shaping ----

    private fun volumeView(v: StorageVolumeInfo): VolumeView = VolumeView(
        id = v.id, name = v.name, kind = v.kind.label, state = v.state.label,
        setup = v.setup.label, access = v.access.label,
        totalBytes = v.totalBytes, freeBytes = v.freeBytes,
        usedBytes = v.usedBytes, fileSystem = v.fileSystemName,
        browsable = v.browsable, writable = v.writable
    )

    private fun entryView(e: StorageEntry): VolumeEntryView = VolumeEntryView(
        name = e.name, path = e.relativePath, isDirectory = e.isDirectory,
        sizeBytes = e.sizeBytes, modifiedMs = e.modifiedAtMillis
    )

    private fun accessView(): AccessView {
        val state = usb.accessState()
        return AccessView(
            mode = state.mode.label, explanation = state.explanation,
            grantRoad = state.grantRoadText, reducedMode = state.reducedModeText
        )
    }

    fun usbPage(volumeId: String, path: String): UsbPageView {
        val snapshot = usb.snapshot()
        var entries = emptyList<VolumeEntryView>()
        var note = ""
        if (volumeId.isNotEmpty()) {
            when (val listing = usb.volumes.listEntries(volumeId, path)) {
                is UsbResult.Ok -> {
                    entries = listing.value.entries.map { entryView(it) }
                    if (listing.value.truncated) {
                        note = "Showing " + entries.size + " of " +
                            listing.value.totalCount + " entries."
                    }
                }
                is UsbResult.Err -> note = listing.error.message +
                    (listing.detail?.let { " " + it } ?: "")
            }
        }
        return UsbPageView(
            hostSupported = snapshot.hostSupported,
            devices = snapshot.devices.map { d ->
                UsbDeviceView(
                    id = d.id, name = d.displayName, kind = d.kind.label,
                    vendorProduct = d.vendorProductText,
                    permission = d.permission.label,
                    className = d.deviceClassName,
                    interfacesText = d.interfaces.joinToString("; ") { iface ->
                        iface.className + " with " + iface.endpoints.size +
                            " endpoints"
                    }.ifEmpty { "No interfaces reported." },
                    serial = d.serialNumber
                )
            },
            volumes = snapshot.volumes.map { volumeView(it) },
            pcLink = PcLinkView(
                kind = snapshot.pcLink.kind.label,
                summary = snapshot.pcLink.summary,
                connected = snapshot.pcLink.connected,
                charging = snapshot.pcLink.charging,
                batteryPercent = snapshot.pcLink.batteryPercent
            ),
            access = accessView(),
            listingVolumeId = volumeId, listingPath = path,
            entries = entries, listingNote = note
        )
    }

    fun sdPage(
        volumeId: String, path: String, query: String, biggest: Boolean
    ): SdPageView {
        val volumes = usb.volumes.listVolumes()
        val card = usb.volumes.sdCard()
        val targetId = volumeId.ifEmpty { card?.id ?: "" }
        var entries = emptyList<VolumeEntryView>()
        var note = ""
        if (card != null && targetId.isNotEmpty() && query.isEmpty()) {
            when (val listing = usb.volumes.listEntries(targetId, path)) {
                is UsbResult.Ok -> {
                    entries = listing.value.entries.map { entryView(it) }
                    if (listing.value.truncated) {
                        note = "Showing " + entries.size + " of " +
                            listing.value.totalCount + " entries."
                    }
                }
                is UsbResult.Err -> note = listing.error.message +
                    (listing.detail?.let { " " + it } ?: "")
            }
        }
        var hits = emptyList<VolumeEntryView>()
        if (card != null && query.isNotBlank()) {
            when (val found = usb.volumes.searchByName(card.id, query)) {
                is UsbResult.Ok -> hits = found.value.map { entryView(it.entry) }
                is UsbResult.Err -> note = found.error.message
            }
        }
        var biggestFiles = emptyList<VolumeEntryView>()
        var biggestFolders = emptyList<VolumeEntryView>()
        if (card != null && biggest) {
            when (val report = usb.volumes.biggest(card.id)) {
                is UsbResult.Ok -> {
                    biggestFiles = report.value.files.map { entryView(it) }
                    biggestFolders = report.value.folders.map { folder ->
                        VolumeEntryView(
                            name = folder.name, path = folder.relativePath,
                            isDirectory = true, sizeBytes = folder.totalBytes,
                            modifiedMs = 0L
                        )
                    }
                    if (report.value.truncated) {
                        note = "The card holds more than the bounded walk " +
                            "covered, so the biggest list may miss deeper files."
                    }
                }
                is UsbResult.Err -> note = report.error.message
            }
        }
        val admin = card?.let {
            when (val state = usb.volumes.adminState(it.id)) {
                is UsbResult.Ok -> state.value.formatSettingsPath + " " +
                    state.value.ejectSettingsPath
                is UsbResult.Err -> ""
            }
        } ?: ""
        return SdPageView(
            card = card?.let { volumeView(it) },
            volumes = volumes.map { volumeView(it) },
            access = accessView(),
            listingPath = path, entries = entries, listingNote = note,
            query = query, searchHits = hits,
            biggestFiles = biggestFiles, biggestFolders = biggestFolders,
            adminNote = admin
        )
    }

    fun deviceSignature(): String {
        val snapshot = usb.snapshot()
        val loads = loads()
        return listOf(
            snapshot.devices.size.toString(),
            snapshot.devices.joinToString(",") { it.stableKey + it.permission.name },
            snapshot.volumes.joinToString(",") { it.id + it.state.name + it.freeBytes },
            snapshot.pcLink.kind.name,
            loads.joinToString(",") { it.id + it.state.name }
        ).joinToString("|")
    }

    // ---- RAM reliever ----

    private fun memoryReading(): Pair<Long, Long> {
        return try {
            val manager = appContext.getSystemService(Context.ACTIVITY_SERVICE)
                as ActivityManager
            val info = ActivityManager.MemoryInfo()
            manager.getMemoryInfo(info)
            info.totalMem to info.availMem
        } catch (e: Exception) {
            0L to 0L
        }
    }

    /** Whole tree memory under the launcher pid, so
     * Chromium children inside watch and desktop loads
     * count toward that load and browser work sheds
     * first with honest numbers. Protected core loads
     * are still never shed. */
    private fun rssBytes(
        pid: Long, procs: List<MemoryGuard.ProcEntry>
    ): Long? {
        if (pid <= 0) return null
        return try {
            val total = MemoryGuard.treeRssBytes(pid, procs)
            if (total > 0) total else null
        } catch (e: Exception) {
            null
        }
    }

    /** Owner protected deployment ids, read live from
     * the persisted marks. The watchdog reconciler uses
     * them to heal core desktop loads even in the dark. */
    fun protectedIds(): Set<String> = try {
        protectedStore.protectedIds()
    } catch (e: Exception) {
        emptySet()
    }

    fun loads(): List<DeploymentLoad> {
        val now = System.currentTimeMillis()
        val processes = try { store.loadProcesses() } catch (e: Exception) {
            emptyList()
        }
        val protectedIds = try { protectedStore.protectedIds() }
        catch (e: Exception) { emptySet() }
        val deployments = store.loadDeployments()
            .filter { it.deletedAt == null }
        // One process snapshot for the whole pass. Every
        // running load used to trigger its own full proc
        // scan inside rssBytes, so six running deployments
        // meant six scans of every pid stat and status
        // file on every relief check. The snapshot is
        // taken only when a running load will read it,
        // and every load in the pass is measured against
        // the same instant, which is also the more honest
        // comparison for the shed decision.
        val procs = if (deployments.any {
                supervisor.isRunning(it.id)
            }
        ) {
            try { MemoryGuard.readProcs() }
            catch (e: Exception) { emptyList() }
        } else {
            emptyList()
        }
        val treeRss = MemoryGuard.treeRssBytesByRoot(
            processes.map { it.pid }, procs
        )
        val loads = deployments
            .map { deployment ->
                val record = processes.firstOrNull {
                    it.deploymentId == deployment.id
                }
                val running = supervisor.isRunning(deployment.id)
                val tracked = tracker.stateOf(deployment.id)
                val state = when {
                    running -> LoadState.RUNNING
                    tracked == LoadState.RESTING -> LoadState.RESTING
                    tracked == LoadState.WAKING -> LoadState.WAKING
                    else -> LoadState.RESTING
                }
                val logModified = try {
                    store.logFileFor(deployment.id).lastModified()
                } catch (e: Exception) {
                    0L
                }
                val lastActivity = maxOf(
                    activityStamps[deployment.id] ?: 0L,
                    logModified,
                    record?.startedAt ?: deployment.createdAt
                )
                val kind = com.novainc.agt.ram.LoadClassifier.kindOf(
                    deployment.name, deployment.kind, deployment.command
                )
                val browser = kind == LoadKind.BROWSER
                DeploymentLoad(
                    id = deployment.id, name = deployment.name,
                    memoryBytes = if (running) {
                        treeRss[record?.pid ?: 0L]
                            ?.takeIf { it > 0L }
                    } else {
                        null
                    },
                    lastActivityMs = if (lastActivity > 0) lastActivity else now,
                    kind = kind, browser = browser,
                    protectedByOwner = deployment.id in protectedIds,
                    state = state
                )
            }
        tracker.registerAll(loads)
        return loads
    }

    private fun executor(): ReliefExecutor = object : ReliefExecutor {
        override fun stopDeployment(loadId: String): StopOutcome {
            val deployment = store.loadDeployments()
                .firstOrNull { it.id == loadId && it.deletedAt == null }
                ?: return StopOutcome.Failed("No such deployment.")
            if (!supervisor.isRunning(loadId)) {
                // A rest decision clears desire even when
                // the child already died, so the watchdog
                // never revives work the reliever rested.
                supervisor.restDeployment(loadId)
                return StopOutcome.Stopped
            }
            return try {
                supervisor.stop(loadId)
                if (supervisor.isRunning(loadId)) {
                    StopOutcome.Refused("The deployment is still running.")
                } else {
                    StopOutcome.Stopped
                }
            } catch (e: Exception) {
                StopOutcome.Failed(e.message ?: "The stop failed.")
            }
        }

        override fun trimOwnCaches(): ActionOutcome {
            var freed = 0L
            for (dir in listOf(appContext.cacheDir, appContext.externalCacheDir)) {
                if (dir == null) continue
                freed += deleteChildren(dir)
            }
            return ActionOutcome(true, "Own caches trimmed, " + freed + " bytes.")
        }

        override fun releaseOwnBuffers(): ActionOutcome =
            ActionOutcome(true, "Own buffers released.")

        override fun requestGc(): ActionOutcome {
            System.gc()
            return ActionOutcome(true, "Garbage collection requested.")
        }

        override fun measureMemoryBytes(): Long? {
            val (total, free) = memoryReading()
            return if (total > 0) total - free else null
        }
    }

    private fun deleteChildren(dir: File): Long {
        var freed = 0L
        val children = try { dir.listFiles() } catch (e: Exception) { null }
            ?: return 0L
        for (child in children) {
            freed += deleteTree(child)
        }
        return freed
    }

    private fun deleteTree(file: File): Long {
        var freed = 0L
        if (file.isDirectory) {
            val children = try { file.listFiles() } catch (e: Exception) { null }
            children?.forEach { freed += deleteTree(it) }
        } else {
            freed += file.length()
        }
        try { file.delete() } catch (e: Exception) { }
        return freed
    }

    fun relieve(
        trigger: ReliefTrigger, trimLevel: Int? = null
    ): ReliefResult {
        val counterStarted = System.nanoTime()
        val stored = settingsStore.load()
        // Device profile governor floor: lite and small
        // phones act at lower memory pressure than the
        // stored default. Full profile keeps 85, the old
        // threshold. A stored owner threshold stricter
        // than the profile still wins.
        val profileThreshold = try {
            DeviceDetection.detect(
                appContext,
                overrideWord = store.loadSettings()
                    .deviceProfileOverride,
                forceFullProfile =
                    com.novainc.agt.BuildConfig.FLAVOR_NAME ==
                        BuildGuard.FLAVOR_REDMI10C
            ).caps.pressureThresholdPercent
        } catch (e: Exception) {
            stored.pressureThresholdPercent
        }
        val settings = stored.copy(
            pressureThresholdPercent = minOf(
                stored.pressureThresholdPercent, profileThreshold
            )
        )
        val (total, free) = memoryReading()
        val usedPercent = if (total > 0) {
            ((total - free) * 100 / total).toInt()
        } else {
            null
        }
        val runner = ReliefRunner(
            engine = RamRelieverEngine(settings),
            executor = executor(),
            tracker = tracker,
            logStore = logStore,
            protectedStore = protectedStore,
            coreHealthProvider = object : CoreHealthProvider {
                override fun snapshot(): CoreHealthSnapshot = coreHealth()
            },
            pressureProbe = object : PressureProbe {
                override fun sample(): PressureSample? {
                    val (probeTotal, probeFree) = memoryReading()
                    return if (probeTotal <= 0) {
                        null
                    } else {
                        PressureSample(
                            usedMemoryPercent =
                                ((probeTotal - probeFree) * 100 / probeTotal).toInt(),
                            trimLevel = null
                        )
                    }
                }
            },
            circuitBreaker = circuitBreaker,
            doubtCheck = ProcessIdentityDoubtCheck(
                recordedFor = { deploymentId ->
                    val record = store.loadProcesses().firstOrNull {
                        it.deploymentId == deploymentId
                    }
                    if (record == null || record.pid <= 0 ||
                        record.startTicks <= 0
                    ) {
                        null
                    } else {
                        ProcessIdentity(
                            pid = record.pid.toInt(),
                            startTimeTicks = record.startTicks,
                            deploymentId = deploymentId
                        )
                    }
                },
                observedFor = { deploymentId ->
                    val record = store.loadProcesses().firstOrNull {
                        it.deploymentId == deploymentId
                    }
                    if (record == null || record.pid <= 0) {
                        null
                    } else {
                        val ticks = supervisor.startTicksOf(record.pid)
                        ObservedProcess(
                            pid = record.pid.toInt(),
                            startTimeTicks = ticks.takeIf { it > 0 },
                            deploymentId = deploymentId,
                            processName = record.name
                        )
                    }
                },
                ownPid = { android.os.Process.myPid() }
            )
        )
        val result = runner.run(
            loads(),
            ReliefRequest(
                trigger = trigger,
                nowMs = System.currentTimeMillis(),
                screenOffSinceMs = screenOffSinceMs.takeIf { it > 0 },
                trimLevel = trimLevel,
                usedMemoryPercent = usedPercent
            )
        )
        lastRelief = result
        ResidualCounters.record(
            "ram.relief." + trigger.name,
            durationMs =
                (System.nanoTime() - counterStarted) / 1_000_000L
        )
        return result
    }

    fun wake(deploymentId: String): ActionResult {
        val deployment = store.loadDeployments()
            .firstOrNull { it.id == deploymentId && it.deletedAt == null }
            ?: return ActionResult(false, "No such deployment.")
        noteActivity(deploymentId)
        if (supervisor.isRunning(deploymentId)) {
            return ActionResult(true, deployment.name + " is already running.")
        }
        return try {
            tracker.wake(deploymentId)
            supervisor.start(deployment)
            tracker.completeWake(deploymentId, true)
            ActionResult(true, deployment.name + " is waking.")
        } catch (e: Exception) {
            ActionResult(false, e.message ?: "The wake failed.")
        }
    }

    /** A request for a resting deployment wakes it. The
     * tunnel and dashboard roads call this before serving a
     * deployment address where that road exists. */
    fun wakeIfResting(deploymentId: String): Boolean {
        if (supervisor.isRunning(deploymentId)) return true
        val state = tracker.stateOf(deploymentId)
        if (state == LoadState.RESTING || state == LoadState.WAKING) {
            return wake(deploymentId).ok
        }
        return false
    }

    fun ramPage(): RamPageView {
        val (total, free) = memoryReading()
        val settings = settingsStore.load()
        val now = System.currentTimeMillis()
        val entries = try { logStore.entries() } catch (e: Exception) {
            emptyList()
        }
        val last = entries.lastOrNull()
        return RamPageView(
            memoryTotalBytes = total, memoryFreeBytes = free,
            loads = loads().map { load ->
                RamLoadView(
                    id = load.id, name = load.name,
                    state = when (load.state) {
                        LoadState.RUNNING -> "Running"
                        LoadState.RESTING -> "Resting"
                        LoadState.WAKING -> "Waking"
                        LoadState.SHEDDING -> "Resting now"
                        LoadState.SHED_FAILED -> "Shed failed"
                        LoadState.SHED_REFUSED -> "Shed refused"
                    },
                    memoryBytes = load.memoryBytes,
                    unusedMs = (now - load.lastActivityMs).coerceAtLeast(0),
                    browser = load.browser,
                    protectedByOwner = load.protectedByOwner
                )
            },
            log = entries.takeLast(30).reversed().map { entry ->
                RamLogView(
                    atMs = entry.atMs,
                    text = listOfNotNull(
                        entry.loadName, entry.action.name.lowercase(),
                        entry.detail.takeIf { it.isNotBlank() },
                        entry.measuredDiffBytes?.let {
                            "measured change " + it + " bytes"
                        }
                    ).joinToString(" · ")
                )
            },
            autoEnabled = settings.autoEnabled,
            idleWindowMinutes = settings.idleWindowMs / 60000,
            lastReliefMs = last?.atMs,
            lastMeasuredDiffBytes = lastRelief?.measuredDiffBytes
                ?: last?.measuredDiffBytes,
            breakerNote = circuitBreaker.heldReason(
                System.currentTimeMillis()
            ) ?: if (coreHealth().allHealthy()) {
                "Core legs are standing. Automatic relief is armed."
            } else {
                "A core leg is not proven sound, so relief will " +
                    "spare everything until it is."
            }
        )
    }

    // ---- dashboard actions ----

    fun deviceAction(op: String, fields: Map<String, String>): ActionResult {
        fun resultOf(result: UsbResult<*>, okText: String): ActionResult =
            when (result) {
                is UsbResult.Ok -> ActionResult(true, okText)
                is UsbResult.Err -> ActionResult(
                    false, result.error.message +
                        (result.detail?.let { " " + it } ?: "")
                )
            }
        return try {
            when (op) {
                "usb_permission" -> resultOf(
                    usb.host.requestPermission(fields["device"] ?: ""),
                    "Permission asked on the phone screen."
                )
                "grant_access" -> {
                    val intent = usb.volumes.allFilesAccessIntent()
                    if (intent == null) {
                        ActionResult(
                            true,
                            "Storage access is already granted or the grant " +
                                "screen is not offered on this Android version. " +
                                accessView().grantRoad
                        )
                    } else {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        appContext.startActivity(intent)
                        ActionResult(
                            true,
                            "The grant screen is open on the phone. " +
                                "AGT still works in reduced mode if you decline."
                        )
                    }
                }
                "mkdir" -> resultOf(
                    usb.volumes.createFolder(
                        fields["volume"] ?: "", fields["path"] ?: "",
                        fields["name"] ?: ""
                    ), "Folder created."
                )
                "rename" -> resultOf(
                    usb.volumes.rename(
                        fields["volume"] ?: "", fields["path"] ?: "",
                        fields["name"] ?: "",
                        overwriteConfirmed = fields["confirm"] == "yes"
                    ), "Renamed."
                )
                "delete" -> resultOf(
                    usb.volumes.delete(
                        fields["volume"] ?: "", fields["path"] ?: "",
                        confirmed = fields["confirm"] == "yes",
                        recursiveConfirmed = fields["confirm"] == "yes"
                    ), "Deleted."
                )
                "copy" -> {
                    val sourcePath = fields["path"] ?: ""
                    val destFolder = fields["destPath"] ?: ""
                    when (val copied = usb.volumes.copyFile(
                        fields["volume"] ?: "", sourcePath,
                        fields["destVolume"] ?: "", destFolder, null,
                        overwriteConfirmed = fields["confirm"] == "yes"
                    )) {
                        is UsbResult.Ok -> ActionResult(
                            true,
                            "Copied " + copied.value.bytesCopied +
                                " bytes and verified the size."
                        )
                        is UsbResult.Err -> ActionResult(
                            false, copied.error.message +
                                (copied.detail?.let { " " + it } ?: "")
                        )
                    }
                }
                "ram_free_now" -> {
                    val result = relieve(ReliefTrigger.MANUAL)
                    ActionResult(
                        true,
                        "Relief ran. Rested " + result.shedIds.size +
                            " deployments." +
                            (result.measuredDiffBytes?.let {
                                " Measured change " + it + " bytes."
                            } ?: " No measured change was available.")
                    )
                }
                "ram_protect" -> {
                    val id = fields["deployment"] ?: ""
                    protectedStore.setProtected(id, true)
                    tracker.setProtected(id, true)
                    ActionResult(true, "Protected. The reliever will never rest it.")
                }
                "ram_unprotect" -> {
                    val id = fields["deployment"] ?: ""
                    protectedStore.setProtected(id, false)
                    tracker.setProtected(id, false)
                    ActionResult(true, "Protection removed.")
                }
                "ram_wake" -> wake(fields["deployment"] ?: "")
                "ram_settings" -> {
                    val current = settingsStore.load()
                    val minutes = fields["idleMinutes"]?.toLongOrNull()
                        ?.coerceIn(1, 1440) ?: (current.idleWindowMs / 60000)
                    settingsStore.save(
                        current.copy(
                            autoEnabled = fields["auto"] == "yes",
                            idleWindowMs = minutes * 60000
                        )
                    )
                    ActionResult(true, "Reliever settings saved.")
                }
                else -> ActionResult(false, "Unknown device action.")
            }
        } catch (e: Exception) {
            ActionResult(false, e.message ?: "The device action failed.")
        }
    }

    fun deviceUpload(
        volumeId: String, dir: String, name: String,
        input: InputStream, length: Long
    ): ActionResult {
        return when (val begun = usb.volumes.beginUpload(
            volumeId, dir, name, length, overwriteConfirmed = false
        )) {
            is UsbResult.Err -> ActionResult(
                false, begun.error.message +
                    (begun.detail?.let { " " + it } ?: "")
            )
            is UsbResult.Ok -> {
                val sink = begun.value
                try {
                    val buffer = ByteArray(128 * 1024)
                    var remaining = length
                    while (remaining > 0) {
                        val want = minOf(buffer.size.toLong(), remaining).toInt()
                        val read = input.read(buffer, 0, want)
                        if (read < 0) break
                        remaining -= read
                        when (val written = sink.write(buffer, 0, read)) {
                            is UsbResult.Err -> {
                                sink.abort()
                                return ActionResult(false, written.error.message)
                            }
                            is UsbResult.Ok -> { }
                        }
                    }
                    when (val finished = sink.finish()) {
                        is UsbResult.Ok -> ActionResult(
                            true, "Uploaded " + name + " and verified the size."
                        )
                        is UsbResult.Err -> ActionResult(
                            false, finished.error.message +
                                (finished.detail?.let { " " + it } ?: "")
                        )
                    }
                } catch (e: Exception) {
                    try { sink.abort() } catch (ignored: Exception) { }
                    ActionResult(false, e.message ?: "The upload failed.")
                }
            }
        }
    }

    fun deviceDownloadReady(
        volumeId: String, path: String, zip: Boolean
    ): ActionResult {
        val volume = usb.volumes.volumeById(volumeId)
            ?: return ActionResult(false, "No such volume.")
        val rootPath = volume.effectiveRootPath
            ?: return ActionResult(false, "That volume is not browsable.")
        val target = when (val resolved = PathGuard.resolveInside(
            File(rootPath), path
        )) {
            is UsbResult.Ok -> resolved.value
            is UsbResult.Err -> return ActionResult(false, resolved.error.message)
        }
        return if (zip) {
            if (target.isDirectory) {
                ActionResult(true, "Ready.")
            } else {
                ActionResult(false, "That is not a folder.")
            }
        } else if (target.isFile) {
            ActionResult(true, "Ready.")
        } else {
            ActionResult(false, "That is not a file.")
        }
    }

    fun deviceDownload(
        volumeId: String, path: String, zip: Boolean, output: OutputStream
    ): ActionResult {
        if (zip) {
            return when (val result = usb.volumes.downloadFolderZip(
                volumeId, path, output
            )) {
                is UsbResult.Ok -> ActionResult(true, "Folder sent as zip.")
                is UsbResult.Err -> ActionResult(false, result.error.message)
            }
        }
        val volume = usb.volumes.volumeById(volumeId)
            ?: return ActionResult(false, "No such volume.")
        val rootPath = volume.effectiveRootPath
            ?: return ActionResult(false, "That volume is not browsable.")
        val file = when (val resolved = PathGuard.resolveInside(
            File(rootPath), path
        )) {
            is UsbResult.Ok -> resolved.value
            is UsbResult.Err -> return ActionResult(false, resolved.error.message)
        }
        if (!file.isFile) return ActionResult(false, "That is not a file.")
        return try {
            file.inputStream().use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                }
            }
            output.flush()
            ActionResult(true, "File sent.")
        } catch (e: Exception) {
            ActionResult(false, e.message ?: "The download failed.")
        }
    }

    // ---- signed job road ----

    private fun text(payload: JsonObject, key: String): String =
        try {
            payload.get(key)?.takeIf { it.isJsonPrimitive }?.asString ?: ""
        } catch (e: Exception) {
            ""
        }

    private fun bool(payload: JsonObject, key: String): Boolean =
        try {
            payload.get(key)?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
        } catch (e: Exception) {
            false
        }

    private fun fail(message: String): JsonObject =
        JsonObject().apply { addProperty("error", message.take(300)) }

    private fun volumeJson(v: StorageVolumeInfo): JsonObject = JsonObject().apply {
        addProperty("id", v.id.take(120))
        addProperty("name", v.name.take(120))
        addProperty("kind", v.kind.name)
        addProperty("state", v.state.name)
        addProperty("setup", v.setup.name)
        addProperty("access", v.access.name)
        addProperty("totalBytes", v.totalBytes)
        addProperty("freeBytes", v.freeBytes)
        addProperty("usedBytes", v.usedBytes)
        v.fileSystemName?.let { addProperty("fileSystem", it.take(40)) }
        addProperty("browsable", v.browsable)
        addProperty("writable", v.writable)
    }

    private fun entriesJson(entries: List<StorageEntry>): JsonArray {
        val array = JsonArray()
        for (entry in entries.take(200)) {
            array.add(JsonObject().apply {
                addProperty("name", entry.name.take(200))
                addProperty("path", entry.relativePath.take(500))
                addProperty("directory", entry.isDirectory)
                addProperty("sizeBytes", entry.sizeBytes)
                addProperty("modifiedMs", entry.modifiedAtMillis)
            })
        }
        return array
    }

    /** One device job. The MAIN gate stands in JobEngine
     * before this is ever called. Payloads are validated
     * here and every answer is bounded. */
    fun deviceJob(kind: String, payload: JsonObject): JsonObject {
        if (kind in PcService.JOB_KINDS) return pc.job(kind, payload)
        if (kind in MeshJobs.JOB_KINDS) return mesh.job(kind, payload)
        return try {
            when (kind) {
                "usb_list" -> {
                    val snapshot = usb.snapshot()
                    JsonObject().apply {
                        addProperty("hostSupported", snapshot.hostSupported)
                        val devices = JsonArray()
                        for (device in snapshot.devices.take(32)) {
                            devices.add(JsonObject().apply {
                                addProperty("id", device.id.take(200))
                                addProperty("name", device.displayName.take(200))
                                addProperty("kind", device.kind.name)
                                addProperty("vendorId", device.vendorId)
                                addProperty("productId", device.productId)
                                addProperty("permission", device.permission.name)
                                addProperty("interfaces", device.interfaces.size)
                            })
                        }
                        add("devices", devices)
                        val volumes = JsonArray()
                        snapshot.volumes.take(16).forEach { volumes.add(volumeJson(it)) }
                        add("volumes", volumes)
                        add("pcLink", JsonObject().apply {
                            addProperty("kind", snapshot.pcLink.kind.name)
                            addProperty("connected", snapshot.pcLink.connected)
                            addProperty("summary", snapshot.pcLink.summary.take(300))
                        })
                    }
                }
                "usb_permission" -> {
                    val id = text(payload, "device")
                    if (id.isBlank()) return fail("device is required")
                    when (val result = usb.host.requestPermission(id)) {
                        is UsbResult.Ok -> JsonObject().apply {
                            addProperty("permission", result.value.name)
                        }
                        is UsbResult.Err -> fail(result.error.message)
                    }
                }
                "sd_list", "usb_files", "sd_files" -> {
                    val volumeId = text(payload, "volume").ifEmpty {
                        usb.volumes.sdCard()?.id ?: ""
                    }
                    if (volumeId.isBlank()) return fail("volume is required")
                    val path = text(payload, "path")
                    when (val listing = usb.volumes.listEntries(volumeId, path)) {
                        is UsbResult.Ok -> JsonObject().apply {
                            addProperty("volume", volumeId.take(120))
                            addProperty("path", path.take(500))
                            addProperty("totalCount", listing.value.totalCount)
                            addProperty("truncated", listing.value.truncated)
                            add("entries", entriesJson(listing.value.entries))
                        }
                        is UsbResult.Err -> fail(listing.error.message)
                    }
                }
                "sd_search" -> {
                    val card = usb.volumes.sdCard()
                        ?: return fail("No SD card is present.")
                    val query = text(payload, "query")
                    if (query.isBlank()) return fail("query is required")
                    when (val found = usb.volumes.searchByName(card.id, query)) {
                        is UsbResult.Ok -> JsonObject().apply {
                            add("entries", entriesJson(found.value.map { it.entry }))
                        }
                        is UsbResult.Err -> fail(found.error.message)
                    }
                }
                "sd_biggest" -> {
                    val card = usb.volumes.sdCard()
                        ?: return fail("No SD card is present.")
                    when (val report = usb.volumes.biggest(card.id)) {
                        is UsbResult.Ok -> JsonObject().apply {
                            add("files", entriesJson(report.value.files))
                            val folders = JsonArray()
                            report.value.folders.take(50).forEach { folder ->
                                folders.add(JsonObject().apply {
                                    addProperty("path", folder.relativePath.take(500))
                                    addProperty("totalBytes", folder.totalBytes)
                                    addProperty("fileCount", folder.fileCount)
                                })
                            }
                            add("folders", folders)
                            addProperty("truncated", report.value.truncated)
                        }
                        is UsbResult.Err -> fail(report.error.message)
                    }
                }
                "usb_copy", "sd_copy" -> {
                    val sourceVolume = text(payload, "sourceVolume")
                    val sourcePath = text(payload, "sourcePath")
                    val destVolume = text(payload, "destVolume")
                    val destPath = text(payload, "destPath")
                    if (sourceVolume.isBlank() || sourcePath.isBlank() ||
                        destVolume.isBlank()
                    ) {
                        return fail("sourceVolume, sourcePath and destVolume are required")
                    }
                    when (val copied = usb.volumes.copyFile(
                        sourceVolume, sourcePath, destVolume, destPath, null,
                        overwriteConfirmed = bool(payload, "confirm")
                    )) {
                        is UsbResult.Ok -> JsonObject().apply {
                            addProperty("bytesCopied", copied.value.bytesCopied)
                            addProperty("verified", true)
                        }
                        is UsbResult.Err -> fail(copied.error.message)
                    }
                }
                "sd_mkdir" -> {
                    val card = usb.volumes.sdCard()
                        ?: return fail("No SD card is present.")
                    when (val made = usb.volumes.createFolder(
                        card.id, text(payload, "path"), text(payload, "name")
                    )) {
                        is UsbResult.Ok -> JsonObject().apply {
                            addProperty("created", true)
                        }
                        is UsbResult.Err -> fail(made.error.message)
                    }
                }
                "sd_rename" -> {
                    val card = usb.volumes.sdCard()
                        ?: return fail("No SD card is present.")
                    when (val renamed = usb.volumes.rename(
                        card.id, text(payload, "path"), text(payload, "name"),
                        overwriteConfirmed = bool(payload, "confirm")
                    )) {
                        is UsbResult.Ok -> JsonObject().apply {
                            addProperty("renamed", true)
                        }
                        is UsbResult.Err -> fail(renamed.error.message)
                    }
                }
                "sd_delete" -> {
                    if (!bool(payload, "confirm")) {
                        return fail("confirm true is required for delete")
                    }
                    val card = usb.volumes.sdCard()
                        ?: return fail("No SD card is present.")
                    when (val deleted = usb.volumes.delete(
                        card.id, text(payload, "path"),
                        confirmed = true, recursiveConfirmed = true
                    )) {
                        is UsbResult.Ok -> JsonObject().apply {
                            addProperty("deleted", true)
                        }
                        is UsbResult.Err -> fail(deleted.error.message)
                    }
                }
                "ram_free" -> {
                    val result = relieve(ReliefTrigger.MANUAL)
                    JsonObject().apply {
                        addProperty("shed", result.shedIds.size)
                        addProperty("failed", result.failedIds.size)
                        addProperty("refused", result.refusedIds.size)
                        result.measuredDiffBytes?.let {
                            addProperty("measuredDiffBytes", it)
                        }
                    }
                }
                "ram_state" -> {
                    val page = ramPage()
                    JsonObject().apply {
                        addProperty("memoryTotalBytes", page.memoryTotalBytes)
                        addProperty("memoryFreeBytes", page.memoryFreeBytes)
                        addProperty("autoEnabled", page.autoEnabled)
                        addProperty("idleWindowMinutes", page.idleWindowMinutes)
                        val loads = JsonArray()
                        page.loads.take(64).forEach { load ->
                            loads.add(JsonObject().apply {
                                addProperty("id", load.id.take(120))
                                addProperty("name", load.name.take(120))
                                addProperty("state", load.state)
                                load.memoryBytes?.let {
                                    addProperty("memoryBytes", it)
                                }
                                addProperty("protected", load.protectedByOwner)
                            })
                        }
                        add("loads", loads)
                    }
                }
                "ram_wake" -> {
                    val id = text(payload, "deployment")
                    if (id.isBlank()) return fail("deployment is required")
                    val result = wake(id)
                    if (result.ok) {
                        JsonObject().apply { addProperty("waking", true) }
                    } else {
                        fail(result.message)
                    }
                }
                "ram_protect" -> {
                    val id = text(payload, "deployment")
                    if (id.isBlank()) return fail("deployment is required")
                    val protect = bool(payload, "protect")
                    protectedStore.setProtected(id, protect)
                    tracker.setProtected(id, protect)
                    JsonObject().apply { addProperty("protected", protect) }
                }
                else -> fail("unknown device job kind")
            }
        } catch (e: Exception) {
            fail(e.message ?: "The device job failed.")
        }
    }

    fun telemetrySummary(): JsonObject {
        val snapshot = try { usb.snapshot() } catch (e: Exception) { null }
        val settings = try { settingsStore.load() } catch (e: Exception) {
            RamReliefSettings()
        }
        return JsonObject().apply {
            add("usb", JsonObject().apply {
                addProperty("devices", snapshot?.devices?.size ?: 0)
                addProperty(
                    "kinds",
                    snapshot?.devices?.map { it.kind.name }?.distinct()
                        ?.joinToString(",")?.take(200) ?: ""
                )
                addProperty("pcLink", snapshot?.pcLink?.kind?.name ?: "Unknown")
            })
            add("sd", JsonObject().apply {
                addProperty("present", snapshot?.sdCard != null)
                addProperty("freeBytes", snapshot?.sdCard?.freeBytes ?: 0L)
            })
            add("pc", JsonObject().apply {
                // Counts and state words only. Computer names
                // never ride telemetry, so a name the owner
                // chose can never leak through this road.
                val info = try { pc.info() } catch (e: Exception) { null }
                val computers = try {
                    pc.computers()
                } catch (e: Exception) {
                    emptyList()
                }
                addProperty("paired", info?.paired ?: false)
                addProperty("linkRoad", info?.linkRoad ?: "none")
                addProperty("computers", computers.size)
                addProperty(
                    "driving",
                    computers.count { it.state == "driving now" }
                )
                addProperty(
                    "holding",
                    computers.count { it.state == "holding" }
                )
                addProperty(
                    "asleep",
                    computers.count { it.state == "asleep" }
                )
            })
            add("ram", JsonObject().apply {
                addProperty("autoEnabled", settings.autoEnabled)
                lastRelief?.let { relief ->
                    addProperty("shedLastRun", relief.shedIds.size)
                    relief.measuredDiffBytes?.let {
                        addProperty("measuredDiffBytes", it)
                    }
                }
                val entries = try { logStore.entries() } catch (e: Exception) {
                    emptyList()
                }
                entries.lastOrNull()?.let {
                    addProperty("lastReliefMs", it.atMs)
                }
            })
        }
    }
}
