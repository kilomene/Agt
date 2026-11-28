package com.novainc.agt.core

import java.io.File

/**
 * Per-agent and per-deployment resource quotas (remediation P0.9),
 * with every default in this one place. Android gives a non-root
 * app no cgroup control, so CPU and memory limits are cooperative
 * only; the quotas here are the enforceable ones: counts, bytes,
 * log size and snapshot count. Every limit is a var so tests can
 * inject small values and production code reads the same fields.
 */
object AgentQuotas {

    /** Max deployments one owner (one agent, or the phone owner
     * bucket) may hold at once. */
    var maxDeploymentsPerAgent: Int = 10

    /** Max deployments on the host in total, across all owners. */
    var maxTotalDeployments: Int = 50

    /** Max bytes for one bundle or git download, and for the
     * content extracted from it: 200 MB. */
    var maxDownloadBytes: Long = 200L * 1024 * 1024

    /** Log file cap: 1 MB, rotated to a single .1 backup. */
    var maxLogBytes: Long = 1L * 1024 * 1024

    /** Max snapshots kept per deployment; older ones are pruned. */
    var maxSnapshotsPerDeployment: Int = 5

    /** The owner stored on a row, Gson-tolerant like every other
     * stored-owner read: null or blank means the phone owner. */
    private fun ownerOf(d: Deployment): String {
        val raw: String? = d.owner
        return if (raw.isNullOrBlank()) "" else raw
    }

    /**
     * The deploy decision: a new deployment for [owner] is allowed
     * only while the owner's own count and the host total are both
     * under their caps. One agent at quota never changes another
     * agent's answer except through the shared total cap.
     */
    fun canDeploy(existing: List<Deployment>, owner: String): Boolean {
        if (existing.size >= maxTotalDeployments) return false
        val owned = existing.count { ownerOf(it) == owner }
        return owned < maxDeploymentsPerAgent
    }

    /** True when an accumulated byte count has passed the download
     * or extraction cap. */
    fun exceedsDownload(totalBytes: Long): Boolean = totalBytes > maxDownloadBytes

    /**
     * Rotate a log file that has grown past the cap: the current
     * file becomes the single .1 backup (any older backup is
     * replaced) and the next append starts a fresh file. Returns
     * true when a rotation happened. Pure File logic so tests can
     * run it on a temp directory.
     */
    fun rotateLogIfNeeded(file: File, capBytes: Long = maxLogBytes): Boolean {
        if (!file.exists() || file.length() <= capBytes) return false
        val backup = File(file.parentFile, file.name + ".1")
        backup.delete()
        if (!file.renameTo(backup)) {
            try {
                file.copyTo(backup, overwrite = true)
                file.delete()
            } catch (e: Exception) {
                return false
            }
        }
        return true
    }

    /**
     * The snapshot files beyond the per-deployment cap, oldest
     * first: exactly the files a prune should delete.
     */
    fun excessSnapshots(files: List<File>, cap: Int = maxSnapshotsPerDeployment): List<File> {
        if (files.size <= cap) return emptyList()
        return files.sortedBy { it.lastModified() }.take(files.size - cap)
    }
}
