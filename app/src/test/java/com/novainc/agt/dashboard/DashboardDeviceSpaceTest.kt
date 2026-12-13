package com.novainc.agt.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Device spaces, proved without sockets: the builder,
 * the mapping of every part to its real view, the fleet
 * road words, and the selector are pure page work. */
class DashboardDeviceSpaceTest {

    private fun pcWithComputers(): PcPageView =
        PcPageView.unpaired("home").copy(
            paired = true,
            nodeName = "Studio PC",
            nodeState = "Ready",
            cpuPercent = 31.0,
            memoryFreeBytes = 9_000_000_000L,
            memoryTotalBytes = 16_000_000_000L,
            driveFreeBytes = 200_000_000_000L,
            driveTotalBytes = 500_000_000_000L,
            computers = listOf(
                PcComputerView(
                    "one", "Studio PC", "Windows, cord road",
                    "ready", true, "", "just now"
                ),
                PcComputerView(
                    "two", "Lagos Box", "Linux, WiFi road",
                    "ready", false, "", "a minute ago"
                )
            )
        )

    private fun devices(): List<SpaceDeviceView> =
        DashboardDeviceSpace.devices(
            DashboardDeviceSpace.localDevice("Xiaomi sample", "abc123"),
            pcWithComputers(),
            listOf(
                SpaceDeviceView(
                    "agt:travel", "Travel Phone", "agt",
                    "AGT on Android", "Known to the family", false
                )
            )
        )

    @Test
    fun phoneStandsFirstAndEveryRealDeviceGetsASpace() {
        val list = devices()
        assertEquals(
            listOf("local", "pc:Studio PC", "pc:Lagos Box", "agt:travel"),
            list.map { it.id }
        )
        assertTrue(list[0].working)
        assertTrue(list[1].working)
        assertFalse(list[2].working)
    }

    @Test
    fun unpairedPhoneIsTheOnlySpace() {
        val list = DashboardDeviceSpace.devices(
            DashboardDeviceSpace.localDevice(null, ""),
            PcPageView.unpaired("home")
        )
        assertEquals(1, list.size)
        val page = DashboardDeviceSpace.page(
            DeviceSpaceView(list, "local", emptyList()), "dark"
        )
        assertTrue(page.contains("No other device stands in the family record yet"))
        assertTrue(page.contains("Pair a computer"))
    }

    @Test
    fun phonePartsOpenTheViewsThatAlreadyServeThem() {
        val phone = devices()[0]
        val parts = DashboardDeviceSpace.sections(phone)
            .associateBy { it.key }
        assertEquals(
            listOf(
                "overview", "files", "terminal", "programs",
                "screen", "usb", "storage", "deployments",
                "logs", "resources", "extension", "settings",
                "addons", "domains", "databases"
            ),
            DashboardDeviceSpace.sections(phone).map { it.key }
        )
        assertEquals("/", parts.getValue("overview").href)
        assertEquals("/storage", parts.getValue("files").href)
        assertEquals("/terminal", parts.getValue("terminal").href)
        assertEquals("/usb", parts.getValue("usb").href)
        assertEquals("/deployments", parts.getValue("deployments").href)
        assertEquals("/logs", parts.getValue("logs").href)
        assertEquals("/resources", parts.getValue("resources").href)
        assertEquals("/extension", parts.getValue("extension").href)
        assertEquals("/settings", parts.getValue("settings").href)
        assertEquals("/addons", parts.getValue("addons").href)
        assertEquals("/domains", parts.getValue("domains").href)
        assertEquals("/databases", parts.getValue("databases").href)
        assertNull(parts.getValue("screen").href)
        assertTrue(
            parts.getValue("screen").words.contains("Nothing is faked")
        )
    }

    @Test
    fun pickedComputerPartsOpenTheRealComputerViews() {
        val computer = devices()[1]
        val parts = DashboardDeviceSpace.sections(computer)
            .associateBy { it.key }
        assertEquals("/pc", parts.getValue("overview").href)
        assertEquals("/pc/files", parts.getValue("files").href)
        assertEquals("/pc/terminal", parts.getValue("terminal").href)
        assertEquals("/pc/programs", parts.getValue("programs").href)
        assertEquals("/pc/screen", parts.getValue("screen").href)
        assertEquals("/pc/usb", parts.getValue("usb").href)
        assertEquals("/pc/storage", parts.getValue("storage").href)
        assertEquals("/pc/logs", parts.getValue("logs").href)
        assertEquals(
            "/pc/resources", parts.getValue("resources").href
        )
        assertEquals(
            "/pc/deployments", parts.getValue("deployments").href
        )
        assertEquals(
            "/pc/extension", parts.getValue("extension").href
        )
        assertEquals("/pc/settings", parts.getValue("settings").href)
        assertEquals("/pc/addons", parts.getValue("addons").href)
        assertEquals("/pc/domains", parts.getValue("domains").href)
        assertEquals(
            "/pc/databases", parts.getValue("databases").href
        )
        for (part in parts.values) {
            if (part.key != "screen") {
                assertTrue(part.key, part.href != null)
            }
        }
        assertTrue(
            parts.getValue("files").words.contains("through the pair")
        )
    }

