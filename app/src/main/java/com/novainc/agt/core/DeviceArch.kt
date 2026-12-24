package com.novainc.agt.core

/**
 * Which CPU family this phone is, and what native payload the
 * APK honestly carries for it.
 *
 * The APK installs on three ABI families: arm64-v8a,
 * armeabi-v7a and x86_64. Only arm64-v8a carries the full
 * native payload today (Linux bootstrap, cloudflared, proot,
 * NovaBase desk, package catalog). The other two carry the
 * core shell: the app, dashboard, fleet pairing and the PTY
 * library compiled for that CPU. Their bootstrap asset names
 * are reserved here so selection code never guesses, and
 * [bootstrapSha256] stays null until a real bootstrap zip for
 * that CPU is built, pinned and staged by the build. A null
 * pin means not shipped, and every caller must say so in
 * plain words instead of crashing or retrying forever.
 *
 * Pure logic with no Android types, so selection is unit
 * testable off device. Callers pass Build.SUPPORTED_ABIS.
 */
enum class DeviceArch(
    val abi: String,
    val bootstrapAsset: String,
    val bootstrapSha256: String?,
    val pkgArch: String,
    val elfMachine: Int,
    val prootLoaderName: String
) {
    ARM64(
        abi = "arm64-v8a",
        bootstrapAsset = AgtConfig.BOOTSTRAP_ASSET,
        bootstrapSha256 = AgtConfig.BOOTSTRAP_SHA256,
        pkgArch = "arm64",
        elfMachine = 183,
        prootLoaderName = "proot-loader"
    ),
    ARMV7(
        abi = "armeabi-v7a",
        bootstrapAsset = "bootstrap-armv7.zip",
        bootstrapSha256 = null,
        pkgArch = "armhf",
        elfMachine = 40,
        prootLoaderName = "proot-loader32"
    ),
    X86_64(
        abi = "x86_64",
        bootstrapAsset = "bootstrap-x86_64.zip",
        bootstrapSha256 = null,
        pkgArch = "amd64",
        elfMachine = 62,
        prootLoaderName = "proot-loader"
    );

    /** True when this build carries the Linux bootstrap for
     * this CPU. Arm64 only today. */
    val bootstrapShipped: Boolean get() = bootstrapSha256 != null

    /** True when this build carries the tunnel and desk native
     * binaries for this CPU. Arm64 only today, same gate as
     * the bootstrap because they ship together per CPU. */
    val nativePayloadShipped: Boolean get() = bootstrapShipped

    /** The plain owner facing state when the payload for this
     * CPU is not in the build yet. Null when it is shipped. */
    fun notShippedMessage(what: String): String? =
        if (bootstrapShipped) null else
            "$what for $abi is not shipped in this build yet. " +
                "The core shell, dashboard and fleet pairing " +
                "work on this phone. The Linux layer, tunnel, " +
                "desk and package catalog wait for the $abi " +
                "native build."

    companion object {
        /** Every ABI the APK declares to the installer. */
        val INSTALLABLE_ABIS: List<String> =
            DeviceArch.entries.map { it.abi }

        /**
         * Pick this phone CPU from its supported ABI list, in
         * the phone own preference order. An arm64 phone lists
         * arm64-v8a first and also lists armeabi-v7a, so order
         * decides and arm64 wins. An x86_64 phone with arm
         * translation lists x86_64 first, so the native CPU
         * wins over translation. Null when the phone CPU is
         * none of the three, for example a 32 bit x86 phone.
         */
        fun select(supportedAbis: List<String>): DeviceArch? {
            for (abi in supportedAbis) {
                val match = DeviceArch.entries.firstOrNull { it.abi == abi }
                if (match != null) return match
            }
            return null
        }

        /** The bootstrap asset for a phone, or null when its
         * CPU is outside the installable set. The asset name
         * is returned even when not shipped yet, so callers
         * report the exact missing piece by name. */
        fun bootstrapAssetFor(supportedAbis: List<String>): String? =
            select(supportedAbis)?.bootstrapAsset
    }
}
