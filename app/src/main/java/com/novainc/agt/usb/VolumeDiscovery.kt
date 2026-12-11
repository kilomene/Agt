package com.novainc.agt.usb

import java.io.File

/**
 * Volume discovery from three roads merged into one list. The storage
 * manager declares volumes with descriptions and states. A scan of
 * the public storage folder finds volume folders the manager missed.
 * Raw mount names from the kernel mount table find volumes whose
 * public alias is missing or unreadable. Merging dedupes by canonical
 * path and by volume uuid, and a readable raw mount replaces an
 * unreadable public root for the same volume.
 *
 * This file is pure. Android facing code gathers the three inputs and
 * shapes the merged candidates into volume models.
 */

/** One volume candidate from any discovery road. */
data class VolumeCandidate(
    val rootPath: String,
    val uuid: String?,
    val description: String?,
    val removable: Boolean,
    val primary: Boolean,
    val emulated: Boolean,
    val stateText: String?,
    val fromRawMount: Boolean = false
)

object VolumeDiscovery {

    // Volume folder names are filesystem uuids in a few shapes.
    private val volumeDirName = Regex(
        "[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}" +
            "|[0-9A-Fa-f]{16}" +
            "|[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}" +
            "-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}"
    )

    fun isVolumeDirName(name: String): Boolean {
        return volumeDirName.matches(name)
    }

    /** Mounted states a browser can use. Read only media still counts. */
    fun isUsableState(stateText: String?): Boolean {
        return stateText == "mounted" || stateText == "mounted_ro"
    }

    /**
     * Readable uuid named folders directly under the public storage
     * folder. Names like emulated and self are platform aliases, not
     * volumes, and the uuid shape check keeps them out.
     */
    fun scanStorageFolder(storageFolder: File): List<File> {
        val children = try {
            storageFolder.listFiles()
        } catch (e: SecurityException) {
            null
        } ?: return emptyList()
        return children
            .filter { isVolumeDirName(it.name) && it.isDirectory && it.canRead() }
            .sortedBy { it.name }
    }

    /**
     * Volume uuids mounted at the raw media folder, read from kernel
     * mount table lines. Only direct children count. Deeper mounts
     * belong to something else.
     */
    fun rawMountNames(lines: Sequence<String>): List<String> {
        val prefix = "/mnt/media_rw/"
        return lines.mapNotNull { line ->
            val fields = line.split(' ')
            val mountPoint = fields.getOrNull(4) ?: return@mapNotNull null
            if (!mountPoint.startsWith(prefix)) return@mapNotNull null
            val name = mountPoint.removePrefix(prefix)
            if (name.contains('/')) return@mapNotNull null
            name.takeIf { isVolumeDirName(it) }
        }.distinct().toList()
    }

