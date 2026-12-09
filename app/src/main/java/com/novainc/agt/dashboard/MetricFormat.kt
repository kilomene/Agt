package com.novainc.agt.dashboard

import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The dashboard's metric formatting (dashboard redesign,
 * 2026-12-08): pure helpers, every one unit tested, that
 * turn the sampler's and the reader's raw numbers into the
 * strings and geometry the pages render. All formatting
 * pins Locale.US so a phone in any locale draws the same
 * digits and decimal points.
 *
 * Byte sizes use the binary scale (1024) under the GB
 * label, which is the scale the phone's own memory figures
 * arrive in: a nominal 4 GB phone reports about 3.6 here,
 * matching what the device itself shows.
 */
object MetricFormat {

    private const val GIB = 1024.0 * 1024.0 * 1024.0

    /** Bytes to GB with one decimal: "2.2". */
    fun gb(bytes: Long): String =
        String.format(Locale.US, "%.1f", bytes / GIB)

    /** A byte size for the storage explorer: GB with one
     * decimal at that scale, MB below it, KB below that,
     * plain bytes at the bottom. */
    fun size(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 ->
            String.format(Locale.US, "%.1f GB", bytes / GIB)
        bytes >= 1024L * 1024 ->
            String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L ->
            String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    /** A rate split into its big value and its unit, for
     * the metric card's value and unit spans:
     * ("6.9", "KB/s"). Below a KB the value is whole bytes. */
    fun rateParts(bytesPerSecond: Long): Pair<String, String> = when {
        bytesPerSecond >= 1024L * 1024 -> Pair(
            String.format(Locale.US, "%.1f", bytesPerSecond / (1024.0 * 1024.0)),
            "MB/s"
        )
        bytesPerSecond >= 1024L -> Pair(
            String.format(Locale.US, "%.1f", bytesPerSecond / 1024.0),
            "KB/s"
        )
        else -> Pair(bytesPerSecond.toString(), "B/s")
    }

    /** A rate as one string: "6.9 KB/s". */
    fun rate(bytesPerSecond: Long): String {
        val (value, unit) = rateParts(bytesPerSecond)
        return "$value $unit"
    }

    /** Used of total as a percent, or null when the total
     * cannot carry one (zero, negative, or a used figure
     * that disagrees with it). */
    fun percent(used: Long, total: Long): Double? {
        if (total <= 0 || used < 0) return null
        return 100.0 * used / total
    }

    /** A percent as a CSS bar width: clamped to the track,
     * rounded to a whole number. */
    fun barWidth(percent: Double): Int =
        min(100, max(0, percent.roundToInt()))

    /** One decimal, for percents and loads: "0.3". */
    fun oneDecimal(value: Double): String =
        String.format(Locale.US, "%.1f", value)

    /** A temperature with one decimal: "59.6". */
    fun temp(celsius: Double): String = oneDecimal(celsius)

    /** Milliseconds of uptime in the short human form the
     * overview uses: "5 d 13 h", "13 h 20 m", "20 m", and
     * "0 m" under a minute. */
    fun uptimeShort(ms: Long): String {
        val totalMinutes = max(0L, ms) / 60_000L
        val days = totalMinutes / (24 * 60)
        val hours = (totalMinutes % (24 * 60)) / 60
        val minutes = totalMinutes % 60
        return when {
            days > 0 -> "$days d $hours h"
            hours > 0 -> "$hours h $minutes m"
            else -> "$minutes m"
        }
    }

    /**
     * The points of an SVG polyline for one series, in a
     * [width] by [height] box with a small inset so the
     * line never clips its own stroke. Values scale
     * between the series minimum and maximum; a flat series
     * draws on the middle line. Fewer than two points draws
     * nothing, and the caller renders no polyline at all.
     */
    fun sparklinePoints(
        values: List<Double>,
        width: Int = 100,
        height: Int = 28
    ): String {
        if (values.size < 2 || width <= 0 || height <= 0) return ""
        val inset = 2.0
        val minV = values.minOrNull() ?: return ""
        val maxV = values.maxOrNull() ?: return ""
        val span = maxV - minV
        val usableW = width - inset * 2
        val usableH = height - inset * 2
        val stepX = usableW / (values.size - 1)
        val sb = StringBuilder()
        for ((i, v) in values.withIndex()) {
            val x = inset + stepX * i
            val fraction = if (span > 0) (v - minV) / span else 0.5
            val y = inset + usableH * (1.0 - fraction)
            if (i > 0) sb.append(' ')
            sb.append(String.format(Locale.US, "%.1f,%.1f", x, y))
        }
        return sb.toString()
    }
}
