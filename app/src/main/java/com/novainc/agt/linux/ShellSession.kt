package com.novainc.agt.linux

/**
 * A console shell session with a keeper. The session owns a starter
 * that produces a fresh shell process (today: a native bash on a
 * real pty, raised by NativeLinux through NativePty); the keeper
 * thread drains the current process into the transcript and, the
 * moment it exits, starts the next one and says so in the
 * transcript. The shell behind the console is therefore always a
 * living one: an exit (a crash, the owner typing exit, a killed
 * process) is a restart, never a dead screen. Only close() ends
 * the session for good.
 *
 * The session is owned by AgtRuntime's registry, which the
 * foreground service owns: opening or closing the Console tab only
 * attaches or detaches the view. This class moved out of Proot.kt
 * unchanged in behaviour when the shell's engine was replaced;
 * the starter's product is now a ShellProcess instead of a guest
 * Process, and nothing else about the keeper contract changed.
 */
class ShellSession(private val starter: () -> ShellProcess) {
    private val output = StringBuilder()
    private val lock = Any()

    @Volatile
    private var proc: ShellProcess = starter()

    @Volatile
    private var closed = false

    @Volatile
    private var rows = 40

    @Volatile
    private var cols = 120

    private val keeper = BoundedPump.guardedThread("agt-shell-keeper") {
        var fastDeaths = 0
        while (!closed) {
          try {
            val current = proc
            val startedAt = System.currentTimeMillis()
            try {
                val buf = ByteArray(4096)
                while (true) {
                    val n = current.inputStream.read(buf)
                    if (n < 0) break
                    append(String(buf, 0, n))
                }
            } catch (e: Exception) {
                // Stream closed: the process is ending either way.
            }
            val code = try { current.waitFor() } catch (e: Exception) { -1 }
            if (closed) break
            // The shell exited. Say so in the transcript, then
            // start its replacement at once: the keeper's whole
            // job is that this session never presents a dead
            // shell. A shell that dies within moments of starting
            // backs off a few seconds between attempts so the
            // retry never becomes a hot spin, and it never
            // gives up.
            val livedMs = System.currentTimeMillis() - startedAt
            fastDeaths = if (livedMs < 3_000) fastDeaths + 1 else 0
            append("\n[agt] this shell exited (code $code). Restarting it now.\n")
            if (fastDeaths > 0) {
                try { Thread.sleep(minOf(fastDeaths * 1_000L, 5_000L)) } catch (e: Exception) { }
            }
            if (closed) break
            try {
                proc = starter()
                proc.resize(rows, cols)
            } catch (e: Exception) {
                append("\n[agt] the shell could not be restarted (${e.message}); retrying.\n")
                try { Thread.sleep(2_000) } catch (ie: Exception) { }
            }
          } catch (e: Throwable) {
            // One keeper fault loses one pass only. The
            // session still never presents a dead shell and
            // the fault can never kill the app.
            if (closed) break
            try { Thread.sleep(1_000) } catch (ie: Exception) { }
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
            proc.outputStream.write(bytes)
            proc.outputStream.flush()
            return
        } catch (e: Exception) {
            if (closed) return
        }
        try { Thread.sleep(400) } catch (e: Exception) { }
        try {
            proc.outputStream.write(bytes)
            proc.outputStream.flush()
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
        try { proc.resize(this.rows, this.cols) } catch (e: Exception) { }
    }

    fun snapshot(): String = synchronized(lock) { output.toString() }

    fun transcriptLength(): Int = synchronized(lock) { output.length }

    fun close() {
        closed = true
        synchronized(lock) { (lock as Object).notifyAll() }
        try { proc.destroy() } catch (e: Exception) { }
    }
}
