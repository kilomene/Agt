package com.novainc.agt.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Socket free route proof for the fleet pages and the
 * signed fleet doors. The server is never started. Dispatch
 * runs the same route chain the socket road runs. */
class DashboardFleetRouteTest {

    private class FakeData : DashboardData {
        override fun hostStatus() = HostStatus(
            "agt-test01", 1, 2, 3, 4, 26
        )

        override fun deployments() = emptyList<DashboardDeployment>()
        override fun deploymentLogs() = emptyList<DeploymentLogBlock>()
        override fun actionLog() = emptyList<String>()
        override fun timeline() = emptyList<TimelineEvent>()

        override fun fleetDevices(): List<FleetDeviceView> = listOf(
            FleetDeviceView(
                id = "local", name = "This phone",
                kind = "This phone", state = "Online, this phone",
                detail = "device agt-test01", href = "/",
                group = "This phone"
            ),
            FleetDeviceView(
                id = "fpbeta", name = "Beta phone",
                kind = "Android phone", state = "Online",
                detail = "device agt-beta", trust = "family",
                version = "1.7.25", deviceId = "agt-beta",
                lastSeenMs = System.currentTimeMillis(),
                endpointKnown = true,
                href = DashboardFleet.deviceHref(
                    "fpbeta", "overview"
                ),
                group = "Android phones"
            )
        )

        override fun fleetSection(
            fingerprint: String,
            section: String,
            query: Map<String, String>
        ): FleetSectionView? {
            if (fingerprint != "fpbeta") return null
            val device = fleetDevices()[1]
            return FleetSectionView(
                device = device,
                section = section,
                title = DashboardFleet.sectionTitle(section),
                state = "Online",
                rows = listOf(
                    FleetRowView(
                        "Deployments", "1 running of 2", ""
                    )
                ),
                formKind = if (section == "deployments") {
                    "deployments"
                } else {
                    ""
                }
            )
        }

        override fun spaceDevices(): List<SpaceDeviceView> = listOf(
            SpaceDeviceView(
                "fleet:fpbeta", "Beta phone", "agt",
                "device agt-beta", "Online", true
            )
        )
    }

    private class FakeActions : DashboardActions {
        var fleetCalls = mutableListOf<String>()
        var localCalls = 0

        override fun deploymentAction(
            deploymentId: String,
            action: String
        ): ActionResult {
            localCalls++
            return ActionResult(true, "local")
        }

        override fun createDeployment(
            request: NewDeploymentRequest
        ): ActionResult {
            localCalls++
            return ActionResult(true, "local")
        }

        override fun installAddon(
            url: String,
            sha256: String
        ): ActionResult {
            localCalls++
            return ActionResult(true, "local")
        }

        override fun removeAddon(addonId: String): ActionResult {
            localCalls++
            return ActionResult(true, "local")
        }

        override fun runMacro(name: String): MacroRunView {
            localCalls++
            return MacroRunView(name, true, "local", 0, "")
        }

        override fun startUpdateAll(): Boolean {
            localCalls++
            return true
        }

        override fun updateAllRunning(): Boolean = false

        override fun fleetAction(
            fingerprint: String,
            op: String,
            fields: Map<String, String>
        ): ActionResult {
            fleetCalls += fingerprint + ":" + op
            return ActionResult(
                true, "Work landed on Beta phone."
            )
        }

        override fun fleetDoor(
            path: String,
            body: String
        ): ActionResult = ActionResult(
            body.contains("signed"),
            "{\"ok\":true}"
        )
    }

    private class FakeTerminal : DashboardTerminal {
        override fun view(sessionKey: String) =
            TerminalView("", true, null, false)

        override fun runCommand(
            sessionKey: String,
            command: String
        ) = view(sessionKey)

        override fun closeSession(sessionKey: String) {}
        override fun closeAll() {}
    }

    private class Fixture {
        val dir: File = Files.createTempDirectory(
            "fleet-route-test"
        ).toFile()
        val store = DashboardStore(File(dir, "dashboard.json"))
        val actions = FakeActions()
        val server = DashboardServer(
            store = store,
            data = FakeData(),
            terminal = FakeTerminal(),
            actions = actions,
            port = 0
        )
        val password = "fleet route phrase"

        init {
            store.setPasswordRecord(
                PasswordChain.create(password, iterations = 5_000)
            )
        }

