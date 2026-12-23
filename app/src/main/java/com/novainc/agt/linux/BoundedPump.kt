package com.novainc.agt.linux

import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Bounded and guarded reading for every child process stream.
 *
 * A child that prints without pause must never grow memory
 * without bound, and a stream that closes under a blocked
 * reader must never throw out of its thread and kill the app.
 * Every pump in the tree goes through here: one shot command
 * capture, deployment log copying and the tunnel reader.
 * Lines are capped, captured output is capped, snapshots are
 * taken under the same lock that appends, and a handler that
 * throws on one line loses only that line.
 */
object BoundedPump {
    const val MAX_LINE_CHARS: Int = 65_536
    const val MAX_CAPTURE_CHARS: Int = 2_000_000

    /**
     * Captured text with a hard cap. Appends past the cap are
     * counted and dropped, so the snapshot stays bounded and
     * the loss is visible in the count instead of silent.
     */
    class BoundedTextBuffer(private val capChars: Int = MAX_CAPTURE_CHARS) {
        private val lock = Any()
        private val text = StringBuilder()
        private var dropped: Long = 0L

        fun appendLine(line: String) {
            synchronized(lock) {
                val room = capChars - text.length
                if (room <= 0) {
                    dropped += line.length + 1L
                    return
                }
                if (line.length + 1 <= room) {
                    text.append(line).append('\n')
                } else {
                    val keep = (room - 1).coerceAtLeast(0)
                    if (keep > 0) text.append(line, 0, keep)
                    text.append('\n')
                    dropped += (line.length - keep).toLong()
                }
            }
        }

        fun snapshot(): String = synchronized(lock) { text.toString() }

        fun droppedChars(): Long = synchronized(lock) { dropped }

        fun length(): Int = synchronized(lock) { text.length }
    }

    data class PumpResult(
        val lines: Long,
        val truncatedLines: Long,
        val handlerFailures: Long,
        val streamFailed: Boolean
    )

    /**
     * Read lines until the stream ends. A line longer than
     * [maxLineChars] is delivered at the cap and its tail is
     * discarded up to the newline, so one endless line cannot
     * grow memory or stall the reader. Every stream failure,
     * including an interrupted read and a close under a blocked
     * reader, ends the pump quietly and is reported in the
     * result instead of thrown.
     */
    fun pumpLines(
        input: InputStream,
        maxLineChars: Int = MAX_LINE_CHARS,
        onLine: (String) -> Unit
    ): PumpResult {
        var lines = 0L
        var truncated = 0L
        var handlerFailures = 0L
        var streamFailed = false
        val cap = maxLineChars.coerceAtLeast(1)
        try {
            val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
            val chunk = CharArray(8192)
            val line = StringBuilder()
            var lineTruncated = false
            var pending = false
            fun deliver() {
                lines++
                if (lineTruncated) truncated++
                val value = line.toString()
                line.setLength(0)
                lineTruncated = false
                pending = false
                try {
                    onLine(value)
                } catch (e: Exception) {
                    handlerFailures++
                }
            }
            fun appendSpan(text: String, from: Int, until: Int) {
                var start = from
                var end = until
                if (end > start && text[end - 1] == '\r') end--
                if (end <= start) return
                // Carriage returns inside a span keep the old
                // exact meaning. Ordinary log spans take the
                // fast road and append in one copy.
                val carriage = text.indexOf('\r', start)
                if (carriage in start until end) {
                    for (i in start until end) {
                        val c = text[i]
                        if (c == '\r') continue
                        pending = true
                        if (line.length < cap) {
                            line.append(c)
                        } else {
                            lineTruncated = true
                        }
                    }
                    return
                }
                pending = true
                val room = cap - line.length
                val spanLength = end - start
                if (room > 0) {
                    line.append(
                        text, start,
                        start + minOf(room, spanLength)
                    )
                }
                if (spanLength > room) lineTruncated = true
            }
            while (true) {
                val n = reader.read(chunk)
                if (n < 0) break
                val text = String(chunk, 0, n)
                var from = 0
                while (from < n) {
                    val newline = text.indexOf('\n', from)
                    if (newline < 0) {
                        appendSpan(text, from, n)
                        break
                    }
                    appendSpan(text, from, newline)
                    deliver()
                    from = newline + 1
                }
            }
            if (pending || line.isNotEmpty()) deliver()
        } catch (e: Exception) {
            // Interrupted reads and closes under a blocked
            // reader land here. Both are the normal end of a
            // child lifetime, never a reason to kill the app.
            streamFailed = true
        } finally {
            try {
                input.close()
            } catch (e: Exception) {
            }
        }
        return PumpResult(lines, truncated, handlerFailures, streamFailed)
    }

