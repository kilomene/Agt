package com.novainc.agt.installs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Service installation progress (deploy platform, item 20):
 * stage transitions land with their timestamps, a percent
 * exists only where a real denominator exists (bytes against
 * a known total, or completed steps against the declared
 * step count), a failed install records its failed stage and
 * the reason, the store persists and reads back, a record a
 * new process finds still running is closed as interrupted,
 * and the job's result body lists live installs first.
 */
class InstallProgressTest {

    private fun begun(
        stages: List<String> = InstallProgress.ADDON_STAGES,
        now: Long = 1_000L
    ): InstallRecord = InstallProgress.beginRecord(
        "inst-1", InstallProgress.KIND_ADDON, "https://x/pkg.zip", "pkg.zip",
        stages, "phoenix", now
    )

    // ---- stage transitions -------------------------------------

    @Test fun beginDeclaresEveryStagePendingAndCountsTheSteps() {
        val r = begun()
        assertEquals(InstallProgress.STATUS_RUNNING, InstallProgress.storedStatus(r))
        assertEquals(4, r.totalSteps)
        assertEquals(
            InstallProgress.ADDON_STAGES,
            InstallProgress.storedStages(r).map { it.name }
        )
        assertTrue(
            InstallProgress.storedStages(r).all {
                InstallProgress.storedStageStatus(it) == InstallProgress.STAGE_PENDING
            }
        )
    }

    @Test fun stageTransitionsCarryTheirTimestamps() {
        var r = begun()
        r = InstallProgress.withStageStart(r, "download", 1_100L)
        val active = InstallProgress.storedStages(r).first { it.name == "download" }
        assertEquals(InstallProgress.STAGE_ACTIVE, InstallProgress.storedStageStatus(active))
        assertEquals(1_100L, active.startedAt)
        r = InstallProgress.withStageDone(r, "download", 1_900L)
        val done = InstallProgress.storedStages(r).first { it.name == "download" }
        assertEquals(InstallProgress.STAGE_DONE, InstallProgress.storedStageStatus(done))
        assertEquals(1_900L, done.endedAt)
        assertEquals(1_900L, r.updatedAt)
    }

    @Test fun finishClosesTheRecordAndAnyActiveStage() {
        var r = begun()
        r = InstallProgress.withStageStart(r, "download", 1_100L)
        r = InstallProgress.withFinished(r, 2_000L)
        assertEquals(InstallProgress.STATUS_DONE, InstallProgress.storedStatus(r))
        assertEquals(2_000L, r.finishedAt)
        assertEquals(
            InstallProgress.STAGE_DONE,
            InstallProgress.storedStageStatus(
                InstallProgress.storedStages(r).first { it.name == "download" }
            )
        )
        assertEquals(100, InstallProgress.percentOf(r))
    }

    @Test fun undeclaredStagesAreIgnoredSoTheDenominatorCannotStretch() {
        val r = begun()
        val after = InstallProgress.withStageStart(r, "teleport", 1_100L)
        assertEquals(r, after)
        assertEquals(4, InstallProgress.storedStages(after).size)
    }

    @Test fun transitionsOnAClosedRecordAreIgnored() {
        var r = begun()
        r = InstallProgress.withFinished(r, 2_000L)
        val after = InstallProgress.withStageStart(r, "unpack", 3_000L)
        assertEquals(r, after)
    }

    // ---- the percent rule ---------------------------------------

    @Test fun noPercentExistsWithoutARealDenominator() {
        // No declared steps and no byte totals: no percent,
        // and the JSON carries no percent field at all.
        val r = begun(stages = emptyList())
        assertNull(r.totalSteps)
        assertNull(InstallProgress.percentOf(r))
        assertFalse(InstallProgress.recordToJson(r).has("percent"))
    }

    @Test fun stepPercentCountsCompletedStagesAgainstTheDeclaredCount() {
        var r = begun()
        assertEquals(0, InstallProgress.percentOf(r))
        r = InstallProgress.withStageDone(r, "download", 1_500L)
        assertEquals(25, InstallProgress.percentOf(r))
        r = InstallProgress.withStageDone(r, "unpack", 1_600L)
        assertEquals(50, InstallProgress.percentOf(r))
    }