        fun signIn(): Pair<String, String> {
            val answer = server.dispatch(
                "POST", "/signin",
                form = mapOf("password" to password)
            )
            assertEquals(303, answer.status)
            var session = ""
            var csrf = ""
            for (cookie in answer.cookies) {
                val pair = cookie.substringBefore(';')
                val parts = pair.split('=', limit = 2)
                if (parts.size == 2) {
                    when (parts[0]) {
                        DashboardServer.COOKIE_NAME ->
                            session = parts[1]
                        DashboardServer.CSRF_COOKIE_NAME ->
                            csrf = parts[1]
                    }
                }
            }
            assertTrue(session.isNotEmpty())
            assertTrue(csrf.isNotEmpty())
            return session to csrf
        }

        fun headers(session: String, csrf: String) = mapOf(
            "cookie" to DashboardServer.COOKIE_NAME + "=" +
                session + "; " +
                DashboardServer.CSRF_COOKIE_NAME + "=" + csrf,
            "host" to "agt.example",
            "origin" to "https://agt.example"
        )
    }

    @Test
    fun signedOutFleetRedirectsAndSignedInFleetAnswers() {
        val f = Fixture()
        val out = f.server.dispatch("GET", "/fleet")
        assertEquals(303, out.status)
        assertEquals("/signin", out.headers["Location"])
        val (session, csrf) = f.signIn()
        val answer = f.server.dispatch(
            "GET", "/fleet", headers = f.headers(session, csrf)
        )
        assertEquals(200, answer.status)
        assertTrue(answer.body.contains("Beta phone"))
        assertTrue(answer.body.contains("This phone"))
        assertTrue(answer.body.contains("Fleet"))
    }

    @Test
    fun selectedPeerSectionAndUnknownPeer() {
        val f = Fixture()
        val (session, csrf) = f.signIn()
        val answer = f.server.dispatch(
            "GET", "/fleet/device/fpbeta/deployments",
            headers = f.headers(session, csrf)
        )
        assertEquals(200, answer.status)
        assertTrue(answer.body.contains("Beta phone"))
        assertTrue(answer.body.contains("1 running of 2"))
        val missing = f.server.dispatch(
            "GET", "/fleet/device/nope/overview",
            headers = f.headers(session, csrf)
        )
        assertEquals(404, missing.status)
    }

    @Test
    fun fleetActionRoutesToFleetSeamOnlyAndNeedsCsrf() {
        val f = Fixture()
        val (session, csrf) = f.signIn()
        val refused = f.server.dispatch(
            "POST", "/fleet/device/fpbeta/deployments/action",
            headers = f.headers(session, csrf),
            form = mapOf(
                "op" to "deployments.action",
                "deploymentId" to "dep1",
                "action" to "restart"
            )
        )
        assertEquals(403, refused.status)
        assertTrue(f.actions.fleetCalls.isEmpty())
        val answer = f.server.dispatch(
            "POST", "/fleet/device/fpbeta/deployments/action",
            headers = f.headers(session, csrf),
            form = mapOf(
                "csrf" to csrf,
                "op" to "deployments.action",
                "deploymentId" to "dep1",
                "action" to "restart"
            )
        )
        assertEquals(200, answer.status)
        assertEquals(
            listOf("fpbeta:deployments.action"),
            f.actions.fleetCalls
        )
        assertEquals(0, f.actions.localCalls)
        assertTrue(answer.body.contains("Work landed on Beta phone."))
    }

    @Test
    fun signedFleetDoorNeedsNoSession() {
        val f = Fixture()
        val answer = f.server.dispatch(
            "POST", "/fleet/request",
            headers = mapOf("host" to "agt.example"),
            rawBody = "{\"signed\":true}"
        )
        assertEquals(200, answer.status)
        assertTrue(answer.body.contains("\"ok\":true"))
    }

    @Test
    fun fragmentAnswersMainRegionOnly() {
        val f = Fixture()
        val (session, csrf) = f.signIn()
        val headers = f.headers(session, csrf) +
            ("x-agt-frag" to "1")
        val answer = f.server.dispatch(
            "GET", "/fleet", headers = headers
        )
        assertEquals(200, answer.status)
        assertTrue(answer.body.contains("Beta phone"))
        assertTrue(!answer.body.contains("<!DOCTYPE html>"))
    }
}
