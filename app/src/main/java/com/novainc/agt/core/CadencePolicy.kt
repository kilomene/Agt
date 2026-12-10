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

    /** Desk sync cycle. */
    fun syncMs(screenOn: Boolean): Long =
        if (screenOn) 30_000L else 120_000L

    /** Tunnel edge latency probe. The probe opens a fresh
     * TCP connection, so it never runs at heartbeat pace:
     * half a minute with the screen on, two minutes off. */
    fun tunnelProbeMs(screenOn: Boolean): Long =
        if (screenOn) 30_000L else 120_000L
}
