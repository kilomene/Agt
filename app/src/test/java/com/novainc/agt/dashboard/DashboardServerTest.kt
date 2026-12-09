package com.novainc.agt.dashboard

import com.novainc.agt.core.AgtConfig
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
 * The dashboard web server over real loopback sockets on an
 * ephemeral port, against a fake DashboardData with fixed
 * values and a fake clock: the locked state, the sign in
 * gate, session issue, expiry and sign out, the rate limit
 * and its cooling delay, the theme switch, and every page
 * rendering the fake store's real values. One request in
 * flight at a time, so every assertion is deterministic.
 */
class DashboardServerTest {

    private val password = listOf("server", "test", "phrase", "9").joinToString("-")
    private val wrongPassword = listOf("server", "wrong", "phrase", "9").joinToString("-")

    private class FakeData : DashboardData {
        override fun hostStatus() = HostStatus(
            deviceId = "agt-test01",
            deploymentsRunning = 2,
            deploymentsTotal = 3,
            jobsTotal = 41,
            addonsTotal = 5,
            specVersion = 22
        )

        override fun deployments() = listOf(
            DashboardDeployment(
                id = "d1",
                name = "<script>alert(1)</script>",
                status = "running",
                port = 8080,
                slug = "evil-app",
                activeProfile = "production",
                lastTriggerSource = "git auto deploy",
                lastTriggerAt = 1_700_000_000_000L,
                createdAt = 1_699_000_000_000L
            ),
            DashboardDeployment(
                id = "d2",
                name = "plain app",
                status = "stopped",
                port = 0,
                slug = "",
                activeProfile = "",
                lastTriggerSource = null,
                lastTriggerAt = null,
                createdAt = 1_698_000_000_000L
            )
        )

        override fun deploymentLogs() = listOf(
            DeploymentLogBlock(
                "d1", "evil <b>name</b>",
                listOf("line one", "listening on <port>")
            )
        )

        override fun actionLog() = listOf("""{"action":"deploy"}""")

        override fun timeline() = listOf(
            TimelineEvent(
                1_700_000_000_000L, "App exit: CRASH", "com.example · blew up <badly>"
            )
        )
    }

    /** A terminal seam that never starts a shell: these
     * tests cover the gate and the read pages; the terminal
     * itself is covered by DashboardTerminalTest. */
    private class FakeTerminal : DashboardTerminal {
        override fun view(sessionKey: String) =
            TerminalView("", running = true, notice = null, failed = false)

        override fun runCommand(sessionKey: String, command: String) =
            view(sessionKey)

        override fun closeSession(sessionKey: String) { }

        override fun closeAll() { }
    }

    private class Fixture(setPassword: Boolean) {
        val dir: File = Files.createTempDirectory("dashboard-server-test").toFile()
        val store = DashboardStore(File(dir, "dashboard.json"))
        val clock = AtomicLong(1_700_000_000_000L)
        val server = DashboardServer(
            store = store,
            data = FakeData(),
            terminal = FakeTerminal(),
            port = 0,
            nowMs = { clock.get() },
            sessionTtlMs = 60_000L,
            maxFailures = 3,
            cooldownMs = 30_000L
        )

