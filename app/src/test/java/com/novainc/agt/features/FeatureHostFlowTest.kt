package com.novainc.agt.features

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Pass B observable spec state (P2.6): the host exposes the active
 * spec as a StateFlow, so UI collects state changes instead of
 * polling on a one-second timer.
 */
class FeatureHostFlowTest {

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

    private fun acceptedSpec(version: Long): ValidatedSpec {
        val outcome = FeatureTestSupport.validator().validate(
            FeatureTestSupport.parse(
                FeatureTestSupport.envelope(
                    version, "[${FeatureTestSupport.feature()}]"
                )
            ),
            FeatureValidator.Mode.NETWORK, watermark = 0
        )
        return (outcome as FeatureValidator.Outcome.Accepted).spec
    }

    @Test
    fun flowStartsEmptyAndFollowsCurrent() {
        val (host, _) = newHost()
        assertNull(host.currentFlow.value)
        assertNull(host.current)
        host.onNetworkAccepted(acceptedSpec(5))
        assertEquals(5L, host.currentFlow.value!!.specVersion)
        assertEquals(5L, host.current!!.specVersion)
    }

    @Test
    fun collectorObservesNewSpecWithoutPolling() = runBlocking {
        val (host, _) = newHost()
        val seen = mutableListOf<Long?>()
        val job = launch {
            host.currentFlow.collect { seen.add(it?.specVersion) }
        }
        // Give the collector a moment to subscribe, then accept.
        withTimeout(5000) {
            while (seen.isEmpty()) kotlinx.coroutines.delay(10)
        }
        host.onNetworkAccepted(acceptedSpec(7))
        val latest = withTimeout(5000) {
            host.currentFlow.first { it?.specVersion == 7L }
        }
        assertEquals(7L, latest!!.specVersion)
        job.cancel()
    }

    @Test
    fun startupLoadPublishesThroughTheFlow() {
        val (host, cache) = newHost()
        val body = FeatureTestSupport.parse(
            FeatureTestSupport.envelope(3, "[${FeatureTestSupport.feature()}]")
        )
        cache.publish(
            body,
            FeatureTestSupport.signB64(FeatureTestSupport.mainSeed, body),
            FeatureVerifier.sha256Hex(body)
        )
        host.loadStartup()
        assertEquals(3L, host.currentFlow.value!!.specVersion)
    }
}
