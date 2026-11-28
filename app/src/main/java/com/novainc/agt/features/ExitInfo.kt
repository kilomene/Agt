package com.novainc.agt.features

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.time.Instant

/**
 * ExitInfo: the local record of how this app's own processes died,
 * and the state behind the exit.info capability.
 *
 * Android keeps a per-package exit history (ActivityManager
 * .getHistoricalProcessExitReasons, API 30+) with the reason each
 * process died: signaled (with the signal number), low memory,
 * native crash, ANR, user requested, and more. An app may read its
 * OWN records with no root and no permission. The runtime's exit
 * recorder (core/ExitWatch) reads that history at every service
 * start and materializes the records it has not seen before into
 * files/exit-reports.jsonl, so capabilities and telemetry can read
 * them as plain local state, the same pattern the link capabilities
 * use with add-on state files.
 *
 * This file is the pure half: the record shape, the reason names,
 * the watermark dedupe and the file format. No Android types, so
 * the unit tests cover it directly. Nothing here logs or sends
 * anything; the recorder and the telemetry gate live elsewhere.
 */

/** One recorded process exit. [pid] is the platform pid of the
 * process instance that died (P2.1): together with [timestampMs]
 * it identifies one process instance, because a pid is unique for
 * the lifetime of its process and the timestamp is when that
 * instance exited. Records written before pid capture have a null
 * pid and still parse. */
data class ExitRecord(
    val timestampMs: Long,
    val reason: Int,
    val reasonName: String,
    val description: String?,
    val processName: String?,
    val importance: Int,
    val signal: Int?,
    val pssKb: Long?,
    val rssKb: Long?,
    val pid: Int? = null
)

/** Symbolic names for ApplicationExitInfo reason codes. Hand-written
 * (not read from the platform constants) so the mapping and its
 * tests run on any JVM. */
object ExitReasons {
    fun name(reason: Int): String = when (reason) {
        1 -> "EXIT_SELF"
        2 -> "SIGNALED"
        3 -> "LOW_MEMORY"
        4 -> "CRASH"
        5 -> "CRASH_NATIVE"
        6 -> "ANR"
        7 -> "INITIALIZATION_FAILURE"
        8 -> "PERMISSION_CHANGE"
        9 -> "EXCESSIVE_RESOURCE_USAGE"
        10 -> "USER_REQUESTED"
        11 -> "USER_STOPPED"
        12 -> "DEPENDENCY_DIED"
        13 -> "OTHER"
        14 -> "FREEZER"
        15 -> "PACKAGE_STATE_CHANGE"
        16 -> "PACKAGE_UPDATED"
        else -> "UNKNOWN"
    }
}

/**
 * The exit report file and its watermark, rooted at one directory
 * (the app's files dir in production). Reads are defensive: a
 * missing or malformed line is skipped, never guessed at.
 */
class ExitInfoStore(private val dir: File) {
    private val gson = Gson()

    val reportsFile: File get() = File(dir, REPORTS_FILE)
    private val watermarkFile: File get() = File(dir, WATERMARK_FILE)

    /** All recorded exits, oldest first. */
    fun readRecords(): List<ExitRecord> {
        val f = reportsFile
        if (!f.exists()) return emptyList()
        return f.readLines().mapNotNull { parseLine(it) }
    }

    fun latest(): ExitRecord? = readRecords().lastOrNull()

