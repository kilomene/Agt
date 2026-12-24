package com.novainc.agt.legs

import com.novainc.agt.core.DeviceArch
import java.io.File

/**
 * Fresh install proof for the native binaries AGT executes.
 *
 * The APK installs on arm64-v8a, armeabi-v7a and x86_64.
 * Only arm64-v8a carries cloudflared, proot, the Linux
 * bootstrap and the NovaBase desk today. The other two carry
 * the core shell plus libagtpty compiled for that CPU, and
 * this object is the runtime half of that contract: before a
 * leg tries to exec a binary it proves the file is present,
 * non empty, executable where execution is required, and an
 * ELF for this phone CPU. A binary whose CPU build is not
 * shipped yet is reported as exactly that, never as a
 * packaging fault and never as a crash, so the tunnel and
 * desk wait quietly while the core shell and fleet pairing
 * work. Root plays no part in any of this: nothing here, in
 * the manifest or in the build asks for root, and CPU
 * compatibility is decided by the ABI folders in the APK
 * against the phone supported ABI list alone.
 *
 * Pure file logic with no Android types, so the whole verdict
 * is unit testable off device with no sockets and no phone.
 */
object NativeProvisioning {

    /** The ABI carrying the full native payload today. */
    const val SUPPORTED_ABI = "arm64-v8a"

    /** Every ABI the APK installs on. */
    val INSTALLABLE_ABIS: List<String> = DeviceArch.INSTALLABLE_ABIS

    /** ELF e_machine value for AArch64. */
    const val ELF_MACHINE_AARCH64 = 183

    enum class Problem {
        NONE,
        UNSUPPORTED_ABI,
        NOT_SHIPPED_FOR_ARCH,
        MISSING,
        EMPTY,
        NOT_EXECUTABLE,
        WRONG_ARCHITECTURE
    }

    data class Check(
        val name: String,
        val problem: Problem,
        val detail: String
    ) {
        val ok: Boolean get() = problem == Problem.NONE
    }

    /** One binary the app expects in its native library dir.
     * [mustExecute] is false for a loadable shared library such
     * as libagtpty.so, true for binaries the app execs. */
    data class Expected(val fileName: String, val mustExecute: Boolean)

    val TUNNEL_BINARIES = listOf(
        Expected("libcloudflared.so", mustExecute = true),
        Expected("libproot.so", mustExecute = true)
    )

    val NATIVE_LIBRARIES = TUNNEL_BINARIES +
        Expected("libagtpty.so", mustExecute = false)

    /** True when the APK can install on this phone CPU. */
    fun supportsAbi(supportedAbis: List<String>): Boolean =
        DeviceArch.select(supportedAbis) != null

    /** True when the full native payload ships for this
     * phone CPU. Arm64 only today. */
    fun payloadShipped(supportedAbis: List<String>): Boolean =
        DeviceArch.select(supportedAbis)?.nativePayloadShipped == true

    /**
     * The ELF machine type from the first bytes of a file, or
     * null when the bytes are not an ELF header at all. Handles
     * both endiannesses: e_machine is the two bytes at offset 18,
     * read in the order the EI_DATA byte at offset 5 declares.
     */
    fun elfMachine(header: ByteArray): Int? {
        if (header.size < 20) return null
        if (header[0] != 0x7f.toByte() || header[1] != 'E'.code.toByte() ||
            header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()
        ) {
            return null
        }
        val lo = header[18].toInt() and 0xff
        val hi = header[19].toInt() and 0xff
        return when (header[5].toInt()) {
            1 -> lo or (hi shl 8)
            2 -> hi or (lo shl 8)
            else -> null
        }
    }

    fun elfMachine(file: File): Int? = try {
        file.inputStream().use { input ->
            val header = ByteArray(20)
            var read = 0
            while (read < header.size) {
                val n = input.read(header, read, header.size - read)
                if (n < 0) break
                read += n
            }
            elfMachine(header.copyOf(read))
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Prove one binary. The CPU verdict comes first: on a
     * phone whose CPU the APK does not install on at all, and
     * on a phone whose CPU build is not shipped yet, a
     * missing tunnel binary is not a packaging fault and
     * must not be reported as one. libagtpty ships for every
     * installable CPU, so it is always proved as a real file
     * for this phone CPU.
     */
    fun checkBinary(
        name: String,
        file: File,
        supportedAbis: List<String>,
        mustExecute: Boolean = true
    ): Check {
        val arch = DeviceArch.select(supportedAbis)
            ?: return Check(
                name, Problem.UNSUPPORTED_ABI,
                "$name cannot run on this phone architecture " +
                    "(${supportedAbis.joinToString(", ").ifEmpty { "unknown" }}); " +
                    "AGT installs on " +
                    INSTALLABLE_ABIS.joinToString(", ")
            )
        val shipsForArch = name == "agtpty" || arch.nativePayloadShipped
        if (!shipsForArch) {
            return Check(
                name, Problem.NOT_SHIPPED_FOR_ARCH,
                arch.notShippedMessage(name) ?: name
            )
        }
        if (!file.exists()) {
            return Check(
                name, Problem.MISSING,
                "$name binary missing from the app install"
            )
        }
        if (!file.isFile || file.length() == 0L) {
            return Check(
                name, Problem.EMPTY,
                "$name binary in the app install is empty"
            )
        }
        val machine = elfMachine(file)
        if (machine != arch.elfMachine) {
            return Check(
                name, Problem.WRONG_ARCHITECTURE,
                "$name binary in the app install is not a " +
                    "${arch.abi} ELF" +
                    (machine?.let { " (ELF machine $it)" } ?: "")
            )
        }
        if (mustExecute && !file.canExecute()) {
            return Check(
                name, Problem.NOT_EXECUTABLE,
                "$name binary in the app install is not executable"
            )
        }
        return Check(name, Problem.NONE, "$name present and ${arch.abi}")
    }

    /** Prove every expected binary in a native library dir. */
    fun assessNativeLibraryDir(
        nativeLibraryDir: File,
        supportedAbis: List<String>,
        expected: List<Expected> = NATIVE_LIBRARIES
    ): List<Check> = expected.map { item ->
        checkBinary(
            name = item.fileName.removePrefix("lib").removeSuffix(".so"),
            file = File(nativeLibraryDir, item.fileName),
            supportedAbis = supportedAbis,
            mustExecute = item.mustExecute
        )
    }

    fun allOk(checks: List<Check>): Boolean = checks.all { it.ok }

    /** The owner facing summary: every failing check in words,
     * or the proof that all of them stand. */
    fun summary(checks: List<Check>): String {
        val failing = checks.filter { !it.ok }
        if (failing.isEmpty()) {
            return "native binaries present: " +
                checks.joinToString(", ") { it.name }
        }
        return failing.joinToString("; ") { it.detail }
    }

    /**
     * The NovaBase serve command, exactly the start.sh line
     * owned by the app so the desk process no longer depends on
     * the Linux bootstrap shell being installed first. The desk
     * binary is a static AArch64 executable; it execs directly.
     */
    fun deskServeCommand(bundleDir: File, dataDir: File): List<String> =
        listOf(
            File(bundleDir, "novabase").absolutePath,
            "serve",
            "--http=127.0.0.1:18090",
            "--dir=" + dataDir.absolutePath,
            "--hooksDir=" + File(bundleDir, "pb_hooks").absolutePath,
            "--migrationsDir=" +
                File(bundleDir, "pb_migrations").absolutePath,
            // Quiet control plane profile: small hooks pool,
            // no hooks file watching in the dark.
            "--hooksPool=2",
            "--hooksWatch=false"
        )
}
