package com.novainc.agt.usb

import android.content.Context
import java.io.File

/**
 * One door for the coordinator. Dashboard and job code hold this and
 * reach devices, volumes, the SD card, the computer link and the
 * access standing without knowing which class serves which road.
 *
 * Construction takes the AGT storage folder the coordinator owns, so
 * copies between card, drive and AGT storage all address volumes by
 * id. The raw mass storage port defaults to the honest unsupported
 * standing until a libaums adapter is wired in.
 */
class UsbCore(
    context: Context,
    agtStorageRoot: File,
    val massStorage: MassStoragePort = UnsupportedMassStoragePort
) {
    val host: UsbHostController = UsbHostController(context)
    val volumes: MountedVolumes = MountedVolumes(context, agtStorageRoot)
    val pcLink: PcLinkReader = PcLinkReader(context)

    /** Everything at once, for a dashboard refresh or a job answer. */
    fun snapshot(): UsbSnapshot {
        val deviceList = host.listDevices().valueOrNull() ?: emptyList()
        val volumeList = volumes.listVolumes()
        return UsbSnapshot(
            hostSupported = host.hostSupported,
            devices = deviceList,
            volumes = volumeList,
            sdCard = volumes.sdCard(),
            pcLink = pcLink.read(),
            rawMassStorageAvailable = massStorage.available,
            takenAtMillis = System.currentTimeMillis(),
            storageAccess = volumes.accessState()
        )
    }

    fun accessState(): StorageAccessState = volumes.accessState()
}
