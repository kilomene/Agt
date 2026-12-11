package com.novainc.agt.ram

/**
 * Pure decision engine for the RAM reliever. Given loads, a
 * request, and settings, it produces a plan. It touches no
 * process, no file, and no Android API, so every rule here
 * unit tests on a plain JVM with fake loads.
 *
 * Shedding order, deterministic and total:
 * First, browsers before everything else, because a resting
 * browser frees the most and wakes cleanly. Second, within
 * a tier, heaviest memory first. Third, longest unused
 * first. Fourth, load id in plain string order, so two runs
 * over the same loads always agree. An unknown memory
 * reading sorts as zero, which puts it behind every known
 * reading in its tier and never invents a size for it.
 */

/** Pressure severity folded from Android trim evidence. */
enum class PressureLevel {
    NONE,
    LIGHT,
    MODERATE,
    SEVERE,
    CRITICAL
}

/**
 * Android facing trim constants and their mapping. The
 * values mirror the platform ComponentCallbacks2 trim
 * levels so the integrator can pass the raw level straight
 * through from onTrimMemory without translating it first.
 * Keeping the numbers here, instead of importing Android,
 * is what lets this file stay pure and unit tested.
 */
object RamTrimLevels {
    const val RUNNING_MODERATE: Int = 5
    const val RUNNING_LOW: Int = 10
    const val RUNNING_CRITICAL: Int = 15
    const val UI_HIDDEN: Int = 20
    const val BACKGROUND: Int = 40
    const val MODERATE: Int = 60
    const val COMPLETE: Int = 80

    /**
     * Maps a raw trim level to a pressure severity. The
     * running critical level outranks the higher numbered
     * background levels because the platform means it as
     * the sharper warning while the app is in use. Unknown
     * values fold to the nearest known band at or below
     * them, and anything past complete reads as critical.
     */
    fun pressureFor(trimLevel: Int?): PressureLevel {
        if (trimLevel == null) return PressureLevel.NONE
        return when {
            trimLevel >= COMPLETE -> PressureLevel.CRITICAL
            trimLevel >= MODERATE -> PressureLevel.SEVERE
            trimLevel >= BACKGROUND -> PressureLevel.MODERATE
            trimLevel >= UI_HIDDEN -> PressureLevel.LIGHT
            trimLevel >= RUNNING_CRITICAL -> PressureLevel.CRITICAL
            trimLevel >= RUNNING_LOW -> PressureLevel.MODERATE
            trimLevel >= RUNNING_MODERATE -> PressureLevel.LIGHT
            else -> PressureLevel.NONE
        }
    }
}

/** Why a load was left alone by a plan. */
enum class SkipReason {
    CORE_LEG,
    PROTECTED,
    NOT_RUNNING,
    NOT_IDLE,
    AUTO_DISABLED,
    SCREEN_OFF_GRACE,
    PRESSURE_BELOW_THRESHOLD,
    PRESSURE_NO_EVIDENCE,
    SHED_PREVIOUSLY_FAILED,
    PASS_CAP_REACHED
}

/** One load the plan will rest, with its ordering facts. */
data class ShedCandidate(
    val load: DeploymentLoad,
    val unusedMs: Long,
    val browserTier: Int,
    val reason: String
)

/** One load the plan leaves alone, with the reason named. */
data class SkippedLoad(
    val loadId: String,
    val reason: SkipReason,
    val unusedMs: Long
)

/**
 * The full decision for one pass. The cache, buffer, and gc
 * flags cover memory AGT owns itself, which is the part of
 * a pass that still helps when nothing is sheddable. The
 * blocked reason is set when the whole pass is refused,
 * for example auto relief switched off, and candidates is
 * empty in that case.
 */
data class ReliefPlan(
    val trigger: ReliefTrigger,
    val candidates: List<ShedCandidate>,
    val skipped: List<SkippedLoad>,
    val trimOwnCaches: Boolean,
    val releaseOwnBuffers: Boolean,
    val requestGc: Boolean,
    val pressureLevel: PressureLevel,
    val blockedReason: SkipReason? = null
) {
    val candidateIds: List<String>
        get() = candidates.map { it.load.id }
}

