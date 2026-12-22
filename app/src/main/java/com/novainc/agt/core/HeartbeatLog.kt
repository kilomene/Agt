package com.novainc.agt.core

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The service heartbeat log, stored in app private
 * storage. The in app Console screen reads this file,
 * so what the owner sees is the service real heartbeat,
 * not a mock.
 *
 * Appends never read the file back. The line count is
 * kept in memory, seeded once per process from a
 * bounded tail count, and the trim rewrite runs only
 * when the count passes the bound. Before this, every
 * append read the whole file to decide whether to
 * trim, every five seconds lit and every two minutes
 * dark, for a file that stands at its bound for the
 * whole life of the phone.
 */
object HeartbeatLog {
    private const val FILE_NAME = "heartbeat.log"
    private const val MAX_LINES = 500

    /** A trim keeps this many newest lines, half the
     * bound, so the rewrite runs once per half bound
     * of appends instead of on every append once the
     * file stands at its bound. Readers ask for at
     * most two hundred lines, well inside the kept
     * tail. */
    private const val TRIM_TO_LINES = 250

    /** Lines in the file as this process knows them.
     * Null until the first append seeds the count.
     * Every writer in the process goes through append
     * under the same lock, so the count cannot drift
     * from the file while the process lives. A fresh
     * process seeds again from the file itself. */
    private var knownLines: Int? = null

    fun file(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    @Synchronized
    fun append(context: Context, line: String) {
        val f = file(context)
        val stamp = SimpleDateFormat(
            "yyyy-MM-dd HH:mm:ss", Locale.US
        ).format(Date())
        val before = knownLines ?: countLines(f)
        f.appendText("$stamp  $line\n")
        val after = before + 1
        if (after > MAX_LINES) {
            trim(f)
            knownLines = TRIM_TO_LINES
        } else {
            knownLines = after
        }
    }

    fun readLines(context: Context, max: Int = 200): List<String> =
        tailLines(file(context), max)

    /** The newest max lines, read from the tail of the
     * file in growing chunks until enough lines stand
     * in hand or the file start is reached. The whole
     * file is read only when it holds fewer lines than
     * asked for, or when its lines are so long that the
     * tail chunks reach the start anyway. */
    internal fun tailLines(f: File, max: Int): List<String> {
        if (max <= 0 || !f.exists()) return emptyList()
        val size = f.length()
        if (size == 0L) return emptyList()
        var chunk = 8192L
        while (true) {
            val start = maxOf(0L, size - chunk)
            val bytes = ByteArray((size - start).toInt())
            RandomAccessFile(f, "r").use { raf ->
                raf.seek(start)
                raf.readFully(bytes)
            }
            val text = String(bytes, Charsets.UTF_8)
            val lines = text.split("\n")
                .let { parts ->
                    // A trailing newline ends the last
                    // line. It does not add an empty one.
                    if (parts.lastOrNull() == "") {
                        parts.dropLast(1)
                    } else {
                        parts
                    }
                }
            // When the chunk starts mid file its first
            // part may be half a line, so one extra line
            // beyond max must stand in hand before the
            // tail is trusted.
            val needed = if (start == 0L) max else max + 1
            if (lines.size >= needed || start == 0L) {
                return lines.takeLast(max)
            }
            chunk *= 4
        }
    }

    /** Count lines by scanning bytes for newline marks.
     * No line strings are built. Runs once per process
     * on the first append. */
    private fun countLines(f: File): Int {
        if (!f.exists()) return 0
        var count = 0
        var lastByte = -1
        f.inputStream().buffered().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                for (i in 0 until read) {
                    if (buffer[i] == '\n'.code.toByte()) count++
                }
                lastByte = buffer[read - 1].toInt()
            }
        }
        // A final line with no newline still counts.
        if (lastByte != -1 && lastByte != '\n'.code) count++
        return count
    }

    private fun trim(f: File) {
        runCatching {
            val lines = tailLines(f, TRIM_TO_LINES)
            f.writeText(lines.joinToString("\n") + "\n")
        }
    }
}
