package com.novainc.agt.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MetricSeriesStoreTest {
    @Test
    fun roundTripKeepsSeries() {
        val snap = MetricSampler.Snapshot(
            cpuPercent = 12.0, downBps = 5L, upBps = 6L,
            cpuSeries = listOf(1.0, 2.5, 9.0),
            downSeries = listOf(100.0, 200.0),
            upSeries = listOf(50.0),
            memorySeries = listOf(61.2)
        )
        val back = MetricSeriesStore.decode(MetricSeriesStore.encode(snap))
        assertEquals(listOf(1.0, 2.5, 9.0), back.cpuSeries)
        assertEquals(listOf(100.0, 200.0), back.downSeries)
        assertEquals(listOf(50.0), back.upSeries)
        assertEquals(listOf(61.2), back.memorySeries)
    }

    @Test
    fun corruptReadsAsEmpty() {
        val back = MetricSeriesStore.decode("garbage\ncpu=abc,,NaN,-4\n")
        assertTrue(back.cpuSeries.isEmpty())
        assertTrue(MetricSeriesStore.decode("").downSeries.isEmpty())
    }

    @Test
    fun fileSaveLoadAndSeed() {
        val dir = Files.createTempDirectory("series").toFile()
        val file = File(dir, "metric-series.txt")
        val sampler = MetricSampler(capacity = 3)
        sampler.seed(
            MetricSampler.Snapshot(
                null, null, null,
                listOf(1.0, 2.0, 3.0, 4.0),
                emptyList(), emptyList(), listOf(55.0)
            )
        )
        assertEquals(listOf(2.0, 3.0, 4.0), sampler.snapshot().cpuSeries)
        MetricSeriesStore.save(file, sampler.snapshot())
        val loaded = MetricSeriesStore.load(file)
        assertEquals(listOf(2.0, 3.0, 4.0), loaded.cpuSeries)
        assertEquals(listOf(55.0), loaded.memorySeries)
    }
}
