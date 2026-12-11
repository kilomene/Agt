package com.novainc.agt.usb

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Storage models shared by USB drives and the SD card. One browser and
 * one copy engine serve both, so the shapes here speak of volumes and
 * entries rather than of any one plug or slot.
 */

/** Where a volume physically lives. */
enum class VolumeKind(val label: String) {
    SdCard("SD card"),
    UsbDrive("USB drive"),
    Internal("Internal storage"),
    OtherRemovable("Removable storage"),
    Unknown("Storage")
}

/** Mount standing of a volume, said plainly. */
enum class VolumeState(val label: String) {
    Mounted("Mounted"),
    MountedReadOnly("Mounted read only"),
    Unmounted("Not mounted"),
    Missing("Missing"),
    Checking("Checking"),
    Ejecting("Ejecting"),
    Unknown("State unknown")
}

/** How Android set the volume up, where the platform exposes it. */
enum class VolumeSetup(val label: String) {
    Portable("Portable storage"),
    Adopted("Adopted as internal storage"),
    PrimaryInternal("Primary internal storage"),
    Unknown("Setup not exposed")
}

/**
 * How much of a volume AGT may actually touch right now. Full volume
 * means the whole root. App folder only is the reduced mode Android
 * allows without broad storage access, and it still browses and
 * copies inside the AGT folder on that volume.
 */
enum class VolumeAccess(val label: String) {
    FullVolume("Full volume access"),
    AppFolderOnly("AGT folder only"),
    None("No access")
}

/**
 * One storage volume. Sizes are bytes, and a size of zero with a state
 * other than mounted means the platform could not read the volume, not
 * that the volume is empty. The root path is present only when the
 * volume is mounted and the platform gave us a real folder.
 */
data class StorageVolumeInfo(
    val id: String,
    val name: String,
    val kind: VolumeKind,
    val state: VolumeState,
    val setup: VolumeSetup,
    val removable: Boolean,
    val primary: Boolean,
    val emulated: Boolean,
    val rootPath: String?,
    val totalBytes: Long,
    val freeBytes: Long,
    val fileSystemName: String?,
    val appFolderPath: String? = null,
    val access: VolumeAccess = VolumeAccess.None
) {
    /** The folder operations actually start from for this volume. */
    val effectiveRootPath: String?
        get() = when (access) {
            VolumeAccess.FullVolume -> rootPath
            VolumeAccess.AppFolderOnly -> appFolderPath
            VolumeAccess.None -> null
        }
    val usedBytes: Long
        get() = if (totalBytes > 0 && freeBytes in 0..totalBytes) {
            totalBytes - freeBytes
        } else {
            0L
        }

    val browsable: Boolean
        get() = (state == VolumeState.Mounted ||
            state == VolumeState.MountedReadOnly) &&
            effectiveRootPath != null

    val writable: Boolean
        get() = state == VolumeState.Mounted && effectiveRootPath != null
}

/** Raw volume facts the classifier judges. Android code fills this in. */
data class VolumeFacts(
    val removable: Boolean,
    val primary: Boolean,
    val emulated: Boolean,
    val stateText: String?,
    val description: String?,
    val rootPath: String?,
    val uuid: String?
)

/**
 * Judges volume kind, state and setup from platform facts. The honest
 * limit matters here. Android does not label a volume as SD or USB in
 * its public API, so the description text and the mount path are the
 * evidence, and when neither speaks we say removable storage rather
 * than guess.
 */
object VolumeClassifier {

    fun kindOf(facts: VolumeFacts): VolumeKind {
        if (facts.primary && facts.emulated) return VolumeKind.Internal
        if (facts.primary && !facts.removable) return VolumeKind.Internal
        val text = ((facts.description ?: "") + " " + (facts.rootPath ?: ""))
            .lowercase()
        val looksLikeCard = text.contains("sd card") ||
            text.contains("sdcard") && facts.removable ||
            text.contains("microsd") ||
            text.contains("micro sd") ||
            text.contains("tf card") ||
            text.contains("/storage/sdcard") && facts.removable
        if (facts.removable && looksLikeCard) return VolumeKind.SdCard
        val looksLikeUsb = text.contains("usb") ||
            text.contains("otg") ||
            text.contains("flash drive")
        if (facts.removable && looksLikeUsb) return VolumeKind.UsbDrive
        if (facts.removable) return VolumeKind.OtherRemovable
        return VolumeKind.Unknown
    }

