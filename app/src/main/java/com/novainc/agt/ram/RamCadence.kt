package com.novainc.agt.ram

import com.novainc.agt.core.CadencePolicy

/**
 * How often the reliever looks for idle load. The values
 * ride on CadencePolicy, the host wide screen aware pace,
 * instead of inventing a second clock. There is no import
 * cycle. The core package knows nothing of this package.
 *
 * Screen on, the check runs every two desk sync cycles,
 * which is about once a minute. Screen off, it runs once
 * per desk sync cycle in the dark, about every two
 * minutes, which stays light on the screen off CPU budget
 * while still catching the five minute screen off grace
 * promptly. The check itself is a list walk. The expensive
 * work happens only when a pass actually rests something.
 */
object RamCadence {

    /** Interval between idle checks for the screen state. */
    fun checkIntervalMs(screenOn: Boolean): Long =
        if (screenOn) {
            CadencePolicy.syncMs(true) * 2L
        } else {
            CadencePolicy.syncMs(false)
        }

    /**
     * Delay until the next check is due. A last check stamp
     * from the future, which clock skew can produce, reads
     * as a full interval of patience rather than a spin.
     */
    fun nextCheckDelayMs(
        screenOn: Boolean,
        lastCheckMs: Long,
        nowMs: Long
    ): Long {
        val interval = checkIntervalMs(screenOn)
        if (nowMs <= lastCheckMs) return interval
        val elapsed = nowMs - lastCheckMs
        return if (elapsed >= interval) 0L else interval - elapsed
    }

    /** True when a check is due at nowMs. */
    fun checkDue(
        screenOn: Boolean,
        lastCheckMs: Long,
        nowMs: Long
    ): Boolean = nextCheckDelayMs(screenOn, lastCheckMs, nowMs) == 0L
}
