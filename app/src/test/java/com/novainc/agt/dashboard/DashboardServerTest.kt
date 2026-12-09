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

    private class Fixture(
        setPassword: Boolean,
        maxFailures: Int = 3,
        cooldownMs: Long = 30_000L
    ) {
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
            maxFailures = maxFailures,
            cooldownMs = cooldownMs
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
     * both the cookie and the form field. A dashboard in its
     * first run state serves no sign in page (it redirects
     * to the setup page), so it sets no token; the post then
     * goes without the pair and is redirected like every
     * other request in that state. */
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

    /** One setup post, the way the setup page's own form
     * makes it: the three fields and no cookies. */
    private fun setupPost(
        f: Fixture, code: String, password: String, confirm: String
    ): HttpResult = http(
        f.port, "POST", "/setup",
        form = mapOf(
            "code" to code, "password" to password, "confirm" to confirm
        )
    )

    /** A code one character away from the held one: a wrong
     * code that is the right shape, so the refusal is the
     * comparison's, never the shape's. */
    private fun wrongCodeFor(code: String): String =
        (if (code.startsWith("A")) "B" else "A") + code.substring(1)

    // ---- the gate ----

    @Test
    fun setupPageServedWhileNoPasswordIsSet() {
        val f = Fixture(setPassword = false)
        try {
            val home = http(f.port, "GET", "/")
            assertEquals(200, home.status)
            assertTrue(home.body.contains("This dashboard has no password yet"))
            assertTrue(home.body.contains("""name="code""""))
            assertTrue(home.body.contains("""name="password""""))
            assertTrue(home.body.contains("""name="confirm""""))
            assertTrue(home.body.contains("""action="/setup""""))
            // No store data leaks through the setup page.
            assertFalse(home.body.contains("agt-test01"))
            // The setup address serves the same page.
            val setup = http(f.port, "GET", "/setup")
            assertEquals(200, setup.status)
            assertTrue(setup.body.contains("""name="code""""))
            // Every other page redirects to the setup page.
            for (path in listOf("/deployments", "/signin", "/logs")) {
                val r = http(f.port, "GET", path)
                assertEquals(path, 303, r.status)
                assertEquals(path, "/", r.headers["location"])
            }
            // A sign in post in this state runs nothing: it
            // redirects to the setup page like the rest, and
            // no session is minted.
            val attempt = http(
                f.port, "POST", "/signin",
                form = mapOf("password" to password)
            )
            assertEquals(303, attempt.status)
            assertEquals("/", attempt.headers["location"])
            assertTrue(
                DashboardSettingsAccess.storedSessions(f.store.load()).isEmpty()
            )
        } finally {
            f.close()
        }
    }

    @Test
    fun setupWithTheRightCodeSetsThePasswordAndSignsIn() {
        val f = Fixture(setPassword = false)
        try {
            val code = f.store.setupCode()!!
            val result = setupPost(f, code, password, password)
            assertEquals(303, result.status)
            assertEquals("/", result.headers["location"])
            // The session cookies land exactly as a sign
            // in's do, attributes included.
            val cookie = result.cookieValue(DashboardServer.COOKIE_NAME)
            assertNotNull(cookie)
            assertNotNull(result.cookieValue(DashboardServer.CSRF_COOKIE_NAME))
            val setCookie = result.headers["set-cookie"]
                ?: throw AssertionError("setup set no cookie")
            assertTrue(setCookie.contains("HttpOnly"))
            assertTrue(setCookie.contains("SameSite=Strict"))
            assertTrue(setCookie.contains("Secure"))
            // The stored record is the chain's output: it
            // verifies through the chain, never a raw
            // compare, and a fresh store over the same file
            // holds the same record.
            val record = f.store.passwordRecord()
            assertTrue(record != null)
            assertTrue(PasswordChain.verify(password, record!!))
            assertFalse(PasswordChain.verify(wrongPassword, record))
            assertEquals(
                record,
                DashboardStore(File(f.dir, "dashboard.json")).passwordRecord()
            )
            // The setup code is wiped: no read returns it,
            // and it is gone from the file itself.
            assertEquals(null, f.store.storedSetupCode())
            assertEquals(null, f.store.setupCode())
            assertFalse(File(f.dir, "dashboard.json").readText().contains(code))
            // The session the setup minted opens the
            // Overview, with the store's real values on it.
            csrfBySession[cookie!!] =
                result.cookieValue(DashboardServer.CSRF_COOKIE_NAME)!!
            val home = http(f.port, "GET", "/", cookie = cookie)
            assertEquals(200, home.status)
            assertTrue(home.body.contains("agt-test01"))
            // And the gate has turned over: signed out, the
            // home page now redirects to the sign in page,
            // and the setup page is gone.
            val after = http(f.port, "GET", "/")
            assertEquals(303, after.status)
            assertEquals("/signin", after.headers["location"])
        } finally {
            f.close()
        }
    }

    @Test
    fun setupAcceptsTheCodeTypedInLowercase() {
        val f = Fixture(setPassword = false)
        try {
            val code = f.store.setupCode()!!
            // The code is shown in capitals; a phone
            // keyboard's lowercase means the same code.
            val result = setupPost(f, code.lowercase(), password, password)
            assertEquals(303, result.status)
            assertTrue(f.store.passwordRecord() != null)
        } finally {
            f.close()
        }
    }

    @Test
    fun setupWithAWrongCodeIsRefusedAndSetsNothing() {
        val f = Fixture(setPassword = false)
        try {
            val code = f.store.setupCode()!!
            val result = setupPost(f, wrongCodeFor(code), password, password)
            assertEquals(401, result.status)
            assertTrue(result.body.contains("That setup code does not match."))
            assertEquals(null, result.cookieValue(DashboardServer.COOKIE_NAME))
            // Nothing was set: no record, no session, and
            // the held code is untouched.
            assertEquals(null, f.store.passwordRecord())
            assertTrue(
                DashboardSettingsAccess.storedSessions(f.store.load()).isEmpty()
            )
            assertEquals(code, f.store.storedSetupCode())
            // The right code still lands after one refusal.
            assertEquals(303, setupPost(f, code, password, password).status)
        } finally {
            f.close()
        }
    }

    @Test
    fun setupFailuresCoolDownLikeSignInFailures() {
        // The production discipline: five failures, then a
        // sixty second cooling.
        val f = Fixture(
            setPassword = false, maxFailures = 5, cooldownMs = 60_000L
        )
        try {
            val code = f.store.setupCode()!!
            repeat(5) {
                assertEquals(
                    401, setupPost(f, wrongCodeFor(code), password, password).status
                )
            }
            // The cooling delay refuses even the right
            // code, with the refusal page and no form.
            val cooled = setupPost(f, code, password, password)
            assertEquals(429, cooled.status)
            assertTrue(cooled.body.contains("Too many attempts"))
            assertFalse(cooled.body.contains("""name="code""""))
            assertTrue(cooled.headers.containsKey("retry-after"))
            assertEquals(null, f.store.passwordRecord())
            // Still cooling just before the delay ends.
            f.clock.addAndGet(59_000L)
            assertEquals(429, setupPost(f, code, password, password).status)
            // Past the delay the right code sets the
            // password.
            f.clock.addAndGet(2_000L)
            assertEquals(303, setupPost(f, code, password, password).status)
            assertTrue(f.store.passwordRecord() != null)
        } finally {
            f.close()
        }
    }

    @Test
    fun setupRefusesAMismatchedConfirmAndABlankPassword() {
        val f = Fixture(
            setPassword = false, maxFailures = 5, cooldownMs = 60_000L
        )
        try {
            val code = f.store.setupCode()!!
            val mismatch = setupPost(f, code, password, wrongPassword)
            assertEquals(400, mismatch.status)
            assertTrue(mismatch.body.contains("The two passwords do not match."))
            assertEquals(null, f.store.passwordRecord())
            // The one minimum the dashboard_password job
            // enforces is a password that is not blank, and
            // this path reuses it exactly: empty and
            // whitespace only are both refused.
            val blank = setupPost(f, code, "", "")
            assertEquals(400, blank.status)
            assertTrue(blank.body.contains("The password is empty."))
            val spaces = setupPost(f, code, "   ", "   ")
            assertEquals(400, spaces.status)
            assertEquals(null, f.store.passwordRecord())
            assertTrue(
                DashboardSettingsAccess.storedSessions(f.store.load()).isEmpty()
            )
            // The refusals spent none of the state: the
            // held code stands and the right post lands.
            assertEquals(code, f.store.storedSetupCode())
            assertEquals(303, setupPost(f, code, password, password).status)
        } finally {
            f.close()
        }
    }

    @Test
    fun setupPostAfterAPasswordExistsIsRefused() {
        val f = Fixture(setPassword = true)
        try {
            val before = f.store.passwordRecord()
            val result = setupPost(
                f, "ABCDEFGH", "a-brand-new-password", "a-brand-new-password"
            )
            // Signed out, the post is gated like every other
            // action post: a redirect to sign in, and nothing
            // runs.
            assertEquals(303, result.status)
            assertEquals("/signin", result.headers["location"])
            assertEquals(null, result.cookieValue(DashboardServer.COOKIE_NAME))
            // The record is untouched and no session was
            // minted for the attempt.
            assertEquals(before, f.store.passwordRecord())
            assertTrue(
                DashboardSettingsAccess.storedSessions(f.store.load()).isEmpty()
            )
            assertEquals(null, f.store.storedSetupCode())
        } finally {
            f.close()
        }
    }

    @Test
    fun passwordSetThroughTheJobPathEndsTheSetupState() {
        val f = Fixture(setPassword = false)
        try {
            assertEquals(200, http(f.port, "GET", "/").status)
            val code = f.store.setupCode()!!
            // The fallback path: the same store entry point
            // the dashboard_password job calls.
            f.store.setPassword(password)
            // It ends the setup state and wipes the code in
            // the same write, exactly as a website setup does.
            assertEquals(null, f.store.storedSetupCode())
            assertFalse(File(f.dir, "dashboard.json").readText().contains(code))
            val home = http(f.port, "GET", "/")
            assertEquals(303, home.status)
            assertEquals("/signin", home.headers["location"])
            // And the password the job set signs in.
            assertEquals(303, signIn(f, password).status)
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
