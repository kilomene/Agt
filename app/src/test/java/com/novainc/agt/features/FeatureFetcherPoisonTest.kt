package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * P1.6: specification feed poisoning. The poll path scans the
 * newest records instead of trusting the single head record, so
 * one invalid high-version record cannot wedge the feed, hide
 * the latest valid spec below it, or advance the watermark.
 */
class FeatureFetcherPoisonTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class RecentTransport : FeatureTransport {
        var recent: List<RemoteSpec> = emptyList()

        override fun pointerVersion(hostId: String): Long? = null

        override fun fetchVersion(hostId: String, version: Long): RemoteSpec? =
            recent.firstOrNull { it.version == version }

        override fun fetchLatest(hostId: String): RemoteSpec? = recent.firstOrNull()

        override fun fetchRecent(hostId: String, limit: Int): List<RemoteSpec> =
            recent.take(limit)
    }

    private fun newCache(): FeatureCache =
        FeatureCache(File(tmp.root, "features"), FeatureTestSupport.DEVICE) { body, sig ->
            FeatureVerifier.verifyMainOnly(body, sig, FeatureTestSupport.mainPubB64)
        }

    private fun fetcher(
        transport: RecentTransport,
        cache: FeatureCache,
        accepted: MutableList<ValidatedSpec>? = null
    ): FeatureFetcher = FeatureFetcher(
        hostId = "host-uuid",
        transport = transport,
        cache = cache,
        validator = FeatureTestSupport.validator(),
        mainPublicKeyB64 = FeatureTestSupport.mainPubB64,
        onAccepted = { spec -> accepted?.add(spec) }
    )

    /** A well-formed signed record whose hash does not match. */
    private fun poisoned(version: Long): RemoteSpec =
        FeatureTestSupport.remote(version).copy(sha256Hex = "0".repeat(64))

    @Test
    fun poisonedHeadPlusValidBelowIsAccepted() {
        val transport = RecentTransport()
        val cache = newCache()
        val accepted = mutableListOf<ValidatedSpec>()
        transport.recent = listOf(poisoned(5), FeatureTestSupport.remote(3))
        val outcome = fetcher(transport, cache, accepted).poll()
        val acc = outcome as FeatureFetcher.Outcome.Accepted
        assertEquals(3L, acc.spec.specVersion)
        assertEquals(3L, cache.watermark())
        assertEquals(1, accepted.size)
    }

    @Test
    fun poisonOnlyLeavesSpecUntouchedAndWatermarkUnchanged() {
        val transport = RecentTransport()
        val cache = newCache()
        val accepted = mutableListOf<ValidatedSpec>()
        transport.recent = listOf(poisoned(5))
        val f = fetcher(transport, cache, accepted)
        assertTrue(f.poll() is FeatureFetcher.Outcome.Rejected)
        assertEquals(0L, cache.watermark())
        assertNull(cache.loadStartup())
        assertTrue(accepted.isEmpty())
        // A second poll reports the same rejection from memory and
        // still changes nothing.
        assertTrue(f.poll() is FeatureFetcher.Outcome.Rejected)
        assertEquals(0L, cache.watermark())
        assertTrue(accepted.isEmpty())
    }

    @Test
    fun validHigherVersionAfterPoisonIsAccepted() {
        val transport = RecentTransport()
        val cache = newCache()
        val f = fetcher(transport, cache)
        transport.recent = listOf(poisoned(5), FeatureTestSupport.remote(3))
        assertTrue(f.poll() is FeatureFetcher.Outcome.Accepted)
        assertEquals(3L, cache.watermark())
        transport.recent = listOf(
            FeatureTestSupport.remote(7), poisoned(5), FeatureTestSupport.remote(3)
        )
        val outcome = f.poll()
        val acc = outcome as FeatureFetcher.Outcome.Accepted
        assertEquals(7L, acc.spec.specVersion)
        assertEquals(7L, cache.watermark())
    }

    @Test
    fun fixedRecordAtSameVersionIsRetried() {
        // The rejected memory is keyed by (version, sha256): the
        // same version republished with corrected content has a
        // different hash and is attempted, not skipped forever.
        val transport = RecentTransport()
        val cache = newCache()
        val f = fetcher(transport, cache)
        transport.recent = listOf(poisoned(5))
        assertTrue(f.poll() is FeatureFetcher.Outcome.Rejected)
        transport.recent = listOf(FeatureTestSupport.remote(5))
        val outcome = f.poll()
        assertTrue(outcome is FeatureFetcher.Outcome.Accepted)
        assertEquals(5L, cache.watermark())
    }

    @Test
    fun scanSkipsVersionsAtOrBelowWatermark() {
        val transport = RecentTransport()
        val cache = newCache()
        val f = fetcher(transport, cache)
        transport.recent = listOf(FeatureTestSupport.remote(4))
        assertTrue(f.poll() is FeatureFetcher.Outcome.Accepted)
        // Everything in the window is now at or below the watermark.
        transport.recent = listOf(
            FeatureTestSupport.remote(4), FeatureTestSupport.remote(2)
        )
        assertTrue(f.poll() is FeatureFetcher.Outcome.UpToDate)
        assertEquals(4L, cache.watermark())
    }
}
