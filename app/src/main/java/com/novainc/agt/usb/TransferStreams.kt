package com.novainc.agt.usb

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Streamed folder download and file upload for the dashboard road.
 * A folder leaves as a zip written chunk by chunk, never held whole
 * in memory. An upload lands in a partial file first and only takes
 * its real name after the byte count verifies, so a dropped
 * connection never leaves a half file wearing a finished name.
 */

data class ZipResult(
    val fileCount: Int,
    val folderCount: Int,
    val sourceBytes: Long,
    val truncated: Boolean
)

object ZipStreamer {
    const val DEFAULT_ENTRY_LIMIT = 10000
    const val MAX_ENTRY_LIMIT = 50000

    /**
     * Writes one folder as a zip into the given stream. Entries are
     * stored without compression because media barely shrinks and the
     * phone stays fast. Links that point outside the folder are
     * skipped. The walk is bounded and truncation is reported.
     */
    fun writeFolderZip(
        folder: File,
        output: OutputStream,
        entryLimit: Int = DEFAULT_ENTRY_LIMIT,
        isCancelled: () -> Boolean = { false },
        onProgress: (CopyProgress) -> Unit = {}
    ): UsbResult<ZipResult> {
        if (!folder.exists()) return UsbResult.Err(UsbError.NotFound)
        if (!folder.isDirectory) return UsbResult.Err(UsbError.NotDirectory)
        val bound = entryLimit.coerceIn(1, MAX_ENTRY_LIMIT)
        val rootCanon = try {
            folder.canonicalFile
        } catch (e: IOException) {
            return UsbResult.Err(UsbError.IoFailure, e.message)
        }
        var fileCount = 0
        var folderCount = 0
        var sourceBytes = 0L
        var truncated = false
        val zip = ZipOutputStream(output)
        zip.setLevel(Deflater.NO_COMPRESSION)
        val buffer = ByteArray(StreamCopier.CHUNK_BYTES)
        try {
            val stack = ArrayDeque<File>()
            stack.add(rootCanon)
            while (stack.isNotEmpty()) {
                if (isCancelled()) {
                    return UsbResult.Err(UsbError.Cancelled)
                }
                if (fileCount + folderCount >= bound) {
                    truncated = true
                    break
                }
                val current = stack.removeLast()
                val children = try {
                    current.listFiles()
                } catch (e: SecurityException) {
                    null
                } ?: continue
                val sorted = children.sortedBy { it.name.lowercase() }
                for (child in sorted) {
                    if (isCancelled()) {
                        return UsbResult.Err(UsbError.Cancelled)
                    }
                    if (fileCount + folderCount >= bound) {
                        truncated = true
                        break
                    }
                    val childCanon = try {
                        child.canonicalFile
                    } catch (e: IOException) {
                        continue
                    }
                    val inside = childCanon.path == rootCanon.path ||
                        childCanon.path.startsWith(
                            rootCanon.path + File.separator
                        )
                    if (!inside) continue
                    val relative = PathGuard.relativePathOf(rootCanon, childCanon)
                    if (childCanon.isDirectory) {
                        val entry = ZipEntry(relative + "/")
                        entry.time = childCanon.lastModified()
                        zip.putNextEntry(entry)
                        zip.closeEntry()
                        folderCount++
                        stack.add(childCanon)
                    } else if (childCanon.isFile) {
                        val entry = ZipEntry(relative)
                        entry.time = childCanon.lastModified()
                        zip.putNextEntry(entry)
                        FileInputStream(childCanon).use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (read == 0) continue
                                zip.write(buffer, 0, read)
                                sourceBytes += read
                            }
                        }
                        zip.closeEntry()
                        fileCount++
                        onProgress(
                            CopyProgress(sourceBytes, 0L, childCanon.name)
                        )
                    }
                }
            }
            zip.finish()
            zip.flush()
            return UsbResult.Ok(
                ZipResult(fileCount, folderCount, sourceBytes, truncated)
            )
        } catch (e: SecurityException) {
            return UsbResult.Err(UsbError.AccessDenied, e.message)
        } catch (e: IOException) {
            return UsbResult.Err(UsbError.IoFailure, e.message)
        }
    }
}

/**
 * One upload in flight. The coordinator feeds chunks from the
 * dashboard request body, then finishes or aborts. Finishing verifies
 * the byte count when the sender declared one and renames the partial
 * file into place. Aborting removes the partial file.
 */
