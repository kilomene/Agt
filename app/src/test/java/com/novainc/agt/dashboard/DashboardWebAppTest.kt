package com.novainc.agt.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.net.URLEncoder
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong

/**
 * The dashboard web app build over real loopback sockets:
 * the live Overview endpoint behind the session gate, the
 * fragment answers the shell page swaps in place, the
 * terminal's streaming endpoints, and sign in passing
 * with the password alone from any browser shape, across
 * an app restart included: the anonymous proof cookie
 * this form once required kept refusing real sign ins
 * whenever a browser did not return it exactly as minted.
 */
class DashboardWebAppTest {

    private val password = listOf("webapp", "test", "phrase", "3").joinToString("-")

    private class FakeData : DashboardData {
        override fun hostStatus() = HostStatus(
            deviceId = "agt-test01",
            deploymentsRunning = 4,
            deploymentsTotal = 5,
            jobsTotal = 1284,
            addonsTotal = 3,
            specVersion = 23
        )

        override fun deployments(): List<DashboardDeployment> = emptyList()
        override fun deploymentLogs(): List<DeploymentLogBlock> = emptyList()
        override fun actionLog(): List<String> = emptyList()
        override fun timeline(): List<TimelineEvent> = emptyList()

        override fun deviceMetrics() = DeviceMetrics(
            model = "Xiaomi 220333QAG",
            androidRelease = "13",
            uptimeMs = 47_880_000L,
            cpuLoadPercent = 8.6,
            cpuCores = 8,
            cpuTempC = null,
            batteryPercent = 75,
            batteryCharging = false,
            batteryTempC = 40.7,
            memoryUsedBytes = 2_362_232_012L,
            memoryTotalBytes = 3_865_470_566L,
            storageUsedBytes = 27_000_000_000L,
            storageTotalBytes = 45_900_000_000L,
            networkDownBps = 6900L,
            networkUpBps = 7600L,
            cpuSeries = listOf(6.0, 9.0, 8.6),
            networkDownSeries = listOf(3200.0, 6900.0),
            networkUpSeries = listOf(2100.0, 7600.0),
            memorySeries = listOf(55.0, 61.1)
        )

        override fun connections() = listOf(
            ConnectionView("PocketBase", "running", "the desk inside this app")
        )
    }

    /** A terminal seam with a small scripted transcript:
     * input lands in it, polls read it back by offset. */
    private class FakeTerminal : DashboardTerminal {
        private val text = StringBuilder("agt@phone:~$ ")
        var closed = false

        override fun view(sessionKey: String) =
            TerminalView(text.toString(), running = true, notice = null, failed = false)

        override fun runCommand(sessionKey: String, command: String) = view(sessionKey)

        override fun sendInput(sessionKey: String, input: String): TerminalView {
            text.append(input)
            if (input.endsWith("\n")) text.append("answer\nagt@phone:~$ ")
            return view(sessionKey)
        }

        override fun transcriptSince(sessionKey: String, offset: Int): TerminalChunk {
            val all = text.toString()
            return if (offset < 0 || offset > all.length) {
                TerminalChunk(all, all.length, running = true, resync = true)
            } else {
                TerminalChunk(
                    all.substring(offset), all.length, running = true, resync = false
                )
            }
        }

        override fun isRunning(sessionKey: String) = true

        override fun closeSession(sessionKey: String) {
            closed = true
        }

        override fun closeAll() { }
    }

    private class Fixture(val dir: File) {
        val store = DashboardStore(File(dir, "dashboard.json"))
        val clock = AtomicLong(1_700_000_000_000L)
        val terminal = FakeTerminal()
        var server: DashboardServer? = null

        fun start(): DashboardServer {
            val s = DashboardServer(
                store = store,
                data = FakeData(),
                terminal = terminal,
                port = 0,
                nowMs = { clock.get() },
                sessionTtlMs = 60_000L,
                maxFailures = 3,
                cooldownMs = 30_000L
            )
            assertTrue(s.start())
            server = s
            return s
        }

        fun stop() {
            server?.stop()
            server = null
        }

        val port: Int get() = server!!.localPort
    }

