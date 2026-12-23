package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Pass B watermark hardening (P2.7): persisted meta can never
 * lower the effective watermark below the highest verified cached
 * spec, and no invalid file can raise it.
 */
class FeatureCacheWatermarkTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newCache(): FeatureCache {
        val dir = File(tmp.root, "features")
        return FeatureCache(dir, FeatureTestSupport.DEVICE) { body, sig ->
            FeatureVerifier.verifyMainOnly(body, sig, FeatureTestSupport.mainPubB64)
        }
    }

    private fun publish(cache: FeatureCache, version: Long) {
        val body = FeatureTestSupport.parse(
            FeatureTestSupport.envelope(version, "[]")
        )
        cache.publish(
            body,
            FeatureTestSupport.signB64(FeatureTestSupport.mainSeed, body),
            FeatureVerifier.sha256Hex(body)
        )
    }

    private fun dir(): File = File(tmp.root, "features")

    @Test
    fun staleValidMetaCannotLowerTheWatermark() {
        val cache = newCache()
        publish(cache, 9)
        publish(cache, 10)
        // A valid but older meta, as a crash between the spec
        // rename and the meta rename would leave behind.
        File(dir(), "meta.json").writeText("""{"watermark":9}""")
        assertEquals(10L, cache.watermark())
    }

    @Test
    fun crashMidUpdateKeepsTheHigherWatermark() {
        val cache = newCache()
        publish(cache, 9)
        // Simulate publish(10) interrupted after the spec and
        // pointer renames but before the meta rename: write the
        // v10 spec and pointer exactly as publish would, and
        // leave meta at 9.
        val body = FeatureTestSupport.parse(
            FeatureTestSupport.envelope(10, "[]")
        )
        // Use a scratch cache in a second directory to produce the
        // exact v10 file bytes, then transplant them.
        val scratch = FeatureCache(
            File(tmp.root, "scratch"), FeatureTestSupport.DEVICE
        ) { b, sig ->
            FeatureVerifier.verifyMainOnly(b, sig, FeatureTestSupport.mainPubB64)
        }
        scratch.publish(
            body,
            FeatureTestSupport.signB64(FeatureTestSupport.mainSeed, body),
            FeatureVerifier.sha256Hex(body)
        )
        File(tmp.root, "scratch/spec-10.json")
            .copyTo(File(dir(), "spec-10.json"), overwrite = true)
        File(dir(), "current.txt").writeText("10")
        // Meta still says 9, but the verified v10 spec on disk is
        // the floor: the effective watermark is 10.
        assertEquals(10L, cache.watermark())
    }

    @Test
    fun corruptMetaFallsBackToTheHighestVerifiedSpec() {
        val cache = newCache()
        publish(cache, 3)
        publish(cache, 4)
        File(dir(), "meta.json").writeText("not json at all")
        assertEquals(4L, cache.watermark())
    }

    @Test
    fun corruptNewestSpecDoesNotRaiseTheWatermark() {
        val cache = newCache()
        publish(cache, 3)
        // A corrupt high-version file on disk: it never verifies,
        // so it must not advance the watermark past 3.
        File(dir(), "spec-99.json").writeText("garbage{{{")
        assertEquals(3L, cache.watermark())
    }

    @Test
    fun invalidNewerSpecFileDoesNotAdvanceTheWatermark() {
        val cache = newCache()
        publish(cache, 3)
        // A structurally valid v99 signed by an agent key: the
        // cache's re-verification rejects it, so the watermark
        // stays at the highest spec signed by the main key.
        val body = FeatureTestSupport.parse(
            FeatureTestSupport.envelope(99, "[]")
        )
        val wrapper = com.google.gson.JsonObject()
        wrapper.add("body", body)
        wrapper.addProperty(
            "signature",
            FeatureTestSupport.signB64(FeatureTestSupport.agentSeed, body)
        )
        wrapper.addProperty("sha256", FeatureVerifier.sha256Hex(body))
        File(dir(), "spec-99.json").writeText(
            com.novainc.agt.agent.JobEngine.canonicalJson(wrapper)
        )
        assertEquals(3L, cache.watermark())
    }

    @Test
    fun publishNeverLowersTheWatermark() {
        val cache = newCache()
        publish(cache, 10)
        // Meta claims a far higher watermark (for example written
        // by a newer build); republishing an older spec must not
        // drag the persisted watermark down.
        File(dir(), "meta.json").writeText("""{"watermark":42}""")
        publish(cache, 9)
        val meta = StrictJson.parseObject(File(dir(), "meta.json").readText())
        assertEquals(42L, meta.get("watermark").asLong)
        assertEquals(42L, cache.watermark())
    }

    @Test
    fun watermarkVerdictCacheSkipsRepeatProofButNotChangedBytes() {
        var verifyCalls = 0
        val cache = FeatureCache(dir(), FeatureTestSupport.DEVICE) { body, sig ->
            verifyCalls += 1
            FeatureVerifier.verifyMainOnly(
                body, sig, FeatureTestSupport.mainPubB64
            )
        }
        publish(cache, 7)
        File(dir(), "meta.json").writeText("not json at all")
        assertEquals(7L, cache.watermark())
        val afterFirst = verifyCalls
        assertTrue(afterFirst > 0)
        assertEquals(7L, cache.watermark())
        assertEquals(afterFirst, verifyCalls)
        // Changed bytes earn the full proof again and fail it.
        File(dir(), "spec-7.json").writeText("garbage{{{")
        assertEquals(0L, cache.watermark())
    }
}
