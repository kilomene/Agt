package com.novainc.agt.dashboard

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Build
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import java.io.File

/**
 * The production device metrics reader (dashboard
 * redesign, 2026-12-08): every figure the Overview and
 * Resources pages show, read from the phone's own Android
 * sources at the moment the page renders. This is the one
 * dashboard class that touches Android metric APIs; the
 * pages and the sampler stay pure behind the seam.
 *
 * What each field reads from:
 * - model and release: the Build fields.
 * - uptime: SystemClock.elapsedRealtime.
 * - battery percent, charging state and temperature: the
 *   battery sticky intent (ACTION_BATTERY_CHANGED), whose
 *   temperature arrives in tenths of a degree.
 * - memory: ActivityManager's MemoryInfo, total and
 *   available; used is the difference.
 * - storage: StatFs over the app's files directory;
 *   used is total minus available.
 * - CPU load and the network rates: the [MetricSampler]
 *   fed with the /proc/stat aggregate jiffies and the
 *   TrafficStats whole phone totals, so a rate exists
 *   only from the second read onward, exactly like the
 *   sampler's contract says.
 * - CPU temperature: nothing. Android gives an app no
 *   general CPU temperature, so the field stays null and
 *   the temperature card shows the battery figure, named
 *   as the battery figure.
 *
 * Every read is guarded: a source that throws or answers
 * nonsense leaves its fields null, and read() itself never
 * throws into the server.
 */
