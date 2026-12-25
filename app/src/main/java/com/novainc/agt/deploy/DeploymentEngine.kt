package com.novainc.agt.deploy

import android.content.Context
import com.novainc.agt.core.AgentQuotas
import com.novainc.agt.core.AgtStore
import com.novainc.agt.core.Deployment
import com.novainc.agt.installs.InstallProgress
import com.novainc.agt.installs.InstallProgressSink
import com.novainc.agt.linux.ProcessSupervisor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Deployments: create from a template, a git URL, or an uploaded bundle;
 * snapshot and restore; delete. A deployment is a directory under the
 * app-private store plus a record; the supervisor runs it.
 */
class DeploymentEngine(
    private val context: Context,
    private val store: AgtStore,
    private val supervisor: ProcessSupervisor,
    /** Installation progress (deploy platform, item 20): the
     * sink the git deploy paths report their stages into, or
     * null when no progress store is wired. Observational
     * only: deploys behave identically either way. */
    private val progress: InstallProgressSink? = null
) {
    fun createFromTemplate(
        template: Template, name: String,
        command: String = template.command,
        port: Int = template.port,
        env: Map<String, String> = template.env,
        owner: String = "",
        secrets: List<String> = emptyList()
    ): Deployment {
        val id = UUID.randomUUID().toString()
        val dir = store.deploymentDir(id)
        val guestWorkdir = "/root/deployments/$id"
        for ((fileName, content) in template.files) {
            val f = File(dir, fileName)
            f.parentFile?.mkdirs()
            f.writeText(content)
        }
        val list = store.loadDeployments()
        val deployment = Deployment(
            id = id,
            name = name,
            kind = template.id,
            source = "template:${template.id}",
            command = command,
            workdir = guestWorkdir,
            env = env,
            port = port,
            slug = uniqueSlug(name, id, list.map { effectiveSlug(it) }.toSet()),
            owner = owner,
            secrets = secrets,
            desiredRunning = false
        )
        list.add(deployment)
        store.saveDeployments(list)
        return deployment
    }

    /** Give every stored deployment a unique slug. Rows written by
     * older builds have none and fall back to the name-derived slug,
     * which two same-named deployments share. Idempotent: a row
     * that already holds a slug keeps it. Called at service start,
     * before the first sync publishes the deployments. */
    fun backfillSlugs() {
        val list = store.loadDeployments()
        if (list.none { storedSlug(it).isBlank() }) return
        val taken = list.map { storedSlug(it) }.filter { it.isNotBlank() }.toMutableSet()
        var changed = false
        val updated = list.map { d ->
            if (storedSlug(d).isNotBlank()) {
                d
            } else {
                val s = uniqueSlug(d.name, d.id, taken)
                taken += s
                changed = true
                d.copy(slug = s)
            }
        }
        if (changed) store.saveDeployments(updated)
    }

    /**
     * Download one archive URL into [tmp], counting the bytes as
     * they land against the download cap (P0.9). Shared by the
     * git create path and the trigger redeploy path, so both
     * fetch under exactly the same discipline.
     */
    private fun downloadArchive(archiveUrl: String, tmp: File, pid: String = "") {
        val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val req = Request.Builder().url(archiveUrl).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Git download HTTP ${resp.code}")
            // The byte denominator, when the response names
            // one (item 20's percent rule): a response with no
            // content length reports -1, and the progress
            // record then carries bytes with no percent.
            val length = resp.body?.contentLength() ?: -1L
            resp.body?.byteStream()?.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (AgentQuotas.exceedsDownload(total)) {
                            throw IllegalStateException(
                                "git download exceeds the size limit"
                            )
                        }
                        out.write(buffer, 0, n)
                        if (pid.isNotEmpty()) {
                            progress?.stageBytes(pid, "download", total, length)
                        }
                    }
                }
            } ?: throw IllegalStateException("Empty git download")
        }
    }

    /**
     * Create from a git URL. The repo is fetched as an archive
     * from its host (GitHub codeload, or the GitLab project
     * archive) and extracted into the deployment directory. The
     * guest workdir mirrors the same relative path under /root.
     * A git deployment may opt into auto deployment at creation:
     * the watcher then tracks [branch] (the branch named in the
     * URL when none is given) on its own poll interval.
     */
    suspend fun createFromGit(
        url: String, name: String, command: String, port: Int,
        env: Map<String, String> = emptyMap(),
        autoRestart: Boolean = true,
        batteryGuard: Boolean = false,
        owner: String = "",
        secrets: List<String> = emptyList(),
        branch: String = "",
        autoDeploy: Boolean = false,
        gitPollSeconds: Int = DEFAULT_GIT_POLL_SECONDS
    ): Deployment =
        withContext(Dispatchers.IO) {
            val parsed = GitRemote.parse(url)
                ?: throw IllegalArgumentException("Not a GitHub or GitLab repo URL: $url")
            val ref = if (branch.isBlank()) parsed
                else parsed.copy(branch = branch.trim())
            val id = UUID.randomUUID().toString()
            val dir = store.deploymentDir(id)
            // Progress (item 20): the record opens under this
            // path's declared stages, and the stage variable
            // tracks where the create stands so a failure is
            // recorded at its stage. Cleanup and propagation
            // below are exactly as they always were.
            val pid = progress?.begin(
                InstallProgress.KIND_GIT_DEPLOY, id, name,
                InstallProgress.GIT_CREATE_STAGES, owner
            ) ?: ""
            var stage = "download"
            val tmp = File.createTempFile("git-", ".tar.gz", context.cacheDir)
            try {
                progress?.stageStart(pid, "download")
                downloadArchive(ref.archiveUrl(), tmp, pid)
                progress?.stageDone(pid, "download")
                stage = "extract"
                progress?.stageStart(pid, "extract")
                extractTarball(tmp, dir, AgentQuotas.maxDownloadBytes)
                progress?.stageDone(pid, "extract")
            } catch (e: Exception) {
                progress?.fail(pid, stage, e.message ?: "git deploy failed")
                // Abort and clean up: no partial deployment
                // directory and no partial download survive a
                // refused or failed create.
                tmp.delete()
                dir.deleteRecursively()
                throw e
            }
            tmp.delete()
            stage = "record"
            progress?.stageStart(pid, "record")
            val deployment = try {
                val list = store.loadDeployments()
                val created = Deployment(
                    id = id,
                    name = name,
                    kind = "git",
                    source = url,
                    command = command,
                    workdir = "/root/deployments/$id",
                    env = env,
                    port = port,
                    autoRestart = autoRestart,
                    batteryGuard = batteryGuard,
                    slug = uniqueSlug(name, id, list.map { effectiveSlug(it) }.toSet()),
                    owner = owner,
                    secrets = secrets,
                    gitBranch = ref.branch,
                    autoDeploy = autoDeploy,
                    gitPollSeconds = gitPollSeconds.coerceAtLeast(MIN_GIT_POLL_SECONDS),
                    desiredRunning = false
                )
                list.add(created)
                store.saveDeployments(list)
                created
            } catch (e: Exception) {
                progress?.fail(pid, stage, e.message ?: "git deploy failed")
                throw e
            }
            progress?.stageDone(pid, "record")
            progress?.finish(pid)
            deployment
        }

    /**
     * Redeploy an existing git deployment onto the current head
     * of its tracked branch: the trigger landing every trigger
     * road ends at. The new archive is downloaded and extracted
     * into a staging directory beside the live one first, so a
     * failed download or a refused archive leaves the running
     * deployment exactly as it was. Only once the new tree is
     * whole does the swap happen: the process stops, the staging
     * tree takes the live directory's place, the old tree is
     * dropped, and the process starts again when [startAfter]
     * (the caller passes the deployment's prior run state, so a
     * trigger updates a stopped deployment's files without
     * resurrecting it). A swap that fails midway puts the old
     * tree back and restarts it before the failure propagates.
     * Returns the fresh stored record.
     */
    suspend fun redeployGit(deployment: Deployment, startAfter: Boolean): Deployment =
        withContext(Dispatchers.IO) {
            // Validate before any path is built from the id
            // (P0.8), exactly as delete does.
            AgtStore.requireSafeId(deployment.id)
            require(deployment.kind == "git") { "not a git deployment: ${deployment.id}" }
            val ref = GitRemote.parse(deployment.source)
                ?.copy(branch = storedGitBranch(deployment))
                ?: throw IllegalArgumentException(
                    "Not a GitHub or GitLab repo URL: ${deployment.source}"
                )
            val dir = store.deploymentDir(deployment.id)
            val parent = dir.parentFile
                ?: throw IllegalStateException("deployment directory has no parent")
            val staging = File(parent, "${deployment.id}.staging")
            val backup = File(parent, "${deployment.id}.old")
            staging.deleteRecursively()
            backup.deleteRecursively()
            // Progress (item 20): a redeploy is the same
            // install family as the create, under its own
            // declared stages (download, extract, swap). The
            // trigger source is the caller's to record on the
            // deployment row, as before; the progress record's
            // source stays empty because this path is not told
            // which trigger drove it.
            val pid = progress?.begin(
                InstallProgress.KIND_GIT_DEPLOY, deployment.id, deployment.name,
                InstallProgress.GIT_REDEPLOY_STAGES, ""
            ) ?: ""
            var stage = "download"
            val tmp = File.createTempFile("git-", ".tar.gz", context.cacheDir)
            try {
                progress?.stageStart(pid, "download")
                downloadArchive(ref.archiveUrl(), tmp, pid)
                progress?.stageDone(pid, "download")
                stage = "extract"
                progress?.stageStart(pid, "extract")
                extractTarball(tmp, staging, AgentQuotas.maxDownloadBytes)
                progress?.stageDone(pid, "extract")
            } catch (e: Exception) {
                progress?.fail(pid, stage, e.message ?: "git redeploy failed")
                tmp.delete()
                staging.deleteRecursively()
                throw e
            }
            tmp.delete()
            stage = "swap"
            progress?.stageStart(pid, "swap")
            supervisor.stopForRedeploy(deployment.id)
            try {
                if (dir.exists() && !dir.renameTo(backup)) {
                    throw IllegalStateException("could not set the old tree aside")
                }
                if (!staging.renameTo(dir)) {
                    // Rename refused (crossing filesystems cannot
                    // happen for siblings, but a partial copy is
                    // still better than no tree): copy, then drop.
                    staging.copyRecursively(dir, overwrite = true)
                    staging.deleteRecursively()
                }
            } catch (e: Exception) {
                // Put the old tree back and bring it back up
                // before the failure reaches the caller. The live
                // directory is only replaced when the old tree
                // was actually set aside: when setting it aside
                // is what failed, the live tree is still whole
                // and is left exactly as it stands.
                if (backup.exists()) {
                    dir.deleteRecursively()
                    backup.renameTo(dir)
                }
                if (startAfter) {
                    supervisor.startIfDesired(deployment.id)
                }
                progress?.fail(pid, stage, e.message ?: "git redeploy failed")
                throw e
            }
            val fresh = try {
                backup.deleteRecursively()
                val loaded = store.loadDeployments()
                    .firstOrNull { it.id == deployment.id } ?: deployment
                if (startAfter) supervisor.startIfDesired(loaded.id)
                loaded
            } catch (e: Exception) {
                progress?.fail(pid, stage, e.message ?: "git redeploy failed")
                throw e
            }
            progress?.stageDone(pid, "swap")
            progress?.finish(pid)
            fresh
        }

    /**
     * Mint (or regenerate) the deploy hook token for one live
     * deployment. The raw token is returned once, to this caller
     * alone; the record keeps only its hash. Regenerating is
     * also the revoke: the previous token stops verifying the
     * moment the new hash lands. Returns null when no live
     * deployment has this id.
     */
    fun mintHookToken(deploymentId: String): String? {
        AgtStore.requireSafeId(deploymentId)
        val list = store.loadDeployments()
        val target = list.firstOrNull { it.id == deploymentId }
        if (target == null || target.deletedAt != null) return null
        val token = HookTokens.generate()
        val updated = target.copy(hookTokenHash = HookTokens.hash(token))
        store.saveDeployments(
            list.map { if (it.id == deploymentId) updated else it }
        )
        return token
    }

    /** Revoke a deployment's hook token outright: the stored
     * hash is cleared and every outstanding token stops
     * verifying. Returns false when no live deployment has
     * this id. */
    fun revokeHookToken(deploymentId: String): Boolean {
        AgtStore.requireSafeId(deploymentId)
        val list = store.loadDeployments()
        val target = list.firstOrNull { it.id == deploymentId }
        if (target == null || target.deletedAt != null) return false
        val updated = target.copy(hookTokenHash = "")
        store.saveDeployments(
            list.map { if (it.id == deploymentId) updated else it }
        )
        return true
    }

    /**
     * Define (or redefine, or clear) one environment profile's
     * values on a live deployment (item 8). Returns the fresh
     * stored record, or null when no live deployment has this
     * id. Throws IllegalArgumentException on an invalid profile
     * name. Redefining the ACTIVE profile of a running
     * deployment re-applies the environment at once, through
     * [reapplyIfRunning], when the effective environment
     * actually changed: the record never claims values the
     * running process is not running with.
     */
    fun setProfile(
        deploymentId: String, name: String,
        values: Map<String, String>
    ): Deployment? {
        AgtStore.requireSafeId(deploymentId)
        val list = store.loadDeployments()
        val target = list.firstOrNull { it.id == deploymentId }
        if (target == null || target.deletedAt != null) return null
        val updated = EnvProfiles.define(target, name, values)
        store.saveDeployments(
            list.map { if (it.id == deploymentId) updated else it }
        )
        if (EnvProfiles.storedActiveProfile(updated) == name) {
            reapplyIfRunning(target, updated)
        }
        return updated
    }

    /**
     * Switch a live deployment's active environment profile
     * (item 8). The switch is recorded on the record (active
     * profile, time, source) and noted in the deployment's log
     * by profile name and source only, never a value. A running
     * deployment restarts onto the new profile's values when
     * the effective environment changed; a stopped deployment
     * just records the switch and picks the values up on its
     * next start. Returns the fresh stored record, or null when
     * no live deployment has this id. Throws
     * IllegalArgumentException on an unknown or invalid profile
     * name: the refusal happens before anything is saved, so a
     * refused switch changes nothing.
     */
    fun switchProfile(
        deploymentId: String, name: String, source: String,
        now: Long = System.currentTimeMillis()
    ): Deployment? {
        AgtStore.requireSafeId(deploymentId)
        val list = store.loadDeployments()
        val target = list.firstOrNull { it.id == deploymentId }
        if (target == null || target.deletedAt != null) return null
        val updated = EnvProfiles.switch(target, name, now, source)
        store.saveDeployments(
            list.map { if (it.id == deploymentId) updated else it }
        )
        supervisor.noteLog(deploymentId, EnvProfiles.switchNote(updated))
        reapplyIfRunning(target, updated)
        return updated
    }

    /** Re-apply the environment after a profile change: restart
     * a running deployment onto its new effective environment.
     * A stopped deployment, or a change that leaves the
     * effective environment identical, is left exactly as it
     * stands. The supervisor's start re-derives the environment
     * from the fresh record through EnvProfiles.effectiveEnv and
     * merges the owner's vault secrets over it, as always. */
    private fun reapplyIfRunning(before: Deployment, after: Deployment) {
        if (EnvProfiles.shouldRestart(
                supervisor.isRunning(after.id), before, after
            )
        ) {
            supervisor.start(after)
        }
    }

    /** Create from a bundle file (tar.gz) the user picked. */
    suspend fun createFromBundle(
        bundle: File, name: String, command: String, port: Int,
        env: Map<String, String> = emptyMap(),
        autoRestart: Boolean = true,
        batteryGuard: Boolean = false
    ): Deployment =
        withContext(Dispatchers.IO) {
            // Bundle size cap (P0.9): refuse before any directory
            // is built or any byte is extracted.
            if (AgentQuotas.exceedsDownload(bundle.length())) {
                throw IllegalStateException("bundle exceeds the size limit")
            }
            val id = UUID.randomUUID().toString()
            val dir = store.deploymentDir(id)
            try {
                extractTarball(bundle, dir, AgentQuotas.maxDownloadBytes)
            } catch (e: Exception) {
                dir.deleteRecursively()
                throw e
            }
            val list = store.loadDeployments()
            val deployment = Deployment(
                id = id,
                name = name,
                kind = "bundle",
                source = bundle.name,
                command = command,
                workdir = "/root/deployments/$id",
                env = env,
                port = port,
                autoRestart = autoRestart,
                batteryGuard = batteryGuard,
                slug = uniqueSlug(name, id, list.map { effectiveSlug(it) }.toSet()),
                desiredRunning = false
            )
            list.add(deployment)
            store.saveDeployments(list)
            deployment
        }

    fun delete(deploymentId: String) {
        // Validate before any path is built from the id (P0.8): a
        // crafted id must never reach deleteRecursively.
        AgtStore.requireSafeId(deploymentId)
        supervisor.stop(deploymentId)
        val list = store.loadDeployments()
        list.removeAll { it.id == deploymentId }
        store.saveDeployments(list)
        // Instance groups (item 12): a hard-deleted deployment
        // leaves every group it served in, so no group record
        // carries a dead id forever. (A SOFT delete does not do
        // this: the balancer's target read already treats a
        // soft-deleted deployment as absent, and restoring it
        // restores its membership with it.)
        val groups = store.loadGroups()
        if (groups.any { InstanceGroups.isInstance(it, deploymentId) }) {
            val now = System.currentTimeMillis()
            store.saveGroups(groups.map {
                InstanceGroups.withoutInstance(it, deploymentId, now, "deployment removed")
            })
        }
        store.deploymentDir(deploymentId).deleteRecursively()
        store.logFileFor(deploymentId).delete()
    }

    /**
     * Grammar generation 2 soft delete: stop the deployment and
     * mark it deleted with a restore window. The record and its
     * directory stay exactly where they are; every list, sync and
     * restore path treats a marked deployment as absent. The hard
     * [delete] runs only on purge or window expiry. Returns false
     * when no live deployment has this id.
     */
    fun softDelete(deploymentId: String, windowDays: Int): Boolean {
        AgtStore.requireSafeId(deploymentId)
        val list = store.loadDeployments()
        val target = list.firstOrNull { it.id == deploymentId }
        if (target == null || target.deletedAt != null) return false
        supervisor.stop(deploymentId)
        val updated = target.copy(
            deletedAt = System.currentTimeMillis(),
            deletedWindowDays = windowDays.coerceIn(1, 30),
            status = "stopped",
            desiredRunning = false
        )
        store.saveDeployments(
            list.map { if (it.id == deploymentId) updated else it }
        )
        return true
    }

    /** Undo a soft delete. The deployment comes back stopped;
     * starting it is a separate, explicit act. Returns false when
     * no soft-deleted deployment has this id. */
    fun restoreDeleted(deploymentId: String): Boolean {
        AgtStore.requireSafeId(deploymentId)
        val list = store.loadDeployments()
        val target = list.firstOrNull { it.id == deploymentId }
        if (target == null || target.deletedAt == null) return false
        val updated = target.copy(
            deletedAt = null, deletedWindowDays = null,
            status = "stopped", desiredRunning = false
        )
        store.saveDeployments(
            list.map { if (it.id == deploymentId) updated else it }
        )
        return true
    }

    /** Hard-delete every soft-deleted deployment whose restore
     * window has expired. Returns how many were purged. Called
     * from the service's periodic work, never from a render. */
    fun purgeExpired(now: Long = System.currentTimeMillis()): Int {
        val expired = store.loadDeployments().filter { d ->
            val at = d.deletedAt ?: return@filter false
            val windowDays = (d.deletedWindowDays ?: DEFAULT_DELETE_WINDOW_DAYS)
                .coerceIn(1, 30)
            now - at > windowDays * DAY_MS
        }
        for (d in expired) delete(d.id)
        return expired.size
    }

    /** Snapshot a deployment directory into a dated tar.gz. Returns the file. */
    fun snapshot(deployment: Deployment): File {
        val dir = store.deploymentDir(deployment.id)
        val prefix = deployment.name.replace(Regex("[^A-Za-z0-9_-]"), "-")
        val out = File(
            store.snapshotsDir(),
            "$prefix-${System.currentTimeMillis()}.tar.gz"
        )
        GzipCompressorOutputStream(FileOutputStream(out)).use { gz ->
            TarArchiveOutputStream(gz).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                dir.walkTopDown().forEach { file ->
                    if (file == dir) return@forEach
                    // Never follow a symlink out of the deployment
                    // directory (P0.8): a link planted inside the
                    // tree is skipped, not read through.
                    if (java.nio.file.Files.isSymbolicLink(file.toPath())) {
                        return@forEach
                    }
                    val rel = dir.toPath().relativize(file.toPath()).toString()
                    val entry = org.apache.commons.compress.archivers.tar.TarArchiveEntry(file, rel)
                    tar.putArchiveEntry(entry)
                    if (file.isFile) FileInputStream(file).use { it.copyTo(tar) }
                    tar.closeArchiveEntry()
                }
            }
        }
        // Snapshot quota (P0.9): keep only the newest snapshots for
        // this deployment, prune the oldest beyond the cap.
        val mine = store.snapshotsDir().listFiles()
            ?.filter { it.name.startsWith("$prefix-") } ?: emptyList()
        for (excess in AgentQuotas.excessSnapshots(mine)) {
            excess.delete()
        }
        return out
    }

    fun listSnapshots(): List<File> =
        store.snapshotsDir().listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()

    companion object {
        /** Soft delete's default restore window, in days. */
        const val DEFAULT_DELETE_WINDOW_DAYS = 7
        private const val DAY_MS = 24L * 60 * 60 * 1000

        /** The slug actually stored on a row, tolerating rows the
         * JSON loader hydrated without one: Gson does not apply
         * Kotlin default values, so a field added in v1.6.6 reads
         * back null, not "", in files written by older builds.
         * Every slug read goes through here. */
        fun storedSlug(d: Deployment): String {
            val raw: String? = d.slug
            return if (raw.isNullOrBlank()) "" else raw
        }

        /** The owning agent stored on a row, with the same Gson
         * tolerance as storedSlug: rows written before the
         * per-agent Vault existed read back null, which means
         * owner-created on the phone, not any agent. */
        fun storedOwner(d: Deployment): String {
            val raw: String? = d.owner
            return if (raw.isNullOrBlank()) "" else raw
        }

        /** The secret NAMES stored on a row, with the same Gson
         * tolerance: a pre-vault row reads back null, which means
         * the deployment declares no secrets. */
        fun storedSecrets(d: Deployment): List<String> {
            val raw: List<String>? = d.secrets
            if (raw == null) return emptyList()
            return raw.filter { it.isNotBlank() }
        }

        /** The subdomain slug a deployment answers to: its stored
         * slug, or the name-derived slug for rows written before
         * slugs were stored. */
        fun effectiveSlug(d: Deployment): String =
            storedSlug(d).ifBlank { com.novainc.agt.ui.slugify(d.name) }.ifBlank { "deployment" }

        /** A slug no other deployment holds. The first deployment
         * of a name keeps the clean slug; a later one gets the same
         * base plus a unique code from its own id, so two servers
         * can never share one address (the field bug the owner
         * caught: four deployments named pic all answering to
         * pic-agt.novamail.store). */
        fun uniqueSlug(name: String, id: String, taken: Set<String>): String {
            val base = com.novainc.agt.ui.slugify(name).ifBlank { "deployment" }
            // Node dashboard labels are reserved. A deployment
            // slug in the node shape would fight a family node
            // for its own address, so it reads as taken here.
            val reserved = Regex("^(n[0-9a-f]{12,60}|agt-[0-9a-f]{12,60})$").matches(base)
            if (!reserved && base !in taken) return base
            val short = "$base-${id.take(4)}"
            if (short !in taken) return short
            return "$base-${id.take(8)}"
        }

        /** The fastest any deployment may poll its upstream, and
         * the default interval for one that names none: a quarter
         * hour between head checks per deployment, so the watcher
         * never hammers a remote. */
        const val MIN_GIT_POLL_SECONDS = 300
        const val DEFAULT_GIT_POLL_SECONDS = 900

        /** The git branch stored on a row, with the same Gson
         * tolerance as storedSlug: a row written before triggers
         * existed reads back null, which falls back to the branch
         * named in the source URL and then to the host default. */
        fun storedGitBranch(d: Deployment): String {
            val raw: String? = d.gitBranch
            if (!raw.isNullOrBlank()) return raw
            return GitRemote.parse(d.source)?.branch ?: GitRemote.DEFAULT_BRANCH
        }

        /** Whether the git auto deploy watcher covers this row:
         * a pre-trigger row reads back null, which means off. */
        fun storedAutoDeploy(d: Deployment): Boolean = d.autoDeploy == true

        /** The upstream head last recorded for this row: empty
         * until the watcher's first sighting sets the baseline. */
        fun storedGitHead(d: Deployment): String {
            val raw: String? = d.gitHead
            return if (raw.isNullOrBlank()) "" else raw
        }

        /** When the watcher last checked this row's upstream,
         * epoch millis; 0 when it never has. */
        fun storedLastGitCheckAt(d: Deployment): Long = d.lastGitCheckAt ?: 0L

        /** This row's poll interval in seconds, clamped to the
         * floor so no stored value can make the watcher poll a
         * remote faster than the floor allows. */
        fun storedGitPollSeconds(d: Deployment): Int {
            val raw: Int? = d.gitPollSeconds
            return (raw ?: DEFAULT_GIT_POLL_SECONDS)
                .coerceAtLeast(MIN_GIT_POLL_SECONDS)
        }

        /** The deploy hook token hash stored on a row: empty
         * when no hook is armed for the deployment. */
        fun storedHookTokenHash(d: Deployment): String {
            val raw: String? = d.hookTokenHash
            return if (raw.isNullOrBlank()) "" else raw
        }

        /** The last recorded trigger source on a row, empty when
         * no trigger has ever redeployed it. */
        fun storedLastTriggerSource(d: Deployment): String {
            val raw: String? = d.lastTriggerSource
            return if (raw.isNullOrBlank()) "" else raw
        }

        /** When the last recorded trigger landed, epoch millis;
         * 0 when none has. */
        fun storedLastTriggerAt(d: Deployment): Long = d.lastTriggerAt ?: 0L

        /**
         * Turn a repo URL into its archive tarball URL. GitHub
         * repos resolve to codeload, GitLab repos to the project
         * archive path; both accept the plain repo URL and the
         * branch form. A URL on any other host is refused.
         */
        fun gitTarballUrl(url: String): String {
            val ref = GitRemote.parse(url)
            require(ref != null) { "Not a GitHub or GitLab repo URL: $url" }
            return ref.archiveUrl()
        }

        fun extractTarball(tarball: File, dest: File, maxBytes: Long = Long.MAX_VALUE) {
            dest.mkdirs()
            GzipCompressorInputStream(BufferedInputStream(FileInputStream(tarball))).use { gz ->
                TarArchiveInputStream(gz).use { tar ->
                    var entry = tar.nextEntry
                    var stripPrefix: String? = null
                    var written = 0L
                    while (entry != null) {
                        // Link entries are refused outright
                        // (P0.8): a symlink or hardlink in a bundle
                        // could point outside the deployment
                        // directory and later writes would follow
                        // it. Regular files and directories only.
                        if (entry.isSymbolicLink || entry.isLink) {
                            throw IllegalStateException(
                                "link entry not allowed in bundle: ${entry.name}"
                            )
                        }
                        if (stripPrefix == null && entry.name.contains("/")) {
                            stripPrefix = entry.name.substringBefore("/") + "/"
                        }
                        val rel = if (stripPrefix != null && entry.name.startsWith(stripPrefix)) {
                            entry.name.removePrefix(stripPrefix)
                        } else {
                            entry.name
                        }
                        if (rel.isNotEmpty()) {
                            val target = File(dest, rel)
                            val canonical = target.canonicalFile
                            if (!canonical.path.startsWith(dest.canonicalPath)) {
                                throw IllegalStateException("Unsafe tar entry: ${entry.name}")
                            }
                            if (entry.isDirectory) {
                                canonical.mkdirs()
                            } else {
                                canonical.parentFile?.mkdirs()
                                FileOutputStream(canonical).use { out ->
                                    // Count extracted bytes against
                                    // the cap as they are written
                                    // (P0.9): a small archive that
                                    // expands hugely is still
                                    // refused.
                                    val buffer = ByteArray(8192)
                                    while (true) {
                                        val n = tar.read(buffer)
                                        if (n < 0) break
                                        written += n
                                        if (written > maxBytes) {
                                            throw IllegalStateException(
                                                "extracted content exceeds the size limit"
                                            )
                                        }
                                        out.write(buffer, 0, n)
                                    }
                                }
                                if (entry.mode and 0x49 != 0) canonical.setExecutable(true, false)
                            }
                        }
                        entry = tar.nextEntry
                    }
                }
            }
        }
    }
}
