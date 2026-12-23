package com.novainc.agt.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.File

/**
 * Per process CPU counters for telemetry, read from the
 * proc stat files. Counts and shares only: a caller
 * supplied label, the pid, total CPU ticks, and the share
 * of whole phone CPU since the previous sample. No
 * command lines, no file contents, no tokens, nothing
 * else leaves through here. The list is bounded and
 * sorted by share, so the heaviest process reads first.
 *
 * On Android the proc tree shows this app uid processes,
 * which is exactly the set worth counting: the app, the
 * tunnel, the desk and the deployment children. A pid
 * that cannot be read is simply absent from the list.
 */
object ProcessCpu {
    const val MAX_ROWS: Int = 32
    private val WHITESPACE = Regex("\\s+")

    data class Row(
        val label: String,
        val pid: Long,
        val cpuTicks: Long,
        val sharePercent: Double
    )

    /** User plus system ticks from one proc stat text.
     * Fields after the name: state is first, so user time
     * at field fourteen sits at index eleven and system
     * time at index twelve. Null when the text does not
     * parse. Pure and unit tested. */
    fun parseCpuTicks(statText: String): Long? {
        val close = statText.lastIndexOf(')')
        if (close < 0) return null
        val fields = statText.substring(close + 1).trim().split(WHITESPACE)
        if (fields.size < 13) return null
        val user = fields[11].toLongOrNull() ?: return null
        val system = fields[12].toLongOrNull() ?: return null
        return user + system
    }

    fun readCpuTicks(pid: Long, procRoot: File = File("/proc")): Long? {
        if (pid <= 0L) return null
        return try {
            parseCpuTicks(File(procRoot, "$pid/stat").readText())
        } catch (e: Exception) {
            null
        }
    }

    /** Whole phone CPU ticks from the proc stat summary
     * line, the denominator for shares. */
    fun readTotalTicks(procRoot: File = File("/proc")): Long? {
        return try {
            val line = File(procRoot, "stat").bufferedReader().use {
                it.readLine()
            } ?: return null
            CpuSampler.parseCpuLine(line)?.sum()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Stateful sampler. Each call reads the given labelled
     * pids, computes shares against the previous call, and
     * returns the bounded sorted rows. The first call has
     * no previous sample, so shares read zero and the tick
     * counts still land.
     */
    class Sampler {
        private var previousTicks: Map<Long, Long> = emptyMap()
        private var previousTotal: Long = 0L

        @Synchronized
        fun sample(
            labelledPids: List<Pair<String, Long>>,
            procRoot: File = File("/proc")
        ): List<Row> {
            val total = readTotalTicks(procRoot) ?: 0L
            val totalDelta = total - previousTotal
            val current = HashMap<Long, Long>()
            val rows = mutableListOf<Row>()
            val seen = HashSet<Long>()
            for ((label, pid) in labelledPids) {
                if (pid <= 0L || !seen.add(pid)) continue
                val ticks = readCpuTicks(pid, procRoot) ?: continue
                current[pid] = ticks
                val before = previousTicks[pid]
                val share = if (before != null && totalDelta > 0L) {
                    ((ticks - before).coerceAtLeast(0L).toDouble() /
                        totalDelta.toDouble() * 100.0).coerceIn(0.0, 100.0)
                } else {
                    0.0
                }
                rows.add(Row(label, pid, ticks, share))
            }
            previousTicks = current
            if (total > 0L) previousTotal = total
            return rows
                .sortedByDescending { it.sharePercent }
                .take(MAX_ROWS)
        }
    }

    fun rowsJson(rows: List<Row>): JsonArray {
        val array = JsonArray()
        for (row in rows) {
            array.add(JsonObject().apply {
                addProperty("label", row.label)
                addProperty("pid", row.pid)
                addProperty("cpuTicks", row.cpuTicks)
                addProperty(
                    "sharePercent",
                    Math.round(row.sharePercent * 100.0) / 100.0
                )
            })
        }
        return array
    }
}

/**
 * The deployments list inside the telemetry answer. The
 * domain reconciler reads this list to know which
 * addresses should exist, so every running row carries
 * id, name, port, status and slug, with the slug and
 * port repeated inside config for readers that look
 * there, plus a freshness time. An explicit empty list
 * means none running and is trusted as such. Counts stay
 * beside the list for older readers. No env values, no
 * secrets and no tokens ever ride in a row.
 */
object TelemetryDeployments {
    fun rowsJson(
        deployments: List<Deployment>,
        statusOf: (Deployment) -> String,
        slugOf: (Deployment) -> String,
        nowMs: Long
    ): JsonArray {
        val array = JsonArray()
        for (d in deployments) {
            if (d.deletedAt != null) continue
            val status = statusOf(d)
            if (status != "running") continue
            val slug = slugOf(d)
            array.add(JsonObject().apply {
                addProperty("id", d.id)
                addProperty("name", d.name)
                addProperty("port", d.port)
                addProperty("status", status)
                addProperty("slug", slug)
                add("config", JsonObject().apply {
                    addProperty("slug", slug)
                    addProperty("port", d.port)
                })
                addProperty("last_seen", nowMs)
                addProperty("lastSeen", nowMs)
            })
        }
        return array
    }
}
