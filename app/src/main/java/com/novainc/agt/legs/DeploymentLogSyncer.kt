package com.novainc.agt.legs

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.RandomAccessFile

/**
 * Ships new deployment log lines to the desk with durable
 * offsets and a dark cap.
 *
 * Discipline, in order:
 *
 * The offset for each deployment persists in [LogOffsetStore]
 * with the identity of the file generation it indexes, so a
 * service restart resumes where the last sync stopped instead
 * of reshipping the tail. Rotation is detected by identity:
 * when the current file is a new generation and the rotated
 * backup still matches the stored entry, the unread remainder
 * of the backup ships first, then the new file from its start.
 * Truncation and rewrite in place fail the identity check and
 * reset to the start of the current file. A deployment with no
 * stored entry ships only the recent tail, never the whole
 * log, which bounds the cost of a lost state file.
 *
 * In the dark each sync ships at most [darkCapLines] lines per
 * deployment and defers the rest by leaving the offset where
 * the cap stopped. Lit or charging, the full backlog drains.
 * The offset advances and persists after every uploaded chunk,
 * so a failure or a kill mid backlog retries only what never
 * landed. Only complete lines ship; a trailing partial line
 * waits for its newline instead of landing as two rows.
 *
 * Lines are redacted by the caller supplied [redact] after the
 * split, per line, so byte offsets always count raw file bytes
 * and redaction can never shift them. The saved log is already
 * redacted on write; this pass is the same second scrub the
 * segment reader applied before.
 */
