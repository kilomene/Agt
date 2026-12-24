package com.novainc.agt.core

import java.util.Locale

/**
 * Memory tile numbers, pure and unit tested.
 *
 * Total keeps one decimal: a 1.9 GB phone read as
 * "1.4 / 1 GB" when the total was truncated with toInt,
 * which made used look larger than total. Used is coerced
 * into 0..total and the bar fraction into 0..1, so the
 * tile can never show an impossible reading whatever the
 * platform counters hand back.
 */
object MemoryFormat {

    /** "1.4 / 1.9 GB" with used coerced to at most total. */
    fun tile(usedGb: Double, totalGb: Double): String {
        val total = sane(totalGb)
        val used = sane(usedGb).coerceIn(0.0, total)
        return String.format(Locale.US, "%.1f / %.1f GB", used, total)
    }

    /** Bar fraction 0..1, zero when total is unknown. */
    fun fraction(usedGb: Double, totalGb: Double): Float {
        val total = sane(totalGb)
        if (total <= 0.0) return 0f
        val used = sane(usedGb).coerceIn(0.0, total)
        return (used / total).toFloat().coerceIn(0f, 1f)
    }

    private fun sane(value: Double): Double =
        if (value.isFinite() && value > 0.0) value else 0.0
}
