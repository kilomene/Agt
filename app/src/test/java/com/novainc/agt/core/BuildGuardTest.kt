package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Two builds, never mixed: the owner build warns on a non
 * arm64 phone and on a non Redmi model, the universal
 * build warns on the owner Redmi 10C and names the right
 * file. Neither warns at home.
 */
class BuildGuardTest {

    private fun detected(
        model: String,
        abis: List<String>
    ) = DeviceProfile.detect(
        model = model,
        androidRelease = "13",
        sdkInt = 33,
        supportedAbis = abis,
        totalRamBytes = 3_700_000_000L,
        freeStorageBytes = 5_000_000_000L
    )

    @Test
    fun redmiModelWordsAreRecognised() {
        assertTrue(BuildGuard.isRedmi10C("220333QAG"))
        assertTrue(BuildGuard.isRedmi10C("Xiaomi 220333QAG"))
        assertTrue(BuildGuard.isRedmi10C("Redmi 10C"))
        assertTrue(BuildGuard.isRedmi10C("redmi 10c"))
        assertEquals(false, BuildGuard.isRedmi10C("Pixel 7"))
        assertEquals(false, BuildGuard.isRedmi10C("Redmi Note 12"))
    }

    @Test
    fun ownerBuildIsSilentAtHomeAndWarnsElsewhere() {
        val home = detected(
            "220333QAG", listOf("arm64-v8a", "armeabi-v7a")
        )
        assertNull(
            BuildGuard.warning(
                BuildGuard.FLAVOR_REDMI10C, home, "1.7.40"
            )
        )

        val armv7 = detected("itel A60", listOf("armeabi-v7a"))
        val cpuWarning = BuildGuard.warning(
            BuildGuard.FLAVOR_REDMI10C, armv7, "1.7.40"
        )!!
        assertTrue(cpuWarning.contains("owner build"))
        assertTrue(cpuWarning.contains("AGT_Universal_1.7.40.apk"))

        val otherArm64 = detected("Pixel 7", listOf("arm64-v8a"))
        val modelWarning = BuildGuard.warning(
            BuildGuard.FLAVOR_REDMI10C, otherArm64, "1.7.40"
        )!!
        assertTrue(modelWarning.contains("Pixel 7"))
        assertTrue(modelWarning.contains("Universal build"))
    }

    @Test
    fun universalBuildWarnsOnOwnerRedmiOnly() {
        val redmi = detected(
            "Redmi 10C", listOf("arm64-v8a", "armeabi-v7a")
        )
        val warning = BuildGuard.warning(
            BuildGuard.FLAVOR_UNIVERSAL, redmi, "1.7.40"
        )!!
        assertTrue(warning.contains("Universal build"))
        assertTrue(warning.contains("owner Redmi 10C"))
        assertTrue(warning.contains("deliberate stops stay"))

        val other = detected("itel A60", listOf("armeabi-v7a"))
        assertNull(
            BuildGuard.warning(
                BuildGuard.FLAVOR_UNIVERSAL, other, "1.7.40"
            )
        )
        val emulator = detected("sdk_gphone64", listOf("x86_64"))
        assertNull(
            BuildGuard.warning(
                BuildGuard.FLAVOR_UNIVERSAL, emulator, "1.7.40"
            )
        )
    }

    @Test
    fun artifactNamesAreClearAndCarryNoHyphen() {
        assertEquals(
            "AGT_Redmi10C_1.7.40.apk",
            BuildGuard.artifactFileName(
                BuildGuard.FLAVOR_REDMI10C, "1.7.40"
            )
        )
        assertEquals(
            "AGT_Universal_1.7.40.apk",
            BuildGuard.artifactFileName(
                BuildGuard.FLAVOR_UNIVERSAL, "1.7.40"
            )
        )
        assertEquals(
            "Redmi 10C owner build",
            BuildGuard.flavorTitle(BuildGuard.FLAVOR_REDMI10C)
        )
        assertEquals(
            "Universal build",
            BuildGuard.flavorTitle(BuildGuard.FLAVOR_UNIVERSAL)
        )
    }
}