    /**
     * Record the exits in [records] that have not been recorded
     * before, appending them to the report file (capped at the
     * newest [MAX_REPORT_LINES]) and advancing the watermark to the
     * newest timestamp seen. Returns the records that were new. A
     * missing watermark is the first run ever: everything retained
     * is new, so the first start after the capability lands reports
     * the backlog of recent deaths, not just the next one.
     *
     * Dedupe is by event identity (P2.1), not by timestamp alone:
     * an exit whose identity is already in the report is never
     * recorded twice, and a distinct exit that shares the
     * watermark's timestamp is still recorded.
     *
     * Persistence is crash-safe (P2.2), reusing the FeatureCache
     * pattern: each file is written to a tmp file in the same
     * directory, flushed, synced, then renamed over its target.
     * The report is written FIRST and the watermark SECOND, so the
     * recovery rule is: the watermark may lag the report, never
     * lead it. A crash between the two renames replays the same
     * platform history at the next start, and identity dedupe
     * makes that replay a no-op: no event is lost and none is
     * duplicated. A crash during a write leaves only a stale tmp
     * file behind; tmp files are never read and are removed at the
     * start of the next [recordNew].
     */
    fun recordNew(records: List<ExitRecord>): List<ExitRecord> {
        if (records.isEmpty()) return emptyList()
        cleanupTmp()
        if (!dir.exists()) dir.mkdirs()
        val watermark = if (watermarkFile.exists())
            watermarkFile.readText().trim().toLongOrNull() else null
        val existingLines = if (reportsFile.exists())
            reportsFile.readLines().filter { it.isNotBlank() } else emptyList()
        val seen = existingLines.mapNotNull { parseLine(it) }
            .map { identityKey(it) }.toSet()
        val fresh = selectNew(records, watermark, seen)
        if (fresh.isNotEmpty()) {
            val all = (existingLines + fresh.map { toLine(it) })
                .takeLast(MAX_REPORT_LINES)
            writeSyncedRename(
                File(dir, REPORTS_FILE + ".tmp"), reportsFile,
                (all.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8)
            )
        }
        val newest = records.maxOf { it.timestampMs }
        if (watermark == null || newest > watermark) {
            writeSyncedRename(
                File(dir, WATERMARK_FILE + ".tmp"), watermarkFile,
                newest.toString().toByteArray(Charsets.UTF_8)
            )
        }
        return fresh
    }

    /** Remove staged tmp files left by a crash mid-write. They are
     * never read; the last fully renamed file is the state. */
    private fun cleanupTmp() {
        try {
            dir.listFiles { f -> f.name.endsWith(".tmp") }
                ?.forEach { it.delete() }
        } catch (e: Exception) {
            // Ignored: staged files are never read.
        }
    }

