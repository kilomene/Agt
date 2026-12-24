package com.novainc.agt.core

/**
 * Two builds, never mixed.
 *
 * redmi10c is the owner build: arm64 only, bundled pinned
 * bootstrap, full profile, continuity upgrade over the
 * installed app on the owner Redmi 10C with the same
 * package id and signer, so deployments, home, settings
 * and deliberate stops carry over.
 *
 * universal is the other phones build: arm64, armeabi-v7a
 * and x86_64 in one APK, detection first launch, RAM tier
 * profiles, per CPU bootstrap selection with the signed
 * download road for packs that are not bundled.
 *
 * Both builds share the package id com.novainc.agt on
 * purpose. A different id would let both run side by side
 * on the owner phone fighting over the same tunnel,
 * dashboard and desk ports, and would split the update and
 * fleet identity road. Same id plus this guard is safer:
 * the wrong build on the wrong phone warns in plain words
 * and names the right file, and installing the right build
 * over it keeps all app data because the signer matches.
 *
 * Pure logic. Callers pass BuildConfig.FLAVOR_NAME and the
 * detected device.
 */
object BuildGuard {

    const val FLAVOR_REDMI10C = "redmi10c"
    const val FLAVOR_UNIVERSAL = "universal"

    /** Owner Redmi 10C model words Android reports. The
     * model code is the owner unit; the marketing name
     * covers units that report it directly. */
    fun isRedmi10C(model: String): Boolean {
        val normalized = model.lowercase()
            .replace("-", " ")
            .replace("_", " ")
        return normalized.contains("220333qag") ||
            normalized.contains("redmi 10c") ||
            normalized.contains("redmi 10 c")
    }

    fun flavorTitle(flavorName: String): String = when (flavorName) {
        FLAVOR_REDMI10C -> "Redmi 10C owner build"
        FLAVOR_UNIVERSAL -> "Universal build"
        else -> "AGT build " + flavorName
    }

    fun artifactFileName(flavorName: String, versionName: String): String =
        when (flavorName) {
            FLAVOR_REDMI10C -> "AGT_Redmi10C_" + versionName + ".apk"
            FLAVOR_UNIVERSAL -> "AGT_Universal_" + versionName + ".apk"
            else -> "AGT_" + flavorName + "_" + versionName + ".apk"
        }

    /**
     * Plain warning when this build is on the wrong phone,
     * null when it is home. A warning never blocks the core
     * shell and never flips a deployment or a deliberate
     * stop. It names the right file so the owner installs
     * that over this one, keeping all data.
     */
    fun warning(
        flavorName: String,
        detected: DetectedDevice,
        versionName: String = ""
    ): String? {
        return when (flavorName) {
            FLAVOR_REDMI10C -> when {
                detected.arch != DeviceArch.ARM64 ->
                    "This is the Redmi 10C owner build and this " +
                        "phone CPU is " +
                        (detected.arch?.abi ?: "unknown") +
                        ". Install the Universal build on this " +
                        "phone instead" +
                        (if (versionName.isNotBlank()) {
                            ": " + artifactFileName(
                                FLAVOR_UNIVERSAL, versionName
                            )
                        } else {
                            ""
                        }) +
                        ". Your data stays."
                !isRedmi10C(detected.model) ->
                    "This is the Redmi 10C owner build and this " +
                        "phone reports as " +
                        detected.model.ifBlank { "an unknown model" } +
                        ". If this is not the owner Redmi 10C, " +
                        "install the Universal build instead. " +
                        "Your data stays either way."
                else -> null
            }
            FLAVOR_UNIVERSAL ->
                if (isRedmi10C(detected.model)) {
                    "This is the Universal build and this phone " +
                        "is the owner Redmi 10C. Install the " +
                        "Redmi 10C owner build over this one " +
                        "instead. Same app, same signer, your " +
                        "deployments, home, settings and " +
                        "deliberate stops stay exactly as they are."
                } else {
                    null
                }
            else -> null
        }
    }
}
