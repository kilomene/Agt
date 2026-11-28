package com.novainc.agt.features

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.File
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

/** One recorded process exit. */
data class ExitRecord(
    val timestampMs: Long,
    val reason: Int,
    val reasonName: String,
    val description: String?,
    val processName: String?,
    val importance: Int,
    val signal: Int?,
    val pssKb: Long?,
    val rssKb: Long?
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
     * Record the exits in [records] that are newer than the stored
     * watermark, appending them to the report file (capped at the
     * newest [MAX_REPORT_LINES]) and advancing the watermark to the
     * newest timestamp seen. Returns the records that were new. A
     * missing watermark is the first run ever: everything retained
     * is new, so the first start after the capability lands reports
     * the backlog of recent deaths, not just the next one.
     */
    fun recordNew(records: List<ExitRecord>): List<ExitRecord> {
        if (records.isEmpty()) return emptyList()
        val watermark = if (watermarkFile.exists())
            watermarkFile.readText().trim().toLongOrNull() else null
        val fresh = selectNew(records, watermark)
        if (fresh.isNotEmpty()) {
            val lines = if (reportsFile.exists())
                reportsFile.readLines().filter { it.isNotBlank() } else emptyList()
            val all = (lines + fresh.map { toLine(it) }).takeLast(MAX_REPORT_LINES)
            reportsFile.writeText(all.joinToString("\n") + "\n")
        }
        val newest = records.maxOf { it.timestampMs }
        if (watermark == null || newest > watermark) {
            watermarkFile.writeText(newest.toString())
        }
        return fresh
    }

    companion object {
        const val REPORTS_FILE = "exit-reports.jsonl"
        const val WATERMARK_FILE = "exit-watch-watermark.txt"
        const val MAX_REPORT_LINES = 200

        private val gson = Gson()

        /** Records strictly newer than the watermark, oldest first.
         * A null watermark selects everything (first run). */
        fun selectNew(records: List<ExitRecord>, watermarkMs: Long?): List<ExitRecord> {
            val sorted = records.sortedBy { it.timestampMs }
            return if (watermarkMs == null) sorted
            else sorted.filter { it.timestampMs > watermarkMs }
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
                rssKb = long("rssKb")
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
 * signal, at, process, importance, description, or count (the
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