    fun stateOf(stateText: String?, rootExists: Boolean): VolumeState =
        when (stateText) {
            "mounted" -> VolumeState.Mounted
            "mounted_ro" -> VolumeState.MountedReadOnly
            "unmounted" -> VolumeState.Unmounted
            "removed", "bad_removal", "nofs", "unmountable" ->
                VolumeState.Missing
            "checking" -> VolumeState.Checking
            "ejecting" -> VolumeState.Ejecting
            null -> if (rootExists) VolumeState.Mounted else VolumeState.Unknown
            else -> VolumeState.Unknown
        }

    fun setupOf(facts: VolumeFacts): VolumeSetup = when {
        facts.primary && facts.emulated -> VolumeSetup.PrimaryInternal
        facts.primary && !facts.removable -> VolumeSetup.Adopted
        facts.removable -> VolumeSetup.Portable
        else -> VolumeSetup.Unknown
    }
}

/** One file or folder inside a volume. Paths are volume relative. */
data class StorageEntry(
    val name: String,
    val relativePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedAtMillis: Long,
    val readable: Boolean,
    val writable: Boolean
)

/**
 * A bounded folder listing. The total count is what the folder holds,
 * the entries are the shaped page we hand back, and truncated says
 * plainly when the page is smaller than the folder.
 */
data class StorageListing(
    val volumeId: String,
    val relativePath: String,
    val entries: List<StorageEntry>,
    val totalCount: Int,
    val truncated: Boolean
)

object ListingShaper {
    const val DEFAULT_LIMIT = 500
    const val MAX_LIMIT = 2000

    /**
     * Folders first, then files, each group by name without case
     * sensitivity, cut to the bound. The bound is clamped so a caller
     * can never ask for an unbounded page by accident.
     */
    fun shape(
        volumeId: String,
        relativePath: String,
        all: List<StorageEntry>,
        limit: Int = DEFAULT_LIMIT
    ): StorageListing {
        val bound = limit.coerceIn(1, MAX_LIMIT)
        val sorted = all.sortedWith(
            compareByDescending<StorageEntry> { it.isDirectory }
                .thenBy { it.name.lowercase() }
        )
        return StorageListing(
            volumeId = volumeId,
            relativePath = relativePath,
            entries = sorted.take(bound),
            totalCount = all.size,
            truncated = all.size > bound
        )
    }
}

/**
 * Guards every path that crosses the seam. A relative path must stay
 * inside its volume root after canonical resolution, and a single name
 * must be a plain name with no separators and no dot segments.
 */
object PathGuard {

    fun validateName(name: String): UsbResult<String> {
        val trimmed = name.trim()
        return when {
            trimmed.isEmpty() ->
                UsbResult.Err(UsbError.InvalidName, "The name is empty.")
            trimmed == "." || trimmed == ".." ->
                UsbResult.Err(UsbError.InvalidName, "Dot names are not allowed.")
            trimmed.contains('/') || trimmed.contains('\\') ->
                UsbResult.Err(
                    UsbError.InvalidName,
                    "A name cannot contain a path separator."
                )
            trimmed.contains('\u0000') ->
                UsbResult.Err(UsbError.InvalidName, "The name holds a null byte.")
            else -> UsbResult.Ok(trimmed)
        }
    }

    /**
     * Resolves a volume relative path against the root and proves the
     * result stays inside. An empty relative path means the root.
     */
    fun resolveInside(root: File, relativePath: String): UsbResult<File> {
        val clean = relativePath.trim().trim('/')
        if (clean.isEmpty() || clean == ".") {
            return UsbResult.Ok(root)
        }
        val segments = clean.split('/')
        for (segment in segments) {
            if (segment.isEmpty() || segment == "." || segment == "..") {
                return UsbResult.Err(
                    UsbError.PathEscapesRoot,
                    "The path holds a segment that is not allowed."
                )
            }
            if (segment.contains('\\') || segment.contains('\u0000')) {
                return UsbResult.Err(
                    UsbError.PathEscapesRoot,
                    "The path holds a character that is not allowed."
                )
            }
        }
        return try {
            val rootCanon = root.canonicalFile
            var target = rootCanon
            for (segment in segments) {
                target = File(target, segment)
            }
            val targetCanon = target.canonicalFile
            val rootPath = rootCanon.path
            if (targetCanon.path == rootPath ||
                targetCanon.path.startsWith(rootPath + File.separator)
            ) {
                UsbResult.Ok(targetCanon)
            } else {
                UsbResult.Err(
                    UsbError.PathEscapesRoot,
                    "The path leaves the storage volume."
                )
            }
        } catch (e: IOException) {
            UsbResult.Err(UsbError.IoFailure, e.message)
        } catch (e: SecurityException) {
            UsbResult.Err(UsbError.AccessDenied, e.message)
        }
    }

