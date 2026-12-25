package com.novainc.agt.core

/**
 * One universal APK for every phone. The owner never guesses
 * a variant and never needs to know the RAM or CPU of a
 * phone beforehand: Android picks the matching native
 * library folder inside the APK, and this module reads the
 * phone facts the app detected (model, Android version, CPU
 * ABI list, total RAM, free storage) and chooses the profile
 * and bootstrap automatically.
 *
 * Pure logic, no Android types. DeviceDetection reads the
 * real values from the phone and hands them here, so every
 * tier boundary and storage gate is unit testable off
 * device.
 */
enum class RamTier(val title: String, val caps: ProfileCaps) {
    LITE(
        "Lite",
        ProfileCaps(
            maxDeploymentsPerAgent = 1,
            maxTotalDeployments = 1,
            childHeapCapMb = 256,
            xfceDefaultOn = false,
            watchDefaultOn = false,
            prootDistroAuto = false,
            catalogCacheMb = 16,
            pressureThresholdPercent = 75,
            restoreStaggerMs = 8_000L
        )
    ),
    SMALL(
        "Small",
        ProfileCaps(
            maxDeploymentsPerAgent = 2,
            maxTotalDeployments = 3,
            childHeapCapMb = 512,
            xfceDefaultOn = false,
            watchDefaultOn = false,
            prootDistroAuto = false,
            catalogCacheMb = 32,
            pressureThresholdPercent = 80,
            restoreStaggerMs = 4_000L
        )
    ),
    FULL(
        "Full",
        ProfileCaps(
            // The long standing defaults, unchanged, so the
            // main phone behaves exactly as before.
            maxDeploymentsPerAgent = 10,
            maxTotalDeployments = 50,
            childHeapCapMb = 0,
            xfceDefaultOn = true,
            watchDefaultOn = true,
            prootDistroAuto = true,
            catalogCacheMb = 128,
            pressureThresholdPercent = 85,
            restoreStaggerMs = 2_000L
        )
    );

    companion object {
        /**
         * Tier from ActivityManager totalMem. Phones report
         * less than the marketed RAM because firmware and
         * the GPU carve out their share first: a marketed
         * 1 GB phone reports about 0.9 GB, 2 GB about
         * 1.8 GB, 3 GB about 2.8 GB, 4 GB about 3.7 GB.
         * The cut lines sit between those reported values,
         * so marketed size lands in the tier the owner
         * would name: under 2 GB lite, 2 to 3 GB small,
         * 4 GB and above full.
         * Unknown RAM (zero or negative) reads as lite, the
         * safe side for a phone we cannot measure.
         */
        fun forTotalRamBytes(totalRamBytes: Long): RamTier = when {
            totalRamBytes < 1_500_000_000L -> LITE
            totalRamBytes < 3_400_000_000L -> SMALL
            else -> FULL
        }

        /** Owner override word from Settings, or null for
         * automatic. Unknown words read as automatic, never
         * as a crash. */
        fun fromOverride(word: String?): RamTier? = when (
            word?.trim()?.lowercase()
        ) {
            "lite" -> LITE
            "small" -> SMALL
            "full" -> FULL
            else -> null
        }
    }
}

/**
 * What a profile allows. Defaults for fresh phones and new
 * work only: a profile never flips an existing deployment,
 * a deliberate stop, XFCE or watch state the owner already
 * set. childHeapCapMb zero means no cap is injected, which
 * is the full profile and the old behavior.
 */
data class ProfileCaps(
    val maxDeploymentsPerAgent: Int,
    val maxTotalDeployments: Int,
    val childHeapCapMb: Int,
    val xfceDefaultOn: Boolean,
    val watchDefaultOn: Boolean,
    val prootDistroAuto: Boolean,
    val catalogCacheMb: Int,
    val pressureThresholdPercent: Int,
    val restoreStaggerMs: Long
)

enum class BootstrapGate {
    /** Bootstrap for this CPU is inside the APK. */
    READY_BUNDLED,

    /** Bootstrap for this CPU downloads from the signed
     * manifest road. */
    READY_DOWNLOAD,

    /** No bootstrap published for this CPU yet. Core shell,
     * dashboard and fleet pairing still work. */
    NOT_PUBLISHED,

    /** Free storage cannot hold the bootstrap safely. */
    STORAGE_BLOCKED,

    /** CPU outside the installable set. */
    UNSUPPORTED_CPU
}

/** The phone facts the app detected, plus every choice made
 * from them. This is what the first launch surface and the
 * Settings screen show, so the owner sees the same values
 * the app acted on. */