    @Test
    fun unpickedComputerStaysShutUntilItIsPicked() {
        val computer = devices()[2]
        val parts = DashboardDeviceSpace.sections(computer)
            .associateBy { it.key }
        for (key in listOf(
            "files", "terminal", "programs", "screen", "usb",
            "storage", "deployments", "resources", "extension",
            "settings", "addons", "domains", "databases"
        )) {
            assertNull(key, parts.getValue(key).href)
            assertEquals("Pick it first", parts.getValue(key).state)
        }
        assertEquals(
            "/pc/computers?computer=Lagos+Box",
            parts.getValue("overview").href
        )
        val page = DashboardDeviceSpace.page(
            DeviceSpaceView(devices(), computer.id, emptyList()),
            "dark", csrf = "token"
        )
        assertTrue(page.contains("Work on Lagos Box"))
        assertTrue(page.contains("name=\"op\" value=\"select_computer\""))
        assertTrue(page.contains("name=\"section\" value=\"space\""))
        assertTrue(page.contains("name=\"csrf\" value=\"token\""))
    }

    @Test
    fun agtDevicePartsOpenThroughTheFleetRoad() {
        val device = devices()[3]
        val parts = DashboardDeviceSpace.sections(device)
        assertEquals(14, parts.size)
        val byKey = parts.associateBy { it.key }
        assertTrue(
            byKey.getValue("deployments").href
                ?.startsWith("/fleet/device/") == true
        )
        assertEquals(
            "Fleet road", byKey.getValue("deployments").state
        )
        assertTrue(
            byKey.getValue("terminal").words
                .contains("signed fleet road")
        )
        assertNull(byKey.getValue("screen").href)
        assertEquals("No screen view", byKey.getValue("screen").state)
    }

    @Test
    fun selectorMarksThePickedSpaceAndOffersAdding() {
        val bar = DashboardDeviceSpace.selector(devices(), "pc:Studio PC")
        assertTrue(bar.contains("Device space"))
        assertTrue(bar.contains("href=\"/space?device=local\""))
        assertTrue(bar.contains("href=\"/space?device=pc%3AStudio+PC\""))
        assertTrue(bar.contains("space-chip on"))
        assertTrue(bar.contains("aria-current=\"page\""))
        assertTrue(bar.contains("Add a device"))
        assertTrue(bar.contains("href=\"/pc/computers\""))
    }

    @Test
    fun spacePageStandsSelectorFirstWithRealFactsOnly() {
        val list = devices()
        val facts = DashboardDeviceSpace.computerFacts(
            list[1], pcWithComputers()
        )
        val page = DashboardDeviceSpace.page(
            DeviceSpaceView(list, list[1].id, facts), "dark"
        )
        assertTrue(page.indexOf("space-bar") < page.indexOf("<h1>"))
        assertTrue(page.contains("Studio PC"))
        assertTrue(page.contains("31 percent"))
        assertTrue(page.contains("Parts of this space"))
        assertTrue(page.contains("href=\"/pc/screen\""))
        assertFalse(page.contains("Approvals waiting"))
    }

    @Test
    fun runtimeCacheNamesComputersAfterARealReading() {
        val data = RuntimeDashboardData(
            loadDeployments = { emptyList() },
            displayStatus = { "running" },
            readDeploymentLog = { "" },
            jobsTotal = { 0 },
            addonsTotal = { 0 },
            specVersion = { 1L },
            deviceId = { "abc123" },
            exitRecords = { emptyList() },
            actionLogLines = { emptyList() },
            pcPageReader = { _, _ -> pcWithComputers() },
            spaceDevicesReader = {
                listOf(
                    SpaceDeviceView(
                        "pc:Studio PC", "Studio PC", "computer",
                        "duplicate", "ready", true
                    ),
                    SpaceDeviceView(
                        "agt:travel", "Travel Phone", "agt",
                        "AGT on Android", "Known", false
                    )
                )
            }
        )
        assertEquals(
            listOf("pc:Studio PC", "agt:travel"),
            data.spaceDevices().map { it.id }
        )
        data.pcPage("home", emptyMap())
        assertEquals(
            listOf("pc:Studio PC", "pc:Lagos Box", "agt:travel"),
            data.spaceDevices().map { it.id }
        )
    }

    @Test
    fun visibleWordsCarryNoHyphen() {
        val list = devices()
        for (device in list) {
            val page = DashboardDeviceSpace.page(
                DeviceSpaceView(list, device.id, emptyList()),
                "dark", csrf = "token"
            )
            val visible = page
                .replace(Regex("(?s)<style>.*?</style>"), " ")
                .replace(Regex("(?s)<script>.*?</script>"), " ")
                .replace(Regex("<[^>]+>"), " ")
            assertFalse(device.id, visible.contains("-"))
            assertFalse(device.id, visible.contains("–"))
            assertFalse(device.id, visible.contains("—"))
        }
    }
}