    private data class HttpResult(
        val status: Int,
        val headers: Map<String, String>,
        val body: String
    ) {
        fun cookieValue(name: String): String? {
            val setCookie = headers["set-cookie"] ?: return null
            for (line in setCookie.split('\n')) {
                for (part in line.split(';')) {
                    val kv = part.trim().split('=', limit = 2)
                    if (kv.size == 2 && kv[0] == name) return kv[1]
                }
            }
            return null
        }
    }

    private fun http(
        port: Int,
        method: String,
        path: String,
        form: Map<String, String>? = null,
        rawCookie: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): HttpResult {
        val body = form?.entries?.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val request = StringBuilder()
        request.append("$method $path HTTP/1.1\r\n")
        request.append("Host: 127.0.0.1:$port\r\n")
        if (rawCookie != null) request.append("Cookie: $rawCookie\r\n")
        for ((k, v) in extraHeaders) request.append("$k: $v\r\n")
        if (body != null) {
            request.append("Content-Type: application/x-www-form-urlencoded\r\n")
            request.append(
                "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n"
            )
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
            assertTrue("response has a header block", split >= 0)
            val head = raw.substring(0, split)
            val lines = head.split("\r\n")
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
            return HttpResult(
                lines[0].split(' ')[1].toInt(), headers, raw.substring(split + 4)
            )
        }
    }

    private fun newFixture(): Fixture {
        val dir = Files.createTempDirectory("dashboard-webapp-test").toFile()
        val f = Fixture(dir)
        f.store.setPasswordRecord(PasswordChain.create(password, iterations = 5_000))
        f.start()
        return f
    }

    /** Sign in and answer the session cookie pair a browser
     * would carry: the session token and the CSRF token. */
    private fun signIn(f: Fixture): Pair<String, String> {
        val result = http(
            f.port, "POST", "/signin",
            form = mapOf("password" to password)
        )
        assertEquals(303, result.status)
        val session = result.cookieValue(DashboardServer.COOKIE_NAME)
        val csrf = result.cookieValue(DashboardServer.CSRF_COOKIE_NAME)
        assertNotNull(session)
        assertNotNull(csrf)
        return session!! to csrf!!
    }

    private fun sessionCookieHeader(session: String, csrf: String): String =
        "${DashboardServer.COOKIE_NAME}=$session; " +
            "${DashboardServer.CSRF_COOKIE_NAME}=$csrf"

    // ---- the live Overview endpoint ----

    @Test
    fun overviewEndpointAnswersJsonBehindTheGate() {
        val f = newFixture()
        try {
            val refused = http(f.port, "GET", "/api/overview")
            assertEquals(401, refused.status)
            assertTrue(refused.body.contains("signed out"))

            val (session, csrf) = signIn(f)
            val ok = http(
                f.port, "GET", "/api/overview",
                rawCookie = sessionCookieHeader(session, csrf)
            )
            assertEquals(200, ok.status)
            assertTrue(
                ok.headers["content-type"]?.contains("application/json") == true
            )
            assertTrue(ok.body.contains("\"cpuPercent\":8.6"))
            assertTrue(ok.body.contains("\"running\":4"))
            assertTrue(ok.body.contains("\"name\":\"PocketBase\""))
        } finally {
            f.stop()
            f.dir.deleteRecursively()
        }
    }

    // ---- fragments ----

    @Test
    fun fragmentAnswerCarriesOnlyTheMainRegion() {
        val f = newFixture()
        try {
            val (session, csrf) = signIn(f)
            val full = http(
                f.port, "GET", "/",
                rawCookie = sessionCookieHeader(session, csrf)
            )
            assertEquals(200, full.status)
            assertTrue(full.body.contains("<aside"))
            assertTrue(full.body.contains("agt-csrf"))

            val frag = http(
                f.port, "GET", "/",
                rawCookie = sessionCookieHeader(session, csrf),
                extraHeaders = mapOf("X-Agt-Frag" to "1")
            )
            assertEquals(200, frag.status)
            assertFalse(frag.body.contains("<aside"))
            assertFalse(frag.body.contains("<!DOCTYPE"))
            assertTrue(frag.body.contains("Overview"))
            assertEquals("Overview", frag.headers["x-agt-title"])
        } finally {
            f.stop()
            f.dir.deleteRecursively()
        }
    }

    // ---- the terminal endpoints ----

