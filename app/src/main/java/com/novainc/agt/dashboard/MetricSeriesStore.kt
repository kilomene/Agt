package com.novainc.agt.dashboard

import java.io.File

/**
 * Persistence for the metric series (tunnel foundation
 * build, 2026-12-10): the sampler series survive process
 * death in one small file, so the first Overview paint
 * after a restart draws the line the owner approved
 * instead of an empty card. Plain text, one series per
 * line, values comma joined. A corrupt or missing file
 * reads as empty series, never an exception into the
 * server. Writes go to a temp file then rename, so a
 * kill mid write leaves the last good file standing.
 */
object MetricSeriesStore {

    fun encode(snapshot: MetricSampler.Snapshot): String {
        fun line(name: String, values: List<Double>): String =
            name + "=" + values.joinToString(",") {
                String.format(java.util.Locale.US, "%.3f", it)
            }
        return listOf(
            line("cpu", snapshot.cpuSeries),
            line("down", snapshot.downSeries),
            line("up", snapshot.upSeries),
            line("memory", snapshot.memorySeries)
        ).joinToString("\n") + "\n"
    }

    fun decode(text: String): MetricSampler.Snapshot {
        fun values(name: String): List<Double> {
            val raw = text.lineSequence()
                .firstOrNull { it.startsWith("$name=") }
                ?.substringAfter('=')
                ?: return emptyList()
            if (raw.isBlank()) return emptyList()
            return raw.split(',').mapNotNull { it.trim().toDoubleOrNull() }
                .filter { it.isFinite() && it >= 0.0 }
        }
        return MetricSampler.Snapshot(
            cpuPercent = null,
            downBps = null,
            upBps = null,
            cpuSeries = values("cpu"),
            downSeries = values("down"),
            upSeries = values("up"),
            memorySeries = values("memory")
        )
    }

    fun load(file: File): MetricSampler.Snapshot = try {
        if (file.isFile) decode(file.readText()) else decode("")
    } catch (e: Exception) {
        decode("")
    }

    fun save(file: File, snapshot: MetricSampler.Snapshot) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(encode(snapshot))
            if (!tmp.renameTo(file)) {
                file.writeText(encode(snapshot))
                tmp.delete()
            }
        } catch (e: Exception) {
            // Persistence is a courtesy for the next paint;
            // failing to save never breaks the current one.
        }
    }
}
