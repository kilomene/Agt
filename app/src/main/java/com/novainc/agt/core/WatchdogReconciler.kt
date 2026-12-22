package com.novainc.agt.core

/**
 * Desired state heartbeat for deployments. The supervisor
 * watcher only heals a death it observes. This reconciler
 * compares what should be up with what is actually running
 * on every tick, so a missed death, a lost watcher, or a
 * service object that came back empty still heals. Pure
 * decisions here, real starts through the caller, so the
 * whole judgement is socket free and unit tested.
 */
object DesiredStatePolicy {
    /** Grace for a live watcher to do its own restart
     * before the reconciler steps in. Watcher backoff caps
     * at thirty seconds, so forty five never fights it. */
    const val WATCHER_GRACE_MS = 45_000L
    const val HEAL_FIRST_BACKOFF_MS = 30_000L
    const val HEAL_CAP_BACKOFF_MS = 300_000L
    const val CRASH_LOOP_HOLD_MS = 300_000L
    const val MAX_HEALS_PER_TICK = 3

    fun nextBackoffMs(currentMs: Long): Long =
        (currentMs * 2).coerceIn(
            HEAL_FIRST_BACKOFF_MS, HEAL_CAP_BACKOFF_MS
        )
}

data class WatchdogLoad(
    val id: String,
    val name: String,
    val status: String,
    val desiredRunning: Boolean,
    val autoRestart: Boolean,
    val deleted: Boolean,
    val ownerAdmitted: Boolean,
    val protectedByOwner: Boolean,
    val heavy: Boolean,
    val running: Boolean,
    val watcherActive: Boolean,
    val fastExits: Int,
    val batteryGuard: Boolean,
    val batteryGuardHolds: Boolean,
    val screenOn: Boolean,
    val charging: Boolean
) {
    /** Meant to be up: desired state says up, auto restart
     * on, owner still admitted, row still live. The
     * observed status never decides this. A failed start
     * can leave status stopped while desire stands, and
     * that deployment must heal, while a deliberate stop
     * or a reliever rest clears desire and is respected
     * whatever the status says. */
    val desired: Boolean
        get() = !deleted && autoRestart && ownerAdmitted &&
            desiredRunning
}

enum class WatchdogDecision {
    RUNNING,
    HEAL,
    WAIT_WATCHER,
    HELD_BATTERY,
    HELD_HEAVY_DARK,
    HELD_CRASH_LOOP,
    HELD_BACKOFF,
    NOT_DESIRED
}

data class WatchdogVerdict(
    val load: WatchdogLoad,
    val decision: WatchdogDecision,
    val reason: String
)

data class WatchdogState(
    val lastTickAtMs: Long = 0L,
    val tickCount: Long = 0L,
    val desiredCount: Int = 0,
    val runningCount: Int = 0,
    val missingNames: List<String> = emptyList(),
    val heldNames: List<String> = emptyList(),
    val lastHealName: String = "",
    val lastHealAtMs: Long = 0L,
    val watcherCount: Int = 0,
    val fleetPeers: Int = 0,
    val fleetOnline: Int = 0,
    val fleetQueued: Int = 0,
    val oomScoreAdj: Int? = null,
    val pinDetail: String = "",
    val pinnedCount: Int = 0,
    val memAvailableBytes: Long = 0L,
    val swapUsedBytes: Long = 0L,
    val browserCount: Int = 0,
    val browserBytes: Long = 0L,
    val lastDiedName: String = "",
    val lastDiedReason: String = "",
    val lastDiedAtMs: Long = 0L
)

class WatchdogReconciler {
    private class HealAccount {
        var firstMissingAtMs: Long = 0L
        var nextHealAtMs: Long = 0L
        var backoffMs: Long = DesiredStatePolicy.HEAL_FIRST_BACKOFF_MS
        var crashHoldUntilMs: Long = 0L
    }

    private val accounts = HashMap<String, HealAccount>()
    private var lastDiedName: String = ""
    private var lastDiedReason: String = ""
    private var lastDiedAtMs: Long = 0L

    @Volatile
    var state: WatchdogState = WatchdogState()
        private set

