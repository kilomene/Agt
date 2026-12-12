package com.novainc.agt.dashboard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardPcPagesTest {

    private fun paired(section: String, road: String = "cord"): PcPageView =
        PcPageView.unpaired(section).copy(
            paired = true,
            nodeName = "Windows PC",
            address = "192.168.42.10",
            linkRoad = road,
            nodeState = "Ready",
            cpuPercent = 31.0,
            memoryFreeBytes = 9_000_000_000L,
            memoryTotalBytes = 16_000_000_000L,
            driveFreeBytes = 200_000_000_000L,
            driveTotalBytes = 500_000_000_000L,
            approvals = listOf(
                PcApprovalView(
                    "ap one", "Flash the patched boot image",
                    "This phone, in fastboot on the cord",
                    "Phone restarts, root is verified live", "soon"
                )
            ),
            approvalCount = 1,
            rootSteps = listOf(
                PcRootStepView("Drivers checked on the computer", "Drivers present.", "done"),
                PcRootStepView("Phone seen in fastboot", "Seen plainly.", "done"),
                PcRootStepView("Mi Unlock, your sign in, your word", "Your sign in.", "now"),
                PcRootStepView("Flash the Magisk patched boot image", "Written and checked.", "waiting"),
                PcRootStepView("Verify root on the phone", "Proved live.", "waiting"),
                PcRootStepView("Wake the root tier RAM reliever", "It will never kill AGT.", "waiting")
            )
        )

    @Test
    fun pairedHomeMatchesApprovedShape() {
        val page = DashboardPcPages.page(paired("home"), "dark")
        assertTrue(page.contains("Paired computer"))
        assertTrue(page.contains("Windows PC"))
        assertTrue(page.contains("Cord, USB tethering road"))
        assertTrue(page.contains("Encrypted, pair keys only"))
        assertTrue(page.contains("Computer health"))
        assertTrue(page.contains("Calm and ready"))
        assertTrue(page.contains("Drive the computer"))
        for (word in listOf(
            "Open files", "Open terminal", "Open programs",
            "Open screen", "Open USB devices", "Open root ceremony"
        )) {
            assertTrue(word, page.contains(word))
        }
        assertTrue(page.contains("On the cord"))
        assertTrue(page.contains("href=\"/pc\""))
    }

    @Test
    fun unpairedHomeIsHonestAndHasNoFakeComputer() {
        val page = DashboardPcPages.page(
            PcPageView.unpaired("home"), "dark"
        )
        assertTrue(page.contains("No computer paired yet"))
        assertTrue(page.contains("Pair the computer"))
        assertTrue(page.contains("Pair first"))
        assertFalse(page.contains("Windows PC"))
        assertFalse(page.contains("Calm and ready"))
    }

    @Test
    fun pairingPageCarriesCodeEntryAndConfirmWords() {
        val page = DashboardPcPages.page(
            PcPageView.unpaired("pairing", "pending", "Windows PC"),
            "dark", csrf = "token"
        )
        assertTrue(page.contains("Pair this computer"))
        assertTrue(page.contains("name=\"code\""))
        assertTrue(page.contains("name=\"address\""))
        assertTrue(page.contains("Confirm the pair there"))
        assertTrue(page.contains("dies in five minutes"))
    }

    @Test
    fun approvalsPageDecidesPlainly() {
        val page = DashboardPcPages.page(
            paired("approvals"), "dark", csrf = "token"
        )
        assertTrue(page.contains("Your word needed"))
        assertTrue(page.contains("Flash the patched boot image"))
        assertTrue(page.contains("Approve"))
        assertTrue(page.contains("Refuse"))
        assertTrue(page.contains("one action only"))
    }

    @Test
    fun rootCeremonyShowsSixStepsAndWipeGate() {
        val page = DashboardPcPages.page(
            paired("root"), "dark", csrf = "token"
        )
        for (word in listOf(
            "Drivers checked on the computer",
            "Phone seen in fastboot",
            "Mi Unlock, your sign in, your word",
            "Flash the Magisk patched boot image",
            "Verify root on the phone",
            "Wake the root tier RAM reliever",
            "Unlocking wipes the phone",
            "Begin the ceremony",
            "Stop the ceremony"
        )) {
            assertTrue(word, page.contains(word))
        }
    }

    @Test
    fun wifiRoadSaysCordOutPlainly() {
        val home = DashboardPcPages.page(paired("home", "wifi"), "dark")
        assertTrue(home.contains("Cord out, WiFi holding"))
        assertTrue(home.contains("pair unbroken"))
        val root = DashboardPcPages.page(
            paired("root", "wifi"), "dark", csrf = "token"
        )
        assertTrue(root.contains("Root work waits for the cable"))
    }

    @Test
    fun workingViewsRenderTheirControls() {
        val files = DashboardPcPages.page(
            paired("files").copy(
                files = listOf(
                    PcFileView("notes.txt", "notes.txt", false, 12, 0)
                )
            ),
            "dark", csrf = "token"
        )
        assertTrue(files.contains("notes.txt"))
        assertTrue(files.contains("Write a file on the computer"))
        val terminal = DashboardPcPages.page(
            paired("terminal"), "dark", csrf = "token"
        )
        assertTrue(terminal.contains("Run on the computer"))
        val screen = DashboardPcPages.page(
            paired("screen"), "dark", csrf = "token"
        )
        assertFalse(screen.contains("Capture now"))
        assertFalse(screen.contains("Scroll up"))
        assertFalse(screen.contains("Scroll down"))
        assertTrue(screen.contains("Trackpad mode"))
        assertTrue(screen.contains("id=\"pc-special-keys\""))
        assertTrue(screen.contains("Type here with your phone keyboard"))
        assertFalse(screen.contains("Send keys"))
    }

    private fun ring(section: String): PcPageView =
        PcPageView.unpaired(section).copy(
            paired = true,
            nodeName = "Study PC",
            linkRoad = "cord",
            nodeState = "Ready, waiting for work",
            computers = listOf(
                PcComputerView(
                    "one", "Study PC",
                    "Windows, cord road, version 1.1.0, " +
                        "last word just now, sample",
                    "driving now", true, "3C:7A:9F:10:22:8B",
                    "last word just now"
                ),
                PcComputerView(
                    "two", "Borrowed laptop",
                    "Windows, WiFi road, version 1.1.0, " +
                        "last word 12 minutes ago, sample",
                    "holding", false, "",
                    "last word 12 minutes ago"
                ),
                PcComputerView(
                    "three", "Office desktop",
                    "Windows, asleep, wake address stored, " +
                        "last word yesterday, sample",
                    "asleep", false, "3C:7A:9F:10:22:8B",
                    "last word yesterday"
                )
            ),
            chosenName = "Study PC",
            chosenOs = "Windows",
            chosenVersion = "1.1.0",
            autostartWords = "On, sits in the tray",
            updateWords = "On, signature and hash checked",
            auditRecords = listOf(
                PcAuditView(
                    "power.sleep",
                    "Today 09:41, Study PC, done, approval a91f, sample",
                    "done"
                ),
                PcAuditView(
                    "approval.refused",
                    "Today 09:20, screen session refused by your " +
                        "word, nothing ran, sample",
                    "refused"
                )
            ),
            chainSound = true,
            chainWords = "The chain is sound. Every record links " +
                "to the one before it and matches its hash.",
            revokeName = "Borrowed laptop"
        )

    @Test
    fun computersScreenMatchesApprovedShape() {
        val page = DashboardPcPages.page(ring("computers"), "dark", csrf = "t")
        assertTrue(page.contains("Computers"))
        assertTrue(page.contains("3 paired"))
        assertTrue(page.contains("Study PC"))
        assertTrue(page.contains("DRIVING NOW"))
        assertTrue(page.contains("Borrowed laptop"))
        assertTrue(page.contains("HOLDING"))
        assertTrue(page.contains("Office desktop"))
        assertTrue(page.contains("ASLEEP"))
        assertTrue(page.contains("Add a computer"))
        assertTrue(page.contains("Pair a new computer"))
        assertTrue(page.contains("How install works"))
        assertTrue(page.contains("Drive this one"))
        assertTrue(page.contains("Rename"))
    }

    @Test
    fun powerScreenMatchesApprovedShape() {
        val page = DashboardPcPages.page(ring("power"), "dark", csrf = "t")
        assertTrue(page.contains("Power, Study PC"))
        assertTrue(page.contains("Awake, cord road"))
        assertTrue(page.contains("This computer"))
        assertTrue(page.contains("Sleep"))
        assertTrue(page.contains("Restart"))
        assertTrue(page.contains("Shut down"))
        assertTrue(page.contains("Wake another computer"))
        assertTrue(page.contains("Send wake packet"))
        assertTrue(page.contains("Start and updates"))
        assertTrue(page.contains("one approval one action"))
    }

    @Test
    fun auditScreenMatchesApprovedShape() {
        val page = DashboardPcPages.page(ring("audit"), "dark", csrf = "t")
        assertTrue(page.contains("Audit log, Study PC"))
        assertTrue(page.contains("Chain sound"))
        assertTrue(page.contains("The chain is sound"))
        assertTrue(page.contains("Recent actions"))
        assertTrue(page.contains("power.sleep"))
        assertTrue(page.contains("DONE"))
        assertTrue(page.contains("REFUSED"))
        assertTrue(
            page.contains("No secrets, no file contents, no passwords")
        )
    }

    @Test
    fun revokeScreenMatchesApprovedShape() {
        val page = DashboardPcPages.page(ring("revoke"), "dark", csrf = "t")
        assertTrue(page.contains("Emergency revoke"))
        assertTrue(page.contains("Revoke Borrowed laptop now?"))
        assertTrue(page.contains("REVOKE ASKED"))
        assertTrue(page.contains("Phone keys"))
        assertTrue(page.contains("Wiped at once"))
        assertTrue(
            page.contains("Wiped on contact, lease bound meanwhile")
        )
        assertTrue(page.contains("within seven days"))
        assertTrue(page.contains("Revoke now, wipe keys"))
        assertTrue(page.contains("Keep the pair"))
    }

    @Test
    fun hostingSectionsRenderNodeRowsAndActions() {
        for (section in listOf(
            "deployments", "logs", "resources", "storage",
            "extension", "settings", "addons", "domains",
            "databases"
        )) {
            val page = DashboardPcPages.page(
                paired(section).copy(
                    hostingLines = listOf("Read live from the node"),
                    hostingRows = listOf(
                        PcHostingRowView(
                            "sample row", "sample detail",
                            "running", "sample row",
                            listOf("restart")
                        )
                    )
                ),
                "dark", csrf = "token"
            )
            assertTrue(section, page.contains("sample row"))
            assertTrue(section, page.contains("Read live from the node"))
            assertTrue(
                section,
                page.contains("name=\"op\" value=\"hosting_action\"")
            )
            assertTrue(
                section,
                page.contains(
                    "name=\"hostingSection\" value=\"" + section + "\""
                )
            )
            assertTrue(section, page.contains("Send to the computer"))
            assertTrue(
                section,
                page.contains("href=\"/pc/" + section + "\"")
            )
        }
        val logs = DashboardPcPages.page(
            paired("logs"), "dark", csrf = "token"
        )
        assertTrue(logs.contains("href=\"/pc/audit\""))
        val storage = DashboardPcPages.page(
            paired("storage"), "dark", csrf = "token"
        )
        assertTrue(storage.contains("href=\"/pc/files\""))
    }

    @Test
    fun hostingSectionWithoutNodeSupportSaysSoPlainly() {
        val page = DashboardPcPages.page(
            paired("deployments").copy(
                hostingNote = "This computer node does not " +
                    "carry hosting.deployments yet."
            ),
            "dark", csrf = "token"
        )
        assertTrue(page.contains("does not"))
        assertTrue(page.contains("hosting.deployments"))
        assertFalse(page.contains("sample row"))
        val unpaired = DashboardPcPages.page(
            PcPageView.unpaired("addons"), "dark", csrf = "token"
        )
        assertTrue(unpaired.contains("Pair first"))
        assertFalse(unpaired.contains("Send to the computer"))
    }

    @Test
    fun emptyRingScreensAreHonest() {
        for (section in listOf("computers", "power", "audit")) {
            val page = DashboardPcPages.page(
                PcPageView.unpaired(section), "dark", csrf = "t"
            )
            assertTrue(section, page.contains("No computer paired"))
            assertFalse(section, page.contains("Study PC"))
        }
    }
}
