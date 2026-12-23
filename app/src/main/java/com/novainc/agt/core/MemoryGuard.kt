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
    private val WHITESPACE = Regex("\\s+")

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
        val byPid = procs.associateBy { it.pid }
        val byParent = procs.groupBy { it.ppid }
        val seen = HashSet<Long>()
        var total = 0L
        val stack = ArrayDeque<Long>()
        stack.add(rootPid)
        while (stack.isNotEmpty()) {
            val pid = stack.removeLast()
            if (!seen.add(pid)) continue
            val entry = byPid[pid]
            if (entry != null) total += entry.rssBytes
            byParent[pid]?.forEach { stack.add(it.pid) }
        }
        return total
    }

    /**
     * Parse one proc stat line. Resident pages ride in
     * the same line, so the scan reads one small file per
     * process instead of stat plus status for every pid.
     * Bad lines return null and never fail the scan.
     */
    /** Tree totals for many roots from one pair of
     * maps. Relief measured six deployments by rebuilding
     * both maps six times from the same snapshot. */
    fun treeRssBytesByRoot(
        rootPids: Collection<Long>,
        procs: List<ProcEntry>
    ): Map<Long, Long> {
        val byPid = procs.associateBy { it.pid }
        val byParent = procs.groupBy { it.ppid }
        return rootPids.distinct().filter { it > 0 }
            .associateWith { rootPid ->
                val seen = HashSet<Long>()
                var total = 0L
                val stack = ArrayDeque<Long>()
                stack.add(rootPid)
                while (stack.isNotEmpty()) {
                    val pid = stack.removeLast()
                    if (!seen.add(pid)) continue
                    byPid[pid]?.let { total += it.rssBytes }
                    byParent[pid]?.forEach { stack.add(it.pid) }
                }
                total
            }
    }

    fun parseStat(
        pid: Long,
        stat: String,
        pageBytes: Long = 4096L
    ): ProcEntry? {
        val open = stat.indexOf('(')
        val close = stat.lastIndexOf(')')
        if (pid <= 0L || open < 0 || close <= open) return null
        val comm = stat.substring(open + 1, close)
        val rest = stat.substring(close + 1).trim()
            .split(WHITESPACE)
        val ppid = rest.getOrNull(1)?.toLongOrNull() ?: return null
        val rssPages = rest.getOrNull(21)?.toLongOrNull() ?: 0L
        val rss = if (rssPages > 0L && pageBytes > 0L) {
            rssPages * pageBytes
        } else {
            0L
        }
        return ProcEntry(pid, ppid, rss, comm)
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
                parseStat(pid, File(dir, "stat").readText())
                    ?.let { out.add(it) }
            } catch (e: Exception) {
            }
        }
        return out
    }

    fun memoryTruth(): MemoryTruth = memoryTruth(readProcs())

    /** Memory truth against a process snapshot the caller
     * already holds, so one tick can pin and report from
     * a single proc scan instead of scanning twice. */
    fun memoryTruth(procs: List<ProcEntry>): MemoryTruth {
        val base = try {
            parseMeminfo(File("/proc/meminfo").readText())
        } catch (e: Exception) {
            MemoryTruth()
        }
        val (count, bytes) = browserStats(procs)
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

    /** Su homes in probe order. On the rooted owner phone
     * su lives only under the ramdisk and is not on PATH,
     * so a bare name alone would fail after install. */
    val SU_CANDIDATES = listOf(
        "su", "/system/bin/su", "/system/xbin/su",
        "/sbin/su", "/debug_ramdisk/su"
    )

    fun chooseSu(exists: (String) -> Boolean): String =
        SU_CANDIDATES.firstOrNull { exists(it) } ?: "su"

    /** Critical roots plus every descendant, so desktop
     * children under the XFCE launcher get pinned too.
     * Browser subtrees stay unpinned on purpose. Chromium
     * remains killable and sheds first under pressure. */
    fun expandCriticalPids(
        roots: List<Long>, procs: List<ProcEntry>
    ): List<Long> {
        val byPid = procs.associateBy { it.pid }
        val byParent = procs.groupBy { it.ppid }
        val out = LinkedHashSet<Long>()
        val stack = ArrayDeque<Long>()
        roots.filter { it > 0 }.forEach { stack.add(it) }
        while (stack.isNotEmpty()) {
            val pid = stack.removeLast()
            if (pid in out) continue
            val entry = byPid[pid]
            if (entry != null && isBrowserComm(entry.comm)) {
                continue
            }
            out.add(pid)
            byParent[pid]?.forEach { stack.add(it.pid) }
        }
        return out.toList()
    }

    fun allPinned(
        pids: List<Long>, scoreOf: (Long) -> Int?
    ): Boolean {
        val wanted = pids.distinct().filter { it > 0 }
        return wanted.isNotEmpty() && wanted.all {
            val score = scoreOf(it)
            score != null && score <= PIN_SCORE
        }
    }

    /** Pin through the su road. AGT holds a Magisk grant,
     * so su answers without a prompt once granted. Every
     * failure is reported plainly and nothing is killed. */
    fun pinSelfAndCritical(criticalPids: List<Long>): PinResult =
        pinSelfAndCritical(criticalPids, readProcs())

    /** Pin against a process snapshot the caller already
     * holds. The snapshot decides descendant expansion
     * only. Score reads and any su write still read and
     * write the live proc files, exactly as before. */
    fun pinSelfAndCritical(
        criticalPids: List<Long>, procs: List<ProcEntry>
    ): PinResult {
        val self = android.os.Process.myPid().toLong()
        val expanded = expandCriticalPids(criticalPids, procs)
        val pids = (listOf(self) + expanded).distinct()
        val before = readScore(self)
        val unpinned = pids.filter {
            val score = readScore(it)
            score == null || score > PIN_SCORE
        }
        ResidualCounters.record(
            "watchdog.pinCheck", count = pids.size.toLong()
        )
        ResidualCounters.record(
            "watchdog.pinWrite", count = unpinned.size.toLong()
        )
        if (unpinned.isEmpty()) {
            return PinResult(
                attempted = false, selfScore = before,
                pinnedCount = pids.size,
                detail = "already pinned"
            )
        }
        return try {
            val su = chooseSu { File(it).exists() }
            val proc = ProcessBuilder(
                su, "-c", pinCommand(unpinned)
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
