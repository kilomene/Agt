package com.novainc.agt.features

/**
 * The offline action queue (GRAMMAR-GEN2 section 7). An action
 * carrying the queueWhenOnline modifier, prepared while the
 * device is offline, is stored as one of these entries: the owner,
 * the prepared fingerprint and the exact field and item snapshots
 * it was prepared against. Nothing else is needed, because
 * draining re-derives the action from the currently active spec
 * and lets execution-time revalidation decide whether it may
 * still run: a revoked action drains as a refusal and is dropped,
 * never retried forever and never run on stale authority.
 */
data class QueueEntry(
    val id: String,
    val featureId: String,
    val fingerprint: String,
    val fieldSnapshot: Map<String, String>,
    val itemSnapshot: Map<String, String>,
    val queuedAt: Long
)

/** Storage for [QueueEntry] records. The production
 * implementation is an atomic file in the core package, following
 * the remediation persistence pattern (tmp file, flush, sync,
 * rename). */
interface PreparedActionQueue {
    fun enqueue(entry: QueueEntry)
    fun entries(): List<QueueEntry>
    fun remove(id: String)
}
