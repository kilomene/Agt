package com.novainc.agt.usb

/**
 * Pure USB data models and classification. Nothing in this file touches
 * Android, so the dashboard, the job engine and unit tests can all shape
 * and reason about USB state without a device in hand.
 *
 * The seam is deliberate. Android facing code converts platform objects
 * into these plain values, and every consumer above the seam only ever
 * sees these values plus the named error states in [UsbError].
 */

/** What a plugged in thing most likely is, judged from its USB classes. */
enum class UsbDeviceKind(val label: String) {
    Storage("Storage drive"),
    Keyboard("Keyboard"),
    Mouse("Mouse"),
    Serial("Serial adapter"),
    Camera("Camera"),
    Audio("Audio device"),
    Network("Network adapter"),
    Phone("Phone"),
    Hub("USB hub"),
    Printer("Printer"),
    Unknown("Unknown device")
}

/**
 * Permission standing for one device. The platform grant is the source
 * of truth. Remembered grants and denials only shape what we tell the
 * owner and whether asking again makes sense.
 */
enum class UsbPermissionState(val label: String) {
    Granted("Permission granted"),
    Denied("Permission denied"),
    NotRequested("Permission not requested yet"),
    Unknown("Permission state unknown")
}

/** One endpoint of one interface, flattened for display and jobs. */
data class UsbEndpointInfo(
    val address: Int,
    val directionIn: Boolean,
    val type: Int,
    val typeName: String,
    val maxPacketSize: Int
)

/** One interface of a device, flattened for display and jobs. */
data class UsbInterfaceInfo(
    val id: Int,
    val name: String?,
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val interfaceProtocol: Int,
    val className: String,
    val endpoints: List<UsbEndpointInfo>
)

/**
 * One device plugged into the phone. The id is the platform device name
 * for this plug session, for example a bus path. The stable key pairs
 * vendor and product so a grant can be remembered across replugs.
 */
data class UsbDeviceInfo(
    val id: String,
    val stableKey: String,
    val name: String?,
    val manufacturerName: String?,
    val productName: String?,
    val serialNumber: String?,
    val vendorId: Int,
    val productId: Int,
    val deviceClass: Int,
    val deviceSubclass: Int,
    val deviceProtocol: Int,
    val deviceClassName: String,
    val version: String?,
    val kind: UsbDeviceKind,
    val permission: UsbPermissionState,
    val interfaces: List<UsbInterfaceInfo>
) {
    /** Best human name we can honestly show. */
    val displayName: String
        get() = productName?.takeIf { it.isNotBlank() }
            ?: name?.takeIf { it.isNotBlank() }
            ?: kind.label

    val vendorProductText: String
        get() = "Vendor " + hex4(vendorId) + " product " + hex4(productId)
}

/** Four digit hex text with a 0x lead, the way USB ids are usually read. */
fun hex4(value: Int): String {
    val digits = "0123456789abcdef"
    val masked = value and 0xffff
    val chars = CharArray(6)
    chars[0] = '0'
    chars[1] = 'x'
    chars[2] = digits[(masked shr 12) and 0xf]
    chars[3] = digits[(masked shr 8) and 0xf]
    chars[4] = digits[(masked shr 4) and 0xf]
    chars[5] = digits[masked and 0xf]
    return String(chars)
}

/**
 * Named failure states for every USB road. Callers switch on the state
 * and show the message. Nothing in the USB core throws across the seam.
 */
