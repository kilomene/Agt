package com.novainc.agt.core

/**
 * The watchdog policy: an alarm chain that checks every 2 minutes
 * whether the host service is alive and brings it back if Android
 * killed the whole process (the one death onDestroy never sees).
 * Pure decision logic, unit tested; the alarm plumbing lives in
 * AgtService.armWatchdog and RestartReceiver.
 *
 * The decision reads durable owner desire, not a volatile flag.
 * Null desire is legacy unknown from before the tile existed and
 * keeps the always on history. Desire false is a deliberate
 * owner stop and no automatic road may undo it.
 */
object WatchdogPolicy {
    const val INTERVAL_MS = 120_000L

    fun shouldRestart(desiredRunning: Boolean?, serviceRunning: Boolean): Boolean =
        desiredRunning != false && !serviceRunning
}