    /**
     * Start a daemon thread whose body can never throw out.
     * The failure is handed to [onFailure] when one is given
     * and swallowed either way, so a reader fault stays a
     * reader fault and never becomes an app crash.
     */
    fun guardedThread(
        name: String,
        onFailure: ((Throwable) -> Unit)? = null,
        body: () -> Unit
    ): Thread {
        val thread = Thread {
            try {
                body()
            } catch (e: Throwable) {
                try {
                    onFailure?.invoke(e)
                } catch (ignored: Throwable) {
                }
            }
        }
        thread.isDaemon = true
        thread.name = name
        thread.start()
        return thread
    }
}

/**
 * One log file with a hard size cap and a single backup.
 * Writes are counted as they land, and the file rotates the
 * moment it passes the cap, so a child printing forever
 * cannot fill the phone through its log. This is the sink
 * every deployment child writes through, including the road
 * that used to redirect straight into the file and bypass
 * rotation entirely.
 */
class RotatingLogSink(
    private val file: File,
    private val capBytes: Long
) {
    private val lock = Any()
    private var stream: FileOutputStream? = null
    private var written: Long = 0L
    private var rotations: Long = 0L
    private var writesSinceSync: Int = 0

    fun writeLine(line: String) {
        com.novainc.agt.core.ResidualCounters.record(
            "log.sink", bytes = line.length.toLong() + 1L
        )
        synchronized(lock) {
            try {
                val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
                if (written == 0L && stream == null) {
                    written = if (file.isFile) file.length() else 0L
                }
                // Other writers append system notes to the
                // same log and can rotate it. Resync the
                // count with the file now and then so the
                // cap tracks the real file, not only this
                // sink share of it.
                writesSinceSync++
                if (writesSinceSync >= 100) {
                    writesSinceSync = 0
                    val actual = if (file.isFile) file.length() else 0L
                    if (actual != written) {
                        closeLocked()
                        written = actual
                    }
                }
                if (written + bytes.size > capBytes && written > 0L) rotateLocked()
                val out = stream ?: run {
                    file.parentFile?.mkdirs()
                    FileOutputStream(file, true).also { stream = it }
                }
                out.write(bytes)
                out.flush()
                written += bytes.size
            } catch (e: Exception) {
                // A log write failure loses the line only. It
                // must never back up into the child or kill
                // the copier that carries the child output.
                closeLocked()
            }
        }
    }

    private fun rotateLocked() {
        closeLocked()
        try {
            val backup = File(file.parentFile, file.name + ".1")
            backup.delete()
            if (!file.renameTo(backup)) {
                try {
                    file.copyTo(backup, overwrite = true)
                    file.delete()
                } catch (e: Exception) {
                }
            }
            rotations++
        } catch (e: Exception) {
        }
        written = 0L
    }

    private fun closeLocked() {
        try {
            stream?.close()
        } catch (e: Exception) {
        }
        stream = null
    }

    fun close() {
        synchronized(lock) { closeLocked() }
    }

    fun rotationCount(): Long = synchronized(lock) { rotations }
}

/**
 * Process ending with proof. Destroy is a request, not a
 * fact, so every road that ends a child waits, escalates to
 * a forcible end when the wait runs out, and then verifies
 * the process is actually gone before it reports success.
 *
 * Children below the direct child are found by scanning the
 * proc tree for parent links before the parent dies, because
 * once the parent is gone the children reparent and the
 * trail is lost. On Android the scan sees only processes of
 * this app uid, which is exactly the set this app spawned,
 * and signalling them needs the platform kill call, which
 * the caller supplies. A child that already escaped into
 * its own session before the scan, or one the platform
 * hides from this uid, can still outlive the proof. That
 * limit is stated here plainly instead of papered over.
 */
object ProcessGuard {

    data class DeathProof(
        val dead: Boolean,
        val descendantsFound: Int,
        val descendantsRemaining: Int,
        val escalated: Boolean
    )

    /** The host pid of a child, read reflectively because
     * the Android surface does not expose it. Zero when it
     * cannot be determined. */
    fun pidOf(proc: Process): Long {
        // The public method through the Process type first:
        // reflective access through the implementation class
        // is refused by the module system on a desktop JVM.
        // Android builds without that method fall back to
        // the implementation field, the road the supervisor
        // has always used on the phone.
        try {
            val method = Process::class.java.getMethod("pid")
            return (method.invoke(proc) as Number).toLong()
        } catch (e: Exception) {
        }
        return try {
            val field = proc.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            (field.get(proc) as Number).toLong()
        } catch (e: Exception) {
            0L
        }
    }

