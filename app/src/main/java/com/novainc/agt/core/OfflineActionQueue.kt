package com.novainc.agt.core

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.novainc.agt.features.PreparedActionQueue
import com.novainc.agt.features.QueueEntry
import java.io.File

/**
 * The production [PreparedActionQueue]: one JSON file in the
 * features directory, written with the remediation crash-safe
 * pattern (tmp file in the same directory, flush, fd sync,
 * atomic rename, no direct-write fallback). A crash can lose the
 * newest write or leave a stale tmp file behind; it can never
 * leave a torn queue. Entries are capped: a queue that grows
 * past [MAX_ENTRIES] drops its oldest entries, because a queued
 * action's authority snapshot stales quickly and an unbounded
 * queue is a resource bug, not a backlog.
 */
class OfflineActionQueue(dir: File) : PreparedActionQueue {
    private val file = File(dir, "offline-queue.json")
    private val gson = Gson()
    private val lock = Any()

    override fun enqueue(entry: QueueEntry) {
        synchronized(lock) {
            val entries = read().toMutableList()
            entries.add(entry)
            while (entries.size > MAX_ENTRIES) entries.removeAt(0)
            write(entries)
        }
    }

    override fun entries(): List<QueueEntry> = synchronized(lock) { read() }

    override fun remove(id: String) {
        synchronized(lock) {
            val entries = read()
            if (entries.any { it.id == id }) {
                write(entries.filter { it.id != id })
            }
        }
    }

    private fun read(): List<QueueEntry> {
        if (!file.exists()) return emptyList()
        return try {
            val type = object : TypeToken<List<QueueEntry>>() {}.type
            gson.fromJson(file.readText(), type) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun write(entries: List<QueueEntry>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.outputStream().use { out ->
            out.write(gson.toJson(entries).toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            // The rename is the commit; without it nothing was
            // written. Remove the tmp so a later write starts
            // clean, and surface the failure to the caller.
            tmp.delete()
            throw IllegalStateException("offline queue write failed")
        }
    }

    companion object {
        const val MAX_ENTRIES = 64
    }
}
