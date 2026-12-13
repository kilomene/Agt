package com.novainc.agt.ram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RamRelieverEngineTest {

    private val minute = 60_000L
    private val now = 1_000_000_000L

    private fun load(
        id: String,
        memoryMb: Long? = 100L,
        unusedMinutes: Long = 60L,
        kind: LoadKind = LoadKind.DEPLOYMENT,
        protected: Boolean = false,
        state: LoadState = LoadState.RUNNING,
        coreLeg: CoreLeg? = null
    ) = DeploymentLoad(
        id = id,
        name = id,
        memoryBytes = memoryMb?.times(1024L * 1024L),
        lastActivityMs = now - unusedMinutes * minute,
        kind = kind,
        protectedByOwner = protected,
        state = state,
        coreLeg = coreLeg
    )

    private fun periodic() = ReliefRequest(
        trigger = ReliefTrigger.PERIODIC_IDLE, nowMs = now
    )

    @Test
    fun defaultsAreTheNamedConservativeValues() {
        val settings = RamReliefSettings()
        assertTrue(settings.autoEnabled)
        assertEquals(30L * minute, settings.idleWindowMs)
        assertEquals(10L * minute, settings.browserIdleWindowMs)
        assertEquals(5L * minute, settings.screenOffGraceMs)
        assertEquals(85, settings.pressureThresholdPercent)
        assertEquals(20, settings.maxShedPerPass)
        assertEquals(200, RamDefaults.MAX_LOG_ENTRIES)
    }

    @Test
    fun browserShedsBeforeLightAndHeavyLoads() {
        val engine = RamRelieverEngine()
        val plan = engine.plan(
            listOf(
                load("heavy", memoryMb = 900),
                load("light", memoryMb = 10),
                load("web", memoryMb = 50, kind = LoadKind.BROWSER)
            ),
            periodic()
        )
        assertEquals(listOf("web", "heavy", "light"), plan.candidateIds)
    }

    @Test
    fun heaviestFirstThenLongestUnusedThenId() {
        val engine = RamRelieverEngine()
        val ordered = engine.orderForShedding(
            listOf(
                load("b_same", memoryMb = 100, unusedMinutes = 90),
                load("a_same", memoryMb = 100, unusedMinutes = 90),
                load("older", memoryMb = 100, unusedMinutes = 300),
                load("heaviest", memoryMb = 500, unusedMinutes = 31)
            ),
            now
        ).map { it.id }
        assertEquals(
            listOf("heaviest", "older", "a_same", "b_same"), ordered
        )
    }

    @Test
    fun orderIsDeterministicAcrossInputShuffles() {
        val engine = RamRelieverEngine()
        val loads = listOf(
            load("one", memoryMb = 100),
            load("two", memoryMb = 100),
            load("three", memoryMb = 100, kind = LoadKind.BROWSER),
            load("four", memoryMb = 300)
        )
        val first = engine.orderForShedding(loads, now).map { it.id }
        val second = engine.orderForShedding(
            loads.reversed(), now
        ).map { it.id }
        assertEquals(first, second)
    }

    @Test
    fun unknownMemorySortsBehindKnownInItsTier() {
        val engine = RamRelieverEngine()
        val ordered = engine.orderForShedding(
            listOf(
                load("unknown", memoryMb = null, unusedMinutes = 999),
                load("known", memoryMb = 1, unusedMinutes = 31)
            ),
            now
        ).map { it.id }
        assertEquals(listOf("known", "unknown"), ordered)
    }

    @Test
    fun idleWindowRespectedForPlainLoads() {
        val engine = RamRelieverEngine()
        val plan = engine.plan(
            listOf(
                load("fresh", unusedMinutes = 29),
                load("stale", unusedMinutes = 30)
            ),
            periodic()
        )
        assertEquals(listOf("stale"), plan.candidateIds)
        assertEquals(
            SkipReason.NOT_IDLE,
            plan.skipped.first { it.loadId == "fresh" }.reason
        )
    }

    @Test
    fun browserIdleWindowIsShorter() {
        val engine = RamRelieverEngine()
        val plan = engine.plan(
            listOf(
                load("web", unusedMinutes = 10, kind = LoadKind.BROWSER),
                load("plain", unusedMinutes = 10)
            ),
            periodic()
        )
        assertEquals(listOf("web"), plan.candidateIds)
    }

    @Test
    fun browserFlagAloneCountsAsBrowser() {
        val engine = RamRelieverEngine()
        val flagged = load("flagged", unusedMinutes = 10)
            .copy(browser = true)
        val plan = engine.plan(listOf(flagged), periodic())
        assertEquals(listOf("flagged"), plan.candidateIds)
        assertEquals(1, plan.candidates.first().browserTier)
    }

    @Test
    fun protectedLoadsNeverShedUnderAnyTrigger() {
        val engine = RamRelieverEngine()
        val loads = listOf(
            load("mine", protected = true, unusedMinutes = 999),
            load("marked", unusedMinutes = 999)
        )
        val manual = engine.plan(
            loads,
            ReliefRequest(ReliefTrigger.MANUAL, now),
            protectedIds = setOf("marked")
        )
        assertTrue(manual.candidates.isEmpty())
        assertTrue(
            manual.skipped.all { it.reason == SkipReason.PROTECTED }
        )
        val critical = engine.plan(
            loads,
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                trimLevel = RamTrimLevels.COMPLETE
            ),
            protectedIds = setOf("marked")
        )
        assertTrue(critical.candidates.isEmpty())
    }

    @Test
    fun everyCoreLegNeverSheds() {
        val engine = RamRelieverEngine()
        val byField = CoreLeg.values().map { leg ->
            load("leg_" + leg.name, unusedMinutes = 999, coreLeg = leg)
        }
        val byId = CoreLegs.ids.map { id ->
            load(id, unusedMinutes = 999)
        }
        val plan = engine.plan(
            byField + byId,
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertTrue(plan.candidates.isEmpty())
        assertTrue(
            plan.skipped.all { it.reason == SkipReason.CORE_LEG }
        )
        assertEquals(CoreLeg.values().size * 2, plan.skipped.size)
    }

    @Test
    fun coreLegIdMatchingIgnoresCaseAndSpace() {
        assertTrue(CoreLegs.isCoreLegId(" Core:Tunnel "))
        assertEquals(CoreLeg.DESK, CoreLegs.legForId("core:desk"))
        assertNull(CoreLegs.legForId("core:unknown"))
        assertFalse(CoreLegs.isCoreLegId("my_tunnel"))
    }

    @Test
    fun restingAndWakingLoadsAreNotShedAgain() {
        val engine = RamRelieverEngine()
        val plan = engine.plan(
            listOf(
                load("resting", state = LoadState.RESTING),
                load("waking", state = LoadState.WAKING),
                load("shedding", state = LoadState.SHEDDING)
            ),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertTrue(plan.candidates.isEmpty())
        assertTrue(
            plan.skipped.all { it.reason == SkipReason.NOT_RUNNING }
        )
    }

    @Test
    fun manualPassForcesPastIdleWindow() {
        val engine = RamRelieverEngine()
        val plan = engine.plan(
            listOf(load("busy", unusedMinutes = 0)),
            ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(listOf("busy"), plan.candidateIds)
        assertTrue(plan.trimOwnCaches)
        assertTrue(plan.releaseOwnBuffers)
        assertTrue(plan.requestGc)
    }

    @Test
    fun gentleManualPassRespectsIdleWindow() {
        val engine = RamRelieverEngine()
        val plan = engine.plan(
            listOf(load("busy", unusedMinutes = 0)),
            ReliefRequest(ReliefTrigger.MANUAL, now, force = false)
        )
        assertTrue(plan.candidates.isEmpty())
    }

    @Test
    fun autoOffBlocksAutoTriggersButNotManual() {
        val engine = RamRelieverEngine(
            RamReliefSettings(autoEnabled = false)
        )
        val loads = listOf(load("stale", unusedMinutes = 999))
        val periodicPlan = engine.plan(loads, periodic())
        assertEquals(SkipReason.AUTO_DISABLED, periodicPlan.blockedReason)
        assertTrue(periodicPlan.candidates.isEmpty())
        assertFalse(periodicPlan.trimOwnCaches)
        val pressurePlan = engine.plan(
            loads,
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                trimLevel = RamTrimLevels.COMPLETE
            )
        )
        assertEquals(SkipReason.AUTO_DISABLED, pressurePlan.blockedReason)
        val manualPlan = engine.plan(
            loads, ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(listOf("stale"), manualPlan.candidateIds)
    }

    @Test
    fun screenOffNeedsTheGraceFirst() {
        val engine = RamRelieverEngine()
        val loads = listOf(load("quiet", unusedMinutes = 60))
        val early = engine.plan(
            loads,
            ReliefRequest(
                ReliefTrigger.SCREEN_OFF, now,
                screenOffSinceMs = now - 4L * minute
            )
        )
        assertEquals(SkipReason.SCREEN_OFF_GRACE, early.blockedReason)
        val noStamp = engine.plan(
            loads, ReliefRequest(ReliefTrigger.SCREEN_OFF, now)
        )
        assertEquals(SkipReason.SCREEN_OFF_GRACE, noStamp.blockedReason)
        val ripe = engine.plan(
            loads,
            ReliefRequest(
                ReliefTrigger.SCREEN_OFF, now,
                screenOffSinceMs = now - 5L * minute
            )
        )
        assertEquals(listOf("quiet"), ripe.candidateIds)
        assertTrue(ripe.trimOwnCaches)
        assertFalse(ripe.requestGc)
    }

    @Test
    fun screenOffSparesLoadsActiveSinceTheScreenWentDark() {
        val engine = RamRelieverEngine()
        val plan = engine.plan(
            listOf(
                load("active", unusedMinutes = 2),
                load("quiet", unusedMinutes = 6)
            ),
            ReliefRequest(
                ReliefTrigger.SCREEN_OFF, now,
                screenOffSinceMs = now - 30L * minute
            )
        )
        assertEquals(listOf("quiet"), plan.candidateIds)
    }

    @Test
    fun trimLevelsMapToPressureBands() {
        assertEquals(
            PressureLevel.NONE, RamTrimLevels.pressureFor(null)
        )
        assertEquals(
            PressureLevel.NONE, RamTrimLevels.pressureFor(0)
        )
        assertEquals(
            PressureLevel.LIGHT,
            RamTrimLevels.pressureFor(RamTrimLevels.RUNNING_MODERATE)
        )
        assertEquals(
            PressureLevel.MODERATE,
            RamTrimLevels.pressureFor(RamTrimLevels.RUNNING_LOW)
        )
        assertEquals(
            PressureLevel.CRITICAL,
            RamTrimLevels.pressureFor(RamTrimLevels.RUNNING_CRITICAL)
        )
        assertEquals(
            PressureLevel.LIGHT,
            RamTrimLevels.pressureFor(RamTrimLevels.UI_HIDDEN)
        )
        assertEquals(
            PressureLevel.MODERATE,
            RamTrimLevels.pressureFor(RamTrimLevels.BACKGROUND)
        )
        assertEquals(
            PressureLevel.SEVERE,
            RamTrimLevels.pressureFor(RamTrimLevels.MODERATE)
        )
        assertEquals(
            PressureLevel.CRITICAL,
            RamTrimLevels.pressureFor(RamTrimLevels.COMPLETE)
        )
        assertEquals(
            PressureLevel.CRITICAL, RamTrimLevels.pressureFor(500)
        )
    }

    @Test
    fun pressureWithoutEvidenceIsBlockedAndNamed() {
        val engine = RamRelieverEngine()
        val plan = engine.plan(
            listOf(load("stale", unusedMinutes = 999)),
            ReliefRequest(ReliefTrigger.MEMORY_PRESSURE, now)
        )
        assertEquals(SkipReason.PRESSURE_NO_EVIDENCE, plan.blockedReason)
    }

    @Test
    fun pressureBelowThresholdIsBlockedAndNamed() {
        val engine = RamRelieverEngine()
        val plan = engine.plan(
            listOf(load("stale", unusedMinutes = 999)),
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                usedMemoryPercent = 40
            )
        )
        assertEquals(
            SkipReason.PRESSURE_BELOW_THRESHOLD, plan.blockedReason
        )
    }

    @Test
    fun lightPressureKeepsTheFullIdleWindow() {
        val engine = RamRelieverEngine()
        val plan = engine.plan(
            listOf(
                load("warm", unusedMinutes = 20),
                load("cold", unusedMinutes = 31)
            ),
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                trimLevel = RamTrimLevels.UI_HIDDEN
            )
        )
        assertEquals(PressureLevel.LIGHT, plan.pressureLevel)
        assertEquals(listOf("cold"), plan.candidateIds)
        assertTrue(plan.trimOwnCaches)
        assertFalse(plan.requestGc)
    }

    @Test
    fun moderatePressureHalvesTheIdleWindow() {
        val engine = RamRelieverEngine()
        val plan = engine.plan(
            listOf(
                load("warm", unusedMinutes = 14),
                load("cool", unusedMinutes = 15)
            ),
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                trimLevel = RamTrimLevels.BACKGROUND
            )
        )
        assertEquals(listOf("cool"), plan.candidateIds)
    }

    @Test
    fun severePressureNeedsOnlyFiveQuietMinutes() {
        val engine = RamRelieverEngine()
        val plan = engine.plan(
            listOf(
                load("active", unusedMinutes = 4),
                load("quiet", unusedMinutes = 5)
            ),
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                trimLevel = RamTrimLevels.MODERATE
            )
        )
        assertEquals(PressureLevel.SEVERE, plan.pressureLevel)
        assertEquals(listOf("quiet"), plan.candidateIds)
        assertTrue(plan.requestGc)
    }

    @Test
    fun criticalPressureShedsEvenActiveUnprotectedLoads() {
        val engine = RamRelieverEngine()
        val plan = engine.plan(
            listOf(load("active", unusedMinutes = 0)),
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                trimLevel = RamTrimLevels.COMPLETE
            )
        )
        assertEquals(listOf("active"), plan.candidateIds)
    }

    @Test
    fun usedPercentGradesPressureAgainstTheThreshold() {
        val engine = RamRelieverEngine()
        fun level(percent: Int) = engine.pressureLevelFor(
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                usedMemoryPercent = percent
            )
        )
        assertEquals(PressureLevel.NONE, level(74))
        assertEquals(PressureLevel.MODERATE, level(75))
        assertEquals(PressureLevel.SEVERE, level(85))
        assertEquals(PressureLevel.CRITICAL, level(95))
        assertEquals(PressureLevel.CRITICAL, level(100))
    }

    @Test
    fun passCapBoundsOnePassAndNamesTheRest() {
        val engine = RamRelieverEngine(
            RamReliefSettings(maxShedPerPass = 2)
        )
        val plan = engine.plan(
            listOf(
                load("a", memoryMb = 300),
                load("b", memoryMb = 200),
                load("c", memoryMb = 100)
            ),
            periodic()
        )
        assertEquals(listOf("a", "b"), plan.candidateIds)
        assertEquals(
            SkipReason.PASS_CAP_REACHED,
            plan.skipped.first { it.loadId == "c" }.reason
        )
    }

    @Test
    fun failedStopIsNotRetriedByGentlePasses() {
        val engine = RamRelieverEngine()
        val loads = listOf(
            load("stuck", state = LoadState.SHED_FAILED),
            load("refused", state = LoadState.SHED_REFUSED)
        )
        val gentle = engine.plan(loads, periodic())
        assertTrue(gentle.candidates.isEmpty())
        assertTrue(
            gentle.skipped.all {
                it.reason == SkipReason.SHED_PREVIOUSLY_FAILED
            }
        )
        val manual = engine.plan(
            loads, ReliefRequest(ReliefTrigger.MANUAL, now)
        )
        assertEquals(2, manual.candidates.size)
        val severe = engine.plan(
            loads,
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                trimLevel = RamTrimLevels.MODERATE
            )
        )
        assertEquals(2, severe.candidates.size)
    }

    @Test
    fun activitySignalsRefreshIdlenessFromAnySource() {
        val stale = load("app", unusedMinutes = 120)
        val source = object : ActivitySignalsSource {
            override fun signalsFor(loadId: String) =
                ActivitySignals(lastTerminalMs = now - minute)
        }
        val merged = ActivityMerger.merge(listOf(stale), source)
        assertEquals(now - minute, merged.first().lastActivityMs)
        val plan = RamRelieverEngine().plan(merged, periodic())
        assertTrue(plan.candidates.isEmpty())
    }

    @Test
    fun activitySignalsTakeTheNewestStamp() {
        val signals = ActivitySignals(
            lastRequestMs = 100L,
            lastTerminalMs = 300L,
            lastOwnerMs = 200L
        )
        assertEquals(300L, signals.latestMs())
        assertNull(ActivitySignals().latestMs())
    }

    @Test
    fun futureActivityStampReadsAsZeroUnused() {
        val skewed = load("skewed").copy(lastActivityMs = now + 999999L)
        assertEquals(0L, skewed.unusedMs(now))
        val plan = RamRelieverEngine().plan(listOf(skewed), periodic())
        assertTrue(plan.candidates.isEmpty())
    }

    @Test
    fun invalidSettingsAndLoadsAreRejected() {
        assertRejected { RamReliefSettings(idleWindowMs = 0L) }
        assertRejected { RamReliefSettings(browserIdleWindowMs = 0L) }
        assertRejected { RamReliefSettings(screenOffGraceMs = 0L - 1L) }
        assertRejected {
            RamReliefSettings(pressureThresholdPercent = 0)
        }
        assertRejected {
            RamReliefSettings(pressureThresholdPercent = 101)
        }
        assertRejected { RamReliefSettings(maxShedPerPass = 0) }
        assertRejected { load(" ").copy(id = " ") }
        assertRejected {
            DeploymentLoad(
                id = "x", name = "x", memoryBytes = 0L - 5L,
                lastActivityMs = now
            )
        }
        assertRejected {
            ReliefRequest(
                ReliefTrigger.MEMORY_PRESSURE, now,
                usedMemoryPercent = 101
            )
        }
    }

    @Test
    fun normalizedSettingsClampStoredNonsense() {
        val settings = RamReliefSettings.normalized(
            autoEnabled = false,
            idleWindowMs = 1L,
            browserIdleWindowMs = Long.MAX_VALUE,
            screenOffGraceMs = 0L - 50L,
            pressureThresholdPercent = 500,
            maxShedPerPass = 99999
        )
        assertFalse(settings.autoEnabled)
        assertEquals(minute, settings.idleWindowMs)
        assertEquals(0L, settings.screenOffGraceMs)
        assertEquals(100, settings.pressureThresholdPercent)
        assertEquals(200, settings.maxShedPerPass)
    }

    @Test
    fun candidateReasonNamesUnusedMinutes() {
        val plan = RamRelieverEngine().plan(
            listOf(load("web", unusedMinutes = 45,
                kind = LoadKind.BROWSER)),
            periodic()
        )
        val reason = plan.candidates.first().reason
        assertTrue(reason.contains("browser"))
        assertTrue(reason.contains("45"))
        assertEquals(45L * minute, plan.candidates.first().unusedMs)
    }

    @Test
    fun coreDesktopNeverClassifiesAsBrowser() {
        assertEquals(
            LoadKind.DEPLOYMENT,
            LoadClassifier.kindOf("xfce phoenix", "", "agt-xfce start")
        )
        assertEquals(
            LoadKind.WATCH_BRIDGE,
            LoadClassifier.kindOf("xview gate", "", "gate.py")
        )
        assertEquals(
            LoadKind.WATCH_BRIDGE,
            LoadClassifier.kindOf("watch gate", "", "gate.py")
        )
        assertEquals(
            LoadKind.BROWSER,
            LoadClassifier.kindOf("browser work", "", "agt-browser")
        )
    }

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("expected rejection")
        } catch (expected: IllegalArgumentException) {
            // Named rejection is the point of this helper.
        }
    }
}
