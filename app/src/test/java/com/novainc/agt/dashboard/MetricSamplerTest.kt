package com.novainc.agt.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The metric sampler as pure logic: counter pairs become
 * rates, the first sample computes nothing, a counter that
 * goes backwards computes nothing, and the series stay
 * inside their bound.
 */
class MetricSamplerTest {

    @Test
    fun firstSampleComputesNothing() {
        val sampler = MetricSampler()
        val snap = sampler.add(
            atMs = 10_000L, cpuBusy = 500L, cpuTotal = 1000L,
            rxBytes = 10_000L, txBytes = 5_000L
        )
        assertNull(snap.cpuPercent)
        assertNull(snap.downBps)
        assertNull(snap.upBps)
        assertTrue(snap.cpuSeries.isEmpty())
        assertTrue(snap.downSeries.isEmpty())
        assertTrue(snap.upSeries.isEmpty())
    }

    @Test
    fun secondSampleComputesRatesOverTheInterval() {
        val sampler = MetricSampler()
        sampler.add(
            atMs = 10_000L, cpuBusy = 500L, cpuTotal = 1000L,
            rxBytes = 10_000L, txBytes = 5_000L
        )
        val snap = sampler.add(
            atMs = 12_000L, cpuBusy = 600L, cpuTotal = 1200L,
            rxBytes = 24_000L, txBytes = 9_000L
        )
        // 100 busy of 200 total jiffies over the interval.
        assertEquals(50.0, snap.cpuPercent!!, 0.001)
        // 14,000 bytes down and 4,000 up over 2 seconds.
        assertEquals(7_000L, snap.downBps)
        assertEquals(2_000L, snap.upBps)
        assertEquals(listOf(50.0), snap.cpuSeries)
        assertEquals(listOf(7_000.0), snap.downSeries)
        assertEquals(listOf(2_000.0), snap.upSeries)
    }

    @Test
    fun counterGoingBackwardsComputesNothingNew() {
        val sampler = MetricSampler()
        sampler.add(
            atMs = 10_000L, cpuBusy = 500L, cpuTotal = 1000L,
            rxBytes = 10_000L, txBytes = 5_000L
        )
        sampler.add(
            atMs = 12_000L, cpuBusy = 600L, cpuTotal = 1200L,
            rxBytes = 24_000L, txBytes = 9_000L
        )
        // A reboot between samples: every counter restarts.
        val snap = sampler.add(
            atMs = 14_000L, cpuBusy = 10L, cpuTotal = 20L,
            rxBytes = 100L, txBytes = 50L
        )
        // The last honest rates stand; nothing new is added.
        assertEquals(50.0, snap.cpuPercent!!, 0.001)
        assertEquals(7_000L, snap.downBps)
        assertEquals(1, snap.cpuSeries.size)
        assertEquals(1, snap.downSeries.size)
    }

    @Test
    fun zeroTimeDeltaComputesNothing() {
        val sampler = MetricSampler()
        sampler.add(
            atMs = 10_000L, cpuBusy = 500L, cpuTotal = 1000L,
            rxBytes = 10_000L, txBytes = 5_000L
        )
        val snap = sampler.add(
            atMs = 10_000L, cpuBusy = 900L, cpuTotal = 2000L,
            rxBytes = 99_000L, txBytes = 99_000L
        )
        assertNull(snap.cpuPercent)
        assertNull(snap.downBps)
        assertTrue(snap.cpuSeries.isEmpty())
    }

    @Test
    fun seriesStayInsideTheirBound() {
        val sampler = MetricSampler(capacity = 3)
        var at = 0L
        var busy = 0L
        var total = 0L
        var rx = 0L
        var tx = 0L
        repeat(8) {
            at += 1000L
            busy += 10L
            total += 100L
            rx += 1000L
            tx += 500L
            sampler.add(at, busy, total, rx, tx)
        }
        val snap = sampler.snapshot()
        assertEquals(3, snap.cpuSeries.size)
        assertEquals(3, snap.downSeries.size)
        assertEquals(3, snap.upSeries.size)
        // Every computed point here is the same honest rate.
        assertTrue(snap.cpuSeries.all { it == 10.0 })
        assertTrue(snap.downSeries.all { it == 1000.0 })
    }

