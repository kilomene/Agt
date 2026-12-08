package com.novainc.agt.installs

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.novainc.agt.addons.AddonManifest
import com.novainc.agt.core.Deployment
import com.novainc.agt.deploy.DeployTriggers
import com.novainc.agt.deploy.DeploymentEngine
import com.novainc.agt.deploy.GitRemote
import com.novainc.agt.deploy.GitRepoRef
import com.novainc.agt.runtimes.InstalledRuntime

/**
 * Update all (deploy platform, item 21): one walk over
 * everything installed on the phone (add-ons, runtimes, git
 * deployments) that brings each item current where the
 * device itself can prove an update exists, and says plainly
 * why for every item it cannot.
 *
 * Every decision is made from on device information only:
 *
 * - An add-on updates when the on device candidate registry
 *   (AddonCandidates: files/addons/candidates.json, a file
 *   the addon registry's directory carries beside the
 *   registry itself) names a version newer than the installed
 *   record's, with the package URL and its sha256 pin. The
 *   update is the existing install path, pin verified as
 *   always. No candidate, or a candidate whose package
 *   fields are incomplete, is not checkable: no door on the
 *   phone today writes candidates, so until one does, every
 *   add-on honestly reports not checkable rather than
 *   pretending a check happened somewhere else.
 * - A runtime updates only when its install record carries
 *   the source it came from: the payload at that recorded
 *   source is fetched and hashed, and only a landed hash
 *   that differs from the recorded pin is an update, which
 *   then installs through the existing path with the landed
 *   hash as its pin. (The original pin arrived in a main
 *   signed job and update_all is itself main gated; the
 *   recorded source is the trust the update stands on, and
 *   the manager still probes the staged payload before the
 *   swap, exactly as a fresh install.) A record with no
 *   source is not checkable, never "updated".
 * - A git deployment updates when its recorded upstream
 *   head has moved, through the same head read and the same
 *   redeploy path the auto deploy watcher uses (item 4),
 *   restoring its prior run state. A deployment with no
 *   recorded head takes the watcher's first sighting rule:
 *   the fetched head becomes the baseline and the item is
 *   already current. An unreadable upstream is not
 *   checkable. Template and bundle deployments are not
 *   walked: they have no upstream to move.
 *
 * Every item ends with exactly one honest outcome: updated,
 * already current, not checkable (with the reason), or
 * failed (with the reason). One item's failure never stops
 * the rest of the walk. Storage and effects ride lambdas,
 * the GitAutoDeployWatcher pattern, so the decision logic is
 * exercised directly in tests; the runtime wires the real
 * stores, the real head fetcher and the real install paths.
 */

/** One add-on update candidate, as the on device candidate
 * registry carries it: the version it would install, where
 * the package lives, and the sha256 pin the install must
 * verify against. */
data class AddonCandidate(
    val version: String,
    val url: String,
    val sha256: String
)

object AddonCandidates {

    /**
     * Read the candidate registry's text:
     * {"addons": [{"id", "version", "url", "sha256"}, ...]}.
     * A missing, empty or damaged file reads as no
     * candidates; an entry missing any field is skipped, so
     * one bad entry cannot hide or poison the rest.
     */
    fun parse(text: String): Map<String, AddonCandidate> {
        if (text.isBlank()) return emptyMap()
        val root = try {
            Gson().fromJson(text, JsonObject::class.java)
        } catch (e: Exception) {
            return emptyMap()
        } ?: return emptyMap()
        val arr = root.get("addons")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return emptyMap()
        val out = LinkedHashMap<String, AddonCandidate>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            val id = str(obj, "id")
            val version = str(obj, "version")
            val url = str(obj, "url")
            val sha256 = str(obj, "sha256")
            if (id.isBlank()) continue
            out[id] = AddonCandidate(version, url, sha256)
        }
        return out
    }

    private fun str(obj: JsonObject, key: String): String {
        val el = obj.get(key) ?: return ""
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
            el.asString
        } else {
            ""
        }
    }
}

/**
 * Dotted version comparison for add-on versions ("0.1.13",
 * "1.2", "2.0.1-beta"): segment by segment, numerically when
 * both segments are numbers, lexically otherwise, a missing
 * segment reading as zero (or empty). Deliberately small: it
 * orders the version strings the add-on system actually
 * carries, and anything it cannot order numerically it
 * orders the same way every time.
 */
object VersionCompare {

