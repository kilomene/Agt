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
        val html = DashboardPages.home(status, DashboardSettingsAccess.THEME_LIGHT)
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
        assertFalse(html.contains("<script"))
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
    fun lockedAndSignInPagesCarryNoStoreData() {
        val locked = DashboardPages.locked(DashboardSettingsAccess.THEME_DARK)
        assertTrue(locked.contains("Dashboard locked"))
        assertTrue(locked.contains("no open mode"))
        val signIn = DashboardPages.signIn(
            DashboardSettingsAccess.THEME_DARK, null
        )
        assertTrue(signIn.contains("""name="password""""))
        assertTrue(signIn.contains("""action="/signin""""))
        // The theme switch is present on the pre sign in
        // pages too (item 16: switchable from every page).
        assertTrue(locked.contains("""action="/theme""""))
        assertTrue(signIn.contains("""action="/theme""""))
    }
}
