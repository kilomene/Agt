package com.novainc.agt.dashboard

import com.novainc.agt.linux.ShellSession
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * What one render of the terminal page needs (deploy
 * platform, item 24): the shell's transcript as a bounded
 * tail of plain text (already cleaned of the plumbing this
 * class adds, ready for the page to escape and drop into a
 * pre block), whether a shell is live for the session, an
 * optional notice line (a refusal, a nonzero exit, a command
 * still running), and whether the shell itself failed, which
 * the page styles as an error rather than a note.
 */
data class TerminalView(
    val transcript: String,
    val running: Boolean,
    val notice: String?,
    val failed: Boolean
)

/**
 * One streaming read of a session's transcript (dashboard
 * web app build): the cleaned transcript text past
 * [TerminalChunk] 's requested offset, the offset to ask
 * from next, whether a shell is live for the session, and
 * whether the requested offset no longer lines up (the
 * transcript was tailed or the shell restarted), in which
 * case [text] carries the whole current tail and the page
 * replaces its console instead of appending.
 */
data class TerminalChunk(
    val text: String,
    val nextOffset: Int,
    val running: Boolean,
    val resync: Boolean
)

/**
 * The dashboard terminal's seam, in the DashboardData
 * style: the server depends only on this interface, so its
 * tests drive a fake and every assertion about the terminal
 * page is an assertion about the seam's contract, never
 * about a mock of the server itself. One shell is held per
 * dashboard session, keyed by the session's token hash: two
 * different sign ins never share a shell, and the shell's
 * life is tied to the session's (sign out closes it, the
 * server stopping closes them all).
 */
interface DashboardTerminal {
    /** The current view of one session's terminal, starting
     * its shell on first use. */
    fun view(sessionKey: String): TerminalView

    /** Run one command line in the session's shell and
     * return the view as it stands when the command finishes
     * (or when the wait gives up and says so). */
    fun runCommand(sessionKey: String, command: String): TerminalView

    /** Send raw input text to the session's shell, exactly
     * as typed at a console: the live console page sends
     * keystrokes and pasted lines this way, so the shell
     * itself handles echo, editing keys and control
     * characters, and no command framing is added here.
     * Starts the shell on first use, like [view]. The
     * answer is the view as it stands right after the send;
     * output that lands later arrives through
     * [transcriptSince]. A default no op keeps older seam
     * fakes compiling; the production seam overrides it. */
    fun sendInput(sessionKey: String, text: String): TerminalView =
        view(sessionKey)

    /** Resize one session shell to the browser console size.
     * Default no op keeps older seam fakes compiling. */
    fun resize(sessionKey: String, rows: Int, cols: Int): TerminalView =
        view(sessionKey)

    /** The transcript past [offset] (an offset a previous
     * chunk handed back), without starting a shell: a
     * session with no live shell answers an empty chunk
     * with running false. The live console page long polls
     * this so output streams into the page as the shell
     * produces it. */
    fun transcriptSince(sessionKey: String, offset: Int): TerminalChunk =
        TerminalChunk("", 0, running = false, resync = offset != 0)

    /** The transcript past [offset], waiting properly for
     * fresh output up to [waitMs] when none is waiting yet.
     * The production seam waits on the shell transcript
     * change signal, so the long poll wakes the moment
     * output lands instead of checking on a timer. */
    fun awaitTranscript(
        sessionKey: String, offset: Int, waitMs: Long
    ): TerminalChunk = transcriptSince(sessionKey, offset)

    /** Whether a shell is live for the session right now,
     * without starting one. */
    fun isRunning(sessionKey: String): Boolean = false

    /** Close one session's shell, if it has one. */
    fun closeSession(sessionKey: String)

    /** Close every shell (the dashboard server stopping). */
    fun closeAll()
}

