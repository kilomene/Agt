package com.novainc.agt.features

import com.google.gson.JsonObject
import com.novainc.agt.agent.JobEngine
import java.io.File
import java.security.MessageDigest

/**
 * The append-only FeatureHost action log.
 *
 * One canonical-JSON object per line: when an action started, which
 * feature and action type it was, the SHA-256 hash of each parameter
 * value (never the value), and how it ended. Capability results are
 * never written here at all, hashed or otherwise: a sensitive result
 * (a watch or desktop link) leaves no trace in this file, and a
 * non-sensitive result is represented only by the outcome word.
 *
 * An action whose "started" entry has no terminal entry by the next
 * service start is reconciled by [reconcileOnStart] as
 * "interrupted, outcome unknown". Interrupted mutations are never
 * retried automatically; the log entry is the whole handling.
 *
 * The log never breaks execution: write failures are swallowed, and
 * reads tolerate torn or malformed lines.
 */
class ActionLog(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val lock = Any()

    /** Record that an action started. [params] are raw values; only
     * their hashes reach the file. */
    fun started(featureId: String, actionType: String, params: Map<String, String>) {
        append(entry(featureId, actionType, params, "started", null))
    }

    /** Record a successful end. [detail] must never carry a
     * capability result; for capability.invoke pass null. */
    fun completed(featureId: String, actionType: String, detail: String? = null) {
        append(entry(featureId, actionType, emptyMap(), "completed", detail))
    }

    /** Record a failed end, with a non-sensitive reason. */
    fun failed(featureId: String, actionType: String, reason: String) {
        append(entry(featureId, actionType, emptyMap(), "failed", reason.take(200)))
    }

    /**
     * Startup reconciliation: every started entry with no later
     * terminal entry for the same feature and action gets an
     * "interrupted" entry appended. Returns how many were
     * reconciled. Never throws.
     */
    fun reconcileOnStart(): Int {
        val lines = synchronized(lock) { readLines() }
        val open = mutableListOf<JsonObject>()
        for (line in lines) {
            val obj = parse(line) ?: continue
            val phase = obj.get("phase")?.takeIf {
                it.isJsonPrimitive && it.asJsonPrimitive.isString
            }?.asString ?: continue
            when (phase) {
                "started" -> open.add(obj)
                "completed", "failed", "interrupted" -> {
                    val idx = open.indexOfFirst {
                        it.get("feature")?.asString == obj.get("feature")?.asString &&
                            it.get("action")?.asString == obj.get("action")?.asString
                    }
                    if (idx >= 0) open.removeAt(idx)
                }
            }
        }
        var count = 0
        for (obj in open) {
            val feature = obj.get("feature")?.asString ?: continue
            val action = obj.get("action")?.asString ?: continue
            append(
                entry(feature, action, emptyMap(), "interrupted", "outcome unknown")
            )
            count++
        }
        return count
    }

    /** All log lines, oldest first. Read paths never throw. */
    fun readLines(): List<String> = try {
        if (file.isFile) file.readLines(Charsets.UTF_8) else emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    private fun entry(
        featureId: String,
        actionType: String,
        params: Map<String, String>,
        phase: String,
        detail: String?
    ): JsonObject {
        val obj = JsonObject()
        obj.addProperty("ts", clock())
        obj.addProperty("feature", featureId)
        obj.addProperty("action", actionType)
        if (params.isNotEmpty()) {
            val hashed = JsonObject()
            for ((k, v) in params) hashed.addProperty(k, sha256Hex(v))
            obj.add("params", hashed)
        }
        obj.addProperty("phase", phase)
        if (detail != null) obj.addProperty("detail", detail)
        return obj
    }

    private fun append(obj: JsonObject) {
        synchronized(lock) {
            try {
                file.parentFile?.mkdirs()
                file.appendText(
                    JobEngine.canonicalJson(obj) + "\n", Charsets.UTF_8
                )
            } catch (e: Exception) {
                // The log is bookkeeping; it never breaks an action.
            }
        }
    }

    private fun parse(line: String): JsonObject? = try {
        com.google.gson.JsonParser.parseString(line)
            .takeIf { it.isJsonObject }?.asJsonObject
    } catch (e: Exception) {
        null
    }

    companion object {
        fun sha256Hex(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }
    }
}
