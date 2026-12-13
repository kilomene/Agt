package com.novainc.agt.ram

/**
 * RAM reliever core models.
 *
 * Truth boundary, stated plainly so nobody oversells this
 * later. Without root, Android does not let AGT free memory
 * held by other apps or by system caches. Force in this
 * engine therefore applies inside the AGT identity only.
 * That means idle deployments and their children, browsers
 * above all, watch bridges, stale shells, and the caches
 * and buffers AGT itself owns. Shedding rests a deployment.
 * It never deletes the deployment record, its files, or its
 * settings, and a rested deployment wakes on demand.
 *
 * This file is pure Kotlin with no Android imports so the
 * whole decision surface unit tests on a plain JVM.
 */

/**
 * Load classification from deployment words. A browser
 * deployment sheds first. The core desktop stack, XFCE,
 * the xview gate and the watch gate, never classifies as
 * a browser even though a browser may run inside the
 * desktop: shedding the desktop to free the browser
 * would take the owner session with it. Owner protection
 * still stands above every tier.
 */
object LoadClassifier {
    fun kindOf(name: String, kind: String, command: String): LoadKind {
        val text = (name + " " + kind + " " + command).lowercase()
        val coreDesktop = text.contains("xfce") ||
            text.contains("xview") ||
            text.contains("watch gate") ||
            text.contains("watch-gate")
        if (coreDesktop) {
            return if (text.contains("watch") || text.contains("xview")) {
                LoadKind.WATCH_BRIDGE
            } else {
                LoadKind.DEPLOYMENT
            }
        }
        return when {
            text.contains("chrom") || text.contains("browser") ||
                text.contains("playwright") ||
                text.contains("puppeteer") ||
                text.contains("selenium") -> LoadKind.BROWSER
            text.contains("watch") -> LoadKind.WATCH_BRIDGE
            text.contains("shell") -> LoadKind.SHELL
            else -> LoadKind.DEPLOYMENT
        }
    }

    fun isBrowser(name: String, kind: String, command: String): Boolean =
        kindOf(name, kind, command) == LoadKind.BROWSER
}

/** What kind of load a deployment carries. */
enum class LoadKind {
    BROWSER,
    WATCH_BRIDGE,
    SHELL,
    DEPLOYMENT,
    OTHER
}

/**
 * Lifecycle of one load as the reliever sees it. The failed
 * and refused states are named on purpose. A stop that
 * failed or was refused is never reported as memory freed.
 */
enum class LoadState {
    RUNNING,
    RESTING,
    WAKING,
    SHEDDING,
    SHED_FAILED,
    SHED_REFUSED
}

/**
 * Core legs of the host. These keep AGT reachable and alive,
 * so the reliever never sheds them under any trigger,
 * including a manual force pass and critical pressure.
 */
enum class CoreLeg {
    APP_PROCESS,
    TUNNEL,
    DASHBOARD,
    INTAKE,
    DESK,
    FIREBASE,
    FOREGROUND_SERVICE,
    SERVICE_SHELL
}

object CoreLegs {
    /**
     * Stable ids the integrator uses for core legs. A load
     * whose id matches one of these is treated as a core leg
     * even when its coreLeg field was left unset, so a wiring
     * slip cannot make the tunnel sheddable.
     */
    val ids: Set<String> = setOf(
        "core:app_process",
        "core:tunnel",
        "core:dashboard",
        "core:intake",
        "core:desk",
        "core:firebase",
        "core:foreground_service",
        "core:service_shell"
    )

    /**
     * Resolves a leg from an id or a plain name. Matching
     * forgives case, surrounding space, underscores, and a
     * missing core prefix, and it knows the plain alias
     * agt for the app process. Forgiving matching
     * only ever spares a load. A deployment that happens to
     * carry a core name is left alone, which is the safe
     * direction when the alternative is shedding the desk.
     */
    fun legForId(id: String): CoreLeg? {
        var key = id.trim().lowercase()
        if (key.startsWith("core:")) {
            key = key.removePrefix("core:")
        }
        key = key.replace('_', ' ').trim()
        return when (key) {
            "agt", "app process" -> CoreLeg.APP_PROCESS
            "tunnel" -> CoreLeg.TUNNEL
            "dashboard" -> CoreLeg.DASHBOARD
            "intake" -> CoreLeg.INTAKE
            "desk" -> CoreLeg.DESK
            "firebase" -> CoreLeg.FIREBASE
            "foreground service" -> CoreLeg.FOREGROUND_SERVICE
            "service shell" -> CoreLeg.SERVICE_SHELL
            else -> null
        }
    }

    fun isCoreLegId(id: String): Boolean = legForId(id) != null
}

