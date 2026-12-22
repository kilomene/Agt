package com.novainc.agt.legs

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/**
 * Durable per deployment log upload offsets.
 *
 * The offset alone is not enough to trust across a restart: the
 * log file may have rotated, been truncated, or been rewritten
 * while the process was dead, and an offset into a different
 * generation of the file would skip lines or ship them twice.
 * Each entry therefore records the identity of the file
 * generation the offset belongs to: the inode when the platform
 * reports one, a hash of the file head, and a hash of the bytes
 * ending exactly at the offset. Appends keep all three stable.
 * Rotation changes the inode and moves the old generation to
 * the backup name, truncation shrinks the size below the
 * offset, and a rewrite in place breaks the head or tail hash.
 *
 * The state file is small, one entry per deployment, and every
 * write is atomic: a temp file beside the target, flushed to
 * disk, then renamed over it. A torn or corrupt state file
 * reads as empty, which the syncer answers with its first seen
 * tail policy, so the worst case is a bounded tail reship,
 * never a whole log.
 */
class LogOffsetStore(private val stateFile: File) {

    /** One deployment offset and the file identity it belongs to. */
    data class Entry(
        val offset: Long,
        val inode: Long?,
        val headLen: Int,
        val headHash: String,
        val tailLen: Int,
        val tailHash: String,
        val size: Long,
        val mtimeMs: Long
    )

    private val gson = Gson()
    private val entries = LinkedHashMap<String, Entry>()
    private var loaded = false

    @Synchronized
    fun entry(deploymentId: String): Entry? {
        loadLocked()
        return entries[deploymentId]
    }

    /**
     * Record [offset] as shipped for [deploymentId], with the
     * identity read from [file] as it stands now, and persist.
     * Call only after the upload of those bytes succeeded.
     */
    @Synchronized
    fun record(deploymentId: String, file: File, offset: Long) {
        loadLocked()
        entries[deploymentId] = identityOf(file, offset)
        persistLocked()
    }

    @Synchronized
    fun forget(deploymentId: String) {
        loadLocked()
        if (entries.remove(deploymentId) != null) persistLocked()
    }

