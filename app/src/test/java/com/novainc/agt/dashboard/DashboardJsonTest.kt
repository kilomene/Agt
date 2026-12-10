package com.novainc.agt.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The web app's JSON shapes (dashboard web app build): the
 * Overview payload carries every reading the cards paint,
 * with nulls where the phone produced no reading, and the
 * terminal payloads carry the streaming contract the
 * console page polls against.
 */
class DashboardJsonTest {

    private val status = HostStatus(
        deviceId = "agt-test01",
        deploymentsRunning = 4,
        deploymentsTotal = 5,
        jobsTotal = 1284,
        addonsTotal = 3,
        specVersion = 23
    )

    private val metrics = DeviceMetrics(
        model = "Xiaomi 220333QAG",
        androidRelease = "13",
        uptimeMs = 47_880_000L,
        cpuLoadPercent = 8.6,
        cpuCores = 8,
        cpuTempC = null,
        batteryPercent = 75,
        batteryCharging = false,
        batteryTempC = 40.7,
        memoryUsedBytes = 2_362_232_012L,
        memoryTotalBytes = 3_865_470_566L,
        storageUsedBytes = 27_000_000_000L,
        storageTotalBytes = 45_900_000_000L,
        networkDownBps = 6900L,
        networkUpBps = 7600L,
        cpuSeries = listOf(6.0, 9.0, 8.6),
        networkDownSeries = listOf(3200.0, 6900.0),
        networkUpSeries = listOf(2100.0, 7600.0),
        memorySeries = listOf(55.0, 61.1)
    )

    @Test
    fun overviewCarriesEveryReading() {
        val json = DashboardJson.overview(
            status, metrics,
            listOf(ConnectionView("PocketBase", "running", "the desk"))
        )
        assertTrue(json.contains("\"running\":4"))
        assertTrue(json.contains("\"total\":5"))
        assertTrue(json.contains("\"cpuPercent\":8.6"))
        assertTrue(json.contains("\"cpuCores\":8"))
        assertTrue(json.contains("\"cpuSeries\":[6.0,9.0,8.6]"))
        assertTrue(json.contains("\"batteryPercent\":75"))
        assertTrue(json.contains("\"batteryTempC\":40.7"))
        assertTrue(json.contains("\"downBps\":6900"))
        assertTrue(json.contains("\"upBps\":7600"))
        assertTrue(json.contains("\"downSeries\":[3200.0,6900.0]"))
        assertTrue(json.contains("\"upSeries\":[2100.0,7600.0]"))
        assertTrue(json.contains("\"memorySeries\":[55.0,61.1]"))
        assertTrue(json.contains("\"name\":\"PocketBase\""))
        assertTrue(json.contains("\"state\":\"running\""))
    }

    @Test
    fun overviewComputesPercentsAndFreeSpace() {
        val json = DashboardJson.overview(status, metrics, emptyList())
        val memoryPct = MetricFormat.percent(
            metrics.memoryUsedBytes ?: 0L, metrics.memoryTotalBytes ?: 0L
        )!!
        assertTrue(json.contains("\"memoryPercent\":$memoryPct"))
        val memoryFree =
            (metrics.memoryTotalBytes ?: 0L) - (metrics.memoryUsedBytes ?: 0L)
        assertTrue(json.contains("\"memoryFree\":$memoryFree"))
        val storageFree =
            (metrics.storageTotalBytes ?: 0L) - (metrics.storageUsedBytes ?: 0L)
        assertTrue(json.contains("\"storageFree\":$storageFree"))
    }

    @Test
    fun overviewKeepsAbsentReadingsNull() {
        val json = DashboardJson.overview(status, DeviceMetrics.EMPTY, emptyList())
        assertTrue(json.contains("\"cpuPercent\":null"))
        assertTrue(json.contains("\"cpuTempC\":null"))
        assertTrue(json.contains("\"batteryPercent\":null"))
        assertTrue(json.contains("\"memoryPercent\":null"))
        assertTrue(json.contains("\"downBps\":null"))
        assertTrue(json.contains("\"cpuSeries\":[]"))
        assertFalse(json.contains("NaN"))
    }

    @Test
    fun stringsAreEscaped() {
        val json = DashboardJson.overview(
            status.copy(deviceId = "a\"b\\c\nd"), DeviceMetrics.EMPTY, emptyList()
        )
        assertTrue(json.contains("\"deviceId\":\"a\\\"b\\\\c\\nd\""))
    }

    @Test
    fun terminalChunkCarriesTheStreamingContract() {
        val json = DashboardJson.terminalChunk(
            TerminalChunk("hello\n", 42, running = true, resync = false)
        )
        assertEquals(
            "{\"text\":\"hello\\n\",\"next\":42,\"running\":true,\"resync\":false}",
            json
        )
    }

    @Test
    fun terminalStateCarriesViewAndOffset() {
        val json = DashboardJson.terminalState(
            TerminalView("tail", running = true, notice = null, failed = false), 7
        )
        assertTrue(json.contains("\"running\":true"))
        assertTrue(json.contains("\"notice\":null"))
        assertTrue(json.contains("\"transcript\":\"tail\""))
        assertTrue(json.contains("\"next\":7"))
    }

    @Test
    fun samplerSeriesReachTheOverviewPayload() {
        // Two decoupled samples, the shape the phone now
        // feeds when one counter source is refused, must
        // land in the payload the page paints.
        val sampler = MetricSampler()
        sampler.addCpu(atMs = 10_000L, cpuBusy = 500L, cpuTotal = 1000L)
        sampler.addNetwork(atMs = 10_000L, rxBytes = 10_000L, txBytes = 5_000L)
        sampler.addCpu(atMs = 12_000L, cpuBusy = 600L, cpuTotal = 1200L)
        val snap = sampler.addNetwork(
            atMs = 12_000L, rxBytes = 24_000L, txBytes = 9_000L
        )
        val fed = metrics.copy(
            cpuLoadPercent = snap.cpuPercent,
            networkDownBps = snap.downBps,
            networkUpBps = snap.upBps,
            cpuSeries = snap.cpuSeries,
            networkDownSeries = snap.downSeries,
            networkUpSeries = snap.upSeries
        )
        val json = DashboardJson.overview(status, fed, emptyList())
        assertTrue(json.contains("\"cpuPercent\":50.0"))
        assertTrue(json.contains("\"cpuSeries\":[50.0]"))
        assertTrue(json.contains("\"downBps\":7000"))
        assertTrue(json.contains("\"downSeries\":[7000.0]"))
        assertTrue(json.contains("\"upSeries\":[2000.0]"))
    }
}
