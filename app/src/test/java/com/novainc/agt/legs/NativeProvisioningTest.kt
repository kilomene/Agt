package com.novainc.agt.legs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Fresh install proof logic, off device and socket free: the
 * verdicts a fresh phone install depends on, driven with
 * synthetic ELF headers in a temp native library dir.
 */
class NativeProvisioningTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun elf(machine: Int): ByteArray {
        val bytes = ByteArray(64)
        bytes[0] = 0x7f
        bytes[1] = 'E'.code.toByte()
        bytes[2] = 'L'.code.toByte()
        bytes[3] = 'F'.code.toByte()
        bytes[4] = 2
        bytes[5] = 1
        bytes[18] = (machine and 0xff).toByte()
        bytes[19] = ((machine shr 8) and 0xff).toByte()
        return bytes
    }

    private fun writeBinary(
        dir: File, name: String, machine: Int, executable: Boolean = true
    ): File {
        val file = File(dir, name)
        file.writeBytes(elf(machine))
        file.setExecutable(executable, false)
        return file
    }

    @Test
    fun completeArm64InstallProvesOk() {
        val dir = tmp.newFolder("lib")
        writeBinary(dir, "libcloudflared.so", 183)
        writeBinary(dir, "libproot.so", 183)
        writeBinary(dir, "libagtpty.so", 183, executable = false)
        val checks = NativeProvisioning.assessNativeLibraryDir(
            dir, listOf("arm64-v8a", "armeabi-v7a")
        )
        assertTrue(NativeProvisioning.allOk(checks))
        assertTrue(
            NativeProvisioning.summary(checks)
                .contains("cloudflared")
        )
    }

    @Test
    fun missingCloudflaredIsNamedExactly() {
        val dir = tmp.newFolder("lib")
        writeBinary(dir, "libproot.so", 183)
        val checks = NativeProvisioning.assessNativeLibraryDir(
            dir, listOf("arm64-v8a"),
            NativeProvisioning.TUNNEL_BINARIES
        )
        assertFalse(NativeProvisioning.allOk(checks))
        val cloudflared = checks.first { it.name == "cloudflared" }
        assertEquals(
            NativeProvisioning.Problem.MISSING, cloudflared.problem
        )
        assertEquals(
            "cloudflared binary missing from the app install",
            cloudflared.detail
        )
    }

    @Test
    fun unsupportedPhoneArchitectureIsNotAPackagingFault() {
        val dir = tmp.newFolder("lib")
        val checks = NativeProvisioning.assessNativeLibraryDir(
            dir, listOf("x86"),
            NativeProvisioning.TUNNEL_BINARIES
        )
        assertTrue(checks.all {
            it.problem == NativeProvisioning.Problem.UNSUPPORTED_ABI
        })
        assertTrue(
            NativeProvisioning.summary(checks)
                .contains("AGT installs on arm64-v8a, armeabi-v7a, x86_64")
        )
        assertFalse(NativeProvisioning.supportsAbi(listOf("x86")))
        assertTrue(NativeProvisioning.supportsAbi(listOf("armeabi-v7a")))
        assertTrue(NativeProvisioning.supportsAbi(listOf("x86_64")))
        assertTrue(NativeProvisioning.payloadShipped(listOf("armeabi-v7a")))
        assertFalse(NativeProvisioning.payloadShipped(listOf("x86_64")))
        assertTrue(
            NativeProvisioning.payloadShipped(
                listOf("arm64-v8a", "armeabi-v7a")
            )
        )
    }

    @Test
    fun armv7CompleteInstallProvesOkAsArmElf() {
        val dir = tmp.newFolder("lib")
        writeBinary(dir, "libcloudflared.so", 40)
        writeBinary(dir, "libproot.so", 40)
        writeBinary(dir, "libagtpty.so", 40, executable = false)
        val checks = NativeProvisioning.assessNativeLibraryDir(
            dir, listOf("armeabi-v7a", "armeabi")
        )
        assertTrue(NativeProvisioning.allOk(checks))
        assertEquals(
            "cloudflared present and armeabi-v7a",
            checks.first { it.name == "cloudflared" }.detail
        )
        assertEquals(
            "agtpty present and armeabi-v7a",
            checks.first { it.name == "agtpty" }.detail
        )
    }

    @Test
    fun armv7MissingTunnelBinaryIsMissingNotNotShipped() {
        // Armv7 payload ships now, so a staged build that
        // lost libcloudflared is a packaging fault named
        // missing and retried, never a plain not shipped
        // wait that would hide the broken build forever.
        val dir = tmp.newFolder("lib")
        writeBinary(dir, "libproot.so", 40)
        writeBinary(dir, "libagtpty.so", 40, executable = false)
        val checks = NativeProvisioning.assessNativeLibraryDir(
            dir, listOf("armeabi-v7a", "armeabi")
        )
        val cloudflared = checks.first { it.name == "cloudflared" }
        assertEquals(
            NativeProvisioning.Problem.MISSING, cloudflared.problem
        )
        // An arm64 binary staged into the armv7 folder is
        // wrong architecture, proved by ELF machine.
        val wrong = writeBinary(dir, "libcloudflared.so", 183)
        assertEquals(
            NativeProvisioning.Problem.WRONG_ARCHITECTURE,
            NativeProvisioning.checkBinary(
                "cloudflared", wrong, listOf("armeabi-v7a")
            ).problem
        )
    }

    @Test
    fun x8664TunnelNotShippedSummaryIsOneSentence() {
        val dir = tmp.newFolder("lib")
        writeBinary(dir, "libagtpty.so", 62, executable = false)
        val checks = NativeProvisioning.assessNativeLibraryDir(
            dir, listOf("x86_64", "x86")
        )
        val tunnel = checks.filter { it.name != "agtpty" }
        assertTrue(tunnel.all {
            it.problem ==
                NativeProvisioning.Problem.NOT_SHIPPED_FOR_ARCH
        })
        // One sentence naming both binaries together. The
        // old join repeated the not shipped paragraph once
        // per binary on the home card.
        assertEquals(
            "cloudflared and proot for x86_64 are not " +
                "shipped in this build yet.",
            NativeProvisioning.summary(checks)
        )
        assertTrue(checks.first { it.name == "agtpty" }.ok)
    }

    @Test
    fun unsupportedSummaryDedupesSharedSentence() {
        val dir = tmp.newFolder("lib")
        val checks = NativeProvisioning.assessNativeLibraryDir(
            dir, listOf("x86"),
            NativeProvisioning.TUNNEL_BINARIES
        )
        val summary = NativeProvisioning.summary(checks)
        val installs = "AGT installs on"
        assertEquals(
            summary.indexOf(installs),
            summary.lastIndexOf(installs)
        )
        assertTrue(summary.length <= 240)
    }

    @Test
    fun x8664PtyProvesAndArm64PtyInItsFolderIsWrongArch() {
        val dir = tmp.newFolder("lib")
        val good = writeBinary(dir, "libagtpty.so", 62, executable = false)
        assertTrue(
            NativeProvisioning.checkBinary(
                "agtpty", good, listOf("x86_64", "x86"),
                mustExecute = false
            ).ok
        )
        val wrong = writeBinary(dir, "libwrong.so", 183, executable = false)
        assertEquals(
            NativeProvisioning.Problem.WRONG_ARCHITECTURE,
            NativeProvisioning.checkBinary(
                "agtpty", wrong, listOf("x86_64"),
                mustExecute = false
            ).problem
        )
    }

    @Test
    fun wrongArchitectureAndNonExecutableAreDistinct() {
        val dir = tmp.newFolder("lib")
        val x86 = writeBinary(dir, "libcloudflared.so", 62)
        val wrong = NativeProvisioning.checkBinary(
            "cloudflared", x86, listOf("arm64-v8a")
        )
        assertEquals(
            NativeProvisioning.Problem.WRONG_ARCHITECTURE,
            wrong.problem
        )
        val noExec = writeBinary(
            dir, "libproot.so", 183, executable = false
        )
        val notExec = NativeProvisioning.checkBinary(
            "proot", noExec, listOf("arm64-v8a")
        )
        assertEquals(
            NativeProvisioning.Problem.NOT_EXECUTABLE,
            notExec.problem
        )
    }

    @Test
    fun emptyAndNonElfFilesFailTheProof() {
        val dir = tmp.newFolder("lib")
        val empty = File(dir, "libcloudflared.so").apply {
            writeBytes(ByteArray(0))
            setExecutable(true, false)
        }
        assertEquals(
            NativeProvisioning.Problem.EMPTY,
            NativeProvisioning.checkBinary(
                "cloudflared", empty, listOf("arm64-v8a")
            ).problem
        )
        val text = File(dir, "libproot.so").apply {
            writeText("not a binary")
            setExecutable(true, false)
        }
        assertEquals(
            NativeProvisioning.Problem.WRONG_ARCHITECTURE,
            NativeProvisioning.checkBinary(
                "proot", text, listOf("arm64-v8a")
            ).problem
        )
    }

    @Test
    fun deskServeCommandMatchesTheBundleStartScript() {
        val bundle = File("/data/files/desk/bundles/v2")
        val data = File("/data/files/desk/pb_data")
        assertEquals(
            listOf(
                "/data/files/desk/bundles/v2/novabase",
                "serve",
                "--http=127.0.0.1:18090",
                "--dir=/data/files/desk/pb_data",
                "--hooksDir=/data/files/desk/bundles/v2/pb_hooks",
                "--migrationsDir=" +
                    "/data/files/desk/bundles/v2/pb_migrations",
                "--hooksPool=2",
                "--hooksWatch=false"
            ),
            NativeProvisioning.deskServeCommand(bundle, data)
        )
    }
}
