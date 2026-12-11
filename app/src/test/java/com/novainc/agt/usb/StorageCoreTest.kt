package com.novainc.agt.usb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StorageCoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun entry(
        name: String,
        directory: Boolean = false,
        size: Long = 0L
    ): StorageEntry {
        return StorageEntry(
            name = name,
            relativePath = name,
            isDirectory = directory,
            sizeBytes = size,
            modifiedAtMillis = 0L,
            readable = true,
            writable = true
        )
    }

    @Test
    fun listingSortsFoldersFirstAndBounds() {
        val all = listOf(
            entry("b.txt"),
            entry("Zoo", directory = true),
            entry("a.txt"),
            entry("apple", directory = true)
        )
        val listing = ListingShaper.shape("vol", "", all, limit = 3)
        assertEquals(
            listOf("apple", "Zoo", "a.txt"),
            listing.entries.map { it.name }
        )
        assertEquals(4, listing.totalCount)
        assertTrue(listing.truncated)
    }

    @Test
    fun listingLimitIsClamped() {
        val all = (1..5).map { entry("f" + it) }
        val listing = ListingShaper.shape("vol", "", all, limit = 99999)
        assertEquals(5, listing.entries.size)
        assertFalse(listing.truncated)
    }

    @Test
    fun pathGuardKeepsInsideRoot() {
        val root = tmp.newFolder("root")
        val inside = PathGuard.resolveInside(root, "Music/song.mp3")
        assertTrue(inside is UsbResult.Ok)
        val rootItself = PathGuard.resolveInside(root, "")
        assertTrue(rootItself is UsbResult.Ok)
    }

    @Test
    fun pathGuardRefusesEscapes() {
        val root = tmp.newFolder("root")
        for (bad in listOf("../secret", "a/../../secret", "..", "a/./b")) {
            val result = PathGuard.resolveInside(root, bad)
            assertTrue(bad, result is UsbResult.Err)
            assertEquals(
                UsbError.PathEscapesRoot,
                (result as UsbResult.Err).error
            )
        }
    }

    @Test
    fun pathGuardRefusesSymlinkEscape() {
        val root = tmp.newFolder("root")
        val outside = tmp.newFolder("outside")
        val link = File(root, "link")
        try {
            java.nio.file.Files.createSymbolicLink(
                link.toPath(), outside.toPath()
            )
        } catch (e: Exception) {
            return
        }
        val result = PathGuard.resolveInside(root, "link/secret.txt")
        assertTrue(result is UsbResult.Err)
    }

    @Test
    fun nameGuardRefusesSeparatorsAndDots() {
        for (bad in listOf("", "  ", ".", "..", "a/b", "a\\b")) {
            assertTrue(bad, PathGuard.validateName(bad) is UsbResult.Err)
        }
        assertTrue(PathGuard.validateName("My Song.mp3") is UsbResult.Ok)
    }

    @Test
    fun copyPlanRefusesUnconfirmedOverwrite() {
        val plan = CopyPlanner.plan(
            sourceName = "a.bin",
            sourceBytes = 10L,
            destinationName = "a.bin",
            destinationExists = true,
            overwriteConfirmed = false,
            destinationFreeBytes = 1000L
        )
        assertEquals(
            UsbError.AlreadyExists,
            (plan as UsbResult.Err).error
        )
    }

    @Test
    fun copyPlanRefusesWhenDestinationTooSmall() {
        val plan = CopyPlanner.plan(
            sourceName = "a.bin",
            sourceBytes = 1000L,
            destinationName = "a.bin",
            destinationExists = false,
            overwriteConfirmed = false,
            destinationFreeBytes = 10L
        )
        assertEquals(
            UsbError.InsufficientSpace,
            (plan as UsbResult.Err).error
        )
    }

    @Test
    fun streamCopyMovesBytesAndReportsProgress() {
        val data = ByteArray(300000) { (it % 251).toByte() }
        val output = ByteArrayOutputStream()
        val progress = mutableListOf<CopyProgress>()
        val result = StreamCopier.copy(
            input = ByteArrayInputStream(data),
            output = output,
            totalBytes = data.size.toLong(),
            currentName = "a.bin",
            onProgress = { progress.add(it) }
        )
        assertEquals(data.size.toLong(), (result as UsbResult.Ok).value)
        assertTrue(data.contentEquals(output.toByteArray()))
        assertTrue(progress.isNotEmpty())
        assertEquals(100, progress.last().percent)
    }

    @Test
    fun streamCopyVerifiesSize() {
        val result = StreamCopier.copy(
            input = ByteArrayInputStream(ByteArray(10)),
            output = ByteArrayOutputStream(),
            totalBytes = 99L,
            currentName = "a.bin"
        )
        assertEquals(
            UsbError.SizeMismatch,
            (result as UsbResult.Err).error
        )
    }

    @Test
    fun streamCopyHonoursCancel() {
        val data = ByteArray(500000)
        var checks = 0
        val result = StreamCopier.copy(
            input = ByteArrayInputStream(data),
            output = ByteArrayOutputStream(),
            totalBytes = data.size.toLong(),
            currentName = "a.bin",
            isCancelled = { ++checks > 2 }
        )
        assertEquals(
            UsbError.Cancelled,
            (result as UsbResult.Err).error
        )
    }

    @Test
    fun volumeKindFromDescription() {
        fun facts(description: String?, removable: Boolean = true) =
            VolumeFacts(
                removable = removable,
                primary = false,
                emulated = false,
                stateText = "mounted",
                description = description,
                rootPath = "/storage/ABCD-1234",
                uuid = "ABCD-1234"
            )
        assertEquals(
            VolumeKind.SdCard,
            VolumeClassifier.kindOf(facts("SD card"))
        )
        assertEquals(
            VolumeKind.UsbDrive,
            VolumeClassifier.kindOf(facts("SanDisk USB drive"))
        )
        assertEquals(
            VolumeKind.OtherRemovable,
            VolumeClassifier.kindOf(facts("Kingston"))
        )
        assertEquals(
            VolumeKind.Internal,
            VolumeClassifier.kindOf(
                VolumeFacts(
                    removable = false,
                    primary = true,
                    emulated = true,
                    stateText = "mounted",
                    description = "Internal shared storage",
                    rootPath = "/storage/emulated/0",
                    uuid = null
                )
            )
        )
    }

    @Test
    fun volumeStatesAndSetup() {
        assertEquals(
            VolumeState.Mounted,
            VolumeClassifier.stateOf("mounted", rootExists = true)
        )
        assertEquals(
            VolumeState.MountedReadOnly,
            VolumeClassifier.stateOf("mounted_ro", rootExists = true)
        )
        assertEquals(
            VolumeState.Unmounted,
            VolumeClassifier.stateOf("unmounted", rootExists = false)
        )
        assertEquals(
            VolumeState.Missing,
            VolumeClassifier.stateOf("removed", rootExists = false)
        )
        assertEquals(
            VolumeState.Missing,
            VolumeClassifier.stateOf("bad_removal", rootExists = false)
        )
        assertEquals(
            VolumeSetup.Portable,
            VolumeClassifier.setupOf(
                VolumeFacts(true, false, false, "mounted", "SD card", null, "x")
            )
        )
        assertEquals(
            VolumeSetup.Adopted,
            VolumeClassifier.setupOf(
                VolumeFacts(false, true, false, "mounted", "SD card", null, "x")
            )
        )
    }

    @Test
    fun discoveryNamesAndMountTable() {
        assertTrue(VolumeDiscovery.isVolumeDirName("ABCD-1234"))
        assertTrue(VolumeDiscovery.isVolumeDirName("0123456789abcdef"))
        assertFalse(VolumeDiscovery.isVolumeDirName("emulated"))
        assertFalse(VolumeDiscovery.isVolumeDirName("self"))
        assertFalse(VolumeDiscovery.isVolumeDirName("ABCD-1234.bak"))

        val lines = listOf(
            "36 25 0:32 / /mnt/media_rw/ABCD-1234 rw shared:1 " +
                "vfat /dev/block/vold/public:8,1 rw",
            "37 25 0:33 / /mnt/media_rw/ABCD-1234/Android rw shared:2 " +
                "vfat /dev/block/vold/public:8,1 rw",
            "38 25 0:34 / /storage/emulated rw shared:3 " +
                "fuse /dev/fuse rw"
        ).asSequence()
        assertEquals(
            listOf("ABCD-1234"),
            VolumeDiscovery.rawMountNames(lines)
        )
    }

    @Test
    fun discoveryMergeDedupesByUuidAndPath() {
        val storage = tmp.newFolder("storage")
        val cardDir = File(storage, "ABCD-1234").apply { mkdir() }
        val stickDir = File(storage, "1111-2222").apply { mkdir() }
        File(storage, "emulated").mkdir()
        val declared = listOf(
            VolumeCandidate(
                rootPath = cardDir.path,
                uuid = "ABCD-1234",
                description = "SD card",
                removable = true,
                primary = false,
                emulated = false,
                stateText = "mounted"
            )
        )
        val scanned = VolumeDiscovery.scanStorageFolder(storage)
        val merged = VolumeDiscovery.merge(declared, scanned)
        assertEquals(2, merged.size)
        assertEquals("SD card", merged[0].description)
        assertEquals(stickDir.path, merged[1].rootPath)
        assertTrue(merged[1].removable)
    }

    @Test
    fun discoveryMergeUpgradesLaggingState() {
        val storage = tmp.newFolder("storage")
        val cardDir = File(storage, "ABCD-1234").apply { mkdir() }
        val declared = listOf(
            VolumeCandidate(
                rootPath = "",
                uuid = "ABCD-1234",
                description = "SD card",
                removable = true,
                primary = false,
                emulated = false,
                stateText = "unmounted"
            )
        )
        val merged = VolumeDiscovery.merge(
            declared, VolumeDiscovery.scanStorageFolder(storage)
        )
        assertEquals(1, merged.size)
        assertEquals("mounted", merged[0].stateText)
        assertEquals(cardDir.path, merged[0].rootPath)
    }

    @Test
    fun discoveryRawMountReplacesUnreadableRoot() {
        val mediaRw = tmp.newFolder("media_rw")
        val rawDir = File(mediaRw, "ABCD-1234").apply { mkdir() }
        val declared = listOf(
            VolumeCandidate(
                rootPath = File(tmp.root, "gone").path,
                uuid = "ABCD-1234",
                description = "USB drive",
                removable = true,
                primary = false,
                emulated = false,
                stateText = "mounted"
            )
        )
        val merged = VolumeDiscovery.merge(
            declared, emptyList(), listOf(rawDir)
        )
        assertEquals(1, merged.size)
        assertEquals(rawDir.path, merged[0].rootPath)
        assertTrue(merged[0].fromRawMount)
        assertEquals("USB drive", merged[0].description)
    }

    @Test
    fun fileSystemNameFromMountTable() {
        val lines = listOf(
            "36 25 0:32 / /storage/ABCD-1234 rw shared:1 " +
                "- exfat /dev/block/vold/public:8,1 rw",
            "37 25 0:33 / /storage/emulated rw shared:2 " +
                "- fuse /dev/fuse rw"
        )
        assertEquals(
            "exFAT",
            VolumeDiscovery.fileSystemNameForMount(
                lines, "/storage/ABCD-1234"
            )
        )
        assertEquals(
            null,
            VolumeDiscovery.fileSystemNameForMount(
                lines, "/storage/emulated"
            )
        )
        assertEquals(
            null,
            VolumeDiscovery.fileSystemNameForMount(lines, "/nowhere")
        )
    }

    @Test
    fun accessShapingNamesReducedMode() {
        val full = StorageAccessShaper.shape(
            sdkInt = 33,
            allFilesAccessGranted = true,
            legacyWriteGranted = false
        )
        assertEquals(StorageAccessMode.FullAccess, full.mode)
        val reduced = StorageAccessShaper.shape(
            sdkInt = 33,
            allFilesAccessGranted = false,
            legacyWriteGranted = false
        )
        assertEquals(StorageAccessMode.AppFolderOnly, reduced.mode)
        assertTrue(reduced.explanation.contains("own folder"))
        assertTrue(reduced.grantRoadText.contains("All files access"))
        val legacy = StorageAccessShaper.shape(
            sdkInt = 28,
            allFilesAccessGranted = false,
            legacyWriteGranted = true
        )
        assertEquals(StorageAccessMode.LegacyAccess, legacy.mode)
    }

    @Test
    fun searchMatchingAndBounds() {
        assertTrue(StorageSearch.matches("Holiday Photo.jpg", "photo"))
        assertFalse(StorageSearch.matches("notes.txt", "photo"))
        assertFalse(StorageSearch.matches("notes.txt", "  "))
        assertEquals(
            StorageSearch.MAX_HIT_LIMIT,
            StorageSearch.clampHitLimit(999999)
        )
        assertEquals(1, StorageSearch.clampVisitLimit(0))
    }

    @Test
    fun biggestShapingRanksAndBounds() {
        val files = listOf(
            entry("small", size = 10L),
            entry("huge", size = 9999L),
            entry("mid", size = 500L),
            entry("folder", directory = true, size = 0L)
        )
        val biggest = BiggestShaper.biggestFiles(files, limit = 2)
        assertEquals(listOf("huge", "mid"), biggest.map { it.name })
        val folders = listOf(
            FolderSize("a", "a", 100L, 2),
            FolderSize("b", "b", 5000L, 9)
        )
        assertEquals(
            "b",
            BiggestShaper.biggestFolders(folders, limit = 1)[0].name
        )
    }

    @Test
    fun zipStreamsFolderContent() {
        val folder = tmp.newFolder("album")
        File(folder, "one.txt").writeText("hello")
        val sub = File(folder, "sub").apply { mkdir() }
        File(sub, "two.txt").writeText("world")
        val output = ByteArrayOutputStream()
        val result = ZipStreamer.writeFolderZip(folder, output)
        val zipResult = (result as UsbResult.Ok).value
        assertEquals(2, zipResult.fileCount)
        assertEquals(1, zipResult.folderCount)
        assertEquals(10L, zipResult.sourceBytes)
        val names = mutableListOf<String>()
        ZipInputStream(
            java.io.ByteArrayInputStream(output.toByteArray())
        ).use { zip ->
            while (true) {
                val zipEntry = zip.nextEntry ?: break
                names.add(zipEntry.name)
            }
        }
        assertTrue(names.contains("one.txt"))
        assertTrue(names.contains("sub/two.txt"))
    }

    @Test
    fun uploadLandsOnlyAfterVerify() {
        val folder = tmp.newFolder("inbox")
        val sink = (UploadPlanner.begin(
            folder, "song.mp3", expectedBytes = 5L,
            overwriteConfirmed = false
        ) as UsbResult.Ok).value
        sink.write("hello".toByteArray())
        assertFalse(File(folder, "song.mp3").exists())
        val done = sink.finish()
        assertTrue(done is UsbResult.Ok)
        assertEquals("hello", File(folder, "song.mp3").readText())
    }

    @Test
    fun uploadSizeMismatchLeavesNothing() {
        val folder = tmp.newFolder("inbox")
        val sink = (UploadPlanner.begin(
            folder, "song.mp3", expectedBytes = 99L,
            overwriteConfirmed = false
        ) as UsbResult.Ok).value
        sink.write("hello".toByteArray())
        val done = sink.finish()
        assertEquals(
            UsbError.SizeMismatch,
            (done as UsbResult.Err).error
        )
        assertFalse(File(folder, "song.mp3").exists())
        assertEquals(0, folder.listFiles()?.size ?: 0)
    }

    @Test
    fun uploadOverwriteNeedsConfirmation() {
        val folder = tmp.newFolder("inbox")
        File(folder, "song.mp3").writeText("old")
        val refused = UploadPlanner.begin(
            folder, "song.mp3", expectedBytes = 3L,
            overwriteConfirmed = false
        )
        assertEquals(
            UsbError.ConfirmationRequired,
            (refused as UsbResult.Err).error
        )
        val allowed = UploadPlanner.begin(
            folder, "song.mp3", expectedBytes = 3L,
            overwriteConfirmed = true
        )
        assertTrue(allowed is UsbResult.Ok)
        (allowed as UsbResult.Ok).value.abort()
        assertEquals("old", File(folder, "song.mp3").readText())
    }

    @Test
    fun adminStateCarriesSettingsPath() {
        val volume = StorageVolumeInfo(
            id = "ABCD-1234",
            name = "SD card",
            kind = VolumeKind.SdCard,
            state = VolumeState.Mounted,
            setup = VolumeSetup.Portable,
            removable = true,
            primary = false,
            emulated = false,
            rootPath = "/storage/ABCD-1234",
            totalBytes = 1000L,
            freeBytes = 400L,
            fileSystemName = "exFAT"
        )
        val admin = VolumeAdmin.stateFor(volume)
        assertFalse(admin.formatSupportedInApp)
        assertFalse(admin.ejectSupportedInApp)
        assertTrue(admin.formatSettingsPath.contains("Settings"))
        assertTrue(admin.formatSettingsPath.contains("Format"))
        assertTrue(admin.ejectSettingsPath.contains("Eject"))
        assertEquals(600L, volume.usedBytes)
    }

    @Test
    fun unsupportedMassStorageIsHonest() {
        assertFalse(UnsupportedMassStoragePort.available)
        val result = UnsupportedMassStoragePort.listRawVolumes("dev")
        assertEquals(
            UsbError.UnsupportedMassStorage,
            (result as UsbResult.Err).error
        )
    }
}
