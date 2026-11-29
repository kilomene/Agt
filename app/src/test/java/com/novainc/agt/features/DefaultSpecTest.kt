package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The built-in default spec (GRAMMAR-GEN4.md section 1): the
 * asset the app ships and loads when no valid published spec
 * exists. It must validate through the same validator as a
 * published document with zero degradations: no rejected
 * features, no dropped screens, no notes. The icon set below is
 * the full compiled IconKind set from ui/Icons.kt, mirrored here
 * because the JVM harness does not compile the UI layer; the
 * publisher's generated tables carry the same set for the
 * Python mirror.
 */
class DefaultSpecTest {

    private val iconNames = setOf(
        "Bolt", "Cloud", "Database", "Shield", "Pulse", "Battery",
        "Storage", "Memory", "Clock", "Console", "Bell", "Flame",
        "Home", "Layers", "Squares", "Lock", "Refresh", "Grid",
        "Plus", "Download", "Cpu", "Thermometer", "Signal", "Send",
        "Chat", "Robot", "Globe", "Gamepad", "Coin", "Gauge",
        "Search", "Key", "Gear", "ChevronLeft", "ChevronRight",
        "ChevronUp", "ChevronDown", "Check", "Upload", "Branch",
        "Play", "Server", "Square", "Close", "Menu"
    )

    private val capabilities = CapabilitySchemas { id ->
        when (id) {
            "watch.link" -> CapabilitySchema(
                "watch.link",
                mapOf("agent" to ParamSchema(kind = "slug", required = true))
            )
            "xfce.link" -> CapabilitySchema(
                "xfce.link",
                mapOf("agent" to ParamSchema(kind = "slug", required = true))
            )
            "exit.info" -> CapabilitySchema(
                "exit.info",
                mapOf("field" to ParamSchema(kind = "text", required = false))
            )
            else -> null
        }
    }

    private fun assetFile(): File {
        val prop = System.getProperty("agt.defaultSpec")
        if (prop != null && File(prop).isFile) return File(prop)
        return File("src/main/assets/default-spec.json")
    }

    @Test
    fun builtinDefaultSpecValidatesWithZeroDegradations() {
        val file = assetFile()
        assertTrue("default spec asset missing at ${file.path}", file.isFile)
        val body = StrictJson.parseObject(file.readText())
        val validator = FeatureValidator(
            expectedDeviceId = "agt-3f177cf6",
            appVersionCode = 34,
            iconNames = iconNames,
            capabilities = capabilities,
            deploymentExists = { true },
            addonExists = { true }
        )
        val outcome = validator.validate(
            body, FeatureValidator.Mode.RECOVERY, watermark = 0
        )
        val spec = (outcome as FeatureValidator.Outcome.Accepted).spec
        assertEquals(5, spec.specFormat)
        assertTrue(
            "rejected features: ${spec.rejectedFeatures}",
            spec.rejectedFeatures.isEmpty()
        )
        assertTrue(
            "node notes: ${spec.nodeNotes}",
            spec.nodeNotes.isEmpty()
        )
        val shell = spec.shell ?: error("default spec has no shell")
        assertEquals(
            setOf(
                "host", "deployments", "deployment-detail",
                "deployment-new", "templates", "template-detail",
                "console", "agent", "settings"
            ),
            shell.screens.keys
        )
        assertEquals(
            listOf("host", "deployments", "console", "agent"),
            shell.tabs.map {
                (it.dest as TabDest.Screen).id
            }
        )
        val drawer = shell.drawer ?: error("default spec has no drawer")
        assertEquals(1, drawer.items.size)
        assertEquals("Templates", drawer.items[0].label)
        assertNull(drawer.header)
        assertTrue(drawer.footer.isEmpty())
        val deployMenu = spec.gen2?.deployMenu
            ?: error("default spec lost the deploy menu")
        assertEquals(
            listOf("open", "delete", "moveUp", "moveDown"),
            deployMenu.items
        )
        assertTrue(deployMenu.dragReorder)
    }
}
