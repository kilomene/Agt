package com.novainc.agt.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PcLinkTest {

    private fun facts(
        seen: Boolean = true,
        connected: Boolean = false,
        configured: Boolean = false,
        functions: Set<String> = emptySet(),
        pluggedUsb: Boolean = false,
        charging: Boolean = false,
        percent: Int? = null
    ): PcLinkFacts {
        return PcLinkFacts(
            usbStateSeen = seen,
            connected = connected,
            configured = configured,
            functions = functions,
            batteryPluggedUsb = pluggedUsb,
            charging = charging,
            batteryPercent = percent
        )
    }

    @Test
    fun nothingPluggedReadsNotConnected() {
        val state = PcLinkShaper.shape(facts())
        assertEquals(PcLinkKind.NotConnected, state.kind)
        assertFalse(state.connected)
    }

    @Test
    fun powerOnlyReadsChargingOnly() {
        val state = PcLinkShaper.shape(
            facts(connected = true, pluggedUsb = true, charging = true)
        )
        assertEquals(PcLinkKind.ChargingOnly, state.kind)
        assertTrue(state.summary.contains("power only"))
    }

    @Test
    fun fileTransferWinsOverDebugging() {
        val state = PcLinkShaper.shape(
            facts(
                connected = true,
                configured = true,
                functions = setOf("adb", "mtp"),
                pluggedUsb = true,
                charging = true,
                percent = 80
            )
        )
        assertEquals(PcLinkKind.FileTransfer, state.kind)
        assertEquals(listOf("adb", "mtp"), state.functions)
        assertEquals(80, state.batteryPercent)
        assertTrue(state.summary.contains("Debugging"))
    }

    @Test
    fun tetheringAndPhotoAndMidi() {
        assertEquals(
            PcLinkKind.Tethering,
            PcLinkShaper.shape(
                facts(connected = true, functions = setOf("rndis"))
            ).kind
        )
        assertEquals(
            PcLinkKind.PhotoTransfer,
            PcLinkShaper.shape(
                facts(connected = true, functions = setOf("ptp"))
            ).kind
        )
        assertEquals(
            PcLinkKind.Midi,
            PcLinkShaper.shape(
                facts(connected = true, functions = setOf("midi"))
            ).kind
        )
    }

    @Test
    fun connectedWithoutFunctionOrPowerIsUnknownKind() {
        val state = PcLinkShaper.shape(
            facts(connected = true, configured = false)
        )
        assertEquals(PcLinkKind.ConnectedUnknown, state.kind)
        assertTrue(state.connected)
    }

    @Test
    fun batteryPlugAloneStillCountsConnected() {
        val state = PcLinkShaper.shape(
            facts(seen = false, pluggedUsb = true, charging = false)
        )
        assertTrue(state.connected)
        assertEquals(PcLinkKind.ChargingOnly, state.kind)
    }
}
