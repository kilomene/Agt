package com.novainc.agt.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The fetcher and the two acceptance rules: network acceptance is
 * strictly monotonic against the watermark; local recovery may load
 * an older spec but never reopens the network door to it.
 */
class FeatureFetcherTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeTransport : FeatureTransport {
        var pointer: Long? = null
        var byVersion = mutableMapOf<Long, RemoteSpec>()
        var latest: RemoteSpec? = null
        var failFetch = false
        var newestVersion: Long? = null
        var recentCalls = 0

        override fun latestVersion(hostId: String): Long? =
            newestVersion

        override fun fetchRecent(
            hostId: String,
            limit: Int
        ): List<RemoteSpec> {
            recentCalls++
            return listOfNotNull(fetchLatest(hostId))
        }

        override fun pointerVersion(hostId: String): Long? = pointer

        override fun fetchVersion(hostId: String, version: Long): RemoteSpec? {
            if (failFetch) throw RuntimeException("transport down")
            return byVersion[version]
        }

        override fun fetchLatest(hostId: String): RemoteSpec? {
            if (failFetch) throw RuntimeException("transport down")
            return latest
        }
    }

    private fun newCache(dirName: String = "features"): FeatureCache =
        FeatureCache(File(tmp.root, dirName), FeatureTestSupport.DEVICE) { body, sig ->
            FeatureVerifier.verifyMainOnly(body, sig, FeatureTestSupport.mainPubB64)
        }

    private fun fetcher(
        transport: FakeTransport,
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

    @Test
    fun pointerAcceptsNewerSpec() {
        val transport = FakeTransport()
        val cache = newCache()
        val accepted = mutableListOf<ValidatedSpec>()
        val remote = FeatureTestSupport.remote(1, "[${FeatureTestSupport.feature()}]")
        transport.pointer = 1
        transport.byVersion[1] = remote
        val outcome = fetcher(transport, cache, accepted).onPointerChanged()
        assertTrue(outcome is FeatureFetcher.Outcome.Accepted)
        assertEquals(1L, cache.watermark())
        assertEquals(1, accepted.size)
        assertEquals(1L, cache.loadStartup()!!.version)
    }

    @Test
    fun stalePointerIgnored() {
        val transport = FakeTransport()
        val cache = newCache()
        val f = fetcher(transport, cache)
        transport.latest = FeatureTestSupport.remote(2)
        assertTrue(f.poll() is FeatureFetcher.Outcome.Accepted)
        transport.pointer = 1
        assertTrue(f.onPointerChanged() is FeatureFetcher.Outcome.StalePointer)
        transport.pointer = 2
        assertTrue(f.onPointerChanged() is FeatureFetcher.Outcome.StalePointer)
    }

    @Test
    fun pollUpToDate() {
        val transport = FakeTransport()
        val cache = newCache()
        val f = fetcher(transport, cache)
        transport.latest = FeatureTestSupport.remote(3)
        assertTrue(f.poll() is FeatureFetcher.Outcome.Accepted)
        assertTrue(f.poll() is FeatureFetcher.Outcome.UpToDate)
    }

    @Test
    fun pollVersionCheckSkipsBodyFetchWhenCurrent() {
        val transport = FakeTransport()
        val cache = newCache()
        val f = fetcher(transport, cache)
        transport.latest = FeatureTestSupport.remote(3)
        assertTrue(f.poll() is FeatureFetcher.Outcome.Accepted)
        val callsAfterAccept = transport.recentCalls

        // The cheap version answer says nothing newer exists:
        // the poll returns up to date with no body fetch.
        transport.newestVersion = 3
        assertTrue(f.poll() is FeatureFetcher.Outcome.UpToDate)
        assertEquals(callsAfterAccept, transport.recentCalls)

        // A newer version takes the full scan and delivers.
        transport.latest = FeatureTestSupport.remote(4)
        transport.newestVersion = 4
        assertTrue(f.poll() is FeatureFetcher.Outcome.Accepted)
        assertEquals(4L, cache.watermark())
        assertTrue(transport.recentCalls > callsAfterAccept)

        // No cheap answer falls back to the full scan.
        transport.newestVersion = null
        assertTrue(f.poll() is FeatureFetcher.Outcome.UpToDate)
    }

    @Test
    fun hashMismatchRejected() {
        val transport = FakeTransport()
        val cache = newCache()
        val good = FeatureTestSupport.remote(1)
        transport.latest = good.copy(sha256Hex = "0".repeat(64))
        val outcome = fetcher(transport, cache).poll()
        assertTrue(outcome is FeatureFetcher.Outcome.Rejected)
        assertEquals(0L, cache.watermark())
    }

    @Test
    fun agentSignedSpecRejected() {
        val transport = FakeTransport()
        val cache = newCache()
        transport.latest = FeatureTestSupport.remote(
            1, seed = FeatureTestSupport.agentSeed
        )
        val outcome = fetcher(transport, cache).poll()
        assertTrue(outcome is FeatureFetcher.Outcome.Rejected)
        assertEquals(0L, cache.watermark())
    }

    @Test
    fun wrongDeviceSpecRejected() {
        val transport = FakeTransport()
        val cache = newCache()
        transport.latest = FeatureTestSupport.remote(
            1, deviceId = "agt-other-device"
        )
        val outcome = fetcher(transport, cache).poll()
        assertTrue(outcome is FeatureFetcher.Outcome.Rejected)
    }

    @Test
    fun transportVersionDisagreementRejected() {
        val transport = FakeTransport()
        val cache = newCache()
        val remote = FeatureTestSupport.remote(4)
        transport.latest = remote.copy(version = 5)
        val outcome = fetcher(transport, cache).poll()
        assertTrue(outcome is FeatureFetcher.Outcome.Rejected)
    }

    @Test
    fun oversizeDocumentRejected() {
        val transport = FakeTransport()
        val cache = newCache()
        val bigText = "x".repeat(300_000)
        val feature = FeatureTestSupport.feature(
            nodes = """[{"type":"text","text":"$bigText"}]"""
        )
        transport.latest = FeatureTestSupport.remote(1, "[$feature]")
        val outcome = fetcher(transport, cache).poll()
        assertTrue(outcome is FeatureFetcher.Outcome.Rejected)
    }

    @Test
    fun transportFailureIsUnavailableNotCrash() {
        val transport = FakeTransport()
        transport.failFetch = true
        transport.pointer = 5
        val cache = newCache()
        val f = fetcher(transport, cache)
        assertTrue(f.poll() is FeatureFetcher.Outcome.Unavailable)
        assertTrue(f.onPointerChanged() is FeatureFetcher.Outcome.Unavailable)
    }

    @Test
    fun recoveredOlderSpecIsNotReacceptedFromNetwork() {
        // The section 7 consequence: v10 accepted, its cache file is
        // corrupted, v9 recovers locally; the network must still
        // refuse v10 (watermark holds), and the fix ships as v11.
        val transport = FakeTransport()
        val cache = newCache()
        val f = fetcher(transport, cache)
        transport.latest = FeatureTestSupport.remote(9)
        assertTrue(f.poll() is FeatureFetcher.Outcome.Accepted)
        transport.latest = FeatureTestSupport.remote(10)
        assertTrue(f.poll() is FeatureFetcher.Outcome.Accepted)
        File(tmp.root, "features/spec-10.json").writeText("corrupt")
        assertEquals(9L, cache.loadStartup()!!.version)
        assertEquals(10L, cache.watermark())
        transport.pointer = 10
        transport.byVersion[10] = FeatureTestSupport.remote(10)
        assertTrue(f.onPointerChanged() is FeatureFetcher.Outcome.StalePointer)
        transport.latest = FeatureTestSupport.remote(11)
        assertTrue(f.poll() is FeatureFetcher.Outcome.Accepted)
        assertEquals(11L, cache.watermark())
    }

    @Test
    fun duplicateKeysInBodyRejected() {
        val transport = FakeTransport()
        val cache = newCache()
        val body = """{"specFormat":1,"specFormat":1,"specVersion":1,""" +
            """"deviceId":"agt-test-device","minCoreVersion":1,"disabled":[],"features":[]}"""
        val parsedLenient = com.google.gson.JsonParser.parseString(body).asJsonObject
        transport.latest = RemoteSpec(
            version = 1,
            bodyJson = body,
            signatureB64 = FeatureTestSupport.signB64(
                FeatureTestSupport.mainSeed, parsedLenient
            ),
            sha256Hex = FeatureVerifier.sha256Hex(parsedLenient)
        )
        val outcome = fetcher(transport, cache).poll()
        assertTrue(outcome is FeatureFetcher.Outcome.Rejected)
    }
}
