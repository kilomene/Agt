package com.novainc.agt.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.storage.StorageVolume
import android.provider.Settings
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors

/**
 * The mounted volume road shared by USB drives and the SD card.
 * Android mounts most sticks and cards itself. This class surfaces
 * those volumes through the storage manager, browses them, and moves
 * files both ways between any two volumes, including the AGT storage
 * folder the coordinator hands in as its own volume.
 *
 * Honest limits. Direct folder access to a removable volume root
 * depends on the Android version and the storage permissions the app
 * holds. When Android refuses, operations return the access denied
 * state rather than pretending. Formatting and ejecting have no app
 * road at all and return the unsupported state with the settings
 * path text.
 *
 * Threading note for the coordinator. Copy, search and biggest walks
 * block. Run them off the main thread. Volume change callbacks arrive
 * on the main thread.
 */
class MountedVolumes(
    context: Context,
    private val agtStorageRoot: File
) {

    interface Listener {
        fun onVolumesChanged(volumes: List<StorageVolumeInfo>)
    }

    /** Biggest files and folders from one bounded walk. */
    data class BiggestReport(
        val files: List<StorageEntry>,
        val folders: List<FolderSize>,
        val visitedCount: Int,
        val truncated: Boolean
    )

    private val appContext: Context = context.applicationContext
    private val storageManager: StorageManager? =
        appContext.getSystemService(Context.STORAGE_SERVICE) as? StorageManager

    private var listener: Listener? = null
    private var mediaReceiver: BroadcastReceiver? = null
    private var volumeCallback: Any? = null

    /**
     * Every volume from the three discovery roads merged, plus AGT
     * storage. Declared volumes keep their state even when unmounted
     * or missing, so a card slot with no card still shows honestly.
     * Scanned and raw mount folders only join when readable.
     */
    fun listVolumes(): List<StorageVolumeInfo> {
        val volumes = mutableListOf<StorageVolumeInfo>()
        val manager = storageManager
        val declared = mutableListOf<VolumeCandidate>()
        val systemVolumes = mutableListOf<StorageVolume>()
        if (manager != null) {
            try {
                systemVolumes.addAll(manager.storageVolumes)
            } catch (e: Exception) {
                // Discovery continues on the other roads.
            }
        }
        for (volume in systemVolumes) {
            declared.add(candidateOf(volume))
        }
        val scanned = VolumeDiscovery.scanStorageFolder(File("/storage"))
        val rawMounts = if (Build.VERSION.SDK_INT >= 30 &&
            accessState().allFilesAccessGranted
        ) {
            val uuids = systemVolumes
                .filter { !it.isPrimary && it.isRemovable }
                .mapNotNull { it.uuid }
            VolumeDiscovery.scanRawMounts(File("/mnt/media_rw"), uuids) {
                try {
                    File("/proc/self/mountinfo").useLines { lines ->
                        VolumeDiscovery.rawMountNames(lines)
                    }
                } catch (e: Exception) {
                    emptyList()
                }
            }
        } else {
            emptyList()
        }
        val merged = VolumeDiscovery.merge(declared, scanned, rawMounts)
        for (candidate in merged) {
            volumes.add(shapeCandidate(candidate))
        }
        volumes.add(agtVolume())
        return volumes.sortedWith(
            compareBy<StorageVolumeInfo> { it.kind.ordinal }
                .thenBy { it.name.lowercase() }
        )
    }

    /** Broad storage access standing with owner facing words. */
    fun accessState(): StorageAccessState {
        val allFiles = if (Build.VERSION.SDK_INT >= 30) {
            try {
                Environment.isExternalStorageManager()
            } catch (e: Exception) {
                false
            }
        } else {
            false
        }
        val legacy = try {
            appContext.checkSelfPermission(
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
        return StorageAccessShaper.shape(
            Build.VERSION.SDK_INT, allFiles, legacy
        )
    }

    /**
     * The system All files access screen for AGT, as an intent the
     * coordinator launches only after the owner taps grant on a
     * screen that explained it first. Null on older Android, where
     * the legacy runtime permission road below applies instead.
     */
    fun allFilesAccessIntent(): Intent? {
        if (Build.VERSION.SDK_INT < 30) return null
        return Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:" + appContext.packageName)
        )
    }

    /** Legacy runtime permissions for older Android grant screens. */
    fun legacyStoragePermissions(): Array<String> {
        return arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
    }

    /** Removable volumes only. USB drives and cards live here. */
    fun removableVolumes(): List<StorageVolumeInfo> {
        return listVolumes().filter { it.removable }
    }

    /**
     * The SD card when one is present in any state, mounted or not.
     * Android does not label cards directly, so a volume the
     * classifier calls a card wins, and otherwise the first portable
     * removable volume that is not a USB drive is the candidate. The
     * kind on the returned model stays exactly as classified, so the
     * dashboard can word uncertain cases honestly.
     */
    fun sdCard(): StorageVolumeInfo? {
        val volumes = listVolumes()
        volumes.firstOrNull { it.kind == VolumeKind.SdCard }?.let { return it }
        return volumes.firstOrNull {
            it.removable && it.kind == VolumeKind.OtherRemovable
        }
    }

    fun volumeById(volumeId: String): StorageVolumeInfo? {
        return listVolumes().firstOrNull { it.id == volumeId }
    }

    /** Starts live volume change events. Safe to call more than once. */
    fun startWatching(listener: Listener) {
        this.listener = listener
        if (mediaReceiver == null) {
            val created = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    this@MountedVolumes.listener
                        ?.onVolumesChanged(listVolumes())
                }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_MOUNTED)
                addAction(Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(Intent.ACTION_MEDIA_REMOVED)
                addAction(Intent.ACTION_MEDIA_EJECT)
                addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
                addDataScheme("file")
            }
            try {
                appContext.registerReceiver(created, filter)
                mediaReceiver = created
            } catch (e: Exception) {
                mediaReceiver = null
            }
        }
        if (volumeCallback == null && Build.VERSION.SDK_INT >= 30) {
            registerPlatformCallback()
        }
    }

    /** Stops live volume change events. Safe to call more than once. */
    fun stopWatching() {
        listener = null
        val receiver = mediaReceiver
        mediaReceiver = null
        if (receiver != null) {
            try {
                appContext.unregisterReceiver(receiver)
            } catch (e: Exception) {
                // Already gone.
            }
        }
        val callback = volumeCallback
        volumeCallback = null
        if (callback != null && Build.VERSION.SDK_INT >= 30) {
            try {
                storageManager?.unregisterStorageVolumeCallback(
                    callback as StorageManager.StorageVolumeCallback
                )
            } catch (e: Exception) {
                // Already gone.
            }
        }
    }

    private fun registerPlatformCallback() {
        val manager = storageManager ?: return
        try {
            val callback = object : StorageManager.StorageVolumeCallback() {
                override fun onStateChanged(volume: StorageVolume) {
                    listener?.onVolumesChanged(listVolumes())
                }
            }
            manager.registerStorageVolumeCallback(
                Executors.newSingleThreadExecutor(), callback
            )
            volumeCallback = callback
        } catch (e: Exception) {
            volumeCallback = null
        }
    }

    /** One bounded folder page inside a volume. */
    fun listEntries(
        volumeId: String,
        relativePath: String,
        limit: Int = ListingShaper.DEFAULT_LIMIT
    ): UsbResult<StorageListing> {
        val root = when (val found = rootOf(volumeId)) {
            is UsbResult.Ok -> found.value
            is UsbResult.Err -> return found
        }
        val folder = when (val resolved = PathGuard.resolveInside(root, relativePath)) {
            is UsbResult.Ok -> resolved.value
            is UsbResult.Err -> return resolved
        }
        if (!folder.exists()) return UsbResult.Err(UsbError.NotFound)
        if (!folder.isDirectory) return UsbResult.Err(UsbError.NotDirectory)
        val children = try {
            folder.listFiles()
        } catch (e: SecurityException) {
            return UsbResult.Err(UsbError.AccessDenied, e.message)
        } ?: return UsbResult.Err(
            UsbError.AccessDenied,
            "Android refused to list this folder."
        )
        val entries = children.map { entryOf(root, it) }
        return UsbResult.Ok(
            ListingShaper.shape(volumeId, relativePath, entries, limit)
        )
    }

    fun createFolder(
        volumeId: String,
        parentRelativePath: String,
        name: String
    ): UsbResult<StorageEntry> {
        val cleanName = when (val checked = PathGuard.validateName(name)) {
            is UsbResult.Ok -> checked.value
            is UsbResult.Err -> return checked
        }
        val root = when (val found = writableRootOf(volumeId)) {
            is UsbResult.Ok -> found.value
            is UsbResult.Err -> return found
        }
        val parent = when (
            val resolved = PathGuard.resolveInside(root, parentRelativePath)
        ) {
            is UsbResult.Ok -> resolved.value
            is UsbResult.Err -> return resolved
        }
        if (!parent.exists()) return UsbResult.Err(UsbError.NotFound)
        if (!parent.isDirectory) return UsbResult.Err(UsbError.NotDirectory)
        val target = File(parent, cleanName)
        if (target.exists()) return UsbResult.Err(UsbError.AlreadyExists)
        return try {
            if (target.mkdir()) {
                UsbResult.Ok(entryOf(root, target))
            } else {
                UsbResult.Err(
                    UsbError.AccessDenied,
                    "Android refused to create this folder."
                )
            }
        } catch (e: SecurityException) {
            UsbResult.Err(UsbError.AccessDenied, e.message)
        }
    }

    /**
     * Renames one entry inside its folder. When the new name is
     * taken, overwrite must be confirmed explicitly or the rename is
     * refused before anything moves.
     */
    fun rename(
        volumeId: String,
        relativePath: String,
        newName: String,
        overwriteConfirmed: Boolean = false
    ): UsbResult<StorageEntry> {
        val cleanName = when (val checked = PathGuard.validateName(newName)) {
            is UsbResult.Ok -> checked.value
            is UsbResult.Err -> return checked
        }
        val root = when (val found = writableRootOf(volumeId)) {
            is UsbResult.Ok -> found.value
            is UsbResult.Err -> return found
        }
        val source = when (val resolved = PathGuard.resolveInside(root, relativePath)) {
            is UsbResult.Ok -> resolved.value
            is UsbResult.Err -> return resolved
        }
        if (source.path == root.canonicalFile.path) {
            return UsbResult.Err(
                UsbError.InvalidName,
                "The volume root cannot be renamed."
            )
        }
        if (!source.exists()) return UsbResult.Err(UsbError.NotFound)
        val parent = source.parentFile
            ?: return UsbResult.Err(UsbError.PathEscapesRoot)
        val target = File(parent, cleanName)
        if (target.path == source.path) {
            return UsbResult.Err(UsbError.AlreadyExists)
        }
        if (target.exists()) {
            if (!overwriteConfirmed) {
                return UsbResult.Err(UsbError.ConfirmationRequired)
            }
            val cleared = deleteFileTree(target)
            if (cleared is UsbResult.Err) return cleared
        }
        return try {
            if (source.renameTo(target)) {
                UsbResult.Ok(entryOf(root, target))
            } else {
                UsbResult.Err(
                    UsbError.IoFailure,
                    "The rename did not complete."
                )
            }
        } catch (e: SecurityException) {
            UsbResult.Err(UsbError.AccessDenied, e.message)
        }
    }

    /**
     * Deletes one entry. Confirmation is mandatory in the core, not
     * only in the interface, and a folder with content also needs the
     * recursive flag confirmed. The volume root can never be deleted.
     */
    fun delete(
        volumeId: String,
        relativePath: String,
        confirmed: Boolean,
        recursiveConfirmed: Boolean = false
    ): UsbResult<Boolean> {
        if (!confirmed) return UsbResult.Err(UsbError.ConfirmationRequired)
        val root = when (val found = writableRootOf(volumeId)) {
            is UsbResult.Ok -> found.value
            is UsbResult.Err -> return found
        }
        val target = when (val resolved = PathGuard.resolveInside(root, relativePath)) {
            is UsbResult.Ok -> resolved.value
            is UsbResult.Err -> return resolved
        }
        if (target.path == root.canonicalFile.path) {
            return UsbResult.Err(
                UsbError.InvalidName,
                "The volume root cannot be deleted."
            )
        }
        if (!target.exists()) return UsbResult.Err(UsbError.NotFound)
        if (target.isDirectory) {
            val children = target.listFiles()
            if (children != null && children.isNotEmpty() &&
                !recursiveConfirmed
            ) {
                return UsbResult.Err(UsbError.DirectoryNotEmpty)
            }
        }
        return deleteFileTree(target)
    }

    /**
     * Copies one file between any two volumes, either direction, so
     * card to AGT storage, AGT storage to card and drive to card all
     * ride the same engine. Bytes stream in chunks with progress, the
     * finished size is verified, a partial destination is removed on
     * failure, and a volume pulled mid copy is named as gone.
     */
    fun copyFile(
        sourceVolumeId: String,
        sourceRelativePath: String,
        destinationVolumeId: String,
        destinationFolderRelativePath: String,
        destinationName: String? = null,
        overwriteConfirmed: Boolean = false,
        isCancelled: () -> Boolean = { false },
        onProgress: (CopyProgress) -> Unit = {}
    ): UsbResult<CopyResult> {
        val sourceRoot = when (val found = rootOf(sourceVolumeId)) {
            is UsbResult.Ok -> found.value
            is UsbResult.Err -> return found
        }
        val destinationRoot = when (val found = writableRootOf(destinationVolumeId)) {
            is UsbResult.Ok -> found.value
            is UsbResult.Err -> return found
        }
        val source = when (
            val resolved = PathGuard.resolveInside(sourceRoot, sourceRelativePath)
        ) {
            is UsbResult.Ok -> resolved.value
            is UsbResult.Err -> return resolved
        }
        if (!source.exists()) return UsbResult.Err(UsbError.NotFound)
        if (source.isDirectory) return UsbResult.Err(UsbError.IsDirectory)
        val destinationFolder = when (
            val resolved = PathGuard.resolveInside(
                destinationRoot, destinationFolderRelativePath
            )
        ) {
            is UsbResult.Ok -> resolved.value
            is UsbResult.Err -> return resolved
        }
        if (!destinationFolder.exists()) {
            return UsbResult.Err(UsbError.NotFound)
        }
        if (!destinationFolder.isDirectory) {
            return UsbResult.Err(UsbError.NotDirectory)
        }
        val wantedName = destinationName ?: source.name
        val freeBytes = try {
            StatFs(destinationRoot.path).availableBytes
        } catch (e: Exception) {
            -1L
        }
        val destination = File(destinationFolder, wantedName)
        val plan = when (
            val planned = CopyPlanner.plan(
                sourceName = source.name,
                sourceBytes = source.length(),
                destinationName = wantedName,
                destinationExists = destination.exists(),
                overwriteConfirmed = overwriteConfirmed,
                destinationFreeBytes = freeBytes
            )
        ) {
            is UsbResult.Ok -> planned.value
            is UsbResult.Err -> return planned
        }
        if (destination.canonicalFile.path == source.canonicalFile.path) {
            return UsbResult.Err(
                UsbError.AlreadyExists,
                "Source and destination are the same file."
            )
        }
        val replaced = destination.exists()
        var input: FileInputStream? = null
        var output: FileOutputStream? = null
        try {
            input = FileInputStream(source)
            output = FileOutputStream(destination, false)
            val copied = StreamCopier.copy(
                input = input,
                output = output,
                totalBytes = plan.sourceBytes,
                currentName = source.name,
                isCancelled = isCancelled,
                onProgress = onProgress
            )
            output.close()
            output = null
            input.close()
            input = null
            return when (copied) {
                is UsbResult.Ok -> {
                    val landed = destination.length()
                    if (plan.sourceBytes > 0 && landed != plan.sourceBytes) {
                        destination.delete()
                        UsbResult.Err(
                            UsbError.SizeMismatch,
                            "The destination holds " + landed +
                                " bytes but the source holds " +
                                plan.sourceBytes + " bytes."
                        )
                    } else {
                        UsbResult.Ok(
                            CopyResult(
                                sourceName = source.name,
                                destinationPath = PathGuard.relativePathOf(
                                    destinationRoot, destination
                                ),
                                bytesCopied = copied.value,
                                verified = true,
                                replacedExisting = replaced
                            )
                        )
                    }
                }
                is UsbResult.Err -> {
                    destination.delete()
                    nameCopyFailure(
                        copied, sourceRoot, destinationRoot,
                        sourceVolumeId, destinationVolumeId
                    )
                }
            }
        } catch (e: SecurityException) {
            destination.delete()
            return UsbResult.Err(UsbError.AccessDenied, e.message)
        } catch (e: IOException) {
            destination.delete()
            return nameCopyFailure(
                UsbResult.Err(UsbError.IoFailure, e.message),
                sourceRoot, destinationRoot,
                sourceVolumeId, destinationVolumeId
            )
        } finally {
            try {
                input?.close()
            } catch (e: Exception) {
                // Nothing honest left to do.
            }
            try {
                output?.close()
            } catch (e: Exception) {
                // Nothing honest left to do.
            }
        }
    }

    /** Bounded name search inside one volume, breadth first. */
    fun searchByName(
        volumeId: String,
        query: String,
        hitLimit: Int = StorageSearch.DEFAULT_HIT_LIMIT,
        visitLimit: Int = StorageSearch.DEFAULT_VISIT_LIMIT
    ): UsbResult<List<StorageSearchHit>> {
        if (query.trim().isEmpty()) {
            return UsbResult.Err(
                UsbError.InvalidName,
                "The search text is empty."
            )
        }
        val root = when (val found = rootOf(volumeId)) {
            is UsbResult.Ok -> found.value
            is UsbResult.Err -> return found
        }
        val hits = mutableListOf<StorageSearchHit>()
        val hitBound = StorageSearch.clampHitLimit(hitLimit)
        val visitBound = StorageSearch.clampVisitLimit(visitLimit)
        var visited = 0
        val queue = ArrayDeque<File>()
        queue.add(root)
        while (queue.isNotEmpty() && hits.size < hitBound &&
            visited < visitBound
        ) {
            val folder = queue.removeFirst()
            val children = try {
                folder.listFiles()
            } catch (e: SecurityException) {
                null
            } ?: continue
            for (child in children) {
                if (visited >= visitBound || hits.size >= hitBound) break
                visited++
                if (StorageSearch.matches(child.name, query)) {
                    hits.add(
                        StorageSearchHit(
                            entry = entryOf(root, child),
                            parentRelativePath =
                                PathGuard.relativePathOf(root, folder)
                        )
                    )
                }
                if (child.isDirectory) queue.add(child)
            }
        }
        return UsbResult.Ok(hits)
    }

    /** Biggest files and folders from one bounded walk. */
    fun biggest(
        volumeId: String,
        limit: Int = BiggestShaper.DEFAULT_LIMIT,
        visitLimit: Int = 50000
    ): UsbResult<BiggestReport> {
        val root = when (val found = rootOf(volumeId)) {
            is UsbResult.Ok -> found.value
            is UsbResult.Err -> return found
        }
        val visitBound = visitLimit.coerceIn(1, 200000)
        val files = mutableListOf<StorageEntry>()
        val folderBytes = mutableMapOf<String, Long>()
        val folderCounts = mutableMapOf<String, Int>()
        var visited = 0
        var truncated = false
        val stack = ArrayDeque<File>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            if (visited >= visitBound) {
                truncated = true
                break
            }
            val folder = stack.removeLast()
            val children = try {
                folder.listFiles()
            } catch (e: SecurityException) {
                null
            } ?: continue
            for (child in children) {
                if (visited >= visitBound) {
                    truncated = true
                    break
                }
                visited++
                if (child.isDirectory) {
                    stack.add(child)
                } else {
                    val entry = entryOf(root, child)
                    files.add(entry)
                    var parentPath = PathGuard.relativePathOf(root, folder)
                    while (true) {
                        folderBytes[parentPath] =
                            (folderBytes[parentPath] ?: 0L) + entry.sizeBytes
                        folderCounts[parentPath] =
                            (folderCounts[parentPath] ?: 0) + 1
                        if (parentPath.isEmpty()) break
                        parentPath = parentPath.substringBeforeLast('/', "")
                    }
                }
            }
        }
        val folders = folderBytes.entries
            .filter { it.key.isNotEmpty() }
            .map { (path, bytes) ->
                FolderSize(
                    relativePath = path,
                    name = path.substringAfterLast('/'),
                    totalBytes = bytes,
                    fileCount = folderCounts[path] ?: 0
                )
            }
        return UsbResult.Ok(
            BiggestReport(
                files = BiggestShaper.biggestFiles(files, limit),
                folders = BiggestShaper.biggestFolders(folders, limit),
                visitedCount = visited,
                truncated = truncated
            )
        )
    }

    /**
     * Streams one folder out as a zip for dashboard download. The
     * coordinator owns the response stream and the file name header.
     */
    fun downloadFolderZip(
        volumeId: String,
        relativePath: String,
        output: java.io.OutputStream,
        entryLimit: Int = ZipStreamer.DEFAULT_ENTRY_LIMIT,
        isCancelled: () -> Boolean = { false },
        onProgress: (CopyProgress) -> Unit = {}
    ): UsbResult<ZipResult> {
        val root = when (val found = rootOf(volumeId)) {
            is UsbResult.Ok -> found.value
            is UsbResult.Err -> return found
        }
        val folder = when (
            val resolved = PathGuard.resolveInside(root, relativePath)
        ) {
            is UsbResult.Ok -> resolved.value
            is UsbResult.Err -> return resolved
        }
        return ZipStreamer.writeFolderZip(
            folder, output, entryLimit, isCancelled, onProgress
        )
    }

    /**
     * Opens an upload sink in one folder for dashboard upload. Feed
     * chunks with write, then finish or abort. Nothing takes its
     * real name until the byte count verifies.
     */
    fun beginUpload(
        volumeId: String,
        folderRelativePath: String,
        destinationName: String,
        expectedBytes: Long,
        overwriteConfirmed: Boolean = false
    ): UsbResult<UploadSink> {
        val root = when (val found = writableRootOf(volumeId)) {
            is UsbResult.Ok -> found.value
            is UsbResult.Err -> return found
        }
        val folder = when (
            val resolved = PathGuard.resolveInside(root, folderRelativePath)
        ) {
            is UsbResult.Ok -> resolved.value
            is UsbResult.Err -> return resolved
        }
        return UploadPlanner.begin(
            folder, destinationName, expectedBytes, overwriteConfirmed
        )
    }

    /** Format and eject standing with the settings path text. */
    fun adminState(volumeId: String): UsbResult<VolumeAdminState> {
        val volume = volumeById(volumeId)
            ?: return UsbResult.Err(UsbError.NotFound)
        return UsbResult.Ok(VolumeAdmin.stateFor(volume))
    }

    /**
     * There is no app road to format a volume. This returns the
     * unsupported state with the exact settings path in the detail.
     */
    fun formatVolume(volumeId: String): UsbResult<Boolean> {
        val volume = volumeById(volumeId)
            ?: return UsbResult.Err(UsbError.NotFound)
        return UsbResult.Err(
            UsbError.UnsupportedInApp,
            VolumeAdmin.stateFor(volume).formatSettingsPath
        )
    }

    /** Same honest standing for eject. */
    fun ejectVolume(volumeId: String): UsbResult<Boolean> {
        val volume = volumeById(volumeId)
            ?: return UsbResult.Err(UsbError.NotFound)
        return UsbResult.Err(
            UsbError.UnsupportedInApp,
            VolumeAdmin.stateFor(volume).ejectSettingsPath
        )
    }

    private fun nameCopyFailure(
        failure: UsbResult.Err,
        sourceRoot: File,
        destinationRoot: File,
        sourceVolumeId: String,
        destinationVolumeId: String
    ): UsbResult.Err {
        if (failure.error == UsbError.Cancelled ||
            failure.error == UsbError.SizeMismatch
        ) {
            return failure
        }
        val sourceGone = !sourceRoot.exists()
        val destinationGone = !destinationRoot.exists()
        if (!sourceGone && !destinationGone) return failure
        val goneId = if (sourceGone) sourceVolumeId else destinationVolumeId
        val goneKind = volumeById(goneId)?.kind
        return if (goneKind == VolumeKind.UsbDrive) {
            UsbResult.Err(UsbError.DeviceGone, failure.detail)
        } else {
            UsbResult.Err(UsbError.VolumeNotMounted, failure.detail)
        }
    }

    private fun deleteFileTree(target: File): UsbResult<Boolean> {
        return try {
            if (target.isDirectory) {
                val children = target.listFiles() ?: emptyArray()
                for (child in children) {
                    val cleared = deleteFileTree(child)
                    if (cleared is UsbResult.Err) return cleared
                }
            }
            if (target.delete()) {
                UsbResult.Ok(true)
            } else {
                UsbResult.Err(
                    UsbError.AccessDenied,
                    "Android refused to delete " + target.name + "."
                )
            }
        } catch (e: SecurityException) {
            UsbResult.Err(UsbError.AccessDenied, e.message)
        }
    }

    private fun entryOf(root: File, file: File): StorageEntry {
        val isDirectory = file.isDirectory
        return StorageEntry(
            name = file.name,
            relativePath = PathGuard.relativePathOf(root, file),
            isDirectory = isDirectory,
            sizeBytes = if (isDirectory) 0L else file.length(),
            modifiedAtMillis = file.lastModified(),
            readable = file.canRead(),
            writable = file.canWrite()
        )
    }

    private fun rootOf(volumeId: String): UsbResult<File> {
        val volume = volumeById(volumeId)
            ?: return UsbResult.Err(UsbError.NotFound)
        if (volume.state == VolumeState.Missing) {
            return UsbResult.Err(UsbError.VolumeNotMounted)
        }
        if (!volume.browsable) {
            return UsbResult.Err(UsbError.VolumeNotMounted)
        }
        val path = volume.effectiveRootPath
            ?: return UsbResult.Err(UsbError.AccessDenied)
        val root = File(path)
        if (!root.exists()) return UsbResult.Err(UsbError.VolumeNotMounted)
        return UsbResult.Ok(root)
    }

    private fun writableRootOf(volumeId: String): UsbResult<File> {
        val volume = volumeById(volumeId)
            ?: return UsbResult.Err(UsbError.NotFound)
        if (volume.state == VolumeState.MountedReadOnly) {
            return UsbResult.Err(UsbError.VolumeReadOnly)
        }
        return rootOf(volumeId)
    }

    private fun agtVolume(): StorageVolumeInfo {
        val root = agtStorageRoot
        val exists = root.exists() || root.mkdirs()
        var total = 0L
        var free = 0L
        if (exists) {
            try {
                val stat = StatFs(root.path)
                total = stat.totalBytes
                free = stat.availableBytes
            } catch (e: Exception) {
                // Sizes stay zero and the state still tells the truth.
            }
        }
        return StorageVolumeInfo(
            id = AGT_VOLUME_ID,
            name = "AGT storage",
            kind = VolumeKind.Internal,
            state = if (exists) VolumeState.Mounted else VolumeState.Missing,
            setup = VolumeSetup.PrimaryInternal,
            removable = false,
            primary = false,
            emulated = true,
            rootPath = if (exists) root.path else null,
            totalBytes = total,
            freeBytes = free,
            fileSystemName = if (exists) fileSystemNameOf(root) else null,
            appFolderPath = if (exists) root.path else null,
            access = if (exists) {
                VolumeAccess.FullVolume
            } else {
                VolumeAccess.None
            }
        )
    }

    private fun candidateOf(volume: StorageVolume): VolumeCandidate {
        val root = rootFileOf(volume)
        val description = try {
            volume.getDescription(appContext)
        } catch (e: Exception) {
            null
        }
        return VolumeCandidate(
            rootPath = root?.path ?: "",
            uuid = volume.uuid,
            description = description,
            removable = volume.isRemovable,
            primary = volume.isPrimary,
            emulated = volume.isEmulated,
            stateText = volume.state
        )
    }

    private fun shapeCandidate(
        candidate: VolumeCandidate
    ): StorageVolumeInfo {
        val root = candidate.rootPath
            .takeIf { it.isNotBlank() }
            ?.let { File(it) }
        val facts = VolumeFacts(
            removable = candidate.removable,
            primary = candidate.primary,
            emulated = candidate.emulated,
            stateText = candidate.stateText,
            description = candidate.description,
            rootPath = root?.path,
            uuid = candidate.uuid
        )
        val state = VolumeClassifier.stateOf(
            facts.stateText, root?.exists() == true
        )
        var total = 0L
        var free = 0L
        if (root != null && root.exists() &&
            (state == VolumeState.Mounted ||
                state == VolumeState.MountedReadOnly)
        ) {
            try {
                val stat = StatFs(root.path)
                total = stat.totalBytes
                free = stat.availableBytes
            } catch (e: Exception) {
                // Sizes stay zero. The state still tells the truth.
            }
        }
        val kind = VolumeClassifier.kindOf(facts)
        val name = candidate.description?.takeIf { it.isNotBlank() }
            ?: candidate.uuid?.takeIf { it.isNotBlank() }
            ?: kind.label
        val id = candidate.uuid?.takeIf { it.isNotBlank() }
            ?: root?.path
            ?: ("volume:" + name)
        val appFolder = appFolderOn(root)
        val access = accessFor(candidate, root, appFolder, state)
        return StorageVolumeInfo(
            id = id,
            name = name,
            kind = kind,
            state = state,
            setup = VolumeClassifier.setupOf(facts),
            removable = facts.removable,
            primary = facts.primary,
            emulated = facts.emulated,
            rootPath = root?.path,
            totalBytes = total,
            freeBytes = free,
            fileSystemName = if (root != null && root.exists()) {
                fileSystemNameOf(root)
            } else {
                null
            },
            appFolderPath = appFolder?.path,
            access = access
        )
    }

    /** The AGT folder on one volume, when Android offers one. */
    private fun appFolderOn(root: File?): File? {
        if (root == null) return null
        val appDirs = try {
            appContext.getExternalFilesDirs(null)
        } catch (e: Exception) {
            emptyArray<File?>()
        }
        for (dir in appDirs) {
            if (dir == null) continue
            if (dir.path == root.path ||
                dir.path.startsWith(root.path + File.separator)
            ) {
                return dir
            }
        }
        return null
    }

    /**
     * Full volume only with broad access or with a root that proves
     * readable and writable right now. Otherwise the AGT folder on
     * the volume is the reduced mode, and no folder means no access.
     */
    private fun accessFor(
        candidate: VolumeCandidate,
        root: File?,
        appFolder: File?,
        state: VolumeState
    ): VolumeAccess {
        if (state != VolumeState.Mounted &&
            state != VolumeState.MountedReadOnly
        ) {
            return VolumeAccess.None
        }
        if (root == null || !root.exists()) return VolumeAccess.None
        val access = accessState()
        val rootReadable = try {
            root.canRead() && root.list() != null
        } catch (e: Exception) {
            false
        }
        val broad = access.allFilesAccessGranted ||
            (access.legacyWriteGranted && rootReadable)
        if (broad && rootReadable) return VolumeAccess.FullVolume
        if (candidate.primary && candidate.emulated && rootReadable &&
            access.legacyWriteGranted
        ) {
            return VolumeAccess.FullVolume
        }
        return if (appFolder != null) {
            VolumeAccess.AppFolderOnly
        } else {
            VolumeAccess.None
        }
    }

    private fun rootFileOf(volume: StorageVolume): File? {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                volume.directory?.let { return it }
            } catch (e: Exception) {
                // Fall through to the older road below.
            }
        }
        if (volume.isPrimary && volume.isEmulated) {
            @Suppress("DEPRECATION")
            return Environment.getExternalStorageDirectory()
        }
        val uuidPath = volume.uuid?.takeIf { it.isNotBlank() }
            ?.let { File("/storage/" + it) }
        if (uuidPath != null && uuidPath.exists()) return uuidPath
        // Older Android gives no volume folder directly. The app
        // folder on each volume sits under Android data package
        // files, so walking up four levels reaches the volume root,
        // and the volume uuid appears in that path for removable
        // volumes, which is how the match is made.
        val uuid = volume.uuid
        val appDirs = try {
            appContext.getExternalFilesDirs(null)
        } catch (e: Exception) {
            emptyArray<File?>()
        }
        for (dir in appDirs) {
            if (dir == null) continue
            var cursor: File? = dir
            repeat(4) { cursor = cursor?.parentFile }
            val root = cursor ?: continue
            if (uuid.isNullOrBlank() || root.path.contains(uuid)) {
                if (volume.isRemovable || root.path.contains("storage")) {
                    return root
                }
            }
        }
        return null
    }

    /**
     * Honest file system naming from the kernel mount table. The
     * public stat structure carries no file system type, so the
     * mount entry for this root is the evidence. No match means
     * null, and the dashboard simply leaves the field out.
     */
    private fun fileSystemNameOf(root: File): String? {
        return try {
            val lines = File("/proc/self/mountinfo").readLines()
            VolumeDiscovery.fileSystemNameForMount(lines, root.path)
                ?: VolumeDiscovery.fileSystemNameForMount(
                    lines, "/mnt/media_rw/" + root.name
                )
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        const val AGT_VOLUME_ID = "agt_storage"
    }
}
