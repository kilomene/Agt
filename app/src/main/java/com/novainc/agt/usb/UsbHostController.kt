package com.novainc.agt.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build

/**
 * Android facing USB host road. Lists what is plugged into the phone,
 * asks for permission the platform way, remembers grants and denials,
 * and reports live attach, detach and permission events to one
 * listener. Every public call returns models or named errors and
 * never throws across the seam.
 *
 * Threading note for the coordinator. Broadcast callbacks arrive on
 * the main thread. Listing is cheap and safe anywhere.
 */
class UsbHostController(context: Context) {

    interface Listener {
        fun onDeviceAttached(device: UsbDeviceInfo)
        fun onDeviceDetached(deviceId: String)
        fun onPermissionResult(device: UsbDeviceInfo, granted: Boolean)
    }

    private val appContext: Context = context.applicationContext
    private val usbManager: UsbManager? =
        appContext.getSystemService(Context.USB_SERVICE) as? UsbManager
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val askedThisSession = mutableSetOf<String>()

    private var listener: Listener? = null
    private var receiver: BroadcastReceiver? = null

    val hostSupported: Boolean
        get() = usbManager != null && appContext.packageManager
            .hasSystemFeature(PackageManager.FEATURE_USB_HOST)

    /** Starts live events. Safe to call more than once. */
    fun start(listener: Listener) {
        this.listener = listener
        if (receiver != null) return
        val created = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                handleBroadcast(intent)
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                // Attach and detach are system broadcasts. The
                // permission broadcast comes back through our own
                // pending intent, sent by the system on our behalf.
                appContext.registerReceiver(
                    created, filter, Context.RECEIVER_EXPORTED
                )
            } else {
                appContext.registerReceiver(created, filter)
            }
            receiver = created
        } catch (e: Exception) {
            receiver = null
        }
    }

    /** Stops live events. Safe to call more than once. */
    fun stop() {
        val current = receiver ?: return
        receiver = null
        listener = null
        try {
            appContext.unregisterReceiver(current)
        } catch (e: Exception) {
            // Already gone. Nothing honest left to do.
        }
    }

    /** Everything plugged in right now, shaped for consumers. */
    fun listDevices(): UsbResult<List<UsbDeviceInfo>> {
        val manager = usbManager
            ?: return UsbResult.Err(UsbError.NoHostSupport)
        if (!hostSupported) return UsbResult.Err(UsbError.NoHostSupport)
        return try {
            val devices = manager.deviceList.values
                .map { shapeDevice(it) }
                .sortedWith(
                    compareBy<UsbDeviceInfo> { it.kind.ordinal }
                        .thenBy { it.displayName.lowercase() }
                )
            UsbResult.Ok(devices)
        } catch (e: SecurityException) {
            UsbResult.Err(UsbError.AccessDenied, e.message)
        } catch (e: Exception) {
            UsbResult.Err(UsbError.Unknown, e.message)
        }
    }

    fun deviceById(deviceId: String): UsbResult<UsbDeviceInfo> {
        val manager = usbManager
            ?: return UsbResult.Err(UsbError.NoHostSupport)
        val device = manager.deviceList[deviceId]
            ?: return UsbResult.Err(UsbError.DeviceGone)
        return UsbResult.Ok(shapeDevice(device))
    }

    /**
     * Asks the system to show the permission dialog for one device.
     * The answer arrives through the listener. When permission is
     * already held this returns granted at once and asks nothing.
     *
     * The pending intent must stay mutable because the system fills
     * in the device and the grant answer. On newer Android a mutable
     * flag is required for that fill in to work at all, and our
     * pinned target level does not change what the system needs.
     */
    fun requestPermission(deviceId: String): UsbResult<UsbPermissionState> {
        val manager = usbManager
            ?: return UsbResult.Err(UsbError.NoHostSupport)
        if (!hostSupported) return UsbResult.Err(UsbError.NoHostSupport)
        val device = manager.deviceList[deviceId]
            ?: return UsbResult.Err(UsbError.DeviceGone)
        return try {
            if (manager.hasPermission(device)) {
                rememberGrant(stableKeyOf(device))
                return UsbResult.Ok(UsbPermissionState.Granted)
            }
            askedThisSession.add(stableKeyOf(device))
            val intent = Intent(ACTION_USB_PERMISSION).apply {
                setPackage(appContext.packageName)
            }
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= 31) {
                flags = flags or PendingIntent.FLAG_MUTABLE
            }
            val pending = PendingIntent.getBroadcast(
                appContext, device.deviceId, intent, flags
            )
            manager.requestPermission(device, pending)
            UsbResult.Ok(UsbPermissionState.NotRequested)
        } catch (e: SecurityException) {
            UsbResult.Err(UsbError.AccessDenied, e.message)
        } catch (e: Exception) {
            UsbResult.Err(UsbError.Unknown, e.message)
        }
    }

    /** True when the platform grant is held right now. */
    fun hasPermission(deviceId: String): Boolean {
        val manager = usbManager ?: return false
        val device = manager.deviceList[deviceId] ?: return false
        return try {
            manager.hasPermission(device)
        } catch (e: Exception) {
            false
        }
    }

    private fun handleBroadcast(intent: Intent?) {
        val action = intent?.action ?: return
        val device = extractDevice(intent)
        when (action) {
            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                if (device != null) {
                    listener?.onDeviceAttached(shapeDevice(device))
                }
            }
            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                val id = device?.deviceName
                if (id != null) {
                    askedThisSession.remove(stableKeyOf(device))
                    listener?.onDeviceDetached(id)
                }
            }
            ACTION_USB_PERMISSION -> {
                if (device == null) return
                val granted = intent.getBooleanExtra(
                    UsbManager.EXTRA_PERMISSION_GRANTED, false
                )
                if (granted) {
                    rememberGrant(stableKeyOf(device))
                } else {
                    rememberDenial(stableKeyOf(device))
                }
                listener?.onPermissionResult(shapeDevice(device), granted)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractDevice(intent: Intent): UsbDevice? {
        return try {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE) as? UsbDevice
        } catch (e: Exception) {
            null
        }
    }

    internal fun shapeDevice(device: UsbDevice): UsbDeviceInfo {
        val interfaces = mutableListOf<UsbInterfaceInfo>()
        val facts = mutableListOf<UsbClassFacts.InterfaceFacts>()
        for (index in 0 until device.interfaceCount) {
            val iface = device.getInterface(index)
            interfaces.add(shapeInterface(iface))
            facts.add(
                UsbClassFacts.InterfaceFacts(
                    interfaceClass = iface.interfaceClass,
                    interfaceSubclass = iface.interfaceSubclass,
                    interfaceProtocol = iface.interfaceProtocol
                )
            )
        }
        val kind = UsbClassifier.classify(
            UsbClassFacts(
                vendorId = device.vendorId,
                productId = device.productId,
                deviceClass = device.deviceClass,
                deviceSubclass = device.deviceSubclass,
                deviceProtocol = device.deviceProtocol,
                interfaces = facts
            )
        )
        val stableKey = stableKeyOf(device)
        val platformGranted = try {
            usbManager?.hasPermission(device) ?: false
        } catch (e: Exception) {
            false
        }
        if (platformGranted) rememberGrant(stableKey)
        val permission = resolvePermissionState(
            platformGranted = platformGranted,
            rememberedGrant = stableKey in rememberedGrants(),
            rememberedDenial = stableKey in rememberedDenials(),
            askedThisSession = stableKey in askedThisSession &&
                !platformGranted
        )
        return UsbDeviceInfo(
            id = device.deviceName,
            stableKey = stableKey,
            name = device.deviceName,
            manufacturerName = safeText { device.manufacturerName },
            productName = safeText { device.productName },
            serialNumber = if (platformGranted) {
                safeText { device.serialNumber }
            } else {
                null
            },
            vendorId = device.vendorId,
            productId = device.productId,
            deviceClass = device.deviceClass,
            deviceSubclass = device.deviceSubclass,
            deviceProtocol = device.deviceProtocol,
            deviceClassName = UsbClassNames.nameOf(device.deviceClass),
            version = safeText { device.version },
            kind = kind,
            permission = permission,
            interfaces = interfaces
        )
    }

    private fun shapeInterface(iface: UsbInterface): UsbInterfaceInfo {
        val endpoints = mutableListOf<UsbEndpointInfo>()
        for (index in 0 until iface.endpointCount) {
            endpoints.add(shapeEndpoint(iface.getEndpoint(index)))
        }
        return UsbInterfaceInfo(
            id = iface.id,
            name = safeText { iface.name },
            interfaceClass = iface.interfaceClass,
            interfaceSubclass = iface.interfaceSubclass,
            interfaceProtocol = iface.interfaceProtocol,
            className = UsbClassNames.nameOf(iface.interfaceClass),
            endpoints = endpoints
        )
    }

    private fun shapeEndpoint(endpoint: UsbEndpoint): UsbEndpointInfo {
        return UsbEndpointInfo(
            address = endpoint.address,
            directionIn = endpoint.direction == UsbConstants.USB_DIR_IN,
            type = endpoint.type,
            typeName = UsbClassNames.endpointTypeName(endpoint.type),
            maxPacketSize = endpoint.maxPacketSize
        )
    }

    private fun safeText(read: () -> String?): String? {
        return try {
            read()?.takeIf { it.isNotBlank() }
        } catch (e: SecurityException) {
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun stableKeyOf(device: UsbDevice): String {
        return hex4(device.vendorId) + ":" + hex4(device.productId)
    }

    private fun rememberedGrants(): Set<String> {
        return prefs.getStringSet(KEY_GRANTED, emptySet()) ?: emptySet()
    }

    private fun rememberedDenials(): Set<String> {
        return prefs.getStringSet(KEY_DENIED, emptySet()) ?: emptySet()
    }

    private fun rememberGrant(stableKey: String) {
        val grants = rememberedGrants().toMutableSet()
        val denials = rememberedDenials().toMutableSet()
        if (grants.add(stableKey) or denials.remove(stableKey)) {
            prefs.edit()
                .putStringSet(KEY_GRANTED, grants)
                .putStringSet(KEY_DENIED, denials)
                .apply()
        }
    }

    private fun rememberDenial(stableKey: String) {
        val grants = rememberedGrants().toMutableSet()
        val denials = rememberedDenials().toMutableSet()
        if (denials.add(stableKey) or grants.remove(stableKey)) {
            prefs.edit()
                .putStringSet(KEY_GRANTED, grants)
                .putStringSet(KEY_DENIED, denials)
                .apply()
        }
    }

    companion object {
        const val ACTION_USB_PERMISSION = "com.novainc.agt.USB_PERMISSION"
        private const val PREFS_NAME = "agt_usb"
        private const val KEY_GRANTED = "granted_devices"
        private const val KEY_DENIED = "denied_devices"
    }
}