    /** Write tmp, flush, sync, rename. No direct-write fallback:
     * on rename failure the tmp is removed and the exception
     * propagates to the caller (ExitWatch fails closed). */
    private fun writeSyncedRename(tmp: File, target: File, bytes: ByteArray) {
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IllegalStateException("rename failed for ${target.name}")
        }
    }

    companion object {
        const val REPORTS_FILE = "exit-reports.jsonl"
        const val WATERMARK_FILE = "exit-watch-watermark.txt"
        const val MAX_REPORT_LINES = 200

        private val gson = Gson()

        /**
         * The stable identity of one exit event (P2.1): the exit
         * timestamp, the pid of the process instance that died,
         * its process name, the exit reason and the signal. Two
         * distinct exits that share a timestamp differ in pid (a
         * pid belongs to exactly one process instance at a time),
         * so they are never merged; the same platform record
         * re-collected at a later start has the identical key, so
         * it is never duplicated.
         */
        fun identityKey(r: ExitRecord): String =
            "${r.timestampMs}|${r.pid ?: -1}|${r.processName ?: ""}|" +
                "${r.reason}|${r.signal ?: -1}"

        /**
         * Records not seen before, oldest first. The watermark is
         * only a coarse pre-filter: a record is fresh when its
         * identity is not in [seenIdentities] and it is newer than
         * the watermark, or it sits exactly at the watermark while
         * a seen set exists (the same-timestamp sibling case, where
         * the identity check is what decides). With no seen set the
         * legacy strictly-newer rule applies unchanged. A null
         * watermark selects everything not already seen (first run).
         */
        fun selectNew(
            records: List<ExitRecord>,
            watermarkMs: Long?,
            seenIdentities: Set<String> = emptySet()
        ): List<ExitRecord> {
            val sorted = records.sortedBy { it.timestampMs }
            return sorted.filter { r ->
                identityKey(r) !in seenIdentities &&
                    (watermarkMs == null || r.timestampMs > watermarkMs ||
                        (r.timestampMs == watermarkMs && seenIdentities.isNotEmpty()))
            }
        }

        fun toJson(r: ExitRecord): JsonObject = JsonObject().apply {
            addProperty("ts", r.timestampMs)
            addProperty("at", Instant.ofEpochMilli(r.timestampMs).toString())
            addProperty("reason", r.reason)
            addProperty("reasonName", r.reasonName)
            addProperty("description", r.description)
            addProperty("process", r.processName)
            addProperty("importance", r.importance)
            addProperty("signal", r.signal)
            addProperty("pssKb", r.pssKb)
            addProperty("rssKb", r.rssKb)
            addProperty("pid", r.pid)
        }

        fun fromJson(o: JsonObject): ExitRecord? = try {
            fun str(key: String): String? =
                o.get(key)?.takeIf { it.isJsonPrimitive && it.asString.isNotEmpty() }?.asString
            fun long(key: String): Long? =
                o.get(key)?.takeIf { it.isJsonPrimitive }?.asLong
            fun int(key: String): Int? =
                o.get(key)?.takeIf { it.isJsonPrimitive }?.asInt
            val ts = long("ts") ?: return null
            val reason = int("reason") ?: return null
            ExitRecord(
                timestampMs = ts,
                reason = reason,
                reasonName = str("reasonName") ?: ExitReasons.name(reason),
                description = str("description"),
                processName = str("process"),
                importance = int("importance") ?: 0,
                signal = int("signal"),
                pssKb = long("pssKb"),
                rssKb = long("rssKb"),
                pid = int("pid")
            )
        } catch (e: Exception) {
            null
        }

        fun toLine(r: ExitRecord): String = gson.toJson(toJson(r))

        fun parseLine(line: String): ExitRecord? = try {
            fromJson(gson.fromJson(line, JsonObject::class.java))
        } catch (e: Exception) {
            null
        }

        /** The heartbeat.log mirror line: one per newly seen death. */
        fun logLine(r: ExitRecord): String {
            val sig = r.signal?.let { " signal=$it" } ?: ""
            val pss = r.pssKb?.let { " pssKb=$it" } ?: ""
            val desc = r.description?.takeIf { it.isNotBlank() }
                ?.let { " desc=${it.take(120)}" } ?: ""
            return "EXITWATCH prev exit: reason=${r.reasonName}(${r.reason})$sig" +
                " at=${Instant.ofEpochMilli(r.timestampMs)}" +
                " process=${r.processName ?: "?"} importance=${r.importance}$pss$desc"
        }

        /** The one-line summary the capability shows by default. */
        fun summary(r: ExitRecord): String {
            val sig = r.signal?.let { " (signal $it)" } ?: ""
            val desc = r.description?.takeIf { it.isNotBlank() }
                ?.let { " - ${it.take(120)}" } ?: ""
            return "${r.reasonName}$sig at ${Instant.ofEpochMilli(r.timestampMs)}" +
                ", process ${r.processName ?: "?"}, importance ${r.importance}$desc"
        }

        /** One named field of a record, for the capability's field
         * param. Null when the field name is not known. */
        fun fieldValue(r: ExitRecord, field: String): String? = when (field) {
            "summary" -> summary(r)
            "reason" -> r.reasonName
            "signal" -> r.signal?.toString() ?: "none"
            "at" -> Instant.ofEpochMilli(r.timestampMs).toString()
            "process" -> r.processName ?: "unknown"
            "importance" -> r.importance.toString()
            "description" -> r.description ?: ""
            "pid" -> r.pid?.toString() ?: "unknown"
            else -> null
        }
    }
}

/**
 * exit.info: the newest recorded exit of this app, read from the
 * local exit report the runtime's recorder keeps. Read-only, local
 * state only, no add-on required. The result is diagnostic data the
 * owner asked to see streamed, not a secret, so it is not marked
 * sensitive (contrast the link capabilities, whose tokens are).
 *
 * Params: "field" (text, optional): summary (default), reason,
 * signal, at, process, importance, description, pid, or count (the
 * number of exits on record).
 */
class ExitInfoCapability(private val store: ExitInfoStore) : Capability {
    override val id = "exit.info"
    override val schema = CapabilitySchema(
        id, mapOf("field" to ParamSchema("text", required = false))
    )
    override val description =
        "Show how this app's previous instance died, from Android's own " +
            "exit history recorded on this phone: the reason, the signal " +
            "when there was one, and when it happened."
    override val sensitiveResult = false
    override val requiredAddon: String? = null

    override fun invoke(params: Map<String, String>): CapabilityResult {
        val field = params["field"] ?: "summary"
        if (field == "count") {
            return CapabilityResult.Value(
                store.readRecords().size.toString(), sensitive = false
            )
        }
        val latest = store.latest()
            ?: return CapabilityResult.Unavailable("no exit recorded yet")
        val value = ExitInfoStore.fieldValue(latest, field)
            ?: return CapabilityResult.Failure("unknown field: $field")
        return CapabilityResult.Value(value, sensitive = false)
    }
}