    /**
     * Raw mount folders for known uuids plus whatever the mount table
     * named. A known uuid is probed directly because the parent may
     * allow search without allowing listing. Only readable folders
     * that are their own canonical path survive, so a symlink cannot
     * smuggle a different place in as a volume.
     */
    fun scanRawMounts(
        mediaRwFolder: File,
        knownUuids: List<String>,
        mountNames: () -> List<String> = { emptyList() }
    ): List<File> {
        return try {
            val parent = mediaRwFolder.canonicalFile
            val listed = try {
                parent.list()?.toList()
            } catch (e: SecurityException) {
                null
            }
            val names = (listed ?: mountNames()) + knownUuids
            names.asSequence()
                .filter { isVolumeDirName(it) }
                .distinct()
                .sorted()
                .map { File(parent, it) }
                .filter { dir ->
                    dir.isDirectory && dir.canRead() && dir.canExecute() &&
                        try {
                            dir.canonicalFile == dir
                        } catch (e: Exception) {
                            false
                        }
                }
                .toList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Merges the three roads. Declared volumes keep their order and
     * their descriptions. Scanned folders not already covered join as
     * removable volumes. A raw mount for a declared volume replaces
     * the public root only when that root cannot be read, and a raw
     * mount for no declared volume joins as its own removable volume.
     */
    fun merge(
        declared: List<VolumeCandidate>,
        scanned: List<File>,
        rawMounts: List<File> = emptyList()
    ): List<VolumeCandidate> {
        val merged = declared.toMutableList()
        val knownPaths = declared
            .map { canonicalPath(File(it.rootPath)) }
            .toMutableSet()
        val knownUuids = declared
            .mapNotNull { it.uuid?.lowercase() }
            .toMutableSet()

        for (dir in scanned) {
            val path = canonicalPath(dir)
            val uuid = dir.name.lowercase()
            if (uuid in knownUuids && path !in knownPaths) {
                // A readable scanned folder proves the volume is
                // mounted even when the declared state lagged behind.
                val index = merged.indexOfFirst {
                    it.uuid?.lowercase() == uuid
                }
                if (index >= 0 && !isUsableState(merged[index].stateText)) {
                    merged[index] = merged[index].copy(
                        rootPath = dir.path, stateText = "mounted"
                    )
                    knownPaths.add(path)
                }
                continue
            }
            if (path in knownPaths || uuid in knownUuids) continue
            knownPaths.add(path)
            knownUuids.add(uuid)
            merged.add(scannedCandidate(dir, fromRawMount = false))
        }

        for (dir in rawMounts) {
            val uuid = dir.name.lowercase()
            val sameIndex = merged.indexOfFirst {
                it.removable &&
                    (it.uuid?.lowercase() == uuid ||
                        File(it.rootPath).name.lowercase() == uuid)
            }
            if (sameIndex < 0) {
                val path = canonicalPath(dir)
                if (path in knownPaths) continue
                knownPaths.add(path)
                knownUuids.add(uuid)
                merged.add(scannedCandidate(dir, fromRawMount = true))
            } else {
                val existing = merged[sameIndex]
                val publicRoot = File(existing.rootPath)
                val publicUsable = publicRoot.isDirectory &&
                    publicRoot.canRead() && publicRoot.canExecute()
                if (!publicUsable) {
                    knownPaths.remove(canonicalPath(publicRoot))
                    knownPaths.add(canonicalPath(dir))
                    merged[sameIndex] = existing.copy(
                        rootPath = dir.path,
                        stateText = existing.stateText ?: "mounted",
                        fromRawMount = true
                    )
                }
            }
        }
        return merged
    }

    /**
     * File system name for one mount point from kernel mount table
     * lines, in plain display form. Unknown types come back as the
     * kernel named them. No matching mount means null.
     */
    fun fileSystemNameForMount(
        lines: List<String>,
        mountPoint: String
    ): String? {
        for (line in lines) {
            val fields = line.split(' ')
            if (fields.getOrNull(4) != mountPoint) continue
            val separator = fields.indexOf("-")
            if (separator < 0) continue
            val raw = fields.getOrNull(separator + 1) ?: continue
            return when (raw.lowercase()) {
                "vfat" -> "FAT"
                "exfat" -> "exFAT"
                "ntfs", "ntfs3" -> "NTFS"
                "ext4" -> "ext4"
                "f2fs" -> "F2FS"
                "sdcardfs", "fuse" -> null
                else -> raw
            }
        }
        return null
    }

    private fun scannedCandidate(
        dir: File,
        fromRawMount: Boolean
    ): VolumeCandidate {
        return VolumeCandidate(
            rootPath = dir.path,
            uuid = dir.name,
            description = null,
            removable = true,
            primary = false,
            emulated = false,
            stateText = "mounted",
            fromRawMount = fromRawMount
        )
    }

    private fun canonicalPath(file: File): String {
        return try {
            file.canonicalPath
        } catch (e: Exception) {
            file.absolutePath
        }
    }
}

/** Broad storage access standing, with owner facing plain words. */
enum class StorageAccessMode(val label: String) {
    FullAccess("Full storage access granted"),
    LegacyAccess("Storage permission granted"),
    AppFolderOnly("Reduced mode, AGT folders only"),
    Unknown("Storage access unknown")
}

/**
 * What AGT may touch and what the owner can grant, said plainly.
 * Nothing here grants anything. The coordinator shows the explanation
 * on screen and only opens the system grant road when the owner taps.
 */
data class StorageAccessState(
    val mode: StorageAccessMode,
    val allFilesAccessGranted: Boolean,
    val legacyWriteGranted: Boolean,
    val explanation: String,
    val grantRoadText: String,
    val reducedModeText: String
)

object StorageAccessShaper {

    /**
     * Folds platform facts into the access standing. All files access
     * is the broad road on newer Android. The legacy write permission
     * is the broad road on older Android and still matters for an app
     * pinned to an old target level. Without either, AGT keeps its
     * own folder on every volume and nothing more.
     */
    fun shape(
        sdkInt: Int,
        allFilesAccessGranted: Boolean,
        legacyWriteGranted: Boolean
    ): StorageAccessState {
        val mode = when {
            sdkInt >= 30 && allFilesAccessGranted ->
                StorageAccessMode.FullAccess
            legacyWriteGranted -> StorageAccessMode.LegacyAccess
            else -> StorageAccessMode.AppFolderOnly
        }
        val explanation = when (mode) {
            StorageAccessMode.FullAccess ->
                "AGT can browse and copy files across the whole SD " +
                    "card and any USB drive you plug in."
            StorageAccessMode.LegacyAccess ->
                "AGT holds the storage permission, so it can browse " +
                    "and copy files on shared storage. Some card and " +
                    "drive folders may still refuse writes, and those " +
                    "refusals are shown plainly."
            StorageAccessMode.AppFolderOnly ->
                "AGT can only use its own folder on the SD card and " +
                    "on USB drives. The rest of each volume stays " +
                    "closed until you grant broader access."
            StorageAccessMode.Unknown ->
                "Storage access standing could not be read."
        }
        val grantRoad = if (sdkInt >= 30) {
            "Tap grant and Android opens the All files access " +
                "screen for AGT. Turn it on there and come back. " +
                "Nothing is granted until you do."
        } else {
            "Tap grant and Android asks for the storage " +
                "permission. Nothing is granted until you allow it."
        }
        return StorageAccessState(
            mode = mode,
            allFilesAccessGranted = allFilesAccessGranted,
            legacyWriteGranted = legacyWriteGranted,
            explanation = explanation,
            grantRoadText = grantRoad,
            reducedModeText =
                "Without the grant, browsing and copying still work " +
                    "inside the AGT folder on each card and drive."
        )
    }
}