/**
 * One unit of load the reliever may rest.
 *
 * memoryBytes is nullable because the integrator may not
 * have a trustworthy reading for every child process. An
 * unknown reading sorts as zero for ordering and is never
 * turned into a claimed saving. Only measured before and
 * after readings produce a diff, and that lives in the
 * runner result, not here.
 *
 * lastActivityMs is the newest of the last request, the
 * last terminal touch, and the last owner interaction. The
 * ActivitySignals type below carries those three stamps and
 * folds them into this one value.
 */
data class DeploymentLoad(
    val id: String,
    val name: String,
    val memoryBytes: Long? = null,
    val lastActivityMs: Long,
    val kind: LoadKind = LoadKind.DEPLOYMENT,
    val browser: Boolean = kind == LoadKind.BROWSER,
    val protectedByOwner: Boolean = false,
    val state: LoadState = LoadState.RUNNING,
    val coreLeg: CoreLeg? = null
) {
    init {
        require(id.isNotBlank()) { "load id must not be blank" }
        require(name.isNotBlank()) { "load name must not be blank" }
        require(memoryBytes == null || memoryBytes >= 0L) {
            "memoryBytes must not be negative"
        }
    }

    /**
     * True when this load is a core leg by field, by id, or
     * by a plain core name. Name matching is a second wall
     * for a wiring slip that labels the tunnel as a plain
     * deployment. It only ever spares a load.
     */
    val isCoreLeg: Boolean
        get() = coreLeg != null ||
            CoreLegs.isCoreLegId(id) ||
            CoreLegs.isCoreLegId(name)

    /** The leg this load serves, resolved from field, id, or name. */
    val resolvedCoreLeg: CoreLeg?
        get() = coreLeg
            ?: CoreLegs.legForId(id)
            ?: CoreLegs.legForId(name)

    /** Browsers shed first, so kind and flag both count. */
    val isBrowser: Boolean
        get() = browser || kind == LoadKind.BROWSER

    /** Memory used only for ordering. Unknown sorts as zero. */
    val orderingMemoryBytes: Long
        get() = memoryBytes ?: 0L

    /**
     * How long this load has gone unused at nowMs. A stamp
     * from the future, which clock skew can produce, reads
     * as zero unused rather than a negative duration.
     */
    fun unusedMs(nowMs: Long): Long =
        if (nowMs <= lastActivityMs) 0L else nowMs - lastActivityMs
}

/**
 * The three activity stamps that decide idleness. A load is
 * idle only when no request arrived, no terminal was
 * touched, and the owner did not interact with it inside
 * the idle window. Any one stamp refreshes the load.
 */
data class ActivitySignals(
    val lastRequestMs: Long? = null,
    val lastTerminalMs: Long? = null,
    val lastOwnerMs: Long? = null
) {
    /** Newest stamp present, or null when none was recorded. */
    fun latestMs(): Long? =
        listOfNotNull(lastRequestMs, lastTerminalMs, lastOwnerMs)
            .maxOrNull()
}

/** Seam the integrator backs with real activity tracking. */
interface ActivitySignalsSource {
    fun signalsFor(loadId: String): ActivitySignals?
}

/**
 * Folds activity signals into loads. The merged stamp is
 * the newest of the load stamp and every signal stamp, so
 * fresh activity from any source protects the load. A load
 * with no signals keeps its own stamp untouched.
 */
object ActivityMerger {
    fun merge(
        loads: List<DeploymentLoad>,
        source: ActivitySignalsSource
    ): List<DeploymentLoad> = loads.map { load ->
        val latest = source.signalsFor(load.id)?.latestMs()
        if (latest == null || latest <= load.lastActivityMs) {
            load
        } else {
            load.copy(lastActivityMs = latest)
        }
    }
}

/** Named conservative defaults, in one place to audit. */
object RamDefaults {
    /** Auto relief ships on. The owner asked for automatic. */
    const val AUTO_ENABLED: Boolean = true

    /** Thirty minutes unused before a periodic pass rests a load. */
    const val IDLE_WINDOW_MS: Long = 30L * 60L * 1000L

    /** Browsers are the heaviest idle load, so ten minutes. */
    const val BROWSER_IDLE_WINDOW_MS: Long = 10L * 60L * 1000L

    /** Screen dark for five minutes before a screen off pass. */
    const val SCREEN_OFF_GRACE_MS: Long = 5L * 60L * 1000L

    /** Used memory percent at or above which pressure acts. */
    const val PRESSURE_THRESHOLD_PERCENT: Int = 85

    /** Cap per pass so one pass stays bounded and reviewable. */
    const val MAX_SHED_PER_PASS: Int = 20

