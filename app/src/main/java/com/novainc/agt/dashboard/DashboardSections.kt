package com.novainc.agt.dashboard

import com.novainc.agt.addons.AddonManifest
import com.novainc.agt.core.Deployment
import com.novainc.agt.installs.UpdateAll
import com.novainc.agt.installs.UpdateAllReport
import com.novainc.agt.installs.UpdateItemResult
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The dashboard's section records and action seam
 * (dashboard redesign, sections build, 2026-12-08).
 *
 * The owner's section list, each backed by the app's real
 * stores and engines, nothing rendered from a promise:
 * Deployments (the supervisor), Add ons (AddonStore plus
 * the candidate registry), Registry (deployments and add
 * ons together, server side search), Agents (the admitted
 * agent store, with links resolved through the app's own
 * capability registry), Installations (the install
 * progress store), Updates (the update all walk), MacroPads
 * (MacroService), Resources (the sampler), Storage (the
 * filesystem roots the spec explorer covers), Extension
 * (the server experience home, with its Dock face) and
 * Settings (theme, password chain, sessions).
 *
 * Reads ride the DashboardData seam, extended with default
 * methods so a source with nothing wired answers empty.
 * Actions ride [DashboardActions], a narrow seam in the
 * same style: the server invokes it, AgtRuntime wires it
 * to the real engines, and the tests drive a fake that
 * records every invocation.
 */

// ---- read records ----

/** One installed add on for the Add ons page, with its
 * update state against the candidate registry: the
 * candidate's version when one is registered for this add
 * on, and whether that candidate is newer than what is
 * installed (the update all walk's own comparison). */
data class LibraryAddon(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val installedBy: String,
    val candidateVersion: String?
)

/** One registered update candidate, installed or not. */
data class CandidateView(
    val id: String,
    val version: String
)

/** One installed runtime for the Add ons page's runtimes
 * list, from the runtime registry. */
data class LibraryRuntime(
    val name: String,
    val version: String,
    val installedBy: String
)

/** One row of the Registry: a deployment or an add on,
 * standing together as registered services. */
data class RegistryEntry(
    val kind: String,
    val name: String,
    val status: String,
    val detail: String
)

/** The Registry's search, pure: a blank query returns
 * everything; otherwise a case insensitive match on the
 * name or the kind. Server side, no JavaScript. */
object RegistryFilter {
    fun filter(entries: List<RegistryEntry>, query: String): List<RegistryEntry> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return entries
        return entries.filter {
            it.name.lowercase().contains(q) || it.kind.lowercase().contains(q)
        }
    }
}

/** One admitted agent for the Agents page: what the agent
 * store itself carries (id, role, admitted time), the last
 * activity the job feed attributes to it, and its counts
 * from the real deployment and job stores. */
data class AgentSummary(
    val agentId: String,
    val role: String,
    val addedAt: Long,
    val lastActivityAt: Long?,
    val deploymentsOwned: Int,
    val jobsRun: Int
)

/** One job on an agent's page, from the job feed. */
data class AgentJobView(
    val kind: String,
    val status: String,
    val summary: String,
    val at: Long
)

/** One agent's page: its summary, its own deployments, its
 * recent jobs, and its links. A link field is non-null
 * only when the capability registry resolved it live for
 * this agent at render time; the values are sensitive and
 * exist only in the rendered page, never in a log. */
data class AgentDetail(
    val summary: AgentSummary,
    val deployments: List<DashboardDeployment>,
    val recentJobs: List<AgentJobView>,
    val desktopLink: String?,
    val watchLink: String?
)

/** One stage of an installation, for the Installations
 * page: its name, its stored status, and its byte percent
 * where the record honestly carries one. */
data class InstallStageView(
    val name: String,
    val status: String,
    val percent: Int?
)

/** One install progress record, projected from the store's
 * record through its own stored accessors. */
data class InstallRecordView(
    val kind: String,
    val label: String,
    val target: String,
    val status: String,
    val percent: Int?,
    val stages: List<InstallStageView>,
    val failure: String?,
    val startedAt: Long,
    val finishedAt: Long?
)

