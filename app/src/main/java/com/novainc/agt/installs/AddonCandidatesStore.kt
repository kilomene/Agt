package com.novainc.agt.installs

import java.io.File

/**
 * The add-on candidate registry's file (deploy platform,
 * item 21's missing door): files/addons/candidates.json,
 * the file the update all walk reads its add-on candidates
 * from, in the same directory the add-on registry itself
 * lives in. [AddonCandidates] owns the format (its parser,
 * its validation, its JSON); this class owns only the file.
 *
 * The one writer is the addon_candidates_set job, the main
 * agent's act alone: the job validates the full list first,
 * and only a valid list reaches [replace], so a refused
 * write changes nothing on disk. A write replaces the
 * whole registry atomically, the house store pattern: the
 * new text lands in a temp file beside the real one and is
 * renamed over it, so a reader mid write sees the old
 * registry whole or the new one whole, never a torn half.
 * An empty list is a real write: it clears the registry,
 * and the file it leaves behind parses as no candidates.
 *
 * Unlike the progress store, this store is load bearing:
 * it is the registry the walk decides from, so a failed
 * write propagates to the job, which refuses with the
 * reason, rather than being swallowed. Reads stay
 * tolerant in the parser's own way: a missing, unreadable
 * or damaged file reads as no candidates, exactly as the
 * walk has always read it.
 */
class AddonCandidatesStore(private val file: File) {

    private val lock = Any()

    /** The candidates as stored, in stored order, read
     * fresh from disk on every call: a list job answers
     * with what the file holds now, not what it held when
     * the store was built. */
    fun read(): List<AddonCandidateEntry> = synchronized(lock) {
        val text = try {
            if (file.exists()) file.readText() else ""
        } catch (e: Exception) {
            ""
        }
        AddonCandidates.entries(AddonCandidates.parse(text))
    }

    /** Replace the whole registry with [entries], which
     * the caller has already validated. Throws on an IO
     * failure, and a throw leaves the previous file in
     * place: the rename is the only moment the real file
     * changes. */
    fun replace(entries: List<AddonCandidateEntry>) {
        synchronized(lock) {
            val text = AddonCandidates.toJson(entries)
            val dir = file.parentFile
            dir?.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        }
    }
}
