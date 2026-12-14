package com.novainc.agt.dashboard

import com.novainc.agt.agent.AgentTrust
import com.novainc.agt.core.AgentKey
import com.novainc.agt.core.AgtSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phoenix main on the dashboard Agents page. A wipe can clear
 * every stored agent row, and the page once fed from the stored
 * rows alone, so it read empty and the owner could not reach the
 * Phoenix desktop or watch links from AGT itself. These checks
 * pin the repair with no socket opened: the effective list and
 * the data seam both guarantee a MAIN entry, and the detail page
 * prints the full link text beside each Open button, escaped.
 */
class DashboardAgentsMainTest {

    private fun data(
        loadAgents: () -> List<AgentKey>,
        links: Map<String, String> = emptyMap()
    ): RuntimeDashboardData = RuntimeDashboardData(
        loadDeployments = { emptyList() },
        displayStatus = { "" },
        readDeploymentLog = { "" },
        jobsTotal = { 0 },
        addonsTotal = { 0 },
        specVersion = { 0L },
        deviceId = { "device" },
        exitRecords = { emptyList() },
        actionLogLines = { emptyList() },
        loadAgents = loadAgents,
        linkResolver = { capabilityId, _ -> links[capabilityId] }
    )

    @Test
    fun emptyStoredRowsStillYieldPhoenixMain() {
        // The wipe shape: no stored rows and no legacy key. The
        // stored view is empty, the effective view is not.
        val wiped = AgtSettings()
        assertTrue(AgentTrust.storedAgents(wiped).isEmpty())
        val effective = AgentTrust.agentsOf(wiped)
        assertEquals(1, effective.size)
        assertEquals(
            AgentTrust.MAIN_AGENT_ID,
            AgentTrust.storedAgentId(effective[0])
        )
        assertEquals(
            AgentKey.ROLE_MAIN, AgentTrust.storedRole(effective[0])
        )
    }

    @Test
    fun agentsPageShowsPhoenixWhenLoaderHandsBackNothing() {
        // Even a loader that returns the empty stored list cannot
        // empty the Agents page any more.
        val agents = data(loadAgents = { emptyList() }).agents()
        assertEquals(1, agents.size)
        assertEquals(AgentTrust.MAIN_AGENT_ID, agents[0].agentId)
        assertEquals(AgentKey.ROLE_MAIN, agents[0].role)

        val page = DashboardPages.agents(agents, "dark")
        assertTrue(page.contains(AgentTrust.MAIN_AGENT_ID))
        assertFalse(page.contains("No agents admitted"))
    }

    @Test
    fun phoenixDetailResolvesWithNoStoredRows() {
        val detail = data(
            loadAgents = { emptyList() },
            links = mapOf(
                "xfce.link" to "https://desktop.example/FAKE",
                "watch.link" to "https://watch.example/FAKE"
            )
        ).agentDetail(AgentTrust.MAIN_AGENT_ID)
        assertNotNull(detail)
        assertEquals(
            "https://desktop.example/FAKE", detail!!.desktopLink
        )
        assertEquals("https://watch.example/FAKE", detail.watchLink)
    }

    @Test
    fun storedAgentsWithoutMainGainPhoenixFirst() {
        val scout = AgentKey("scout", "c2NvdXQ=", AgentKey.ROLE_AGENT, 5L)
        val agents = data(loadAgents = { listOf(scout) }).agents()
        assertEquals(2, agents.size)
        assertEquals(AgentTrust.MAIN_AGENT_ID, agents[0].agentId)
        assertEquals("scout", agents[1].agentId)
    }

    @Test
    fun detailPagePrintsFullLinkTextEscapedBesideButtons() {
        val desktop = "https://desktop.example/FAKE?a=1&b=<x>"
        val watch = "https://watch.example/FAKE?a=1&b=<x>"
        val detail = AgentDetail(
            summary = AgentSummary(
                agentId = AgentTrust.MAIN_AGENT_ID,
                role = AgentKey.ROLE_MAIN,
                addedAt = 0L,
                lastActivityAt = null,
                deploymentsOwned = 0,
                jobsRun = 0
            ),
            deployments = emptyList(),
            recentJobs = emptyList(),
            desktopLink = desktop,
            watchLink = watch
        )
        val page = DashboardPages.agentDetail(detail, "dark")
        assertTrue(page.contains("Open desktop"))
        assertTrue(page.contains("Open watch"))
        // Full text, readable and copyable, with markup neutralised.
        assertTrue(
            page.contains(
                "Desktop link: https://desktop.example/FAKE" +
                    "?a=1&amp;b=&lt;x&gt;"
            )
        )
        assertTrue(
            page.contains(
                "Watch link: https://watch.example/FAKE" +
                    "?a=1&amp;b=&lt;x&gt;"
            )
        )
        assertFalse(page.contains("b=<x>"))
    }
}