/** The most recent completed update all run, as the
 * dashboard store keeps it. */
data class UpdateRunView(
    val startedAt: Long,
    val finishedAt: Long,
    val items: List<UpdateItemResult>
)

/** One macro for the MacroPads page: name and icon. The
 * command itself is not page data; running goes through
 * the action seam. */
data class MacroView(
    val name: String,
    val icon: String
)

/** One storage root the explorer covers, keyed the way
 * the spec files source keys its roots. */
data class StorageRoot(
    val key: String,
    val label: String
)

/** One deploy template the New deployment form offers, in
 * the engine's own catalogue. */
data class TemplateView(
    val id: String,
    val name: String
)

/** The Domains page: the tunnel as the stores carry it
 * (its hostname and its live state), this dashboard's own
 * local address, and one row per deployment address. */
data class DomainEntry(
    val name: String,
    val address: String,
    val status: String
)

data class DomainsView(
    val tunnelHostname: String,
    val tunnelState: String,
    val dashboardAddress: String,
    val entries: List<DomainEntry>
)

/** The New deployment form, as the action seam takes it:
 * the engine's own create doors only, a git create or a
 * template create, with the environment profile choice
 * naming a profile already defined on this phone (its
 * values are copied onto the new deployment through the
 * engine's profile paths, never shown on any page). */
data class NewDeploymentRequest(
    val kind: String,
    val templateId: String = "",
    val name: String = "",
    val gitUrl: String = "",
    val branch: String = "",
    val command: String = "",
    val port: Int = 0,
    val profileName: String = ""
)

/** One entry under a storage root: name, root relative
 * path, kind, size in bytes (0 for a folder, exactly as
 * the filesystem source reports folders) and mtime. */
data class StorageEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val sizeBytes: Long,
    val modifiedMs: Long
)

/** One live session for the Settings page: when it was
 * issued, when it ends, and whether it is the session
 * viewing the page. The token hash never reaches a page. */
data class SessionView(
    val createdAt: Long,
    val expiresAt: Long,
    val current: Boolean
)

// ---- action results ----

/** The outcome of one dashboard action, shown on the
 * section it returns to. */
data class ActionResult(
    val ok: Boolean,
    val message: String
)

/** The outcome of one macro run from the dashboard: the
 * refusal reason when it did not run, or the real exit
 * code and output tail when it did. */
data class MacroRunView(
    val macroName: String,
    val ran: Boolean,
    val message: String,
    val exitCode: Int?,
    val tail: String
)

// ---- the action seam ----

/**
 * The dashboard's actions, one narrow seam in the
 * DashboardData style. The dashboard is the phone owner's
 * own surface behind the owner's password, so its actions
 * act with the owner's authority over the owner's phone,
 * and everything they do is attributed "dashboard" in the
 * stores and run logs they touch (the macro run log's
 * header, the update walk's source, an add on's
 * installedBy), never dressed as an agent's act.
 */
interface DashboardActions {
    /** Start, stop or restart one deployment through the
     * supervisor; the answer names the deployment's status
     * after the action. */
    fun deploymentAction(deploymentId: String, action: String): ActionResult

    /** Create one deployment through the engine's own
     * create paths, the same doors the deploy job uses,
     * start it, and report it with the runtime detection
     * note the deploy job returns. Engine validation
     * refusals come back in the engine's own words. */
    fun createDeployment(request: NewDeploymentRequest): ActionResult

    /** Install one add on from a URL with its sha256 pin
     * through AddonStore's install path. */
    fun installAddon(url: String, sha256: String): ActionResult

    /** Remove one installed add on through AddonStore. */
    fun removeAddon(addonId: String): ActionResult

    /** Run one macro through MacroService. */
    fun runMacro(name: String): MacroRunView

    /** Begin an update all walk on a background thread.
     * False when a walk is already running. */
    fun startUpdateAll(): Boolean

