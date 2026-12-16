package com.novainc.agt.core

/**
 * Screen aware cadences (tunnel foundation build,
 * 2026-12-10). MIUI kills the app for screen off CPU, so
 * every repeating loop in the host stretches while the
 * screen is off and returns to its normal pace the moment
 * the screen lights. Pure values, unit tested; the loops
 * read the screen state fresh on every cycle, so no
 * receiver or registration can go stale.
 */
object CadencePolicy {
    /** Heartbeat log line and wake lock check. */
    fun heartbeatMs(screenOn: Boolean): Long =
        if (screenOn) 5_000L else 30_000L

    /** Notification and widget refresh rides every beat
     * with the screen on, and one beat in ten with it off
     * (about every five minutes), never a deployment reload
     * per beat in the dark. */
    fun refreshInstruments(screenOn: Boolean, beat: Int): Boolean =
        screenOn || beat % 10 == 0

    /** Feature spec poll fallback. */
    fun featurePollMs(screenOn: Boolean): Long =
        if (screenOn) 15_000L else 120_000L

    /** Root pin guard. Android rewrites the app memory
     * killer score back to its background value, so the
     * pin is checked on a short cadence and reapplied
     * only when a score drifted. The check itself reads
     * proc files only, no root call while all pinned. */
    fun repinMs(screenOn: Boolean): Long =
        if (screenOn) 5_000L else 15_000L

    /** Desk sync cycle. */
    fun syncMs(screenOn: Boolean): Long =
        if (screenOn) 30_000L else 120_000L

    /** Tunnel edge latency probe. The probe opens a fresh
     * TCP connection, so it never runs at heartbeat pace:
     * half a minute with the screen on, two minutes off. */
    fun tunnelProbeMs(screenOn: Boolean): Long =
        if (screenOn) 30_000L else 120_000L

    /**
     * Firebase leg cycle. Screen on keeps the two second
     * doorbell pace. The first cycles after launch also run
     * fast whatever the screen says, so a fresh start proves
     * presence and hears the doorbell at once. In the dark
     * the cycle stretches to thirty seconds and the push
     * wake road carries instant rings, so the doorbell no
     * longer needs a two second poll while the phone sleeps.
     *
     * Saving arithmetic for twenty five dark minutes, which
     * is the screen off CPU budget window: before, a cycle
     * every two seconds is 750 cycles and three reads a
     * cycle is 2250 reads. After, a cycle every thirty
     * seconds is 50 cycles and one combined host read a
     * cycle is 50 reads. Presence writes fall from 150 to
     * 25 in the same window.
     */
    const val FIREBASE_LAUNCH_FAST_CYCLES: Int = 5

    fun firebaseCycleMs(screenOn: Boolean, cycleIndex: Int): Long =
        if (screenOn || cycleIndex < FIREBASE_LAUNCH_FAST_CYCLES) {
            2_000L
        } else {
            30_000L
        }

    /** Presence write pace. Ten seconds with the screen on,
     * sixty seconds in the dark. The key renewal road is
     * unchanged: a fresh key still lands through refreshNow
     * the moment its job saves it, at any screen state. */
    fun firebasePresenceMs(screenOn: Boolean): Long =
        if (screenOn) 10_000L else 60_000L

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
}