/**
 * The production [DashboardTerminal]: one [ShellSession]
 * per dashboard session, raised by the injected factory
 * (AgtRuntime wires NativeLinux.startShell, the same keeper
 * session the app's own Console screen uses: a native login
 * bash on a real pty whose keeper restarts it if the
 * process itself exits, noting the exit in the transcript,
 * which is how a shell failure reaches this page). The
 * transcript the page renders is that session's own
 * transcript, cleaned and tailed as described below.
 *
 * Running one command over a pty needs a completion signal,
 * because the stream never says where one command's output
 * ends. After the command line, a second line asks the
 * shell to echo a per command unique marker followed by the
 * command's exit code; runCommand polls the transcript
 * until the marker with a numeric code appears. The typed
 * echo of that line cannot false match: the pty echoes the
 * line as typed, where the code position holds the literal
 * characters $? rather than digits. The marker lines (the
 * typed echo and the printed answer alike) are plumbing,
 * and the rendered transcript has every line containing
 * the marker prefix removed, so the page shows the command
 * and its output, never the signalling.
 *
 * The caps, all honest and all enforced here:
 * - A command longer than [MAX_COMMAND_CHARS] is refused
 *   with a notice and never reaches the shell.
 * - The rendered transcript is the last
 *   [TRANSCRIPT_TAIL_CHARS] characters of the session's
 *   transcript (the session itself caps its buffer at
 *   200,000 characters upstream).
 * - A command that has not finished within
 *   [COMMAND_WAIT_MS] is reported as still running; its
 *   output keeps landing in the transcript, which the next
 *   render shows.
 * - A shell idle for longer than the idle timeout is
 *   closed by a daemon sweeper (and by the same check on
 *   demand), so a forgotten sign in does not hold a shell
 *   open on the phone forever.
 *
 * Failure isolation: a shell that cannot be started (the
 * native layer is not up) renders as a failed view with the
 * reason; a command that cannot be sent renders its reason
 * the same way. Nothing in here throws into the server, so
 * a broken shell never takes the dashboard, or the service
 * around it, down.
 */