    /** A record carrying stages but no declared step count:
     * the shape a file written before totalSteps existed
     * reads back as. Its only honest denominator is a
     * stage's byte total. */
    private fun legacyByteRecord(): InstallRecord = InstallRecord(
        id = "inst-x", kind = InstallProgress.KIND_ADDON,
        target = "pkg", label = "pkg",
        stages = listOf(InstallStage(name = "download"))
    )

    @Test fun bytePercentExistsOnlyAgainstAKnownTotal() {
        var r = legacyByteRecord()
        // No byte total yet: no percent anywhere.
        assertNull(InstallProgress.percentOf(r))
        r = InstallProgress.withStageBytes(r, "download", 250L, 1_000L, 1_200L)
        val stage = InstallProgress.storedStages(r).first { it.name == "download" }
        assertEquals(25, InstallProgress.stagePercent(stage))
        assertEquals(25, InstallProgress.percentOf(r))
        // The stage JSON carries the percent and both counts.
        val json = InstallProgress.stageToJson(stage)
        assertEquals(25, json.get("percent").asInt)
        assertEquals(250L, json.get("bytesDone").asLong)
        assertEquals(1_000L, json.get("bytesTotal").asLong)
    }

    @Test fun unknownByteTotalKeepsTheBytesAndClaimsNoPercent() {
        var r = legacyByteRecord()
        r = InstallProgress.withStageBytes(r, "download", 500L, -1L, 1_200L)
        val stage = InstallProgress.storedStages(r).first { it.name == "download" }
        assertEquals(500L, stage.bytesDone)
        assertNull(stage.bytesTotal)
        assertNull(InstallProgress.stagePercent(stage))
        assertNull(InstallProgress.percentOf(r))
    }

    @Test fun bytePercentIsBounded() {
        var r = legacyByteRecord()
        r = InstallProgress.withStageBytes(r, "download", 2_000L, 1_000L, 1_200L)
        val stage = InstallProgress.storedStages(r).first { it.name == "download" }
        assertEquals(100, InstallProgress.stagePercent(stage))
    }

    // ---- failure recording ---------------------------------------

    @Test fun failureRecordsTheStageAndTheReason() {
        var r = begun()
        r = InstallProgress.withStageStart(r, "download", 1_100L)
        r = InstallProgress.withStageDone(r, "download", 1_500L)
        r = InstallProgress.withStageStart(r, "unpack", 1_600L)
        r = InstallProgress.withFailed(r, "unpack", "package did not unpack: bad zip", 1_700L)
        assertEquals(InstallProgress.STATUS_FAILED, InstallProgress.storedStatus(r))
        assertEquals("unpack", r.failureStage)
        assertEquals("package did not unpack: bad zip", r.failureReason)
        assertEquals(1_700L, r.finishedAt)
        val stage = InstallProgress.storedStages(r).first { it.name == "unpack" }
        assertEquals(InstallProgress.STAGE_FAILED, InstallProgress.storedStageStatus(stage))
        // The JSON carries the failure fields only on failure.
        val json = InstallProgress.recordToJson(r)
        assertEquals("unpack", json.get("failureStage").asString)
        assertTrue(json.get("failureReason").asString.contains("bad zip"))
    }

    @Test fun failureWithoutAStageNameLandsOnTheActiveStage() {
        var r = begun()
        r = InstallProgress.withStageStart(r, "validate", 1_100L)
        r = InstallProgress.withFailed(r, "", "boom", 1_200L)
        assertEquals("validate", r.failureStage)
    }

    // ---- the store ------------------------------------------------

    private fun tempStore(): Pair<InstallProgressStore, File> {
        val dir = Files.createTempDirectory("install-progress").toFile()
        val file = File(dir, "install-progress.json")
        return InstallProgressStore(file) to file
    }

    @Test fun storeRoundTripsAFullInstall() {
        val (store, file) = tempStore()
        val id = store.begin(
            InstallProgress.KIND_RUNTIME, "node", "node",
            InstallProgress.RUNTIME_STAGES, "phoenix"
        )
        assertTrue(id.isNotEmpty())
        store.stageStart(id, "download")
        store.stageDone(id, "download")
        store.stageStart(id, "verify")
        store.finish(id)
        val read = store.get(id)
        assertEquals(InstallProgress.STATUS_DONE, read?.let { InstallProgress.storedStatus(it) })
        assertEquals(100, read?.let { InstallProgress.percentOf(it) })
        assertTrue(file.exists())
        // A fresh store over the same file reads the record
        // back exactly.
        val reopened = InstallProgressStore(file)
        assertEquals(1, reopened.list().size)
        assertEquals(id, reopened.list().first().id)
    }

