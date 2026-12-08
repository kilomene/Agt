package com.novainc.agt.installs

import com.novainc.agt.addons.AddonManifest
import com.novainc.agt.core.Deployment
import com.novainc.agt.deploy.GitRepoRef
import com.novainc.agt.runtimes.InstalledRuntime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Update all (deploy platform, item 21): every decision is
 * made from on device information only. An add-on updates
 * when the on device candidate registry carries a newer
 * version of its package; a git deployment updates when its
 * recorded head has moved; a runtime updates only when its
 * install record carries the source it came from, and a
 * runtime without one is not checkable with that reason,
 * never updated. One item failing never stops the rest, and
 * the report carries the full per item list.
 */
class UpdateAllTest {

    private val source = "phoenix"

    private fun installedAddon(
        id: String, version: String
    ): AddonManifest.Installed = AddonManifest.Installed(
        manifest = AddonManifest.Manifest(
            id = id, name = id, version = version, description = "",
            bin = listOf("bin/run")
        ),
        installedAt = 1L, installedBy = source
    )

    private fun installedRuntime(
        name: String, version: String, sourceUrl: String, sha256: String
    ) = InstalledRuntime(
        name = name, version = version, sourceUrl = sourceUrl,
        sha256 = sha256, installedAt = 1L, installedBy = source
    )

    private fun gitDeployment(id: String, head: String?) = Deployment(
        id = id, name = id, kind = "git",
        source = "https://github.com/o/$id",
        command = "run", workdir = "/root/deployments/$id",
        gitHead = head
    )

    /** A service over empty fakes, overridden per test. The
     * save seam records what it was handed, in order, so a
     * test can read the final stored rows. */
    private fun service(
        addons: List<AddonManifest.Installed> = emptyList(),
        candidates: Map<String, AddonCandidate> = emptyMap(),
        installAddon: (String, String, String) -> AddonManifest.Installed =
            { _, _, _ -> error("no addon install expected") },
        runtimes: List<InstalledRuntime> = emptyList(),
        fetchPayload: (String) -> String = { error("no fetch expected") },
        installRuntime: (String, String, String, String) -> InstalledRuntime =
            { _, _, _, _ -> error("no runtime install expected") },
        deployments: List<Deployment> = emptyList(),
        fetchHead: suspend (GitRepoRef) -> String? = { null },
        redeploy: suspend (Deployment, Boolean) -> Unit = { _, _ -> }
    ): Pair<UpdateAllService, MutableList<List<Deployment>>> {
        val saves = mutableListOf<List<Deployment>>()
        val svc = UpdateAllService(
            loadAddons = { addons },
            addonCandidate = { id -> candidates[id] },
            installAddon = installAddon,
            loadRuntimes = { runtimes },
            fetchRuntimePayload = fetchPayload,
            installRuntime = installRuntime,
            loadDeployments = { deployments },
            saveDeployments = { list -> saves.add(list) },
            fetchHead = fetchHead,
            redeployGit = redeploy,
            wasRunning = { false },
            noteLog = { _, _ -> }
        )
        return svc to saves
    }

    private fun run(svc: UpdateAllService): UpdateAllReport =
        runBlocking { svc.runAll(source, 5_000L) }

    private fun only(report: UpdateAllReport): UpdateItemResult {
        assertEquals(1, report.items.size)
        return report.items.first()
    }

    // ---- add-ons ------------------------------------------------

    @Test fun addonWithoutACandidateIsNotCheckable() {
        val (svc, _) = service(addons = listOf(installedAddon("xfce", "0.1.19")))
        val item = only(run(svc))
        assertEquals(UpdateAll.TYPE_ADDON, item.type)
        assertEquals(UpdateAll.NOT_CHECKABLE, item.outcome)
        assertTrue(item.reason.contains("no update candidate"))
    }

    @Test fun addonWithAnIncompleteCandidateIsNotCheckable() {
        val (svc, _) = service(
            addons = listOf(installedAddon("xfce", "0.1.19")),
            candidates = mapOf(
                "xfce" to AddonCandidate("0.1.20", "https://x/xfce.zip", "")
            )
        )
        val item = only(run(svc))
        assertEquals(UpdateAll.NOT_CHECKABLE, item.outcome)
        assertTrue(item.reason.contains("incomplete"))
    }

    @Test fun addonWithSameOrOlderCandidateIsAlreadyCurrent() {
        val (svc, _) = service(
            addons = listOf(installedAddon("xfce", "0.1.19")),
            candidates = mapOf(
                "xfce" to AddonCandidate("0.1.19", "https://x/xfce.zip", "aa")
            )
        )
        assertEquals(UpdateAll.CURRENT, only(run(svc)).outcome)
    }