class UploadSink internal constructor(
    private val partialFile: File,
    private val destinationFile: File,
    private val expectedBytes: Long,
    private val replacedExisting: Boolean
) {
    private var output: FileOutputStream? = null
    private var written: Long = 0L
    private var closed: Boolean = false

    val bytesWritten: Long get() = written
    val destinationName: String get() = destinationFile.name

    fun write(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size): UsbResult<Long> {
        if (closed) return UsbResult.Err(UsbError.IoFailure, "Upload is closed.")
        return try {
            val stream = output ?: FileOutputStream(partialFile, false)
                .also { output = it }
            stream.write(chunk, offset, length)
            written += length
            UsbResult.Ok(written)
        } catch (e: SecurityException) {
            UsbResult.Err(UsbError.AccessDenied, e.message)
        } catch (e: IOException) {
            UsbResult.Err(UsbError.IoFailure, e.message)
        }
    }

    fun finish(): UsbResult<CopyResult> {
        if (closed) return UsbResult.Err(UsbError.IoFailure, "Upload is closed.")
        closed = true
        return try {
            output?.flush()
            output?.close()
            output = null
            if (expectedBytes > 0 && written != expectedBytes) {
                partialFile.delete()
                return UsbResult.Err(
                    UsbError.SizeMismatch,
                    "Received " + written + " bytes but the sender " +
                        "declared " + expectedBytes + " bytes."
                )
            }
            if (destinationFile.exists()) {
                destinationFile.delete()
            }
            val landed = if (partialFile.renameTo(destinationFile)) {
                true
            } else {
                // Rename across folders can refuse. Copy then clear.
                FileInputStream(partialFile).use { input ->
                    FileOutputStream(destinationFile, false).use { out ->
                        val buffer = ByteArray(StreamCopier.CHUNK_BYTES)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read > 0) out.write(buffer, 0, read)
                        }
                    }
                }
                partialFile.delete()
                destinationFile.exists()
            }
            if (!landed || destinationFile.length() != written) {
                destinationFile.delete()
                UsbResult.Err(UsbError.IoFailure, "The upload did not land.")
            } else {
                UsbResult.Ok(
                    CopyResult(
                        sourceName = destinationFile.name,
                        destinationPath = destinationFile.name,
                        bytesCopied = written,
                        verified = true,
                        replacedExisting = replacedExisting
                    )
                )
            }
        } catch (e: SecurityException) {
            partialFile.delete()
            UsbResult.Err(UsbError.AccessDenied, e.message)
        } catch (e: IOException) {
            partialFile.delete()
            UsbResult.Err(UsbError.IoFailure, e.message)
        }
    }

    fun abort() {
        if (closed) return
        closed = true
        try {
            output?.close()
        } catch (e: Exception) {
            // Nothing honest left to do.
        }
        output = null
        partialFile.delete()
    }
}

object UploadPlanner {

    /**
     * Opens an upload sink inside a folder after the same name and
     * overwrite guards every other road uses. The partial name is
     * hidden and unique enough that two uploads never collide.
     */
    fun begin(
        folder: File,
        destinationName: String,
        expectedBytes: Long,
        overwriteConfirmed: Boolean
    ): UsbResult<UploadSink> {
        val cleanName = when (val checked = PathGuard.validateName(destinationName)) {
            is UsbResult.Ok -> checked.value
            is UsbResult.Err -> return checked
        }
        if (!folder.exists()) return UsbResult.Err(UsbError.NotFound)
        if (!folder.isDirectory) return UsbResult.Err(UsbError.NotDirectory)
        val destination = File(folder, cleanName)
        if (destination.exists() && !overwriteConfirmed) {
            return UsbResult.Err(UsbError.ConfirmationRequired)
        }
        if (destination.isDirectory) return UsbResult.Err(UsbError.IsDirectory)
        val freeBytes = try {
            folder.usableSpace
        } catch (e: Exception) {
            -1L
        }
        if (expectedBytes > 0 && freeBytes in 0 until expectedBytes) {
            return UsbResult.Err(UsbError.InsufficientSpace)
        }
        val stamp = System.nanoTime().toString()
        val partial = File(folder, ".agt_upload_" + stamp + ".part")
        return UsbResult.Ok(
            UploadSink(
                partialFile = partial,
                destinationFile = destination,
                expectedBytes = expectedBytes,
                replacedExisting = destination.exists()
            )
        )
    }
}