enum class UsbError(val message: String) {
    NoHostSupport("This phone does not offer USB host support."),
    PermissionDenied("USB permission was denied for this device."),
    PermissionNotRequested("USB permission has not been granted yet."),
    DeviceGone("The USB device is no longer connected."),
    VolumeNotMounted("The storage volume is not mounted."),
    VolumeReadOnly("The storage volume is mounted read only."),
    PathEscapesRoot("That path leaves the storage volume."),
    InvalidName("That file name is not allowed."),
    NotFound("That file or folder does not exist."),
    AlreadyExists("A file or folder with that name already exists."),
    NotDirectory("That path is not a folder."),
    IsDirectory("That path is a folder, not a file."),
    DirectoryNotEmpty("That folder is not empty."),
    AccessDenied("Android refused access to that location."),
    IoFailure("The storage operation failed while reading or writing."),
    SizeMismatch("The copied size does not match the source size."),
    Cancelled("The operation was cancelled."),
    ConfirmationRequired("This action needs explicit confirmation first."),
    InsufficientSpace("The destination does not have room for this file."),
    UnsupportedInApp(
        "Android does not let apps do this. Use system Settings."
    ),
    UnsupportedMassStorage(
        "Raw mass storage access is not built into this version. " +
            "Mounted volumes still work."
    ),
    Unknown("Something went wrong with the USB operation.")
}

/** A value or a named failure. The only shape crossing the seam. */
sealed class UsbResult<out T> {
    data class Ok<out T>(val value: T) : UsbResult<T>()
    data class Err(val error: UsbError, val detail: String? = null) : UsbResult<Nothing>()

    val isOk: Boolean get() = this is Ok

    fun valueOrNull(): T? = (this as? Ok)?.value

    fun errorOrNull(): UsbError? = (this as? Err)?.error
}

/** Plain words for the standard USB class codes. */
object UsbClassNames {
    fun nameOf(classCode: Int): String = when (classCode) {
        0 -> "Defined at interface level"
        1 -> "Audio"
        2 -> "Communications"
        3 -> "Human interface"
        5 -> "Physical"
        6 -> "Still image"
        7 -> "Printer"
        8 -> "Mass storage"
        9 -> "Hub"
        10 -> "Communications data"
        11 -> "Smart card"
        13 -> "Content security"
        14 -> "Video"
        15 -> "Personal healthcare"
        16 -> "Audio and video"
        17 -> "Billboard"
        18 -> "Type C bridge"
        220 -> "Diagnostic"
        224 -> "Wireless"
        239 -> "Miscellaneous"
        254 -> "Application specific"
        255 -> "Vendor specific"
        else -> "Class " + classCode
    }

    fun endpointTypeName(type: Int): String = when (type) {
        0 -> "Control"
        1 -> "Isochronous"
        2 -> "Bulk"
        3 -> "Interrupt"
        else -> "Type " + type
    }
}

/** Raw class facts the classifier judges. Android code fills this in. */
data class UsbClassFacts(
    val vendorId: Int,
    val productId: Int,
    val deviceClass: Int,
    val deviceSubclass: Int,
    val deviceProtocol: Int,
    val interfaces: List<InterfaceFacts>
) {
    data class InterfaceFacts(
        val interfaceClass: Int,
        val interfaceSubclass: Int,
        val interfaceProtocol: Int
    )
}

/**
 * Judges what a device is from its class codes. Composite devices are
 * judged by their most useful interface, in a fixed priority order, so
 * a phone with storage and debugging interfaces reads as a phone and a
 * drive with a hub interface still reads as storage.
 */
object UsbClassifier {

    // Vendor ids that only make serial bridges in practice.
    private val serialVendors = setOf(
        0x0403, // FTDI
        0x10c4, // Silicon Labs CP210x
        0x1a86, // QinHeng CH340 family
        0x067b, // Prolific PL2303
        0x04d8  // Microchip serial bridges
    )

    private const val APPLE_VENDOR = 0x05ac