    /** Drop entries for deployments that no longer exist, so
     * the state file stays bounded by the live set. */
    @Synchronized
    fun retain(liveIds: Set<String>) {
        loadLocked()
        val before = entries.size
        entries.keys.retainAll(liveIds)
        if (entries.size != before) persistLocked()
    }

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        try {
            if (!stateFile.exists()) return
            val root = JsonParser.parseString(stateFile.readText())
            if (!root.isJsonObject) return
            val map = root.asJsonObject.get("entries")
                ?.takeIf { it.isJsonObject }?.asJsonObject ?: return
            for ((id, value) in map.entrySet()) {
                if (!value.isJsonObject) continue
                val o = value.asJsonObject
                fun longField(name: String): Long? =
                    o.get(name)?.takeIf { it.isJsonPrimitive }?.asLong
                fun stringField(name: String): String? =
                    o.get(name)?.takeIf { it.isJsonPrimitive }?.asString
                val offset = longField("offset") ?: continue
                entries[id] = Entry(
                    offset = offset,
                    inode = longField("inode"),
                    headLen = (longField("headLen") ?: 0L).toInt(),
                    headHash = stringField("headHash") ?: "",
                    tailLen = (longField("tailLen") ?: 0L).toInt(),
                    tailHash = stringField("tailHash") ?: "",
                    size = longField("size") ?: 0L,
                    mtimeMs = longField("mtimeMs") ?: 0L
                )
            }
        } catch (e: Exception) {
            entries.clear()
        }
    }

    private fun persistLocked() {
        try {
            stateFile.parentFile?.mkdirs()
            val map = JsonObject()
            for ((id, e) in entries) {
                map.add(id, JsonObject().apply {
                    addProperty("offset", e.offset)
                    e.inode?.let { addProperty("inode", it) }
                    addProperty("headLen", e.headLen)
                    addProperty("headHash", e.headHash)
                    addProperty("tailLen", e.tailLen)
                    addProperty("tailHash", e.tailHash)
                    addProperty("size", e.size)
                    addProperty("mtimeMs", e.mtimeMs)
                })
            }
            val root = JsonObject().apply {
                addProperty("version", 1)
                add("entries", map)
            }
            val tmp = File(stateFile.parentFile, stateFile.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                out.write(gson.toJson(root).toByteArray(Charsets.UTF_8))
                out.flush()
                out.channel.force(true)
            }
            if (!tmp.renameTo(stateFile)) {
                stateFile.writeText(gson.toJson(root))
                tmp.delete()
            }
        } catch (e: Exception) {
            // Persistence failure degrades to the old in memory
            // behaviour for this entry. The next restart reships
            // a bounded tail instead of losing lines, and the
            // upload itself already landed.
        }
    }

    companion object {
        /** Bytes of head and tail anchor hashed per entry. */
        const val ANCHOR_BYTES = 512

        /** Identity of [file] as the generation [offset] indexes. */
        fun identityOf(file: File, offset: Long): Entry {
            val size = if (file.exists()) file.length() else 0L
            val headLen = minOf(ANCHOR_BYTES.toLong(), size).toInt()
            val tailLen = minOf(ANCHOR_BYTES.toLong(), offset).toInt()
            return Entry(
                offset = offset,
                inode = inodeOf(file),
                headLen = headLen,
                headHash = hashRange(file, 0L, headLen),
                tailLen = tailLen,
                tailHash = hashRange(file, offset - tailLen, tailLen),
                size = size,
                mtimeMs = if (file.exists()) file.lastModified() else 0L
            )
        }

        /**
         * True when [file] is still the generation [entry]
         * describes and the entry offset is readable in it:
         * same inode when both are known, head bytes unchanged,
         * and the bytes ending at the offset unchanged. Growth
         * past the offset is expected and allowed.
         */
        fun matches(entry: Entry, file: File): Boolean {
            if (!file.exists()) return false
            val size = file.length()
            if (size < entry.offset) return false
            if (size < entry.headLen) return false
            val inode = inodeOf(file)
            if (entry.inode != null && inode != null &&
                entry.inode != inode
            ) {
                return false
            }
            if (hashRange(file, 0L, entry.headLen) != entry.headHash) {
                return false
            }
            val tailStart = entry.offset - entry.tailLen
            if (hashRange(file, tailStart, entry.tailLen) !=
                entry.tailHash
            ) {
                return false
            }
            return true
        }

        /** True when the inode alone proves a new generation. */
        fun inodeChanged(entry: Entry, file: File): Boolean {
            val inode = inodeOf(file) ?: return false
            val known = entry.inode ?: return false
            return inode != known
        }

        fun inodeOf(file: File): Long? {
            if (!file.exists()) return null
            try {
                val ino = Files.getAttribute(file.toPath(), "unix:ino")
                if (ino is Number) return ino.toLong()
            } catch (e: Exception) {
            }
            return try {
                val key = Files.readAttributes(
                    file.toPath(), BasicFileAttributes::class.java
                ).fileKey()
                key?.hashCode()?.toLong()
            } catch (e: Exception) {
                null
            }
        }

        /** Sha256 hex of [len] bytes of [file] starting at
         * [start], or of the empty input when len is zero or
         * the range is unreadable. */
        fun hashRange(file: File, start: Long, len: Int): String {
            val digest = MessageDigest.getInstance("SHA-256")
            if (len > 0 && file.exists()) {
                try {
                    java.io.RandomAccessFile(file, "r").use { raf ->
                        raf.seek(start)
                        val buf = ByteArray(len)
                        var read = 0
                        while (read < len) {
                            val n = raf.read(buf, read, len - read)
                            if (n < 0) break
                            read += n
                        }
                        digest.update(buf, 0, read)
                    }
                } catch (e: Exception) {
                }
            }
            return digest.digest().joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }
        }
    }
}
