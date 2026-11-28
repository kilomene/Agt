package com.novainc.agt.core

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File

/**
 * Persisted display orders for lists (grammar generation 2):
 * list key to ordered row ids. Used by spec lists with move or
 * drag actions and by the native Deploy list, whose key is
 * "native:deployments". Writes are atomic (tmp file, flush,
 * fd.sync, rename) and never fall back to a non-atomic write: a
 * failed write keeps the previous order rather than risking a
 * truncated file.
 */
class OrderStore(dir: File) {

    private val file = File(dir, "list-orders.json")
    private val gson = Gson()
    private val lock = Any()

    fun order(key: String): List<String> = synchronized(lock) {
        readAll()[key] ?: emptyList()
    }

    fun setOrder(key: String, ids: List<String>) {
        synchronized(lock) {
            val all = readAll().toMutableMap()
            all[key] = ids
            writeAll(all)
        }
    }

    private fun readAll(): Map<String, List<String>> {
        return try {
            if (!file.exists()) return emptyMap()
            val text = file.readText()
            if (text.isBlank()) return emptyMap()
            val type = object : TypeToken<Map<String, List<String>>>() {}.type
            gson.fromJson<Map<String, List<String>>>(text, type) ?: emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun writeAll(all: Map<String, List<String>>) {
        val dir = file.parentFile ?: return
        if (!dir.exists()) dir.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        val json = gson.toJson(all)
        tmp.outputStream().use { out ->
            out.write(json.toByteArray(Charsets.UTF_8))
            out.flush()
            try { out.fd.sync() } catch (e: Exception) { }
        }
        if (!tmp.renameTo(file)) {
            // No fallback: a failed rename leaves the previous
            // order intact, which is always safe.
            tmp.delete()
        }
    }
}