    fun classify(facts: UsbClassFacts): UsbDeviceKind {
        // A hub announces itself at device level and means it.
        if (facts.deviceClass == 9) return UsbDeviceKind.Hub

        // Phone signals win over the generic readings below. The debug
        // interface and the Apple mux interface only appear on phones
        // and tablets, and a still image interface from a phone vendor
        // is the photo and file road of a phone, not a camera.
        val hasDebugInterface = facts.interfaces.any {
            it.interfaceClass == 255 && it.interfaceSubclass == 66 &&
                it.interfaceProtocol == 1
        }
        if (hasDebugInterface) return UsbDeviceKind.Phone
        if (facts.vendorId == APPLE_VENDOR && facts.interfaces.isNotEmpty()) {
            return UsbDeviceKind.Phone
        }

        // Single purpose devices state their class at device level.
        deviceLevelKind(facts)?.let { return it }

        // Composite devices are judged interface by interface.
        val kinds = facts.interfaces.mapNotNull { interfaceKind(it, facts) }
        if (kinds.isEmpty()) {
            if (facts.vendorId in serialVendors) return UsbDeviceKind.Serial
            return UsbDeviceKind.Unknown
        }
        val priority = listOf(
            UsbDeviceKind.Storage,
            UsbDeviceKind.Camera,
            UsbDeviceKind.Audio,
            UsbDeviceKind.Network,
            UsbDeviceKind.Serial,
            UsbDeviceKind.Keyboard,
            UsbDeviceKind.Mouse,
            UsbDeviceKind.Printer,
            UsbDeviceKind.Hub,
            UsbDeviceKind.Phone
        )
        return priority.firstOrNull { it in kinds } ?: UsbDeviceKind.Unknown
    }

    private fun deviceLevelKind(facts: UsbClassFacts): UsbDeviceKind? =
        when (facts.deviceClass) {
            1 -> UsbDeviceKind.Audio
            3 -> hidKind(facts.deviceSubclass, facts.deviceProtocol)
            6 -> UsbDeviceKind.Camera
            7 -> UsbDeviceKind.Printer
            8 -> UsbDeviceKind.Storage
            14 -> UsbDeviceKind.Camera
            224 -> UsbDeviceKind.Network
            else -> null
        }

    private fun interfaceKind(
        iface: UsbClassFacts.InterfaceFacts,
        facts: UsbClassFacts
    ): UsbDeviceKind? = when (iface.interfaceClass) {
        1 -> UsbDeviceKind.Audio
        2 -> when (iface.interfaceSubclass) {
            // Abstract control model is the classic serial modem shape.
            2 -> UsbDeviceKind.Serial
            // Ethernet and network control models are network adapters.
            6, 13 -> UsbDeviceKind.Network
            else -> UsbDeviceKind.Serial
        }
        3 -> hidKind(iface.interfaceSubclass, iface.interfaceProtocol)
        6 -> UsbDeviceKind.Camera
        7 -> UsbDeviceKind.Printer
        8 -> UsbDeviceKind.Storage
        9 -> UsbDeviceKind.Hub
        10 -> UsbDeviceKind.Network
        14 -> UsbDeviceKind.Camera
        224 -> UsbDeviceKind.Network
        239 -> when {
            // Remote network driver interface specification.
            iface.interfaceSubclass == 2 && iface.interfaceProtocol == 1 ->
                UsbDeviceKind.Network
            // Active sync and media shapes ride on phones.
            iface.interfaceSubclass == 1 -> UsbDeviceKind.Phone
            else -> null
        }
        255 -> when {
            facts.vendorId in serialVendors -> UsbDeviceKind.Serial
            // Media transfer protocol sometimes hides vendor specific.
            iface.interfaceSubclass == 0 && iface.interfaceProtocol == 0 -> null
            else -> null
        }
        else -> null
    }

    private fun hidKind(subclass: Int, protocol: Int): UsbDeviceKind? =
        when {
            subclass == 1 && protocol == 1 -> UsbDeviceKind.Keyboard
            subclass == 1 && protocol == 2 -> UsbDeviceKind.Mouse
            // Other human interface gear has no honest bucket in our
            // kind list, so it stays unjudged at interface level.
            else -> null
        }
}

/**
 * Folds the platform grant and our remembered history into one state.
 * A live platform grant always wins. A remembered denial only counts
 * while the platform says no grant, so a later grant heals the state.
 */
fun resolvePermissionState(
    platformGranted: Boolean,
    rememberedGrant: Boolean,
    rememberedDenial: Boolean,
    askedThisSession: Boolean
): UsbPermissionState = when {
    platformGranted -> UsbPermissionState.Granted
    rememberedDenial -> UsbPermissionState.Denied
    askedThisSession -> UsbPermissionState.Denied
    rememberedGrant -> UsbPermissionState.NotRequested
    else -> UsbPermissionState.NotRequested
}
