package com.novainc.agt.core

import android.content.Context

/**
 * Durable host desire and transition record.
 *
 * Host desire governs whether AgtService itself may run. It is
 * separate from deployment desiredRunning, which governs
 * healing inside the host. Desire must survive process death
 * and reboot, so a deliberate tile stop is never undone by
 * boot, watchdog, app open, or a wake push. A missing desire
 * value means legacy unknown and reads as null, which every
 * automatic road treats as the always on history.
 *
 * Desire writes use commit, so a kill right after an owner
 * confirm cannot lose the stop.
 */
class HostStateStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun desiredRunning(): Boolean? =
        if (prefs.contains(KEY_DESIRED)) prefs.getBoolean(KEY_DESIRED, true) else null

    fun setDesiredRunning(desired: Boolean) {
        prefs.edit().putBoolean(KEY_DESIRED, desired).commit()
    }

    fun transition(): AgtTilePolicy.Transition =
        when (prefs.getString(KEY_TRANSITION, null)) {
            "starting" -> AgtTilePolicy.Transition.STARTING
            "stopping" -> AgtTilePolicy.Transition.STOPPING
            "restarting" -> AgtTilePolicy.Transition.RESTARTING
            else -> AgtTilePolicy.Transition.NONE
        }

    fun transitionAgeMs(nowMs: Long = System.currentTimeMillis()): Long {
        val at = prefs.getLong(KEY_TRANSITION_AT, 0L)
        return if (at <= 0L) Long.MAX_VALUE else nowMs - at
    }

    fun setTransition(transition: AgtTilePolicy.Transition) {
        prefs.edit()
            .putString(
                KEY_TRANSITION,
                when (transition) {
                    AgtTilePolicy.Transition.STARTING -> "starting"
                    AgtTilePolicy.Transition.STOPPING -> "stopping"
                    AgtTilePolicy.Transition.RESTARTING -> "restarting"
                    AgtTilePolicy.Transition.NONE -> "none"
                }
            )
            .putLong(KEY_TRANSITION_AT, System.currentTimeMillis())
            .apply()
    }

    fun clearTransition() {
        prefs.edit()
            .putString(KEY_TRANSITION, "none")
            .putLong(KEY_TRANSITION_AT, 0L)
            .apply()
    }

    companion object {
        const val PREFS_NAME = "agt_host_state"
        private const val KEY_DESIRED = "desired_running"
        private const val KEY_TRANSITION = "transition"
        private const val KEY_TRANSITION_AT = "transition_at_ms"
    }
}
