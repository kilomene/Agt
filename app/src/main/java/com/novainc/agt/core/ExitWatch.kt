package com.novainc.agt.core

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.google.gson.JsonArray
import com.novainc.agt.features.ExitInfoStore
import com.novainc.agt.features.ExitReasons
import com.novainc.agt.features.ExitRecord

/**
 * ExitWatch: the recorder behind the exit.info capability.
 *
 * At every service start, before any heavy init, it reads Android's
 * retained exit history for this package (ActivityManager
 * .getHistoricalProcessExitReasons, API 30+; an app may read its OWN
 * records with no root and no permission) and materializes the
 * records not seen before into the local exit report
 * (features/ExitInfoStore), mirroring one line per new death into
 * heartbeat.log. The FeatureHost capability exit.info reads that
 * report; the runtime's telemetry streams its newest records while
 * the Exit Watch feature is enabled by the active spec.
 *
 * Enablement semantics (P2.3, decided 2026-11-28): the exit-watch
 * feature switch controls collection, local persistence and
 * telemetry TOGETHER. When the feature is not enabled by the last
 * known spec state, this recorder does not run at all: no platform
 * history is collected, nothing is persisted, and no heartbeat
 * mirror line is written. AgtService consults the persisted
 * enablement flag (features/ExitWatchGate.kt) before calling
 * [run]; the runtime rewrites that flag whenever a spec is loaded
 * or accepted. Before any spec has ever enabled the feature, the
 * flag is absent and collection stays off. Telemetry keeps its own
 * gate on the live spec as defense in depth.
 *
 * Everything here fails closed: any error is swallowed, because
 * the recorder must never be the reason the host did not start.
 */
object ExitWatch {

    /** Collect and record any exits not seen before. Called once
     * from AgtService.onCreate, the earliest service hook. */
    fun run(context: Context) {
        try {
            val app = context.applicationContext
            val records = collect(app)
            if (records.isEmpty()) return
            val fresh = ExitInfoStore(app.filesDir).recordNew(records)
            for (r in fresh) {
                HeartbeatLog.append(app, ExitInfoStore.logLine(r))
            }
        } catch (e: Exception) {
            // Fail closed: a recorder failure is a missing report,
            // never a host that did not start.
        }
    }

    /** The newest recorded exits as a JSON array, for telemetry.
     * Read fresh from the report file on every call: the file is
     * small (capped at 200 lines) and is the source of truth, so a
     * missed upload self-heals on the next sync cycle. */
    fun recentJson(context: Context): JsonArray {
        val arr = JsonArray()
        try {
            val records = ExitInfoStore(context.applicationContext.filesDir)
                .readRecords().takeLast(10)
            for (r in records) arr.add(ExitInfoStore.toJson(r))
        } catch (e: Exception) {
        }
        return arr
    }

    /** The newest recorded exit's reason name, for the one-line
     * telemetry field. Null when nothing is on record. */
    fun lastReasonName(context: Context): String? = try {
        ExitInfoStore(context.applicationContext.filesDir).latest()?.reasonName
    } catch (e: Exception) {
        null
    }

    /** Read the platform's retained exit history for this package.
     * Empty before API 30 and on any platform failure. */
    private fun collect(context: Context): List<ExitRecord> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return try {
            val am = context.getSystemService(ActivityManager::class.java)
                ?: return emptyList()
            am.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                .map { info ->
                    ExitRecord(
                        timestampMs = info.timestamp,
                        reason = info.reason,
                        reasonName = ExitReasons.name(info.reason),
                        description = info.description,
                        processName = info.processName,
                        importance = info.importance,
                        signal = if (info.reason ==
                            ApplicationExitInfo.REASON_SIGNALED
                        ) info.status else null,
                        pssKb = if (Build.VERSION.SDK_INT >=
                            Build.VERSION_CODES.S
                        ) info.pss else null,
                        rssKb = if (Build.VERSION.SDK_INT >=
                            Build.VERSION_CODES.S
                        ) info.rss else null,
                        // P2.1: the pid identifies the process
                        // instance that died; dropping it made
                        // same-timestamp exits indistinguishable.
                        pid = info.pid
                    )
                }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