    /** True while an update all walk is running. */
    fun updateAllRunning(): Boolean

    fun deviceAction(op: String, fields: Map<String, String>): ActionResult =
        ActionResult(false, "Device actions are not wired on this server.")

    fun deviceUpload(
        volumeId: String, dir: String, name: String,
        input: java.io.InputStream, length: Long
    ): ActionResult = ActionResult(false, "Uploads are not wired on this server.")

    fun deviceDownload(
        volumeId: String, path: String, zip: Boolean,
        output: java.io.OutputStream
    ): ActionResult = ActionResult(false, "Downloads are not wired on this server.")

    /** Checked before download headers go out, so a missing
     * file answers with a named refusal instead of an empty
     * download. */
    fun deviceDownloadReady(
        volumeId: String, path: String, zip: Boolean
    ): ActionResult = ActionResult(true, "Ready.")

    /** One PC section action against the paired node,
     * behind the same owner gate and CSRF proof as every
     * other state changing post. */
    fun pcAction(op: String, fields: Map<String, String>): ActionResult =
        ActionResult(false, "PC actions are not wired on this server.")

    /** One internet relay post from the paired node.
     * This door carries no dashboard session. The
     * sealed pair word inside the body is the gate,
     * checked in the PC service before anything is
     * handed over. The answer message is JSON text. */
    fun pcRelay(body: String): ActionResult =
        ActionResult(
            false, "{\"ok\":false,\"error\":\"relay_auth\"}"
        )

    /** One owner action aimed at one selected Android peer
     * only, through the signed fleet road. */
    fun fleetAction(
        fingerprint: String,
        op: String,
        fields: Map<String, String>
    ): ActionResult = ActionResult(
        false, "Fleet actions are not wired on this server."
    )

    /** One signed fleet door post from a family phone. No
     * dashboard session rides this door. The signed envelope
     * is the gate and is checked in the fleet service. */
    fun fleetDoor(path: String, body: String): ActionResult =
        ActionResult(
            false,
            "{\"ok\":false,\"error\":\"fleet_auth\"}"
        )
}

/** The unwired seam: every action refuses plainly. The
 * server's default, so a server built without actions (the
 * gate tests) can never fake a success. */
object NoopDashboardActions : DashboardActions {
    override fun deploymentAction(deploymentId: String, action: String) =
        ActionResult(false, "Deployment actions are not wired on this server.")

    override fun createDeployment(request: NewDeploymentRequest) =
        ActionResult(false, "Deployment creation is not wired on this server.")

    override fun installAddon(url: String, sha256: String) =
        ActionResult(false, "Add on installs are not wired on this server.")

    override fun removeAddon(addonId: String) =
        ActionResult(false, "Add on removal is not wired on this server.")

    override fun runMacro(name: String) = MacroRunView(
        name, false, "Macro runs are not wired on this server.", null, ""
    )

    override fun startUpdateAll(): Boolean = false

    override fun updateAllRunning(): Boolean = false
}

/**
 * The production actions: each method is a thin, guarded
 * step onto the same engine paths the job plane uses (the
 * supervisor's own start, stop and restart; AddonStore's
 * installFromUrl and remove; MacroService.run; the update
 * all walk), wired by AgtRuntime. The update walk runs on
 * its own daemon thread because a walk downloads payloads;
 * its report is recorded through [recordUpdateRun] when it
 * lands, and a walk that throws records itself as one
 * failed item rather than vanishing.
 */
