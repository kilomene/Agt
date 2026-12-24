package com.novainc.agt.legs

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Leg words: waiting for activation or for a CPU pack is
 * never Error. Error is only a leg that had what it
 * needed and failed anyway.
 */
class LegLabelsTest {

    @Test
    fun tunnelWaitingStatesAreNotError() {
        assertEquals(
            LegLabels.Label("Waiting", LegLabels.Tone.WAITING),
            LegLabels.tunnel(TunnelLeg.State.NOT_CONFIGURED)
        )
        assertEquals(
            LegLabels.Label("Not shipped yet", LegLabels.Tone.WAITING),
            LegLabels.tunnel(TunnelLeg.State.NOT_SHIPPED)
        )
        assertEquals(
            LegLabels.Label("Live", LegLabels.Tone.LIVE),
            LegLabels.tunnel(TunnelLeg.State.CONNECTED)
        )
        assertEquals(
            LegLabels.Label("Starting", LegLabels.Tone.WAITING),
            LegLabels.tunnel(TunnelLeg.State.STARTING)
        )
        assertEquals(
            LegLabels.Label("Error", LegLabels.Tone.ERROR),
            LegLabels.tunnel(TunnelLeg.State.ERROR)
        )
    }

    @Test
    fun firebaseWaitingForKeyIsNotError() {
        assertEquals(
            LegLabels.Label("Waiting", LegLabels.Tone.WAITING),
            LegLabels.firebase(FirebaseLeg.State.NOT_CONFIGURED)
        )
        assertEquals(
            LegLabels.Label("Live", LegLabels.Tone.LIVE),
            LegLabels.firebase(FirebaseLeg.State.CONNECTED)
        )
        assertEquals(
            LegLabels.Label("Error", LegLabels.Tone.ERROR),
            LegLabels.firebase(FirebaseLeg.State.ERROR)
        )
    }

    @Test
    fun deskUnsupportedIsNotShippedYetNeverError() {
        assertEquals(
            LegLabels.Label("Not shipped yet", LegLabels.Tone.WAITING),
            LegLabels.desk(DeskSupervisor.State.UNSUPPORTED)
        )
        assertEquals(
            LegLabels.Label("Live", LegLabels.Tone.LIVE),
            LegLabels.desk(DeskSupervisor.State.RUNNING)
        )
        assertEquals(
            LegLabels.Label("Starting", LegLabels.Tone.WAITING),
            LegLabels.desk(DeskSupervisor.State.STARTING)
        )
        assertEquals(
            LegLabels.Label("Error", LegLabels.Tone.ERROR),
            LegLabels.desk(DeskSupervisor.State.FAILED)
        )
    }
}