    @Test fun storeRecordsAFailedInstallWithItsStageAndReason() {
        val (store, _) = tempStore()
        val id = store.begin(
            InstallProgress.KIND_GIT_DEPLOY, "dep-1", "app",
            InstallProgress.GIT_CREATE_STAGES, "phoenix"
        )
        store.stageStart(id, "download")
        store.fail(id, "download", "Git download HTTP 404")
        val read = store.get(id)
        assertEquals(InstallProgress.STATUS_FAILED, read?.let { InstallProgress.storedStatus(it) })
        assertEquals("download", read?.failureStage)
        assertEquals("Git download HTTP 404", read?.failureReason)
    }

    @Test fun aRecordFoundRunningIsClosedAsInterrupted() {
        val (store, file) = tempStore()
        val id = store.begin(
            InstallProgress.KIND_ADDON, "https://x/pkg.zip", "pkg.zip",
            InstallProgress.ADDON_STAGES, "phoenix"
        )
        store.stageStart(id, "download")
        // A new process opens the store: the install that was
        // running when the old one ended is not live anymore.
        val reopened = InstallProgressStore(file)
        val read = reopened.get(id)
        assertEquals(InstallProgress.STATUS_FAILED, read?.let { InstallProgress.storedStatus(it) })
        assertEquals(InstallProgress.INTERRUPTED_REASON, read?.failureReason)
        assertEquals("download", read?.failureStage)
    }

    @Test fun retentionKeepsLiveInstallsAndCapsHistory() {
        val (store, _) = tempStore()
        val live = store.begin(
            InstallProgress.KIND_ADDON, "https://x/live.zip", "live.zip",
            InstallProgress.ADDON_STAGES, "phoenix"
        )
        repeat(InstallProgress.MAX_RECORDS + 10) { i ->
            val id = store.begin(
                InstallProgress.KIND_RUNTIME, "node", "node",
                InstallProgress.RUNTIME_STAGES, "phoenix"
            )
            store.finish(id)
        }
        val list = store.list()
        assertTrue(list.size <= InstallProgress.MAX_RECORDS)
        assertTrue(list.any { it.id == live })
        assertEquals(
            InstallProgress.STATUS_RUNNING,
            InstallProgress.storedStatus(list.first { it.id == live })
        )
    }

    @Test fun damagedStoreFileReadsAsNoInstalls() {
        val dir = Files.createTempDirectory("install-progress-bad").toFile()
        val file = File(dir, "install-progress.json")
        file.writeText("{not json")
        val store = InstallProgressStore(file)
        assertTrue(store.list().isEmpty())
    }

    // ---- the progress job read -------------------------------------

    @Test fun jobResultListsLiveInstallsFirstWithHonestPercents() {
        val (store, _) = tempStore()
        val done = store.begin(
            InstallProgress.KIND_RUNTIME, "node", "node",
            InstallProgress.RUNTIME_STAGES, "phoenix"
        )
        store.finish(done)
        val live = store.begin(
            InstallProgress.KIND_ADDON, "https://x/pkg.zip", "pkg.zip",
            InstallProgress.ADDON_STAGES, "phoenix"
        )
        store.stageDone(live, "download")
        val json = InstallProgress.resultJson(store.list())
        assertEquals(1, json.get("running").asInt)
        val installs = json.getAsJsonArray("installs")
        assertEquals(2, installs.size())
        val first = installs[0].asJsonObject
        assertEquals(live, first.get("id").asString)
        assertEquals(InstallProgress.STATUS_RUNNING, first.get("status").asString)
        // One of four declared stages done: the step percent.
        assertEquals(25, first.get("percent").asInt)
        val second = installs[1].asJsonObject
        assertEquals(done, second.get("id").asString)
        assertEquals(100, second.get("percent").asInt)
    }
}
