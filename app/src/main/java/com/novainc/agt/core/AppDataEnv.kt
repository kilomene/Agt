package com.novainc.agt.core

import android.content.Context
import com.google.gson.JsonParser
import com.novainc.agt.agent.AgentTrust
import com.novainc.agt.features.DataEnv
import com.novainc.agt.features.ExitInfoStore
import com.novainc.agt.features.ActionLog
import com.novainc.agt.features.ExitReasons
import com.novainc.agt.features.Query
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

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
                    "owner" to DataRowShaping.ownerLabel(d.owner),
                    "ownerId" to (d.owner?.trim() ?: ""),
                    "autoRestart" to d.autoRestart,
                    "batteryGuard" to d.batteryGuard,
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
                .map {
                    com.novainc.agt.vault.SecretRedactor.redact(
                        it, runtime.vault.allValues()
                    )
                }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun logRows(): List<Map<String, Any?>> {
        val names = store.loadDeployments().associate { it.id to it.name }
        val sources = store.loadProcesses().map { p ->
            DataRowShaping.LogSource(
                name = names[p.deploymentId]?.takeIf { it.isNotBlank() }
                    ?: p.name.takeIf { it.isNotBlank() }
                    ?: p.deploymentId,
                deploymentId = p.deploymentId,
                processId = p.id,
                startedAt = p.startedAt,
                fileModifiedAt = logFileFor(p)?.lastModified() ?: 0L,
                lines = logLinesFor(p)
            )
        }
        return DataRowShaping.mergeLogLines(sources, MAX_LOG_ROWS)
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
        // Effective list: Phoenix main appears even when the
        // stored rows were wiped, same as every owner facing list.
        val agents = AgentTrust.agentsOf(store.loadSettings())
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
                    "plainReason" to DataRowShaping.plainExitReason(
                        r.reasonName, r.reason, r.signal, r.description
                    ),
                    "title" to DataRowShaping.exitTitle(
                        r.reasonName, r.reason, r.signal, r.description
                    ),
                    "text" to DataRowShaping.exitTitle(
                        r.reasonName, r.reason, r.signal, r.description
                    )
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
            val row = mutableMapOf<String, Any?>("id" to index.toString())
            for ((key, value) in obj.entrySet()) {
                if (!value.isJsonPrimitive) continue
                val prim = value.asJsonPrimitive
                row[key] = when {
                    prim.isNumber -> prim.asDouble
                    prim.isBoolean -> prim.asBoolean
                    prim.isString -> prim.asString
                    else -> null
                }
            }
            val ts = (row["ts"] as? Double)?.toLong()
            row["at"] = ts?.toDouble() ?: 0.0
            row["target"] = (row["feature"] as? String) ?: ""
            row["text"] = ActionLog.readableLine(
                ts = ts,
                feature = row["feature"] as? String,
                action = row["action"] as? String,
                phase = row["phase"] as? String,
                detail = row["detail"] as? String
            )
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
                .replace(File.separatorChar, '/')
            val isDir = file.isDirectory
            if (imagesOnly && (isDir || !isImage(file.name))) return@forEach
            out.add(
                mapOf(
                    "id" to rel,
                    "name" to file.name,
                    "path" to rel,
                    "parent" to DataRowShaping.parentName(rel),
                    "parentPath" to DataRowShaping.parentPath(rel),
                    "ancestorPaths" to DataRowShaping.ancestorPaths(rel),
                    "depth" to DataRowShaping.depth(rel).toDouble(),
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

/**
 * Pure row shaping for the Extension screens. Kept apart from the
 * store reads above so unit tests can pin the exact text forms
 * and field names the spec and the renderer rely on.
 */
internal object DataRowShaping {

    /** One process log file worth of raw lines, before shaping. */
    data class LogSource(
        val name: String,
        val deploymentId: String,
        val processId: String,
        val startedAt: Long,
        val fileModifiedAt: Long,
        val lines: List<String>
    )

    private val clockFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm:ss")

    private val fullStamp = Regex(
        """^\[?(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2}:\d{2})""" +
            """(?:\.\d+)?(Z|[+-]\d{2}:?\d{2})?\]?\s*"""
    )
    private val clockStamp = Regex(
        """^(?:\[(\d{2}:\d{2}:\d{2})\]|(\d{2}:\d{2}:\d{2}))\s+"""
    )

    /**
     * Merge raw process lines from every deployment into one
     * chronological list. Each row text reads as a bracketed
     * clock time, the service name, then the line itself, which
     * is the approved picture form.
     *
     * A line that carries its own leading stamp keeps that time
     * and loses the stamp from its body so the time shows once.
     * Most process output carries no stamp at all. Those lines
     * show a bracketed placeholder clock rather than an invented
     * time, carry timeKnown false, and sort by the moment their
     * log file last changed, which is when the newest line in
     * that file landed. Lines from one file always keep file
     * order. Blank lines are dropped. Only the newest maxRows
     * rows survive the merge.
     */
    fun mergeLogLines(
        sources: List<LogSource>,
        maxRows: Int,
        zone: ZoneId = ZoneId.systemDefault()
    ): List<Map<String, Any?>> {
        data class Shaped(
            val at: Long,
            val startedAt: Long,
            val processId: String,
            val index: Int,
            val row: Map<String, Any?>
        )
        val shaped = mutableListOf<Shaped>()
        for (source in sources) {
            source.lines.forEachIndexed { index, rawLine ->
                val raw = rawLine.trimEnd()
                if (raw.isBlank()) return@forEachIndexed
                val parsed = parseStamp(raw, source, zone)
                val body = parsed?.body ?: raw.trim()
                val clock = parsed?.clock ?: "--:--:--"
                val at = parsed?.at ?: source.fileModifiedAt
                    .takeIf { it > 0 } ?: source.startedAt
                shaped.add(
                    Shaped(
                        at = at,
                        startedAt = source.startedAt,
                        processId = source.processId,
                        index = index,
                        row = mapOf(
                            "id" to "${source.processId}:$index",
                            "deploymentId" to source.deploymentId,
                            "processId" to source.processId,
                            "name" to source.name,
                            "raw" to raw,
                            "line" to index.toDouble(),
                            "timeKnown" to (parsed != null),
                            "text" to "[$clock] ${source.name} $body",
                            "at" to at.toDouble()
                        )
                    )
                )
            }
        }
        val ordered = shaped.sortedWith(
            compareBy<Shaped> { it.at }
                .thenBy { it.startedAt }
                .thenBy { it.processId }
                .thenBy { it.index }
        )
        return ordered.takeLast(maxRows.coerceAtLeast(0)).map { it.row }
    }

    private data class Stamp(val at: Long, val clock: String, val body: String)

    private fun parseStamp(
        raw: String,
        source: LogSource,
        zone: ZoneId
    ): Stamp? {
        val trimmed = raw.trimStart()
        fullStamp.find(trimmed)?.let { match ->
            val datePart = match.groupValues[1]
            val timePart = match.groupValues[2]
            val offsetPart = match.groupValues[3]
            val local = try {
                LocalDateTime.parse("${datePart}T$timePart")
            } catch (e: Exception) {
                return@let
            }
            val at = try {
                when {
                    offsetPart == "Z" ->
                        Instant.parse("${datePart}T${timePart}Z").toEpochMilli()
                    offsetPart.isNotEmpty() -> {
                        val normalized = if (offsetPart.length == 5) {
                            offsetPart.substring(0, 3) + ":" +
                                offsetPart.substring(3)
                        } else {
                            offsetPart
                        }
                        java.time.OffsetDateTime.parse(
                            "${datePart}T$timePart$normalized"
                        ).toInstant().toEpochMilli()
                    }
                    else -> local.atZone(zone).toInstant().toEpochMilli()
                }
            } catch (e: Exception) {
                return@let
            }
            val clock = Instant.ofEpochMilli(at).atZone(zone)
                .format(clockFormat)
            return Stamp(at, clock, trimmed.substring(match.range.last + 1).trim())
        }
        clockStamp.find(trimmed)?.let { match ->
            val timePart = match.groupValues[1].ifEmpty { match.groupValues[2] }
            val time = try {
                LocalTime.parse(timePart)
            } catch (e: Exception) {
                return@let
            }
            val anchor = source.fileModifiedAt.takeIf { it > 0 }
                ?: source.startedAt
            var at = Instant.ofEpochMilli(anchor).atZone(zone)
                .toLocalDate().atTime(time).atZone(zone)
                .toInstant().toEpochMilli()
            // The line was written before the file last changed,
            // so a clock time later than that change belongs to
            // the day before. A minute of slack covers clock skew.
            if (anchor > 0 && at > anchor + 60_000L) {
                at -= 86_400_000L
            }
            return Stamp(
                at,
                time.format(clockFormat),
                trimmed.substring(match.range.last + 1).trim()
            )
        }
        return null
    }

    /**
     * The owner word a person reads. A blank stored owner is not
     * missing data: it is the record for a deployment the phone
     * owner created on the phone itself, so it reads as phone
     * owner. A recorded agent owner reads as itself.
     */
    fun ownerLabel(owner: String?): String =
        owner?.trim()?.takeIf { it.isNotEmpty() } ?: "phone owner"

    /** Plain wording beside an exit reason code. */
    fun plainExitReason(
        reasonName: String?,
        reason: Int,
        signal: Int?,
        description: String?
    ): String {
        val name = reasonName?.trim()?.takeIf { it.isNotEmpty() }
            ?: ExitReasons.name(reason)
        return when (name) {
            "EXIT_SELF" -> "exited on its own"
            "SIGNALED" -> signal?.let { "killed by signal $it" }
                ?: "killed by signal"
            "LOW_MEMORY" -> "system pressure"
            "CRASH" -> "native"
            "CRASH_NATIVE" -> "native"
            "ANR" -> "not responding"
            "INITIALIZATION_FAILURE" -> "failed to start"
            "PERMISSION_CHANGE" -> "permission changed"
            "EXCESSIVE_RESOURCE_USAGE" -> "used too many resources"
            "USER_REQUESTED" -> "swiped away"
            "USER_STOPPED" -> "stopped by user"
            "DEPENDENCY_DIED" -> "a dependency died"
            "OTHER" -> "other"
            "FREEZER" -> "frozen by system"
            "PACKAGE_STATE_CHANGE" -> "package state changed"
            "PACKAGE_UPDATED" -> "app updated"
            else -> description?.trim()?.takeIf { it.isNotEmpty() }
                ?.take(80) ?: "reason unknown"
        }
    }

    /** The timeline title: reason code, middle dot, plain words. */
    fun exitTitle(
        reasonName: String?,
        reason: Int,
        signal: Int?,
        description: String?
    ): String {
        val name = reasonName?.trim()?.takeIf { it.isNotEmpty() }
            ?: ExitReasons.name(reason)
        val plain = plainExitReason(name, reason, signal, description)
        return "$name \u00B7 $plain"
    }

    /** The folder name alone for a relative path, empty at root. */
    fun parentName(path: String): String {
        val parent = parentPath(path)
        return if (parent.isEmpty()) "" else parent.substringAfterLast('/')
    }

    /** The relative parent path, empty at root. */
    fun parentPath(path: String): String =
        path.trim('/').substringBeforeLast('/', "")

    /**
     * Every ancestor folder path of a relative path, nearest
     * first. A folder count can match this list by exact
     * membership, which counts true descendants only and never
     * a sibling whose path merely contains the folder path.
     */
    fun ancestorPaths(path: String): List<String> {
        val out = mutableListOf<String>()
        var parent = parentPath(path)
        while (parent.isNotEmpty()) {
            out.add(parent)
            parent = parentPath(parent)
        }
        return out
    }

    /** Path depth below the root. Root entries are depth one. */
    fun depth(path: String): Int =
        path.trim('/').takeIf { it.isNotEmpty() }
            ?.count { it == '/' }?.plus(1) ?: 0
}