class AndroidDeviceMetrics(
    context: Context,
    private val sampler: MetricSampler = MetricSampler(),
    private val seriesFile: File? = null
) {
    private val appContext: Context = context.applicationContext

    init {
        // First paint after process death draws the line
        // from the persisted series, not an empty card.
        seriesFile?.let { sampler.seed(MetricSeriesStore.load(it)) }
        // Prime both counter baselines at once, so the
        // first dashboard read seconds later already
        // carries a real rate instead of a waiting card.
        sampleCounters()
    }

    /** Background sample from the sync cycle: counters
     * and memory only, no page render needed, so the
     * series build while nobody watches and persist for
     * the next process life. */
    fun sampleBackground(persist: Boolean = true) {
        try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE)
                as? ActivityManager
            if (am != null) {
                val info = ActivityManager.MemoryInfo()
                am.getMemoryInfo(info)
                if (info.totalMem > 0) {
                    MetricFormat.percent(
                        (info.totalMem - info.availMem).coerceAtLeast(0L),
                        info.totalMem
                    )?.let { sampler.addMemoryPoint(it) }
                }
            }
        } catch (e: Exception) {
        }
        sampleCounters()
        if (persist) seriesFile?.let {
            MetricSeriesStore.save(it, sampler.snapshot())
        }
    }

    fun read(): DeviceMetrics {
        val battery = batteryIntent()
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPercent =
            if (level >= 0 && scale > 0) level * 100 / scale else null
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val batteryCharging = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING,
            BatteryManager.BATTERY_STATUS_FULL -> true
            BatteryManager.BATTERY_STATUS_DISCHARGING,
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false
            else -> null
        }
        val tempTenths =
            battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val batteryTempC = if (tempTenths > 0) tempTenths / 10.0 else null

        var memoryUsed: Long? = null
        var memoryTotal: Long? = null
        try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE)
                as? ActivityManager
            if (am != null) {
                val info = ActivityManager.MemoryInfo()
                am.getMemoryInfo(info)
                if (info.totalMem > 0) {
                    memoryTotal = info.totalMem
                    memoryUsed = (info.totalMem - info.availMem)
                        .coerceAtLeast(0L)
                }
            }
        } catch (e: Exception) {
            // Memory stays absent; the card does not render.
        }

        var storageUsed: Long? = null
        var storageTotal: Long? = null
        try {
            val stat = StatFs(appContext.filesDir.absolutePath)
            val total = stat.totalBytes
            val available = stat.availableBytes
            if (total > 0) {
                storageTotal = total
                storageUsed = (total - available).coerceAtLeast(0L)
            }
        } catch (e: Exception) {
            // Storage stays absent; the card does not render.
        }

        if (memoryUsed != null && memoryTotal != null) {
            MetricFormat.percent(memoryUsed, memoryTotal)?.let {
                sampler.addMemoryPoint(it)
            }
        }
        val snapshot = sampleCounters()

        return DeviceMetrics(
            model = deviceModel(),
            androidRelease = Build.VERSION.RELEASE
                ?.takeIf { it.isNotBlank() },
            uptimeMs = SystemClock.elapsedRealtime(),
            cpuLoadPercent = snapshot.cpuPercent,
            cpuCores = Runtime.getRuntime().availableProcessors()
                .takeIf { it > 0 },
            cpuTempC = null,
            batteryPercent = batteryPercent,
            batteryCharging = batteryCharging,
            batteryTempC = batteryTempC,
            memoryUsedBytes = memoryUsed,
            memoryTotalBytes = memoryTotal,
            storageUsedBytes = storageUsed,
            storageTotalBytes = storageTotal,
            networkDownBps = snapshot.downBps,
            networkUpBps = snapshot.upBps,
            cpuSeries = snapshot.cpuSeries,
            networkDownSeries = snapshot.downSeries,
            networkUpSeries = snapshot.upSeries,
            memorySeries = snapshot.memorySeries
        )
    }

    private fun batteryIntent(): Intent? = try {
        appContext.registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
    } catch (e: Exception) {
        null
    }

    /** "Xiaomi 220333QAG": the manufacturer in front of the
     * model, unless the model already carries it. */
    private fun deviceModel(): String? {
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        if (model.isEmpty()) return null
        if (manufacturer.isEmpty()) return model
        if (model.startsWith(manufacturer, ignoreCase = true)) return model
        val maker = manufacturer.replaceFirstChar { it.uppercase() }
        return "$maker $model"
    }

    /** Feed the sampler whatever counters the phone
     * allows, each source on its own. Android refuses
     * apps the aggregate CPU counters on modern builds,
     * and the old shape returned nothing for both series
     * when that one read failed, so the network counters
     * were never read and both cards waited forever
     * while memory, with its own door, filled. Now a
     * refused source falls back or stays absent alone,
     * and the other series still lands. */
    private fun sampleCounters(): MetricSampler.Snapshot {
        val now = System.currentTimeMillis()
        val cpu = cpuJiffies() ?: processCpu()
        if (cpu != null) {
            sampler.addCpu(now, cpu.first, cpu.second)
        }
        val net = networkBytes()
        if (net != null) {
            sampler.addNetwork(now, net.first, net.second)
        }
        return sampler.snapshot()
    }

    /** Whole phone byte totals, then this app identity
     * totals, then the interface counters. The first
     * source the phone answers wins, and the caption on
     * the card names the whole phone only for the first;
     * the fallbacks still draw an honest rate for the
     * traffic this identity carries. */
    private fun networkBytes(): Pair<Long, Long>? {
        try {
            val rx = TrafficStats.getTotalRxBytes()
            val tx = TrafficStats.getTotalTxBytes()
            if (rx >= 0 && tx >= 0) return Pair(rx, tx)
        } catch (e: Exception) {
        }
        try {
            val uid = Process.myUid()
            val rx = TrafficStats.getUidRxBytes(uid)
            val tx = TrafficStats.getUidTxBytes(uid)
            if (rx >= 0 && tx >= 0) return Pair(rx, tx)
        } catch (e: Exception) {
        }
        return try {
            parseNetDev(File("/proc/net/dev").readText())
        } catch (e: Exception) {
            null
        }
    }

    /** This process CPU time against the whole phone
     * capacity, the source Android always allows an app
     * for itself. Busy is the process CPU milliseconds,
     * total is elapsed time across every core, so the
     * sampler percent reads as this app share of the
     * phone and the card caption says so. */
    private fun processCpu(): Pair<Long, Long>? {
        return try {
            val busyMs = Process.getElapsedCpuTime()
            val cores = Runtime.getRuntime().availableProcessors()
                .coerceAtLeast(1)
            val totalMs = SystemClock.elapsedRealtime() * cores
            if (busyMs > 0 && totalMs > 0) Pair(busyMs, totalMs)
            else null
        } catch (e: Exception) {
            null
        }
    }

    /** The aggregate CPU line as (busy, total) counters:
     * the total is every field sum, busy is the total
     * minus idle and iowait. Null when the phone refuses
     * the read, which modern Android does for apps. */
    private fun cpuJiffies(): Pair<Long, Long>? {
        return try {
            val line = File("/proc/stat").bufferedReader().useLines { lines ->
                lines.firstOrNull { it.startsWith("cpu ") }
            } ?: return null
            parseProcStat(line)
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        /** Parse one aggregate CPU line. Pure, so the
         * tests exercise exactly what the phone runs. */
        fun parseProcStat(line: String): Pair<Long, Long>? {
            val fields = line.split(Regex("\\s+"))
                .drop(1)
                .mapNotNull { it.toLongOrNull() }
            if (fields.size < 5) return null
            val total = fields.sum()
            val idleAll = fields[3] + fields[4]
            if (total <= 0) return null
            return Pair(total - idleAll, total)
        }

        /** Sum the interface counters, loopback left out:
         * received bytes are the first field after the
         * interface name, sent bytes the ninth. Pure. */
        fun parseNetDev(text: String): Pair<Long, Long>? {
            var rx = 0L
            var tx = 0L
            var seen = false
            for (line in text.lineSequence()) {
                val colon = line.indexOf(':')
                if (colon < 0) continue
                val name = line.substring(0, colon).trim()
                if (name.isEmpty() || name == "lo") continue
                val fields = line.substring(colon + 1)
                    .trim().split(Regex("\\s+"))
                    .mapNotNull { it.toLongOrNull() }
                if (fields.size < 9) continue
                rx += fields[0]
                tx += fields[8]
                seen = true
            }
            return if (seen) Pair(rx, tx) else null
        }
    }
}
