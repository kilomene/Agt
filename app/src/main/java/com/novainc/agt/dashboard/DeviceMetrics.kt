package com.novainc.agt.dashboard

/**
 * One reading of the phone's own device metrics, for the
 * dashboard's Overview and Resources pages (dashboard
 * redesign, 2026-12-08): the Homedroid standard the owner
 * pointed at, carried only as far as this phone's real
 * sources honestly reach.
 *
 * Every field is nullable, and null means the source did
 * not answer: the pages render a metric card only when its
 * reading is present, and nothing is ever filled in with a
 * plausible looking guess. CPU temperature is the standing
 * example: Android exposes no general CPU temperature to an
 * app, so the production reader leaves it null and no
 * temperature card claims a CPU figure; the battery
 * temperature, which the battery sticky intent does carry,
 * is what the temperature card shows.
 *
 * The series are the sampler's bounded history (oldest
 * first), in the units the pages draw: CPU load in percent,
 * network rates in bytes per second. An empty series simply
 * draws no sparkline yet.
 */
data class DeviceMetrics(
    /** The device model line, from Build (for example
     * "Xiaomi 220333QAG"). */
    val model: String?,
    /** The Android release string, from Build.VERSION
     * (for example "13"). */
    val androidRelease: String?,
    /** Milliseconds since boot, from
     * SystemClock.elapsedRealtime. */
    val uptimeMs: Long?,
    /** CPU load over the interval since the previous
     * sample, in percent, from /proc/stat deltas. */
    val cpuLoadPercent: Double?,
    /** The processor count the runtime reports. */
    val cpuCores: Int?,
    /** CPU temperature in Celsius, only when a real source
     * exists. The production reader has none, so this is
     * null on the phone today and the field exists so a
     * future real source lands without a shape change. */
    val cpuTempC: Double?,
    /** Battery charge in percent, from the battery sticky
     * intent's level and scale. */
    val batteryPercent: Int?,
    /** True while the battery reports charging or full. */
    val batteryCharging: Boolean?,
    /** Battery temperature in Celsius (the sticky intent
     * carries tenths of a degree; the reader divides). */
    val batteryTempC: Double?,
    val memoryUsedBytes: Long?,
    val memoryTotalBytes: Long?,
    val storageUsedBytes: Long?,
    val storageTotalBytes: Long?,
    /** Whole phone traffic rates from TrafficStats counter
     * deltas over the interval since the previous sample. */
    val networkDownBps: Long?,
    val networkUpBps: Long?,
    val cpuSeries: List<Double> = emptyList(),
    val networkDownSeries: List<Double> = emptyList(),
    val networkUpSeries: List<Double> = emptyList(),
    /** Memory used percent at each sample, the Resources
     * page's memory chart series. Memory is an
     * instantaneous reading rather than a counter, so the
     * reader feeds the sampler one point per read. */
    val memorySeries: List<Double> = emptyList()
) {
    companion object {
        /** The reading with nothing in it: what the data
         * seam answers before any reader is wired, and what
         * the pages degrade to (hero and store cards only)
         * when a reader fails. */
        val EMPTY = DeviceMetrics(
            model = null,
            androidRelease = null,
            uptimeMs = null,
            cpuLoadPercent = null,
            cpuCores = null,
            cpuTempC = null,
            batteryPercent = null,
            batteryCharging = null,
            batteryTempC = null,
            memoryUsedBytes = null,
            memoryTotalBytes = null,
            storageUsedBytes = null,
            storageTotalBytes = null,
            networkDownBps = null,
            networkUpBps = null
        )
    }
}
