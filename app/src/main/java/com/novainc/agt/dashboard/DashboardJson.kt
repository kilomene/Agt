package com.novainc.agt.dashboard

/**
 * The dashboard web app's JSON shapes (dashboard web app
 * build): pure string building, no Android types, so the
 * unit tests pin exactly what the phone serves. The live
 * shell page polls these endpoints and paints the answer
 * into the Overview cards and the terminal console without
 * loading a page, so every field here is one the page's
 * script reads by name.
 *
 * Honesty carries over from the pages: a reading the phone
 * did not produce is null in the JSON, never a dressed up
 * zero, and the script renders the same unavailable state
 * the server rendered page would. Series are the sampler's
 * bounded history, oldest first, in the units the cards
 * draw: CPU load in percent, network rates in bytes per
 * second, memory in used percent.
 */
object DashboardJson {

    /** Escape one string for a JSON string literal. */
    fun esc(value: String): String {
        val out = StringBuilder(value.length + 8)
        for (c in value) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (c.code < 0x20) {
                        out.append(String.format("\\u%04x", c.code))
                    } else {
                        out.append(c)
                    }
                }
            }
        }
        return out.toString()
    }

    private fun str(value: String?): String =
        if (value == null) "null" else "\"" + esc(value) + "\""

    private fun num(value: Long?): String = value?.toString() ?: "null"

    private fun num(value: Int?): String = value?.toString() ?: "null"

    private fun dbl(value: Double?): String =
        if (value == null || value.isNaN() || value.isInfinite()) {
            "null"
        } else {
            value.toString()
        }

    private fun bool(value: Boolean?): String = value?.toString() ?: "null"

    private fun series(values: List<Double>): String =
        values.joinToString(",", "[", "]") { dbl(it) ?: "0" }

    /**
     * The Overview payload: the host status counts, every
     * device reading with its series, and the connection
     * legs, in one object the page paints card by card.
     * Percent fields for the bars are computed here from
     * the same readings the cards print, so the script and
     * the server rendered page can never disagree about a
     * bar's width.
     */
    fun overview(
        status: HostStatus,
        metrics: DeviceMetrics,
        connections: List<ConnectionView>
    ): String {
        val memoryPct = if (
            metrics.memoryUsedBytes != null && metrics.memoryTotalBytes != null
        ) {
            MetricFormat.percent(metrics.memoryUsedBytes, metrics.memoryTotalBytes)
        } else {
            null
        }
        val storagePct = if (
            metrics.storageUsedBytes != null && metrics.storageTotalBytes != null
        ) {
            MetricFormat.percent(metrics.storageUsedBytes, metrics.storageTotalBytes)
        } else {
            null
        }
        val memoryFree = if (
            metrics.memoryUsedBytes != null && metrics.memoryTotalBytes != null
        ) {
            metrics.memoryTotalBytes - metrics.memoryUsedBytes
        } else {
            null
        }
        val storageFree = if (
            metrics.storageUsedBytes != null && metrics.storageTotalBytes != null
        ) {
            metrics.storageTotalBytes - metrics.storageUsedBytes
        } else {
            null
        }
        val legs = connections.joinToString(",", "[", "]") { c ->
            "{\"name\":" + str(c.name) +
                ",\"state\":" + str(c.state) +
                ",\"detail\":" + str(c.detail) + "}"
        }
        return "{" +
            "\"running\":" + status.deploymentsRunning +
            ",\"total\":" + status.deploymentsTotal +
            ",\"jobs\":" + status.jobsTotal +
            ",\"addons\":" + status.addonsTotal +
            ",\"specVersion\":" + status.specVersion +
            ",\"deviceId\":" + str(status.deviceId) +
            ",\"model\":" + str(metrics.model) +
            ",\"android\":" + str(metrics.androidRelease) +
            ",\"uptimeMs\":" + num(metrics.uptimeMs) +
            ",\"cpuPercent\":" + dbl(metrics.cpuLoadPercent) +
            ",\"cpuCores\":" + num(metrics.cpuCores) +
            ",\"cpuSeries\":" + series(metrics.cpuSeries) +
            ",\"cpuTempC\":" + dbl(metrics.cpuTempC) +
            ",\"batteryPercent\":" + num(metrics.batteryPercent) +
            ",\"batteryCharging\":" + bool(metrics.batteryCharging) +
            ",\"batteryTempC\":" + dbl(metrics.batteryTempC) +
            ",\"memoryUsed\":" + num(metrics.memoryUsedBytes) +
            ",\"memoryTotal\":" + num(metrics.memoryTotalBytes) +
            ",\"memoryFree\":" + num(memoryFree) +
            ",\"memoryPercent\":" + dbl(memoryPct) +
            ",\"memorySeries\":" + series(metrics.memorySeries) +
            ",\"storageUsed\":" + num(metrics.storageUsedBytes) +
            ",\"storageTotal\":" + num(metrics.storageTotalBytes) +
            ",\"storageFree\":" + num(storageFree) +
            ",\"storagePercent\":" + dbl(storagePct) +
            ",\"downBps\":" + num(metrics.networkDownBps) +
            ",\"upBps\":" + num(metrics.networkUpBps) +
            ",\"downSeries\":" + series(metrics.networkDownSeries) +
            ",\"upSeries\":" + series(metrics.networkUpSeries) +
            ",\"connections\":" + legs +
            "}"
    }

    /** One terminal poll answer: the transcript text past
     * the offset the page already holds, the offset the
     * page should ask from next, whether a shell is live,
     * and whether the page must resync (its offset no
     * longer lines up with the transcript, so [text]
     * carries the whole current tail instead of a delta). */
    fun terminalChunk(chunk: TerminalChunk): String =
        "{\"text\":" + str(chunk.text) +
            ",\"next\":" + chunk.nextOffset +
            ",\"running\":" + chunk.running +
            ",\"resync\":" + chunk.resync + "}"

    /** The terminal connection state answer for the connect
     * and disconnect posts: the view's running flag, its
     * notice when it carries one, the transcript tail so
     * the page can paint the console in the same answer,
     * and [nextOffset], the transcript offset the page
     * continues polling from. */
    fun terminalState(view: TerminalView, nextOffset: Int): String =
        "{\"running\":" + view.running +
            ",\"failed\":" + view.failed +
            ",\"notice\":" + str(view.notice) +
            ",\"transcript\":" + str(view.transcript) +
            ",\"next\":" + nextOffset + "}"
}
