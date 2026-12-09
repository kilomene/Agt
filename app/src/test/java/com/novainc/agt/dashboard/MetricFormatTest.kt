package com.novainc.agt.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The dashboard's metric formatting as pure functions: byte
 * sizes, rates, percents, uptime, temperatures, bar widths
 * and sparkline geometry.
 */
class MetricFormatTest {

    @Test
    fun gigabytesCarryOneDecimal() {
        assertEquals("3.6", MetricFormat.gb(3_865_000_000L))
        assertEquals("2.2", MetricFormat.gb(2_365_000_000L))
        assertEquals("0.0", MetricFormat.gb(0L))
        assertEquals("25.1", MetricFormat.gb(26_980_000_000L))
    }

    @Test
    fun sizesStepThroughTheScales() {
        assertEquals("512 B", MetricFormat.size(512L))
        assertEquals("1.5 KB", MetricFormat.size(1536L))
        assertEquals("2.0 MB", MetricFormat.size(2L * 1024 * 1024))
        assertEquals("1.0 GB", MetricFormat.size(1024L * 1024 * 1024))
    }

    @Test
    fun ratesSplitValueAndUnit() {
        assertEquals(Pair("512", "B/s"), MetricFormat.rateParts(512L))
        assertEquals(Pair("6.9", "KB/s"), MetricFormat.rateParts(7065L))
        assertEquals(Pair("1.5", "MB/s"), MetricFormat.rateParts(1_572_864L))
        assertEquals("6.9 KB/s", MetricFormat.rate(7065L))
        assertEquals("0 B/s", MetricFormat.rate(0L))
    }

    @Test
    fun percentNeedsAnHonestTotal() {
        assertEquals(50.0, MetricFormat.percent(50L, 100L)!!, 0.001)
        assertEquals(65.0, MetricFormat.percent(65L, 100L)!!, 0.001)
        assertNull(MetricFormat.percent(1L, 0L))
        assertNull(MetricFormat.percent(1L, -5L))
        assertNull(MetricFormat.percent(-1L, 100L))
    }

    @Test
    fun barWidthsClampToTheTrack() {
        assertEquals(65, MetricFormat.barWidth(65.0))
        assertEquals(42, MetricFormat.barWidth(41.7))
        assertEquals(100, MetricFormat.barWidth(140.0))
        assertEquals(0, MetricFormat.barWidth(-3.0))
    }

    @Test
    fun uptimeReadsShortAndHuman() {
        assertEquals("5 d 13 h", MetricFormat.uptimeShort(478_800_000L))
        assertEquals("13 h 20 m", MetricFormat.uptimeShort(48_000_000L))
        assertEquals("20 m", MetricFormat.uptimeShort(1_200_000L))
        assertEquals("0 m", MetricFormat.uptimeShort(30_000L))
        assertEquals("1 d 0 h", MetricFormat.uptimeShort(86_400_000L))
    }

    @Test
    fun temperaturesCarryOneDecimal() {
        assertEquals("59.6", MetricFormat.temp(59.6))
        assertEquals("41.7", MetricFormat.temp(41.7))
        assertEquals("0.3", MetricFormat.oneDecimal(0.3))
    }

    @Test
    fun sparklineNeedsTwoPoints() {
        assertEquals("", MetricFormat.sparklinePoints(emptyList()))
        assertEquals("", MetricFormat.sparklinePoints(listOf(1.0)))
    }

    @Test
    fun sparklineSpansTheBoxAndScalesTheValues() {
        val points = MetricFormat.sparklinePoints(
            listOf(0.0, 5.0, 10.0), width = 100, height = 28
        )
        val pairs = points.split(" ")
        assertEquals(3, pairs.size)
        // First point at the left inset on the floor (the
        // minimum), last at the right inset on the ceiling.
        assertEquals("2.0,26.0", pairs[0])
        assertEquals("98.0,2.0", pairs[2])
        assertTrue(pairs[1].startsWith("50.0,"))
    }

    @Test
    fun flatSparklineDrawsTheMiddleLine() {
        val points = MetricFormat.sparklinePoints(
            listOf(3.0, 3.0, 3.0), width = 100, height = 28
        )
        for (pair in points.split(" ")) {
            assertTrue(pair.endsWith(",14.0"))
        }
    }
}