class RuntimeDashboardActions(
    private val loadDeployment: (String) -> Deployment?,
    private val displayStatus: (Deployment) -> String,
    private val startDeployment: (Deployment) -> Unit,
    private val stopDeployment: (String) -> Unit,
    private val restartDeployment: (Deployment) -> Unit,
    private val installAddonPath: (url: String, sha256: String) -> AddonManifest.Installed,
    private val removeAddonPath: (String) -> Boolean,
    private val runMacroPath: (String) -> MacroRunView,
    private val updateWalk: () -> UpdateAllReport,
    private val recordUpdateRun: (startedAt: Long, finishedAt: Long, report: UpdateAllReport) -> Unit,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val createGitDeployment: (
        url: String, name: String, command: String, port: Int,
        env: Map<String, String>
    ) -> Deployment = { _, _, _, _, _ ->
        throw IllegalStateException("git creates are not wired")
    },
    private val createTemplateDeployment: (
        templateId: String, name: String
    ) -> Deployment = { _, _ ->
        throw IllegalStateException("template creates are not wired")
    },
    private val defineAndActivateProfile: (
        deploymentId: String, profileName: String,
        values: Map<String, String>
    ) -> Unit = { _, _, _ -> },
    private val profileEnv: (String) -> Map<String, String>? = { null },
    private val runtimeNote: (Deployment) -> String = { "" },
    private val deviceActionPath: (String, Map<String, String>) -> ActionResult =
        { _, _ -> ActionResult(false, "Device actions are not wired.") },
    private val deviceUploadPath: (String, String, String, java.io.InputStream, Long) -> ActionResult =
        { _, _, _, _, _ -> ActionResult(false, "Uploads are not wired.") },
    private val deviceDownloadPath: (String, String, Boolean, java.io.OutputStream) -> ActionResult =
        { _, _, _, _ -> ActionResult(false, "Downloads are not wired.") },
    private val deviceDownloadReadyPath: (String, String, Boolean) -> ActionResult =
        { _, _, _ -> ActionResult(true, "Ready.") },
    private val pcActionPath: (String, Map<String, String>) -> ActionResult =
        { _, _ -> ActionResult(false, "PC actions are not wired.") },
    private val pcRelayPath: (String) -> ActionResult =
        { _ ->
            ActionResult(
                false, "{\"ok\":false,\"error\":\"relay_auth\"}"
            )
        },
    private val fleetActionPath:
        (String, String, Map<String, String>) -> ActionResult =
        { _, _, _ ->
            ActionResult(false, "Fleet actions are not wired.")
        },
    private val fleetDoorPath: (String, String) -> ActionResult =
        { _, _ ->
            ActionResult(
                false,
                "{\"ok\":false,\"error\":\"fleet_auth\"}"
            )
        }
) : DashboardActions {

    override fun fleetAction(
        fingerprint: String,
        op: String,
        fields: Map<String, String>
    ): ActionResult = try {
        fleetActionPath(fingerprint, op, fields)
    } catch (e: Exception) {
        ActionResult(false, e.message ?: "The fleet action failed.")
    }

    override fun fleetDoor(path: String, body: String): ActionResult =
        try { fleetDoorPath(path, body) } catch (e: Exception) {
            ActionResult(
                false,
                "{\"ok\":false,\"error\":\"fleet_auth\"}"
            )
        }

    override fun pcAction(op: String, fields: Map<String, String>): ActionResult =
        try { pcActionPath(op, fields) } catch (e: Exception) {
            ActionResult(false, e.message ?: "The PC action failed.")
        }

    override fun pcRelay(body: String): ActionResult =
        try { pcRelayPath(body) } catch (e: Exception) {
            ActionResult(
                false, "{\"ok\":false,\"error\":\"relay_auth\"}"
            )
        }

    override fun deviceAction(op: String, fields: Map<String, String>): ActionResult =
        try { deviceActionPath(op, fields) } catch (e: Exception) {
            ActionResult(false, e.message ?: "The device action failed.")
        }

    override fun deviceUpload(
        volumeId: String, dir: String, name: String,
        input: java.io.InputStream, length: Long
    ): ActionResult = try {
        deviceUploadPath(volumeId, dir, name, input, length)
    } catch (e: Exception) {
        ActionResult(false, e.message ?: "The upload failed.")
    }

    override fun deviceDownload(
        volumeId: String, path: String, zip: Boolean,
        output: java.io.OutputStream
    ): ActionResult = try {
        deviceDownloadPath(volumeId, path, zip, output)
    } catch (e: Exception) {
        ActionResult(false, e.message ?: "The download failed.")
    }

    override fun deviceDownloadReady(
        volumeId: String, path: String, zip: Boolean
    ): ActionResult = try {
        deviceDownloadReadyPath(volumeId, path, zip)
    } catch (e: Exception) {
        ActionResult(false, e.message ?: "The download failed.")
    }


    private val updateRunning = AtomicBoolean(false)

    override fun deploymentAction(deploymentId: String, action: String): ActionResult {
        val deployment = loadDeployment(deploymentId)
            ?: return ActionResult(false, "No such deployment.")
        return try {
            when (action) {
                "start" -> startDeployment(deployment)
                "stop" -> stopDeployment(deployment.id)
                "restart" -> restartDeployment(deployment)
                else -> return ActionResult(false, "Unknown action: $action")
            }
            val fresh = loadDeployment(deploymentId) ?: deployment
            ActionResult(
                true,
                "${deployment.name}: $action, now ${displayStatus(fresh)}."
            )
        } catch (e: Exception) {
            ActionResult(
                false,
                "${deployment.name}: $action failed: ${e.message ?: "unknown error"}"
            )
        }
    }

    override fun createDeployment(request: NewDeploymentRequest): ActionResult {
        val profileName = request.profileName.trim()
        val profileValues: Map<String, String> = if (profileName.isEmpty()) {
            emptyMap()
        } else {
            profileEnv(profileName)
                ?: return ActionResult(
                    false,
                    "No profile named $profileName is defined on this phone."
                )
        }
        val created = try {
            if (request.kind == "template") {
                createTemplateDeployment(
                    request.templateId, request.name.trim()
                )
            } else {
                val name = request.name.trim().ifEmpty {
                    request.gitUrl.trim()
                        .substringAfterLast("/").removeSuffix(".git")
                }
                createGitDeployment(
                    request.gitUrl.trim(),
                    name,
                    request.command.trim()
                        .ifEmpty { "python3 -m http.server 8080" },
                    request.port,
                    profileValues
                )
            }
        } catch (e: Exception) {
            // The engine's own words: a bad repo URL, an
            // unknown template and a failed clone all refuse
            // in the engine's phrasing, and the page shows
            // exactly that.
            return ActionResult(false, e.message ?: "the create failed")
        }
        if (profileName.isNotEmpty()) {
            try {
                defineAndActivateProfile(created.id, profileName, profileValues)
            } catch (e: Exception) {
                return ActionResult(
                    false,
                    "Created ${created.name}, but the profile $profileName " +
                        "could not be applied: ${e.message ?: "unknown error"}"
                )
            }
        }
        return try {
            startDeployment(created)
            val note = try {
                runtimeNote(created)
            } catch (e: Exception) {
                ""
            }
            ActionResult(
                true,
                "Created and started ${created.name}." +
                    if (note.isNotEmpty()) " $note" else ""
            )
        } catch (e: Exception) {
            ActionResult(
                false,
                "Created ${created.name}, but it did not start: " +
                    (e.message ?: "unknown error")
            )
        }
    }

    override fun installAddon(url: String, sha256: String): ActionResult {
        val cleanUrl = url.trim()
        val cleanPin = sha256.trim()
        if (cleanUrl.isEmpty()) return ActionResult(false, "The package URL is empty.")
        if (!com.novainc.agt.installs.AddonCandidates.isSha256Pin(cleanPin)) {
            return ActionResult(
                false, "The pin must be the package's sha256, 64 hex characters."
            )
        }
        return try {
            val installed = installAddonPath(cleanUrl, cleanPin)
            ActionResult(
                true,
                "Installed ${installed.manifest.name} ${installed.manifest.version}."
            )
        } catch (e: Exception) {
            ActionResult(
                false, "Install failed: ${e.message ?: "unknown error"}"
            )
        }
    }

    override fun removeAddon(addonId: String): ActionResult {
        return try {
            if (removeAddonPath(addonId)) {
                ActionResult(true, "Removed $addonId.")
            } else {
                ActionResult(false, "No such add on: $addonId.")
            }
        } catch (e: Exception) {
            ActionResult(false, "Remove failed: ${e.message ?: "unknown error"}")
        }
    }

    override fun runMacro(name: String): MacroRunView = runMacroPath(name)

    override fun startUpdateAll(): Boolean {
        if (!updateRunning.compareAndSet(false, true)) return false
        val started = nowMs()
        val thread = Thread({
            try {
                val report = updateWalk()
                recordUpdateRun(started, nowMs(), report)
            } catch (e: Throwable) {
                recordUpdateRun(
                    started, nowMs(),
                    UpdateAllReport(
                        listOf(
                            UpdateItemResult(
                                "walk", "update all", UpdateAll.FAILED,
                                reason = e.message ?: "the walk failed"
                            )
                        )
                    )
                )
            } finally {
                updateRunning.set(false)
            }
        }, "agt-dashboard-update-all")
        thread.isDaemon = true
        thread.start()
        return true
    }

    override fun updateAllRunning(): Boolean = updateRunning.get()
}

