package com.novainc.agt.core

/**
 * Screen aware cadences, hard power diet edition.
 *
 * MIUI ScreenOffCPUCheckKill is the proven killer. The full
 * phone test measured quiet screen off identity CPU at about
 * 19.7 percent of one core, AGT app alone about 10.3 percent,
 * against a common 6 percent line and stricter one hour lines
 * near 2.5 and 2 percent. The quiet target is whole identity
 * near or below 1.5 percent, so every repeating loop in the
 * host stretches hard while the screen is off and returns to
 * normal pace the moment the screen lights.
 *
 * Event roads stay instant in the dark: FCM wake and the
 * Firebase doorbell cut the job poll short, deployment death
 * is seen by the watcher, screen on and charging restore
 * deferred work at once. Only polling stretches.
 *
 * Pure values, unit tested; loops read screen state fresh on
 * every cycle, so no receiver or registration can go stale.
 */
object CadencePolicy {
    /** Heartbeat log line and wake lock check. Dark beats
     * batch to one log write every two minutes. */
    fun heartbeatMs(screenOn: Boolean): Long =
        if (screenOn) 5_000L else 120_000L

    /** Notification and widget refresh rides every beat
     * with the screen on. In the dark it never rides the
     * heartbeat; state changes refresh instruments through
     * their own event roads. */
    fun refreshInstruments(screenOn: Boolean, beat: Int): Boolean =
        screenOn

    /** Feature spec poll fallback. The Firebase pointer is
     * the fast road; this fallback can sleep ten minutes
     * in the dark. */
    fun featurePollMs(screenOn: Boolean): Long =
        if (screenOn) 15_000L else 600_000L

    /** Root pin guard. Android rewrites the app memory
     * killer score back to its background value. Lit checks
     * stay short. Dark checks stretch to two minutes; the
     * check itself reads proc files only, no root call
     * while all pinned. */
    fun repinMs(screenOn: Boolean): Long =
        if (screenOn) 5_000L else 120_000L

    /**
     * Whether the repin loop must run its pin pass now.
     * Lit, the loop is the only frequent pin road, so it
     * always runs. Dark, the watchdog tick pins on the
     * same two minute cadence as this loop, proven by
     * watchdogMs and repinMs above, so a pin pass that
     * lands while the watchdog pin is still fresh would
     * repeat the same whole proc scan for nothing. The
     * loop still wakes on cadence and still pins the
     * moment the last proven pin ages past one dark
     * interval, which covers a watchdog tick stalled
     * inside a long heal. The pin cadence on the phone
     * therefore never stretches past the watchdog pace,
     * and the duplicate scan is the only thing removed.
     */
    fun shouldRepin(
        screenOn: Boolean, lastPinAtMs: Long, nowMs: Long
    ): Boolean =
        screenOn || lastPinAtMs <= 0L ||
            nowMs - lastPinAtMs >= repinMs(false)

    /** Shell self test retry pace while the shell probe
     * keeps failing. Lit retries stay at thirty seconds
     * so the owner watching the phone sees the shell
     * raise itself promptly. Dark retries stretch to
     * five minutes, the desk sync pace, because each
     * attempt spawns a real shell probe. Screen on runs
     * one attempt at once through the runtime receiver,
     * so the dark stretch never delays a lit recovery.
     * This loop only exists while the shell is broken,
     * so the quiet wake model below does not count it. */
    fun shellSelfTestRetryMs(screenOn: Boolean): Long =
        if (screenOn) 30_000L else 300_000L

    /** Desk sync cycle: telemetry host row, deployment
     * rows, logs. Five dark minutes, coalesced. */
    fun syncMs(screenOn: Boolean): Long =
        if (screenOn) 30_000L else 300_000L

    /** Watchdog reconciler tick. Healing stays inside two
     * dark minutes even though sync sleeps five, because a
     * dead deployment must come back promptly. */
    fun watchdogMs(screenOn: Boolean): Long =
        if (screenOn) 30_000L else 120_000L

    /** RAM reliever idle check. Lit runs every two desk
     * sync cycles. Dark runs once per desk sync cycle, so
     * the hard power diet carries this loop to five dark
     * minutes with sync. */
    fun ramCheckMs(screenOn: Boolean): Long =
        if (screenOn) syncMs(true) * 2L else syncMs(false)

    /** Tunnel edge latency probe. The probe opens a fresh
     * TCP connection, so it never runs at heartbeat pace:
     * half a minute lit, ten minutes dark. Tunnel death is
     * an event from the connector process, not this probe. */
    fun tunnelProbeMs(screenOn: Boolean): Long =
        if (screenOn) 30_000L else 600_000L

