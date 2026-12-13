package com.novainc.agt.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure page proof for the one dashboard fleet registry and
 * the selected Android phone space. No socket opens. */
class DashboardFleetTest {

    private fun device(
        id: String,
        name: String,
        kind: String = "Android phone",
        state: String = "Online",
        trust: String = "family",
        group: String = "Android phones"
    ): FleetDeviceView = FleetDeviceView(
        id = id,
        name = name,
        kind = kind,
        state = state,
        detail = "device agt-" + id,
        trust = trust,
        version = "1.7.25",
        deviceId = "agt-" + id,
        lastSeenMs = System.currentTimeMillis(),
        endpointKnown = true,
        capabilities = listOf("fleetOverview", "fleetMailbox"),
        href = DashboardFleet.deviceHref(id, "overview"),
        group = group
    )

    @Test
    fun fleetListScalesToOneHundredPhonesWithSearchAndGroups() {
        val devices = mutableListOf(
            device(
                "local", "This phone", kind = "This phone",
                state = "Online, this phone", trust = "",
                group = "This phone"
            )
        )
        for (index in 1..100) {
            devices += device(
                "fp" + index,
                "Phone " + index,
                state = if (index % 3 == 0) "Offline" else "Online",
                trust = if (index % 10 == 0) "guest" else "family"
            )
        }
        val html = DashboardFleet.listPage(
            devices, emptyList(), "", "all", "dark", "sidebar", "csrf"
        )
        assertTrue(html.contains("Fleet"))
        assertTrue(html.contains("101"))
        assertTrue(html.contains("Phone 100"))
        assertTrue(html.contains("Android phones"))
        val found = FleetFilter.filter(devices, "phone 99", "all")
        assertEquals(1, found.size)
        assertEquals("Phone 99", found[0].name)
        val guests = FleetFilter.filter(devices, "", "guest")
        assertEquals(10, guests.size)
        val groups = FleetFilter.groups(devices)
        assertTrue(groups.any { it.first == "Android phones" && it.second == 100 })
    }

    @Test
    fun hostileNamesAreEscaped() {
        val html = DashboardFleet.listPage(
            listOf(device("fp1", "<script>alert(1)</script>")),
            emptyList(), "", "all", "dark", "sidebar", "csrf"
        )
        assertFalse(html.contains("<script>alert(1)</script>"))
        assertTrue(html.contains("&lt;script&gt;"))
    }

    @Test
    fun selectedPeerSectionShowsTabsRowsAndPowerfulConfirm() {
        val peer = device("fp9", "Beta phone")
        val view = FleetSectionView(
            device = peer,
            section = "terminal",
            title = "Terminal",
            state = "Online",
            notice = "",
            rows = listOf(
                FleetRowView("Result", "Ran on Beta phone", "")
            ),
            formKind = "terminal"
        )
        val html = DashboardFleet.sectionPage(
            view, "dark", "sidebar", "csrf"
        )
        assertTrue(html.contains("Beta phone"))
        assertTrue(html.contains("Deployments"))
        assertTrue(html.contains("Databases"))
        assertTrue(html.contains("I confirm this powerful action"))
        assertTrue(html.contains("name=\"csrf\""))
        assertTrue(html.contains("/fleet/device/fp9/terminal/action"))
    }

    @Test
    fun guestAndQueueWordsStandPlain() {
        val guest = device(
            "fp2", "Guest phone", state = "Guest", trust = "guest"
        )
        val html = DashboardFleet.listPage(
            listOf(guest),
            listOf(
                FleetQueueView(
                    "Guest phone", "overview.read", "Waiting",
                    "Signed work held in this mailbox."
                )
            ),
            "", "all", "dark", "sidebar", "csrf"
        )
        assertTrue(html.contains("Guest, runs nothing"))
        assertTrue(html.contains("Waiting work"))
        assertTrue(html.contains("overview.read"))
    }

    @Test
    fun lastSeenAndTrustWordsAreHonest() {
        val now = 1_700_000_000_000L
        assertEquals(
            "Not seen yet",
            FleetFilter.lastSeenWords(0L, now)
        )
        assertEquals(
            "Seen 5 minutes ago",
            FleetFilter.lastSeenWords(now - 300_000L, now)
        )
        assertEquals(
            "Trust not known",
            FleetFilter.trustWords("strange")
        )
    }
}