    @Test fun addonWithNewerCandidateUpdatesThroughTheInstallPath() {
        var installedWith: Triple<String, String, String>? = null
        val (svc, _) = service(
            addons = listOf(installedAddon("xfce", "0.1.19")),
            candidates = mapOf(
                "xfce" to AddonCandidate("0.1.20", "https://x/xfce.zip", "beef")
            ),
            installAddon = { url, sha, by ->
                installedWith = Triple(url, sha, by)
                installedAddon("xfce", "0.1.20")
            }
        )
        val item = only(run(svc))
        assertEquals(UpdateAll.UPDATED, item.outcome)
        assertEquals("version 0.1.20", item.detail)
        assertEquals(Triple("https://x/xfce.zip", "beef", source), installedWith)
    }

    @Test fun addonInstallFailureFailsThatItemOnly() {
        val (svc, _) = service(
            addons = listOf(installedAddon("xfce", "0.1.19")),
            candidates = mapOf(
                "xfce" to AddonCandidate("0.1.20", "https://x/xfce.zip", "beef")
            ),
            installAddon = { _, _, _ ->
                throw IllegalStateException("sha256 pin mismatch")
            },
            runtimes = listOf(installedRuntime("node", "1", "", "aa"))
        )
        val report = run(svc)
        assertEquals(2, report.items.size)
        assertEquals(UpdateAll.FAILED, report.items[0].outcome)
        assertTrue(report.items[0].reason.contains("pin mismatch"))
        // The walk carried on to the runtime behind it.
        assertEquals(UpdateAll.NOT_CHECKABLE, report.items[1].outcome)
    }

    // ---- runtimes -----------------------------------------------

    @Test fun runtimeWithoutASourceIsNotCheckableWithThatReason() {
        val (svc, _) = service(
            runtimes = listOf(installedRuntime("node", "20.1", "", "aa"))
        )
        val item = only(run(svc))
        assertEquals(UpdateAll.TYPE_RUNTIME, item.type)
        assertEquals(UpdateAll.NOT_CHECKABLE, item.outcome)
        assertEquals("the install record carries no source", item.reason)
    }

    @Test fun runtimeWithAnUnchangedPayloadIsAlreadyCurrent() {
        val (svc, _) = service(
            runtimes = listOf(
                installedRuntime("node", "20.1", "https://x/node.zip", "aa11")
            ),
            fetchPayload = { "AA11" }
        )
        val item = only(run(svc))
        assertEquals(UpdateAll.CURRENT, item.outcome)
        assertEquals("version 20.1", item.detail)
    }

    @Test fun runtimeWithAMovedPayloadUpdatesPinnedToTheLandedHash() {
        var installCall: List<String>? = null
        val (svc, _) = service(
            runtimes = listOf(
                installedRuntime("node", "20.1", "https://x/node.zip", "aa11")
            ),
            fetchPayload = { "bb22" },
            installRuntime = { name, url, sha, by ->
                installCall = listOf(name, url, sha, by)
                installedRuntime(name, "20.2", url, sha)
            }
        )
        val item = only(run(svc))
        assertEquals(UpdateAll.UPDATED, item.outcome)
        assertEquals("version 20.2", item.detail)
        assertEquals(
            listOf("node", "https://x/node.zip", "bb22", source), installCall
        )
    }

    @Test fun runtimeFetchFailureFailsTheItem() {
        val (svc, _) = service(
            runtimes = listOf(
                installedRuntime("node", "20.1", "https://x/node.zip", "aa11")
            ),
            fetchPayload = { throw IllegalStateException("network is down") }
        )
        val item = only(run(svc))
        assertEquals(UpdateAll.FAILED, item.outcome)
        assertTrue(item.reason.contains("network is down"))
    }

    // ---- git deployments ------------------------------------------

    @Test fun gitDeploymentWithAnUnmovedHeadIsAlreadyCurrent() {
        val (svc, _) = service(
            deployments = listOf(gitDeployment("app", "abc123")),
            fetchHead = { "abc123" }
        )
        val item = only(run(svc))
        assertEquals(UpdateAll.TYPE_DEPLOYMENT, item.type)
        assertEquals(UpdateAll.CURRENT, item.outcome)
    }

    @Test fun gitDeploymentWithAMovedHeadRedeploysAndRecordsTheTrigger() {
        var redeployed: Pair<String, Boolean>? = null
        val (svc, saves) = service(
            deployments = listOf(gitDeployment("app", "abc123")),
            fetchHead = { "def456" },
            redeploy = { d, startAfter ->
                redeployed = d.id to startAfter
            }
        )
        val item = only(run(svc))
        assertEquals(UpdateAll.UPDATED, item.outcome)
        assertEquals("head def456", item.detail)
        assertEquals("app" to false, redeployed)
        // The new head and the update-all trigger are recorded
        // on the stored row.
        val row = saves.last().first { it.id == "app" }
        assertEquals("def456", row.gitHead)
        assertEquals("update-all", row.lastTriggerSource)
        assertEquals(5_000L, row.lastTriggerAt)
    }

