package com.novainc.agt.installs

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * Service installation progress (deploy platform, item 20):
 * the pure rules of one install's progress record. No Android,
 * no filesystem: InstallProgressStore owns the file, this file
 * owns the record shape, the stage transforms and the percent
 * rule, and the unit tests exercise the exact code the three
 * install paths report through.
 *
 * An install is a named set of stages, declared up front by
 * the path that runs it (the add-on path declares download,
 * unpack, validate, place; the runtime path download, verify,
 * unpack, probe, place; the git deploy path download, extract,
 * record). Each stage carries its own status and timestamps,
 * and a stage may carry byte counts when the path moves bytes
 * against a known total (a download whose response named its
 * content length).
 *
 * The percent rule, the honest core of the item: a percent
 * exists only where a real denominator exists. A stage's
 * percent is its bytes landed against its known byte total,
 * and only when that total is positive; a record's percent is
 * its completed stages against the step count the path
 * declared at the start. A path that declares no steps and
 * reports no byte total yields no percent at all, never an
 * invented one: the record and its JSON simply carry none.
 * Every field is nullable where absence is meaningful, for
 * the established Gson reason: a file written before a field
 * existed reads that field back null, and every read goes
 * through the stored accessors here.
 */
data class InstallStage(
    val name: String = "",
    val status: String? = InstallProgress.STAGE_PENDING,
    val startedAt: Long? = null,
    val endedAt: Long? = null,
    // Byte progress for a stage that moves bytes: what has
    // landed, and the total the response named. bytesTotal is
    // null whenever the total is not known (a chunked
    // response names no length), and a stage percent exists
    // only while bytesTotal is present and positive.
    val bytesDone: Long? = null,
    val bytesTotal: Long? = null
)

data class InstallRecord(
    val id: String = "",
    // One of the InstallProgress KIND constants: which install
    // path ran.
    val kind: String = "",
    // What is being installed, as far as the path knows it at
    // the start: an add-on's package URL until its manifest
    // names the id (the record is re-described then), a
    // runtime's catalog name, a git deployment's id.
    val target: String? = "",
    // The human label for the target: an add-on's name once
    // its manifest is read, a runtime's name, a deployment's
    // name.
    val label: String? = "",
    // One of the STATUS constants.
    val status: String? = InstallProgress.STATUS_RUNNING,
    // Who set this install running: the verified signer of
    // the install job, or empty when the path does not know
    // (a trigger driven redeploy).
    val source: String? = "",
    val startedAt: Long = 0L,
    val updatedAt: Long = 0L,
    val finishedAt: Long? = null,
    // A failed install's stage and reason: the stage it died
    // in and the install path's own failure message, bounded.
    // Both null unless the record failed.
    val failureStage: String? = null,
    val failureReason: String? = null,
    // The step count the install path declared at the start:
    // the denominator of the record's step percent. Null when
    // the path declared no steps, in which case no step
    // percent exists for this record.
    val totalSteps: Int? = null,
    val stages: List<InstallStage>? = null
)

/**
 * The reporting surface the three install paths write
 * through. Every method is observational: a progress failure
 * must never fail, delay or alter the install it describes,
 * so implementations do not throw, and a call carrying an
 * unknown or blank install id (a begin that itself failed)
 * is a no-op. The paths declare their stage list at [begin]
 * and report only stages they declared; a report naming an
 * undeclared stage is ignored, so a record's step denominator
 * can never be quietly stretched after the fact.
 */
interface InstallProgressSink {
    /** Open one install record and return its id ("" when the
     * record could not be opened, in which case every later
     * call for this install is a no-op). */
    fun begin(
        kind: String, target: String, label: String,
        stages: List<String>, source: String
    ): String

    /** Name the target properly once the path learns it (an
     * add-on's manifest, read mid install). */
    fun describe(id: String, target: String, label: String)