class RamRelieverEngine(
    val settings: RamReliefSettings = RamReliefSettings()
) {

    /**
     * Orders loads by the shedding rule alone, with no
     * eligibility filtering. Exposed so the integrator and
     * the tests can pin the order directly.
     */
    fun orderForShedding(
        loads: List<DeploymentLoad>,
        nowMs: Long
    ): List<DeploymentLoad> = loads.sortedWith(
        compareByDescending<DeploymentLoad> { if (it.isBrowser) 1 else 0 }
            .thenByDescending { it.orderingMemoryBytes }
            .thenByDescending { it.unusedMs(nowMs) }
            .thenBy { it.id }
    )

    /** Builds the plan for one request. Pure and total. */
    fun plan(
        loads: List<DeploymentLoad>,
        request: ReliefRequest,
        protectedIds: Set<String> = emptySet()
    ): ReliefPlan {
        val pressure = pressureLevelFor(request)
        val blocked = blockedReasonFor(request, pressure)
        if (blocked != null) {
            return ReliefPlan(
                trigger = request.trigger,
                candidates = emptyList(),
                skipped = loads.map {
                    SkippedLoad(it.id, blocked, it.unusedMs(request.nowMs))
                },
                trimOwnCaches = false,
                releaseOwnBuffers = false,
                requestGc = false,
                pressureLevel = pressure,
                blockedReason = blocked
            )
        }

        val skipped = mutableListOf<SkippedLoad>()
        val eligible = mutableListOf<DeploymentLoad>()
        for (load in loads) {
            val reason = skipReasonFor(load, request, pressure, protectedIds)
            if (reason == null) {
                eligible.add(load)
            } else {
                skipped.add(
                    SkippedLoad(
                        load.id, reason, load.unusedMs(request.nowMs)
                    )
                )
            }
        }

        val ordered = orderForShedding(eligible, request.nowMs)
        val taken = ordered.take(settings.maxShedPerPass)
        for (extra in ordered.drop(settings.maxShedPerPass)) {
            skipped.add(
                SkippedLoad(
                    extra.id,
                    SkipReason.PASS_CAP_REACHED,
                    extra.unusedMs(request.nowMs)
                )
            )
        }

        val ownMemoryWork = ownMemoryWorkFor(request, pressure)
        return ReliefPlan(
            trigger = request.trigger,
            candidates = taken.map { load ->
                ShedCandidate(
                    load = load,
                    unusedMs = load.unusedMs(request.nowMs),
                    browserTier = if (load.isBrowser) 1 else 0,
                    reason = candidateReason(load, request, pressure)
                )
            },
            skipped = skipped,
            trimOwnCaches = ownMemoryWork,
            releaseOwnBuffers = ownMemoryWork,
            requestGc = request.trigger == ReliefTrigger.MANUAL ||
                pressure == PressureLevel.SEVERE ||
                pressure == PressureLevel.CRITICAL,
            pressureLevel = pressure
        )
    }

    /**
     * Pressure severity for a request. Trim evidence and a
     * used memory percent both count. A percent at or above
     * the threshold reads as severe, and ten points above
     * the threshold reads as critical, so a host with no
     * trim callback still gets a graded response.
     */
    fun pressureLevelFor(request: ReliefRequest): PressureLevel {
        val fromTrim = RamTrimLevels.pressureFor(request.trimLevel)
        val percent = request.usedMemoryPercent
            ?: return fromTrim
        val fromPercent = when {
            percent >= settings.pressureThresholdPercent + 10 ->
                PressureLevel.CRITICAL
            percent >= settings.pressureThresholdPercent ->
                PressureLevel.SEVERE
            percent >= settings.pressureThresholdPercent - 10 ->
                PressureLevel.MODERATE
            else -> PressureLevel.NONE
        }
        return if (fromPercent.ordinal > fromTrim.ordinal) {
            fromPercent
        } else {
            fromTrim
        }
    }

    private fun blockedReasonFor(
        request: ReliefRequest,
        pressure: PressureLevel
    ): SkipReason? {
        if (request.trigger != ReliefTrigger.MANUAL &&
            !settings.autoEnabled
        ) {
            return SkipReason.AUTO_DISABLED
        }
        if (request.trigger == ReliefTrigger.SCREEN_OFF) {
            val since = request.screenOffSinceMs
                ?: return SkipReason.SCREEN_OFF_GRACE
            val darkMs = request.nowMs - since
            if (darkMs < settings.screenOffGraceMs) {
                return SkipReason.SCREEN_OFF_GRACE
            }
        }
        if (request.trigger == ReliefTrigger.MEMORY_PRESSURE) {
            if (request.trimLevel == null &&
                request.usedMemoryPercent == null
            ) {
                return SkipReason.PRESSURE_NO_EVIDENCE
            }
            if (pressure == PressureLevel.NONE) {
                return SkipReason.PRESSURE_BELOW_THRESHOLD
            }
        }
        return null
    }

    private fun skipReasonFor(
        load: DeploymentLoad,
        request: ReliefRequest,
        pressure: PressureLevel,
        protectedIds: Set<String>
    ): SkipReason? {
        if (load.isCoreLeg) return SkipReason.CORE_LEG
        if (load.protectedByOwner || load.id in protectedIds) {
            return SkipReason.PROTECTED
        }
        when (load.state) {
            LoadState.RUNNING -> Unit
            LoadState.SHED_FAILED, LoadState.SHED_REFUSED -> {
                // A load that already refused or failed a stop
                // is not retried by gentle passes, which would
                // hammer it. A manual pass or sharp pressure
                // may try once more.
                val retry = request.trigger == ReliefTrigger.MANUAL ||
                    pressure == PressureLevel.SEVERE ||
                    pressure == PressureLevel.CRITICAL
                if (!retry) return SkipReason.SHED_PREVIOUSLY_FAILED
            }
            else -> return SkipReason.NOT_RUNNING
        }
        val needed = idleNeededMs(load, request, pressure)
        if (load.unusedMs(request.nowMs) < needed) {
            return SkipReason.NOT_IDLE
        }
        return null
    }

    /**
     * Unused time a load needs before this trigger rests it.
     * A forced pass needs none. A periodic pass needs the
     * full idle window, shorter for browsers. A screen off
     * pass, once the grace has passed, needs only the grace
     * worth of quiet, because the owner is away and every
     * rested load wakes on demand. Pressure grades down
     * from the full window at light, to half at moderate,
     * to five quiet minutes at severe, to none at critical.
     */
    fun idleNeededMs(
        load: DeploymentLoad,
        request: ReliefRequest,
        pressure: PressureLevel = pressureLevelFor(request)
    ): Long {
        if (request.force) return 0L
        val window = settings.idleWindowFor(load)
        return when (request.trigger) {
            ReliefTrigger.MANUAL -> window
            ReliefTrigger.PERIODIC_IDLE -> window
            ReliefTrigger.SCREEN_OFF ->
                minOf(window, settings.screenOffGraceMs)
            ReliefTrigger.MEMORY_PRESSURE -> when (pressure) {
                PressureLevel.NONE -> window
                PressureLevel.LIGHT -> window
                PressureLevel.MODERATE -> window / 2L
                PressureLevel.SEVERE ->
                    minOf(window, SEVERE_QUIET_MS)
                PressureLevel.CRITICAL -> 0L
            }
        }
    }

    private fun ownMemoryWorkFor(
        request: ReliefRequest,
        pressure: PressureLevel
    ): Boolean = when (request.trigger) {
        ReliefTrigger.MANUAL -> true
        ReliefTrigger.MEMORY_PRESSURE -> pressure != PressureLevel.NONE
        ReliefTrigger.SCREEN_OFF -> true
        ReliefTrigger.PERIODIC_IDLE -> false
    }

    private fun candidateReason(
        load: DeploymentLoad,
        request: ReliefRequest,
        pressure: PressureLevel
    ): String {
        val unusedMinutes = load.unusedMs(request.nowMs) / 60000L
        val kindWord = if (load.isBrowser) "browser" else "load"
        return when (request.trigger) {
            ReliefTrigger.MANUAL ->
                "manual pass rests $kindWord unused $unusedMinutes minutes"
            ReliefTrigger.PERIODIC_IDLE ->
                "idle $kindWord unused $unusedMinutes minutes"
            ReliefTrigger.SCREEN_OFF ->
                "screen off pass rests $kindWord unused " +
                    "$unusedMinutes minutes"
            ReliefTrigger.MEMORY_PRESSURE ->
                "pressure $pressure rests $kindWord unused " +
                    "$unusedMinutes minutes"
        }
    }

    companion object {
        /** Quiet time a severe pressure pass still respects. */
        const val SEVERE_QUIET_MS: Long = 5L * 60L * 1000L
    }
}
