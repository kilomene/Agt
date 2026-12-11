package com.novainc.agt.usb

/**
 * The phone into a computer road, shaped honestly from public facts
 * only. Android exposes the USB state broadcast with connected and
 * configured flags plus one boolean per active function, and the
 * battery broadcast says whether power arrives over USB and whether
 * the phone is charging. The current function getter on the platform
 * manager is hidden and system only, so we never call it.
 */

/** What the cable to a computer is doing right now. */
enum class PcLinkKind(val label: String) {
    NotConnected("Not connected to a computer"),
    ChargingOnly("Connected for charging only"),
    FileTransfer("Connected for file transfer"),
    PhotoTransfer("Connected for photo transfer"),
    Debugging("Connected with debugging on"),
    Tethering("Sharing internet over USB"),
    Midi("Connected as a MIDI device"),
    Accessory("Connected as a USB accessory"),
    ConnectedUnknown("Connected, purpose not exposed")
}

/** Raw public facts. Android code fills this in from sticky intents. */
data class PcLinkFacts(
    val usbStateSeen: Boolean,
    val connected: Boolean,
    val configured: Boolean,
    val functions: Set<String>,
    val batteryPluggedUsb: Boolean,
    val charging: Boolean,
    val batteryPercent: Int?
)

/** The shaped standing the dashboard and jobs consume. */
data class PcLinkState(
    val kind: PcLinkKind,
    val connected: Boolean,
    val configured: Boolean,
    val functions: List<String>,
    val charging: Boolean,
    val batteryPercent: Int?,
    val summary: String
)

object PcLinkShaper {

    // Function names Android uses in the USB state broadcast extras.
    const val FUNCTION_MTP = "mtp"
    const val FUNCTION_PTP = "ptp"
    const val FUNCTION_ADB = "adb"
    const val FUNCTION_RNDIS = "rndis"
    const val FUNCTION_MIDI = "midi"
    const val FUNCTION_ACCESSORY = "accessory"
    const val FUNCTION_AUDIO_SOURCE = "audio_source"

    val knownFunctions: List<String> = listOf(
        FUNCTION_MTP,
        FUNCTION_PTP,
        FUNCTION_ADB,
        FUNCTION_RNDIS,
        FUNCTION_MIDI,
        FUNCTION_ACCESSORY,
        FUNCTION_AUDIO_SOURCE
    )

    fun functionLabel(function: String): String = when (function) {
        FUNCTION_MTP -> "File transfer"
        FUNCTION_PTP -> "Photo transfer"
        FUNCTION_ADB -> "Debugging"
        FUNCTION_RNDIS -> "Internet sharing"
        FUNCTION_MIDI -> "MIDI"
        FUNCTION_ACCESSORY -> "Accessory"
        FUNCTION_AUDIO_SOURCE -> "Audio source"
        else -> function
    }

    fun shape(facts: PcLinkFacts): PcLinkState {
        val functions = facts.functions
            .map { it.lowercase() }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
        val connected = facts.connected || facts.batteryPluggedUsb ||
            functions.isNotEmpty()
        val kind = when {
            !connected -> PcLinkKind.NotConnected
            FUNCTION_RNDIS in functions -> PcLinkKind.Tethering
            FUNCTION_MTP in functions -> PcLinkKind.FileTransfer
            FUNCTION_PTP in functions -> PcLinkKind.PhotoTransfer
            FUNCTION_ADB in functions -> PcLinkKind.Debugging
            FUNCTION_MIDI in functions -> PcLinkKind.Midi
            FUNCTION_ACCESSORY in functions -> PcLinkKind.Accessory
            facts.batteryPluggedUsb || facts.charging ->
                PcLinkKind.ChargingOnly
            facts.usbStateSeen && facts.connected ->
                PcLinkKind.ConnectedUnknown
            else -> PcLinkKind.ConnectedUnknown
        }
        val summary = buildSummary(kind, functions, facts)
        return PcLinkState(
            kind = kind,
            connected = connected,
            configured = facts.configured,
            functions = functions,
            charging = facts.charging,
            batteryPercent = facts.batteryPercent,
            summary = summary
        )
    }

    private fun buildSummary(
        kind: PcLinkKind,
        functions: List<String>,
        facts: PcLinkFacts
    ): String {
        val base = kind.label + "."
        val extras = mutableListOf<String>()
        if (functions.size > 1) {
            extras.add(
                "Active functions: " +
                    functions.joinToString(", ") { functionLabel(it) } + "."
            )
        }
        if (kind != PcLinkKind.NotConnected && facts.charging) {
            extras.add("Charging.")
        }
        if (kind == PcLinkKind.ChargingOnly && !facts.configured) {
            extras.add(
                "No file or debugging function is exposed, so the " +
                    "computer sees power only."
            )
        }
        return (listOf(base) + extras).joinToString(" ")
    }
}

/**
 * One snapshot of everything USB and storage, the shape a dashboard
 * refresh or a job answer carries in one piece.
 */
data class UsbSnapshot(
    val hostSupported: Boolean,
    val devices: List<UsbDeviceInfo>,
    val volumes: List<StorageVolumeInfo>,
    val sdCard: StorageVolumeInfo?,
    val pcLink: PcLinkState,
    val rawMassStorageAvailable: Boolean,
    val takenAtMillis: Long,
    val storageAccess: StorageAccessState? = null
)
