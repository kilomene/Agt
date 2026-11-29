package com.novainc.agt.core

import android.content.Context
import com.google.gson.JsonParser
import com.novainc.agt.agent.AgentTrust
import com.novainc.agt.features.DataEnv
import com.novainc.agt.features.ExitInfoStore
import com.novainc.agt.features.Query
import java.io.File

/**
 * The production [DataEnv]: generation 2 data sources read from
 * the app's own state, nothing else. Every method is a plain read
 * of local stores and files; rows are built fresh on each call and
 * callers run them on a background dispatcher. Soft-deleted
 * deployments are excluded unless the query asks for them.
 *
 * File roots are confined: a root names a deployment directory,
 * an agent workspace or the shared downloads directory, and every
 * file read re-checks the canonical path stays inside its root
 * (the remediation P0.8 rule, applied at use time).
 */
class AppDataEnv(
    private val context: Context,
    private val runtime: AgtRuntime
) : DataEnv {

    private val store: AgtStore get() = runtime.store

    override fun rows(query: Query): List<Map<String, Any?>> = when (query.source) {
        "deployments" -> deploymentRows(query)
        "deploymentLogs" -> logRows()
        "agents" -> agentRows(query)
        "addons" -> addonRows()
        "templates" -> templateRows()
        "jobs" -> jobRows()
        "exitRecords" -> exitRows()
        "hostTelemetry" -> listOf(hostRow())
        "actionLog" -> actionLogRows()
        "files" -> fileRows(query.root, imagesOnly = false)
        "screenshots" -> fileRows(query.root, imagesOnly = true)
        else -> emptyList()
    }

    override fun row(source: String, id: String): Map<String, Any?>? {
        val probe = Query(source = source, root = rootFor(source))
        return rows(probe).firstOrNull { it["id"]?.toString() == id }
    }

    /** Binding lookups carry no root; the file-shaped sources are
     * not addressable by a plain binding, so they answer null. */
    private fun rootFor(source: String): String? = null

    // ---- row sources ----

    private fun deploymentRows(query: Query): List<Map<String, Any?>> {
        val processes = store.loadProcesses().associateBy { it.deploymentId }
        val now = System.currentTimeMillis()
        return store.loadDeployments()
            .filter { query.includeDeleted || it.deletedAt == null }
            .map { d ->
                val p = processes[d.id]
                val status = runtime.supervisor.displayStatus(d)
                val row = mutableMapOf<String, Any?>(
                    "id" to d.id,
                    "name" to d.name,
                    "kind" to d.kind,
                    "source" to d.source,
                    "status" to status,
                    "port" to d.port.toDouble(),
                    "slug" to d.slug,
                    "owner" to (d.owner ?: ""),
                    "autoRestart" to d.autoRestart,
                    "batteryGuard" to d.batteryGuard,
                    // The runtime word, derived from the start
                    // command exactly as the native UI derived it
                    // (ui/Theme.kt runtimeLabel).
                    "runtime" to when {
                        d.command.startsWith("node") -> "Node 18"
                        d.command.startsWith("python3") -> "Python 3"
                        else -> "Linux VM"
                    },
                    // Environment variable NAMES only. Values are
                    // secrets-adjacent and never enter the data
                    // layer; the native detail screen masked them
                    // for the same reason.
                    "envSummary" to if (d.env.isEmpty()) {
                        "None"
                    } else {
                        d.env.keys.joinToString(", ")
                    },
                    "createdAt" to d.createdAt.toDouble(),
                    "deleted" to (d.deletedAt != null),
                    "deletedAt" to d.deletedAt?.toDouble(),
                    "restarts" to (p?.restarts ?: 0).toDouble(),
                    "pid" to (p?.pid ?: 0L).toDouble(),
                    "uptimeMs" to if (p != null && status == "running") {
                        (now - p.startedAt).coerceAtLeast(0).toDouble()
                    } else {
                        0.0
                    }
                )
                if (query.join == "logs") {
                    val lines = logLinesFor(p)
                    row["logs.lastLine"] = lines.lastOrNull() ?: ""
                    row["logs.lines"] = lines.size.toDouble()
                }
                if (query.join == "screenshot") {
                    val shot = newestImage(store.deploymentDir(d.id))
                    row["screenshot.path"] = shot?.first ?: ""
                    row["screenshot.at"] = shot?.second ?: 0.0
                }
                row
            }
    }

    private fun logLinesFor(process: ProcessRecord?): List<String> {
        if (process == null) return emptyList()
        val file = if (process.logPath.isNotEmpty()) {
            File(process.logPath)
        } else {
            store.logFileFor(process.id)
        }
        if (!file.exists()) return emptyList()
        return try {
            file.readLines().takeLast(MAX_LOG_LINES_PER_PROCESS)
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun logRows(): List<Map<String, Any?>> {
        val out = mutableListOf<Map<String, Any?>>()
        val processes = store.loadProcesses()
            .sortedByDescending { it.startedAt }
        for (p in processes) {
            val lines = logLinesFor(p)
            val mtime = logFileFor(p)?.lastModified()?.toDouble() ?: 0.0
            lines.forEachIndexed { index, line ->
                out.add(
                    mapOf(
                        "id" to "${p.id}:$index",
                        "deploymentId" to p.deploymentId,
                        "processId" to p.id,
                        "text" to line,
                        "at" to mtime
                    )
                )
            }
            if (out.size >= MAX_LOG_ROWS) break
        }
        return out.take(MAX_LOG_ROWS)
    }

    private fun logFileFor(process: ProcessRecord): File? {
        val file = if (process.logPath.isNotEmpty()) {
            File(process.logPath)
        } else {
            store.logFileFor(process.id)
        }
        return if (file.exists()) file else null
    }

    private fun agentRows(query: Query): List<Map<String, Any?>> {
        val agents = AgentTrust.storedAgents(store.loadSettings())
        val jobs = if (query.join == "jobs") store.loadJobs() else emptyList()
        return agents.map { a ->
            val row = mutableMapOf<String, Any?>(
                "id" to a.agentId,
                "role" to a.role,
                "addedAt" to a.addedAt.toDouble()
            )
            if (query.join == "jobs") {
                val mine = jobs.filter { it.agent == a.agentId }
                row["jobs.count"] = mine.size.toDouble()
                row["jobs.lastStatus"] = mine.firstOrNull()?.status ?: ""
                row["jobs.lastKind"] = mine.firstOrNull()?.kind ?: ""
                row["jobs.lastAt"] = mine.firstOrNull()?.at?.toDouble() ?: 0.0
            }
            row
        }
    }

    /** Grammar generation 4: the compiled-in template catalogue
     * as rows, read from deploy/Templates.kt and nothing else. */
    private fun templateRows(): List<Map<String, Any?>> =
        com.novainc.agt.deploy.Templates.all.map { t ->
            mapOf<String, Any?>(
                "id" to t.id,
                "name" to t.name,
                "description" to t.description,
                "blurb" to t.blurb,
                "icon" to t.icon.name,
                "command" to t.command,
                "port" to t.port.toDouble(),
                "envDefaults" to t.env.mapValues { it.value as Any? },
                "fileNames" to t.files.keys.toList()
            )
        }

    private fun addonRows(): List<Map<String, Any?>> =
        runtime.addons.list().map { installed ->
            mapOf<String, Any?>(
                "id" to installed.manifest.id,
                "name" to installed.manifest.name,
                "version" to installed.manifest.version,
                "description" to installed.manifest.description,
                "installedAt" to installed.installedAt.toDouble(),
                "installedBy" to installed.installedBy
            )
        }

    private fun jobRows(): List<Map<String, Any?>> =
        store.loadJobs().map { j ->
            mapOf<String, Any?>(
                "id" to j.id,
                "kind" to j.kind,
                "status" to j.status,
                "summary" to j.summary,
                "at" to j.at.toDouble(),
                "agent" to j.agent
            )
        }

    private fun exitRows(): List<Map<String, Any?>> =
        ExitInfoStore(context.applicationContext.filesDir)
            .readRecords()
            .map { r ->
                mapOf<String, Any?>(
                    "id" to "${r.timestampMs}-${r.pid ?: 0}",
                    "at" to r.timestampMs.toDouble(),
                    "timestampMs" to r.timestampMs.toDouble(),
                    "reason" to r.reason.toDouble(),
                    "reasonName" to r.reasonName,
                    "description" to (r.description ?: ""),
                    "processName" to (r.processName ?: ""),
                    "importance" to r.importance.toDouble(),
                    "signal" to r.signal?.toDouble(),
                    "pid" to r.pid?.toDouble(),
                    "pssKb" to r.pssKb?.toDouble(),
                    "rssKb" to r.rssKb?.toDouble(),
                    "text" to "${r.reasonName} ${r.description ?: ""}".trim()
                )
            }

    private fun hostRow(): Map<String, Any?> {
        val deployments = store.loadDeployments().filter { it.deletedAt == null }
        val running = deployments.count {
            runtime.supervisor.displayStatus(it) == "running"
        }
        return mapOf(
            "id" to "host",
            "deviceId" to store.loadSettings().deviceId,
            "deploymentsTotal" to deployments.size.toDouble(),
            "deploymentsRunning" to running.toDouble(),
            "jobsTotal" to store.loadJobs().size.toDouble(),
            "addonsTotal" to runtime.addons.list().size.toDouble(),
            "specVersion" to (runtime.featureHost.current?.specVersion ?: 0L).toDouble(),
            "nowMs" to System.currentTimeMillis().toDouble()
        )
    }

    private fun actionLogRows(): List<Map<String, Any?>> {
        val lines = try {
            runtime.featureActionLog.readLines()
        } catch (e: Exception) {
            return emptyList()
        }
        return lines.mapIndexedNotNull { index, line ->
            val obj = try {
                JsonParser.parseString(line).asJsonObject
            } catch (e: Exception) {
                return@mapIndexedNotNull null
            }
            val row = mutableMapOf<String, Any?>(
                "id" to index.toString(),
                "text" to line
            )
            for ((key, value) in obj.entrySet()) {
                if (!value.isJsonPrimitive) continue
                val p = value.asJsonPrimitive
                row[key] = when {
                    p.isNumber -> p.asDouble
                    p.isBoolean -> p.asBoolean
                    p.isString -> p.asString
                    else -> null
                }
            }
            row
        }
    }

    // ---- file roots ----

    private fun rootDir(root: String?): File? {
        if (root == null) return null
        if (root == "downloads") {
            return File(context.applicationContext.filesDir, "agt/downloads")
        }
        val parts = root.split(":", limit = 2)
        if (parts.size != 2) return null
        return when (parts[0]) {
            "deployment" -> {
                val exists = store.loadDeployments().any { it.id == parts[1] }
                if (!exists) null else store.deploymentDir(parts[1])
            }
            "agent" -> AgentWorkspace(
                File(context.applicationContext.filesDir, "agt")
            ).rootFor(parts[1])
            else -> null
        }
    }

    private fun fileRows(root: String?, imagesOnly: Boolean): List<Map<String, Any?>> {
        val dir = rootDir(root) ?: return emptyList()
        if (!dir.exists()) return emptyList()
        val base = dir.canonicalFile
        val out = mutableListOf<Map<String, Any?>>()
        dir.walkTopDown().maxDepth(MAX_WALK_DEPTH).forEach { file ->
            if (file == dir) return@forEach
            val canonical = file.canonicalFile
            if (!canonical.path.startsWith(base.path + File.separator)) {
                return@forEach
            }
            val rel = canonical.path.removePrefix(base.path + File.separator)
            val isDir = file.isDirectory
            if (imagesOnly && (isDir || !isImage(file.name))) return@forEach
            out.add(
                mapOf(
                    "id" to rel,
                    "name" to file.name,
                    "path" to rel,
                    "size" to (if (isDir) 0L else file.length()).toDouble(),
                    "isDir" to isDir,
                    "modified" to file.lastModified().toDouble(),
                    "ext" to file.extension.lowercase()
                )
            )
            if (out.size >= MAX_FILE_ROWS) return out
        }
        return out
    }

    private fun newestImage(dir: File): Pair<String, Double>? {
        if (!dir.exists()) return null
        val base = dir.canonicalFile
        var best: File? = null
        dir.walkTopDown().maxDepth(MAX_WALK_DEPTH).forEach { file ->
            if (file.isFile && isImage(file.name)) {
                if (best == null || file.lastModified() > best!!.lastModified()) {
                    best = file
                }
            }
        }
        val found = best ?: return null
        val rel = found.canonicalFile.path
            .removePrefix(base.path + File.separator)
        return rel to found.lastModified().toDouble()
    }

    private fun confinedFile(root: String, path: String): File? {
        val dir = rootDir(root) ?: return null
        if (!dir.exists()) return null
        val base = dir.canonicalFile
        val target = File(base, path).canonicalFile
        if (target.path != base.path &&
            !target.path.startsWith(base.path + File.separator)
        ) {
            return null
        }
        return if (target.isFile) target else null
    }

    override fun fileText(root: String, path: String): String? {
        val file = confinedFile(root, path) ?: return null
        if (file.length() > MAX_TEXT_BYTES) return null
        return try {
            val text = file.readText()
            if (text.contains('\u0000')) null else text
        } catch (e: Exception) {
            null
        }
    }

    override fun fileBytes(root: String, path: String): ByteArray? {
        val file = confinedFile(root, path) ?: return null
        if (file.length() > MAX_BYTES) return null
        return try {
            file.readBytes()
        } catch (e: Exception) {
            null
        }
    }

    private fun isImage(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in setOf("png", "jpg", "jpeg", "webp", "gif")
    }

    companion object {
        private const val MAX_LOG_LINES_PER_PROCESS = 300
        private const val MAX_LOG_ROWS = 2000
        private const val MAX_FILE_ROWS = 500
        private const val MAX_WALK_DEPTH = 6
        private const val MAX_TEXT_BYTES = 256 * 1024L
        private const val MAX_BYTES = 8 * 1024 * 1024L
    }
}