data class DetectedDevice(
    val model: String,
    val androidRelease: String,
    val sdkInt: Int,
    val supportedAbis: List<String>,
    val arch: DeviceArch?,
    val totalRamBytes: Long,
    val freeStorageBytes: Long,
    val tier: RamTier,
    val tierOverridden: Boolean,
    val bootstrapGate: BootstrapGate,
    val bootstrapMessage: String,
    val cpuCores: Int = 0
) {
    val caps: ProfileCaps get() = tier.caps

    fun ramText(): String = formatBytes(totalRamBytes)
    fun freeStorageText(): String = formatBytes(freeStorageBytes)

    fun profileText(): String =
        tier.title + if (tierOverridden) " (owner choice)" else " (automatic)"

    /** Plain lines for the first launch surface and
     * Settings. One source, so both screens agree. */
    fun summaryLines(): List<Pair<String, String>> = listOf(
        "Phone" to model.ifBlank { "Unknown model" },
        "Android" to (androidRelease.ifBlank { "?" } +
            " (API " + sdkInt + ")"),
        "CPU" to ((arch?.abi ?: supportedAbis.joinToString(", ")
            .ifEmpty { "unknown" }) +
            if (cpuCores > 0) ", " + cpuCores + " cores" else ""),
        "RAM" to ramText(),
        "Free storage" to freeStorageText(),
        "Profile" to profileText(),
        "Linux layer" to bootstrapMessage
    )

    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes <= 0L) return "unknown"
            val gb = bytes / 1_000_000_000.0
            return if (gb >= 1.0) {
                String.format(java.util.Locale.US, "%.1f GB", gb)
            } else {
                String.format(
                    java.util.Locale.US, "%.0f MB", bytes / 1_000_000.0
                )
            }
        }
    }
}

object DeviceProfile {

    /** Free storage the bootstrap road wants before it
     * starts: the pack itself, its extracted tree at about
     * three times the pack, and working headroom. The
     * bundled arm64 bootstrap is about 52 MB, so the floor
     * lands near 360 MB. Below it the app says so plainly
     * instead of dying half extracted. */
    fun requiredFreeBytes(bootstrapPackBytes: Long): Long {
        val pack = if (bootstrapPackBytes > 0L) {
            bootstrapPackBytes
        } else {
            52_000_000L
        }
        return pack * 4 + 150_000_000L
    }

    /**
     * Choose everything from detected facts.
     *
     * [bootstrapPackBytes] is the download or bundled pack
     * size when known, zero when not. [downloadPublished]
     * says a signed manifest entry exists for this CPU.
     * Bundled wins over download, so the arm64 main phone
     * road is byte for byte the old road.
     */
    fun detect(
        model: String,
        androidRelease: String,
        sdkInt: Int,
        supportedAbis: List<String>,
        totalRamBytes: Long,
        freeStorageBytes: Long,
        overrideWord: String? = null,
        bootstrapPackBytes: Long = 0L,
        downloadPublished: Boolean = false,
        forceFullProfile: Boolean = false,
        cpuCores: Int = 0
    ): DetectedDevice {
        val arch = DeviceArch.select(supportedAbis)
        val override = RamTier.fromOverride(overrideWord)
        // The redmi10c owner build is full profile by
        // definition, whatever RAM variant the owner unit
        // carries. An explicit owner override in Settings
        // still wins over the force.
        val tier = override ?: if (forceFullProfile) {
            RamTier.FULL
        } else {
            RamTier.forTotalRamBytes(totalRamBytes)
        }
        // The signed download road is per CPU: the manifest
        // being published says nothing for a CPU with no pack
        // on it, so x86_64 never reads download ready just
        // because the armv7 pack exists.
        val downloadForArch = downloadPublished &&
            arch?.bootstrapViaManifest == true
        val storageOk = freeStorageBytes >=
            requiredFreeBytes(bootstrapPackBytes)
        val gate: BootstrapGate
        val message: String
        when {
            arch == null -> {
                gate = BootstrapGate.UNSUPPORTED_CPU
                message = "This CPU is outside the AGT install " +
                    "set (" +
                    DeviceArch.INSTALLABLE_ABIS.joinToString(", ") +
                    ")."
            }
            !arch.bootstrapShipped && !downloadForArch -> {
                gate = BootstrapGate.NOT_PUBLISHED
                message = arch.notShippedMessage("Linux bootstrap")
                    ?: "Linux bootstrap is not published for " +
                        arch.abi + " yet."
            }
            !storageOk -> {
                gate = BootstrapGate.STORAGE_BLOCKED
                message = "Free storage is " +
                    DetectedDevice.formatBytes(freeStorageBytes) +
                    ". The Linux layer needs about " +
                    DetectedDevice.formatBytes(
                        requiredFreeBytes(bootstrapPackBytes)
                    ) + " free before it starts. Free some space, " +
                    "then reopen AGT. The core shell and fleet " +
                    "pairing work meanwhile."
            }
            arch.bootstrapShipped -> {
                gate = BootstrapGate.READY_BUNDLED
                message = "Bootstrap for " + arch.abi +
                    " is inside this APK and installs on its own."
            }
            else -> {
                gate = BootstrapGate.READY_DOWNLOAD
                message = "Bootstrap for " + arch.abi +
                    " downloads once from the signed AGT road, " +
                    "resumes if the network drops, and is refused " +
                    "if its checksum does not match."
            }
        }
        return DetectedDevice(
            model = model,
            androidRelease = androidRelease,
            sdkInt = sdkInt,
            supportedAbis = supportedAbis,
            arch = arch,
            totalRamBytes = totalRamBytes,
            freeStorageBytes = freeStorageBytes,
            tier = tier,
            tierOverridden = override != null,
            bootstrapGate = gate,
            bootstrapMessage = message,
            cpuCores = cpuCores
        )
    }
}


