package com.novainc.agt.legs

/**
 * The connection legs card state words, pure mapping so
 * the wording is unit tested without Compose.
 *
 * Waiting is not an error. A tunnel or Firebase leg with
 * no node credential yet reads Waiting, and a desk whose
 * CPU pack is not in this build reads Not shipped yet.
 * Error is reserved for a leg that had what it needed
 * and failed anyway.
 */
object LegLabels {

    enum class Tone { LIVE, WAITING, ERROR }

    data class Label(val text: String, val tone: Tone)

    fun tunnel(state: TunnelLeg.State): Label = when (state) {
        TunnelLeg.State.CONNECTED -> Label("Live", Tone.LIVE)
        TunnelLeg.State.STARTING -> Label("Starting", Tone.WAITING)
        TunnelLeg.State.NOT_CONFIGURED -> Label("Waiting", Tone.WAITING)
        TunnelLeg.State.NOT_SHIPPED ->
            Label("Not shipped yet", Tone.WAITING)
        TunnelLeg.State.ERROR -> Label("Error", Tone.ERROR)
        TunnelLeg.State.OFF -> Label("Waiting", Tone.WAITING)
    }

    fun firebase(state: FirebaseLeg.State): Label = when (state) {
        FirebaseLeg.State.CONNECTED -> Label("Live", Tone.LIVE)
        FirebaseLeg.State.NOT_CONFIGURED -> Label("Waiting", Tone.WAITING)
        FirebaseLeg.State.ERROR -> Label("Error", Tone.ERROR)
        FirebaseLeg.State.OFF -> Label("Waiting", Tone.WAITING)
    }

    fun desk(state: DeskSupervisor.State): Label = when (state) {
        DeskSupervisor.State.RUNNING -> Label("Live", Tone.LIVE)
        DeskSupervisor.State.STARTING -> Label("Starting", Tone.WAITING)
        DeskSupervisor.State.UNSUPPORTED ->
            Label("Not shipped yet", Tone.WAITING)
        DeskSupervisor.State.FAILED -> Label("Error", Tone.ERROR)
        DeskSupervisor.State.STOPPED -> Label("Waiting", Tone.WAITING)
    }
}
