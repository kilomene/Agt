package com.novainc.agt.linux

/**
 * A console shell session with a keeper. The session owns a starter
 * that produces a fresh shell process (today: a native bash on a
 * real pty, raised by NativeLinux through NativePty); the keeper
 * thread drains the current process into the transcript and, the
 * moment it exits, starts the next one and says so in the
 * transcript. Fast repeated deaths back off exponentially and
 * stop after a bounded number with a Repair Linux message: a
 * missing bootstrap must never become an endless restart loop.
 * Only close() or that bounded failure ends the session.
 *
 * The session is owned by AgtRuntime's registry, which the
 * foreground service owns: opening or closing the Console tab only
 * attaches or detaches the view. This class moved out of Proot.kt
 * unchanged in behaviour when the shell's engine was replaced;
 * the starter's product is now a ShellProcess instead of a guest
 * Process, and nothing else about the keeper contract changed.
 */
class ShellSession(
    private val maxFastDeaths: Int = 5,
    private val backoffBaseMs: Long = 1_000L,
    private val starter: () -> ShellProcess
) {
    private val output = StringBuilder()
    private val lock = Any()

    @Volatile
    private var pendingStartError: String? = null

    @Volatile
    private var proc: ShellProcess? = try {
        starter()
    } catch (e: Exception) {
        pendingStartError = e.message ?: e.javaClass.simpleName
        null
    }

    @Volatile
    private var failed: Boolean = false

    fun isFailed(): Boolean = failed

    @Volatile
    private var closed = false

    @Volatile
    private var rows = 40

    @Volatile
    private var cols = 120

    private val keeper = BoundedPump.guardedThread("agt-shell-keeper") {
        var fastDeaths = 0
        var firstProcess = true
        while (!closed) {
            val startedAt = System.currentTimeMillis()
            var code = -1
            var startError: String? = null
            var readError: String? = null
            var current: ShellProcess? = null
            try {
                val initialError = pendingStartError
                if (initialError != null) {
                    pendingStartError = null
                    throw IllegalStateException(initialError)
                }
                val living = proc ?: starter().also { proc = it }
                current = living
                // Birth size already stands on the first
                // process. Only a keeper replacement needs
                // the remembered size reapplied.
                if (!firstProcess) living.resize(rows, cols)
                firstProcess = false
                val buf = ByteArray(4096)
                while (true) {
                    val n = living.inputStream.read(buf)
                    if (n < 0) break
                    append(String(buf, 0, n))
                }
                code = try { living.waitFor() } catch (e: Exception) { -1 }
            } catch (e: Exception) {
                val living = current
                if (living == null) {
                    startError = e.message ?: e.javaClass.simpleName
                } else {
                    // The shell started and its terminal then
                    // failed under the reader. On Linux a pty
                    // master read fails EIO once the slave side
                    // closes, which is how a shell killed by a
                    // signal (the armv7 faccessat2 SIGSYS on
                    // first external command) presented: the
                    // old wording called it a start failure and
                    // threw the exit code away. End whatever
                    // may still stand, reap it, and report the
                    // exit truthfully, signal included.
                    readError = e.message ?: e.javaClass.simpleName
                    try { living.destroy() } catch (ignored: Exception) { }
                    code = try { living.waitFor() } catch (ignored: Exception) { -1 }
                }
            }
            proc = null
            if (closed) break
            val livedMs = System.currentTimeMillis() - startedAt
            fastDeaths = if (livedMs < 3_000) fastDeaths + 1 else 0
            if (startError != null) {
                append("\n[agt] shell could not start: $startError\n")
            } else if (readError != null && code < 0) {
                // A clean exit also closes the slave and can
                // surface as EIO, so only a signal death carries
                // the read error in its line.
                append(
                    "\n[agt] this shell exited (code $code, " +
                        "signal ${-code}, terminal read failed: " +
                        "$readError).\n"
                )
            } else {
                append("\n[agt] this shell exited (code $code).\n")
            }
            if (fastDeaths >= maxFastDeaths) {
                failed = true
                append(
                    "[agt] shell stopped after $fastDeaths fast " +
                        "failures. No restart loop. Tap Repair Linux " +
                        "in Console, setup will reextract the signed " +
                        "pack and preserve your data.\n"
                )
                break
            }
            if (fastDeaths > 0) {
                val delayMs = minOf(
                    backoffBaseMs shl (fastDeaths - 1).coerceAtMost(4),
                    16_000L
                )
                append(
                    "[agt] retrying shell in " +
                        (delayMs / 1_000) + "s (attempt " +
                        (fastDeaths + 1) + " of $maxFastDeaths).\n"
                )
                try { Thread.sleep(delayMs) } catch (e: Exception) { }
            }
        }
    }

    private var version: Long = 0L

    private fun append(text: String) {
        synchronized(lock) {
            output.append(text)
            if (output.length > 200_000) output.delete(0, output.length - 200_000)
            version++
            (lock as Object).notifyAll()
        }
    }

    /** The transcript version right now. It moves on every
     * append, so a waiter can tell fresh output from the
     * output it already holds. */
    fun transcriptVersion(): Long = synchronized(lock) { version }

    /**
     * Wait properly for output newer than [sinceVersion],
     * up to [waitMs]. The keeper notifies on every append,
     * so the wait wakes the moment output lands instead of
     * polling the transcript on a timer. Returns true when
     * the version moved.
     */
    fun awaitTranscriptChange(sinceVersion: Long, waitMs: Long): Boolean {
        if (waitMs <= 0L) return transcriptVersion() != sinceVersion
        val deadline = System.currentTimeMillis() + waitMs
        synchronized(lock) {
            while (version == sinceVersion && !closed) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0L) break
                try {
                    (lock as Object).wait(left)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            return version != sinceVersion
        }
    }

    /** Write bytes to the living shell. The pty echoes input
     * itself, so nothing is echoed locally here: a local echo on
     * top of the pty's would print every line twice. If a write
     * lands in the moment between a shell's exit and its keeper
     * restart, it is retried once against the fresh shell instead
     * of being lost. */
    private fun writeRaw(bytes: ByteArray) {
        try {
            val current = proc ?: throw IllegalStateException("shell not running")
            current.outputStream.write(bytes)
            current.outputStream.flush()
            return
        } catch (e: Exception) {
            if (closed || failed) return
        }
        try { Thread.sleep(400) } catch (e: Exception) { }
        try {
            val current = proc ?: return
            current.outputStream.write(bytes)
            current.outputStream.flush()
        } catch (e: Exception) {
            // The keeper is still restarting; the transcript
            // shows the restart, and the next send lands.
        }
    }

    /** Raw bytes to the shell's terminal, exactly as given: the
     * console forwards every typed keystroke through here as it
     * happens (committed characters from the soft keyboard,
     * hardware key events, and the extra-keys row: tab, escape,
     * arrow sequences, control characters). Nothing is
     * line-buffered on the app side; the shell echoes and edits
     * through its own pty, so what the console shows is what the
     * shell produced. Through the pty these do what they do in
     * Termux: Ctrl-C interrupts the foreground program, tab
     * completes, arrows move through history. */
    fun sendRaw(text: String) {
        writeRaw(text.toByteArray())
    }

    /** True terminal resize from app console or dashboard
     * page: remember the size for keeper restarts and apply
     * it to the living pty at once. */
    fun resize(rows: Int, cols: Int) {
        this.rows = rows.coerceIn(5, 500)
        this.cols = cols.coerceIn(20, 1000)
        try { proc?.resize(this.rows, this.cols) } catch (e: Exception) { }
    }

    fun snapshot(): String = synchronized(lock) { output.toString() }

    fun transcriptLength(): Int = synchronized(lock) { output.length }

    fun close() {
        closed = true
        synchronized(lock) { (lock as Object).notifyAll() }
        try { proc?.destroy() } catch (e: Exception) { }
    }
}
