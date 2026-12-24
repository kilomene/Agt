package com.novainc.agt.dashboard

import com.novainc.agt.linux.ShellProcess
import com.novainc.agt.linux.ShellSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URLEncoder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong

/**
 * The dashboard terminal (deploy platform, item 24): the
 * gate over real loopback sockets (locked, signed out,
 * signed in), a command round trip through a fake shell
 * process that speaks the marker protocol, hostile output
 * escaped, and, at the seam level, the caps and the closing
 * paths (command length, transcript tail, idle close, sign
 * out close, start failure). The fake shell is a real
 * ShellProcess under a real ShellSession, so the keeper,
 * the transcript and the marker wait all run as production
 * runs them; only the process at the bottom is fake.
 */
class DashboardTerminalTest {

    private val password = listOf("terminal", "test", "phrase", "7").joinToString("-")

    // ---- the fake shell ----

    /**
     * One fake shell process: a thread reading command
     * lines from the stream the session writes to, echoing
     * each line back (as a pty does), answering through the
     * responder, and answering the marker line itself with
     * the configured exit code, the way a real shell expands
     * $?. With answerSentinel off it swallows the marker
     * line, which is what a command that never finishes
     * looks like to the waiter.
     */
    private class FakeShellProcess(
        private val responder: (String) -> String?,
        private val sentinelExitCode: Int,
        private val answerSentinel: Boolean,
        private val received: CopyOnWriteArrayList<String>
    ) : ShellProcess {
        private val shellReads = PipedInputStream(PIPE_SIZE)
        private val toShell = PipedOutputStream(shellReads)
        private val sessionReads = PipedInputStream(PIPE_SIZE)
        private val shellWrites = PipedOutputStream(sessionReads)

        @Volatile
        var destroyed = false
            private set

        val resizes = CopyOnWriteArrayList<Pair<Int, Int>>()

        override fun resize(rows: Int, cols: Int) {
            resizes += rows to cols
        }

        @Volatile
        private var exitCode = 0
        private val done = CountDownLatch(1)

        override val inputStream: InputStream = sessionReads
        override val outputStream: OutputStream = toShell

        private val thread = Thread({
            try {
                val reader = shellReads.bufferedReader()
                while (true) {
                    val line = reader.readLine() ?: break
                    received += line
                    writeOut(line + "\n")
                    if (line.startsWith("echo __agt_done_") &&
                        line.endsWith(":$?")
                    ) {
                        if (answerSentinel) {
                            val marker = line.removePrefix("echo ").dropLast(3)
                            writeOut(marker + ":" + sentinelExitCode + "\n")
                        }
                    } else {
                        responder(line)?.let { writeOut(it) }
                    }
                }
            } catch (e: Exception) {
                // Streams closed by destroy(): the process is over.
            } finally {
                try { shellWrites.close() } catch (e: Exception) { }
                done.countDown()
            }
        }, "fake-shell").apply { isDaemon = true; start() }

        @Synchronized
        private fun writeOut(text: String) {
            try {
                shellWrites.write(text.toByteArray(Charsets.UTF_8))
                shellWrites.flush()
            } catch (e: Exception) {
                // The reader is gone; the output goes nowhere.
            }
        }

        override fun waitFor(): Int {
            done.await()
            return exitCode
        }

        override fun destroy() {
            destroyed = true
            exitCode = 137
            try { toShell.close() } catch (e: Exception) { }
            try { shellWrites.close() } catch (e: Exception) { }
        }

        companion object {
            private const val PIPE_SIZE = 65_536
        }
    }

    /** Hands out ShellSessions over fresh fake processes
     * and remembers every process it made, in order. */
    private class FakeShellFactory(
        private val responder: (String) -> String? = { line ->
            if (line.startsWith("echo ")) {
                line.removePrefix("echo ") + "\n"
            } else {
                "ran: $line\n"
            }
        },
        private val sentinelExitCode: Int = 0,
        private val answerSentinel: Boolean = true
    ) {
        val processes = CopyOnWriteArrayList<FakeShellProcess>()
        val received = CopyOnWriteArrayList<String>()

        fun newSession(): ShellSession = ShellSession {
            val process = FakeShellProcess(
                responder, sentinelExitCode, answerSentinel, received
            )
            processes += process
            process
        }
    }