    fun stageStart(id: String, stage: String)
    fun stageBytes(id: String, stage: String, doneBytes: Long, totalBytes: Long)
    fun stageDone(id: String, stage: String)
    fun finish(id: String)
    fun fail(id: String, stage: String, reason: String)
}

object InstallProgress {

    // Install kinds: which path ran.
    const val KIND_ADDON = "addon"
    const val KIND_RUNTIME = "runtime"
    const val KIND_GIT_DEPLOY = "git-deploy"

    // Record statuses.
    const val STATUS_RUNNING = "running"
    const val STATUS_DONE = "done"
    const val STATUS_FAILED = "failed"

    // Stage statuses.
    const val STAGE_PENDING = "pending"
    const val STAGE_ACTIVE = "active"
    const val STAGE_DONE = "done"
    const val STAGE_FAILED = "failed"

    /** The stage lists the three install paths declare, in
     * run order. These are the paths' real phases, read off
     * their code: the denominator of each record's step
     * percent is the length of its own list. */
    val ADDON_STAGES = listOf("download", "unpack", "validate", "place")
    val RUNTIME_STAGES = listOf("download", "verify", "unpack", "probe", "place")
    val GIT_CREATE_STAGES = listOf("download", "extract", "record")
    val GIT_REDEPLOY_STAGES = listOf("download", "extract", "swap")

    /** How many records the store retains: the live ones plus
     * the most recent finished ones up to this cap. */
    const val MAX_RECORDS = 50

    /** The reason a record found still running when the store
     * is opened by a new process carries: the install it
     * described did not survive the restart, and saying so is
     * the honest end of its story. */
    const val INTERRUPTED_REASON =
        "interrupted: the app restarted while this install was running"

    private const val MAX_REASON_CHARS = 300

    // ---- stored accessors (the Gson tolerance) ----------------

    fun storedTarget(r: InstallRecord): String = r.target ?: ""
    fun storedLabel(r: InstallRecord): String = r.label ?: ""
    fun storedSource(r: InstallRecord): String = r.source ?: ""
    fun storedStatus(r: InstallRecord): String =
        r.status ?: STATUS_RUNNING
    fun storedStages(r: InstallRecord): List<InstallStage> =
        r.stages ?: emptyList()
    fun storedStageStatus(s: InstallStage): String =
        s.status ?: STAGE_PENDING

    // ---- construction and transforms (pure) -------------------

    /** A fresh running record with every declared stage
     * pending. An empty stage list declares no steps: the
     * record then carries no step denominator. */
    fun beginRecord(
        id: String, kind: String, target: String, label: String,
        stageNames: List<String>, source: String, now: Long
    ): InstallRecord = InstallRecord(
        id = id, kind = kind, target = target, label = label,
        status = STATUS_RUNNING, source = source,
        startedAt = now, updatedAt = now,
        totalSteps = if (stageNames.isEmpty()) null else stageNames.size,
        stages = stageNames.map { InstallStage(name = it) }
    )

    private fun mapStage(
        r: InstallRecord, stage: String, now: Long,
        f: (InstallStage) -> InstallStage
    ): InstallRecord {
        if (storedStatus(r) != STATUS_RUNNING) return r
        val stages = storedStages(r)
        if (stages.none { it.name == stage }) return r
        return r.copy(
            updatedAt = now,
            stages = stages.map { if (it.name == stage) f(it) else it }
        )
    }

    /** Re-describe a running record's target once the path
     * learns the real name. */
    fun withDescribed(r: InstallRecord, target: String, label: String): InstallRecord {
        if (storedStatus(r) != STATUS_RUNNING) return r
        return r.copy(target = target, label = label)
    }

    fun withStageStart(r: InstallRecord, stage: String, now: Long): InstallRecord =
        mapStage(r, stage, now) { s ->
            if (storedStageStatus(s) == STAGE_PENDING) {
                s.copy(status = STAGE_ACTIVE, startedAt = now)
            } else {
                s
            }
        }