    @Test
    fun memoryPointsAreBoundedAndRefuseNonsense() {
        val sampler = MetricSampler(capacity = 3)
        sampler.addMemoryPoint(50.0)
        sampler.addMemoryPoint(-1.0)
        sampler.addMemoryPoint(101.0)
        sampler.addMemoryPoint(60.0)
        sampler.addMemoryPoint(70.0)
        sampler.addMemoryPoint(80.0)
        val snap = sampler.snapshot()
        // The two nonsense points were refused and the ring
        // kept only the newest three honest ones.
        assertEquals(listOf(60.0, 70.0, 80.0), snap.memorySeries)
    }

    @Test
    fun cpuOnlySamplesProduceARateWithoutNetwork() {
        val sampler = MetricSampler()
        sampler.addCpu(atMs = 10_000L, cpuBusy = 500L, cpuTotal = 1000L)
        val snap = sampler.addCpu(
            atMs = 12_000L, cpuBusy = 600L, cpuTotal = 1200L
        )
        assertEquals(50.0, snap.cpuPercent!!, 0.001)
        assertEquals(listOf(50.0), snap.cpuSeries)
        assertNull(snap.downBps)
        assertTrue(snap.downSeries.isEmpty())
    }

    @Test
    fun networkOnlySamplesProduceRatesWithoutCpu() {
        val sampler = MetricSampler()
        sampler.addNetwork(atMs = 10_000L, rxBytes = 10_000L, txBytes = 5_000L)
        val snap = sampler.addNetwork(
            atMs = 12_000L, rxBytes = 24_000L, txBytes = 9_000L
        )
        assertEquals(7_000L, snap.downBps)
        assertEquals(2_000L, snap.upBps)
        assertEquals(listOf(7_000.0), snap.downSeries)
        assertNull(snap.cpuPercent)
        assertTrue(snap.cpuSeries.isEmpty())
    }

    @Test
    fun separateBaselinesDoNotStarveEachOther() {
        val sampler = MetricSampler()
        // CPU primes first, network arrives a cycle later,
        // the shape a refused aggregate CPU read produced
        // in reverse on the phone.
        sampler.addCpu(atMs = 10_000L, cpuBusy = 500L, cpuTotal = 1000L)
        sampler.addNetwork(atMs = 20_000L, rxBytes = 10_000L, txBytes = 5_000L)
        val cpuSnap = sampler.addCpu(
            atMs = 22_000L, cpuBusy = 700L, cpuTotal = 1400L
        )
        assertEquals(50.0, cpuSnap.cpuPercent!!, 0.001)
        val netSnap = sampler.addNetwork(
            atMs = 22_000L, rxBytes = 14_000L, txBytes = 7_000L
        )
        assertEquals(2_000L, netSnap.downBps)
        assertEquals(1_000L, netSnap.upBps)
        assertEquals(1, netSnap.cpuSeries.size)
        assertEquals(1, netSnap.downSeries.size)
    }

    @Test
    fun processShareMathReadsAsPercentOfAllCores() {
        // The fallback source: process CPU milliseconds
        // against elapsed time across every core.
        val sampler = MetricSampler()
        sampler.addCpu(atMs = 10_000L, cpuBusy = 8_000L, cpuTotal = 80_000L)
        val snap = sampler.addCpu(
            atMs = 12_000L, cpuBusy = 8_800L, cpuTotal = 96_000L
        )
        assertEquals(5.0, snap.cpuPercent!!, 0.001)
    }

    @Test
    fun interfaceCountersParseAndSkipLoopback() {
        val text = """
            Inter-|   Receive                                                |  Transmit
             face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed
                lo: 1000 10 0 0 0 0 0 0 1000 10 0 0 0 0 0 0
             wlan0: 24000 20 0 0 0 0 0 0 9000 20 0 0 0 0 0 0
              rmnet0: 6000 5 0 0 0 0 0 0 1000 5 0 0 0 0 0 0
        """.trimIndent()
        val parsed = AndroidDeviceMetrics.parseNetDev(text)
        assertEquals(30_000L, parsed!!.first)
        assertEquals(10_000L, parsed.second)
        assertNull(AndroidDeviceMetrics.parseNetDev("nothing here"))
    }

    @Test
    fun aggregateCpuLineParses() {
        val parsed = AndroidDeviceMetrics.parseProcStat(
            "cpu  100 0 100 700 100 0 0 0 0 0"
        )
        assertEquals(200L, parsed!!.first)
        assertEquals(1000L, parsed.second)
        assertNull(AndroidDeviceMetrics.parseProcStat("cpu 1 2"))
    }
}
