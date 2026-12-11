package com.novainc.agt.dashboard

import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardDevicePagesTest {

    private val access = AccessView(
        "Reduced mode, AGT folders only",
        "AGT can use its own folder on every volume.",
        "Grant All files access on the phone to open whole volumes.",
        "Reduced mode still browses and copies inside the AGT folder."
    )

    private val card = VolumeView(
        id = "card1", name = "SD card", kind = "SD card",
        state = "Mounted", setup = "Portable storage",
        access = "Full volume access",
        totalBytes = 64_000_000_000, freeBytes = 20_000_000_000,
        usedBytes = 44_000_000_000, fileSystem = "exfat",
        browsable = true, writable = true
    )

    @Test
    fun usbEmptyStateAndPcCardRender() {
        val page = DashboardDevicePages.usb(
            UsbPageView(
                hostSupported = true, devices = emptyList(),
                volumes = emptyList(),
                pcLink = PcLinkView(
                    "Connected for charging only", "Charging.", true, true, 80
                ),
                access = access
            ),
            theme = "dark", csrf = "token"
        )
        assertTrue(page.contains("Nothing is plugged into the phone"))
        assertTrue(page.contains("companion program on the computer"))
        assertTrue(page.contains("device-live"))
    }

    @Test
    fun usbDeviceAndDriveRender() {
        val page = DashboardDevicePages.usb(
            UsbPageView(
                hostSupported = true,
                devices = listOf(
                    UsbDeviceView(
                        id = "bus1", name = "Keyboard", kind = "Keyboard",
                        vendorProduct = "Vendor 0x1234 product 0x5678",
                        permission = "Permission not requested yet",
                        className = "Human interface",
                        interfacesText = "Human interface with 1 endpoints",
                        serial = null
                    )
                ),
                volumes = listOf(card.copy(kind = "USB drive", name = "Stick")),
                pcLink = PcLinkView(
                    "Not connected to a computer", "No cable.", false, false, null
                ),
                access = access,
                listingVolumeId = "card1",
                entries = listOf(
                    VolumeEntryView("Photos", "Photos", true, 0, 1000),
                    VolumeEntryView("notes.txt", "notes.txt", false, 2048, 2000)
                )
            ),
            theme = "dark", csrf = "token"
        )
        assertTrue(page.contains("Keyboard"))
        assertTrue(page.contains("Ask permission on the phone"))
        assertTrue(page.contains("notes.txt"))
        assertTrue(page.contains("Download zip"))
        assertTrue(page.contains("Upload a file here"))
    }

    @Test
    fun sdMissingAndPresentRender() {
        val missing = DashboardDevicePages.sd(
            SdPageView(null, emptyList(), access), theme = "dark", csrf = "token"
        )
        assertTrue(missing.contains("No SD card is in the phone"))
        val present = DashboardDevicePages.sd(
            SdPageView(
                card = card, volumes = listOf(card), access = access,
                entries = listOf(
                    VolumeEntryView("movie.mp4", "movie.mp4", false, 900_000_000, 3000)
                ),
                biggestFiles = listOf(
                    VolumeEntryView("movie.mp4", "movie.mp4", false, 900_000_000, 3000)
                ),
                adminNote = "Settings, Storage, SD card, Format."
            ),
            theme = "dark", csrf = "token"
        )
        assertTrue(present.contains("Biggest files"))
        assertTrue(present.contains("Search the card by name"))
        assertTrue(present.contains("Format and eject"))
    }

    @Test
    fun devicePagesCarryPresentationHooks() {
        val page = DashboardDevicePages.sd(
            SdPageView(
                card = card, volumes = listOf(card), access = access,
                entries = listOf(
                    VolumeEntryView("Photos", "Photos", true, 0, 1000),
                    VolumeEntryView("notes.txt", "notes.txt", false, 2048, 2000)
                )
            ),
            theme = "dark", csrf = "token"
        )
        assertTrue(page.contains("device-page"))
        assertTrue(page.contains("file-link"))
        assertTrue(page.contains("file-actions"))
        assertTrue(page.contains("type=\"search\""))
        assertTrue(page.contains("type=\"text\" name=\"name\""))
        assertTrue(!page.contains("style=\"display:inline\""))
    }

    @Test
    fun ramPageStatesTheLawAndResting() {
        val page = DashboardDevicePages.ram(
            RamPageView(
                memoryTotalBytes = 3_600_000_000,
                memoryFreeBytes = 1_200_000_000,
                loads = listOf(
                    RamLoadView(
                        id = "a", name = "browser one", state = "Resting",
                        memoryBytes = null, unusedMs = 3_600_000,
                        browser = true, protectedByOwner = false
                    )
                ),
                log = listOf(RamLogView(1000, "browser one shed")),
                autoEnabled = true, idleWindowMinutes = 30,
                lastReliefMs = 1000, lastMeasuredDiffBytes = 200_000_000
            ),
            theme = "dark", csrf = "token"
        )
        assertTrue(page.contains("The reliever will not kill AGT"))
        assertTrue(page.contains("Free RAM now"))
        assertTrue(page.contains("Resting"))
        assertTrue(page.contains("Wake"))
        assertTrue(page.contains("Protect"))
    }
}
