package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CPU selection for the universal APK, off device: the phone
 * ABI list in its own preference order decides, arm64 keeps
 * its exact bootstrap asset and pin, armv7 ships its native
 * binaries and desk bundle with the bootstrap on the signed
 * download road, and x86_64 reports not shipped in one plain
 * sentence instead of guessing.
 */
class DeviceArchTest {

    @Test
    fun arm64PhonePicksArm64EvenThoughItAlsoListsArmv7() {
        val arch = DeviceArch.select(
            listOf("arm64-v8a", "armeabi-v7a", "armeabi")
        )
        assertEquals(DeviceArch.ARM64, arch)
        assertEquals("bootstrap-aarch64.zip", arch!!.bootstrapAsset)
        assertEquals(AgtConfig.BOOTSTRAP_ASSET, arch.bootstrapAsset)
        assertEquals(AgtConfig.BOOTSTRAP_SHA256, arch.bootstrapSha256)
        assertTrue(arch.bootstrapShipped)
        assertTrue(arch.bootstrapAvailable)
        assertTrue(arch.nativePayloadShipped)
        assertEquals(AgtConfig.DESK_BUNDLE_ASSET, arch.deskBundleAsset)
        assertEquals(AgtConfig.DESK_BUNDLE_SHA256, arch.deskBundleSha256)
        assertEquals("arm64", arch.pkgArch)
        assertNull(arch.notShippedMessage("Linux bootstrap"))
        assertNull(arch.notShippedMessage("NovaBase desk"))
    }

    @Test
    fun armv7OnlyPhonePicksArmv7WithDownloadBootstrap() {
        val arch = DeviceArch.select(listOf("armeabi-v7a", "armeabi"))
        assertEquals(DeviceArch.ARMV7, arch)
        assertEquals("bootstrap-armv7.zip", arch!!.bootstrapAsset)
        assertNull(arch.bootstrapSha256)
        // Not bundled, and bootstrapShipped means bundled
        // only. The pack rides the signed manifest road at
        // the same bootstrap version string as arm64.
        assertFalse(arch.bootstrapShipped)
        assertTrue(arch.bootstrapViaManifest)
        assertTrue(arch.bootstrapDownloadPublished)
        assertTrue(arch.bootstrapAvailable)
        assertTrue(
            AgtConfig.BOOTSTRAP_MANIFEST_URL.startsWith("https://")
        )
        assertEquals("agt-bootstrap-v7", AgtConfig.BOOTSTRAP_VERSION)
        // Tunnel binaries and the desk bundle ship per CPU.
        assertTrue(arch.nativePayloadShipped)
        assertEquals("desk-armv7.bundle", arch.deskBundleAsset)
        assertEquals(
            AgtConfig.DESK_BUNDLE_ARMV7_ASSET, arch.deskBundleAsset
        )
        assertEquals(
            AgtConfig.DESK_BUNDLE_ARMV7_SHA256, arch.deskBundleSha256
        )
        assertEquals("armhf", arch.pkgArch)
        assertEquals(40, arch.elfMachine)
        assertEquals("proot-loader32", arch.prootLoaderName)
        assertNull(arch.notShippedMessage("cloudflared"))
        assertNull(arch.notShippedMessage("NovaBase desk"))
        // Bundled judgement alone still names the truth in
        // one short sentence for callers with no download
        // road in hand.
        assertEquals(
            "Linux bootstrap for armeabi-v7a is not shipped " +
                "in this build yet.",
            arch.notShippedMessage("Linux bootstrap")
        )
    }

    @Test
    fun x8664PhonePicksNativeCpuOverArmTranslation() {
        val arch = DeviceArch.select(
            listOf("x86_64", "x86", "arm64-v8a", "armeabi-v7a")
        )
        assertEquals(DeviceArch.X86_64, arch)
        assertEquals("bootstrap-x86_64.zip", arch!!.bootstrapAsset)
        assertNull(arch.bootstrapSha256)
        assertFalse(arch.bootstrapShipped)
        // The manifest road carries no x86_64 pack, so the
        // set manifest address must not read as available.
        assertFalse(arch.bootstrapViaManifest)
        assertFalse(arch.bootstrapDownloadPublished)
        assertFalse(arch.bootstrapAvailable)
        assertFalse(arch.nativePayloadShipped)
        assertNull(arch.deskBundleAsset)
        assertNull(arch.deskBundleSha256)
        assertEquals("amd64", arch.pkgArch)
        assertEquals(62, arch.elfMachine)
        assertEquals(
            "NovaBase desk for x86_64 is not shipped in " +
                "this build yet.",
            arch.notShippedMessage("NovaBase desk")
        )
    }

    @Test
    fun outsideInstallableSetSelectsNothing() {
        assertNull(DeviceArch.select(listOf("x86")))
        assertNull(DeviceArch.select(listOf("armeabi")))
        assertNull(DeviceArch.select(emptyList()))
        assertNull(DeviceArch.bootstrapAssetFor(listOf("x86")))
        assertEquals(
            listOf("arm64-v8a", "armeabi-v7a", "x86_64"),
            DeviceArch.INSTALLABLE_ABIS
        )
    }
}