    @Test
    fun terminalPageIsTheLiveConsole() {
        val f = newFixture()
        try {
            val (session, csrf) = signIn(f)
            val page = http(
                f.port, "GET", "/terminal",
                rawCookie = sessionCookieHeader(session, csrf)
            )
            assertEquals(200, page.status)
            assertTrue(page.body.contains("id=\"term-out\""))
            assertTrue(page.body.contains("id=\"term-text\""))
            assertTrue(page.body.contains("id=\"term-line\""))
            assertTrue(page.body.contains("id=\"term-input\" class=\"console-keys\""))
            assertTrue(page.body.contains("Connected to the phone shell"))
            assertFalse(page.body.contains("console-input-row"))
            assertFalse(page.body.contains("class=\"term-form\""))
        } finally {
            f.stop()
            f.dir.deleteRecursively()
        }
    }

    @Test
    fun terminalInputAndPollStreamTheTranscript() {
        val f = newFixture()
        try {
            val (session, csrf) = signIn(f)
            val cookies = sessionCookieHeader(session, csrf)

            val sent = http(
                f.port, "POST", "/api/terminal/input",
                form = mapOf("keys" to "uptime\n", "csrf" to csrf),
                rawCookie = cookies
            )
            assertEquals(200, sent.status)
            assertTrue(sent.body.contains("\"running\":true"))

            val poll = http(
                f.port, "GET", "/api/terminal/poll?since=0&wait=0",
                rawCookie = cookies
            )
            assertEquals(200, poll.status)
            assertTrue(poll.body.contains("uptime"))
            assertTrue(poll.body.contains("answer"))

            val refused = http(
                f.port, "POST", "/api/terminal/input",
                form = mapOf("keys" to "ls\n", "csrf" to "wrong"),
                rawCookie = cookies
            )
            assertEquals(403, refused.status)
        } finally {
            f.stop()
            f.dir.deleteRecursively()
        }
    }

    // ---- sign in passes from any browser ----

    @Test
    fun signInNeedsNoCookieAndSurvivesAnAppRestart() {
        val dir = Files.createTempDirectory("dashboard-webapp-restart").toFile()
        val f = Fixture(dir)
        try {
            f.store.setPasswordRecord(
                PasswordChain.create(password, iterations = 5_000)
            )
            f.start()
            // The page mints nothing: no proof cookie, no
            // token field for a browser to lose or overwrite.
            val page = http(f.port, "GET", "/signin")
            assertEquals(200, page.status)
            assertEquals(
                null, page.cookieValue(DashboardServer.ANON_COOKIE_NAME)
            )
            assertFalse(page.body.contains("name=\"csrf\""))
            // The site icon is answered directly with the
            // AGT mark, never redirected through sign in,
            // and the page head links it.
            assertTrue(
                page.body.contains(
                    """<link rel="icon" type="image/svg+xml" href="/favicon.svg">"""
                )
            )
            val icon = http(f.port, "GET", "/favicon.svg")
            assertEquals(200, icon.status)
            assertTrue(icon.body.contains("<svg"))
            assertTrue(icon.body.contains("#D9A62E"))

            // The app dies and a new server starts over the
            // same store file. The password alone still
            // signs in, with no cookie carried across.
            f.stop()
            f.start()
            val result = http(
                f.port, "POST", "/signin",
                form = mapOf("password" to password)
            )
            assertEquals(303, result.status)
            assertNotNull(result.cookieValue(DashboardServer.COOKIE_NAME))

            // A sandboxed frame sends an Origin of null; the
            // saved login road passes that shape too.
            val framed = http(
                f.port, "POST", "/signin",
                form = mapOf("password" to password),
                extraHeaders = mapOf("Origin" to "null")
            )
            assertEquals(303, framed.status)

            // The wrong password is still refused as a wrong
            // password, and mints no session.
            val wrong = http(
                f.port, "POST", "/signin",
                form = mapOf("password" to "not the password")
            )
            assertEquals(401, wrong.status)
            assertTrue(wrong.body.contains("That password does not match."))
            assertEquals(null, wrong.cookieValue(DashboardServer.COOKIE_NAME))
        } finally {
            f.stop()
            dir.deleteRecursively()
        }
    }
}
