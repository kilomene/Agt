package com.novainc.agt.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The dashboard's rendering as pure functions: the escaping
 * every value passes through, the theme attribute the
 * settings record drives, the status colours, the time
 * format, and the pages carrying the values they are given
 * (with hostile values neutralised).
 */
class DashboardPagesTest {

    @Test
    fun escapingNeutralisesMarkup() {
        assertEquals(
            "&lt;a href=&quot;x&quot;&gt;&amp;&#39;&lt;/a&gt;",
            Html.esc("""<a href="x">&'</a>""")
        )
        assertEquals("plain text 123", Html.esc("plain text 123"))
        assertEquals("", Html.esc(""))
    }

    @Test
    fun homePageCarriesTheThemeAndTheRealValues() {
        val status = HostStatus(
            deviceId = "agt-<b>evil</b>",
            deploymentsRunning = 2,
            deploymentsTotal = 3,
            jobsTotal = 41,
            addonsTotal = 5,
            specVersion = 22
        )
        val html = DashboardPages.home(
            status, DeviceMetrics.EMPTY, DashboardSettingsAccess.THEME_LIGHT
        )
        assertTrue(html.contains("""data-theme="light""""))
        // The device id is escaped, never raw markup.
        assertTrue(html.contains("agt-&lt;b&gt;evil&lt;/b&gt;"))
        assertFalse(html.contains("agt-<b>evil</b>"))
        assertTrue(html.contains(">2</div>"))
        assertTrue(html.contains(">41</div>"))
        // Both themes' variables live in the one stylesheet,
        // and the page references no external asset.
        assertTrue(html.contains("""[data-theme="light"]"""))
        assertFalse(html.contains("http://"))
        assertFalse(html.contains("https://"))
        // The web app build: the shell carries its one
        // inline app script, and still no external asset.
        assertTrue(html.contains("<script>"))
        assertFalse(html.contains("<script src"))
    }

    @Test
    fun overviewAlwaysRendersChartElements() {
        val status = HostStatus(
            deviceId = "agt-test", deploymentsRunning = 1,
            deploymentsTotal = 1, jobsTotal = 0,
            addonsTotal = 0, specVersion = 26
        )
        val html = DashboardPages.home(
            status, DeviceMetrics.EMPTY,
            DashboardSettingsAccess.THEME_DARK
        )
        // First paint, no samples yet: both chart boxes
        // exist with their grid, ready for the live script.
        assertTrue(html.contains("id=\"ms-cpu\""))
        assertTrue(html.contains("id=\"ms-network\""))
        assertTrue(html.contains("ensureSvg"))
    }

    /** A full metrics reading for the Overview tests: every
     * figure the reference design's cards carry. */
    private fun fullMetrics(): DeviceMetrics = DeviceMetrics(
        model = "Xiaomi 220333QAG",
        androidRelease = "13",
        uptimeMs = (5L * 24 * 3600 + 13L * 3600) * 1000,
        cpuLoadPercent = 0.3,
        cpuCores = 8,
        cpuTempC = null,
        batteryPercent = 65,
        batteryCharging = false,
        batteryTempC = 41.7,
        memoryUsedBytes = 2_365_000_000L,
        memoryTotalBytes = 3_865_000_000L,
        storageUsedBytes = 26_980_000_000L,
        storageTotalBytes = 45_850_000_000L,
        networkDownBps = 7065L,
        networkUpBps = 7782L,
        cpuSeries = listOf(1.0, 2.0, 0.5, 0.3),
        networkDownSeries = listOf(1000.0, 5000.0, 7065.0),
        networkUpSeries = listOf(900.0, 4000.0, 7782.0)
    )

    private fun plainStatus(): HostStatus = HostStatus(
        deviceId = "agt-test01",
        deploymentsRunning = 5,
        deploymentsTotal = 5,
        jobsTotal = 41,
        addonsTotal = 3,
        specVersion = 23
    )

    @Test
    fun homePageRendersTheHeroAndDeviceLine() {
        val html = DashboardPages.home(
            plainStatus(), fullMetrics(), DashboardSettingsAccess.THEME_DARK
        )
        assertTrue(html.contains("Overview"))
        // The device line: model, Android version, uptime.
        assertTrue(html.contains("Xiaomi 220333QAG · Android 13 · up 5 d 13 h"))
        // The hero card: online dot, the running count, the
        // manage services door.
        assertTrue(html.contains("Your server is online"))
        assertTrue(html.contains("5 of 5 services running"))
        assertTrue(html.contains("""href="/deployments""""))
        assertTrue(html.contains("Manage services"))
        // The grouped sidebar is the frame now.
        assertTrue(html.contains("Services and data"))
        assertTrue(html.contains("Sign out"))
    }

    @Test
    fun homePageRendersEveryMetricCardFromRealReadings() {
        val html = DashboardPages.home(
            plainStatus(), fullMetrics(), DashboardSettingsAccess.THEME_DARK
        )
        // CPU: value with unit, sparkline, core caption.
        assertTrue(html.contains("CPU load"))
        assertTrue(html.contains(">0.3<span class=\"unit\">%</span>"))
        assertTrue(html.contains("<polyline"))
        assertTrue(html.contains("8 cores"))
        // Temperature: the battery figure, named as such
        // (no CPU temperature source exists).
        assertTrue(html.contains("Temperature"))
        assertTrue(html.contains("41.7"))
        assertTrue(html.contains("Battery temperature"))
        // Network: down rate big, upload in the caption.
        assertTrue(html.contains("Network"))
        assertTrue(html.contains("6.9"))
        assertTrue(html.contains("KB/s"))
        assertTrue(html.contains("Upload 7.6 KB/s"))
        assertTrue(html.contains("whole phone"))
        // Battery: percent, a bar at the real width, state.
        // The width rides in the --w custom property the
        // fillgrow keyframes animate to.
        assertTrue(html.contains("Battery"))
        assertTrue(html.contains("--w:65%"))
        assertTrue(html.contains("On battery"))
        // Memory and storage: used of total, bar and caption.
        assertTrue(html.contains("Memory in use"))
        assertTrue(html.contains("2.2"))
        assertTrue(html.contains("/ 3.6 GB"))
        assertTrue(html.contains("Storage in use"))
        assertTrue(html.contains("25.1"))
        assertTrue(html.contains("/ 42.7 GB"))
    }

    @Test
    fun homePageOmitsMetricCardsForAbsentReadings() {
        val html = DashboardPages.home(
            plainStatus(), DeviceMetrics.EMPTY,
            DashboardSettingsAccess.THEME_DARK
        )
        // CPU and network chart cards always render with
        // their chart boxes; no invented figure anywhere.
        assertTrue(html.contains("id=\"ms-cpu\""))
        assertTrue(html.contains("id=\"ms-network\""))
        assertFalse(html.contains("Temperature"))
        assertFalse(html.contains("Battery"))
        assertFalse(html.contains("Memory in use"))
        // The hero and the store cards still render.
        assertTrue(html.contains("Your server is online"))
        assertTrue(html.contains("agt-test01"))
    }

    @Test
    fun homePageEscapesAHostileModel() {
        val metrics = fullMetrics().copy(model = "<img src=x onerror=1>")
        val html = DashboardPages.home(
            plainStatus(), metrics, DashboardSettingsAccess.THEME_DARK
        )
        assertTrue(html.contains("&lt;img src=x onerror=1&gt;"))
        assertFalse(html.contains("<img src=x"))
    }

    @Test
    fun deploymentsPageEscapesAHostileName() {
        val d = DashboardDeployment(
            id = "d1",
            name = "<script>alert(1)</script>",
            status = "running",
            port = 8080,
            slug = "evil-app",
            activeProfile = "production",
            lastTriggerSource = "git auto deploy",
            lastTriggerAt = 1_700_000_000_000L,
            createdAt = 1_699_000_000_000L
        )
        val html = DashboardPages.deployments(
            listOf(d), DashboardSettingsAccess.THEME_DARK
        )
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertFalse(html.contains("<script>alert(1)</script>"))
        assertTrue(html.contains("evil-app-agt.novamail.store"))
        assertTrue(html.contains("production"))
        assertTrue(html.contains("git auto deploy"))
        assertTrue(html.contains("8080"))
    }

    @Test
    fun deploymentsPageHasTheNewButtonInItsHeaderAndNoForm() {
        val html = DashboardPages.deployments(
            emptyList(), DashboardSettingsAccess.THEME_DARK
        )
        // The header row carries the gold button at the top
        // right, before the table.
        assertTrue(html.contains("""<div class="page-head">"""))
        assertTrue(
            html.contains(
                """<a class="btn-link" href="/deployments/new">New deployment</a>"""
            )
        )
        assertTrue(
            html.indexOf("""<div class="page-head">""") <
                html.indexOf("""<div class="table-wrap">""")
        )
        // The form is not dumped on this page any more.
        assertFalse(html.contains("Create deployment"))
        assertFalse(html.contains("""name="git""""))
        assertFalse(html.contains("""name="kind""""))
    }

    @Test
    fun newDeploymentPageCarriesTheFormAndPostsToTheSameRoute() {
        val html = DashboardPages.newDeployment(
            listOf(TemplateView("static", "Static site")),
            listOf("production"),
            DashboardSettingsAccess.THEME_DARK
        )
        assertTrue(
            html.contains("""<form method="post" action="/deployments/new">""")
        )
        for (field in listOf(
            "kind", "template", "name", "git", "branch",
            "command", "port", "profile"
        )) {
            assertTrue(html.contains("""name="$field""""))
        }
        assertTrue(html.contains("Static site"))
        assertTrue(html.contains("production"))
        assertTrue(html.contains("Create deployment"))
        assertTrue(html.contains("""href="/deployments">Back to deployments</a>"""))
        // A refusal renders here too, notice and form together.
        val refused = DashboardPages.newDeployment(
            emptyList(), emptyList(),
            DashboardSettingsAccess.THEME_DARK,
            notice = "bad repo URL", noticeOk = false
        )
        assertTrue(refused.contains("notice bad"))
        assertTrue(refused.contains("bad repo URL"))
        assertTrue(refused.contains("Create deployment"))
    }

    @Test
    fun shellCarriesTheMobileDrawerTheMotionLayerAndTheAppScript() {
        val html = DashboardPages.deployments(
            emptyList(), DashboardSettingsAccess.THEME_DARK
        )
        // The drawer's moving parts: the hidden checkbox,
        // the mobile bar with its menu label, and the scrim
        // label, in sibling order behind the aside.
        assertTrue(
            html.contains(
                """<input type="checkbox" id="nav-toggle" class="nav-check""""
            )
        )
        assertTrue(html.contains("""<header class="mobile-bar">"""))
        assertTrue(html.contains("""<label for="nav-toggle" class="menu-btn""""))
        assertTrue(html.contains("""<label for="nav-toggle" class="scrim""""))
        assertTrue(
            html.indexOf("nav-toggle") < html.indexOf("<aside")
        )
        // The drawer and the motion layer live in the one
        // stylesheet, and reduced motion switches them off.
        assertTrue(html.contains(".nav-check:checked~.side"))
        assertTrue(html.contains("@keyframes rise"))
        assertTrue(html.contains("@keyframes fillgrow"))
        assertTrue(html.contains("prefers-reduced-motion"))
        // The web app build adds the in place navigation
        // script to signed in shells; it stays inline.
        assertTrue(html.contains("<script>"))
        assertFalse(html.contains("<script src"))
    }

    @Test
    fun liveTerminalTypesIntoTheConsoleItself() {
        val view = TerminalView(
            "agt@phone:~\$ uptime\n<output & noise>\nagt@phone:~\$ ",
            running = true, notice = null, failed = false
        )
        val html = DashboardPages.terminalLive(
            view, DashboardSettingsAccess.THEME_DARK, csrf = "tok-123",
            offset = view.transcript.length
        )
        // One console surface: the transcript in its own
        // span (escaped like everywhere else) and the line
        // being typed rendered by the script into the line
        // span right behind it, inside the same surface.
        assertTrue(html.contains("""id="term-out""""))
        assertTrue(html.contains("""<span id="term-text">"""))
        assertTrue(html.contains("&lt;output &amp; noise&gt;"))
        assertTrue(html.contains("""<span id="term-line"></span>"""))
        // The only input is the visually hidden key
        // capture: no visible typing box or typing row
        // anywhere on the page.
        assertTrue(html.contains("""id="term-input" class="console-keys""""))
        assertFalse(html.contains("console-input-row"))
        assertFalse(html.contains("console-prompt"))
        assertFalse(html.contains("""class="term-form""""))
        // The state bar keeps its connected wording and
        // both actions; the script's cursor styling rides
        // the one stylesheet.
        assertTrue(html.contains("Connected to the phone shell"))
        assertTrue(html.contains("""id="term-connect""""))
        assertTrue(html.contains("""id="term-disconnect""""))
        assertTrue(html.contains(".console-cursor"))

        // Signed out of a shell, the capture input is
        // disabled and the state bar says so.
        val idle = DashboardPages.terminalLive(
            TerminalView("", running = false, notice = null, failed = false),
            DashboardSettingsAccess.THEME_DARK, csrf = "tok-123"
        )
        assertTrue(idle.contains("Not connected"))
        assertTrue(idle.contains("""aria-label="Console input" disabled"""))
    }

    @Test
    fun logsAndTimelinePagesEscapeTheirLines() {
        val logs = DashboardPages.logs(
            listOf(
                DeploymentLogBlock("d1", "app <one>", listOf("listening on <port>"))
            ),
            listOf("""{"action":"deploy & go"}"""),
            DashboardSettingsAccess.THEME_DARK
        )
        assertTrue(logs.contains("app &lt;one&gt;"))
        assertTrue(logs.contains("listening on &lt;port&gt;"))
        assertTrue(logs.contains("&quot;action&quot;"))
        assertTrue(logs.contains("deploy &amp; go"))

        val timeline = DashboardPages.timeline(
            listOf(
                TimelineEvent(
                    1_700_000_000_000L, "App exit: CRASH", "blew up <badly>"
                )
            ),
            DashboardSettingsAccess.THEME_DARK
        )
        assertTrue(timeline.contains("App exit: CRASH"))
        assertTrue(timeline.contains("blew up &lt;badly&gt;"))
        assertTrue(timeline.contains("2023-11-14 22:13:20 UTC"))
    }

    @Test
    fun emptyStatesRender() {
        val deployments = DashboardPages.deployments(
            emptyList(), DashboardSettingsAccess.THEME_DARK
        )
        assertTrue(deployments.contains("No deployments on this phone yet."))
        val logs = DashboardPages.logs(
            emptyList(), emptyList(), DashboardSettingsAccess.THEME_DARK
        )
        assertTrue(logs.contains("No deployment has written a log yet."))
        assertTrue(logs.contains("The action log is empty."))
        val timeline = DashboardPages.timeline(
            emptyList(), DashboardSettingsAccess.THEME_DARK
        )
        assertTrue(timeline.contains("Nothing recorded yet."))
    }

    @Test
    fun statusClassesAndTimeFormat() {
        assertEquals("ok", DashboardPages.statusClass("running"))
        assertEquals("bad", DashboardPages.statusClass("crashed"))
        assertEquals("bad", DashboardPages.statusClass("error"))
        assertEquals("warn", DashboardPages.statusClass("starting"))
        assertEquals("dim", DashboardPages.statusClass("stopped"))
        assertEquals("never", DashboardPages.formatTime(0L))
        assertEquals("never", DashboardPages.formatTime(-5L))
        assertEquals(
            "2023-11-14 22:13:20 UTC",
            DashboardPages.formatTime(1_700_000_000_000L)
        )
    }

    @Test
    fun homeWidgetChoiceHidesUnchosenCardsOnly() {
        val chosen = DashboardPages.home(
            plainStatus(), fullMetrics(), "dark",
            widgets = setOf("cpu", "battery")
        )
        assertTrue(chosen.contains("CPU load"))
        assertTrue(chosen.contains("Battery"))
        assertFalse(chosen.contains("Memory in use"))
        assertFalse(chosen.contains("Storage in use"))
        assertFalse(chosen.contains("Temperature"))
        // No choice saved: every card the readings support.
        val all = DashboardPages.home(plainStatus(), fullMetrics(), "dark")
        assertTrue(all.contains("Memory in use"))
        assertTrue(all.contains("Temperature"))
        // An empty choice is a real choice: no metric cards.
        val none = DashboardPages.home(
            plainStatus(), fullMetrics(), "dark", widgets = emptySet()
        )
        assertFalse(none.contains("CPU load"))
    }

    @Test
    fun homeConnectionsRowShowsTheThreeLegsAndTheirStates() {
        val connections = listOf(
            ConnectionView("Cloudflare tunnel", "connected", "tunnel.example"),
            ConnectionView("Firebase", "connected", "wake, presence and the spec pointer"),
            ConnectionView("PocketBase", "running", "the desk inside this app")
        )
        val html = DashboardPages.home(
            plainStatus(), fullMetrics(), "dark", connections = connections
        )
        assertTrue(html.contains("Connections"))
        assertTrue(html.contains("Cloudflare tunnel"))
        assertTrue(html.contains("Firebase"))
        assertTrue(html.contains("PocketBase"))
        assertTrue(html.contains(">connected</span>"))
        assertTrue(html.contains(">running</span>"))
        // Supabase is gone from the dashboard: the desk replaced it.
        assertFalse(html.contains("Supabase"))
        // No connections wired: no row at all.
        val bare = DashboardPages.home(plainStatus(), fullMetrics(), "dark")
        assertFalse(bare.contains("Connections"))
        // A leg that did not answer reads unknown, never a guess.
        val unknown = DashboardPages.home(
            plainStatus(), fullMetrics(), "dark",
            connections = listOf(ConnectionView("Firebase", "", "wake"))
        )
        assertTrue(unknown.contains(">unknown</span>"))
    }

    @Test
    fun setupAndSignInPagesCarryNoStoreData() {
        val setup = DashboardPages.setup(
            DashboardSettingsAccess.THEME_DARK, null
        )
        assertTrue(setup.contains("This dashboard has no password yet"))
        assertTrue(setup.contains("""name="code""""))
        assertTrue(setup.contains("""name="password""""))
        assertTrue(setup.contains("""name="confirm""""))
        assertTrue(setup.contains("""action="/setup""""))
        // The setup page never prints a code itself: the
        // code is typed into it from the phone's screen.
        assertFalse(setup.contains("setupCode"))
        val signIn = DashboardPages.signIn(
            DashboardSettingsAccess.THEME_DARK, null
        )
        assertTrue(signIn.contains("""name="password""""))
        assertTrue(signIn.contains("""action="/signin""""))
        // The theme switch is present on the pre sign in
        // pages too (item 16: switchable from every page).
        assertTrue(setup.contains("""action="/theme""""))
        assertTrue(signIn.contains("""action="/theme""""))
    }

    @Test
    fun pagesLinkTheAgtFaviconAndTheMarkIsValidSvg() {
        val signIn = DashboardPages.signIn(
            DashboardSettingsAccess.THEME_DARK, null
        )
        assertTrue(
            signIn.contains(
                """<link rel="icon" type="image/svg+xml" href="/favicon.svg">"""
            )
        )
        assertTrue(DashboardPages.FAVICON_SVG.startsWith("<svg"))
        assertTrue(DashboardPages.FAVICON_SVG.contains("#0A0A0B"))
        assertTrue(DashboardPages.FAVICON_SVG.contains("#D9A62E"))
        assertTrue(
            DashboardPages.FAVICON_SVG.contains("M12 3l9 5")
        )
    }

    @Test
    fun stateChangingFormsCarryTheCsrfFieldWhenATokenIsGiven() {
        val field = """<input type="hidden" name="csrf" value="tok-123">"""

        // Deployment row actions and the shell's own sign
        // out form ride on every authed page.
        val d = DashboardDeployment(
            id = "d1", name = "plain app", status = "running",
            port = 8080, slug = "plain-app", activeProfile = "",
            lastTriggerSource = null, lastTriggerAt = null,
            createdAt = 1_699_000_000_000L
        )
        val deployments = DashboardPages.deployments(
            listOf(d), DashboardSettingsAccess.THEME_DARK, csrf = "tok-123"
        )
        assertTrue(deployments.contains(field))
        assertTrue(
            deployments.contains("""action="/signout">$field""")
        )

        val create = DashboardPages.newDeployment(
            emptyList(), emptyList(),
            DashboardSettingsAccess.THEME_DARK, csrf = "tok-123"
        )
        assertTrue(create.contains(field))

        val addons = DashboardPages.addons(
            emptyList(), emptyList(), emptyList(),
            DashboardSettingsAccess.THEME_DARK, csrf = "tok-123"
        )
        assertTrue(addons.contains(field))

        val macros = DashboardPages.macros(
            listOf(MacroView("Morning check", "Sun")),
            DashboardSettingsAccess.THEME_DARK, csrf = "tok-123"
        )
        assertTrue(macros.contains(field))

        val updates = DashboardPages.updates(
            null, false, DashboardSettingsAccess.THEME_DARK,
            csrf = "tok-123"
        )
        assertTrue(updates.contains(field))

        val terminal = DashboardPages.terminal(
            TerminalView("", running = true, notice = null, failed = false),
            DashboardSettingsAccess.THEME_DARK, csrf = "tok-123"
        )
        assertTrue(terminal.contains(field))

        val database = DashboardPages.databaseDetail(
            DatabaseFileView("downloads", "app.db", 4096L, "Downloads"),
            listOf("jobs"), null, null, null, "",
            DashboardSettingsAccess.THEME_DARK, csrf = "tok-123"
        )
        assertTrue(database.contains(field))

        // Settings: the layout, widgets, password and sign
        // out everywhere else forms carry the field, and the
        // theme forms on the same page do not (the theme post
        // is pre session by design and carries no token).
        val settings = DashboardPages.settings(
            theme = DashboardSettingsAccess.THEME_DARK,
            sessions = listOf(
                SessionView(1_000L, 61_000L, current = true),
                SessionView(2_000L, 62_000L, current = false)
            ),
            csrf = "tok-123"
        )
        assertTrue(settings.contains(field))
        assertTrue(
            settings.contains(
                """<form method="post" action="/theme" class="inline-form">""" +
                    """<input type="hidden" name="theme" value="dark">"""
            )
        )

        // The sign in form carries the anonymous token it is
        // handed, as its double submit field.
        val signIn = DashboardPages.signIn(
            DashboardSettingsAccess.THEME_DARK, null, csrfToken = "anon-9"
        )
        assertTrue(
            signIn.contains(
                """<input type="hidden" name="csrf" value="anon-9">"""
            )
        )
    }

    @Test
    fun noTokenRendersNoCsrfFieldAnywhere() {
        val d = DashboardDeployment(
            id = "d1", name = "plain app", status = "running",
            port = 8080, slug = "plain-app", activeProfile = "",
            lastTriggerSource = null, lastTriggerAt = null,
            createdAt = 1_699_000_000_000L
        )
        val deployments = DashboardPages.deployments(
            listOf(d), DashboardSettingsAccess.THEME_DARK
        )
        assertFalse(deployments.contains("""name="csrf""""))
        val signIn = DashboardPages.signIn(
            DashboardSettingsAccess.THEME_DARK, null
        )
        assertFalse(signIn.contains("""name="csrf""""))
        assertEquals("", DashboardPages.csrfField(""))
    }
}