/** Universal Fleet setup policy, pure for tests. Detection
 * never gates setup. Missing or broken bootstrap auto
 * starts on service start and on upgrade. Repair and
 * Retry are the same road with force flags, never a
 * confirmation wall. Pause is the only owner stop, and
 * resume continues held bytes. Not shipped CPU and
 * already installed are the only quiet states. */
object BootstrapAutoStart {
    enum class Action {
        START, REPAIR, WAIT_INSTALLING, WAIT_PAUSED,
        ALREADY_READY, NOT_SHIPPED
    }

    fun decide(
        installed: Boolean,
        missingCount: Int,
        notShipped: Boolean,
        installing: Boolean,
        paused: Boolean,
        forceRepair: Boolean = false,
        deviceProfileSeen: Boolean = false
    ): Action = when {
        installing -> Action.WAIT_INSTALLING
        paused && !forceRepair -> Action.WAIT_PAUSED
        notShipped -> Action.NOT_SHIPPED
        installed && missingCount == 0 && !forceRepair ->
            Action.ALREADY_READY
        forceRepair || missingCount > 0 -> Action.REPAIR
        else -> Action.START
    }

    /** Missing paths summary for owner screens. Count and
     * next step plain, exact paths stay in Settings and
     * telemetry, never a wall across Console. */
    /** Failure shape for the auto retry road. A network
     * drop, a manifest fetch failure or a download stop
     * can heal on its own, so those retry. An extraction
     * or merge defect fails identically every attempt:
     * the Infinix 1.7.43 merge died at the same
     * .agt-new ENOENT every 20 seconds, reextracting
     * the whole pack each time and never progressing.
     * Deterministic failures get a bounded number of
     * automatic attempts, then stop with the exact
     * error standing and Repair in the owner hand. A
     * Repair tap, or an APK update carrying a fixed
     * algorithm, starts the count fresh. */
    enum class FailureKind { TRANSIENT, DETERMINISTIC }

    const val MAX_DETERMINISTIC_ATTEMPTS = 3

    fun failureKind(message: String): FailureKind {
        val text = message.lowercase()
        val deterministic = listOf(
            ".agt-new",
            "open failed: enoent",
            "link extraction failed",
            "extracted incomplete",
            "install incomplete",
            "checksum mismatch",
            "checksum did not match",
            "escapes the prefix",
            "could not create directory",
            "signature did not verify",
            "signature is unreadable",
            "not https",
            "impossible size",
            "no valid checksum pin"
        )
        return if (deterministic.any { it in text }) {
            FailureKind.DETERMINISTIC
        } else {
            FailureKind.TRANSIENT
        }
    }

    /** [sameFailureCount] counts consecutive attempts
     * that failed with this exact message, this attempt
     * included. Transient failures always retry.
     * Deterministic failures retry only while the count
     * is under the bound. */
    fun shouldAutoRetry(
        message: String,
        sameFailureCount: Int
    ): Boolean =
        failureKind(message) == FailureKind.TRANSIENT ||
            sameFailureCount < MAX_DETERMINISTIC_ATTEMPTS

    fun missingSummary(missingCount: Int): String =
        if (missingCount <= 0) "" else
            "Missing " + missingCount + " Linux files. " +
                "Setup starts automatically, progress is " +
                "below, exact paths are in Settings."
}
