package com.novainc.agt.core

import java.io.File

/** Memory killer guard and kill detection.
 *
 * Root is permission, not memory. This guard uses the
 * Magisk grant AGT already holds to pin AGT and its
 * critical children outside the low memory killer reach,
 * then reads the score back so the claim is proven, never
 * assumed. It never kills anything. The RAM reliever law
 * stands strict: AGT, its tunnel, desk, dashboard, intake
 * and shell are never shed. Browser work sheds first.
 */
object MemoryGuard {
    const val PIN_SCORE = -1000

    data class ProcEntry(
        val pid: Long, val ppid: Long,
        val rssBytes: Long, val comm: String
    )

    data class MemoryTruth(
        val memAvailableBytes: Long = 0L,
        val swapUsedBytes: Long = 0L,
        val swapTotalBytes: Long = 0L,
        val browserCount: Int = 0,
        val browserBytes: Long = 0L
    )

    data class PinResult(
        val attempted: Boolean,
        val selfScore: Int? = null,
        val pinnedCount: Int = 0,
        val detail: String = ""
    )

    fun parseMeminfo(text: String): MemoryTruth {
        fun kb(name: String): Long {
            for (line in text.lineSequence()) {
                if (line.startsWith(name + ":")) {
                    val n = line.filter { it.isDigit() }
                        .toLongOrNull() ?: 0L
                    return n * 1024L
                }
            }
            return 0L
        }
        val swapTotal = kb("SwapTotal")
        val swapFree = kb("SwapFree")
        return MemoryTruth(
            memAvailableBytes = kb("MemAvailable"),
            swapUsedBytes = (swapTotal - swapFree)
                .coerceAtLeast(0L),
            swapTotalBytes = swapTotal
        )
    }

    fun isBrowserComm(comm: String): Boolean {
        val c = comm.lowercase()
        return c.contains("agt-browser") ||
            c.contains("chromium") ||
            c == "chrome" || c.startsWith("chrome_")
    }

    fun browserStats(procs: List<ProcEntry>): Pair<Int, Long> {
        val browsers = procs.filter { isBrowserComm(it.comm) }
        return browsers.size to browsers.sumOf { it.rssBytes }
    }

    /** Whole process tree memory under one root pid, so
     * Chromium children living inside watch and desktop
     * loads are counted where they belong. */
    fun treeRssBytes(rootPid: Long, procs: List<ProcEntry>): Long {
        if (rootPid <= 0) return 0L
        val byParent = procs.groupBy { it.ppid }
        val seen = HashSet<Long>()
        var total = 0L
        val stack = ArrayDeque<Long>()
        stack.add(rootPid)
        while (stack.isNotEmpty()) {
            val pid = stack.removeLast()
            if (!seen.add(pid)) continue
            val entry = procs.firstOrNull { it.pid == pid }
            if (entry != null) total += entry.rssBytes
            byParent[pid]?.forEach { stack.add(it.pid) }
        }
        return total
    }

    fun readProcs(): List<ProcEntry> {
        val out = mutableListOf<ProcEntry>()
        val root = File("/proc")
        val dirs = try { root.listFiles() } catch (e: Exception) {
            null
        } ?: return out
        for (dir in dirs) {
            val pid = dir.name.toLongOrNull() ?: continue
            try {
                val stat = File(dir, "stat").readText()
                val close = stat.lastIndexOf(')')
                if (close < 0) continue
                val comm = stat.substring(
                    stat.indexOf('(') + 1, close
                )
                val rest = stat.substring(close + 2)
                    .trim().split(Regex("\\s+"))
                val ppid = rest.getOrNull(1)?.toLongOrNull() ?: 0L
                var rss = 0L
                for (line in File(dir, "status").readLines()) {
                    if (line.startsWith("VmRSS:")) {
                        rss = (line.filter { it.isDigit() }
                            .toLongOrNull() ?: 0L) * 1024L
                        break
                    }
                }
                out.add(ProcEntry(pid, ppid, rss, comm))
            } catch (e: Exception) {
            }
        }
        return out
    }

    fun memoryTruth(): MemoryTruth {
        val base = try {
            parseMeminfo(File("/proc/meminfo").readText())
        } catch (e: Exception) {
            MemoryTruth()
        }
        val (count, bytes) = browserStats(readProcs())
        return base.copy(browserCount = count, browserBytes = bytes)
    }

    fun pinCommand(pids: List<Long>): String =
        pids.distinct().filter { it > 0 }.joinToString("; ") {
            "echo " + PIN_SCORE +
                " > /proc/" + it + "/oom_score_adj 2>/dev/null"
        }

    fun readScore(pid: Long): Int? = try {
        File("/proc/" + pid + "/oom_score_adj")
            .readText().trim().toIntOrNull()
    } catch (e: Exception) {
        null
    }

    /** Pin through the su road. AGT holds a Magisk grant,
     * so su answers without a prompt once granted. Every
     * failure is reported plainly and nothing is killed. */
    fun pinSelfAndCritical(criticalPids: List<Long>): PinResult {
        val self = android.os.Process.myPid().toLong()
        val before = readScore(self)
        if (before != null && before <= PIN_SCORE) {
            return PinResult(
                attempted = false, selfScore = before,
                pinnedCount = 1, detail = "already pinned"
            )
        }
        val pids = (listOf(self) + criticalPids).distinct()
        return try {
            val proc = ProcessBuilder(
                "su", "-c", pinCommand(pids)
            ).redirectErrorStream(true).start()
            val finished = proc.waitFor(
                10, java.util.concurrent.TimeUnit.SECONDS
            )
            if (!finished) proc.destroyForcibly()
            val after = readScore(self)
            val pinned = pids.count {
                (readScore(it) ?: 0) <= PIN_SCORE
            }
            PinResult(
                attempted = true, selfScore = after,
                pinnedCount = pinned,
                detail = if (after != null && after <= PIN_SCORE) {
                    "pin readback proven"
                } else {
                    "pin readback not proven, score " +
                        (after?.toString() ?: "unknown")
                }
            )
        } catch (e: Exception) {
            PinResult(
                attempted = true, selfScore = readScore(self),
                detail = "su road failed: " +
                    (e.message ?: "unknown")
            )
        }
    }
}