    // ---- the server fixture ----

    private class FakeData : DashboardData {
        override fun hostStatus() = HostStatus("agt-test01", 0, 0, 0, 0, 23)
        override fun deployments() = emptyList<DashboardDeployment>()
        override fun deploymentLogs() = emptyList<DeploymentLogBlock>()
        override fun actionLog() = emptyList<String>()
        override fun timeline() = emptyList<TimelineEvent>()
    }

    private class Fixture(
        setPassword: Boolean,
        val factory: FakeShellFactory = FakeShellFactory()
    ) {
        val dir: File = Files.createTempDirectory("dashboard-terminal-test").toFile()
        val store = DashboardStore(File(dir, "dashboard.json"))
        val clock = AtomicLong(1_700_000_000_000L)
        val terminals = SessionTerminals(
            shellFactory = factory::newSession,
            nowMs = { clock.get() },
            idleTimeoutMs = 3_600_000L,
            commandWaitMs = 5_000L,
            sweepIntervalMs = 3_600_000L
        )
        val server = DashboardServer(
            store = store,
            data = FakeData(),
            terminal = terminals,
            port = 0,
            nowMs = { clock.get() },
            sessionTtlMs = 60_000L
        )

        init {
            if (setPassword) {
                store.setPasswordRecord(
                    PasswordChain.create(
                        listOf("terminal", "test", "phrase", "7").joinToString("-"),
                        iterations = 5_000
                    )
                )
            }
            assertTrue(server.start())
        }

        val port: Int get() = server.localPort

        fun close() {
            server.stop()
            dir.deleteRecursively()
        }
    }

    private data class HttpResult(
        val status: Int,
        val headers: Map<String, String>,
        val body: String
    ) {
        fun cookieValue(name: String): String? {
            val setCookie = headers["set-cookie"] ?: return null
            // A response can set several cookies; the parser
            // keeps every Set-Cookie line, joined by newlines.
            for (line in setCookie.split('\n')) {
                for (part in line.split(';')) {
                    val kv = part.trim().split('=', limit = 2)
                    if (kv.size == 2 && kv[0] == name) return kv[1]
                }
            }
            return null
        }
    }

    /** The CSRF token each session was issued, by session
     * token: the client half of the dashboard's CSRF pair,
     * carried the way a browser carries it (the cookie on
     * every request, the field in every form). */
    private val csrfBySession = HashMap<String, String>()

