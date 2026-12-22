package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tile safety contract. A tap starts a stopped host and never
 * stops a running one. Only an explicit confirm tap stops.
 */
class AgtTilePolicyTest {

    private fun render(
        running: Boolean,
        desired: Boolean?,
        transition: AgtTilePolicy.Transition = AgtTilePolicy.Transition.NONE,
        ageMs: Long = 0L
    ) = AgtTilePolicy.render(running, desired, transition, ageMs)

    @Test
    fun runningTileIsLitAndTapOnlyHints() {
        val r = render(running = true, desired = true)
        assertEquals(AgtTilePolicy.Render.RUNNING, r)
        assertTrue(AgtTilePolicy.isLit(r))
        assertEquals(AgtTilePolicy.TapAction.HOLD_HINT, AgtTilePolicy.tapAction(r))
    }

    @Test
    fun legacyNullDesireRunningIsLit() {
        val r = render(running = true, desired = null)
        assertEquals(AgtTilePolicy.Render.RUNNING, r)
        assertTrue(AgtTilePolicy.isLit(r))
    }

    @Test
    fun strayTapsNeverStop() {
        var stops = 0
        repeat(10) {
            val action = AgtTilePolicy.tapAction(render(running = true, desired = true))
            if (action != AgtTilePolicy.TapAction.HOLD_HINT) stops++
        }
        assertEquals(0, stops)
    }

    @Test
    fun stoppedTileTapStartsOnce() {
        var starts = 0
        val action = AgtTilePolicy.tapAction(render(running = false, desired = false))
        if (action == AgtTilePolicy.TapAction.START) starts++
        assertEquals(1, starts)
        assertFalse(AgtTilePolicy.isLit(render(running = false, desired = false)))
    }

    @Test
    fun legacyStoppedTileTapStarts() {
        val r = render(running = false, desired = null)
        assertEquals(AgtTilePolicy.Render.STOPPED, r)
        assertEquals(AgtTilePolicy.TapAction.START, AgtTilePolicy.tapAction(r))
    }

    @Test
    fun freshStartingTapIsNoOp() {
        val r = render(
            running = false, desired = true,
            transition = AgtTilePolicy.Transition.STARTING, ageMs = 1_000L
        )
        assertEquals(AgtTilePolicy.Render.STARTING, r)
        assertEquals(AgtTilePolicy.TapAction.NO_OP, AgtTilePolicy.tapAction(r))
    }

    @Test
    fun staleStartingIsStoppedRetryNeverLit() {
        val r = render(
            running = false, desired = true,
            transition = AgtTilePolicy.Transition.STARTING,
            ageMs = AgtTilePolicy.STARTING_FRESH_MS + 1
        )
        assertEquals(AgtTilePolicy.Render.STOPPED, r)
        assertFalse(AgtTilePolicy.isLit(r))
        assertEquals(AgtTilePolicy.TapAction.START, AgtTilePolicy.tapAction(r))
    }

    @Test
    fun stoppingStaysLitUntilTeardownEnds() {
        val r = render(running = true, desired = false)
        assertEquals(AgtTilePolicy.Render.STOPPING, r)
        assertTrue(AgtTilePolicy.isLit(r))
        assertEquals(AgtTilePolicy.TapAction.NO_OP, AgtTilePolicy.tapAction(r))
    }

    @Test
    fun confirmStopNeedsExplicitTapWhileRunning() {
        assertTrue(AgtTilePolicy.confirmStop(explicitConfirm = true, actualRunning = true))
        assertFalse(AgtTilePolicy.confirmStop(explicitConfirm = false, actualRunning = true))
        assertFalse(AgtTilePolicy.confirmStop(explicitConfirm = true, actualRunning = false))
        assertFalse(AgtTilePolicy.confirmStop(explicitConfirm = false, actualRunning = false))
    }

    @Test
    fun serviceDeathShowsRestartingThenStoppedRetry() {
        val fresh = render(
            running = false, desired = true,
            transition = AgtTilePolicy.Transition.RESTARTING, ageMs = 5_000L
        )
        assertEquals(AgtTilePolicy.Render.RESTARTING, fresh)
        assertFalse(AgtTilePolicy.isLit(fresh))
        assertEquals(AgtTilePolicy.TapAction.START, AgtTilePolicy.tapAction(fresh))
        val stale = render(
            running = false, desired = true,
            transition = AgtTilePolicy.Transition.RESTARTING,
            ageMs = AgtTilePolicy.RESTARTING_FRESH_MS + 1
        )
        assertEquals(AgtTilePolicy.Render.STOPPED, stale)
        assertEquals(AgtTilePolicy.TapAction.START, AgtTilePolicy.tapAction(stale))
    }

    @Test
    fun deliberateStopStaysGrayAndAutomaticRoadStaysDown() {
        val r = render(running = false, desired = false)
        assertEquals(AgtTilePolicy.Render.STOPPED, r)
        assertFalse(WatchdogPolicy.shouldRestart(desiredRunning = false, serviceRunning = false))
    }

    @Test
    fun restartReturnsLitAndTapHintsAgain() {
        val r = render(running = true, desired = true)
        assertTrue(AgtTilePolicy.isLit(r))
        assertEquals(AgtTilePolicy.TapAction.HOLD_HINT, AgtTilePolicy.tapAction(r))
    }
}
