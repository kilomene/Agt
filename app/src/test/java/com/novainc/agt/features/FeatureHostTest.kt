package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The host state holder: startup recovery through the cache ladder,
 * and adoption of network-accepted specs.
 */
class FeatureHostTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newHost(): Pair<FeatureHost, FeatureCache> {
        val cache = FeatureCache(
            File(tmp.root, "features"), FeatureTestSupport.DEVICE
        ) { body, sig ->
            FeatureVerifier.verifyMainOnly(body, sig, FeatureTestSupport.mainPubB64)
        }
        return FeatureHost(cache, FeatureTestSupport.validator()) to cache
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
    fun emptyCacheMeansEmptyFeatureSet() {
        val (host, _) = newHost()
        assertNull(host.loadStartup())
        assertNull(host.current)
    }

    @Test
    fun startupLoadsCachedSpec() {
        val (host, cache) = newHost()
        publish(cache, 2, "[${FeatureTestSupport.feature()}]")
        val spec = host.loadStartup()
        assertEquals(2L, spec!!.specVersion)
        assertEquals(1, spec.visibleFeatures.size)
        assertEquals(2L, host.current!!.specVersion)
    }

    @Test
    fun startupRecoversOlderWhenCurrentCorrupt() {
        val (host, cache) = newHost()
        publish(cache, 1)
        publish(cache, 2)
        File(tmp.root, "features/spec-2.json").writeText("junk")
        val spec = host.loadStartup()
        assertEquals(1L, spec!!.specVersion)
        assertEquals(2L, host.watermark())
    }

    @Test
    fun networkAcceptedSpecBecomesCurrent() {
        val (host, _) = newHost()
        val outcome = FeatureTestSupport.validator().validate(
            FeatureTestSupport.parse(
                FeatureTestSupport.envelope(5, "[${FeatureTestSupport.feature()}]")
            ),
            FeatureValidator.Mode.NETWORK,
            watermark = 0
        )
        val spec = (outcome as FeatureValidator.Outcome.Accepted).spec
        host.onNetworkAccepted(spec)
        assertEquals(5L, host.current!!.specVersion)
    }
}