    private fun http(
        port: Int,
        method: String,
        path: String,
        form: Map<String, String>? = null,
        cookie: String? = null,
        rawCookie: String? = null
    ): HttpResult {
        // A browser's form always carries the session's CSRF
        // field; the client adds it the same way, unless the
        // form already names one.
        var effectiveForm = form
        val csrf = cookie?.let { csrfBySession[it] }
        if (method == "POST" && cookie != null && csrf != null) {
            val base = effectiveForm ?: emptyMap()
            if (!base.containsKey("csrf")) {
                effectiveForm = base + ("csrf" to csrf)
            }
        }
        val body = effectiveForm?.entries?.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val request = StringBuilder()
        request.append("$method $path HTTP/1.1\r\n")
        request.append("Host: 127.0.0.1:$port\r\n")
        if (rawCookie != null) {
            request.append("Cookie: $rawCookie\r\n")
        } else if (cookie != null) {
            val csrfPart = csrf?.let {
                "; ${DashboardServer.CSRF_COOKIE_NAME}=$it"
            } ?: ""
            request.append(
                "Cookie: ${DashboardServer.COOKIE_NAME}=$cookie$csrfPart\r\n"
            )
        }
        if (body != null) {
            request.append("Content-Type: application/x-www-form-urlencoded\r\n")
            request.append("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n")
        }
        request.append("\r\n")
        if (body != null) request.append(body)
        Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
            socket.soTimeout = 10_000
            val out = socket.getOutputStream()
            out.write(request.toString().toByteArray(Charsets.UTF_8))
            out.flush()
            val raw = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            val split = raw.indexOf("\r\n\r\n")
            assertTrue("response has a header block: $raw", split >= 0)
            val head = raw.substring(0, split)
            val responseBody = raw.substring(split + 4)
            val lines = head.split("\r\n")
            val status = lines[0].split(' ')[1].toInt()
            val headers = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[key] = if (key in headers) {
                        headers[key] + "\n" + value
                    } else {
                        value
                    }
                }
            }
            return HttpResult(status, headers, responseBody)
        }
    }

    private fun sessionCookie(f: Fixture): String {
        // The browser flow: post the password alone.
        val result = http(
            f.port, "POST", "/signin",
            form = mapOf("password" to password)
        )
        assertEquals(303, result.status)
        val cookie = result.cookieValue(DashboardServer.COOKIE_NAME)
        assertNotNull(cookie)
        val csrf = result.cookieValue(DashboardServer.CSRF_COOKIE_NAME)
        assertNotNull(csrf)
        csrfBySession[cookie!!] = csrf!!
        return cookie
    }

    // ---- the gate ----

    @Test
    fun terminalIsBehindTheSetupGateBeforeAnyPasswordIsSet() {
        val f = Fixture(setPassword = false)
        try {
            // While no password is set, the website is the
            // first run setup and nothing else: the terminal
            // address redirects to the home page, where the
            // setup page lives.
            val page = http(f.port, "GET", "/terminal")
            assertEquals(303, page.status)
            assertEquals("/", page.headers["location"])
            val post = http(
                f.port, "POST", "/terminal",
                form = mapOf("command" to "echo hi")
            )
            assertEquals(303, post.status)
            assertEquals("/", post.headers["location"])
            // No shell was started behind the setup gate.
            assertTrue(f.factory.processes.isEmpty())
        } finally {
            f.close()
        }
    }

    @Test
    fun terminalRedirectsToSignInWithoutASession() {
        val f = Fixture(setPassword = true)
        try {
            val page = http(f.port, "GET", "/terminal")
            assertEquals(303, page.status)
            assertEquals("/signin", page.headers["location"])
            val post = http(
                f.port, "POST", "/terminal",
                form = mapOf("command" to "echo hi")
            )
            assertEquals(303, post.status)
            assertEquals("/signin", post.headers["location"])
            val bogus = http(f.port, "GET", "/terminal", cookie = "not-a-token")
            assertEquals(303, bogus.status)
            assertTrue(f.factory.processes.isEmpty())
        } finally {
            f.close()
        }
    }

    // ---- the round trip ----

    @Test
    fun commandRoundTripRendersItsOutput() {
        val f = Fixture(setPassword = true)
        try {
            val cookie = sessionCookie(f)
            val result = http(
                f.port, "POST", "/terminal",
                form = mapOf("command" to "echo hello dashboard"),
                cookie = cookie
            )
            assertEquals(200, result.status)
            assertTrue(result.body.contains("hello dashboard"))
            // The marker plumbing never reaches the page.
            assertFalse(result.body.contains("__agt_done_"))
            assertTrue(result.body.contains("""action="/terminal""""))
            // The transcript persists across renders: a
            // plain page load shows the same session's shell.
            val page = http(f.port, "GET", "/terminal", cookie = cookie)
            assertEquals(200, page.status)
            assertTrue(page.body.contains("hello dashboard"))
            assertTrue(page.body.contains("Terminal"))
            assertEquals(1, f.factory.processes.size)
        } finally {
            f.close()
        }
    }

    @Test
    fun hostileShellOutputIsEscaped() {
        val factory = FakeShellFactory(responder = { line ->
            if (line == "bad") {
                "<script>alert(1)</script>\n"
            } else if (line.startsWith("echo ")) {
                line.removePrefix("echo ") + "\n"
            } else {
                "ran: $line\n"
            }
        })
        val f = Fixture(setPassword = true, factory = factory)
        try {
            val cookie = sessionCookie(f)
            val result = http(
                f.port, "POST", "/terminal",
                form = mapOf("command" to "bad"),
                cookie = cookie
            )
            assertEquals(200, result.status)
            assertTrue(
                result.body.contains("&lt;script&gt;alert(1)&lt;/script&gt;")
            )
            assertFalse(result.body.contains("<script>alert(1)</script>"))
        } finally {
            f.close()
        }
    }

    @Test
    fun signOutClosesTheSessionsShell() {
        val f = Fixture(setPassword = true)
        try {
            val cookie = sessionCookie(f)
            val page = http(f.port, "GET", "/terminal", cookie = cookie)
            assertEquals(200, page.status)
            assertEquals(1, f.factory.processes.size)
            val out = http(f.port, "POST", "/signout", cookie = cookie)
            assertEquals(303, out.status)
            // The close lands on the process: poll briefly,
            // the destroy crosses a thread boundary.
            val deadline = System.currentTimeMillis() + 2_000
            while (!f.factory.processes[0].destroyed &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(20)
            }
            assertTrue(f.factory.processes[0].destroyed)
            // And the session is gone with its shell.
            val after = http(f.port, "GET", "/terminal", cookie = cookie)
            assertEquals(303, after.status)
        } finally {
            f.close()
        }
    }

    // ---- the seam: caps and closing paths ----

    @Test
    fun overlongCommandIsRefusedAndNeverSent() {
        val factory = FakeShellFactory()
        val terminals = SessionTerminals(
            shellFactory = factory::newSession,
            nowMs = { 1_000L },
            sweepIntervalMs = 3_600_000L
        )
        try {
            val command = "echo " + "x".repeat(SessionTerminals.MAX_COMMAND_CHARS)
            val view = terminals.runCommand("s1", command)
            assertTrue(view.notice!!.contains("was not run"))
            assertTrue(
                view.notice!!.contains(
                    SessionTerminals.MAX_COMMAND_CHARS.toString()
                )
            )
            // Nothing over the cap reached the shell.
            assertTrue(factory.received.none { it.length > SessionTerminals.MAX_COMMAND_CHARS })
            assertFalse(factory.received.any { it.contains("xxxx") })
        } finally {
            terminals.closeAll()
        }
    }

    @Test
    fun transcriptTailIsBounded() {
        val factory = FakeShellFactory(responder = { line ->
            if (line == "flood") {
                "x".repeat(150_000) + "\nTAIL-END\n"
            } else if (line.startsWith("echo ")) {
                line.removePrefix("echo ") + "\n"
            } else {
                "ran: $line\n"
            }
        })
        val terminals = SessionTerminals(
            shellFactory = factory::newSession,
            nowMs = { 1_000L },
            commandWaitMs = 10_000L,
            sweepIntervalMs = 3_600_000L
        )
        try {
            val view = terminals.runCommand("s1", "flood")
            assertTrue(
                "tail is capped: ${view.transcript.length}",
                view.transcript.length <= SessionTerminals.TRANSCRIPT_TAIL_CHARS
            )
            assertTrue(view.transcript.endsWith("TAIL-END"))
        } finally {
            terminals.closeAll()
        }
    }

    @Test
    fun idleShellIsClosedByTheSweep() {
        val factory = FakeShellFactory()
        val clock = AtomicLong(10_000L)
        val terminals = SessionTerminals(
            shellFactory = factory::newSession,
            nowMs = { clock.get() },
            idleTimeoutMs = 1_000L,
            sweepIntervalMs = 3_600_000L
        )
        try {
            terminals.runCommand("s1", "echo hi")
            assertEquals(1, factory.processes.size)
            assertEquals(0, terminals.closeIdleSessions())
            clock.addAndGet(1_001L)
            assertEquals(1, terminals.closeIdleSessions())
            assertTrue(factory.processes[0].destroyed)
            // The next use starts a fresh shell.
            terminals.view("s1")
            assertEquals(2, factory.processes.size)
        } finally {
            terminals.closeAll()
        }
    }

    @Test
    fun sweeperExitsWhenNoSessionsStand() {
        fun sweeperThreads(): Int =
            Thread.getAllStackTraces().keys.count {
                it.name == "agt-dashboard-terminal-sweeper" &&
                    it.isAlive
            }
        val baseline = sweeperThreads()
        val factory = FakeShellFactory()
        val terminals = SessionTerminals(
            shellFactory = factory::newSession,
            sweepIntervalMs = 50L
        )
        try {
            terminals.view("s1")
            assertTrue(sweeperThreads() > baseline)
            terminals.closeSession("s1")
            // The sweeper wakes, finds no sessions, and
            // exits instead of sweeping an empty map for
            // the life of the process.
            val deadline = System.currentTimeMillis() + 5_000L
            while (sweeperThreads() > baseline &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(25L)
            }
            assertEquals(baseline, sweeperThreads())
            // The next session raises a fresh sweeper and
            // a fresh shell.
            terminals.view("s1")
            assertEquals(2, factory.processes.size)
            assertTrue(sweeperThreads() > baseline)
        } finally {
            terminals.closeAll()
        }
    }

    @Test
    fun unansweredCommandReportsStillRunning() {
        val factory = FakeShellFactory(answerSentinel = false)
        val terminals = SessionTerminals(
            shellFactory = factory::newSession,
            nowMs = { 1_000L },
            commandWaitMs = 300L,
            sweepIntervalMs = 3_600_000L
        )
        try {
            val view = terminals.runCommand("s1", "sleep 60")
            assertTrue(view.running)
            assertTrue(view.notice!!.contains("still running"))
        } finally {
            terminals.closeAll()
        }
    }

    @Test
    fun nonZeroExitIsReportedInTheNotice() {
        val factory = FakeShellFactory(sentinelExitCode = 3)
        val terminals = SessionTerminals(
            shellFactory = factory::newSession,
            nowMs = { 1_000L },
            sweepIntervalMs = 3_600_000L
        )
        try {
            val view = terminals.runCommand("s1", "false")
            assertTrue(view.notice!!.contains("code 3"))
        } finally {
            terminals.closeAll()
        }
    }

    @Test
    fun resizeReachesTheSessionShellClamped() {
        // The web surface road: POST /api/terminal/resize lands
        // in SessionTerminals.resize, which must forward the
        // browser console size through ShellSession to the
        // process, where the native pty applies it with
        // setWindowSize. Out of range sizes clamp at the
        // session, never reaching the kernel raw.
        val factory = FakeShellFactory()
        val terminals = SessionTerminals(
            shellFactory = factory::newSession,
            nowMs = { 1_000L },
            sweepIntervalMs = 3_600_000L
        )
        try {
            val view = terminals.resize("s1", 37, 121)
            assertTrue(view.running)
            terminals.resize("s1", 1, 9_999)
            assertEquals(1, factory.processes.size)
            assertEquals(
                listOf(37 to 121, 5 to 1000),
                factory.processes[0].resizes.toList()
            )
        } finally {
            terminals.closeAll()
        }
    }

    @Test
    fun shellStartFailureRendersAsAFailedView() {
        val terminals = SessionTerminals(
            shellFactory = { throw IllegalStateException("no bash here") },
            nowMs = { 1_000L },
            sweepIntervalMs = 3_600_000L
        )
        try {
            val view = terminals.view("s1")
            assertFalse(view.running)
            assertTrue(view.failed)
            assertTrue(view.notice!!.contains("could not be started"))
            assertTrue(view.notice!!.contains("no bash here"))
            val ran = terminals.runCommand("s1", "echo hi")
            assertTrue(ran.failed)
        } finally {
            terminals.closeAll()
        }
    }
}