    /** Volume relative path text for a file known to sit inside root. */
    fun relativePathOf(root: File, file: File): String {
        val rootPath = root.canonicalFile.path
        val filePath = file.canonicalFile.path
        if (filePath == rootPath) return ""
        val prefix = rootPath + File.separator
        return if (filePath.startsWith(prefix)) {
            filePath.removePrefix(prefix).replace(File.separatorChar, '/')
        } else {
            file.name
        }
    }
}

/** Progress of one copy, reported as bytes move. */
data class CopyProgress(
    val bytesCopied: Long,
    val totalBytes: Long,
    val currentName: String
) {
    /** Whole percent, or a negative value when the total is unknown. */
    val percent: Int
        get() = if (totalBytes > 0) {
            ((bytesCopied * 100) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            -1
        }
}

/** What one finished copy actually did. */
data class CopyResult(
    val sourceName: String,
    val destinationPath: String,
    val bytesCopied: Long,
    val verified: Boolean,
    val replacedExisting: Boolean
)

/**
 * A copy decision made before any byte moves, so the dashboard and
 * jobs can show the plan and the core can refuse early with a named
 * state instead of failing halfway.
 */
data class CopyPlan(
    val sourceName: String,
    val sourceBytes: Long,
    val destinationName: String,
    val destinationExists: Boolean,
    val overwriteConfirmed: Boolean,
    val destinationFreeBytes: Long
) {
    fun refusal(): UsbError? = when {
        destinationExists && !overwriteConfirmed -> UsbError.AlreadyExists
        sourceBytes > 0 && destinationFreeBytes in 0 until sourceBytes ->
            UsbError.InsufficientSpace
        else -> null
    }

    val refusalDetail: String?
        get() = when (refusal()) {
            UsbError.AlreadyExists ->
                "The destination exists and overwrite was not confirmed."
            UsbError.InsufficientSpace ->
                "The destination does not have room for this file."
            else -> null
        }
}

object CopyPlanner {
    fun plan(
        sourceName: String,
        sourceBytes: Long,
        destinationName: String,
        destinationExists: Boolean,
        overwriteConfirmed: Boolean,
        destinationFreeBytes: Long
    ): UsbResult<CopyPlan> {
        val nameCheck = PathGuard.validateName(destinationName)
        if (nameCheck is UsbResult.Err) return nameCheck
        val plan = CopyPlan(
            sourceName = sourceName,
            sourceBytes = sourceBytes,
            destinationName = (nameCheck as UsbResult.Ok).value,
            destinationExists = destinationExists,
            overwriteConfirmed = overwriteConfirmed,
            destinationFreeBytes = destinationFreeBytes
        )
        val refusal = plan.refusal()
        return if (refusal == null) {
            UsbResult.Ok(plan)
        } else {
            UsbResult.Err(refusal, plan.refusalDetail)
        }
    }
}

/**
 * The streamed copy engine both roads share. Chunks move through a
 * fixed buffer, progress fires as bytes land, a cancel check runs per
 * chunk, and the byte count is verified against the known source size
 * before success is claimed. A device pulled mid copy surfaces as an
 * input or output failure here and the caller names it precisely.
 */
object StreamCopier {
    const val CHUNK_BYTES = 128 * 1024

    fun copy(
        input: InputStream,
        output: OutputStream,
        totalBytes: Long,
        currentName: String,
        isCancelled: () -> Boolean = { false },
        onProgress: (CopyProgress) -> Unit = {}
    ): UsbResult<Long> {
        val buffer = ByteArray(CHUNK_BYTES)
        var copied = 0L
        return try {
            while (true) {
                if (isCancelled()) {
                    return UsbResult.Err(UsbError.Cancelled)
                }
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                output.write(buffer, 0, read)
                copied += read
                onProgress(CopyProgress(copied, totalBytes, currentName))
            }
            output.flush()
            if (totalBytes > 0 && copied != totalBytes) {
                UsbResult.Err(
                    UsbError.SizeMismatch,
                    "Copied " + copied + " bytes but the source holds " +
                        totalBytes + " bytes."
                )
            } else {
                UsbResult.Ok(copied)
            }
        } catch (e: IOException) {
            UsbResult.Err(UsbError.IoFailure, e.message)
        } catch (e: SecurityException) {
            UsbResult.Err(UsbError.AccessDenied, e.message)
        }
    }
}

/** One search hit, with the folder it was found in. */
data class StorageSearchHit(
    val entry: StorageEntry,
    val parentRelativePath: String
)

/**
 * Bounded name search and biggest items shaping over entry streams.
 * The walk itself lives in Android facing code. These pure helpers
 * decide matching, bounds and ranking so tests can prove them.
 */
object StorageSearch {
    const val DEFAULT_HIT_LIMIT = 200
    const val MAX_HIT_LIMIT = 1000
    const val DEFAULT_VISIT_LIMIT = 20000
    const val MAX_VISIT_LIMIT = 100000

    fun matches(name: String, query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return false
        return name.lowercase().contains(q)
    }

    fun clampHitLimit(limit: Int): Int = limit.coerceIn(1, MAX_HIT_LIMIT)

    fun clampVisitLimit(limit: Int): Int = limit.coerceIn(1, MAX_VISIT_LIMIT)
}

/** A folder with the total size of everything under it. */
data class FolderSize(
    val relativePath: String,
    val name: String,
    val totalBytes: Long,
    val fileCount: Int
)

object BiggestShaper {
    const val DEFAULT_LIMIT = 20
    const val MAX_LIMIT = 100

    fun biggestFiles(
        files: List<StorageEntry>,
        limit: Int = DEFAULT_LIMIT
    ): List<StorageEntry> {
        val bound = limit.coerceIn(1, MAX_LIMIT)
        return files
            .filter { !it.isDirectory }
            .sortedByDescending { it.sizeBytes }
            .take(bound)
    }

    fun biggestFolders(
        folders: List<FolderSize>,
        limit: Int = DEFAULT_LIMIT
    ): List<FolderSize> {
        val bound = limit.coerceIn(1, MAX_LIMIT)
        return folders
            .sortedByDescending { it.totalBytes }
            .take(bound)
    }
}

/**
 * The seam for raw mass storage access to a USB drive that Android has
 * not mounted, for example a FAT32 stick the system refuses to mount.
 * The mounted volume road does not need this port. A future adapter
 * backed by the libaums library can implement it without touching any
 * caller, because every operation already speaks our models.
 *
 * Adapter notes for the coordinator, verified against the published
 * artifact. Coordinate me.jahnen.libaums core version 0.10.0 on Maven
 * Central. Entry point UsbMassStorageDevice.getMassStorageDevices with
 * a Context, then device.usbDevice for the permission request, then
 * device.init, then device.partitions first fileSystem rootDirectory.
 * Files are UsbFile values with listFiles, createFile, createDirectory
 * and delete, and streams come from UsbFileInputStream and
 * UsbFileOutputStream in the fs package. FAT32 is the supported file
 * system. The adapter must map those calls onto this port and must
 * close the device when the drive leaves.
 */
interface MassStoragePort {
    /** True only when a real raw access adapter is wired in. */
    val available: Boolean

    fun listRawVolumes(deviceId: String): UsbResult<List<StorageVolumeInfo>>

    fun listEntries(
        deviceId: String,
        relativePath: String,
        limit: Int
    ): UsbResult<StorageListing>
}

/**
 * The honest standing until the coordinator adds the libaums
 * dependency and its adapter. Mounted volumes are unaffected.
 */
object UnsupportedMassStoragePort : MassStoragePort {
    override val available: Boolean = false

    override fun listRawVolumes(
        deviceId: String
    ): UsbResult<List<StorageVolumeInfo>> =
        UsbResult.Err(UsbError.UnsupportedMassStorage)

    override fun listEntries(
        deviceId: String,
        relativePath: String,
        limit: Int
    ): UsbResult<StorageListing> =
        UsbResult.Err(UsbError.UnsupportedMassStorage)
}

/**
 * Format and eject standing for a card or drive. Android gives a
 * normal app no public road to format or eject a volume, so the core
 * says so plainly and carries the exact system settings path the
 * owner can walk. Wording varies a little by brand, and the text
 * names the common labels for each step.
 */
data class VolumeAdminState(
    val formatSupportedInApp: Boolean,
    val ejectSupportedInApp: Boolean,
    val formatSettingsPath: String,
    val ejectSettingsPath: String,
    val note: String
)

object VolumeAdmin {
    fun stateFor(volume: StorageVolumeInfo): VolumeAdminState {
        val name = volume.name.ifBlank { volume.kind.label }
        return VolumeAdminState(
            formatSupportedInApp = false,
            ejectSupportedInApp = false,
            formatSettingsPath =
                "Open Settings, tap Storage, tap " + name +
                    ", open the menu, tap Storage settings, then tap " +
                    "Format. Formatting erases everything on it.",
            ejectSettingsPath =
                "Open Settings, tap Storage, tap " + name +
                    ", then tap Eject or Unmount. Wait for Android " +
                    "to confirm before removing it.",
            note =
                "Android does not let apps format or eject storage " +
                    "volumes, so this happens in system Settings. " +
                    "Menu labels vary a little by phone brand."
        )
    }
}