    /** Parent pid from one proc stat text, or null when the
     * text does not parse. The name field can hold spaces
     * and brackets, so fields are read after the last
     * closing bracket: state first, parent pid second. */
    fun parseParentPid(statText: String): Long? {
        val close = statText.lastIndexOf(')')
        if (close < 0) return null
        val fields = statText.substring(close + 1).trim().split(Regex("\\s+"))
        if (fields.size < 2) return null
        return fields[1].toLongOrNull()
    }

    /** Every descendant of [rootPid] in a pid to parent map,
     * deepest last is not promised; order is breadth first
     * from the root. Pure, so the scan logic is testable
     * without a live proc tree. */
    fun descendantsOf(rootPid: Long, parentByPid: Map<Long, Long>): List<Long> {
        if (rootPid <= 0L) return emptyList()
        val children = HashMap<Long, MutableList<Long>>()
        for ((pid, parent) in parentByPid) {
            if (pid == rootPid) continue
            children.getOrPut(parent) { mutableListOf() }.add(pid)
        }
        val out = mutableListOf<Long>()
        val queue = ArrayDeque<Long>()
        queue.addLast(rootPid)
        val seen = HashSet<Long>()
        seen.add(rootPid)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (child in children[current].orEmpty()) {
                if (seen.add(child)) {
                    out.add(child)
                    queue.addLast(child)
                }
            }
        }
        return out
    }

    /** Snapshot of pid to parent pid from the proc tree.
     * Entries that vanish mid scan or refuse the read are
     * skipped; the scan is a best effort map, never a throw. */
    fun parentMap(procRoot: File = File("/proc")): Map<Long, Long> {
        val out = HashMap<Long, Long>()
        val entries = try {
            procRoot.listFiles() ?: return out
        } catch (e: Exception) {
            return out
        }
        for (entry in entries) {
            val pid = entry.name.toLongOrNull() ?: continue
            val parent = try {
                parseParentPid(File(entry, "stat").readText())
            } catch (e: Exception) {
                null
            } ?: continue
            out[pid] = parent
        }
        return out
    }

    fun descendantsOfLive(rootPid: Long): List<Long> =
        descendantsOf(rootPid, parentMap())

    private fun aliveInProc(pid: Long): Boolean {
        if (pid <= 0L) return false
        return try {
            val stat = File("/proc/$pid/stat")
            if (!stat.exists()) return false
            val text = stat.readText()
            val close = text.lastIndexOf(')')
            if (close < 0) return true
            val state = text.substring(close + 1).trim().firstOrNull()
            // A zombie is dead for every purpose here; its
            // parent reaps it on its own schedule.
            state != 'Z' && state != 'X'
        } catch (e: Exception) {
            false
        }
    }

    /**
     * End [proc] and prove it. The descendant list is taken
     * first, then destroy, wait, forcible destroy, wait
     * again, then the caller supplied kill for any descendant
     * still standing. The proof reports what was found and
     * what remains, so a caller can log the truth instead of
     * assuming the tree is gone.
     */
    fun destroyWithProof(
        proc: Process,
        graceMs: Long = 3_000L,
        forcibleWaitMs: Long = 3_000L,
        killPid: (Long) -> Unit = {}
    ): DeathProof {
        val rootPid = pidOf(proc)
        val descendants = if (rootPid > 0L) descendantsOfLive(rootPid) else emptyList()
        var escalated = false
        try {
            proc.destroy()
        } catch (e: Exception) {
        }
        var dead = waitDead(proc, graceMs)
        if (!dead) {
            escalated = true
            try {
                proc.destroyForcibly()
            } catch (e: Exception) {
            }
            dead = waitDead(proc, forcibleWaitMs)
        }
        var remaining = descendants.count { aliveInProc(it) }
        if (remaining > 0) {
            escalated = true
            // Deepest first is not known here, so every
            // remaining descendant gets the signal; order
            // does not matter once the root is gone.
            for (pid in descendants) {
                if (aliveInProc(pid)) {
                    try {
                        killPid(pid)
                    } catch (e: Exception) {
                    }
                }
            }
            val deadline = System.currentTimeMillis() + 1_000L
            while (System.currentTimeMillis() < deadline) {
                remaining = descendants.count { aliveInProc(it) }
                if (remaining == 0) break
                try {
                    Thread.sleep(25L)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            remaining = descendants.count { aliveInProc(it) }
        }
        return DeathProof(
            dead = dead,
            descendantsFound = descendants.size,
            descendantsRemaining = remaining,
            escalated = escalated
        )
    }

    private fun waitDead(proc: Process, waitMs: Long): Boolean {
        if (!proc.isAlive) return true
        return try {
            proc.waitFor(waitMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            !proc.isAlive
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            !proc.isAlive
        } catch (e: Exception) {
            !proc.isAlive
        }
    }
}
