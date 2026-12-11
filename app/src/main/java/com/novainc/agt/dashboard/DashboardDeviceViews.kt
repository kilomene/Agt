package com.novainc.agt.dashboard

/** Plain view records for the USB, SD card and RAM reliever
 * sections. Android facing readers shape real state into
 * these values, so pages and tests never touch platform
 * types and never invent a reading. */

data class UsbDeviceView(
    val id: String,
    val name: String,
    val kind: String,
    val vendorProduct: String,
    val permission: String,
    val className: String,
    val interfacesText: String,
    val serial: String?
)

data class VolumeView(
    val id: String,
    val name: String,
    val kind: String,
    val state: String,
    val setup: String,
    val access: String,
    val totalBytes: Long,
    val freeBytes: Long,
    val usedBytes: Long,
    val fileSystem: String?,
    val browsable: Boolean,
    val writable: Boolean
)

data class VolumeEntryView(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedMs: Long
)

data class AccessView(
    val mode: String,
    val explanation: String,
    val grantRoad: String,
    val reducedMode: String
)

data class PcLinkView(
    val kind: String,
    val summary: String,
    val connected: Boolean,
    val charging: Boolean,
    val batteryPercent: Int?
)

data class UsbPageView(
    val hostSupported: Boolean,
    val devices: List<UsbDeviceView>,
    val volumes: List<VolumeView>,
    val pcLink: PcLinkView,
    val access: AccessView,
    val listingVolumeId: String = "",
    val listingPath: String = "",
    val entries: List<VolumeEntryView> = emptyList(),
    val listingNote: String = ""
)

data class SdPageView(
    val card: VolumeView?,
    val volumes: List<VolumeView>,
    val access: AccessView,
    val listingPath: String = "",
    val entries: List<VolumeEntryView> = emptyList(),
    val listingNote: String = "",
    val query: String = "",
    val searchHits: List<VolumeEntryView> = emptyList(),
    val biggestFiles: List<VolumeEntryView> = emptyList(),
    val biggestFolders: List<VolumeEntryView> = emptyList(),
    val adminNote: String = ""
)

data class RamLoadView(
    val id: String,
    val name: String,
    val state: String,
    val memoryBytes: Long?,
    val unusedMs: Long,
    val browser: Boolean,
    val protectedByOwner: Boolean
)

data class RamLogView(
    val atMs: Long,
    val text: String
)

data class RamPageView(
    val memoryTotalBytes: Long,
    val memoryFreeBytes: Long,
    val loads: List<RamLoadView>,
    val log: List<RamLogView>,
    val autoEnabled: Boolean,
    val idleWindowMinutes: Long,
    val lastReliefMs: Long?,
    val lastMeasuredDiffBytes: Long?,
    val breakerNote: String = ""
)