class SessionTerminals(
    private val shellFactory: () -> ShellSession,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val idleTimeoutMs: Long = IDLE_TIMEOUT_MS,
    private val commandWaitMs: Long = COMMAND_WAIT_MS,
    private val sweepIntervalMs: Long = SWEEP_INTERVAL_MS,
    private val random: SecureRandom = SecureRandom()
) : DashboardTerminal {

    private class Entry(val session: ShellSession) {
        @Volatile var lastUsedAt: Long = 0L
    }

    private val entries = ConcurrentHashMap<String, Entry>()
    private val commandCounter = AtomicLong(0)

    @Volatile
    private var sweeper: Thread? = null

    // ---- the seam ----

    override fun view(sessionKey: String): TerminalView {
        val entry = try {
            liveEntry(sessionKey)
        } catch (e: Exception) {
            return startFailure(e)
        }
        return render(entry, notice = null)
    }

    override fun runCommand(sessionKey: String, command: String): TerminalView {
        val trimmed = command.trim()
        if (trimmed.length > MAX_COMMAND_CHARS) {
            return view(sessionKey).copy(
                notice = "That command is ${trimmed.length} characters, " +
                    "over the $MAX_COMMAND_CHARS character limit. It was not run."
            )
        }
        if (trimmed.isEmpty()) return view(sessionKey)
        val entry = try {
            liveEntry(sessionKey)
        } catch (e: Exception) {
            return startFailure(e)
        }
        // Commands on one shell run one at a time, in the
        // order they were posted: two tabs of one session
        // share the shell, and interleaved writes would
        // garble both commands.
        synchronized(entry) {
            val marker = MARKER_PREFIX +
                commandCounter.incrementAndGet() + "_" +
                Integer.toHexString(random.nextInt())
            val answered = Regex(Regex.escape(marker) + ":(\\d+)")
            try {
                entry.session.sendRaw(trimmed + "\n")
                entry.session.sendRaw("echo " + marker + ":" + "$?" + "\n")
            } catch (e: Exception) {
                return render(
                    entry,
                    notice = "The command could not be sent to the shell " +
                        "(${e.message}).",
                    failed = true
                )
            }
            // The wait runs on the real clock, not nowMs:
            // nowMs is the idle bookkeeping clock (a fake in
            // tests), while this deadline governs a live
            // process that answers in real time.
            val deadline = System.currentTimeMillis() + commandWaitMs
            var exitCode: Int? = null
            while (System.currentTimeMillis() < deadline) {
                val version = entry.session.transcriptVersion()
                val match = answered.find(entry.session.snapshot())
                if (match != null) {
                    exitCode = match.groupValues[1].toIntOrNull()
                    break
                }
                // Proper wait on the transcript change
                // signal. Output wakes this at once; the
                // deadline still bounds the whole wait.
                val left = deadline - System.currentTimeMillis()
                if (left <= 0L) break
                entry.session.awaitTranscriptChange(version, left)
            }
            entry.lastUsedAt = nowMs()
            return if (exitCode != null) {
                render(
                    entry,
                    notice = if (exitCode == 0) {
                        null
                    } else {
                        "The command exited with code $exitCode."
                    }
                )
            } else {
                render(
                    entry,
                    notice = "The command is still running. Its output " +
                        "keeps arriving in the transcript."
                )
            }
        }
    }

    override fun sendInput(sessionKey: String, text: String): TerminalView {
        if (text.length > MAX_INPUT_CHARS) {
            return view(sessionKey).copy(
                notice = "That input is ${text.length} characters, " +
                    "over the $MAX_INPUT_CHARS character limit. It was not sent."
            )
        }
        if (text.isEmpty()) return view(sessionKey)
        val entry = try {
            liveEntry(sessionKey)
        } catch (e: Exception) {
            return startFailure(e)
        }
        return try {
            entry.session.sendRaw(text)
            entry.lastUsedAt = nowMs()
            render(entry, notice = null)
        } catch (e: Exception) {
            render(
                entry,
                notice = "The input could not be sent to the shell " +
                    "(${e.message}).",
                failed = true
            )
        }
    }

    override fun transcriptSince(sessionKey: String, offset: Int): TerminalChunk {
        val entry = entries[sessionKey]
            ?: return TerminalChunk("", 0, running = false, resync = offset != 0)
        entry.lastUsedAt = nowMs()
        val cleaned = clean(entry.session.snapshot())
        return when {
            offset < 0 || offset > cleaned.length ->
                TerminalChunk(cleaned, cleaned.length, running = true, resync = true)
            else -> TerminalChunk(
                cleaned.substring(offset), cleaned.length,
                running = true, resync = false
            )
        }
    }

    override fun awaitTranscript(
        sessionKey: String, offset: Int, waitMs: Long
    ): TerminalChunk {
        val entry = entries[sessionKey]
            ?: return TerminalChunk("", 0, running = false, resync = offset != 0)
        val version = entry.session.transcriptVersion()
        var chunk = transcriptSince(sessionKey, offset)
        if (chunk.text.isNotEmpty() || chunk.resync || !chunk.running) {
            return chunk
        }
        if (waitMs > 0L) {
            entry.session.awaitTranscriptChange(version, waitMs)
            chunk = transcriptSince(sessionKey, offset)
        }
        return chunk
    }

    override fun isRunning(sessionKey: String): Boolean =
        entries.containsKey(sessionKey)

    override fun resize(
        sessionKey: String, rows: Int, cols: Int
    ): TerminalView {
        val entry = try {
            liveEntry(sessionKey)
        } catch (e: Exception) {
            return startFailure(e)
        }
        return try {
            entry.session.resize(rows, cols)
            entry.lastUsedAt = nowMs()
            render(entry, notice = null)
        } catch (e: Exception) {
            render(entry, notice = null)
        }
    }

    override fun closeSession(sessionKey: String) {
        val entry = entries.remove(sessionKey) ?: return
        try { entry.session.close() } catch (e: Exception) { }
    }

    override fun closeAll() {
        val all = entries.values.toList()
        entries.clear()
        for (entry in all) {
            try { entry.session.close() } catch (e: Exception) { }
        }
        val thread = sweeper
        sweeper = null
        thread?.interrupt()
    }

    /** Close every shell that has been idle past the idle
     * timeout; returns how many were closed. The sweeper
     * thread runs this on its interval, and tests run it
     * directly against the fake clock. */
    fun closeIdleSessions(): Int {
        if (entries.isEmpty()) return 0
        val now = nowMs()
        var closed = 0
        for ((key, entry) in entries) {
            if (now - entry.lastUsedAt > idleTimeoutMs &&
                entries.remove(key, entry)
            ) {
                try { entry.session.close() } catch (e: Exception) { }
                closed++
            }
        }
        return closed
    }

    // ---- internals ----

    /** The session's live entry, starting its shell on
     * first use. A factory failure propagates to the
     * caller, which renders it; nothing is stored for a
     * shell that never started, so the next use retries. */
    private fun liveEntry(sessionKey: String): Entry {
        entries[sessionKey]?.let { entry ->
            entry.lastUsedAt = nowMs()
            return entry
        }
        val created = Entry(shellFactory())
        created.lastUsedAt = nowMs()
        val raced = entries.putIfAbsent(sessionKey, created)
        if (raced != null) {
            // Another request started this session's shell
            // first: keep theirs, close the spare.
            try { created.session.close() } catch (e: Exception) { }
            raced.lastUsedAt = nowMs()
            return raced
        }
        ensureSweeper()
        return created
    }

    private fun ensureSweeper() {
        if (sweeper != null) return
        synchronized(this) {
            if (sweeper != null) return
            val thread = Thread({
                while (!Thread.currentThread().isInterrupted) {
                    try {
                        Thread.sleep(sweepIntervalMs)
                    } catch (e: InterruptedException) {
                        break
                    }
                    try { closeIdleSessions() } catch (e: Exception) { }
                    // No sessions, no sweeper. The thread
                    // used to wake every interval for the
                    // life of the process once any session
                    // had ever stood, sweeping an empty
                    // map through every dark hour. It now
                    // exits here and the next session
                    // raises a fresh one through
                    // ensureSweeper. The empty check and
                    // the reference clear hold the same
                    // lock ensureSweeper takes, and a new
                    // entry is always stored before
                    // ensureSweeper runs, so a session
                    // arriving beside this exit either
                    // keeps this sweeper alive or starts
                    // its own. It can never be left with
                    // none.
                    var done = false
                    synchronized(this@SessionTerminals) {
                        if (entries.isEmpty()) {
                            if (sweeper ===
                                Thread.currentThread()
                            ) {
                                sweeper = null
                            }
                            done = true
                        }
                    }
                    if (done) break
                }
            }, "agt-dashboard-terminal-sweeper")
            thread.isDaemon = true
            sweeper = thread
            thread.start()
        }
    }

    private fun startFailure(e: Exception): TerminalView =
        TerminalView(
            transcript = "",
            running = false,
            notice = "The shell could not be started (${e.message}). " +
                "Commands cannot run until the phone's Linux layer is up.",
            failed = true
        )

    private fun render(
        entry: Entry,
        notice: String?,
        failed: Boolean = false
    ): TerminalView {
        val cleaned = clean(entry.session.snapshot())
        val tail = if (cleaned.length > TRANSCRIPT_TAIL_CHARS) {
            cleaned.substring(cleaned.length - TRANSCRIPT_TAIL_CHARS)
        } else {
            cleaned
        }
        return TerminalView(
            transcript = tail,
            running = true,
            notice = notice,
            failed = failed
        )
    }

    /** The transcript as the page may show it: ANSI escape
     * sequences and carriage returns stripped (the pty's
     * control bytes are the console renderer's business,
     * not a web page's), and every marker plumbing line
     * removed. Trailing blank lines are dropped; the page
     * supplies its own spacing. */
    private fun clean(raw: String): String {
        val noEscapes = ANSI_SEQUENCE.replace(raw, "").replace("\r", "")
        val kept = StringBuilder(noEscapes.length)
        for (line in noEscapes.split('\n')) {
            if (line.contains(MARKER_PREFIX)) continue
            kept.append(line).append('\n')
        }
        return kept.toString().trimEnd('\n')
    }

    companion object {
        const val MAX_COMMAND_CHARS = 4096
        /** The raw input cap for one console send: a pasted
         * block rides one send, so the cap sits well above
         * the command cap while still bounding one write. */
        const val MAX_INPUT_CHARS = 16_384
        const val TRANSCRIPT_TAIL_CHARS = 48_000
        const val IDLE_TIMEOUT_MS = 15L * 60 * 1000
        const val COMMAND_WAIT_MS = 8_000L
        const val SWEEP_INTERVAL_MS = 30_000L
        private const val POLL_MS = 40L
        private const val MARKER_PREFIX = "__agt_done_"
        private val ANSI_SEQUENCE = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    }
}
