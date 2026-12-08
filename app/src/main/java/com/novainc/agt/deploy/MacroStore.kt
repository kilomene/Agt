package com.novainc.agt.deploy

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.novainc.agt.core.AgentQuotas
import com.novainc.agt.core.AgtStore
import java.io.File

/**
 * The macro store (deploy platform, item 31): the macro
 * records in files/agt/macros.json beside the app's other
 * state, and each macro's run log beside it as
 * files/agt/macro-log-<id>.txt, the logFileFor discipline.
 *
 * A file of its own rather than methods on AgtStore, the
 * DashboardStore precedent: the store is exercised directly
 * in tests with no Android Context in the way. Reads are
 * Gson tolerant in the established way: a missing file reads
 * as no macros, and a damaged file reads as no macros rather
 * than failing, because a pad with a corrupt definition file
 * must come up empty, never crash the runtime that owns it.
 * Writes are atomic: the new JSON lands in a sibling temp
 * file and renames over the old one, so a kill mid write
 * leaves either the old records or the new ones, never half
 * of either. Loads and saves both take the one lock, and the
 * service above this store is the single writer, the same
 * shape as AgtStore's groups discipline.
 */
class MacroStore(private val dir: File) {

    private val gson = Gson()
    private val lock = Any()
    private val macrosFile = File(dir, "macros.json")

    fun load(): List<Macro> = synchronized(lock) { loadLocked() }

    private fun loadLocked(): List<Macro> {
        if (!macrosFile.exists()) return emptyList()
        return try {
            val type = object : TypeToken<MutableList<Macro>>() {}.type
            val parsed: MutableList<Macro>? =
                gson.fromJson(macrosFile.readText(), type)
            parsed ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Persist the whole record list, atomically (temp file
     * plus rename, see saveLocked). */
    fun save(list: List<Macro>) = synchronized(lock) { saveLocked(list) }

    private fun saveLocked(list: List<Macro>) {
        dir.mkdirs()
        val tmp = File(dir, "macros.json.tmp")
        tmp.writeText(gson.toJson(list))
        if (!tmp.renameTo(macrosFile)) {
            // The rename is the atomic step; where a filesystem
            // refuses it, fall back to a plain write rather
            // than losing the records, and clear the temp.
            macrosFile.writeText(gson.toJson(list))
            tmp.delete()
        }
    }

    /** The run log file for one macro, under the same safe id
     * discipline as every other id that becomes a path
     * segment (AgtStore.requireSafeId runs before any path is
     * built). The log lives beside macros.json, so a macro's
     * whole footprint is in this one directory. */
    fun runLogFile(macroId: String): File {
        AgtStore.requireSafeId(macroId)
        return File(dir, "macro-log-$macroId.txt")
    }

    /** Append one run's captured record to the macro's run
     * log, rotating the file first when it has grown past the
     * shared log cap (AgentQuotas), so run logs stay bounded
     * exactly like deployment logs. */
    fun appendRunLog(macroId: String, text: String) {
        synchronized(lock) {
            try {
                dir.mkdirs()
                val file = runLogFile(macroId)
                AgentQuotas.rotateLogIfNeeded(file)
                file.appendText(text)
            } catch (e: Exception) {
                // A log write that fails must never fail the
                // run it records: the job result still carries
                // the exit code and the output tail.
            }
        }
    }

    /** The tail of a macro's run log, the most recent
     * [maxChars] characters; empty when no run was ever
     * recorded. */
    fun readRunLogTail(macroId: String, maxChars: Int = 200_000): String {
        val file = try {
            runLogFile(macroId)
        } catch (e: Exception) {
            return ""
        }
        if (!file.exists()) return ""
        val text = try {
            file.readText()
        } catch (e: Exception) {
            return ""
        }
        return if (text.length > maxChars) text.takeLast(maxChars) else text
    }

    /** Delete a macro's run log with its record: a hard delete
     * leaves nothing of the macro behind, log included. */
    fun deleteRunLog(macroId: String) {
        synchronized(lock) {
            try {
                val file = runLogFile(macroId)
                file.delete()
                File(dir, file.name + ".1").delete()
            } catch (e: Exception) {
            }
        }
    }
}
