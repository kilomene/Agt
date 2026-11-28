package com.novainc.agt.features

import java.io.File
import java.io.FileOutputStream

/**
 * Exit Watch enablement (P2.3). Decided semantics, 2026-11-28:
 * the exit-watch feature switch controls collection, local
 * persistence and telemetry together. There is no mode in which
 * exits are silently collected or persisted while the feature
 * appears off.
 *
 * The active spec lives in memory in FeatureHost, but the exit
 * recorder runs from AgtService.onCreate, before the runtime and
 * its spec exist. The bridge is this persisted flag: the runtime
 * rewrites it from the active spec whenever a spec is loaded at
 * startup or accepted from the network, and the service reads it
 * before deciding whether the recorder may run at all.
 *
 * The flag defaults to DISABLED: a missing or unparsable file
 * means the feature has never been enabled by a spec on this
 * install, so nothing is collected. Once a spec enables the
 * feature, the flag is written true; a later spec that disables
 * or removes the feature writes false, and from the next service
 * start on, collection and persistence stop entirely. Records
 * already on disk are left untouched (they were collected while
 * the feature was on); the exit.info capability and telemetry
 * stay gated on the live spec as before.
 */
object ExitWatchGate {

    /** The feature id whose visibility enables Exit Watch. */
    const val FEATURE_ID = "exit-watch"

    /** True when [spec] enables the exit-watch feature: present
     * in the spec and visible (not disabled, not hidden). */
    fun enabledFor(spec: ValidatedSpec?): Boolean =
        spec?.visibleFeatures?.any { it.id == FEATURE_ID } == true
}

/**
 * The persisted enablement flag, rooted at one directory (the
 * app's files dir in production). Written with the same
 * tmp, sync, rename pattern as the exit report itself, so a
 * crash can never leave a half-written flag: the reader sees the
 * old value or the new one, and anything unparsable reads as
 * disabled.
 */
class ExitWatchEnablementStore(private val dir: File) {

    private val flagFile: File get() = File(dir, FLAG_FILE)

    /** The last known enablement. False when never written. */
    fun read(): Boolean = try {
        flagFile.isFile && flagFile.readText(Charsets.UTF_8).trim() == "1"
    } catch (e: Exception) {
        false
    }

    /** Persist [enabled] atomically. */
    fun write(enabled: Boolean) {
        if (!dir.exists()) dir.mkdirs()
        val tmp = File(dir, FLAG_FILE + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write((if (enabled) "1" else "0").toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(flagFile)) {
            tmp.delete()
            throw IllegalStateException("rename failed for $FLAG_FILE")
        }
    }

    companion object {
        const val FLAG_FILE = "exit-watch-enabled.txt"
    }
}