    fun compare(a: String, b: String): Int {
        val pa = a.trim().split('.', '-')
        val pb = b.trim().split('.', '-')
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val sa = pa.getOrElse(i) { "" }
            val sb = pb.getOrElse(i) { "" }
            // A missing segment reads as zero, so "1.2" and
            // "1.2.0" order as equals.
            val na = if (sa.isEmpty()) 0L else sa.toLongOrNull()
            val nb = if (sb.isEmpty()) 0L else sb.toLongOrNull()
            // Numeric only when both sides are numbers; any
            // other pairing (a named segment, an empty one)
            // compares as strings, deterministically.
            val c = if (na != null && nb != null) {
                na.compareTo(nb)
            } else {
                sa.compareTo(sb)
            }
            if (c != 0) return c
        }
        return 0
    }

    fun isNewer(candidate: String, installed: String): Boolean =
        compare(candidate, installed) > 0
}

/** One walked item's outcome: what it is, how the walk
 * ended for it, and the reason whenever the outcome needs
 * one (always for not checkable and failed). */
data class UpdateItemResult(
    val type: String,
    val name: String,
    val outcome: String,
    val reason: String = "",
    val detail: String = ""
)

data class UpdateAllReport(val items: List<UpdateItemResult>) {
    fun count(outcome: String): Int = items.count { it.outcome == outcome }
}

object UpdateAll {

    // Item types, as the job result names them.
    const val TYPE_ADDON = "addon"
    const val TYPE_RUNTIME = "runtime"
    const val TYPE_DEPLOYMENT = "deployment"

    // The four honest outcomes.
    const val UPDATED = "updated"
    const val CURRENT = "already current"
    const val NOT_CHECKABLE = "not checkable"
    const val FAILED = "failed"

    /** The update_all job's result body: the full per item
     * list, with the outcome counts the feed summary reads. */
    fun resultJson(report: UpdateAllReport): JsonObject {
        val arr = JsonArray()
        for (item in report.items) {
            val obj = JsonObject()
            obj.addProperty("type", item.type)
            obj.addProperty("name", item.name)
            obj.addProperty("outcome", item.outcome)
            if (item.reason.isNotEmpty()) obj.addProperty("reason", item.reason)
            if (item.detail.isNotEmpty()) obj.addProperty("detail", item.detail)
            arr.add(obj)
        }
        val obj = JsonObject()
        obj.add("items", arr)
        obj.addProperty("updated", report.count(UPDATED))
        obj.addProperty("alreadyCurrent", report.count(CURRENT))
        obj.addProperty("notCheckable", report.count(NOT_CHECKABLE))
        obj.addProperty("failed", report.count(FAILED))
        return obj
    }
}

