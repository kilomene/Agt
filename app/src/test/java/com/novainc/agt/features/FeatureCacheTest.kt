package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The versioned cache: staged atomic publication, the startup
 * recovery ladder, watermark persistence and reconstruction, and the
 * rule that recovery may load an older spec without lowering the
 * watermark.
 */
class FeatureCacheTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newCache(): FeatureCache {
        val dir = File(tmp.root, "features")
        return FeatureCache(dir, FeatureTestSupport.DEVICE) { body, sig ->
            FeatureVerifier.verifyMainOnly(body, sig, FeatureTestSupport.mainPubB64)
        }
    }

    private fun publish(cache: FeatureCache, version: Long, features: String = "[]") {
        val body = FeatureTestSupport.parse(
            FeatureTestSupport.envelope(version, features)
        )
        cache.publish(
            body,
            FeatureTestSupport.signB64(FeatureTestSupport.mainSeed, body),
            FeatureVerifier.sha256Hex(body)
        )
    }

    @Test
    fun publishAndLoadRoundtrip() {
        val cache = newCache()
        publish(cache, 1, "[${FeatureTestSupport.feature()}]")
        assertEquals(1L, cache.currentVersion())
        assertEquals(1L, cache.watermark())
        val loaded = cache.loadStartup()
        assertEquals(1L, loaded!!.version)
    }

    @Test
    fun newestVersionWinsAtStartup() {
        val cache = newCache()
        publish(cache, 1)
        publish(cache, 2)
        assertEquals(2L, cache.loadStartup()!!.version)
        assertEquals(2L, cache.watermark())
    }

    @Test
    fun corruptCurrentFallsBackToOlder() {
        val cache = newCache()
        publish(cache, 1)
        publish(cache, 2)
        File(tmp.root, "features/spec-2.json").writeText("garbage{{{")
        assertEquals(1L, cache.loadStartup()!!.version)
    }

    @Test
    fun tamperedSpecFailsReverification() {
        val cache = newCache()
        publish(cache, 1)
        publish(cache, 2)
        // Rewrite v2 with a different title but the old signature.
        val dir = File(tmp.root, "features")
        val wrapper = StrictJson.parseObject(File(dir, "spec-2.json").readText())
        val body = wrapper.getAsJsonObject("body")
        body.getAsJsonArray("features").add(
            FeatureTestSupport.parse(FeatureTestSupport.feature(title = "Forged"))
        )
        File(dir, "spec-2.json").writeText(
            com.novainc.agt.agent.JobEngine.canonicalJson(wrapper)
        )
        assertEquals(1L, cache.loadStartup()!!.version)
    }

    @Test
    fun corruptPointerFallsToScan() {
        val cache = newCache()
        publish(cache, 1)
        publish(cache, 2)
        File(tmp.root, "features/current.txt").writeText("not-a-number")
        assertEquals(2L, cache.loadStartup()!!.version)
    }

    @Test
    fun lostMetaReconstructsWatermark() {
        val cache = newCache()
        publish(cache, 1)
        publish(cache, 2)
        File(tmp.root, "features/meta.json").delete()
        assertEquals(2L, cache.watermark())
    }

    @Test
    fun recoveryLoadsOlderWithoutLoweringWatermark() {
        val cache = newCache()
        publish(cache, 9)
        publish(cache, 10)
        File(tmp.root, "features/spec-10.json").writeText("corrupt")
        val loaded = cache.loadStartup()
        assertEquals(9L, loaded!!.version)
        assertEquals(10L, cache.watermark())
    }

    @Test
    fun tmpFilesAreIgnoredAndCleaned() {
        val cache = newCache()
        publish(cache, 1)
        val dir = File(tmp.root, "features")
        File(dir, "spec-99.json.tmp").writeText("staged junk")
        assertEquals(1L, cache.loadStartup()!!.version)
        assertFalse(File(dir, "spec-99.json.tmp").exists())
    }

    @Test
    fun pruningKeepsTwoVersions() {
        val cache = newCache()
        publish(cache, 1)
        publish(cache, 2)
        publish(cache, 3)
        val dir = File(tmp.root, "features")
        assertFalse(File(dir, "spec-1.json").exists())
        assertTrue(File(dir, "spec-2.json").isFile)
        assertTrue(File(dir, "spec-3.json").isFile)
    }

    @Test
    fun foreignDeviceSpecNeverLoads() {
        val cache = newCache()
        val body = FeatureTestSupport.parse(
            FeatureTestSupport.envelope(1, "[]", deviceId = "agt-other-device")
        )
        cache.publish(
            body,
            FeatureTestSupport.signB64(FeatureTestSupport.mainSeed, body),
            FeatureVerifier.sha256Hex(body)
        )
        assertNull(cache.loadStartup())
    }

    @Test
    fun agentSignedSpecNeverLoads() {
        val cache = newCache()
        val body = FeatureTestSupport.parse(FeatureTestSupport.envelope(1, "[]"))
        cache.publish(
            body,
            FeatureTestSupport.signB64(FeatureTestSupport.agentSeed, body),
            FeatureVerifier.sha256Hex(body)
        )
        assertNull(cache.loadStartup())
    }

    @Test
    fun emptyCacheLoadsNothing() {
        val cache = newCache()
        assertNull(cache.loadStartup())
        assertEquals(0L, cache.watermark())
        assertNull(cache.currentVersion())
    }
}
