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
        assertTrue(screen.contains("Capture the screen"))
        assertTrue(screen.contains("Send mouse"))
        assertTrue(screen.contains("Send keys"))
    }
}