// ---- storage ----

/**
 * The Storage section's reader: the shared downloads root
 * and the deployment and agent roots, the same roots the
 * spec files source honestly covers, read read only. The
 * walk is bounded in depth and count, containment is
 * checked against the root's canonical path exactly as
 * the spec source checks it, and folder sizes read 0,
 * exactly as that source reports them.
 */
class DashboardStorageReader(
    // Named apart from the roots() function on purpose: a
    // constructor property called roots makes the call inside
    // roots() resolve to the function itself, and the Storage
    // section recursed until the stack overflowed and killed
    // the app. The provider name keeps the two apart.
    private val rootsProvider: () -> List<StorageRoot>,
    private val dirFor: (String) -> File?
) {
    fun roots(): List<StorageRoot> =
        try {
            rootsProvider()
        } catch (e: Exception) {
            emptyList()
        }

    /** The directory behind one root key, or null. The
     * Databases scan walks through here so both sections
     * agree on what a root key names. */
    fun dirForKey(rootKey: String): File? =
        try {
            dirFor(rootKey)
        } catch (e: Exception) {
            null
        }

    /** One file under one root, containment checked against
     * the root's canonical path: a relative path that
     * climbs out of its root answers null. The Databases
     * reader opens files through here and nowhere else. */
    fun fileFor(rootKey: String, relativePath: String): File? {
        val dir = dirForKey(rootKey) ?: return null
        if (!dir.isDirectory) return null
        return try {
            val base = dir.canonicalFile
            val target = File(dir, relativePath).canonicalFile
            if (target.path == base.path ||
                target.path.startsWith(base.path + File.separator)
            ) {
                target
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    fun entries(rootKey: String): List<StorageEntry> {
        val dir = try {
            dirFor(rootKey)
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        if (!dir.isDirectory) return emptyList()
        val base = dir.canonicalFile
        val out = mutableListOf<StorageEntry>()
        try {
            dir.walkTopDown().maxDepth(MAX_DEPTH).forEach { file ->
                if (file == dir) return@forEach
                if (out.size >= MAX_ENTRIES) return@forEach
                val canonical = file.canonicalFile
                if (!canonical.path.startsWith(base.path + File.separator)) {
                    return@forEach
                }
                val rel = canonical.path
                    .removePrefix(base.path + File.separator)
                val isDir = file.isDirectory
                out += StorageEntry(
                    name = file.name,
                    path = rel,
                    isDir = isDir,
                    sizeBytes = if (isDir) 0L else file.length(),
                    modifiedMs = file.lastModified()
                )
            }
        } catch (e: Exception) {
            // A root that fails mid walk answers what was
            // read, never an error dressed as a listing.
        }
        return out.sortedWith(
            compareByDescending<StorageEntry> { it.isDir }.thenBy { it.path }
        )
    }

    companion object {
        const val MAX_DEPTH = 3
        const val MAX_ENTRIES = 300
    }
}
