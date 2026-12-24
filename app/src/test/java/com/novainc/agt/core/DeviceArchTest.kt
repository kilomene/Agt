package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CPU selection for the universal APK, off device: the phone
 * ABI list in its own preference order decides, arm64 keeps
 * its exact bootstrap asset and pin, and the core shell CPUs
 * report not shipped in plain words instead of guessing.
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
        assertEquals("arm64", arch.pkgArch)
        assertNull(arch.notShippedMessage("Linux bootstrap"))
    }

    @Test
    fun armv7OnlyPhonePicksArmv7CoreShell() {
        val arch = DeviceArch.select(listOf("armeabi-v7a", "armeabi"))
        assertEquals(DeviceArch.ARMV7, arch)
        assertEquals("bootstrap-armv7.zip", arch!!.bootstrapAsset)
        assertNull(arch.bootstrapSha256)
        assertFalse(arch.bootstrapShipped)
        assertFalse(arch.nativePayloadShipped)
        assertEquals("armhf", arch.pkgArch)
        assertEquals(40, arch.elfMachine)
        assertEquals("proot-loader32", arch.prootLoaderName)
        val message = arch.notShippedMessage("Linux bootstrap")!!
        assertTrue(message.contains("armeabi-v7a"))
        assertTrue(message.contains("not shipped in this build yet"))
        assertTrue(message.contains("fleet pairing"))
    }

    @Test
    fun x8664PhonePicksNativeCpuOverArmTranslation() {
        val arch = DeviceArch.select(
            listOf("x86_64", "x86", "arm64-v8a", "armeabi-v7a")
        )
        assertEquals(DeviceArch.X86_64, arch)
        assertEquals("bootstrap-x86_64.zip", arch!!.bootstrapAsset)
        assertNull(arch.bootstrapSha256)
        assertEquals("amd64", arch.pkgArch)
        assertEquals(62, arch.elfMachine)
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