        init {
            if (setPassword) {
                // Fast rounds for the fixture's record: the
                // chain's production count is pinned in
                // PasswordChainTest, and the store keeps
                // whatever record it is handed.
                store.setPasswordRecord(
                    PasswordChain.create(
                        listOf("server", "test", "phrase", "9").joinToString("-"),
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

    // ---- a minimal HTTP client over a raw socket ----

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
        extraHeaders: Map<String, String> = emptyMap(),
        rawCookie: String? = null,
        sendCsrf: Boolean = true
    ): HttpResult {
        // A browser's form always carries the session's CSRF
        // field; the client adds it the same way, unless the
        // form already names one (the refusal tests) or the
        // test turns it off.
        var effectiveForm = form
        val csrf = cookie?.let { csrfBySession[it] }
        if (method == "POST" && cookie != null && csrf != null && sendCsrf) {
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
        for ((k, v) in extraHeaders) request.append("$k: $v\r\n")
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

    /** One sign in attempt the way a browser makes it: load
     * the sign in page, take the anonymous double submit
     * token it sets, and post the password with the token as
     * both the cookie and the form field. A locked dashboard
     * sets no token; the post then goes without the pair and
     * answers with the locked refusal, as it always has. */
    private fun signIn(f: Fixture, presented: String): HttpResult {
        val page = http(f.port, "GET", "/signin")
        val anon = page.cookieValue(DashboardServer.ANON_COOKIE_NAME)
        return if (anon != null) {
            http(
                f.port, "POST", "/signin",
                form = mapOf("password" to presented, "csrf" to anon),
                rawCookie = "${DashboardServer.ANON_COOKIE_NAME}=$anon"
            )
        } else {
            http(
                f.port, "POST", "/signin",
                form = mapOf("password" to presented)
            )
        }
    }

    private fun sessionCookie(f: Fixture): String {
        val result = signIn(f, password)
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
    fun lockedBeforeAnyPasswordIsSet() {
        val f = Fixture(setPassword = false)
        try {
            val home = http(f.port, "GET", "/")
            assertEquals(403, home.status)
            assertTrue(home.body.contains("Dashboard locked"))
            // No store data leaks through the locked page.
            assertFalse(home.body.contains("agt-test01"))
            val deployments = http(f.port, "GET", "/deployments")
            assertEquals(403, deployments.status)
            assertTrue(deployments.body.contains("Dashboard locked"))
            val attempt = signIn(f, password)
            assertEquals(403, attempt.status)
            assertTrue(attempt.body.contains("Dashboard locked"))
        } finally {
            f.close()
        }
    }

    @Test
    fun signInPageAndRedirectsWhenPasswordSet() {
        val f = Fixture(setPassword = true)
        try {
            val page = http(f.port, "GET", "/signin")
            assertEquals(200, page.status)
            assertTrue(page.body.contains("""name="password""""))
            val home = http(f.port, "GET", "/")
            assertEquals(303, home.status)
            assertEquals("/signin", home.headers["location"])
            for (path in listOf("/deployments", "/logs", "/timeline")) {
                val r = http(f.port, "GET", path)
                assertEquals(path, 303, r.status)
                assertEquals(path, "/signin", r.headers["location"])
            }
            val bogus = http(
                f.port, "GET", "/", cookie = "not-a-real-token"
            )
            assertEquals(303, bogus.status)
        } finally {
            f.close()
        }
    }

    @Test
    fun wrongPasswordIsRefusedWithoutASession() {
        val f = Fixture(setPassword = true)
        try {
            val result = signIn(f, wrongPassword)
            assertEquals(401, result.status)
            assertTrue(result.body.contains("does not match"))
            assertEquals(null, result.cookieValue(DashboardServer.COOKIE_NAME))
            assertTrue(
                DashboardSettingsAccess.storedSessions(f.store.load()).isEmpty()
            )
        } finally {
            f.close()
        }
    }

    @Test
    fun rightPasswordSignsInAndEveryPageRendersRealValues() {
        val f = Fixture(setPassword = true)
        try {
            val result = signIn(f, password)
            assertEquals(303, result.status)
            assertEquals("/", result.headers["location"])
            val setCookie = result.headers["set-cookie"]
                ?: throw AssertionError("sign in set no cookie")
            assertTrue(setCookie.contains("HttpOnly"))
            assertTrue(setCookie.contains("SameSite=Strict"))
            assertTrue(setCookie.contains("Path=/"))
            // The session cookie carries Secure: the remote
            // path is HTTPS through the tunnel.
            assertTrue(setCookie.contains("Secure"))
            // And the session's CSRF token rides its own
            // cookie beside it.
            assertNotNull(result.cookieValue(DashboardServer.CSRF_COOKIE_NAME))
            val cookie = result.cookieValue(DashboardServer.COOKIE_NAME)!!

            val home = http(f.port, "GET", "/", cookie = cookie)
            assertEquals(200, home.status)
            assertTrue(home.body.contains("agt-test01"))
            assertTrue(home.body.contains(">41</div>"))
            assertTrue(home.body.contains(">22</div>"))

            val deployments = http(f.port, "GET", "/deployments", cookie = cookie)
            assertEquals(200, deployments.status)
            assertTrue(
                deployments.body.contains("&lt;script&gt;alert(1)&lt;/script&gt;")
            )
            assertFalse(deployments.body.contains("<script>alert(1)</script>"))
            assertTrue(deployments.body.contains("evil-app-agt.novamail.store"))
            assertTrue(deployments.body.contains("production"))
            assertTrue(deployments.body.contains("git auto deploy"))
            assertTrue(deployments.body.contains("plain app"))

            val logs = http(f.port, "GET", "/logs", cookie = cookie)
            assertEquals(200, logs.status)
            assertTrue(logs.body.contains("line one"))
            assertTrue(logs.body.contains("listening on &lt;port&gt;"))
            assertTrue(logs.body.contains("&quot;action&quot;"))

            val timeline = http(f.port, "GET", "/timeline", cookie = cookie)
            assertEquals(200, timeline.status)
            assertTrue(timeline.body.contains("App exit: CRASH"))
            assertTrue(timeline.body.contains("blew up &lt;badly&gt;"))
            assertTrue(timeline.body.contains("2023-11-14 22:13:20 UTC"))
        } finally {
            f.close()
        }
    }

    @Test
    fun sessionExpiresOnTheClock() {
        val f = Fixture(setPassword = true)
        try {
            val cookie = sessionCookie(f)
            assertEquals(200, http(f.port, "GET", "/", cookie = cookie).status)
            f.clock.addAndGet(59_000L)
            assertEquals(200, http(f.port, "GET", "/", cookie = cookie).status)
            f.clock.addAndGet(2_000L)
            val expired = http(f.port, "GET", "/", cookie = cookie)
            assertEquals(303, expired.status)
            assertEquals("/signin", expired.headers["location"])
        } finally {
            f.close()
        }
    }

    @Test
    fun signOutDestroysTheSession() {
        val f = Fixture(setPassword = true)
        try {
            val cookie = sessionCookie(f)
            assertEquals(200, http(f.port, "GET", "/", cookie = cookie).status)
            val out = http(f.port, "POST", "/signout", cookie = cookie)
            assertEquals(303, out.status)
            assertEquals("/signin", out.headers["location"])
            val after = http(f.port, "GET", "/", cookie = cookie)
            assertEquals(303, after.status)
            assertTrue(
                DashboardSettingsAccess.storedSessions(f.store.load()).isEmpty()
            )
        } finally {
            f.close()
        }
    }

    @Test
    fun rateLimitCoolsDownAndThenReleases() {
        val f = Fixture(setPassword = true)
        try {
            repeat(3) {
                assertEquals(401, signIn(f, wrongPassword).status)
            }
            // The cooling delay refuses even the right
            // password, with the refusal page and no form.
            val cooled = signIn(f, password)
            assertEquals(429, cooled.status)
            assertTrue(cooled.body.contains("Too many attempts"))
            assertFalse(cooled.body.contains("""name="password""""))
            assertTrue(cooled.headers.containsKey("retry-after"))
            // Still cooling just before the delay ends.
            f.clock.addAndGet(29_000L)
            assertEquals(429, signIn(f, password).status)
            // Past the delay the right password signs in.
            f.clock.addAndGet(2_000L)
            val released = signIn(f, password)
            assertEquals(303, released.status)
        } finally {
            f.close()
        }
    }

    @Test
    fun aSuccessClearsTheFailureCount() {
        val f = Fixture(setPassword = true)
        try {
            assertEquals(401, signIn(f, wrongPassword).status)
            assertEquals(401, signIn(f, wrongPassword).status)
            assertEquals(303, signIn(f, password).status)
            // Two more failures do not reach the limit of
            // three, because the success reset the count.
            assertEquals(401, signIn(f, wrongPassword).status)
            assertEquals(401, signIn(f, wrongPassword).status)
            assertEquals(303, signIn(f, password).status)
        } finally {
            f.close()
        }
    }

    @Test
    fun themeSwitchAppliesToEveryPageAndPersists() {
        val f = Fixture(setPassword = true)
        try {
            val switched = http(
                f.port, "POST", "/theme", form = mapOf("theme" to "light")
            )
            assertEquals(303, switched.status)
            val signInPage = http(f.port, "GET", "/signin")
            assertTrue(signInPage.body.contains("""data-theme="light""""))
            val cookie = sessionCookie(f)
            val home = http(f.port, "GET", "/", cookie = cookie)
            assertTrue(home.body.contains("""data-theme="light""""))
            // The choice is in the store, so a fresh store
            // over the same file (the next app start) keeps it.
            assertEquals(
                DashboardSettingsAccess.THEME_LIGHT,
                DashboardStore(File(f.dir, "dashboard.json")).theme()
            )
            // An unknown theme name is refused by the store
            // and the current choice stands.
            http(f.port, "POST", "/theme", form = mapOf("theme" to "neon"))
            val after = http(f.port, "GET", "/signin")
            assertTrue(after.body.contains("""data-theme="light""""))
        } finally {
            f.close()
        }
    }

    @Test
    fun themeSwitchReturnsToThePageItWasMadeFrom() {
        val f = Fixture(setPassword = true)
        try {
            val cookie = sessionCookie(f)
            val switched = http(
                f.port, "POST", "/theme",
                form = mapOf("theme" to "light"),
                cookie = cookie,
                extraHeaders = mapOf(
                    "Referer" to "http://127.0.0.1:${f.port}/deployments"
                )
            )
            assertEquals(303, switched.status)
            assertEquals("/deployments", switched.headers["location"])
            // A same host referer outside the known paths
            // falls back to the home page, never to the
            // referer's own path.
            val unlisted = http(
                f.port, "POST", "/theme",
                form = mapOf("theme" to "dark"),
                cookie = cookie,
                extraHeaders = mapOf(
                    "Referer" to "http://127.0.0.1:${f.port}/elsewhere"
                )
            )
            assertEquals(303, unlisted.status)
            assertEquals("/", unlisted.headers["location"])
            // A foreign referer refuses the post outright
            // under Origin validation, and the theme stands.
            val foreign = http(
                f.port, "POST", "/theme",
                form = mapOf("theme" to "light"),
                cookie = cookie,
                extraHeaders = mapOf(
                    "Referer" to "https://example.invalid/elsewhere"
                )
            )
            assertEquals(403, foreign.status)
            assertEquals(
                DashboardSettingsAccess.THEME_DARK,
                DashboardStore(File(f.dir, "dashboard.json")).theme()
            )
        } finally {
            f.close()
        }
    }

    // ---- CSRF and Origin ----

    @Test
    fun stateChangingPostNeedsTheSessionCsrfToken() {
        val f = Fixture(setPassword = true)
        try {
            val cookie = sessionCookie(f)
            // No token field at all: refused, nothing saved.
            val missing = http(
                f.port, "POST", "/settings/layout",
                form = mapOf("layout" to "topbar"),
                cookie = cookie, sendCsrf = false
            )
            assertEquals(403, missing.status)
            assertTrue(missing.body.contains("Request refused"))
            assertEquals(
                DashboardSettingsAccess.LAYOUT_SIDEBAR,
                DashboardStore(File(f.dir, "dashboard.json")).layout()
            )
            // A wrong token: refused the same way.
            val wrong = http(
                f.port, "POST", "/settings/layout",
                form = mapOf("layout" to "topbar", "csrf" to "not-the-token"),
                cookie = cookie
            )
            assertEquals(403, wrong.status)
            assertEquals(
                DashboardSettingsAccess.LAYOUT_SIDEBAR,
                DashboardStore(File(f.dir, "dashboard.json")).layout()
            )
            // The session's own token: the post runs.
            val accepted = http(
                f.port, "POST", "/settings/layout",
                form = mapOf("layout" to "topbar"),
                cookie = cookie
            )
            assertEquals(200, accepted.status)
            assertTrue(accepted.body.contains("Layout saved."))
            assertEquals(
                DashboardSettingsAccess.LAYOUT_TOPBAR,
                DashboardStore(File(f.dir, "dashboard.json")).layout()
            )
        } finally {
            f.close()
        }
    }

    @Test
    fun postFromAForeignOriginIsRefusedBeforeRouting() {
        val f = Fixture(setPassword = true)
        try {
            val cookie = sessionCookie(f)
            // A foreign Origin refuses even a post that
            // carries a valid session and CSRF token.
            val foreign = http(
                f.port, "POST", "/settings/layout",
                form = mapOf("layout" to "topbar"),
                cookie = cookie,
                extraHeaders = mapOf("Origin" to "https://evil.example")
            )
            assertEquals(403, foreign.status)
            assertEquals(
                DashboardSettingsAccess.LAYOUT_SIDEBAR,
                DashboardStore(File(f.dir, "dashboard.json")).layout()
            )
            // The same post from the dashboard's own origin
            // runs.
            val own = http(
                f.port, "POST", "/settings/layout",
                form = mapOf("layout" to "topbar"),
                cookie = cookie,
                extraHeaders = mapOf(
                    "Origin" to "http://127.0.0.1:${f.port}"
                )
            )
            assertEquals(200, own.status)
            // And the pre session theme post is guarded by
            // the same check: a foreign Origin refuses it
            // before the theme can move.
            val themed = http(
                f.port, "POST", "/theme",
                form = mapOf("theme" to "light"),
                extraHeaders = mapOf("Origin" to "https://evil.example")
            )
            assertEquals(403, themed.status)
            assertEquals(
                DashboardSettingsAccess.THEME_DARK,
                DashboardStore(File(f.dir, "dashboard.json")).theme()
            )
        } finally {
            f.close()
        }
    }

    @Test
    fun legacySessionWithoutACsrfHashFailsClosedButCanSignOut() {
        val f = Fixture(setPassword = true)
        try {
            // A session recorded the way stores wrote it
            // before the CSRF field existed: a token hash and
            // no CSRF hash beside it.
            val token = "legacy-token"
            val now = f.clock.get()
            f.store.addSession(
                PasswordChain.hashToken(token), now, now + 60_000L
            )
            // The session itself is live: its pages render.
            val home = http(f.port, "GET", "/", cookie = token)
            assertEquals(200, home.status)
            // But no token can ever match its empty hash, so
            // its state changing posts are refused until it
            // signs in again under the new shape.
            val action = http(
                f.port, "POST", "/settings/layout",
                form = mapOf("layout" to "topbar", "csrf" to "anything"),
                cookie = token
            )
            assertEquals(403, action.status)
            // Sign out stays open to it, token field or not:
            // a stale session must always be closable.
            val out = http(f.port, "POST", "/signout", cookie = token)
            assertEquals(303, out.status)
            assertTrue(
                DashboardSettingsAccess.storedSessions(f.store.load()).isEmpty()
            )
        } finally {
            f.close()
        }
    }

    @Test
    fun signInNeedsTheDoubleSubmitPair() {
        val f = Fixture(setPassword = true)
        try {
            // Serving the page sets the anonymous token as a
            // cookie and embeds the same value in the form.
            val page = http(f.port, "GET", "/signin")
            assertEquals(200, page.status)
            val anon = page.cookieValue(DashboardServer.ANON_COOKIE_NAME)
            assertNotNull(anon)
            assertTrue(page.body.contains("""name="csrf" value="$anon""""))
            val anonSetCookie = page.headers["set-cookie"] ?: ""
            assertTrue(anonSetCookie.contains("HttpOnly"))
            assertTrue(anonSetCookie.contains("Secure"))

            // No pair at all: refused before the password is
            // even judged, and no failure is counted (the
            // right pair still signs in below).
            val bare = http(
                f.port, "POST", "/signin",
                form = mapOf("password" to password)
            )
            assertEquals(403, bare.status)
            // Cookie without the matching field: refused.
            val half = http(
                f.port, "POST", "/signin",
                form = mapOf("password" to password, "csrf" to "different"),
                rawCookie = "${DashboardServer.ANON_COOKIE_NAME}=$anon"
            )
            assertEquals(403, half.status)
            // Field without the cookie: refused.
            val otherHalf = http(
                f.port, "POST", "/signin",
                form = mapOf("password" to password, "csrf" to anon!!)
            )
            assertEquals(403, otherHalf.status)
            assertTrue(
                DashboardSettingsAccess.storedSessions(f.store.load()).isEmpty()
            )
            // The matching pair with the right password signs
            // in, and the anonymous cookie is cleared as the
            // session and CSRF cookies land.
            val ok = http(
                f.port, "POST", "/signin",
                form = mapOf("password" to password, "csrf" to anon),
                rawCookie = "${DashboardServer.ANON_COOKIE_NAME}=$anon"
            )
            assertEquals(303, ok.status)
            assertNotNull(ok.cookieValue(DashboardServer.COOKIE_NAME))
            assertNotNull(ok.cookieValue(DashboardServer.CSRF_COOKIE_NAME))
            assertEquals(
                "", ok.cookieValue(DashboardServer.ANON_COOKIE_NAME)
            )
        } finally {
            f.close()
        }
    }

    @Test
    fun unknownPathIs404BehindTheGate() {
        val f = Fixture(setPassword = true)
        try {
            val cookie = sessionCookie(f)
            val missing = http(f.port, "GET", "/nope", cookie = cookie)
            assertEquals(404, missing.status)
            assertTrue(missing.body.contains("Not found"))
            // Signed out, the same path redirects instead of
            // confirming anything about the page set.
            val gated = http(f.port, "GET", "/nope")
            assertEquals(303, gated.status)
        } finally {
            f.close()
        }
    }

    @Test
    fun productionPortIsTheConfigPort() {
        assertEquals(AgtConfig.DASHBOARD_PORT, DashboardServer.DEFAULT_PORT)
        assertEquals(18790, AgtConfig.DASHBOARD_PORT)
        // Clear of the desk port, the other in app listener.
        assertFalse(AgtConfig.DASHBOARD_PORT == 18090)
    }
}
