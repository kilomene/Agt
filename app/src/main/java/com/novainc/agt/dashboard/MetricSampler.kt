package com.novainc.agt.dashboard

/**
 * The dashboard's metric sampler (dashboard redesign,
 * 2026-12-08): pure logic, no Android types, so the unit
 * tests exercise exactly what the phone runs.
 *
 * The Android reader feeds it the phone's cumulative
 * counters (the /proc/stat aggregate jiffies and the
 * TrafficStats byte totals) with a timestamp, and the
 * sampler turns successive counter pairs into the rates
 * the pages show: CPU load in percent over the interval,
 * network bytes per second down and up. Each computed rate
 * also lands in a bounded ring buffer, oldest first, which
 * is the series the sparklines and the Resources charts
 * draw.
 *
 * Honesty rules, all enforced here rather than at the
 * reader: the first sample computes nothing (there is no
 * interval yet); a counter that goes backwards (a reboot,
 * a counter reset) computes nothing for that interval; a
 * non-positive time delta computes nothing. A rate that
 * was not computed is null, never zero dressed as a
 * measurement, and it leaves no point in the series.
 */
class MetricSampler(private val capacity: Int = DEFAULT_CAPACITY) {

    /** What one sample (or a bare read of the state)
     * answers: the latest computed rates and the bounded
     * series behind them. */
    data class Snapshot(
        val cpuPercent: Double?,
        val downBps: Long?,
        val upBps: Long?,
        val cpuSeries: List<Double>,
        val downSeries: List<Double>,
        val upSeries: List<Double>,
        val memorySeries: List<Double> = emptyList()
    )

    private var lastCpuAtMs: Long? = null
    private var lastNetAtMs: Long? = null
    private var lastCpuBusy: Long = 0L
    private var lastCpuTotal: Long = 0L
    private var lastRxBytes: Long = 0L
    private var lastTxBytes: Long = 0L

    private var cpuPercent: Double? = null
    private var downBps: Long? = null
    private var upBps: Long? = null

    private val cpuPoints = ArrayDeque<Double>()
    private val downPoints = ArrayDeque<Double>()
    private val upPoints = ArrayDeque<Double>()
    private val memoryPoints = ArrayDeque<Double>()

    /** Feed one instantaneous memory reading (used percent).
     * Memory is not a counter, so it has its own door: one
     * point per read, bounded like every other series. A
     * percent outside 0 to 100 is refused as nonsense. */
    @Synchronized
    fun addMemoryPoint(usedPercent: Double) {
        if (usedPercent < 0.0 || usedPercent > 100.0) return
        append(memoryPoints, usedPercent)
    }

    /**
     * Feed one counter reading. [cpuBusy] and [cpuTotal]
     * are the /proc/stat aggregate jiffies (busy is the
     * total minus idle and iowait); [rxBytes] and [txBytes]
     * are the whole phone TrafficStats totals. Returns the
     * snapshot as it stands after this sample.
     */
    @Synchronized
    fun add(
        atMs: Long,
        cpuBusy: Long,
        cpuTotal: Long,
        rxBytes: Long,
        txBytes: Long
    ): Snapshot {
        addCpu(atMs, cpuBusy, cpuTotal)
        return addNetwork(atMs, rxBytes, txBytes)
    }

    /** Feed one CPU counter reading on its own baseline.
     * CPU and network keep separate baselines and separate
     * doors, so one unreadable source on the phone can
     * never starve the other series. That coupling was
     * the live fault: the reader returned nothing when
     * the aggregate CPU counters were refused, and the
     * network counters were never even read. */
    @Synchronized
    fun addCpu(atMs: Long, cpuBusy: Long, cpuTotal: Long): Snapshot {
        val prevAt = lastCpuAtMs
        if (prevAt != null) {
            val dtMs = atMs - prevAt
            if (dtMs > 0) {
                val busyDelta = cpuBusy - lastCpuBusy
                val totalDelta = cpuTotal - lastCpuTotal
                if (busyDelta >= 0 && totalDelta > 0) {
                    val percent = (100.0 * busyDelta / totalDelta)
                        .coerceIn(0.0, 100.0)
                    cpuPercent = percent
                    append(cpuPoints, percent)
                }
            }
        }
        lastCpuAtMs = atMs
        lastCpuBusy = cpuBusy
        lastCpuTotal = cpuTotal
        return snapshotLocked()
    }

    /** Feed one network counter reading on its own
     * baseline, independent of the CPU door above. */
    @Synchronized
    fun addNetwork(atMs: Long, rxBytes: Long, txBytes: Long): Snapshot {
        val prevAt = lastNetAtMs
        if (prevAt != null) {
            val dtMs = atMs - prevAt
            if (dtMs > 0) {
                val rxDelta = rxBytes - lastRxBytes
                if (rxDelta >= 0) {
                    val rate = rxDelta * 1000 / dtMs
                    downBps = rate
                    append(downPoints, rate.toDouble())
                }
                val txDelta = txBytes - lastTxBytes
                if (txDelta >= 0) {
                    val rate = txDelta * 1000 / dtMs
                    upBps = rate
                    append(upPoints, rate.toDouble())
                }
            }
        }
        lastNetAtMs = atMs
        lastRxBytes = rxBytes
        lastTxBytes = txBytes
        return snapshotLocked()
    }

    /** Seed the series from a persisted snapshot (the
     * previous process life), bounded to capacity, oldest
     * dropped first. Rates stay null until a real interval
     * is measured in this life; only the drawn history
     * carries over. */
    @Synchronized
    fun seed(snapshot: Snapshot) {
        fun fill(points: ArrayDeque<Double>, values: List<Double>) {
            points.clear()
            values.takeLast(capacity).forEach { points.addLast(it) }
        }
        fill(cpuPoints, snapshot.cpuSeries)
        fill(downPoints, snapshot.downSeries)
        fill(upPoints, snapshot.upSeries)
        fill(memoryPoints, snapshot.memorySeries)
    }

    /** The current state without feeding a sample. */
    @Synchronized
    fun snapshot(): Snapshot = snapshotLocked()

    private fun snapshotLocked(): Snapshot = Snapshot(
        cpuPercent = cpuPercent,
        downBps = downBps,
        upBps = upBps,
        cpuSeries = cpuPoints.toList(),
        downSeries = downPoints.toList(),
        upSeries = upPoints.toList(),
        memorySeries = memoryPoints.toList()
    )

    private fun append(points: ArrayDeque<Double>, value: Double) {
        points.addLast(value)
        while (points.size > capacity) {
            points.removeFirst()
        }
    }

    companion object {
        /** Points kept per series: at the dashboard's
         * render cadence this is a screenful of history,
         * and the bound keeps a long running server's
         * memory flat. */
        const val DEFAULT_CAPACITY = 24
    }
}