    /** Relief log keeps this many newest entries. */
    const val MAX_LOG_ENTRIES: Int = 200

    /**
     * Headroom under the pressure threshold before pressure
     * counts as eased between sheds. Five points keeps the
     * reliever from flapping at the threshold line while
     * still stopping soon after real relief lands.
     */
    const val PRESSURE_EASED_MARGIN_PERCENT: Int = 5

    /**
     * Long quiet window after an aborted run trips the
     * circuit breaker. Twelve hours holds automatic relief
     * through a full waking stretch, so a core leg that
     * worsened under shedding is not retried by the clock
     * alone. A clean manual run clears the breaker sooner.
     */
    const val BREAKER_QUIET_WINDOW_MS: Long =
        12L * 60L * 60L * 1000L
}

/**
 * Owner facing settings for the reliever. Construction
 * rejects nonsense values loudly instead of silently
 * clamping them, because a silently changed idle window is
 * exactly the kind of surprise this feature must not have.
 * The normalized function exists for values read back from
 * storage, where clamping beats crashing the host.
 */
data class RamReliefSettings(
    val autoEnabled: Boolean = RamDefaults.AUTO_ENABLED,
    val idleWindowMs: Long = RamDefaults.IDLE_WINDOW_MS,
    val browserIdleWindowMs: Long = RamDefaults.BROWSER_IDLE_WINDOW_MS,
    val screenOffGraceMs: Long = RamDefaults.SCREEN_OFF_GRACE_MS,
    val pressureThresholdPercent: Int =
        RamDefaults.PRESSURE_THRESHOLD_PERCENT,
    val maxShedPerPass: Int = RamDefaults.MAX_SHED_PER_PASS
) {
    init {
        require(idleWindowMs > 0L) { "idleWindowMs must be positive" }
        require(browserIdleWindowMs > 0L) {
            "browserIdleWindowMs must be positive"
        }
        require(screenOffGraceMs >= 0L) {
            "screenOffGraceMs must not be negative"
        }
        require(pressureThresholdPercent in 1..100) {
            "pressureThresholdPercent must sit within 1 to 100"
        }
        require(maxShedPerPass > 0) { "maxShedPerPass must be positive" }
    }

    /** Idle window that applies to one load. */
    fun idleWindowFor(load: DeploymentLoad): Long =
        if (load.isBrowser) browserIdleWindowMs else idleWindowMs

    companion object {
        /**
         * Clamps stored values into safe ranges. Used when
         * reading settings back from a file that a hand edit
         * or an older build may have left out of range.
         */
        fun normalized(
            autoEnabled: Boolean,
            idleWindowMs: Long,
            browserIdleWindowMs: Long,
            screenOffGraceMs: Long,
            pressureThresholdPercent: Int,
            maxShedPerPass: Int
        ): RamReliefSettings = RamReliefSettings(
            autoEnabled = autoEnabled,
            idleWindowMs = idleWindowMs.coerceIn(
                60L * 1000L, 24L * 60L * 60L * 1000L
            ),
            browserIdleWindowMs = browserIdleWindowMs.coerceIn(
                60L * 1000L, 24L * 60L * 60L * 1000L
            ),
            screenOffGraceMs = screenOffGraceMs.coerceIn(
                0L, 60L * 60L * 1000L
            ),
            pressureThresholdPercent =
                pressureThresholdPercent.coerceIn(1, 100),
            maxShedPerPass = maxShedPerPass.coerceIn(1, 200)
        )
    }
}

/** What asked for a relief pass. */
enum class ReliefTrigger {
    MANUAL,
    PERIODIC_IDLE,
    MEMORY_PRESSURE,
    SCREEN_OFF
}

/**
 * One request for a relief pass.
 *
 * force means shed every unprotected running load whatever
 * its idle time. A manual pass forces by default because
 * the owner pressing the button means free memory now. The
 * integrator can pass force as false for a gentle manual
 * pass that respects the idle window.
 *
 * usedMemoryPercent and trimLevel carry the pressure
 * evidence. Either one can justify a pressure pass. When
 * both are absent a pressure request has no evidence and
 * the plan says so instead of guessing.
 */
data class ReliefRequest(
    val trigger: ReliefTrigger,
    val nowMs: Long,
    val force: Boolean = trigger == ReliefTrigger.MANUAL,
    val screenOffSinceMs: Long? = null,
    val trimLevel: Int? = null,
    val usedMemoryPercent: Int? = null
) {
    init {
        require(
            usedMemoryPercent == null ||
                usedMemoryPercent in 0..100
        ) { "usedMemoryPercent must sit within 0 to 100" }
    }
}