    /**
     * One heartbeat tick. Returns verdicts for every load.
     * The caller executes HEAL verdicts through the real
     * supervisor and reports each outcome back through
     * noteHealOutcome so backoff and truth stay honest.
     */
    @Synchronized
    fun tick(
        loads: List<WatchdogLoad>,
        nowMs: Long,
        fleetPeers: Int = 0,
        fleetOnline: Int = 0,
        fleetQueued: Int = 0,
        oomScoreAdj: Int? = null,
        pinDetail: String = "",
        pinnedCount: Int = 0,
        memory: MemoryGuard.MemoryTruth =
            MemoryGuard.MemoryTruth()
    ): List<WatchdogVerdict> {
        val verdicts = mutableListOf<WatchdogVerdict>()
        var heals = 0
        val liveIds = loads.map { it.id }.toSet()
        accounts.keys.retainAll(liveIds)
        for (load in loads) {
            val account = accounts.getOrPut(load.id) { HealAccount() }
            if (!load.desired) {
                account.firstMissingAtMs = 0L
                account.nextHealAtMs = 0L
                account.backoffMs =
                    DesiredStatePolicy.HEAL_FIRST_BACKOFF_MS
                account.crashHoldUntilMs = 0L
                verdicts.add(
                    WatchdogVerdict(
                        load, WatchdogDecision.NOT_DESIRED,
                        "not meant to be up"
                    )
                )
                continue
            }
            if (load.running) {
                account.firstMissingAtMs = 0L
                account.backoffMs =
                    DesiredStatePolicy.HEAL_FIRST_BACKOFF_MS
                account.crashHoldUntilMs = 0L
                verdicts.add(
                    WatchdogVerdict(
                        load, WatchdogDecision.RUNNING, "running"
                    )
                )
                continue
            }
            if (account.firstMissingAtMs == 0L) {
                account.firstMissingAtMs = nowMs
                lastDiedName = load.name
                lastDiedReason = "desired load not running"
                lastDiedAtMs = nowMs
            }
            val verdict = when {
                load.batteryGuard && load.batteryGuardHolds ->
                    WatchdogVerdict(
                        load, WatchdogDecision.HELD_BATTERY,
                        "battery guard holds the restart"
                    )
                load.fastExits >= 3 &&
                    nowMs < account.crashHoldUntilMs ->
                    WatchdogVerdict(
                        load, WatchdogDecision.HELD_CRASH_LOOP,
                        "crash loop hold, retrying later"
                    )
                load.heavy && !load.screenOn && !load.charging &&
                    !load.protectedByOwner ->
                    WatchdogVerdict(
                        load, WatchdogDecision.HELD_HEAVY_DARK,
                        "heavy load waits for screen light or charging"
                    )
                load.watcherActive &&
                    nowMs - account.firstMissingAtMs <
                    DesiredStatePolicy.WATCHER_GRACE_MS ->
                    WatchdogVerdict(
                        load, WatchdogDecision.WAIT_WATCHER,
                        "watcher owns this restart"
                    )
                nowMs < account.nextHealAtMs ->
                    WatchdogVerdict(
                        load, WatchdogDecision.HELD_BACKOFF,
                        "heal backoff"
                    )
                heals >= DesiredStatePolicy.MAX_HEALS_PER_TICK ->
                    WatchdogVerdict(
                        load, WatchdogDecision.HELD_BACKOFF,
                        "heal budget for this tick is spent"
                    )
                else -> {
                    heals += 1
                    WatchdogVerdict(
                        load, WatchdogDecision.HEAL,
                        if (load.watcherActive) {
                            "watcher missed this death"
                        } else {
                            "no live watcher, desired state heal"
                        }
                    )
                }
            }
            verdicts.add(verdict)
        }
        val desired = loads.filter { it.desired }
        state = state.copy(
            lastTickAtMs = nowMs,
            tickCount = state.tickCount + 1,
            desiredCount = desired.size,
            runningCount = desired.count { it.running },
            missingNames = verdicts.filter {
                it.load.desired && !it.load.running
            }.map { it.load.name },
            heldNames = verdicts.filter {
                it.decision.name.startsWith("HELD") ||
                    it.decision == WatchdogDecision.WAIT_WATCHER
            }.map { it.load.name + ": " + it.reason },
            watcherCount = loads.count { it.watcherActive },
            fleetPeers = fleetPeers,
            fleetOnline = fleetOnline,
            fleetQueued = fleetQueued,
            oomScoreAdj = oomScoreAdj,
            pinDetail = pinDetail,
            pinnedCount = pinnedCount,
            memAvailableBytes = memory.memAvailableBytes,
            swapUsedBytes = memory.swapUsedBytes,
            browserCount = memory.browserCount,
            browserBytes = memory.browserBytes,
            lastDiedName = lastDiedName,
            lastDiedReason = lastDiedReason,
            lastDiedAtMs = lastDiedAtMs
        )
        return verdicts
    }

    /** Record one heal outcome. A start that lands resets
     * the account. A failed start backs off. A crash loop
     * sighting holds heals for the hold window. */
    @Synchronized
    fun noteHealOutcome(
        load: WatchdogLoad,
        started: Boolean,
        nowMs: Long
    ) {
        val account = accounts.getOrPut(load.id) { HealAccount() }
        if (started) {
            account.firstMissingAtMs = 0L
            account.nextHealAtMs = nowMs + account.backoffMs
            account.backoffMs =
                DesiredStatePolicy.nextBackoffMs(account.backoffMs)
            state = state.copy(
                lastHealName = load.name, lastHealAtMs = nowMs
            )
        } else {
            account.nextHealAtMs = nowMs + account.backoffMs
            account.backoffMs =
                DesiredStatePolicy.nextBackoffMs(account.backoffMs)
            if (load.fastExits >= 3) {
                account.crashHoldUntilMs =
                    nowMs + DesiredStatePolicy.CRASH_LOOP_HOLD_MS
            }
        }
    }
}
