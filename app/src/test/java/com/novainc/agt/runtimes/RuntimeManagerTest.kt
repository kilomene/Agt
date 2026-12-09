package com.novainc.agt.runtimes

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Runtime provisioning (deploy platform, item 13): the
 * manager's install gate end to end. The seams are faked the
 * way the phone wires them for real: fetch serves payload
 * bytes from memory and returns their true sha256 (the
 * production fetch computes it the same way, streaming), and
 * the runner resolves the probe's binary by its bare name
 * through the PATH the manager composes, answering with the
 * version the fixture script carries, exactly as a native
 * process would. A payload is a small zip built here, with a
 * fake runtime script that answers its version probe by
 * echoing it.
 */
class RuntimeManagerTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun payloadZip(entries: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    /** A node payload whose binary answers its probe by
     * echoing [version]. */
    private fun nodePayload(version: String): ByteArray = payloadZip(
        mapOf(
            "bin/node" to "#!/bin/sh\necho $version\n",
            "lib/libnode.so.108" to "fake library bytes"
        )
    )

    /** The fake native layer: find the command's binary by its
     * bare name through the composed PATH; a script with an
     * echo line answers with what it echoes, a script without
     * one is a runtime that starts and fails its probe, and a
     * binary that is not there is a 127. */
    private fun fakeRun(
        command: String,
        extraEnv: Map<String, String>
    ): RuntimeManager.ProbeResult {
        val binary = command.split(" ").first()
        val path = extraEnv["PATH"] ?: ""
        for (dir in path.split(":")) {
            if (dir.isEmpty()) continue
            val f = File(dir, binary)
            if (f.isFile) {
                val echo = f.readLines()
                    .firstOrNull { it.startsWith("echo ") }
                return if (echo != null) {
                    RuntimeManager.ProbeResult(
                        0, echo.removePrefix("echo ") + "\n"
                    )
                } else {
                    RuntimeManager.ProbeResult(1, "broken runtime\n")
                }
            }
        }
        return RuntimeManager.ProbeResult(127, "$binary: not found\n")
    }

    /** A payload zip from raw byte entries, for entries whose
     * content is not text (the expanded size fixtures). */
    private fun payloadZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    /** A payload zip of STORED entries: the zip headers carry
     * each entry's true size up front, which is what lets a
     * test exercise the declared size refusal. */
    private fun storedZip(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            for ((name, content) in entries) {
                val entry = ZipEntry(name)
                entry.method = ZipEntry.STORED
                entry.size = content.size.toLong()
                val crc = CRC32()
                crc.update(content)
                entry.crc = crc.value
                zip.putNextEntry(entry)
                zip.write(content)
                zip.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private inner class Rig(
        private val cap: Long = RuntimeManager.MAX_EXPANDED_BYTES
    ) {
        val root: File = tmp.newFolder()
        val downloads = mutableMapOf<String, ByteArray>()
        val manager = RuntimeManager(
            rootDir = root,
            runner = { command, extra -> fakeRun(command, extra) },
            fetch = { url, dest ->
                val bytes = downloads[url]
                    ?: throw IllegalStateException("no such url: $url")
                dest.writeBytes(bytes)
                sha256(bytes)
            },
            baseEnv = {
                mapOf("PATH" to "/system/bin", "LD_LIBRARY_PATH" to "/usr/lib")
            },
            maxExpandedBytes = cap
        )

        /** Serve [bytes] at [url]; returns the pin an honest
         * signer would sign for them. */
        fun serve(url: String, bytes: ByteArray): String {
            downloads[url] = bytes
            return sha256(bytes)
        }
    }

    private fun rig(cap: Long = RuntimeManager.MAX_EXPANDED_BYTES) = Rig(cap)

    private fun expectRefusal(block: () -> Unit): String {
        try {
            block()
        } catch (e: IllegalStateException) {
            return e.message ?: ""
        }
        throw AssertionError("expected IllegalStateException")
    }

    @Test
    fun successfulInstallRegistersTheProbedVersion() {
        val rig = rig()
        val url = "https://example.test/node.zip"
        val pin = rig.serve(url, nodePayload("v20.11.0"))
        val rec = rig.manager.install("node", url, pin, "phoenix")
        assertEquals("node", rec.name)
        // The record's version is the probe's answer, not
        // anything the payload claimed in a manifest: the
        // payload has no manifest at all.
        assertEquals("v20.11.0", rec.version)
        assertEquals(url, rec.sourceUrl)
        assertEquals(pin, rec.sha256)
        assertEquals("phoenix", rec.installedBy)
        assertTrue(rec.installedAt > 0)
        assertTrue(File(rig.root, "node/bin/node").isFile)
        assertEquals(listOf(rec), rig.manager.list())
        assertTrue(rig.manager.isPresent("node"))
        assertEquals("v20.11.0", rig.manager.probeInstalled("node"))
    }

    @Test
    fun payloadSymlinksLandAsLinks() {
        val rig = rig()
        val url = "https://example.test/node.zip"
        val bytes = payloadZip(
            mapOf(
                "bin/node" to "#!/bin/sh\necho v20.11.0\n",
                "SYMLINKS.txt" to "node←bin/nodejs\n"
            )
        )
        val pin = rig.serve(url, bytes)
        rig.manager.install("node", url, pin, "phoenix")
        val link = File(rig.root, "node/bin/nodejs")
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("node", Files.readSymbolicLink(link.toPath()).toString())
    }

    @Test
    fun hashMismatchRefusesAndLeavesNoState() {
        val rig = rig()
        val url = "https://example.test/node.zip"
        rig.serve(url, nodePayload("v20.11.0"))
        val msg = expectRefusal {
            rig.manager.install("node", url, "0".repeat(64), "phoenix")
        }
        assertTrue(msg, msg.contains("sha256 mismatch"))
        assertTrue(rig.manager.list().isEmpty())
        assertFalse(File(rig.root, "node").exists())
        assertFalse(rig.manager.isPresent("node"))
    }

    @Test
    fun hashMismatchOnReinstallLeavesThePriorRuntimeUntouched() {
        val rig = rig()
        val url = "https://example.test/node.zip"
        val pin1 = rig.serve(url, nodePayload("v18.19.0"))
        rig.manager.install("node", url, pin1, "phoenix")
        rig.serve(url, nodePayload("v20.11.0"))
        val msg = expectRefusal {
            rig.manager.install("node", url, "f".repeat(64), "phoenix")
        }
        assertTrue(msg, msg.contains("sha256 mismatch"))
        val records = rig.manager.list()
        assertEquals(1, records.size)
        assertEquals("v18.19.0", records[0].version)
        assertEquals(pin1, records[0].sha256)
        assertTrue(
            File(rig.root, "node/bin/node").readText().contains("v18.19.0")
        )
        assertEquals("v18.19.0", rig.manager.probeInstalled("node"))
    }

    @Test
    fun probeFailureRefusesTheInstall() {
        val rig = rig()
        val url = "https://example.test/node.zip"
        // The binary is in place but starts and fails: no echo
        // line, so the fake layer answers exit 1.
        val bytes = payloadZip(
            mapOf("bin/node" to "#!/bin/sh\nexit 3\n")
        )
        val pin = rig.serve(url, bytes)
        val msg = expectRefusal {
            rig.manager.install("node", url, pin, "phoenix")
        }
        assertTrue(msg, msg.contains("did not answer its version probe"))
        assertTrue(rig.manager.list().isEmpty())
        assertFalse(File(rig.root, "node").exists())
    }

    @Test
    fun payloadWithoutTheProbeBinaryIsRefused() {
        val rig = rig()
        val url = "https://example.test/node.zip"
        val bytes = payloadZip(mapOf("bin/other" to "#!/bin/sh\necho hi\n"))
        val pin = rig.serve(url, bytes)
        val msg = expectRefusal {
            rig.manager.install("node", url, pin, "phoenix")
        }
        assertTrue(msg, msg.contains("no bin/node"))
        assertTrue(rig.manager.list().isEmpty())
        assertFalse(File(rig.root, "node").exists())
    }

    @Test
    fun reinstallReplacesCleanlyAfterVerify() {
        val rig = rig()
        val url = "https://example.test/node.zip"
        val pin1 = rig.serve(url, nodePayload("v18.19.0"))
        rig.manager.install("node", url, pin1, "phoenix")
        val pin2 = rig.serve(url, nodePayload("v20.11.0"))
        val rec = rig.manager.install("node", url, pin2, "phoenix")
        assertEquals("v20.11.0", rec.version)
        assertEquals(pin2, rec.sha256)
        assertEquals(1, rig.manager.list().size)
        assertTrue(
            File(rig.root, "node/bin/node").readText().contains("v20.11.0")
        )
        assertEquals("v20.11.0", rig.manager.probeInstalled("node"))
    }

    @Test
    fun failedReinstallLeavesTheOldRuntimeUntouched() {
        val rig = rig()
        val url = "https://example.test/node.zip"
        val pin1 = rig.serve(url, nodePayload("v18.19.0"))
        rig.manager.install("node", url, pin1, "phoenix")
        // The replacement payload verifies against its pin but
        // its binary does not answer the probe.
        val broken = payloadZip(mapOf("bin/node" to "#!/bin/sh\nexit 3\n"))
        val pin2 = rig.serve(url, broken)
        expectRefusal { rig.manager.install("node", url, pin2, "phoenix") }
        val records = rig.manager.list()
        assertEquals(1, records.size)
        assertEquals("v18.19.0", records[0].version)
        assertTrue(
            File(rig.root, "node/bin/node").readText().contains("v18.19.0")
        )
        assertTrue(rig.manager.isPresent("node"))
    }

    @Test
    fun payloadExpandingPastTheCapRefusesAndLeavesThePriorInstallUntouched() {
        val rig = rig(cap = 16_384L)
        val url = "https://example.test/node.zip"
        val pin1 = rig.serve(url, nodePayload("v18.19.0"))
        rig.manager.install("node", url, pin1, "phoenix")
        // A small download that expands far past the cap: the
        // library entry is 64 KiB of zeros, which deflates to
        // almost nothing on the wire and lands whole on disk.
        val bomb = payloadZipBytes(
            mapOf(
                "bin/node" to "#!/bin/sh\necho v20.11.0\n"
                    .toByteArray(Charsets.UTF_8),
                "lib/libnode.so.108" to ByteArray(65_536)
            )
        )
        val pin2 = rig.serve(url, bomb)
        val msg = expectRefusal {
            rig.manager.install("node", url, pin2, "phoenix")
        }
        assertTrue(msg, msg.contains("did not unpack"))
        assertTrue(msg, msg.contains("expanded past the size limit"))
        // The prior runtime, files and record alike, is as it
        // was, and the staging scratch is gone.
        val records = rig.manager.list()
        assertEquals(1, records.size)
        assertEquals("v18.19.0", records[0].version)
        assertEquals(pin1, records[0].sha256)
        assertTrue(
            File(rig.root, "node/bin/node").readText().contains("v18.19.0")
        )
        val staging = File(rig.root, ".staging")
        assertTrue(
            "staging is clean: ${staging.list()?.toList()}",
            staging.listFiles()?.isEmpty() ?: true
        )
    }

    @Test
    fun payloadExpandingPastTheCapInstallsNothingOnAFreshRoot() {
        val rig = rig(cap = 16_384L)
        val url = "https://example.test/node.zip"
        val bomb = payloadZipBytes(
            mapOf(
                "bin/node" to "#!/bin/sh\necho v20.11.0\n"
                    .toByteArray(Charsets.UTF_8),
                "lib/libnode.so.108" to ByteArray(65_536)
            )
        )
        val pin = rig.serve(url, bomb)
        expectRefusal { rig.manager.install("node", url, pin, "phoenix") }
        assertTrue(rig.manager.list().isEmpty())
        assertFalse(File(rig.root, "node").exists())
        assertFalse(rig.manager.isPresent("node"))
    }

    @Test
    fun payloadUnderTheCapInstalls() {
        val rig = rig(cap = 16_384L)
        val url = "https://example.test/node.zip"
        val pin = rig.serve(url, nodePayload("v20.11.0"))
        val rec = rig.manager.install("node", url, pin, "phoenix")
        assertEquals("v20.11.0", rec.version)
        assertTrue(File(rig.root, "node/bin/node").isFile)
        assertTrue(rig.manager.isPresent("node"))
    }

    @Test
    fun expandedCounterCountsEverySmallEntry() {
        // No single entry is anywhere near the cap: forty
        // 200 byte library files are 8,000 bytes between them,
        // and only an honest running total refuses this.
        val entries = LinkedHashMap<String, ByteArray>()
        entries["bin/node"] = "#!/bin/sh\necho v20.11.0\n"
            .toByteArray(Charsets.UTF_8)
        for (i in 1..40) {
            entries["lib/part$i.bin"] = ByteArray(200) { 'x'.code.toByte() }
        }
        val bytes = payloadZipBytes(entries)
        val url = "https://example.test/node.zip"

        val tight = rig(cap = 4_096L)
        val pin = tight.serve(url, bytes)
        val msg = expectRefusal {
            tight.manager.install("node", url, pin, "phoenix")
        }
        assertTrue(msg, msg.contains("expanded past the size limit"))
        assertTrue(tight.manager.list().isEmpty())

        // The same archive under a cap its total honestly
        // fits installs whole, every small entry counted in.
        val roomy = rig(cap = 16_384L)
        val pin2 = roomy.serve(url, bytes)
        val rec = roomy.manager.install("node", url, pin2, "phoenix")
        assertEquals("v20.11.0", rec.version)
        assertTrue(File(roomy.root, "node/lib/part40.bin").isFile)
    }

    @Test
    fun singleEntryDeclaringPastTheCapIsRefusedFromItsHeader() {
        val rig = rig(cap = 4_096L)
        val url = "https://example.test/node.zip"
        // A STORED entry's header declares its size up front:
        // 8,192 declared bytes against a 4,096 cap refuses
        // before the entry's bytes are written at all.
        val bytes = storedZip(
            mapOf(
                "bin/node" to "#!/bin/sh\necho v20.11.0\n"
                    .toByteArray(Charsets.UTF_8),
                "lib/huge.bin" to ByteArray(8_192)
            )
        )
        val pin = rig.serve(url, bytes)
        val msg = expectRefusal {
            rig.manager.install("node", url, pin, "phoenix")
        }
        assertTrue(msg, msg.contains("declares"))
        assertTrue(msg, msg.contains("8192"))
        assertTrue(rig.manager.list().isEmpty())
        assertFalse(File(rig.root, "node").exists())
    }

    @Test
    fun removeDeletesDirectoryAndRecord() {
        val rig = rig()
        val url = "https://example.test/node.zip"
        val pin = rig.serve(url, nodePayload("v20.11.0"))
        rig.manager.install("node", url, pin, "phoenix")
        assertTrue(rig.manager.remove("node"))
        assertFalse(File(rig.root, "node").exists())
        assertTrue(rig.manager.list().isEmpty())
        assertFalse(rig.manager.isPresent("node"))
        // A second remove is a refusal, never a silent success.
        assertFalse(rig.manager.remove("node"))
    }

    @Test
    fun presenceTracksTheTreeNotThePaperwork() {
        val rig = rig()
        assertFalse(rig.manager.isPresent("node"))
        assertNull(rig.manager.probeInstalled("node"))
        val url = "https://example.test/node.zip"
        val pin = rig.serve(url, nodePayload("v20.11.0"))
        rig.manager.install("node", url, pin, "phoenix")
        assertTrue(rig.manager.isPresent("node"))
        // Lose the binary and the record still stands, but
        // presence is a probe, not paperwork: it answers false.
        assertTrue(File(rig.root, "node/bin/node").delete())
        assertEquals(1, rig.manager.list().size)
        assertFalse(rig.manager.isPresent("node"))
        assertNull(rig.manager.probeInstalled("node"))
    }

    @Test
    fun unknownRuntimeNamesAreRefusedEverywhere() {
        val rig = rig()
        val url = "https://example.test/x.zip"
        rig.serve(url, nodePayload("v1"))
        val msg = expectRefusal {
            rig.manager.install("cobol", url, "0".repeat(64), "phoenix")
        }
        assertTrue(msg, msg.contains("unknown runtime"))
        // A path-shaped name is just another unknown runtime:
        // the closed catalog is the path discipline.
        val msg2 = expectRefusal {
            rig.manager.install("node/../../evil", url, "0".repeat(64), "phoenix")
        }
        assertTrue(msg2, msg2.contains("unknown runtime"))
        assertFalse(rig.manager.remove("cobol"))
        assertFalse(rig.manager.isPresent("cobol"))
        assertNull(rig.manager.probeInstalled("cobol"))
        assertTrue(rig.manager.list().isEmpty())
    }
}
