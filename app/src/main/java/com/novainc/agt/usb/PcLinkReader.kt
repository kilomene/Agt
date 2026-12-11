package com.novainc.agt.usb

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/**
 * Reads the phone into a computer standing from public sticky
 * broadcasts only. The USB state broadcast carries connected and
 * configured flags plus one boolean extra per active function. The
 * battery broadcast carries the plug source, charging standing and
 * level. No hidden platform calls anywhere in this road.
 */
class PcLinkReader(context: Context) {

    private val appContext: Context = context.applicationContext

    companion object {
        // The platform keeps these names out of the public API, but
        // the broadcast itself is a public road every app can hear.
        const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"
        const val EXTRA_CONNECTED = "connected"
        const val EXTRA_CONFIGURED = "configured"
    }

    fun read(): PcLinkState {
        var usbStateSeen = false
        var connected = false
        var configured = false
        val functions = mutableSetOf<String>()
        try {
            val usbIntent = appContext.registerReceiver(
                null, IntentFilter(ACTION_USB_STATE)
            )
            if (usbIntent != null) {
                usbStateSeen = true
                connected = usbIntent.getBooleanExtra(
                    EXTRA_CONNECTED, false
                )
                configured = usbIntent.getBooleanExtra(
                    EXTRA_CONFIGURED, false
                )
                for (function in PcLinkShaper.knownFunctions) {
                    if (usbIntent.getBooleanExtra(function, false)) {
                        functions.add(function)
                    }
                }
            }
        } catch (e: Exception) {
            // Facts stay at their defaults and shaping stays honest.
        }

        var pluggedUsb = false
        var charging = false
        var percent: Int? = null
        try {
            val batteryIntent = appContext.registerReceiver(
                null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )
            if (batteryIntent != null) {
                val plugged = batteryIntent.getIntExtra(
                    BatteryManager.EXTRA_PLUGGED, 0
                )
                pluggedUsb = plugged == BatteryManager.BATTERY_PLUGGED_USB
                val status = batteryIntent.getIntExtra(
                    BatteryManager.EXTRA_STATUS, 0
                )
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                val level = batteryIntent.getIntExtra(
                    BatteryManager.EXTRA_LEVEL, 0
                )
                val scale = batteryIntent.getIntExtra(
                    BatteryManager.EXTRA_SCALE, 0
                )
                if (level > 0 && scale > 0) {
                    percent = (level * 100) / scale
                }
            }
        } catch (e: Exception) {
            // Facts stay at their defaults and shaping stays honest.
        }

        return PcLinkShaper.shape(
            PcLinkFacts(
                usbStateSeen = usbStateSeen,
                connected = connected,
                configured = configured,
                functions = functions,
                batteryPluggedUsb = pluggedUsb,
                charging = charging,
                batteryPercent = percent
            )
        )
    }
}