    /**
     * Record byte progress on one stage. A non-positive total
     * is no denominator: the landed count is kept and the
     * total is cleared, so the stage shows bytes without ever
     * claiming a percent it cannot back.
     */
    fun withStageBytes(
        r: InstallRecord, stage: String, doneBytes: Long, totalBytes: Long, now: Long
    ): InstallRecord = mapStage(r, stage, now) { s ->
        val started = if (storedStageStatus(s) == STAGE_PENDING) {
            s.copy(status = STAGE_ACTIVE, startedAt = now)
        } else {
            s
        }
        started.copy(
            bytesDone = maxOf(0L, doneBytes),
            bytesTotal = if (totalBytes > 0) totalBytes else null
        )
    }

    fun withStageDone(r: InstallRecord, stage: String, now: Long): InstallRecord =
        mapStage(r, stage, now) { s ->
            s.copy(
                status = STAGE_DONE,
                startedAt = s.startedAt ?: now,
                endedAt = now
            )
        }

    /** Close a record as done: any stage still active lands
     * as done with it, and the record's percent becomes the
     * full step count by the percent rule. */
    fun withFinished(r: InstallRecord, now: Long): InstallRecord {
        if (storedStatus(r) != STATUS_RUNNING) return r
        return r.copy(
            status = STATUS_DONE, updatedAt = now, finishedAt = now,
            stages = storedStages(r).map { s ->
                if (storedStageStatus(s) == STAGE_ACTIVE) {
                    s.copy(status = STAGE_DONE, endedAt = now)
                } else {
                    s
                }
            }
        )
    }

    /**
     * Close a record as failed at [stage] with the install
     * path's own reason. An empty stage name means the path
     * could not name one: the record's active stage takes the
     * failure, or none does when no stage was active.
     */
    fun withFailed(
        r: InstallRecord, stage: String, reason: String, now: Long
    ): InstallRecord {
        if (storedStatus(r) != STATUS_RUNNING) return r
        val stages = storedStages(r)
        val failedName = stage.takeIf { name ->
            name.isNotEmpty() && stages.any { it.name == name }
        } ?: stages.firstOrNull { storedStageStatus(it) == STAGE_ACTIVE }?.name
        return r.copy(
            status = STATUS_FAILED, updatedAt = now, finishedAt = now,
            failureStage = failedName,
            failureReason = reason.take(MAX_REASON_CHARS),
            stages = stages.map { s ->
                if (s.name == failedName) {
                    s.copy(
                        status = STAGE_FAILED,
                        startedAt = s.startedAt ?: now,
                        endedAt = now
                    )
                } else {
                    s
                }
            }
        )
    }

    /** The end of a record a new process finds still running:
     * failed where it stood, at its last recorded update. */
    fun withInterrupted(r: InstallRecord): InstallRecord {
        if (storedStatus(r) != STATUS_RUNNING) return r
        val active = storedStages(r)
            .firstOrNull { storedStageStatus(it) == STAGE_ACTIVE }?.name
        return r.copy(
            status = STATUS_FAILED,
            finishedAt = r.updatedAt,
            failureStage = active,
            failureReason = INTERRUPTED_REASON,
            stages = storedStages(r).map { s ->
                if (s.name == active) {
                    s.copy(status = STAGE_FAILED, endedAt = r.updatedAt)
                } else {
                    s
                }
            }
        )
    }

    // ---- the percent rule --------------------------------------

    /** One stage's percent: its bytes against its known byte
     * total, or null when the stage carries no real byte
     * denominator. */
    fun stagePercent(s: InstallStage): Int? {
        val total = s.bytesTotal ?: return null
        if (total <= 0) return null
        val done = s.bytesDone ?: return null
        return ((done.coerceAtLeast(0) * 100) / total).toInt().coerceIn(0, 100)
    }

