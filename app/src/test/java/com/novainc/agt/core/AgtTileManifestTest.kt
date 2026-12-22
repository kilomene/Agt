package com.novainc.agt.core

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Manifest contract for the Control Center tile. A typo here
 * makes the tile silently absent from the edit panel, so the
 * declaration is asserted from the manifest file itself.
 */
class AgtTileManifestTest {

    private fun manifest(): String {
        val candidates = listOf(
            File("app/src/main/AndroidManifest.xml"),
            File("src/main/AndroidManifest.xml"),
            File("../app/src/main/AndroidManifest.xml")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("AndroidManifest.xml not found from ${File(".").absolutePath}")
        return file.readText()
    }

    @Test
    fun tileServiceDeclared() {
        val s = manifest()
        assertTrue(s.contains(".core.AgtTileService"))
        assertTrue(s.contains("android.permission.BIND_QUICK_SETTINGS_TILE"))
        assertTrue(s.contains("android.service.quicksettings.action.QS_TILE\""))
        assertTrue(s.contains("@drawable/ic_tile_agt"))
        assertTrue(s.contains("@string/tile_label"))
    }

    @Test
    fun confirmActivityDeclaredForHold() {
        val s = manifest()
        assertTrue(s.contains(".ui.AgtTileConfirmActivity"))
        assertTrue(s.contains("android.service.quicksettings.action.QS_TILE_PREFERENCES"))
    }
}
