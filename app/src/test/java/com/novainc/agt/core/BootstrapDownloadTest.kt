package com.novainc.agt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/**
 * Signed bootstrap download road off device: manifest
 * signature refusal, per CPU entry choice, resume from held
 * bytes, server ignoring the range, offline keeping the
 * partial, checksum refusal deleting the pack. No socket
 * anywhere; the transport is a fake.
 */
class BootstrapDownloadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun entry(
        payload: ByteArray,
        abi: String = "armeabi-v7a",
        version: String = "agt-bootstrap-v7",
        url: String = "https://example.invalid/bootstrap-armv7.zip",
        sha: String = sha256(payload)
    ) = BootstrapManifest.Entry(
        abi, version, url, payload.size.toLong(), sha
    )

    private fun manifest(
        vararg entries: BootstrapManifest.Entry
    ) = BootstrapManifest.Manifest(
        entries.toList(),
        Base64.getEncoder().encodeToString(ByteArray(64) { 7 })
    )

    @Test
    fun manifestChoicePicksOwnCpuOnlyWhenSignatureVerifies() {
        val payload = "armv7 pack".toByteArray()
        val other = "x86 pack".toByteArray()
        val manifest = manifest(
            entry(other, abi = "x86_64"),
            entry(payload)
        )
        val ready = BootstrapManifest.choose(
            manifest, DeviceArch.ARMV7, "agt-bootstrap-v7"
        ) { _, _ -> true }
        assertTrue(ready is BootstrapManifest.Choice.Ready)
        assertEquals(
            "armeabi-v7a",
            (ready as BootstrapManifest.Choice.Ready).entry.abi
        )

        val badSignature = BootstrapManifest.choose(
            manifest, DeviceArch.ARMV7, "agt-bootstrap-v7"
        ) { _, _ -> false }
        assertTrue(badSignature is BootstrapManifest.Choice.Refused)
        assertTrue(
            (badSignature as BootstrapManifest.Choice.Refused)
                .message.contains("did not verify")
        )
    }

    @Test
    fun manifestRefusalsArePlainAndExact() {
        val payload = "pack".toByteArray()
        val noEntry = BootstrapManifest.choose(
            manifest(entry(payload, abi = "x86_64")),
            DeviceArch.ARMV7, "agt-bootstrap-v7"
        ) { _, _ -> true }
        assertTrue(
            (noEntry as BootstrapManifest.Choice.Refused)
                .message.contains("not shipped in this build yet")
        )

        val wrongVersion = BootstrapManifest.choose(
            manifest(entry(payload, version = "agt-bootstrap-v6")),
            DeviceArch.ARMV7, "agt-bootstrap-v7"
        ) { _, _ -> true }
        assertTrue(
            (wrongVersion as BootstrapManifest.Choice.Refused)
                .message.contains("agt-bootstrap-v6")
        )

        val plainHttp = BootstrapManifest.choose(
            manifest(
                entry(payload, url = "http://example.invalid/p.zip")
            ),
            DeviceArch.ARMV7, "agt-bootstrap-v7"
        ) { _, _ -> true }
        assertTrue(
            (plainHttp as BootstrapManifest.Choice.Refused)
                .message.contains("not https")
        )
    }

    @Test
    fun downloadResumesFromHeldBytes() {
        val payload = ByteArray(1000) { (it % 251).toByte() }
        val dir = tmp.newFolder("packs")
        File(dir, "armeabi-v7a.zip.part")
            .writeBytes(payload.copyOfRange(0, 400))
        var rangeSeen = -1L
        val downloader = BootstrapDownloader { _, rangeStart ->
            rangeSeen = rangeStart
            BootstrapDownloader.Response(
                206,
                ByteArrayInputStream(
                    payload.copyOfRange(rangeStart.toInt(), payload.size)
                )
            )
        }
        val result = downloader.fetch(entry(payload), dir)
        assertEquals(400L, rangeSeen)
        assertTrue(result is BootstrapDownloader.Result.Ready)
        val file = (result as BootstrapDownloader.Result.Ready).file
        assertTrue(file.readBytes().contentEquals(payload))
        assertFalse(File(dir, "armeabi-v7a.zip.part").exists())
    }

    @Test
    fun serverIgnoringRangeRestartsClean() {
        val payload = ByteArray(600) { (it % 241).toByte() }
        val dir = tmp.newFolder("packs")
        File(dir, "armeabi-v7a.zip.part")
            .writeBytes(ByteArray(400) { 99 })
        val downloader = BootstrapDownloader { _, _ ->
            BootstrapDownloader.Response(
                200, ByteArrayInputStream(payload)
            )
        }
        val result = downloader.fetch(entry(payload), dir)
        assertTrue(result is BootstrapDownloader.Result.Ready)
        assertTrue(
            (result as BootstrapDownloader.Result.Ready)
                .file.readBytes().contentEquals(payload)
        )
    }

    @Test
    fun offlineKeepsPartialAndNamesResume() {
        val payload = ByteArray(1000) { 3 }
        val dir = tmp.newFolder("packs")
        File(dir, "armeabi-v7a.zip.part")
            .writeBytes(payload.copyOfRange(0, 250))
        val downloader = BootstrapDownloader { _, _ ->
            throw java.io.IOException("no network")
        }
        val result = downloader.fetch(entry(payload), dir)
        assertTrue(result is BootstrapDownloader.Result.Offline)
        val offline = result as BootstrapDownloader.Result.Offline
        assertEquals(250L, offline.heldBytes)
        assertTrue(offline.message.contains("resumes"))
        assertEquals(
            250L, File(dir, "armeabi-v7a.zip.part").length()
        )
    }

    @Test
    fun checksumMismatchDeletesPackAndRefuses() {
        val payload = ByteArray(500) { 5 }
        val dir = tmp.newFolder("packs")
        val downloader = BootstrapDownloader { _, _ ->
            BootstrapDownloader.Response(
                200, ByteArrayInputStream(payload)
            )
        }
        val wrongPin = entry(payload, sha = sha256("other".toByteArray()))
        val result = downloader.fetch(wrongPin, dir)
        assertTrue(result is BootstrapDownloader.Result.Refused)
        assertTrue(
            (result as BootstrapDownloader.Result.Refused)
                .message.contains("checksum did not match")
        )
        assertFalse(File(dir, "armeabi-v7a.zip.part").exists())
        assertFalse(File(dir, "armeabi-v7a.zip").exists())
    }

    @Test
    fun shortStreamIsOfflineWithHeldBytesForResume() {
        val payload = ByteArray(1000) { 9 }
        val dir = tmp.newFolder("packs")
        val downloader = BootstrapDownloader { _, _ ->
            BootstrapDownloader.Response(
                200,
                ByteArrayInputStream(payload.copyOfRange(0, 300))
            )
        }
        val result = downloader.fetch(entry(payload), dir)
        assertTrue(result is BootstrapDownloader.Result.Offline)
        assertEquals(
            300L,
            (result as BootstrapDownloader.Result.Offline).heldBytes
        )
        assertEquals(
            300L, File(dir, "armeabi-v7a.zip.part").length()
        )
    }
}