    /** Job poll fallback. Doorbell and FCM wake cut the
     * sleep short in any screen state, so the dark fallback
     * can stretch to two minutes without delaying rung
     * jobs. */
    fun jobPollMs(screenOn: Boolean): Long =
        if (screenOn) 15_000L else 120_000L

    /** Desk supervisor monitor pace. Process death is seen
     * at once by process state; the monitor only proves
     * health, so dark checks stretch to thirty seconds and
     * the health probe rides every sixth cycle. */
    fun deskMonitorMs(screenOn: Boolean): Long =
        if (screenOn) 5_000L else 30_000L

    /** Deployment watcher pace per deployment. Lit stays
     * five seconds for earned running promotion. Dark
     * stretches to thirty seconds; death healing delay in
     * the dark stays inside the watchdog window. */
    fun deploymentWatchMs(screenOn: Boolean): Long =
        if (screenOn) 5_000L else 30_000L

    /** Git auto deploy watcher pass. Each deployment owns
     * its due time; the pass itself sleeps ten dark
     * minutes. */
    fun gitWatchMs(screenOn: Boolean): Long =
        if (screenOn) 60_000L else 600_000L

    /**
     * Firebase leg cycle. Screen on keeps the two second
     * doorbell pace. The first cycles after launch also run
     * fast whatever the screen says, so a fresh start proves
     * presence and hears the doorbell at once. In the dark
     * the cycle stretches to two minutes and the push wake
     * road carries instant rings, so the doorbell no longer
     * needs a short poll while the phone sleeps.
     *
     * Saving arithmetic for one dark hour: before this diet
     * a cycle every thirty seconds is 120 cycles and 120
     * combined reads. After, a cycle every two minutes is
     * 30 cycles and 30 reads. Presence writes fall from 60
     * to 12 in the same hour.
     */
    const val FIREBASE_LAUNCH_FAST_CYCLES: Int = 5

    fun firebaseCycleMs(screenOn: Boolean, cycleIndex: Int): Long =
        if (screenOn || cycleIndex < FIREBASE_LAUNCH_FAST_CYCLES) {
            2_000L
        } else {
            120_000L
        }

    /** Presence write pace. Ten seconds lit, five minutes
     * dark. The key renewal road is unchanged: a fresh key
     * still lands through refreshNow the moment its job
     * saves it, at any screen state. */
    fun firebasePresenceMs(screenOn: Boolean): Long =
        if (screenOn) 10_000L else 300_000L

    /** Reads per Firebase cycle. Screen on reads wake,
     * alert and feature pointer as three small nodes. The
     * dark cycle reads the host node once and takes all
     * three signals from that single answer. */
    fun firebaseReadsPerCycle(screenOn: Boolean, cycleIndex: Int): Int =
        if (screenOn || cycleIndex < FIREBASE_LAUNCH_FAST_CYCLES) 3 else 1

    /** Dashboard page poll pace in the browser. A visible
     * page keeps its live pace. A hidden page, or a page
     * on a dark phone, backs off to a minute, and the poll
     * itself is skipped while hidden so no request leaves
     * the browser at all until the page shows again. */
    fun dashboardPollMs(visible: Boolean, liveMs: Long): Long =
        if (visible) liveMs else 60_000L

    /**
     * Wake budget model for one quiet dark hour, counting
     * loop wakes only. Event roads add nothing while quiet.
     * Six running deployments is the measured phone shape.
     * The model exists so a future cadence change must face
     * its wake cost in a test, not on the phone. The repin
     * wake stays counted even though its dark pin pass is
     * skipped while the watchdog pin is fresh, because the
     * loop still wakes to check the pin age. Conditional
     * loops stay out of the quiet count: the shell self
     * test retry runs only while the shell is broken, and
     * the dashboard terminal sweeper now exits when no
     * session stands, so a quiet phone carries neither.
     */
    fun darkWakesPerHour(runningDeployments: Int): Long {
        val hour = 3_600_000L
        var wakes = 0L
        wakes += hour / heartbeatMs(false)
        wakes += hour / featurePollMs(false)
        wakes += hour / repinMs(false)
        wakes += hour / syncMs(false)
        wakes += hour / watchdogMs(false)
        wakes += hour / ramCheckMs(false)
        wakes += hour / tunnelProbeMs(false)
        wakes += hour / jobPollMs(false)
        wakes += hour / deskMonitorMs(false)
        wakes += hour / gitWatchMs(false)
        wakes += hour / firebaseCycleMs(false, 100)
        wakes += runningDeployments * (hour / deploymentWatchMs(false))
        return wakes
    }
}
