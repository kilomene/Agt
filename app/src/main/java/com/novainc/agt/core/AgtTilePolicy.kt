package com.novainc.agt.core

/**
 * Pure decision logic for the AGT Control Center tile.
 *
 * The tile is asymmetric on purpose. A tap starts AGT when the
 * host is stopped and never stops it when the host is running,
 * so a stray tap cannot kill NovaBase and MiddleSchools. The
 * only stop road is hold, then an explicit confirm tap.
 *
 * Inputs are actual service state, durable owner desire, and
 * the age of the last transition record. Tile state from the
 * system is never an input, because it can be stale after
 * process death or an OEM redraw delay.
 */
object AgtTilePolicy {

    enum class Transition { NONE, STARTING, STOPPING, RESTARTING }

    enum class Render { RUNNING, STOPPING, STOPPED, STARTING, RESTARTING }

    enum class TapAction { START, HOLD_HINT, NO_OP }

    /** Starting claims expire after 30 seconds. */
    const val STARTING_FRESH_MS: Long = 30_000L

    /** Restarting claims cover the two minute watchdog plus slack. */
    const val RESTARTING_FRESH_MS: Long = 150_000L

    fun render(
        actualRunning: Boolean,
        desiredRunning: Boolean?,
        transition: Transition,
        transitionAgeMs: Long
    ): Render {
        if (actualRunning) {
            return if (desiredRunning == false) Render.STOPPING else Render.RUNNING
        }
        if (desiredRunning == false) return Render.STOPPED
        return when (transition) {
            Transition.STARTING ->
                if (transitionAgeMs in 0..STARTING_FRESH_MS) Render.STARTING
                else Render.STOPPED
            Transition.RESTARTING ->
                if (transitionAgeMs in 0..RESTARTING_FRESH_MS) Render.RESTARTING
                else Render.STOPPED
            else -> Render.STOPPED
        }
    }

    /** Lit means the host service is actually running. */
    fun isLit(render: Render): Boolean =
        render == Render.RUNNING || render == Render.STOPPING

    fun tapAction(render: Render): TapAction = when (render) {
        Render.RUNNING -> TapAction.HOLD_HINT
        Render.STOPPING -> TapAction.NO_OP
        Render.STARTING -> TapAction.NO_OP
        Render.RESTARTING -> TapAction.START
        Render.STOPPED -> TapAction.START
    }

    /**
     * The confirm screen decision. Only an explicit confirm tap
     * while the host is actually running stops anything. Screen
     * open, cancel, back, and dismissal all arrive here as
     * explicitConfirm false and stop nothing.
     */
    fun confirmStop(explicitConfirm: Boolean, actualRunning: Boolean): Boolean =
        explicitConfirm && actualRunning

    fun subtitle(render: Render): String = when (render) {
        Render.RUNNING -> "Running. Hold to stop"
        Render.STOPPING -> "Stopping"
        Render.STOPPED -> "Stopped. Tap to start"
        Render.STARTING -> "Starting"
        Render.RESTARTING -> "Restarting"
    }

    fun contentDescription(render: Render): String = when (render) {
        Render.RUNNING -> "AGT running. Hold tile to stop."
        Render.STOPPING -> "AGT stopping."
        Render.STOPPED -> "AGT stopped. Tap tile to start."
        Render.STARTING -> "AGT starting."
        Render.RESTARTING -> "AGT restarting."
    }
}
