package com.novainc.agt.features

import com.google.gson.JsonObject
import com.novainc.agt.core.AgtConfig
import com.novainc.agt.ui.IconKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The fresh node bootstrap and the exact tabs. A fresh install has
 * a new device id and no spec addressed to it, so the signed spec
 * bundled in the APK is its floor, the compiled default shell
 * carries the exact five tabs, and Templates never renders.
 * Socket free throughout: the fetch road is driven by a fake
 * transport, the bundle is read from the asset file.
 */
class FeatureBootstrapTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val exactLabels =
        listOf("Host", "Deploy", "Console", "Agent", "Extension")

    private fun bootstrapValidator(
        allowBootstrap: Boolean = true,
        device: String = "agt-freshnode"
    ): FeatureValidator = FeatureValidator(
        expectedDeviceId = device,
        appVersionCode = 58,
        iconNames = IconKind.entries.map { it.name }.toSet(),
        capabilities = CapabilitySchemas { id ->
            when (id) {
                "watch.link", "xfce.link" -> CapabilitySchema(
                    id, mapOf("agent" to ParamSchema("slug", required = true))
                )
                "exit.info" -> CapabilitySchema(id, emptyMap())
                else -> null
            }
        },
        allowBootstrapDeviceId = allowBootstrap
    )

    private fun bundledAssetText(): String {
        val candidates = listOf(
            File("src/main/assets/feature-bootstrap.json"),
            File("app/src/main/assets/feature-bootstrap.json")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("bundled bootstrap asset missing")
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun bundledSpecVerifiesAndCarriesExactTabs() {
        val spec = FeatureBootstrap.load(
            bundledAssetText(),
            AgtConfig.PHOENIX_PUBLIC_KEY,
            bootstrapValidator()
        ) ?: throw AssertionError("bundled spec did not verify")
        assertEquals(FeatureGrammar.BOOTSTRAP_DEVICE_ID, spec.deviceId)
        assertEquals(exactLabels, spec.activeShell.tabs.map { it.label })
        assertFalse(spec.activeShell.tabs.any { it.label == "Templates" })
        assertTrue(spec.activeShell.screens.containsKey("extension"))
        assertEquals(
            TabDest.Screen("extension"),
            spec.activeShell.tabs.last().dest
        )
    }

    @Test
    fun bundledSpecIsRefusedWithoutBootstrapAllowance() {
        // Network and cache validation never allow the sentinel, so
        // the bundled envelope cannot be replayed over the wire.
        assertNull(
            FeatureBootstrap.load(
                bundledAssetText(),
                AgtConfig.PHOENIX_PUBLIC_KEY,
                bootstrapValidator(allowBootstrap = false)
            )
        )
        val body = StrictJson.parseObject(bundledAssetText())
            .getAsJsonObject("body")
        val outcome = bootstrapValidator(allowBootstrap = false)
            .validate(body, FeatureValidator.Mode.NETWORK, watermark = 0)
        assertTrue(outcome is FeatureValidator.Outcome.Rejected)
    }

    @Test
    fun tamperedBundleIsRefused() {
        val text = bundledAssetText()
        val wrapper = StrictJson.parseObject(text)
        wrapper.addProperty("sha256", "0".repeat(64))
        assertNull(
            FeatureBootstrap.load(
                wrapper.toString(),
                AgtConfig.PHOENIX_PUBLIC_KEY,
                bootstrapValidator()
            )
        )
        val wrapper2 = StrictJson.parseObject(text)
        val body = wrapper2.getAsJsonObject("body")
        body.addProperty("specVersion", 99)
        assertNull(
            FeatureBootstrap.load(
                wrapper2.toString(),
                AgtConfig.PHOENIX_PUBLIC_KEY,
                bootstrapValidator()
            )
        )
    }

    @Test
    fun defaultShellTabsAreExactAndTemplatesIsGone() {
        assertEquals(exactLabels, ShellSpec.DEFAULT.tabs.map { it.label })
        assertEquals(
            listOf("home", "deployments", "console", "agent", "extension"),
            ShellSpec.DEFAULT.tabs.map { (it.dest as TabDest.Native).name }
        )
        assertNull(ShellSpec.parseDest("templates"))
        assertEquals(TabDest.Native("extension"), ShellSpec.parseDest("extension"))
        assertFalse("templates" in FeatureGrammar.NATIVE_TABS)
        assertFalse("templates" in FeatureGrammar.EMBED_TARGETS)
    }

    @Test
    fun oldShellNamingTemplatesDegradesToExactDefault() {
        val shell = """{
            "tabs":[
                {"dest":"home","label":"Host","icon":"Squares"},
                {"dest":"deployments","label":"Deploy","icon":"Squares"},
                {"dest":"console","label":"Console","icon":"Squares"},
                {"dest":"agent","label":"Agent","icon":"Squares"},
                {"dest":"templates","label":"Templates","icon":"Squares"}
            ]
        }"""
        val doc = FeatureTestSupport.envelope(
            9, "[]", specFormat = 2, extra = ",\"shell\":$shell"
        )
        val outcome = FeatureTestSupport.validator().validate(
            FeatureTestSupport.parse(doc),
            FeatureValidator.Mode.NETWORK, watermark = 0
        )
        val spec = (outcome as FeatureValidator.Outcome.Accepted).spec
        assertNull(spec.shell)
        assertEquals(exactLabels, spec.activeShell.tabs.map { it.label })
    }

    @Test
    fun freshNodeAdoptsBundleThenFirstFetchReplacesIt() {
        val device = FeatureTestSupport.DEVICE
        val cache = FeatureCache(File(tmp.root, "features"), device) { body, sig ->
            FeatureVerifier.verifyMainOnly(
                body, sig, FeatureTestSupport.mainPubB64
            )
        }
        val host = FeatureHost(cache, FeatureTestSupport.validator())
        // The bundled floor: a synthetic sentinel spec signed by the
        // test main key, adopted in memory only.
        val bundleBody = FeatureTestSupport.parse(
            FeatureTestSupport.envelope(
                26, "[]",
                deviceId = FeatureGrammar.BOOTSTRAP_DEVICE_ID,
                specFormat = 2,
                extra = ",\"shell\":{\"tabs\":[" +
                    "{\"dest\":\"home\",\"label\":\"Host\",\"icon\":\"Squares\"}," +
                    "{\"dest\":\"extension\",\"label\":\"Extension\"," +
                    "\"icon\":\"Squares\"}]}"
            )
        )
        val wrapper = JsonObject()
        wrapper.add("body", bundleBody)
        wrapper.addProperty(
            "signature",
            FeatureTestSupport.signB64(FeatureTestSupport.mainSeed, bundleBody)
        )
        wrapper.addProperty("sha256", FeatureVerifier.sha256Hex(bundleBody))
        val bundled = FeatureBootstrap.load(
            wrapper.toString(),
            FeatureTestSupport.mainPubB64,
            FeatureValidator(
                expectedDeviceId = device,
                appVersionCode = FeatureTestSupport.APP_VERSION,
                iconNames = FeatureTestSupport.ICONS,
                capabilities = FeatureTestSupport.capabilities,
                allowBootstrapDeviceId = true
            )
        )
        val started = host.loadStartup { bundled }
        assertEquals(26L, started!!.specVersion)
        // Adoption never caches and never raises the watermark, so
        // the first spec published for this device is accepted at
        // any version, even below the bundle's.
        assertEquals(0L, cache.watermark())
        assertTrue(cache.candidates().isEmpty())

        val remote = FeatureTestSupport.remote(1, "[]")
        val transport = object : FeatureTransport {
            override fun pointerVersion(hostId: String): Long = 1
            override fun fetchVersion(hostId: String, version: Long) = remote
            override fun fetchLatest(hostId: String) = remote
        }
        val fetcher = FeatureFetcher(
            hostId = device,
            transport = transport,
            cache = cache,
            validator = FeatureTestSupport.validator(),
            mainPublicKeyB64 = FeatureTestSupport.mainPubB64,
            onAccepted = { host.onNetworkAccepted(it) }
        )
        val outcome = fetcher.poll()
        assertTrue(outcome is FeatureFetcher.Outcome.Accepted)
        assertEquals(1L, host.current!!.specVersion)
        assertEquals(device, host.current!!.deviceId)
        assertEquals(1L, cache.watermark())
    }

    @Test
    fun cachedSpecWinsOverBundle() {
        val device = FeatureTestSupport.DEVICE
        val cache = FeatureCache(File(tmp.root, "features"), device) { body, sig ->
            FeatureVerifier.verifyMainOnly(
                body, sig, FeatureTestSupport.mainPubB64
            )
        }
        val body = FeatureTestSupport.parse(
            FeatureTestSupport.envelope(3, "[]")
        )
        cache.publish(
            body,
            FeatureTestSupport.signB64(FeatureTestSupport.mainSeed, body),
            FeatureVerifier.sha256Hex(body)
        )
        val host = FeatureHost(cache, FeatureTestSupport.validator())
        var bundleConsulted = false
        val started = host.loadStartup {
            bundleConsulted = true
            null
        }
        assertEquals(3L, started!!.specVersion)
        assertFalse(bundleConsulted)
    }
}