class UpdateAllService(
    private val loadAddons: () -> List<AddonManifest.Installed>,
    private val addonCandidate: (addonId: String) -> AddonCandidate?,
    private val installAddon: (
        url: String, sha256: String, installedBy: String
    ) -> AddonManifest.Installed,
    private val loadRuntimes: () -> List<InstalledRuntime>,
    /** Fetch one runtime payload and return the sha256 of
     * what landed; throws on a transport failure. */
    private val fetchRuntimePayload: (url: String) -> String,
    private val installRuntime: (
        name: String, url: String, sha256: String, installedBy: String
    ) -> InstalledRuntime,
    private val loadDeployments: () -> List<Deployment>,
    private val saveDeployments: (List<Deployment>) -> Unit,
    private val fetchHead: suspend (GitRepoRef) -> String?,
    private val redeployGit: suspend (deployment: Deployment, startAfter: Boolean) -> Unit,
    private val wasRunning: (Deployment) -> Boolean = { false },
    private val noteLog: (deploymentId: String, line: String) -> Unit =
        { _, _ -> }
) {

    /**
     * The whole walk, in the walk's fixed order: add-ons,
     * then runtimes, then git deployments. [source] is the
     * verified signer the updates are attributed to (the
     * runtime install records and add-on registry carry it,
     * as the install jobs stamp their own signer). One item
     * throwing anywhere in its processing fails that item
     * alone, with the reason, and the walk goes on.
     */
    suspend fun runAll(
        source: String, now: Long = System.currentTimeMillis()
    ): UpdateAllReport {
        val items = mutableListOf<UpdateItemResult>()
        for (inst in loadAddons()) {
            items += guard(UpdateAll.TYPE_ADDON, inst.manifest.id) {
                updateAddon(inst, source)
            }
        }
        for (rec in loadRuntimes()) {
            items += guard(UpdateAll.TYPE_RUNTIME, rec.name) {
                updateRuntime(rec, source)
            }
        }
        for (d in loadDeployments()) {
            if (d.deletedAt != null || d.kind != "git") continue
            items += guard(UpdateAll.TYPE_DEPLOYMENT, d.name) {
                updateDeployment(d, now)
            }
        }
        return UpdateAllReport(items)
    }

    private inline fun guard(
        type: String, name: String, f: () -> UpdateItemResult
    ): UpdateItemResult {
        return try {
            f()
        } catch (e: Exception) {
            UpdateItemResult(
                type, name, UpdateAll.FAILED,
                reason = e.message ?: "update failed"
            )
        }
    }

    private fun updateAddon(
        inst: AddonManifest.Installed, source: String
    ): UpdateItemResult {
        val id = inst.manifest.id
        val candidate = addonCandidate(id)
            ?: return UpdateItemResult(
                UpdateAll.TYPE_ADDON, id, UpdateAll.NOT_CHECKABLE,
                reason = "no update candidate for this add-on on this device"
            )
        if (candidate.version.isBlank() || candidate.url.isBlank() ||
            candidate.sha256.isBlank()
        ) {
            return UpdateItemResult(
                UpdateAll.TYPE_ADDON, id, UpdateAll.NOT_CHECKABLE,
                reason = "the update candidate for this add-on is incomplete"
            )
        }
        if (!VersionCompare.isNewer(candidate.version, inst.manifest.version)) {
            return UpdateItemResult(
                UpdateAll.TYPE_ADDON, id, UpdateAll.CURRENT,
                detail = "version ${inst.manifest.version}"
            )
        }
        val installed = installAddon(candidate.url, candidate.sha256, source)
        return UpdateItemResult(
            UpdateAll.TYPE_ADDON, id, UpdateAll.UPDATED,
            detail = "version ${installed.manifest.version}"
        )
    }

    private fun updateRuntime(
        rec: InstalledRuntime, source: String
    ): UpdateItemResult {
        if (rec.sourceUrl.isBlank()) {
            return UpdateItemResult(
                UpdateAll.TYPE_RUNTIME, rec.name, UpdateAll.NOT_CHECKABLE,
                reason = "the install record carries no source"
            )
        }
        val landed = fetchRuntimePayload(rec.sourceUrl)
        if (landed.equals(rec.sha256.trim(), ignoreCase = true)) {
            return UpdateItemResult(
                UpdateAll.TYPE_RUNTIME, rec.name, UpdateAll.CURRENT,
                detail = "version ${rec.version}"
            )
        }
        val installed = installRuntime(rec.name, rec.sourceUrl, landed, source)
        return UpdateItemResult(
            UpdateAll.TYPE_RUNTIME, rec.name, UpdateAll.UPDATED,
            detail = "version ${installed.version}"
        )
    }

    private suspend fun updateDeployment(
        d: Deployment, now: Long
    ): UpdateItemResult {
        val ref = GitRemote.parse(d.source)
            ?: return UpdateItemResult(
                UpdateAll.TYPE_DEPLOYMENT, d.name, UpdateAll.NOT_CHECKABLE,
                reason = "the source is not a GitHub or GitLab repo"
            )
        val head = try {
            fetchHead(ref)
        } catch (e: Exception) {
            null
        } ?: return UpdateItemResult(
            UpdateAll.TYPE_DEPLOYMENT, d.name, UpdateAll.NOT_CHECKABLE,
            reason = "the upstream head could not be read"
        )
        val recorded = DeploymentEngine.storedGitHead(d)
        if (recorded.isEmpty()) {
            // First sighting, the watcher's rule: the fetched
            // head becomes the baseline and nothing redeploys.
            mergeSave(d.id) { it.copy(gitHead = head, lastGitCheckAt = now) }
            return UpdateItemResult(
                UpdateAll.TYPE_DEPLOYMENT, d.name, UpdateAll.CURRENT,
                detail = "baseline recorded"
            )
        }
        if (head == recorded) {
            mergeSave(d.id) { it.copy(lastGitCheckAt = now) }
            return UpdateItemResult(
                UpdateAll.TYPE_DEPLOYMENT, d.name, UpdateAll.CURRENT
            )
        }
        redeployGit(d, wasRunning(d))
        mergeSave(d.id) { fresh ->
            DeployTriggers.recordTrigger(
                fresh.copy(lastGitCheckAt = now),
                DeployTriggers.SOURCE_UPDATE_ALL, now, head
            )
        }
        noteLog(d.id, "redeployed by ${DeployTriggers.SOURCE_UPDATE_ALL}")
        return UpdateItemResult(
            UpdateAll.TYPE_DEPLOYMENT, d.name, UpdateAll.UPDATED,
            detail = "head $head"
        )
    }

    /** Persist trigger fields onto a deployment's freshest
     * stored row, the watcher's merge discipline: only the
     * fields this walk owns are copied, so a status or any
     * other field another component wrote mid walk survives. */
    private fun mergeSave(
        deploymentId: String, f: (Deployment) -> Deployment
    ) {
        val fresh = loadDeployments().toMutableList()
        val i = fresh.indexOfFirst { it.id == deploymentId }
        if (i < 0) return
        val updated = f(fresh[i])
        fresh[i] = fresh[i].copy(
            gitHead = updated.gitHead,
            lastGitCheckAt = updated.lastGitCheckAt,
            lastTriggerSource = updated.lastTriggerSource,
            lastTriggerAt = updated.lastTriggerAt
        )
        saveDeployments(fresh)
    }
}