    /**
     * One record's percent, or null when no honest percent
     * exists. A finished record is 100. A running or failed
     * record with a declared step count reads as its
     * completed stages over that count. A record with no
     * declared steps falls back to its active stage's byte
     * percent, the only other real denominator there is.
     */
    fun percentOf(r: InstallRecord): Int? {
        if (storedStatus(r) == STATUS_DONE) return 100
        val steps = r.totalSteps
        if (steps != null && steps > 0) {
            val done = storedStages(r).count { storedStageStatus(it) == STAGE_DONE }
            return (done * 100 / steps).coerceIn(0, 100)
        }
        val active = storedStages(r)
            .firstOrNull { storedStageStatus(it) == STAGE_ACTIVE }
        return active?.let { stagePercent(it) }
    }

    // ---- retention and read order ------------------------------

    /**
     * The retained set: every running record (a live install
     * is never evicted to make room for history), then the
     * most recent finished records up to the cap.
     */
    fun pruned(records: List<InstallRecord>): List<InstallRecord> {
        val running = records.filter { storedStatus(it) == STATUS_RUNNING }
        val finished = records.filter { storedStatus(it) != STATUS_RUNNING }
            .sortedByDescending { it.startedAt }
        return running + finished.take((MAX_RECORDS - running.size).coerceAtLeast(0))
    }

    /** The read order the progress job answers in: live
     * installs first, then the rest, newest first in each. */
    fun sortedForRead(records: List<InstallRecord>): List<InstallRecord> {
        val running = records.filter { storedStatus(it) == STATUS_RUNNING }
            .sortedByDescending { it.startedAt }
        val rest = records.filter { storedStatus(it) != STATUS_RUNNING }
            .sortedByDescending { it.startedAt }
        return running + rest
    }

    // ---- JSON ---------------------------------------------------

    fun stageToJson(s: InstallStage): JsonObject {
        val obj = JsonObject()
        obj.addProperty("name", s.name)
        obj.addProperty("status", storedStageStatus(s))
        s.startedAt?.let { obj.addProperty("startedAt", it) }
        s.endedAt?.let { obj.addProperty("endedAt", it) }
        s.bytesDone?.let { obj.addProperty("bytesDone", it) }
        s.bytesTotal?.let { obj.addProperty("bytesTotal", it) }
        stagePercent(s)?.let { obj.addProperty("percent", it) }
        return obj
    }

    /** One record as JSON. The percent field exists only when
     * the percent rule yields one; the failure fields only on
     * a failed record. */
    fun recordToJson(r: InstallRecord): JsonObject {
        val obj = JsonObject()
        obj.addProperty("id", r.id)
        obj.addProperty("kind", r.kind)
        obj.addProperty("target", storedTarget(r))
        obj.addProperty("label", storedLabel(r))
        obj.addProperty("status", storedStatus(r))
        obj.addProperty("source", storedSource(r))
        obj.addProperty("startedAt", r.startedAt)
        obj.addProperty("updatedAt", r.updatedAt)
        r.finishedAt?.let { obj.addProperty("finishedAt", it) }
        percentOf(r)?.let { obj.addProperty("percent", it) }
        if (storedStatus(r) == STATUS_FAILED) {
            r.failureStage?.let { obj.addProperty("failureStage", it) }
            r.failureReason?.let { obj.addProperty("failureReason", it) }
        }
        val arr = JsonArray()
        storedStages(r).forEach { arr.add(stageToJson(it)) }
        obj.add("stages", arr)
        return obj
    }

    /** The install_progress job's result body: the retained
     * records in read order, with the live count. */
    fun resultJson(records: List<InstallRecord>): JsonObject {
        val ordered = sortedForRead(records)
        val arr = JsonArray()
        ordered.forEach { arr.add(recordToJson(it)) }
        val obj = JsonObject()
        obj.add("installs", arr)
        obj.addProperty(
            "running",
            ordered.count { storedStatus(it) == STATUS_RUNNING }
        )
        return obj
    }
}
