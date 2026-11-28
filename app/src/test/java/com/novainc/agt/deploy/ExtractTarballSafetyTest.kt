package com.novainc.agt.deploy

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

/**
 * Bundle extraction safety (remediation P0.8, P0.9): symlink and
 * hardlink entries are refused, traversal entries are refused by
 * the canonical check, and the extracted byte cap is enforced.
 */
class ExtractTarballSafetyTest {

    private fun writeTarball(build: (TarArchiveOutputStream) -> Unit): File {
        val file = Files.createTempFile("agt-bundle", ".tar.gz").toFile()
        GzipCompressorOutputStream(FileOutputStream(file)).use { gz ->
            TarArchiveOutputStream(gz).use { tar -> build(tar) }
        }
        return file
    }

    private fun putFile(tar: TarArchiveOutputStream, name: String, content: String) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val entry = TarArchiveEntry(name)
        entry.size = bytes.size.toLong()
        tar.putArchiveEntry(entry)
        tar.write(bytes)
        tar.closeArchiveEntry()
    }

    @Test
    fun plainFileExtracts() {
        val dest = Files.createTempDirectory("agt-extract").toFile()
        try {
            val tarball = writeTarball { tar -> putFile(tar, "pkg/hello.txt", "hello") }
            DeploymentEngine.extractTarball(tarball, dest)
            assertEquals("hello", File(dest, "hello.txt").readText())
        } finally {
            dest.deleteRecursively()
        }
    }

    @Test
    fun symlinkEntryIsRefused() {
        val dest = Files.createTempDirectory("agt-extract").toFile()
        try {
            val tarball = writeTarball { tar ->
                val link = TarArchiveEntry("pkg/evil", TarConstants.LF_SYMLINK)
                link.linkName = "/etc"
                tar.putArchiveEntry(link)
                tar.closeArchiveEntry()
            }
            try {
                DeploymentEngine.extractTarball(tarball, dest)
                fail("a symlink entry must be refused")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message?.contains("link entry") == true)
            }
            assertFalse(File(dest, "evil").exists())
        } finally {
            dest.deleteRecursively()
        }
    }

    @Test
    fun traversalEntryIsRefused() {
        val dest = Files.createTempDirectory("agt-extract").toFile()
        try {
            val tarball = writeTarball { tar ->
                putFile(tar, "pkg/../../evil.txt", "evil")
            }
            try {
                DeploymentEngine.extractTarball(tarball, dest)
                fail("a traversal entry must be refused")
            } catch (expected: IllegalStateException) {
            }
            assertFalse(File(dest.parentFile, "evil.txt").exists())
        } finally {
            dest.deleteRecursively()
        }
    }

    @Test
    fun extractedByteCapIsEnforced() {
        val dest = Files.createTempDirectory("agt-extract").toFile()
        try {
            val tarball = writeTarball { tar ->
                putFile(tar, "pkg/big.txt", "x".repeat(500))
            }
            try {
                DeploymentEngine.extractTarball(tarball, dest, maxBytes = 100)
                fail("extraction past the cap must be refused")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message?.contains("size limit") == true)
            }
        } finally {
            dest.deleteRecursively()
        }
    }
}
