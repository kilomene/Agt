package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Detection choices off device: RAM tier from reported
 * totalMem, storage gate, bootstrap gate per CPU, owner
 * override. The owner never guesses; these are the choices
 * the app makes from detected facts.
 */
class DeviceProfileTest {

    private fun detect(
        abis: List<String> = listOf("arm64-v8a", "armeabi-v7a"),
        ram: Long = 3_700_000_000L,
        free: Long = 5_000_000_000L,
        override: String? = null,
        downloadPublished: Boolean = false,
        model: String = "220333QAG"
    ) = DeviceProfile.detect(
        model = model,
        androidRelease = "13",
        sdkInt = 33,
        supportedAbis = abis,
        totalRamBytes = ram,
        freeStorageBytes = free,
        overrideWord = override,
        downloadPublished = downloadPublished
    )

    @Test
    fun ramTiersFollowMarketedSizeFromReportedBytes() {
        // Reported totalMem runs under marketed size.
        assertEquals(RamTier.LITE, RamTier.forTotalRamBytes(900_000_000L))
        assertEquals(RamTier.SMALL, RamTier.forTotalRamBytes(1_800_000_000L))
        assertEquals(RamTier.SMALL, RamTier.forTotalRamBytes(2_800_000_000L))
        assertEquals(RamTier.FULL, RamTier.forTotalRamBytes(3_700_000_000L))
        assertEquals(RamTier.FULL, RamTier.forTotalRamBytes(7_500_000_000L))
        assertEquals(RamTier.LITE, RamTier.forTotalRamBytes(0L))
    }

    @Test
    fun liteCapsAreStrictAndFullCapsAreTheOldDefaults() {
        val lite = detect(ram = 900_000_000L)
        assertEquals(RamTier.LITE, lite.tier)
        assertEquals(1, lite.caps.maxTotalDeployments)
        assertEquals(1, lite.caps.maxDeploymentsPerAgent)
        assertEquals(256, lite.caps.childHeapCapMb)
        assertFalse(lite.caps.xfceDefaultOn)
        assertFalse(lite.caps.watchDefaultOn)
        assertFalse(lite.caps.prootDistroAuto)
        assertEquals(75, lite.caps.pressureThresholdPercent)

        val full = detect()
        assertEquals(RamTier.FULL, full.tier)
        assertEquals(10, full.caps.maxDeploymentsPerAgent)
        assertEquals(50, full.caps.maxTotalDeployments)
        assertEquals(0, full.caps.childHeapCapMb)
        assertEquals(85, full.caps.pressureThresholdPercent)
        assertEquals(2_000L, full.caps.restoreStaggerMs)
    }

    @Test
    fun ownerOverrideWinsAndUnknownWordReadsAutomatic() {
        val overridden = detect(override = "lite")
        assertEquals(RamTier.LITE, overridden.tier)
        assertTrue(overridden.tierOverridden)
        assertTrue(overridden.profileText().contains("owner choice"))

        val automatic = detect(override = "banana")
        assertEquals(RamTier.FULL, automatic.tier)
        assertFalse(automatic.tierOverridden)
    }

    @Test
    fun ownerBuildForcesFullProfileOnAnyRamVariant() {
        val forced = DeviceProfile.detect(
            model = "220333QAG",
            androidRelease = "13",
            sdkInt = 33,
            supportedAbis = listOf("arm64-v8a"),
            totalRamBytes = 2_800_000_000L,
            freeStorageBytes = 5_000_000_000L,
            forceFullProfile = true
        )
        assertEquals(RamTier.FULL, forced.tier)
        assertFalse(forced.tierOverridden)
        assertEquals(50, forced.caps.maxTotalDeployments)

        val ownerOverrideWins = DeviceProfile.detect(
            model = "220333QAG",
            androidRelease = "13",
            sdkInt = 33,
            supportedAbis = listOf("arm64-v8a"),
            totalRamBytes = 2_800_000_000L,
            freeStorageBytes = 5_000_000_000L,
            overrideWord = "small",
            forceFullProfile = true
        )
        assertEquals(RamTier.SMALL, ownerOverrideWins.tier)
    }

    @Test
    fun arm64BootstrapReadyBundledAndStorageGateBlocks() {
        assertEquals(
            BootstrapGate.READY_BUNDLED, detect().bootstrapGate
        )
        val blocked = detect(free = 100_000_000L)
        assertEquals(
            BootstrapGate.STORAGE_BLOCKED, blocked.bootstrapGate
        )
        assertTrue(blocked.bootstrapMessage.contains("Free storage"))
        assertTrue(
            DeviceProfile.requiredFreeBytes(52_000_000L) in
                300_000_000L..450_000_000L
        )
    }

    @Test
    fun armv7GateIsNotPublishedThenDownloadWhenPublished() {
        val armv7 = listOf("armeabi-v7a", "armeabi")
        val unpublished = detect(abis = armv7, ram = 1_800_000_000L)
        assertEquals(DeviceArch.ARMV7, unpublished.arch)
        assertEquals(RamTier.SMALL, unpublished.tier)
        assertEquals(
            BootstrapGate.NOT_PUBLISHED, unpublished.bootstrapGate
        )
        assertTrue(
            unpublished.bootstrapMessage
                .contains("not shipped in this build yet")
        )

        val published = detect(
            abis = armv7, ram = 1_800_000_000L,
            downloadPublished = true
        )
        assertEquals(
            BootstrapGate.READY_DOWNLOAD, published.bootstrapGate
        )
    }

    @Test
    fun x8664AndUnsupportedCpuGates() {
        val x86 = detect(abis = listOf("x86_64", "x86"))
        assertEquals(DeviceArch.X86_64, x86.arch)
        assertEquals(BootstrapGate.NOT_PUBLISHED, x86.bootstrapGate)
        // The signed manifest being published for armv7
        // must not make x86_64 download ready: no x86 pack
        // rides that road.
        val x86ManifestSet = detect(
            abis = listOf("x86_64", "x86"),
            downloadPublished = true
        )
        assertEquals(
            BootstrapGate.NOT_PUBLISHED,
            x86ManifestSet.bootstrapGate
        )

        val unsupported = detect(abis = listOf("x86"))
        assertEquals(null, unsupported.arch)
        assertEquals(
            BootstrapGate.UNSUPPORTED_CPU,
            unsupported.bootstrapGate
        )
    }

    @Test
    fun summaryLinesCarryDetectedValues() {
        val lines = detect().summaryLines().toMap()
        assertEquals("220333QAG", lines["Phone"])
        assertEquals("13 (API 33)", lines["Android"])
        assertEquals("arm64-v8a", lines["CPU"])
        assertEquals("3.7 GB", lines["RAM"])
        assertEquals("5.0 GB", lines["Free storage"])
        assertTrue(lines["Profile"]!!.contains("Full"))
    }
}
