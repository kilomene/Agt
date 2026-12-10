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
 * The dashboard's sections (dashboard redesign, sections
 * build) over real loopback sockets, in the
 * DashboardServerTest style: every new route behind the
 * same gate (the first run state redirects to the setup
 * page, signed out redirects to sign in,
 * including POSTs, and nothing runs signed out), every
 * page rendering its fake store's real values, and every
 * action seam invoked with the right target. Link values
 * in the fakes are fake values, as link values must be in
 * any test.
 */
class DashboardSectionsTest {

    private val password = listOf("sections", "test", "phrase", "4").joinToString("-")
    private val newPassword = listOf("sections", "new", "phrase", "5").joinToString("-")

    private class FakeSectionsData : DashboardData {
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
                id = "d1", name = "plain app", status = "running",
                port = 8080, slug = "plain-app", activeProfile = "production",
                lastTriggerSource = "button", lastTriggerAt = 1_700_000_000_000L,
                createdAt = 1_699_000_000_000L
            ),
            DashboardDeployment(
                id = "d2", name = "other app", status = "stopped",
                port = 0, slug = "", activeProfile = "",
                lastTriggerSource = null, lastTriggerAt = null,
                createdAt = 1_698_000_000_000L
            )
        )

        override fun deploymentLogs() = emptyList<DeploymentLogBlock>()

        override fun actionLog() = emptyList<String>()

        override fun timeline() = emptyList<TimelineEvent>()

        override fun deviceMetrics() = DeviceMetrics(
            model = "Xiaomi 220333QAG",
            androidRelease = "13",
            uptimeMs = (5L * 24 * 3600 + 13L * 3600) * 1000,
            cpuLoadPercent = 12.5,
            cpuCores = 8,
            cpuTempC = null,
            batteryPercent = 65,
            batteryCharging = false,
            batteryTempC = 31.5,
            memoryUsedBytes = 2_365_000_000L,
            memoryTotalBytes = 3_865_000_000L,
            storageUsedBytes = 26_980_000_000L,
            storageTotalBytes = 45_850_000_000L,
            networkDownBps = 7065L,
            networkUpBps = 7782L,
            cpuSeries = listOf(1.0, 5.0, 3.0, 9.0),
            networkDownSeries = listOf(0.0, 4000.0, 7065.0),
            networkUpSeries = listOf(0.0, 2000.0, 7782.0),
            memorySeries = listOf(50.0, 55.0, 61.2)
        )

        override fun libraryAddons() = listOf(
            LibraryAddon(
                id = "playwright", name = "Playwright", version = "0.1.12",
                description = "Browser sessions", installedBy = "phoenix",
                candidateVersion = "0.1.13"
            )
        )

        override fun addonCandidates() = listOf(CandidateView("playwright", "0.1.13"))

        override fun libraryRuntimes() = listOf(
            LibraryRuntime("python", "3.12.1", "phoenix")
        )

        override fun registry(query: String): List<RegistryEntry> =
            RegistryFilter.filter(
                listOf(
                    RegistryEntry("deployment", "plain app", "running", "port 8080"),
                    RegistryEntry("deployment", "other app", "stopped", "no port"),
                    RegistryEntry("add on", "Playwright", "installed", "version 0.1.12")
                ),
                query
            )

        override fun agents() = listOf(
            AgentSummary(
                agentId = "agent-1", role = "AGENT",
                addedAt = 1_699_500_000_000L,
                lastActivityAt = 1_700_000_100_000L,
                deploymentsOwned = 1, jobsRun = 3
            )
        )

        override fun agentDetail(agentId: String): AgentDetail? =
            if (agentId != "agent-1") {
                null
            } else {
                AgentDetail(
                    summary = agents().single(),
                    deployments = listOf(deployments().first()),
                    recentJobs = listOf(
                        AgentJobView(
                            "command", "done", "ran ls",
                            1_700_000_100_000L
                        )
                    ),
                    desktopLink = "https://x-agt.novamail.store/FAKE-TOKEN-1",
                    watchLink = null
                )
            }

        override fun installations() = listOf(
            InstallRecordView(
                kind = "runtime", label = "python 3.12.1", target = "python",
                status = "failed", percent = 50,
                stages = listOf(
                    InstallStageView("download", "done", 100),
                    InstallStageView("unpack", "failed", null)
                ),
                failure = "unpack: the archive was truncated",
                startedAt = 1_700_000_000_000L,
                finishedAt = 1_700_000_060_000L
            )
        )

        override fun updateRun() = UpdateRunView(
            startedAt = 1_700_000_000_000L,
            finishedAt = 1_700_000_120_000L,
            items = listOf(
                com.novainc.agt.installs.UpdateItemResult(
                    "addon", "playwright", "updated",
                    detail = "0.1.12 to 0.1.13"
                ),
                com.novainc.agt.installs.UpdateItemResult(
                    "runtime", "python", "already current"
                )
            )
        )

        override fun macros() = listOf(MacroView("Morning check", "Sun"))

        override fun appVersion() = "1.7.0"

        override fun templates() = listOf(TemplateView("static", "Static site"))

        override fun profileChoices() = listOf("production")

        override fun databases() = listOf(
            DatabaseFileView("downloads", "app.db", 4096L, "Downloads")
        )

        override fun databaseTables(
            rootKey: String, path: String
        ): List<String>? =
            if (path == "app.db") listOf("jobs", "notes") else null

        override fun databaseRows(
            rootKey: String, path: String, table: String, page: Int
        ): DatabaseRowsView? =
            if (table == "jobs") {
                DatabaseRowsView(
                    columns = listOf("id", "title", "payload"),
                    rows = listOf(
                        listOf("1", "first job", "(null)"),
                        listOf("2", "second <job>", "(binary, 3 bytes)")
                    ),
                    page = page, hasMore = false
                )
            } else {
                null
            }

        override fun databaseQuery(
            rootKey: String, path: String, sql: String
        ): DatabaseQueryResult {
            SelectGuard.validate(sql)?.let {
                return DatabaseQueryResult(null, it)
            }
            return DatabaseQueryResult(
                DatabaseRowsView(
                    columns = listOf("count"),
                    rows = listOf(listOf("2")),
                    page = 0, hasMore = false
                ),
                null
            )
        }

        override fun domains() = DomainsView(
            tunnelHostname = "termux.novamail.store",
            tunnelState = "CONNECTED",
            dashboardAddress = "127.0.0.1:18790",
            entries = listOf(
                DomainEntry("plain app", "plain-app-agt.novamail.store", "running")
            )
        )

        override fun storageRoots() = listOf(
            StorageRoot("downloads", "Downloads"),
            StorageRoot("deployment:d1", "Deployment plain app")
        )

        override fun storageEntries(rootKey: String): List<StorageEntry> =
            if (rootKey == "downloads") {
                listOf(
                    StorageEntry(
                        "report.txt", "report.txt", false, 2048L,
                        1_700_000_000_000L
                    )
                )
            } else {
                emptyList()
            }
    }

    /** The action seam as a recording fake: every
     * invocation is kept, and the answers are the honest
     * shapes the production seam gives. */
    private class FakeActions : DashboardActions {
        val deploymentCalls = mutableListOf<Pair<String, String>>()
        val installCalls = mutableListOf<Pair<String, String>>()
        val removeCalls = mutableListOf<String>()
        val macroCalls = mutableListOf<String>()
        val createCalls = mutableListOf<NewDeploymentRequest>()
        var updateStarts = 0
        var updateStartAnswer = true
        var createOk = true

        override fun createDeployment(
            request: NewDeploymentRequest
        ): ActionResult {
            createCalls += request
            return if (createOk) {
                ActionResult(
                    true,
                    "Created and started ${request.name}. " +
                        "Detected runtime python, provisioned on this host."
                )
            } else {
                ActionResult(false, "bad repo URL")
            }
        }

        override fun deploymentAction(
            deploymentId: String, action: String
        ): ActionResult {
            deploymentCalls += deploymentId to action
            return ActionResult(true, "plain app: $action, now running.")
        }

        override fun installAddon(url: String, sha256: String): ActionResult {
            installCalls += url to sha256
            return ActionResult(true, "Installed Fake Addon 1.0.")
        }

        override fun removeAddon(addonId: String): ActionResult {
            removeCalls += addonId
            return ActionResult(true, "Removed $addonId.")
        }

        override fun runMacro(name: String): MacroRunView {
            macroCalls += name
            return MacroRunView(name, true, "Ran $name.", 0, "all good")
        }

        override fun startUpdateAll(): Boolean {
            updateStarts += 1
            return updateStartAnswer
        }

        override fun updateAllRunning(): Boolean = false
    }

    private class FakeTerminal : DashboardTerminal {
        val closedSessions = mutableListOf<String>()
        var viewCalls = 0

        override fun view(sessionKey: String): TerminalView {
            viewCalls += 1
            return TerminalView("", running = true, notice = null, failed = false)
        }

        override fun runCommand(sessionKey: String, command: String) =
            view(sessionKey)

        override fun closeSession(sessionKey: String) {
            closedSessions += sessionKey
        }

        override fun closeAll() { }
    }

    private class Fixture(setPassword: Boolean = true) {
        val dir: File = Files.createTempDirectory("dashboard-sections-test").toFile()
        val store = DashboardStore(File(dir, "dashboard.json"))
        val clock = AtomicLong(1_700_000_000_000L)
        val actions = FakeActions()
        val terminal = FakeTerminal()
        val server = DashboardServer(
            store = store,
            data = FakeSectionsData(),
            terminal = terminal,
            actions = actions,
            port = 0,
            nowMs = { clock.get() },
            sessionTtlMs = 60_000L,
            maxFailures = 3,
            cooldownMs = 30_000L
        )

        init {
            if (setPassword) {
                store.setPasswordRecord(
                    PasswordChain.create(
                        listOf("sections", "test", "phrase", "4").joinToString("-"),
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
     * both the cookie and the form field. */
    private fun signInAttempt(f: Fixture, presented: String): HttpResult {
        val page = http(f.port, "GET", "/signin")
        val anon = page.cookieValue(DashboardServer.ANON_COOKIE_NAME)
        assertNotNull(anon)
        return http(
            f.port, "POST", "/signin",
            form = mapOf("password" to presented, "csrf" to anon!!),
            rawCookie = "${DashboardServer.ANON_COOKIE_NAME}=$anon"
        )
    }

    private fun sessionCookie(f: Fixture, presented: String = password): String {
        val result = signInAttempt(f, presented)
        assertEquals(303, result.status)
        val cookie = result.cookieValue(DashboardServer.COOKIE_NAME)
        assertNotNull(cookie)
        val csrf = result.cookieValue(DashboardServer.CSRF_COOKIE_NAME)
        assertNotNull(csrf)
        csrfBySession[cookie!!] = csrf!!
        return cookie
    }

    private val sectionPaths = listOf(
        "/addons", "/registry", "/agents", "/installations", "/updates",
        "/macros", "/resources", "/storage", "/extension", "/dock", "/settings",
        "/databases", "/domains"
    )

    /** A post with a raw form body, for the fields a form
     * may repeat (the widget checkboxes). */
    private fun httpRaw(
        port: Int,
        path: String,
        rawBody: String,
        cookie: String? = null
    ): HttpResult {
        // The session's CSRF field rides the raw body too,
        // the way the page's own form would send it.
        val csrf = cookie?.let { csrfBySession[it] }
        val fullBody = if (csrf != null) {
            "$rawBody&csrf=${URLEncoder.encode(csrf, "UTF-8")}"
        } else {
            rawBody
        }
        val request = StringBuilder()
        request.append("POST $path HTTP/1.1\r\n")
        request.append("Host: 127.0.0.1:$port\r\n")
        if (cookie != null) {
            val csrfPart = csrf?.let {
                "; ${DashboardServer.CSRF_COOKIE_NAME}=$it"
            } ?: ""
            request.append(
                "Cookie: ${DashboardServer.COOKIE_NAME}=$cookie$csrfPart\r\n"
            )
        }
        request.append("Content-Type: application/x-www-form-urlencoded\r\n")
        request.append(
            "Content-Length: ${fullBody.toByteArray(Charsets.UTF_8).size}\r\n"
        )
        request.append("\r\n")
        request.append(fullBody)
        Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
            socket.soTimeout = 10_000
            val out = socket.getOutputStream()
            out.write(request.toString().toByteArray(Charsets.UTF_8))
            out.flush()
            val raw = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            val split = raw.indexOf("\r\n\r\n")
            assertTrue("response has a header block: $raw", split >= 0)
            val head = raw.substring(0, split)
            val lines = head.split("\r\n")
            val status = lines[0].split(' ')[1].toInt()
            val headers = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }
            return HttpResult(status, headers, raw.substring(split + 4))
        }
    }

    // ---- the gate ----

    @Test
    fun sectionsRedirectToTheSetupPageBeforeAnyPasswordIsSet() {
        val f = Fixture(setPassword = false)
        try {
            // The first run state: the website is the setup
            // page and nothing else, so every section path
            // redirects to the home page, where it lives,
            // and no section data renders.
            for (path in sectionPaths) {
                val r = http(f.port, "GET", path)
                assertEquals(path, 303, r.status)
                assertEquals(path, "/", r.headers["location"])
                assertFalse(path, r.body.contains("plain app"))
            }
            val home = http(f.port, "GET", "/")
            assertEquals(200, home.status)
            assertTrue(home.body.contains("""action="/setup""""))
            assertFalse(home.body.contains("plain app"))
        } finally {
            f.close()
        }
    }

    @Test
    fun sectionsRedirectSignedOutAndNothingRuns() {
        val f = Fixture()
        try {
            for (path in sectionPaths) {
                val r = http(f.port, "GET", path)
                assertEquals(path, 303, r.status)
                assertEquals(path, "/signin", r.headers["location"])
            }
            val post = http(
                f.port, "POST", "/deployments/action",
                form = mapOf("id" to "d1", "action" to "restart")
            )
            assertEquals(303, post.status)
            assertTrue(f.actions.deploymentCalls.isEmpty())
            val macroPost = http(
                f.port, "POST", "/macros/run",
                form = mapOf("name" to "Morning check")
            )
            assertEquals(303, macroPost.status)
            assertTrue(f.actions.macroCalls.isEmpty())
        } finally {
            f.close()
        }
    }

    // ---- pages render the fake stores ----

    @Test
    fun addonsPageRendersAndActionsInvokeTheSeam() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val page = http(f.port, "GET", "/addons", cookie = cookie)
            assertEquals(200, page.status)
            assertTrue(page.body.contains("Playwright"))
            assertTrue(page.body.contains("0.1.12"))
            assertTrue(page.body.contains("candidate 0.1.13"))
            assertTrue(page.body.contains("python"))
            assertTrue(page.body.contains("3.12.1"))

            val pin = "a".repeat(64)
            val installed = http(
                f.port, "POST", "/addons/install",
                form = mapOf(
                    "url" to "https://example.com/addon.zip", "sha256" to pin
                ),
                cookie = cookie
            )
            assertEquals(200, installed.status)
            assertTrue(installed.body.contains("Installed Fake Addon 1.0."))
            assertEquals(
                listOf("https://example.com/addon.zip" to pin),
                f.actions.installCalls
            )

            val removed = http(
                f.port, "POST", "/addons/remove",
                form = mapOf("id" to "playwright"), cookie = cookie
            )
            assertEquals(200, removed.status)
            assertTrue(removed.body.contains("Removed playwright."))
            assertEquals(listOf("playwright"), f.actions.removeCalls)
        } finally {
            f.close()
        }
    }

    @Test
    fun deploymentActionInvokesTheSeamWithTheTarget() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val r = http(
                f.port, "POST", "/deployments/action",
                form = mapOf("id" to "d1", "action" to "restart"),
                cookie = cookie
            )
            assertEquals(200, r.status)
            assertEquals(listOf("d1" to "restart"), f.actions.deploymentCalls)
            assertTrue(r.body.contains("plain app: restart, now running."))
        } finally {
            f.close()
        }
    }

    @Test
    fun registrySearchFiltersOnTheServer() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val all = http(f.port, "GET", "/registry", cookie = cookie)
            assertTrue(all.body.contains("plain app"))
            assertTrue(all.body.contains("Playwright"))
            val filtered = http(
                f.port, "GET", "/registry?q=playwright", cookie = cookie
            )
            assertEquals(200, filtered.status)
            assertTrue(filtered.body.contains("Playwright"))
            assertFalse(filtered.body.contains("plain app"))
        } finally {
            f.close()
        }
    }

    @Test
    fun agentsPagesRenderAndTheDetailCarriesTheResolvedLink() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val list = http(f.port, "GET", "/agents", cookie = cookie)
            assertEquals(200, list.status)
            assertTrue(list.body.contains("agent-1"))
            assertTrue(list.body.contains("/agents/agent-1"))

            val detail = http(f.port, "GET", "/agents/agent-1", cookie = cookie)
            assertEquals(200, detail.status)
            assertTrue(detail.body.contains("Open desktop"))
            assertTrue(
                detail.body.contains(
                    "https://x-agt.novamail.store/FAKE-TOKEN-1"
                )
            )
            assertTrue(detail.body.contains("plain app"))
            assertTrue(detail.body.contains("ran ls"))
            assertFalse(detail.body.contains("Open watch"))

            val missing = http(f.port, "GET", "/agents/nope", cookie = cookie)
            assertEquals(404, missing.status)
        } finally {
            f.close()
        }
    }

    @Test
    fun installationsRenderStagesPercentAndFailure() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val page = http(f.port, "GET", "/installations", cookie = cookie)
            assertEquals(200, page.status)
            assertTrue(page.body.contains("python 3.12.1"))
            assertTrue(page.body.contains("download"))
            assertTrue(page.body.contains("50%"))
            assertTrue(
                page.body.contains("unpack: the archive was truncated")
            )
        } finally {
            f.close()
        }
    }

    @Test
    fun updatesPageShowsTheStoredRunAndStartsTheWalk() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val page = http(f.port, "GET", "/updates", cookie = cookie)
            assertEquals(200, page.status)
            assertTrue(page.body.contains("playwright"))
            assertTrue(page.body.contains("updated"))
            assertTrue(page.body.contains("already current"))

            val started = http(
                f.port, "POST", "/updates/run", form = emptyMap(),
                cookie = cookie
            )
            assertEquals(200, started.status)
            assertEquals(1, f.actions.updateStarts)
            assertTrue(started.body.contains("Update all started."))
        } finally {
            f.close()
        }
    }

    @Test
    fun macroRunInvokesTheSeamAndShowsTheOutcome() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val list = http(f.port, "GET", "/macros", cookie = cookie)
            assertTrue(list.body.contains("Morning check"))
            val run = http(
                f.port, "POST", "/macros/run",
                form = mapOf("name" to "Morning check"), cookie = cookie
            )
            assertEquals(200, run.status)
            assertEquals(listOf("Morning check"), f.actions.macroCalls)
            assertTrue(run.body.contains("Ran Morning check."))
            assertTrue(run.body.contains("Exit code 0."))
            assertTrue(run.body.contains("all good"))
        } finally {
            f.close()
        }
    }

    @Test
    fun resourcesRendersTheSamplerCharts() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val page = http(f.port, "GET", "/resources", cookie = cookie)
            assertEquals(200, page.status)
            assertTrue(page.body.contains("CPU load"))
            assertTrue(page.body.contains("12.5"))
            assertTrue(page.body.contains("<polyline"))
            assertTrue(page.body.contains("Memory in use"))
            assertTrue(page.body.contains("61.2"))
        } finally {
            f.close()
        }
    }

    @Test
    fun storageReaderRootsComeFromTheProvider() {
        // Regression: the reader's provider property once
        // shared the roots() name, so the call inside roots()
        // resolved to the function itself and opening Storage
        // recursed until the stack overflowed and killed the
        // app. The provider name now stands apart, and this
        // read answers the provider's list.
        val reader = DashboardStorageReader(
            rootsProvider = {
                listOf(
                    StorageRoot("downloads", "Downloads"),
                    StorageRoot("deployment:d1", "Deployment plain app")
                )
            },
            dirFor = { null }
        )
        assertEquals(
            listOf("downloads", "deployment:d1"),
            reader.roots().map { it.key }
        )
        val broken = DashboardStorageReader(
            rootsProvider = { throw IllegalStateException("no store") },
            dirFor = { null }
        )
        assertTrue(broken.roots().isEmpty())
    }

    @Test
    fun storagePagesRenderRootsAndEntries() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val roots = http(f.port, "GET", "/storage", cookie = cookie)
            assertEquals(200, roots.status)
            assertTrue(roots.body.contains("Downloads"))
            val entries = http(
                f.port, "GET", "/storage/downloads", cookie = cookie
            )
            assertEquals(200, entries.status)
            assertTrue(entries.body.contains("report.txt"))
            val missing = http(
                f.port, "GET", "/storage/nope", cookie = cookie
            )
            assertEquals(404, missing.status)
        } finally {
            f.close()
        }
    }

    @Test
    fun extensionAndDockRender() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val ext = http(f.port, "GET", "/extension", cookie = cookie)
            assertEquals(200, ext.status)
            assertTrue(ext.body.contains("Your server is online"))
            assertTrue(ext.body.contains("plain app"))
            assertTrue(ext.body.contains("/dock"))

            val dock = http(f.port, "GET", "/dock", cookie = cookie)
            assertEquals(200, dock.status)
            assertTrue(dock.body.contains("""http-equiv="refresh""""))
            assertTrue(dock.body.contains("2 of 3"))
            assertTrue(dock.body.contains("plain app"))
        } finally {
            f.close()
        }
    }

    // ---- settings ----

    @Test
    fun passwordChangeVerifiesTheCurrentPassword() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val refused = http(
                f.port, "POST", "/settings/password",
                form = mapOf("current" to "not the password", "new" to newPassword),
                cookie = cookie
            )
            assertEquals(200, refused.status)
            assertTrue(
                refused.body.contains("The current password does not match.")
            )
            // The old password still signs in: nothing changed.
            sessionCookie(f)

            val changed = http(
                f.port, "POST", "/settings/password",
                form = mapOf("current" to password, "new" to newPassword),
                cookie = cookie
            )
            assertEquals(200, changed.status)
            assertTrue(changed.body.contains("Password changed."))
            // The old password now fails and the new one works.
            val oldAttempt = signInAttempt(f, password)
            assertEquals(401, oldAttempt.status)
            sessionCookie(f, newPassword)
        } finally {
            f.close()
        }
    }

    @Test
    fun signOutEverywhereElseKillsTheOtherSessions() {
        val f = Fixture()
        try {
            val first = sessionCookie(f)
            val second = sessionCookie(f)
            val page = http(f.port, "GET", "/settings", cookie = first)
            assertEquals(200, page.status)
            assertTrue(page.body.contains("this session"))
            assertTrue(page.body.contains("Sign out everywhere else"))

            val done = http(
                f.port, "POST", "/settings/signout-others",
                form = emptyMap(), cookie = first
            )
            assertEquals(200, done.status)
            assertTrue(done.body.contains("Signed out 1 other session(s)."))
            assertEquals(1, f.terminal.closedSessions.size)

            // The second session is dead; the first lives on.
            val secondHome = http(f.port, "GET", "/", cookie = second)
            assertEquals(303, secondHome.status)
            val firstHome = http(f.port, "GET", "/", cookie = first)
            assertEquals(200, firstHome.status)
        } finally {
            f.close()
        }
    }

    // ---- the reference build's pieces ----

    @Test
    fun newDeploymentFormRendersAndCreateInvokesTheSeam() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            // The Deployments page carries the header button
            // and no form; the form lives on its own page.
            val page = http(f.port, "GET", "/deployments", cookie = cookie)
            assertTrue(page.body.contains("""href="/deployments/new""""))
            assertTrue(page.body.contains("New deployment"))
            assertFalse(page.body.contains("Create deployment"))

            val form = http(f.port, "GET", "/deployments/new", cookie = cookie)
            assertEquals(200, form.status)
            assertTrue(form.body.contains("""action="/deployments/new""""))
            assertTrue(form.body.contains("Static site"))
            assertTrue(form.body.contains("production"))
            assertTrue(form.body.contains("Create deployment"))

            // Signed out, the form page is behind the gate.
            val gatedForm = http(f.port, "GET", "/deployments/new")
            assertEquals(303, gatedForm.status)

            val created = http(
                f.port, "POST", "/deployments/new",
                form = mapOf(
                    "kind" to "git",
                    "name" to "fresh app",
                    "git" to "https://github.com/example/fresh",
                    "command" to "python3 main.py",
                    "port" to "8090",
                    "profile" to "production"
                ),
                cookie = cookie
            )
            assertEquals(200, created.status)
            assertEquals(1, f.actions.createCalls.size)
            val request = f.actions.createCalls.single()
            assertEquals("git", request.kind)
            assertEquals("fresh app", request.name)
            assertEquals("https://github.com/example/fresh", request.gitUrl)
            assertEquals("python3 main.py", request.command)
            assertEquals(8090, request.port)
            assertEquals("production", request.profileName)
            assertTrue(
                created.body.contains("Detected runtime python")
            )
            // Signed out, nothing is created.
            val gated = http(
                f.port, "POST", "/deployments/new",
                form = mapOf("kind" to "git", "name" to "nope")
            )
            assertEquals(303, gated.status)
            assertEquals(1, f.actions.createCalls.size)
        } finally {
            f.close()
        }
    }

    @Test
    fun failedCreateAnswersOnTheFormPageWithTheFormShown() {
        val f = Fixture()
        try {
            f.actions.createOk = false
            val cookie = sessionCookie(f)
            val refused = http(
                f.port, "POST", "/deployments/new",
                form = mapOf(
                    "kind" to "git",
                    "name" to "broken app",
                    "git" to "not a url"
                ),
                cookie = cookie
            )
            assertEquals(200, refused.status)
            assertEquals(1, f.actions.createCalls.size)
            // The refusal lands on the form's own page: the
            // notice is there and the form is still shown.
            assertTrue(refused.body.contains("bad repo URL"))
            assertTrue(refused.body.contains("notice bad"))
            assertTrue(refused.body.contains("""action="/deployments/new""""))
            assertTrue(refused.body.contains("Create deployment"))
        } finally {
            f.close()
        }
    }

    @Test
    fun databasesBrowseAndGuardedQuery() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val list = http(f.port, "GET", "/databases", cookie = cookie)
            assertEquals(200, list.status)
            assertTrue(list.body.contains("app.db"))
            assertTrue(list.body.contains("Downloads"))

            val detail = http(
                f.port, "GET",
                "/databases/view?root=downloads&path=app.db",
                cookie = cookie
            )
            assertEquals(200, detail.status)
            assertTrue(detail.body.contains("jobs"))
            assertTrue(detail.body.contains("notes"))

            val rows = http(
                f.port, "GET",
                "/databases/view?root=downloads&path=app.db&table=jobs",
                cookie = cookie
            )
            assertEquals(200, rows.status)
            assertTrue(rows.body.contains("first job"))
            assertTrue(rows.body.contains("(null)"))
            assertTrue(rows.body.contains("(binary, 3 bytes)"))
            assertTrue(rows.body.contains("second &lt;job&gt;"))

            val refused = http(
                f.port, "POST", "/databases/query",
                form = mapOf(
                    "root" to "downloads", "path" to "app.db",
                    "sql" to "DELETE FROM jobs"
                ),
                cookie = cookie
            )
            assertEquals(200, refused.status)
            assertTrue(
                refused.body.contains("Only SELECT statements run here.")
            )

            val ran = http(
                f.port, "POST", "/databases/query",
                form = mapOf(
                    "root" to "downloads", "path" to "app.db",
                    "sql" to "SELECT count(*) AS count FROM jobs"
                ),
                cookie = cookie
            )
            assertEquals(200, ran.status)
            assertTrue(ran.body.contains("<td>2</td>"))
        } finally {
            f.close()
        }
    }

    @Test
    fun domainsPageListsAddressesAndThePublisherLine() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val page = http(f.port, "GET", "/domains", cookie = cookie)
            assertEquals(200, page.status)
            assertTrue(page.body.contains("termux.novamail.store"))
            assertTrue(page.body.contains("CONNECTED"))
            assertTrue(page.body.contains("plain-app-agt.novamail.store"))
            assertTrue(
                page.body.contains(
                    "DNS records are created by the publisher off the phone."
                )
            )
        } finally {
            f.close()
        }
    }

    @Test
    fun terminalConnectAndDisconnectControls() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val page = http(f.port, "GET", "/terminal", cookie = cookie)
            assertTrue(page.body.contains("Connected"))
            assertTrue(page.body.contains("/terminal/disconnect"))

            val disconnected = http(
                f.port, "POST", "/terminal/disconnect",
                form = emptyMap(), cookie = cookie
            )
            assertEquals(200, disconnected.status)
            assertEquals(1, f.terminal.closedSessions.size)
            assertTrue(disconnected.body.contains("Not connected"))
            assertTrue(disconnected.body.contains("/terminal/connect"))
            assertFalse(disconnected.body.contains("""action="/terminal""""))

            val before = f.terminal.viewCalls
            val connected = http(
                f.port, "POST", "/terminal/connect",
                form = emptyMap(), cookie = cookie
            )
            assertEquals(200, connected.status)
            assertTrue(f.terminal.viewCalls > before)
            assertTrue(connected.body.contains("Connected"))
        } finally {
            f.close()
        }
    }

    @Test
    fun appearanceChoicesApplyOnRender() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val settings = http(f.port, "GET", "/settings", cookie = cookie)
            assertTrue(settings.body.contains("1.7.0"))
            assertTrue(settings.body.contains("OLED black"))

            val themed = http(
                f.port, "POST", "/theme",
                form = mapOf("theme" to "oled"), cookie = cookie,
                extraHeaders = mapOf(
                    "Referer" to "http://127.0.0.1:${f.port}/settings"
                )
            )
            assertEquals(303, themed.status)
            val oled = http(f.port, "GET", "/settings", cookie = cookie)
            assertTrue(oled.body.contains("""data-theme="oled""""))

            val laid = http(
                f.port, "POST", "/settings/layout",
                form = mapOf("layout" to "topbar"), cookie = cookie
            )
            assertEquals(200, laid.status)
            assertTrue(laid.body.contains("layout topbar"))

            // Only CPU and battery stay on the Overview.
            val saved = httpRaw(
                f.port, "/settings/widgets",
                "widget=cpu&widget=battery", cookie
            )
            assertEquals(200, saved.status)
            val home = http(f.port, "GET", "/", cookie = cookie)
            assertTrue(home.body.contains("CPU load"))
            assertTrue(home.body.contains("Battery"))
            assertFalse(home.body.contains("Memory in use"))
            assertFalse(home.body.contains("Storage in use"))
        } finally {
            f.close()
        }
    }

    @Test
    fun themePostFromSettingsReturnsToSettings() {
        val f = Fixture()
        try {
            val cookie = sessionCookie(f)
            val r = http(
                f.port, "POST", "/theme",
                form = mapOf("theme" to "light"), cookie = cookie,
                extraHeaders = mapOf(
                    "Referer" to "http://127.0.0.1:${f.port}/settings"
                )
            )
            assertEquals(303, r.status)
            assertEquals("/settings", r.headers["location"])
            val page = http(f.port, "GET", "/settings", cookie = cookie)
            assertTrue(page.body.contains("""data-theme="light""""))
        } finally {
            f.close()
        }
    }
}
