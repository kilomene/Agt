package com.novainc.agt.installs

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.util.UUID

/**
 * The install progress store (deploy platform, item 20): the
 * records InstallProgress defines, kept in one JSON file
 * beside the app's other state (files/agt/install-progress
 * .json). The three install paths report through it as an
 * [InstallProgressSink]; the install_progress job reads it.
 *
 * Two disciplines govern this class. First, it is
 * observational, never load bearing: every public method
 * swallows its own failures whole, because a progress write
 * that threw would fail an install that had in fact landed,
 * and a progress read that threw would fail a job that only
 * wanted to look. Second, it follows the house store
 * pattern: one lock, Gson tolerant reads (a missing or
 * damaged file reads as no installs), and atomic writes
 * (write a temp file, rename it over the real one).
 *
 * Byte progress is the hot path (a download reports per
 * chunk), so byte updates land in memory on every call and
 * reach the file throttled: at most one write per record per
 * [BYTE_PERSIST_MS], or at once when the byte count reaches
 * the total. Every other transition persists immediately, so
 * a process death mid install loses at most a few hundred
 * milliseconds of byte counts, never a stage.
 *
 * A record found still running when the store is opened did
 * not survive whatever ended the last process: the store
 * closes it as interrupted at construction, at its last
 * recorded update time, rather than letting a ghost install
 * read as live forever.
 */
class InstallProgressStore(private val file: File) : InstallProgressSink {

    private val gson = Gson()
    private val lock = Any()
    private var records: MutableList<InstallRecord>? = null
    private val lastBytePersist = mutableMapOf<String, Long>()

    private fun loadLocked(): MutableList<InstallRecord> {
        records?.let { return it }
        val loaded: MutableList<InstallRecord> = try {
            if (!file.exists()) {
                mutableListOf()
            } else {
                val type = object : TypeToken<MutableList<InstallRecord>>() {}.type
                gson.fromJson(file.readText(), type) ?: mutableListOf()
            }
        } catch (e: Exception) {
            mutableListOf()
        }
        var changed = false
        val closed = loaded.map { r ->
            if (InstallProgress.storedStatus(r) ==
                InstallProgress.STATUS_RUNNING
            ) {
                changed = true
                InstallProgress.withInterrupted(r)
            } else {
                r
            }
        }
        val kept = InstallProgress.pruned(closed).toMutableList()
        records = kept
        if (changed || kept.size != loaded.size) writeLocked()
        return kept
    }

    private fun writeLocked() {
        try {
            file.parentFile?.mkdirs()
            val text = gson.toJson(records ?: mutableListOf<InstallRecord>())
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        } catch (e: Exception) {
            // Observational: a failed progress write is dropped,
            // never propagated into the install it describes.
        }
    }

    private fun update(
        id: String, persist: Boolean = true,
        f: (InstallRecord) -> InstallRecord
    ) {
        if (id.isBlank()) return
        try {
            synchronized(lock) {
                val list = loadLocked()
                val i = list.indexOfFirst { it.id == id }
                if (i < 0) return
                val updated = f(list[i])
                if (updated !== list[i]) {
                    list[i] = updated
                    if (persist) writeLocked()
                }
            }
        } catch (e: Exception) {
            // See writeLocked: progress never fails its caller.
        }
    }

    // ---- the sink ------------------------------------------------

    override fun begin(
        kind: String, target: String, label: String,
        stages: List<String>, source: String
    ): String {
        return try {
            val id = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            synchronized(lock) {
                val list = loadLocked()
                list.add(
                    0,
                    InstallProgress.beginRecord(
                        id, kind, target, label, stages, source, now
                    )
                )
                val kept = InstallProgress.pruned(list)
                list.clear()
                list.addAll(kept)
                writeLocked()
            }
            id
        } catch (e: Exception) {
            ""
        }
    }

    override fun describe(id: String, target: String, label: String) {
        update(id) { InstallProgress.withDescribed(it, target, label) }
    }

    override fun stageStart(id: String, stage: String) {
        update(id) {
            InstallProgress.withStageStart(it, stage, System.currentTimeMillis())
        }
    }

    override fun stageBytes(
        id: String, stage: String, doneBytes: Long, totalBytes: Long
    ) {
        if (id.isBlank()) return
        val now = System.currentTimeMillis()
        val last = lastBytePersist[id] ?: 0L
        val complete = totalBytes > 0 && doneBytes >= totalBytes
        val persist = complete || now - last >= BYTE_PERSIST_MS
        if (persist) lastBytePersist[id] = now
        update(id, persist = persist) {
            InstallProgress.withStageBytes(it, stage, doneBytes, totalBytes, now)
        }
    }

    override fun stageDone(id: String, stage: String) {
        update(id) {
            InstallProgress.withStageDone(it, stage, System.currentTimeMillis())
        }
    }

    override fun finish(id: String) {
        update(id) { InstallProgress.withFinished(it, System.currentTimeMillis()) }
        lastBytePersist.remove(id)
    }

    override fun fail(id: String, stage: String, reason: String) {
        update(id) {
            InstallProgress.withFailed(it, stage, reason, System.currentTimeMillis())
        }
        lastBytePersist.remove(id)
    }

    // ---- the read side (the install_progress job) ----------------

    /** Every retained record, in the job's read order. A
     * damaged file reads as no installs, never as an error. */
    fun list(): List<InstallRecord> {
        return try {
            synchronized(lock) { InstallProgress.sortedForRead(loadLocked()) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun get(id: String): InstallRecord? {
        return try {
            synchronized(lock) { loadLocked().firstOrNull { it.id == id } }
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        /** The byte persist throttle: progress writes are
         * observational, and a large download reports often
         * enough that writing the file per chunk would cost
         * more than the information is worth. */
        const val BYTE_PERSIST_MS = 250L
    }
}