    @Test fun gitDeploymentWithAnUnreadableHeadIsNotCheckable() {
        val (svc, _) = service(
            deployments = listOf(gitDeployment("app", "abc123")),
            fetchHead = { null }
        )
        val item = only(run(svc))
        assertEquals(UpdateAll.NOT_CHECKABLE, item.outcome)
        assertTrue(item.reason.contains("could not be read"))
    }

    @Test fun gitDeploymentWithoutARecordedHeadRecordsTheBaseline() {
        val (svc, saves) = service(
            deployments = listOf(gitDeployment("app", null)),
            fetchHead = { "abc123" }
        )
        val item = only(run(svc))
        // A first sighting sets the baseline, exactly as the
        // watcher rules it: nothing redeploys on a head the
        // deployment has never recorded.
        assertEquals(UpdateAll.CURRENT, item.outcome)
        assertEquals("baseline recorded", item.detail)
        assertEquals("abc123", saves.last().first { it.id == "app" }.gitHead)
    }

    @Test fun gitRedeployFailureFailsThatItemOnly() {
        val (svc, _) = service(
            deployments = listOf(
                gitDeployment("app", "abc123"), gitDeployment("web", "111")
            ),
            fetchHead = { ref ->
                if (ref.projectPath.contains("app")) "def456" else "111"
            },
            redeploy = { _, _ -> throw IllegalStateException("tree did not swap") }
        )
        val report = run(svc)
        assertEquals(2, report.items.size)
        assertEquals(UpdateAll.FAILED, report.items[0].outcome)
        assertTrue(report.items[0].reason.contains("did not swap"))
        assertEquals(UpdateAll.CURRENT, report.items[1].outcome)
    }

    @Test fun nonGitAndDeletedDeploymentsAreNotWalked() {
        val template = Deployment(
            id = "tpl", name = "tpl", kind = "template", source = "static",
            command = "run", workdir = "/root/deployments/tpl"
        )
        val deleted = gitDeployment("gone", "abc123").copy(deletedAt = 1L)
        val (svc, _) = service(deployments = listOf(template, deleted))
        assertTrue(run(svc).items.isEmpty())
    }

    // ---- the walk as a whole ---------------------------------------

    @Test fun theReportCarriesTheFullListAndTheOutcomeCounts() {
        val (svc, _) = service(
            addons = listOf(installedAddon("xfce", "0.1.19")),
            candidates = mapOf(
                "xfce" to AddonCandidate("0.1.20", "https://x/x.zip", "beef")
            ),
            installAddon = { _, _, _ -> installedAddon("xfce", "0.1.20") },
            runtimes = listOf(installedRuntime("node", "20.1", "", "aa")),
            deployments = listOf(gitDeployment("app", "abc123")),
            fetchHead = { "abc123" }
        )
        val report = run(svc)
        assertEquals(3, report.items.size)
        assertEquals(1, report.count(UpdateAll.UPDATED))
        assertEquals(1, report.count(UpdateAll.CURRENT))
        assertEquals(1, report.count(UpdateAll.NOT_CHECKABLE))
        assertEquals(0, report.count(UpdateAll.FAILED))
        val json = UpdateAll.resultJson(report)
        assertEquals(1, json.get("updated").asInt)
        assertEquals(1, json.get("alreadyCurrent").asInt)
        assertEquals(1, json.get("notCheckable").asInt)
        assertEquals(0, json.get("failed").asInt)
        assertEquals(3, json.getAsJsonArray("items").size())
    }

    // ---- the helpers ----------------------------------------------

    @Test fun versionComparisonOrdersDottedVersions() {
        assertTrue(VersionCompare.compare("0.1.20", "0.1.19") > 0)
        assertTrue(VersionCompare.compare("0.1.9", "0.1.19") < 0)
        assertEquals(0, VersionCompare.compare("1.2", "1.2.0"))
        assertEquals(0, VersionCompare.compare("2.0", "2.0"))
        assertTrue(VersionCompare.compare("2.0", "10.0") < 0)
    }

    @Test fun candidateRegistryParsesTolerantly() {
        val parsed = AddonCandidates.parse(
            """{"addons":[
              {"id":"xfce","version":"0.1.20","url":"https://x/x.zip","sha256":"beef"},
              {"id":"","version":"1","url":"u","sha256":"s"},
              {"id":"broken"}
            ]}"""
        )
        assertEquals("0.1.20", parsed["xfce"]?.version)
        // The entry with no id is skipped; the entry with an
        // id but no payload fields stays, and the walk rules
        // it not checkable as incomplete.
        assertEquals(2, parsed.size)
        assertEquals("", parsed["broken"]?.version)
        assertTrue(AddonCandidates.parse("{not json").isEmpty())
        assertTrue(AddonCandidates.parse("").isEmpty())
    }
}
