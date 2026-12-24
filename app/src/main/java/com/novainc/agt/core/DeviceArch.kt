package com.novainc.agt.core

/**
 * Which CPU family this phone is, and what native payload the
 * APK honestly carries for it.
 *
 * The APK installs on three ABI families: arm64-v8a,
 * armeabi-v7a and x86_64.
 *
 * arm64-v8a carries everything bundled: Linux bootstrap,
 * cloudflared, proot and the NovaBase desk bundle, pinned.
 *
 * armeabi-v7a carries the native binaries (cloudflared and
 * proot staged into its jniLibs folder by the build) and
 * its own desk bundle asset, while its Linux bootstrap
 * arrives once through the signed download manifest road
 * (AgtConfig.BOOTSTRAP_MANIFEST_URL) instead of riding in
 * the APK. [bootstrapShipped] therefore stays false for
 * armv7: it means bundled and pinned, nothing else.
 * [bootstrapAvailable] is the wider truth callers gate on.
 *
 * x86_64 carries the core shell only: the app, dashboard,
 * fleet pairing and the PTY library compiled for that CPU.
 * Its bootstrap asset name is reserved here so selection
 * code never guesses, and every payload flag stays false
 * until a real x86_64 build is staged. Callers must say
 * not shipped in plain words instead of crashing or
 * retrying forever.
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
    val prootLoaderName: String,
    /** cloudflared and proot staged for this CPU. */
    val nativeBinariesShipped: Boolean,
    /** Bootstrap pack published on the signed manifest road
     * for this CPU. The manifest URL being set is the other
     * half of the gate, see [bootstrapDownloadPublished]. */
    val bootstrapViaManifest: Boolean,
    /** Desk bundle asset for this CPU, or null when no desk
     * build ships for it. Presence in the APK is proved by
     * DeskSupervisor.create against the asset list, because
     * the armv7 bundle is staged by CI. */
    val deskBundleAsset: String?,
    /** Desk bundle sha256 pin for this CPU. The armv7 value
     * is the pending placeholder until CI fills the real
     * pin; the installer then verifies zip structure and
     * the novabase ELF machine instead of a pin. */
    val deskBundleSha256: String?
) {
    ARM64(
        abi = "arm64-v8a",
        bootstrapAsset = AgtConfig.BOOTSTRAP_ASSET,
        bootstrapSha256 = AgtConfig.BOOTSTRAP_SHA256,
        pkgArch = "arm64",
        elfMachine = 183,
        prootLoaderName = "proot-loader",
        nativeBinariesShipped = true,
        bootstrapViaManifest = false,
        deskBundleAsset = AgtConfig.DESK_BUNDLE_ASSET,
        deskBundleSha256 = AgtConfig.DESK_BUNDLE_SHA256
    ),
    ARMV7(
        abi = "armeabi-v7a",
        bootstrapAsset = "bootstrap-armv7.zip",
        bootstrapSha256 = null,
        pkgArch = "armhf",
        elfMachine = 40,
        prootLoaderName = "proot-loader32",
        nativeBinariesShipped = true,
        bootstrapViaManifest = true,
        deskBundleAsset = AgtConfig.DESK_BUNDLE_ARMV7_ASSET,
        deskBundleSha256 = AgtConfig.DESK_BUNDLE_ARMV7_SHA256
    ),
    X86_64(
        abi = "x86_64",
        bootstrapAsset = "bootstrap-x86_64.zip",
        bootstrapSha256 = null,
        pkgArch = "amd64",
        elfMachine = 62,
        prootLoaderName = "proot-loader",
        nativeBinariesShipped = false,
        bootstrapViaManifest = false,
        deskBundleAsset = null,
        deskBundleSha256 = null
    );

    /** True when the Linux bootstrap for this CPU is bundled
     * in the APK and pinned. Arm64 only. The armv7 pack is
     * downloaded, so this stays false there on purpose and
     * bundled road code keyed on the pin never fires. */
    val bootstrapShipped: Boolean get() = bootstrapSha256 != null

    /** True when this CPU bootstrap pack is published on
     * the signed manifest road and the road is switched on. */
    val bootstrapDownloadPublished: Boolean
        get() = bootstrapViaManifest &&
            AgtConfig.BOOTSTRAP_MANIFEST_URL.isNotBlank()

    /** True when a bootstrap road exists for this CPU,
     * bundled or signed download. */
    val bootstrapAvailable: Boolean
        get() = bootstrapShipped || bootstrapDownloadPublished

    /** True when this build carries the tunnel native
     * binaries for this CPU: arm64 and armv7. Presence and
     * ELF machine of the actual files are still proved by
     * NativeProvisioning before anything execs, so a build
     * that failed to stage them reports missing, not a
     * false shipped claim. */
    val nativePayloadShipped: Boolean get() = nativeBinariesShipped

    /**
     * The plain owner facing state when the payload for
     * this CPU is not in the build yet, one short sentence.
     * Null when it is shipped. The Linux bootstrap is
     * judged on the bundled pin alone here: callers that
     * know the signed download road gate on
     * [bootstrapAvailable] first and only ask this when no
     * road exists, so the sentence stays truthful.
     */
    fun notShippedMessage(what: String): String? = when {
        what == "Linux bootstrap" && bootstrapShipped -> null
        what != "Linux bootstrap" && nativePayloadShipped -> null
        else -> "$what for $abi is not shipped in this build yet."
    }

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