class DeploymentLogSyncer(
    private val store: LogOffsetStore,
    private val upload: suspend (
        hostId: String, deploymentId: String, lines: List<String>
    ) -> Unit,
    private val redact: (String) -> String = { it },
    private val darkCapLines: Int = DEFAULT_DARK_CAP_LINES
) {

    enum class Reason {
        FIRST_SEEN_TAIL,
        RESUMED,
        ROTATED,
        TRUNCATED,
        REWRITTEN,
        MISSING,
        UP_TO_DATE
    }

    data class Result(
        val shippedLines: Int,
        val deferredBytes: Long,
        val reason: Reason
    )

    private val lock = Mutex()

    /**
     * One sync pass for one deployment. [litOrCharging] lifts
     * the dark cap. Upload failures throw with the offset left
     * at the last chunk that landed.
     */
    suspend fun sync(
        hostId: String,
        deploymentId: String,
        logFile: File,
        litOrCharging: Boolean
    ): Result = lock.withLock {
        val budget = if (litOrCharging) {
            Int.MAX_VALUE
        } else {
            darkCapLines.coerceAtLeast(1)
        }
        val entry = store.entry(deploymentId)
        if (!logFile.exists()) {
            // Keep any stored entry: if the file returns as the
            // same generation the offset still holds, and if it
            // returns as a new one identity catches it then.
            return@withLock Result(0, 0L, Reason.MISSING)
        }
        val size = logFile.length()
        var reason: Reason
        // Sources in ship order: file to start offset pairs.
        val sources = mutableListOf<Pair<File, Long>>()
        when {
            entry == null -> {
                reason = Reason.FIRST_SEEN_TAIL
                sources.add(logFile to tailStart(logFile))
            }
            LogOffsetStore.matches(entry, logFile) -> {
                reason = if (entry.offset >= size) {
                    Reason.UP_TO_DATE
                } else {
                    Reason.RESUMED
                }
                sources.add(logFile to entry.offset)
            }
            else -> {
                val backup = File(
                    logFile.parentFile, logFile.name + ".1"
                )
                if (backup.exists() &&
                    LogOffsetStore.matches(entry, backup)
                ) {
                    reason = Reason.ROTATED
                    if (backup.length() > entry.offset) {
                        sources.add(backup to entry.offset)
                    }
                    sources.add(logFile to 0L)
                } else {
                    reason = when {
                        LogOffsetStore.inodeChanged(entry, logFile) ->
                            Reason.ROTATED
                        size < entry.offset -> Reason.TRUNCATED
                        else -> Reason.REWRITTEN
                    }
                    sources.add(logFile to 0L)
                }
            }
        }

        var shipped = 0
        var remaining = budget
        var finalOffset = sources.last().second
        var finalFile = sources.last().first
        for ((file, start) in sources) {
            if (remaining <= 0) {
                finalFile = file
                finalOffset = start
                break
            }
            val (lines, newOffset) = shipFrom(
                hostId, deploymentId, file, start, remaining
            ) { advanced ->
                store.record(deploymentId, file, advanced)
            }
            shipped += lines
            remaining -= lines
            finalFile = file
            finalOffset = newOffset
            // Record even when nothing shipped, so a first seen
            // or rotated deployment gains a durable entry at the
            // right generation and offset. A resumed entry that
            // did not move needs no write.
            val stored = store.entry(deploymentId)
            if (stored == null || stored.offset != newOffset ||
                !LogOffsetStore.matches(stored, file)
            ) {
                store.record(deploymentId, file, newOffset)
            }
        }
        val deferred = when {
            finalFile == logFile ->
                (logFile.length() - finalOffset).coerceAtLeast(0L)
            else ->
                (finalFile.length() - finalOffset)
                    .coerceAtLeast(0L) + logFile.length()
        }
        Result(shipped, deferred, reason)
    }

    /**
     * Ship complete lines from [file] starting at [start], at
     * most [budget] nonempty lines, uploading in bounded
     * chunks and reporting each landed offset through
     * [onAdvance]. Returns lines shipped and the new offset.
     */
    private suspend fun shipFrom(
        hostId: String,
        deploymentId: String,
        file: File,
        start: Long,
        budget: Int,
        onAdvance: (Long) -> Unit
    ): Pair<Int, Long> {
        var offset = start
        var shipped = 0
        while (shipped < budget) {
            val size = file.length()
            if (offset >= size) break
            val room = budget - shipped
            var window = minOf(
                size - offset,
                maxOf(MIN_WINDOW_BYTES, room.toLong() * 512L)
                    .coerceAtMost(CHUNK_BYTES)
            )
            var lines: List<String> = emptyList()
            var consumed = 0L
            while (true) {
                val bytes = readRange(file, offset, window.toInt())
                val (found, used) = completeLines(bytes, room)
                lines = found
                consumed = used
                if (consumed > 0L) break
                if (offset + window >= size) {
                    // Only a partial line remains. It waits for
                    // its newline; the offset stays before it.
                    return shipped to offset
                }
                if (window >= MAX_LINE_BYTES) {
                    // One line longer than the hard window ships
                    // as a piece so the offset can never wedge
                    // behind it forever.
                    val piece = String(bytes, Charsets.UTF_8)
                    lines = listOf(piece)
                    consumed = window
                    break
                }
                window = minOf(size - offset, window * 4)
            }
            val cleaned = lines
                .map { redact(it) }
                .filter { it.isNotEmpty() }
            if (cleaned.isNotEmpty()) {
                upload(hostId, deploymentId, cleaned)
                shipped += cleaned.size
            }
            offset += consumed
            onAdvance(offset)
            if (consumed == 0L) break
        }
        return shipped to offset
    }

    /**
     * Complete lines in [bytes], at most [maxLines] nonempty
     * ones, and the byte count they occupy including their
     * newlines and any empty lines before the last taken line.
     * A trailing partial line is never included.
     */
    private fun completeLines(
        bytes: ByteArray,
        maxLines: Int
    ): Pair<List<String>, Long> {
        val lines = mutableListOf<String>()
        var lineStart = 0
        var consumed = 0L
        var i = 0
        while (i < bytes.size) {
            if (bytes[i] == '\n'.code.toByte()) {
                val raw = String(
                    bytes, lineStart, i - lineStart, Charsets.UTF_8
                ).removeSuffix("\r")
                if (raw.isNotEmpty()) {
                    lines.add(raw)
                    consumed = (i + 1).toLong()
                    if (lines.size >= maxLines) {
                        return lines to consumed
                    }
                } else if (lines.isEmpty()) {
                    // Empty lines before the first shipped line
                    // are consumed with it. Empty lines after
                    // shipped lines ride the next chunk, which
                    // keeps consumed honest when the cap stops.
                    consumed = (i + 1).toLong()
                }
                lineStart = i + 1
            }
            i++
        }
        return lines to consumed
    }

    private fun readRange(file: File, start: Long, count: Int): ByteArray {
        val bytes = ByteArray(count)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            var read = 0
            while (read < count) {
                val n = raf.read(bytes, read, count - read)
                if (n < 0) break
                read += n
            }
            return if (read == count) bytes else bytes.copyOf(read)
        }
    }

    /** First seen start: the recent tail only, aligned to a
     * line boundary when one sits near the cut. */
    private fun tailStart(file: File): Long {
        val size = file.length()
        if (size <= TAIL_BYTES) return 0L
        val cut = size - TAIL_BYTES
        val probe = readRange(
            file, cut, minOf(1024L, size - cut).toInt()
        )
        val newline = probe.indexOf('\n'.code.toByte())
        return if (newline >= 0) cut + newline + 1 else cut
    }

    companion object {
        /** Lines per deployment per dark sync. The dark sync
         * cadence is five minutes, so a chatty deployment
         * still lands ten lines a minute in the dark and the
         * whole backlog the moment the screen lights or the
         * charger connects. */
        const val DEFAULT_DARK_CAP_LINES = 50

        /** First seen tail bound, matching the segment reader
         * this replaces. */
        const val TAIL_BYTES = 4000L

        private const val MIN_WINDOW_BYTES = 64L * 1024L
        private const val CHUNK_BYTES = 256L * 1024L
        private const val MAX_LINE_BYTES = 4L * 1024L * 1024L
    }
}
