package com.novainc.agt.linux

import android.content.Context
import android.system.Os
import com.novainc.agt.core.AgentQuotas
import com.novainc.agt.core.AgtConfig
import com.novainc.agt.core.AgtStore
import com.novainc.agt.core.BootstrapDownloader
import com.novainc.agt.core.BootstrapManifest
import com.novainc.agt.core.DeviceArch
import com.novainc.agt.core.DeviceDetection
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * AGT's Linux layer, rebuilt on the Termux pattern (report
 * section 16): Linux is part of the app, not a guest installed
 * under a translation layer. The app ships a bootstrap zip of
 * native bionic binaries cross-compiled for this app's own prefix
 * (/data/data/com.novainc.agt/files/usr: bash, busybox and
 * libncurses today), extracts it into the app's files space as
 * part of the app itself on first start, and executes the
 * binaries natively: the shell is a native process on a real pty
 * (NativePty), deployments are native processes under the same
 * supervisor, and command jobs run the same bash directly.
 *
 * There is no proot in this path, no ptrace, no guest dynamic
 * loader and no rootfs: the failure mode that closed the previous
 * road (a glibc guest loader refused at startup under Android's
 * per-app syscall policy, sections 1-15) does not exist here,
 * because bionic binaries are what Android runs for every app.
 *
 * What "installed" and "ready" mean, kept separate as the shell
 * laws require: installed = the bootstrap for the current version
 * is extracted (a file fact). Ready = a native shell actually
 * answered its echo probe (diagnose()). Only the second is ever
 * reported as readiness.
 */
class NativeLinux(
    private val context: Context,
    private val store: AgtStore
) {
    val prefixDir: File = File(context.filesDir, "usr")
    val binDir: File = File(prefixDir, "bin")
    val libDir: File = File(prefixDir, "lib")
    // The add-on system's shared dirs (see addons/AddonStore):
    // outside the prefix, so add-ons survive a bootstrap
    // reinstall, and named here because environment() below is
    // what puts them on PATH and LD_LIBRARY_PATH for every
    // process the app spawns.
    val addonsBinDir: File = File(context.filesDir, "addons/bin")
    val addonsLibDir: File = File(context.filesDir, "addons/lib")
    // The provisioned runtimes' shared root (see
    // runtimes/RuntimeManager): also outside the prefix, for
    // the add-ons' reason (a bootstrap reinstall deletes the
    // prefix whole), and named here because environment() below
    // is what puts every installed runtime's bin and lib on the
    // paths for every process the app spawns.
    val runtimesDir: File = File(context.filesDir, "runtimes")
    val tmpDir: File = File(prefixDir, "tmp")
    val homeDir: File = File(context.filesDir, "home")
    private val stagingDir: File = File(context.filesDir, "usr-staging")
    private val markerFile: File = File(prefixDir, ".agt-bootstrap")

    val bashPath: String = File(binDir, "bash").absolutePath

    enum class BootstrapStage {
        NOT_STARTED, DOWNLOADING, VERIFYING, EXTRACTING,
        VERIFYING_READY, READY, FAILED, NOT_SHIPPED
    }

    data class BootstrapState(
        val stage: BootstrapStage,
        val percent: Int,
        val message: String,
        val missingPaths: List<String> = emptyList(),
        val bytesHeld: Long = 0L,
        val bytesTotal: Long = 0L
    )

    /** Create every directory a shell spawn names, before any
     * shell, desk setup or deployment process can ask for it.
     * The 1.7.41 Infinix loop was chdir home ENOENT plus exec
     * bash ENOENT while bootstrap was still installing: home
     * was only created after a successful install. */
    fun ensureBaseDirs() {
        // ensureDirectory, not mkdirs: a partial merge can
        // leave a dangling compat symlink where a parent
        // belongs, and mkdirs fails silently through it.
        val boundary = context.filesDir
        ensureDirectory(homeDir, boundary)
        ensureDirectory(File(homeDir, ".local/bin"), boundary)
        ensureDirectory(File(homeDir, "bin"), boundary)
        ensureDirectory(prefixDir, boundary)
        ensureDirectory(binDir, boundary)
        ensureDirectory(libDir, boundary)
        ensureDirectory(tmpDir, boundary)
        ensureDirectory(addonsBinDir, boundary)
        ensureDirectory(addonsLibDir, boundary)
        // The armv7 pack git shim names this template
        // directory, and the Alpine closure ships no
        // templates package, so the empty directory is
        // created here instead of republishing the pack
        // and making every phone download it again.
        ensureDirectory(
            File(prefixDir, "usr/share/git-core/templates"),
            boundary
        )
    }

    fun requiredBootstrapPaths(
        arch: DeviceArch? = deviceArch()
    ): List<String> = when (arch) {
        DeviceArch.ARMV7 -> listOf(
            "bin/bash", "bin/sh", "bin/pkg", "bin/agt-distro",
            "bin/apt-distro", "bin/proot-distro",
            "usr/bin/bash", "usr/bin/python3.12", "usr/bin/node",
            "lib/ld-musl-armhf.so.1", "lib/libagtaccessfix.so",
            "etc/profile",
            "etc/agt-shell/armv7-env.sh", "etc/tls/cert.pem", "tmp"
        )
        DeviceArch.ARM64 -> listOf(
            "bin/bash", "bin/busybox", "bin/pkg",
            "bin/agt-distro", "bin/apt-distro", "bin/proot-distro",
            "etc/profile", "etc/tls/cert.pem", "tmp"
        )
        else -> emptyList()
    }

    fun missingBootstrapPaths(
        root: File = prefixDir,
        arch: DeviceArch? = deviceArch()
    ): List<String> = requiredBootstrapPaths(arch).filter { rel ->
        val f = File(root, rel)
        !f.exists() || (rel == "tmp" && !f.isDirectory) ||
            ((rel.startsWith("bin/") || rel == "usr/bin/bash" ||
                rel == "lib/ld-musl-armhf.so.1" ||
                rel == "lib/libagtaccessfix.so") && !f.canExecute())
    }

    /** Exact shell spawn preflight. Empty means cwd, exec path,
     * real bash and musl loader all stand on disk. */
    /** Core engine overlay. The distro engine ships inside
     * the cached Linux pack, so an APK update alone would
     * leave the old engine on a fleet phone until a whole
     * new pack downloads. The APK therefore also carries the
     * engine as an asset and this sync replaces the prefix
     * copy whenever the asset version is newer, atomically,
     * before any shell starts. Same version or older asset
     * never touches the prefix copy, so a pkg installed
     * newer engine stands. */
    fun syncCoreEngineAsset() {
        try {
            // Repair cached heavy profile files to minimal
            // safe copies, but never force them at spawn.
            // The 1.7.46 rcfile profile road died signal 31
            // on Infinix before prompt while noninteractive
            // probe stayed green. Spawn is login bash only.
            // Distro names are real prefix bin links below.
            syncMinimalShellProfiles()
            ensureDistroCommandLinks()
            val asset = context.assets
                .open("agt-distro-engine.py").use { it.readBytes() }
            val target = File(prefixDir, "libexec/agt-distro/engine.py")
            if (!target.parentFile.isDirectory) return
            val assetVersion = engineVersionOf(
                String(asset, Charsets.UTF_8)
            ) ?: return
            val currentVersion = if (target.isFile) {
                engineVersionOf(target.readText())
            } else null
            if (currentVersion != null &&
                compareEngineVersions(assetVersion, currentVersion) <= 0
            ) return
            val tmp = File(target.parentFile, "engine.py.agt-new")
            tmp.writeBytes(asset)
            tmp.setExecutable(true, false)
            if (!tmp.renameTo(target)) {
                target.writeBytes(asset)
                target.setExecutable(true, false)
                tmp.delete()
            }
        } catch (e: Exception) {
            // Overlay is a repair road, never a shell blocker.
            // The pack engine still stands when this fails.
        }
    }

    /** Replace cached heavy shell profiles with minimal
     * safe asset copies. This is repair only: console spawn
     * does not name etc/profile as rcfile and does not force
     * home bashrc. Minimal files carry PATH, static prompt,
     * aliases and command guidance only. */
    private fun syncMinimalShellProfiles() {
        try {
            val profileDir = File(prefixDir, "etc/agt-shell")
            if (!profileDir.isDirectory) return
            val agtProfile = context.assets
                .open("agt-profile.sh").use { it.readBytes() }
            val agtTarget = File(profileDir, "agt-profile.sh")
            if (!agtTarget.isFile ||
                !agtTarget.readBytes().contentEquals(agtProfile)
            ) {
                agtTarget.writeBytes(agtProfile)
            }
            val etcProfile = context.assets
                .open("agt-etc-profile.sh").use { it.readBytes() }
            val etcTarget = File(prefixDir, "etc/profile")
            if (!etcTarget.isFile ||
                !etcTarget.readBytes().contentEquals(etcProfile)
            ) {
                etcTarget.parentFile?.mkdirs()
                etcTarget.writeBytes(etcProfile)
            }
        } catch (e: Exception) {
            // Profile repair never blocks login shell spawn.
        }
    }

    /** Distro command names as real links in prefix bin.
     * Profile aliases alone failed the owner: profile not
     * loaded meant apt-distro and proot-distro did not
     * exist as commands at all. Links resolve through PATH
     * in app console, web terminal and job shells alike,
     * profile loaded or not. Existing real files stand. */
    private fun ensureDistroCommandLinks() {
        ensureDistroCommandLinksIn(
            binDir,
            File(binDir, "python3").absolutePath
        )
    }

    fun shellPreflightMissing(workdir: File = homeDir): List<String> {
        ensureBaseDirs()
        syncCoreEngineAsset()
        if (!workdir.exists()) workdir.mkdirs()
        val missing = mutableListOf<String>()
        if (!workdir.isDirectory) missing += workdir.absolutePath
        missing += missingBootstrapPaths().map {
            File(prefixDir, it).absolutePath
        }
        return missing.distinct()
    }

    fun bootstrapState(
        installing: Boolean = false,
        percent: Int = 0,
        message: String = ""
    ): BootstrapState {
        ensureBaseDirs()
        syncCoreEngineAsset()
        bootstrapNotShippedMessage()?.let {
            return BootstrapState(
                BootstrapStage.NOT_SHIPPED, 0, it,
                missingBootstrapPaths()
            )
        }
        val missing = missingBootstrapPaths()
        if (isInstalled() && missing.isEmpty()) {
            return BootstrapState(
                BootstrapStage.READY, 100,
                "Linux bootstrap ready", emptyList()
            )
        }
        if (installing) {
            val stage = when {
                percent < 55 -> BootstrapStage.DOWNLOADING
                percent < 60 -> BootstrapStage.VERIFYING
                percent < 90 -> BootstrapStage.EXTRACTING
                else -> BootstrapStage.VERIFYING_READY
            }
            return BootstrapState(
                stage, percent.coerceIn(0, 99),
                message.ifEmpty { "Setting up Linux" }, missing
            )
        }
        if (message.startsWith("Install failed") ||
            message.startsWith("Linux repair failed")) {
            return BootstrapState(
                BootstrapStage.FAILED, percent.coerceIn(0, 99),
                message, missing
            )
        }
        return BootstrapState(
            BootstrapStage.NOT_STARTED, percent.coerceIn(0, 99),
            message.ifEmpty {
                if (missing.isEmpty()) "Linux setup has not finished"
                else "Linux setup incomplete, missing " +
                    missing.size + " files. Setup starts " +
                    "automatically on service start."
            },
            missing
        )
    }

    /** This phone CPU family, from its supported ABI list in
     * its own preference order. Null outside the installable
     * set. */
    fun deviceArch(): DeviceArch? = DeviceArch.select(
        android.os.Build.SUPPORTED_ABIS?.toList() ?: emptyList()
    )

    /** Plain state when no Linux bootstrap road exists for
     * this phone CPU yet, else null. Bundled in the APK
     * counts, and so does a configured signed download
     * manifest. The core shell, dashboard and fleet pairing
     * work without it. Callers show this and do not retry
     * on a timer, because waiting cannot produce a
     * bootstrap that is neither in the APK nor published
     * on the signed road. */
    fun bootstrapNotShippedMessage(): String? {
        val arch = deviceArch() ?: return "Linux layer cannot " +
            "run on this phone architecture. AGT installs on " +
            DeviceArch.INSTALLABLE_ABIS.joinToString(", ") + "."
        if (com.novainc.agt.BuildConfig.FLAVOR_NAME ==
            com.novainc.agt.core.BuildGuard.FLAVOR_REDMI10C &&
            arch != DeviceArch.ARM64
        ) {
            return "This is the Redmi 10C owner build and " +
                "this phone CPU is " + arch.abi + ". Install " +
                "the Universal build on this phone instead. " +
                "The core shell and fleet pairing work " +
                "meanwhile and your data stays."
        }
        if (arch.bootstrapShipped) return null
        // Signed download road, per CPU: only a CPU with a
        // pack on the manifest (armv7) reads available. A
        // CPU with no pack (x86_64) states not shipped even
        // though the manifest address is set.
        if (arch.bootstrapDownloadPublished) return null
        return arch.notShippedMessage("Linux bootstrap")
    }

    /** The detected phone facts and chosen profile, the
     * same values the first launch surface and Settings
     * show. */
    fun detectedDevice() = DeviceDetection.detect(
        context,
        overrideWord = store.loadSettings().deviceProfileOverride,
        downloadPublished =
            AgtConfig.BOOTSTRAP_MANIFEST_URL.isNotBlank(),
        forceFullProfile =
            com.novainc.agt.BuildConfig.FLAVOR_NAME ==
                com.novainc.agt.core.BuildGuard.FLAVOR_REDMI10C
    )

    /**
     * Download the bootstrap pack for this CPU from the
     * signed manifest road and return its verified bytes.
     * Every refusal is plain words. The manifest signature
     * verifies against the pkg signing key baked into the
     * build (AgtConfig.BOOTSTRAP_MANIFEST_PUBLIC_KEY, the
     * trusted.pub key, never the Phoenix job key), the
     * pack resumes from held bytes, and a
     * checksum mismatch deletes the pack inside the
     * downloader before this ever sees it.
     */
    private fun downloadBootstrapBytes(
        arch: DeviceArch,
        onProgress: (Int, String) -> Unit
    ): ByteArray {
        onProgress(2, "Reading the signed bootstrap list")
        // The signed manifest is cached beside the pack.
        // Signature verification in choose() still guards
        // every use, so a cached copy is exactly as safe
        // as a fresh fetch, and a repair after an APK
        // upgrade can reuse the downloaded pack offline
        // instead of paying the pack bytes again.
        val packDir = File(context.filesDir, "bootstrap-packs")
        val manifestCache = File(packDir, "manifest.json")
        val fetchedText = BootstrapDownloader.fetchManifestText(
            AgtConfig.BOOTSTRAP_MANIFEST_URL
        )
        val manifestText = fetchedText ?: try {
            if (manifestCache.isFile) {
                manifestCache.readText(Charsets.UTF_8)
            } else null
        } catch (e: Exception) { null }
        val manifest = manifestText?.let {
            BootstrapManifest.parse(it)
        } ?: throw IllegalStateException(
            "Bootstrap list could not be read. Check the " +
                "network, then retry. Nothing was installed."
        )
        if (fetchedText != null) {
            try {
                packDir.mkdirs()
                manifestCache.writeText(fetchedText, Charsets.UTF_8)
            } catch (e: Exception) { }
        }
        val choice = BootstrapManifest.choose(
            manifest,
            arch,
            AgtConfig.BOOTSTRAP_VERSION
        ) { canonical, signature ->
            com.novainc.agt.agent.DeviceIdentity.verify(
                com.novainc.agt.agent.DeviceIdentity
                    .publicKeyBytesFromBase64(
                        AgtConfig.BOOTSTRAP_MANIFEST_PUBLIC_KEY
                    ) ?: ByteArray(0),
                canonical,
                signature
            )
        }
        val entry = when (choice) {
            is BootstrapManifest.Choice.Ready -> choice.entry
            is BootstrapManifest.Choice.Refused ->
                throw IllegalStateException(choice.message)
        }
        val detected = detectedDevice()
        if (detected.freeStorageBytes <
            com.novainc.agt.core.DeviceProfile
                .requiredFreeBytes(entry.sizeBytes)
        ) {
            throw IllegalStateException(
                "Free storage is " + detected.freeStorageText() +
                    ". The Linux layer needs about " +
                    com.novainc.agt.core.DetectedDevice.formatBytes(
                        com.novainc.agt.core.DeviceProfile
                            .requiredFreeBytes(entry.sizeBytes)
                    ) + " free before it downloads. Free some " +
                    "space, then retry."
            )
        }
        val cachedPack = File(packDir, entry.abi + ".zip")
        if (cachedPack.isFile &&
            cachedPack.length() == entry.sizeBytes &&
            BootstrapDownloader.sha256Of(cachedPack) ==
                entry.sha256.lowercase()
        ) {
            onProgress(55, "Using the signed Linux pack " +
                "already downloaded on this phone. " +
                "No download again.")
        } else {
            onProgress(5, "Downloading Linux for " + arch.abi +
                " (0 of " + entry.sizeBytes + " bytes, 0%)")
        }
        val downloader = BootstrapDownloader(
            BootstrapDownloader.httpTransport()
        )
        val result = downloader.fetch(
            entry,
            packDir
        ) { held, total ->
            if (total > 0L) {
                val pct = (held * 100 / total).toInt()
                    .coerceIn(0, 100)
                onProgress(
                    5 + (held * 50 / total).toInt().coerceIn(0, 50),
                    "Downloading Linux for " + arch.abi +
                        " (" + held + " of " + total +
                        " bytes, " + pct + "%)"
                )
            }
        }
        return when (result) {
            is BootstrapDownloader.Result.Ready ->
                result.file.readBytes()
            is BootstrapDownloader.Result.Refused ->
                throw IllegalStateException(result.message)
            is BootstrapDownloader.Result.Offline ->
                throw IllegalStateException(result.message)
        }
    }

    /** The bootstrap for the current version is extracted and its
     * shell is present and executable. A file fact only; readiness
     * is diagnose()'s probe verdict, never this. */
    fun isInstalled(): Boolean {
        if (!markerFile.exists()) return false
        if (store.loadSettings().rootfsVersion != AgtConfig.BOOTSTRAP_VERSION) return false
        return missingBootstrapPaths().isEmpty()
    }

    /**
     * Extract the shipped bootstrap into the prefix, Termux-style:
     * into a staging directory first (zip entries relative to the
     * prefix, SYMLINKS.txt carrying the links a zip cannot store),
     * then swapped into place, so a half-extracted prefix is never
     * what the app runs. The version is recorded in the settings'
     * rootfsVersion field (kept name; it now names the installed
     * Linux bundle, bootstrap instead of rootfs).
     */
    fun install(
        onProgress: (Int, String) -> Unit,
        forceRepair: Boolean = false
    ): Result<Unit> {
        return try {
            ensureBaseDirs()
            if (forceRepair) {
                // Repair preserves node identity, family
                // pairing, settings, home and deployments.
                // Only bootstrap proof is withdrawn until the
                // signed pack verifies ready again.
                try { markerFile.delete() } catch (e: Exception) { }
                stagingDir.deleteRecursively()
            }
            // The packaged bootstrap is verified against its pin
            // before a single file lands: a corrupted or swapped
            // asset fails the install in the open instead of
            // extracting a Linux that half works.
            onProgress(2, "Verifying signed Linux pack")
            val arch = deviceArch()
                ?: return Result.failure(IllegalStateException(
                    bootstrapNotShippedMessage()
                        ?: "Linux layer cannot run on this phone CPU."
                ))
            val pin = arch.bootstrapSha256
            val assetBytes: ByteArray
            if (pin != null) {
                // Bundled road, unchanged: same asset, same
                // pin, verified before a file lands. This is
                // the arm64 main phone road.
                assetBytes = context.assets.open(arch.bootstrapAsset)
                    .use { it.readBytes() }
                val digest = java.security.MessageDigest
                    .getInstance("SHA-256")
                    .digest(assetBytes)
                    .joinToString("") { "%02x".format(it) }
                if (digest != pin) {
                    return Result.failure(IllegalStateException(
                        "bootstrap checksum mismatch: the packaged " +
                            "Linux does not match its pin"))
                }
            } else if (arch.bootstrapDownloadPublished) {
                // Signed download road for CPUs whose pack is
                // not bundled. Bytes arrive checksum verified
                // against the signed manifest inside the
                // downloader, or not at all.
                assetBytes = downloadBootstrapBytes(arch, onProgress)
            } else {
                return Result.failure(IllegalStateException(
                    bootstrapNotShippedMessage()
                        ?: "Linux bootstrap is not shipped for this phone yet."
                ))
            }
            onProgress(58, "Verifying Linux pack checksum")
            onProgress(60, "Extracting Linux pack")
            stagingDir.deleteRecursively()
            stagingDir.mkdirs()
            val symlinks = mutableListOf<Pair<String, String>>()
            var totalEntries = 0
            java.io.ByteArrayInputStream(assetBytes).use { raw ->
                ZipInputStream(raw).use { zip ->
                    while (zip.nextEntry != null) {
                        totalEntries++
                        zip.closeEntry()
                    }
                }
            }
            var doneEntries = 0
            java.io.ByteArrayInputStream(assetBytes).use { raw ->
                ZipInputStream(raw).use { zip ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (entry.name == "SYMLINKS.txt") {
                            val text = zip.readBytes().toString(Charsets.UTF_8)
                            symlinks += parseSymlinks(text)
                        } else if (entry.isDirectory) {
                            File(stagingDir, entry.name).mkdirs()
                        } else {
                            val target = File(stagingDir, entry.name)
                            check(target.canonicalPath.startsWith(stagingDir.canonicalPath)) {
                                "bootstrap entry escapes the prefix: ${entry.name}"
                            }
                            target.parentFile?.mkdirs()
                            target.outputStream().use { out ->
                                while (true) {
                                    val n = zip.read(buffer)
                                    if (n < 0) break
                                    out.write(buffer, 0, n)
                                }
                            }
                        }
                        zip.closeEntry()
                        doneEntries++
                        if (totalEntries > 0 &&
                            (doneEntries % 100 == 0 ||
                                doneEntries == totalEntries)) {
                            onProgress(
                                60 + (doneEntries * 25 / totalEntries)
                                    .coerceIn(0, 25),
                                "Extracting Linux pack (" +
                                    doneEntries + " of " +
                                    totalEntries + " entries)"
                            )
                        }
                    }
                }
            }
            onProgress(86, "Linking Linux tool names")
            val linkFailures = mutableListOf<String>()
            for ((linkTarget, linkPath) in symlinks) {
                val link = File(stagingDir, linkPath)
                link.parentFile?.mkdirs()
                try {
                    if (link.exists() ||
                        java.nio.file.Files.isSymbolicLink(link.toPath())) {
                        link.delete()
                    }
                    Os.symlink(linkTarget, link.absolutePath)
                } catch (e: Exception) {
                    linkFailures += linkPath + " -> " + linkTarget +
                        " (" + (e.message ?: e.javaClass.simpleName) + ")"
                }
            }
            if (linkFailures.isNotEmpty()) {
                throw IllegalStateException(
                    "Linux pack link extraction failed: " +
                        linkFailures.take(8).joinToString(", ")
                )
            }
            // Executables and libraries get their exec bit here,
            // not from zip metadata: bin/ and lib/ are runnable by
            // construction of the bootstrap itself.
            bootstrapTreeEntries(stagingDir).forEach { f ->
                if (f.isFile &&
                    !java.nio.file.Files.isSymbolicLink(f.toPath())) {
                    val rel = f.relativeTo(stagingDir).path
                    if (isExecutableBootstrapPath(rel)) {
                        try { Os.chmod(f.absolutePath, 493) } catch (e: Exception) { }
                    }
                }
            }
            ensureBaseDirs()
            File(stagingDir, "tmp").mkdirs()
            val stagingMissing = missingBootstrapPaths(stagingDir, arch)
            if (stagingMissing.isNotEmpty()) {
                throw IllegalStateException(
                    "Linux pack extracted incomplete, missing " +
                        stagingMissing.joinToString(", ") +
                        ". Nothing was marked ready."
                )
            }
            File(stagingDir, ".agt-bootstrap")
                .writeText(AgtConfig.BOOTSTRAP_VERSION + "\n")
            onProgress(92, "Moving Linux into place")
            mergeBootstrapIntoPrefix(stagingDir, prefixDir)
            stagingDir.deleteRecursively()
            ensureBaseDirs()
            val liveMissing = missingBootstrapPaths(prefixDir, arch)
            if (liveMissing.isNotEmpty()) {
                try { markerFile.delete() } catch (e: Exception) { }
                throw IllegalStateException(
                    "Linux install incomplete, missing " +
                        liveMissing.joinToString(", ") +
                        ". Tap Repair Linux to reextract the signed pack."
                )
            }
            onProgress(98, "Verifying Linux shell paths")
            store.updateSettings { s -> s.copy(rootfsVersion = AgtConfig.BOOTSTRAP_VERSION) }
            onProgress(100, "Linux bootstrap ready")
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun mergeBootstrapIntoPrefix(staging: File, prefix: File) =
        Companion.mergeBootstrapIntoPrefix(staging, prefix)

    /** The environment every native Linux process runs with: the
     * Termux shape (HOME, PREFIX, PATH with the prefix first,
     * TMPDIR inside the prefix, LD_LIBRARY_PATH at the prefix's
     * lib so bash finds its libncurses), plus caller extras. */
    fun environment(extra: Map<String, String> = emptyMap()): Map<String, String> =
        buildEnvironment(null, extra)

    /**
     * The environment for one owning agent (remediation P0.2): when
     * [ownerAgentId] names an admitted agent (non-empty and not the
     * main agent), HOME and TMPDIR point at that agent's own
     * workspace, so its processes write into its own namespace. The
     * main agent and the phone owner (null or empty) keep the
     * shared home and tmp exactly as before.
     */
    fun environment(ownerAgentId: String?): Map<String, String> =
        buildEnvironment(ownerAgentId, emptyMap())

    /** True when an owner id gets a per-agent workspace
     * environment: a non-empty agent id other than the main agent. */
    fun usesAgentWorkspace(ownerAgentId: String?): Boolean =
        !ownerAgentId.isNullOrEmpty() &&
            ownerAgentId != com.novainc.agt.agent.AgentTrust.MAIN_AGENT_ID

    /**
     * The bin (or lib) directories of the provisioned runtimes:
     * files/runtimes/<name>/bin for every runtime directory
     * present, in name order, so the paths are deterministic.
     * Only catalog names join (runtimes/RuntimeCatalog): the
     * staging scratch under the same root is never a runtime,
     * and no directory a hand placed there under a random name
     * gets path standing either. A runtime whose tree lacks
     * the subdirectory simply contributes nothing.
     */
    private fun runtimePathDirs(kind: String): List<String> {
        val dirs = runtimesDir.listFiles()
            ?.filter {
                it.isDirectory &&
                    com.novainc.agt.runtimes.RuntimeCatalog.isKnown(it.name)
            }
            ?.sortedBy { it.name } ?: return emptyList()
        return dirs.mapNotNull { rt ->
            val sub = File(rt, kind)
            if (sub.isDirectory) sub.absolutePath else null
        }
    }

    private fun buildEnvironment(
        ownerAgentId: String?,
        extra: Map<String, String>
    ): Map<String, String> {
        val runtimeBins = runtimePathDirs("bin")
        val runtimeLibs = runtimePathDirs("lib")
        val env = linkedMapOf(
            "HOME" to homeDir.absolutePath,
            "PREFIX" to prefixDir.absolutePath,
            // Packages is internal core: prefix bin first, so
            // pkg, apt, dpkg, pip, python, node and agt-distro
            // resolve from the app prefix in app console, web
            // terminal and command jobs alike. Home local and
            // home bin follow for user scripts, then provisioned
            // runtimes, then add-on tools, then system paths.
            // Add-ons remain available, never core dependency.
            "PATH" to (listOf(
                binDir.absolutePath,
                File(homeDir, ".local/bin").absolutePath,
                File(homeDir, "bin").absolutePath
            ) + runtimeBins + listOf(
                addonsBinDir.absolutePath, "/system/bin", "/system/xbin"
            )).joinToString(":"),
            "TMPDIR" to tmpDir.absolutePath,
            "TERM" to "xterm-256color",
            "LANG" to "C.UTF-8",
            "SHELL" to bashPath,
            // The prefix lib keeps first place on the library
            // path (core tools and the shell's libncurses must
            // never be shadowed); runtime libraries follow,
            // add-on libraries last.
            "LD_LIBRARY_PATH" to (listOf(libDir.absolutePath) +
                runtimeLibs + listOf(addonsLibDir.absolutePath)).joinToString(":"),
            // TLS trust for every tool in the prefix points at the
            // CA bundle shipped in the bootstrap (etc/tls/cert.pem):
            // OpenSSL (Python ssl) reads SSL_CERT_FILE, libcurl
            // readers read CURL_CA_BUNDLE, git reads GIT_SSL_CAINFO.
            // Android's system CA store cannot be used for this:
            // its old-style subject hashes do not match OpenSSL 3
            // lookup, so verified HTTPS failed on v1.6.16.
            "SSL_CERT_FILE" to "${prefixDir.absolutePath}/etc/tls/cert.pem",
            "CURL_CA_BUNDLE" to "${prefixDir.absolutePath}/etc/tls/cert.pem",
            "GIT_SSL_CAINFO" to "${prefixDir.absolutePath}/etc/tls/cert.pem",
            // Where Android extracted this APK native
            // libraries for this phone CPU. pkg proot shim
            // and agt-distro loader discovery read it to
            // find libproot.so and libprootloader32.so
            // exactly, instead of guessing a lib path that
            // differs per install.
            "AGT_NATIVE_LIB_DIR" to
                context.applicationInfo.nativeLibraryDir
        )
        if (usesAgentWorkspace(ownerAgentId)) {
            val workspace = com.novainc.agt.core.AgentWorkspace(
                File(context.filesDir, "agt")
            ).dirsFor(ownerAgentId!!)
            env["HOME"] = workspace.home.absolutePath
            env["TMPDIR"] = workspace.tmp.absolutePath
        }
        // Device profile caps for child processes. Lite and
        // small phones cap the Node heap so one deployment
        // cannot eat the phone, and every child can read
        // the profile name and catalog cache budget. Full
        // profile injects no heap cap, exactly the old
        // environment. Caller extras below still win.
        try {
            val detected = detectedDevice()
            env["AGT_PROFILE"] = detected.tier.name.lowercase()
            env["AGT_CATALOG_CACHE_MB"] =
                detected.caps.catalogCacheMb.toString()
            if (detected.caps.childHeapCapMb > 0) {
                env["NODE_OPTIONS"] = "--max-old-space-size=" +
                    detected.caps.childHeapCapMb
            }
        } catch (e: Exception) {
        }
        env.putAll(extra)
        return env
    }

    /** Map a workdir string from the proot era (a guest path) to
     * the native directory it means now: the guest's /root was the
     * working home, so it maps to the app's home directory; a real
     * existing directory passes through as itself. */
    fun resolveWorkdir(workdir: String): File {
        if (workdir.isEmpty() || workdir == "/root") return homeDir
        val f = File(workdir)
        return if (f.isDirectory) f else homeDir
    }

    /** The environment for a process whose working directory is
     * [dir]: the shared environment plus PWD naming that directory.
     * Android denies this app getcwd() path reconstruction (the
     * parents above the app's own directory are not readable by
     * the app uid), so a shell spawned without PWD prints
     * "shell-init: error retrieving current directory: getcwd:
     * cannot access parent directories: Permission denied" at
     * startup and its pwd builtin fails, even though its working
     * directory is exactly right (proven on the phone 2026-11-16:
     * /proc/self/cwd named the right directory while pwd printed
     * nothing). With PWD present and matching the working
     * directory, bash validates it by stat, which works, and never
     * calls getcwd: same shell, PWD set, pwd answers and the error
     * is gone. A caller-supplied PWD wins. */
    private fun environmentFor(
        dir: File, extra: Map<String, String>, ownerAgentId: String? = null
    ): Map<String, String> {
        val merged = if (ownerAgentId == null) {
            environment(extra)
        } else {
            buildEnvironment(ownerAgentId, extra)
        }
        return if (merged.containsKey("PWD")) merged else merged + ("PWD" to dir.absolutePath)
    }

    data class RunResult(val exitCode: Int, val stdout: String, val stderr: String)

    /** Run one command through the native bash and wait for it,
     * with a timeout. The command job path: same capture contract
     * the guest one-shot had (streams separate, timeout kills). */
    fun runOneShot(
        command: String,
        workdir: String = "",
        env: Map<String, String> = emptyMap(),
        timeoutSec: Long = 120
    ): RunResult {
        bootstrapNotShippedMessage()?.let { message ->
            // A command job on a phone whose CPU bootstrap
            // is not shipped yet gets the plain state as its
            // result, never a missing bash crash.
            return RunResult(126, "", message + "\n")
        }
        val dir = resolveWorkdir(workdir)
        val missing = shellPreflightMissing(dir)
        if (missing.isNotEmpty()) {
            return RunResult(126, "",
                "Linux shell not ready, missing " +
                    missing.joinToString(", ") +
                    ". Setup or Repair Linux must finish first.\n")
        }
        val pb = ProcessBuilder(bashPath, "-c", command)
        pb.directory(dir)
        val pbEnv = pb.environment()
        pbEnv.clear()
        pbEnv.putAll(environmentFor(dir, env))
        pb.redirectErrorStream(false)
        val proc = pb.start()
        // Both streams ride the bounded guarded pump. A
        // stream that closes under the reader, an interrupted
        // read, a line without end and a child printing
        // without pause are all contained: capped capture,
        // synchronized snapshots, and no throw can escape
        // either reader thread into the app.
        val out = BoundedPump.BoundedTextBuffer()
        val err = BoundedPump.BoundedTextBuffer()
        val tOut = BoundedPump.guardedThread("agt-oneshot-out") {
            BoundedPump.pumpLines(proc.inputStream) { out.appendLine(it) }
        }
        val tErr = BoundedPump.guardedThread("agt-oneshot-err") {
            BoundedPump.pumpLines(proc.errorStream) { err.appendLine(it) }
        }
        val finished = try {
            proc.waitFor(timeoutSec, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            // Timeout ends the whole tree and proves it:
            // destroy, wait, forcible destroy, verify gone,
            // with descendants below the shell signalled
            // through the platform kill call.
            ProcessGuard.destroyWithProof(proc) { pid ->
                try {
                    android.system.Os.kill(pid.toInt(), 9)
                } catch (e: Exception) {
                }
            }
            joinQuietly(tOut, 2_000L)
            joinQuietly(tErr, 2_000L)
            return RunResult(
                -1, out.snapshot(),
                "timed out after ${timeoutSec}s\n" + err.snapshot()
            )
        }
        joinQuietly(tOut, 2_000L)
        joinQuietly(tErr, 2_000L)
        return RunResult(proc.exitValue(), out.snapshot(), err.snapshot())
    }

    private fun joinQuietly(thread: Thread, waitMs: Long) {
        try {
            thread.join(waitMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
        }
    }

    /** Start a long-running native process for a deployment,
     * logging to a file. The deployment's own directory is its
     * working directory and its HOME unless its env says
     * otherwise: what the bind mount used to fake inside the
     * guest is simply true here.
     *
     * When [redact] is given, the process output does NOT go
     * straight to the log file: it is piped through a copier
     * thread that passes every line through the redactor before
     * appending it, so a secret value the process prints (its
     * own env dump, a config echo) never lands in the saved log
     * (per agent Vault rule 5). Every child now rides the
     * same copier, redactor or not: the old direct file
     * redirect bypassed log rotation entirely, so a child
     * printing without pause could fill the phone through
     * its log. The copier is the bounded guarded pump into
     * a rotating sink, so the cap holds on every road and a
     * stream close under the reader ends the log quietly. */
    fun startBackground(
        command: String,
        workdir: File,
        env: Map<String, String>,
        logFile: File,
        redact: ((String) -> String)? = null,
        ownerAgentId: String? = null
    ): Process {
        bootstrapNotShippedMessage()?.let { message ->
            throw IllegalStateException(message)
        }
        val missing = shellPreflightMissing(workdir)
        if (missing.isNotEmpty()) {
            throw IllegalStateException(
                "Linux shell not ready, missing " +
                    missing.joinToString(", ") +
                    ". Setup or Repair Linux must finish first."
            )
        }
        val pb = ProcessBuilder(bashPath, "-c", command)
        pb.directory(workdir)
        val pbEnv = pb.environment()
        pbEnv.clear()
        val merged = environmentFor(workdir, env, ownerAgentId)
        pbEnv.putAll(merged)
        // The workdir-as-HOME default yields to the owner workspace
        // environment: an agent-owned process keeps its workspace
        // HOME instead of the deployment directory.
        if (!env.containsKey("HOME") && !usesAgentWorkspace(ownerAgentId)) {
            pbEnv["HOME"] = workdir.absolutePath
        }
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.PIPE)
        val proc = pb.start()
        val sink = RotatingLogSink(logFile, AgentQuotas.maxLogBytes)
        BoundedPump.guardedThread("agt-log-copier") {
            try {
                BoundedPump.pumpLines(proc.inputStream) { line ->
                    sink.writeLine(redact?.invoke(line) ?: line)
                }
            } finally {
                sink.close()
            }
        }
        return proc
    }

    /** A persistent interactive shell for the console: native
     * bash on a real pty, wrapped in the keeper session the
     * console has always used. Startup is the exact 1.7.45
     * road that worked on the Infinix: login bash, no rcfile,
     * no forced AGT profile, no forced home bashrc. The
     * 1.7.46 rcfile profile road died signal 31 before the
     * prompt on armv7 while the noninteractive probe stayed
     * green, so profile help is banned from spawn. Distro
     * names resolve as real prefix bin links, PATH comes
     * from environmentFor, and each shim carries its own
     * loader, accessfix preload and tool environment.
     * Sessions are raised per working directory. Web
     * terminal rides this same road. */
    fun startShell(workdir: File = homeDir): ShellSession {
        return ShellSession { startShellProcess(workdir) }
    }

    private fun startShellProcess(workdir: File): ShellProcess {
        val missing = shellPreflightMissing(workdir)
        if (missing.isNotEmpty()) {
            throw IllegalStateException(
                "Linux shell not ready, missing " +
                    missing.joinToString(", ") +
                    ". Setup or Repair Linux must finish first."
            )
        }
        return NativePty.create(
            cmd = bashPath,
            argv = shellArgv(bashPath),
            env = environmentFor(workdir, emptyMap()),
            cwd = workdir.absolutePath
        )
    }

    data class Diagnosis(
        val consoleOk: Boolean,
        val report: String,
        val detailLine: String
    )

    /**
     * The native self-test, successor to the guest ladder: prove
     * the shell by making it answer. The report (telemetry's
     * linuxLadder field, same key) carries the bootstrap version,
     * content hashes of the binaries the shell's start depends on
     * (the old H line's job, kept), and the probe's own words.
     * There are no start shapes to search: the process either
     * starts natively or the failure is printed by the runtime
     * itself, in the open.
     */
    fun diagnose(): Diagnosis {
        val lines = mutableListOf<String>()
        lines += "N native bootstrap=${AgtConfig.BOOTSTRAP_VERSION} installed=${isInstalled()}"
        lines += "N hashes " + listOf("bin/bash", "bin/busybox", "lib/libncurses.so.6.4")
            .joinToString(" ") { rel ->
                val f = File(prefixDir, rel)
                if (f.exists()) "${rel.substringAfterLast('/')}=${sha256Prefix(f)}" else "${rel.substringAfterLast('/')}=missing"
            }
        if (!isInstalled()) {
            lines += "N probe skipped: bootstrap not installed"
            return Diagnosis(false, lines.joinToString("\n"), "native Linux not installed yet")
        }
        // The probe proves four things, not one: the shell answers,
        // it knows where it stands (pwd prints the home directory,
        // which only works when the spawn carried PWD, see
        // environmentFor), its startup is clean (no getcwd
        // error on stderr), and an external command survives
        // PATH lookup and runs. That last leg is the armv7
        // lesson: pwd and echo are builtins, so the old probe
        // passed on the Infinix while the first owner ls killed
        // musl bash in faccessat AT_EACCESS PATH lookup, where
        // musl probes faccessat2 and Android app seccomp
        // answers SIGSYS. ls through the shim proves the
        // libagtaccessfix preload road end to end. A shell that
        // answers builtins but dies on ls is not ready.
        // Interactive leg is mandatory after 1.7.47: probe
        // bash minus c stayed green while console login
        // startup died signal 31. Nested login interactive
        // bash must answer, run external ls, and resolve
        // distro links before Linux is called ready.
        val probe = try {
            runOneShot(
                "pwd; echo AGT_LINUX_OK; " +
                    "ls >/dev/null && echo AGT_EXTERNAL_OK; " +
                    "for c in pkg agt-distro apt-distro proot-distro; do " +
                    "command -v \$c || echo MISSING_\$c; done; " +
                    "echo PATH=\$PATH; " +
                    "\"\$PREFIX/bin/bash\" -l -i -c " +
                    "'echo AGT_INTERACTIVE_OK; " +
                    "ls >/dev/null && echo AGT_INTERACTIVE_EXTERNAL_OK; " +
                    "command -v agt-distro apt-distro proot-distro' " +
                    "</dev/null 2>/dev/null; " +
                    "echo AGT_INTERACTIVE_EXIT=\$?",
                timeoutSec = 20
            )
        } catch (e: Exception) {
            lines += "N probe threw: ${e.message}"
            return Diagnosis(false, lines.joinToString("\n"),
                "native shell probe failed to start: ${e.message}".take(160))
        }
        val externalOk = probe.stdout.contains("AGT_EXTERNAL_OK")
        val commandsOk = listOf(
            "bin/pkg", "bin/agt-distro",
            "bin/apt-distro", "bin/proot-distro"
        ).all { probe.stdout.contains(it) } &&
            !probe.stdout.contains("MISSING_")
        val pathFirst = probe.stdout.lineSequence()
            .firstOrNull { it.startsWith("PATH=") }
            ?.removePrefix("PATH=")
            ?.startsWith(binDir.absolutePath + ":") == true
        val interactiveOk =
            probe.stdout.contains("AGT_INTERACTIVE_OK") &&
                probe.stdout.contains("AGT_INTERACTIVE_EXTERNAL_OK") &&
                probe.stdout.contains("AGT_INTERACTIVE_EXIT=0")
        val ok = probe.exitCode == 0 && probe.stdout.contains("AGT_LINUX_OK") &&
            externalOk && commandsOk && pathFirst && interactiveOk &&
            probe.stdout.contains("files/home") && !probe.stderr.contains("getcwd")
        val heard = (probe.stdout + probe.stderr).replace(Regex("\\s+"), " ").trim().take(110)
        lines += "N probe exit=${probe.exitCode} pwdOk=${probe.stdout.contains("files/home")} " +
            "externalOk=$externalOk commandsOk=$commandsOk " +
            "interactiveOk=$interactiveOk " +
            "pathFirst=$pathFirst " +
            "stderrClean=${!probe.stderr.contains("getcwd")} out='$heard'"
        val detail = if (ok) {
            "native shell answered, interactive login answered, " +
                "external ls ran, pkg and distro commands resolve, " +
                "prefix bin first on PATH"
        } else {
            "native shell probe exit=${probe.exitCode} out='$heard'".take(160)
        }
        return Diagnosis(ok, lines.joinToString("\n"), detail)
    }

    private fun sha256Prefix(f: File): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }.take(12)
        } catch (e: Exception) {
            "unreadable"
        }
    }

    companion object {
        /** Exact interactive console argv. Regression pin:
         * login bash only, never rcfile profile startup. */
        internal fun shellArgv(bashPath: String): List<String> =
            listOf(bashPath, "-l")

        /** Repair distro command links inside one bin dir.
         * Companion seam so fleet upgrade road is unit
         * tested with a temp dir: empty bin, idempotent
         * second run, broken link healed, real file kept. */
        internal fun ensureDistroCommandLinksIn(
            binDir: File,
            pythonPath: String
        ) {
            try {
                if (!binDir.isDirectory) return
                val wrapper = File(binDir, "agt-distro")
                if (!wrapper.exists()) {
                    wrapper.writeText(
                        "#!" + pythonPath +
                            "\nimport os, sys\n" +
                            "_engine = os.path.join(os.path.dirname(" +
                            "os.path.dirname(os.path.abspath(__file__))), " +
                            "\"libexec\", \"agt-distro/engine.py\")\n" +
                            "os.execv(sys.executable, " +
                            "[sys.executable, _engine] + sys.argv[1:])\n"
                    )
                    wrapper.setExecutable(true, false)
                } else if (!wrapper.canExecute()) {
                    wrapper.setExecutable(true, false)
                }
                for (alias in listOf(
                    "apt-distro", "proot-distro",
                    "aptdistro", "agtdistro"
                )) {
                    val link = File(binDir, alias)
                    val broken = try {
                        java.nio.file.Files.isSymbolicLink(
                            link.toPath()
                        ) && !link.exists()
                    } catch (e: Exception) { false }
                    if (broken) link.delete()
                    if (!link.exists()) {
                        try {
                            java.nio.file.Files.createSymbolicLink(
                                link.toPath(),
                                java.nio.file.Paths.get("agt-distro")
                            )
                        } catch (e: Exception) {
                            wrapper.copyTo(link, overwrite = false)
                            link.setExecutable(true, false)
                        }
                    } else if (!link.canExecute()) {
                        link.setExecutable(true, false)
                    }
                }
            } catch (e: Exception) {
                // Command link repair never blocks shell.
            }
        }

        internal fun engineVersionOf(text: String): List<Int>? {
            val match = Regex(
                """(?m)^VERSION\s*=\s*"(\d+)\.(\d+)\.(\d+)""""
            ).find(text) ?: return null
            return match.groupValues.drop(1).map { it.toInt() }
        }

        internal fun compareEngineVersions(
            a: List<Int>, b: List<Int>
        ): Int {
            for (i in 0 until maxOf(a.size, b.size)) {
                val diff = (a.getOrNull(i) ?: 0) -
                    (b.getOrNull(i) ?: 0)
                if (diff != 0) return diff
            }
            return 0
        }

        internal fun isExecutableBootstrapPath(rel: String): Boolean =
            rel.startsWith("bin/") || rel.startsWith("lib/") ||
                rel.startsWith("libexec/") ||
                rel.startsWith("usr/bin/") ||
                rel.startsWith("usr/sbin/") ||
                rel.startsWith("usr/libexec/") ||
                rel.startsWith("usr/lib/apt/methods/")

        internal fun requiredPathsForAbi(abi: String): List<String> =
            when (abi) {
                "armeabi-v7a" -> listOf(
                    "bin/bash", "bin/sh", "bin/pkg", "bin/agt-distro",
                    "bin/apt-distro", "bin/proot-distro",
                    "usr/bin/bash", "usr/bin/python3.12", "usr/bin/node",
                    "lib/ld-musl-armhf.so.1", "lib/libagtaccessfix.so",
                    "etc/profile",
                    "etc/agt-shell/armv7-env.sh", "etc/tls/cert.pem", "tmp"
                )
                "arm64-v8a" -> listOf(
                    "bin/bash", "bin/busybox", "bin/pkg",
                    "bin/agt-distro", "bin/apt-distro",
                    "bin/proot-distro", "etc/profile",
                    "etc/tls/cert.pem", "tmp"
                )
                else -> emptyList()
            }
        /**
         * Every staging entry in deterministic order,
         * descending real directories only. A symlink to
         * a directory is one entry, never a doorway:
         * following it walks the target tree again under
         * the link path and writes through a link whose
         * target may not have merged yet.
         */
        internal fun bootstrapTreeEntries(root: File): List<File> {
            val out = mutableListOf<File>()
            fun visit(dir: File) {
                val children = dir.listFiles()
                    ?.sortedBy { it.name } ?: return
                for (child in children) {
                    out += child
                    val isLink = try {
                        java.nio.file.Files
                            .isSymbolicLink(child.toPath())
                    } catch (e: Exception) { false }
                    if (child.isDirectory && !isLink) visit(child)
                }
            }
            visit(root)
            return out
        }

        /**
         * Create [dir] and every ancestor down to
         * [boundary], healing the shapes a partial merge
         * leaves behind. An ancestor that is a symlink to
         * a directory inside the boundary gets its target
         * created, so writing through the link lands in
         * the real tree. A dangling link whose target
         * cannot be created, and a regular file standing
         * where a directory belongs, are replaced by the
         * directory: both are broken partial state, and
         * mkdirs alone silently fails on either, which
         * is how the next file write died with ENOENT.
         */
        internal fun ensureDirectory(
            dir: File,
            boundary: File,
            depth: Int = 0
        ) {
            val chain = mutableListOf<File>()
            var cursor: File? = dir
            val stop = boundary.absolutePath
            while (cursor != null &&
                cursor.absolutePath != stop &&
                cursor.absolutePath.startsWith(stop)
            ) {
                chain += cursor
                cursor = cursor.parentFile
            }
            if (cursor != null) chain += cursor
            for (part in chain.asReversed()) {
                val isLink = try {
                    java.nio.file.Files
                        .isSymbolicLink(part.toPath())
                } catch (e: Exception) { false }
                if (part.isDirectory) continue
                if (isLink) {
                    // Symlink ancestor: create its target
                    // when the target sits inside the
                    // boundary, then the link resolves and
                    // writes through it land correctly.
                    val target = try {
                        val raw = java.nio.file.Files
                            .readSymbolicLink(part.toPath())
                        val resolved = if (raw.isAbsolute) raw
                            else part.parentFile.toPath()
                                .resolve(raw)
                        resolved.normalize().toFile()
                    } catch (e: Exception) { null }
                    if (target != null && depth < 8 &&
                        target.absolutePath.startsWith(stop) &&
                        target.absolutePath != part.absolutePath
                    ) {
                        ensureDirectory(target, boundary, depth + 1)
                    }
                    if (part.isDirectory) continue
                    part.delete()
                } else if (part.exists()) {
                    part.delete()
                }
                part.mkdir()
                check(part.isDirectory) {
                    "Linux setup could not create directory " +
                        part.absolutePath
                }
            }
        }

        /**
         * Merge a verified bootstrap staging tree into the live
         * prefix without deleting or downgrading installed
         * packages. Fresh install and upgrade take the same
         * road: bootstrap files replace their own unowned paths
         * atomically per file, and every other prefix file
         * (catalog packages, dpkg status, pkg receipts, apt
         * state, user tools) stays exactly where it was.
         *
         * A path the dpkg database owns is never touched, not
         * even when the staging entry is a BusyBox applet
         * symlink and not even when the owned file is missing:
         * the catalog packages that replace BusyBox applets
         * (GNU tar, gzip, grep, sed, coreutils and friends,
         * each declaring Replaces: busybox) must survive every
         * APK upgrade with their real binaries standing, and a
         * missing owned file is pkg's to heal by reinstall,
         * never the bootstrap's to impersonate with an applet
         * link while dpkg still records the GNU package as
         * installed. On a fresh prefix there is no dpkg
         * database, nothing is owned, and every applet link
         * lands as before.
         *
         * The link and chmod seams exist so the merge is unit
         * testable off device; production rides Os.symlink and
         * Os.chmod exactly as before.
         */
        internal fun mergeBootstrapIntoPrefix(
            staging: File,
            prefix: File,
            createLink: (target: String, link: File) -> Unit =
                { target, link -> Os.symlink(target, link.absolutePath) },
            makeExecutable: (File) -> Unit = { file ->
                try { Os.chmod(file.absolutePath, 493) } catch (e: Exception) { }
            }
        ) {
            ensureDirectory(prefix, prefix.parentFile ?: prefix)
            // Ownership is read before a single staging file
            // lands, from the live prefix's own dpkg database.
            val owned = dpkgOwnedPaths(prefix)
            // Never descend a symlinked directory. The armv7
            // pack carries compat links lib/apt,
            // lib/python3.12 and lib/node_modules pointing
            // into usr/lib. walkTopDown follows them, so
            // 2896 usr entries were walked a second time
            // under lib paths, and the first one tried to
            // create lib/apt/.agt-real through a dangling
            // symlink before usr/lib/apt had merged:
            // ENOENT at 92 percent on the Infinix, every
            // retry identical. The link itself merges as
            // one entry; its target tree merges once,
            // under its real usr path.
            bootstrapTreeEntries(staging).forEach { src ->
                val rel = src.relativeTo(staging).path
                if (rel.isEmpty()) return@forEach
                val dest = File(prefix, rel)
                val isLink = try {
                    java.nio.file.Files.isSymbolicLink(src.toPath())
                } catch (e: Exception) { false }
                if (src.isDirectory && !isLink) {
                    ensureDirectory(dest, prefix)
                } else {
                    // The catalog owns this path. The bootstrap
                    // entry, applet symlink or real file alike,
                    // does not land on it.
                    if (rel in owned) return@forEach
                    dest.parentFile?.let {
                        ensureDirectory(it, prefix)
                    }
                    if (dest.isDirectory &&
                        !java.nio.file.Files.isSymbolicLink(dest.toPath())) {
                        dest.deleteRecursively()
                    }
                    val tmp = File(dest.parentFile, dest.name + ".agt-new")
                    if (tmp.exists() ||
                        java.nio.file.Files.isSymbolicLink(tmp.toPath())) tmp.delete()
                    if (isLink) {
                        val target = java.nio.file.Files
                            .readSymbolicLink(src.toPath()).toString()
                        createLink(target, tmp)
                    } else {
                        src.copyTo(tmp, overwrite = true)
                        if (isExecutableBootstrapPath(rel)) {
                            makeExecutable(tmp)
                        }
                    }
                    if (dest.exists() ||
                        java.nio.file.Files.isSymbolicLink(dest.toPath())) dest.delete()
                    if (!tmp.renameTo(dest)) {
                        if (isLink) {
                            val target = java.nio.file.Files
                                .readSymbolicLink(tmp.toPath()).toString()
                            createLink(target, dest)
                            tmp.delete()
                        } else {
                            tmp.copyTo(dest, overwrite = true)
                            if (isExecutableBootstrapPath(rel)) {
                                makeExecutable(dest)
                            }
                            tmp.delete()
                        }
                    }
                }
            }
        }

        /**
         * Every prefix relative path the dpkg database at
         * [prefix]/var/lib/dpkg records as owned by a package
         * that stands installed (or unpacked, or half
         * configured after an interrupted transaction: its
         * files are on disk either way and the bootstrap must
         * not clobber them). Ownership comes from the status
         * stanzas naming the live packages and each package's
         * info/<name>.list file list, the same database pkg
         * and real dpkg both write. A removed package
         * (deinstall, purge, config files only) owns nothing.
         * No database, or an unreadable one, owns nothing: a
         * fresh prefix takes the whole bootstrap.
         *
         * List entries are normalised to prefix relative form
         * across the shapes the writers produce: pkg's internal
         * engine writes "bin/tar", real dpkg writes "/bin/tar"
         * (its instdir is the prefix's parent and the debs
         * carry ./bin), and an absolute prefix path or a
         * usr/ rooted path names the same file too. Both
         * readings of an ambiguous entry are kept, so a shape
         * this normaliser half understands still protects the
         * file instead of exposing it.
         */
        internal fun dpkgOwnedPaths(prefix: File): Set<String> {
            val dpkgDir = File(prefix, "var/lib/dpkg")
            val statusFile = File(dpkgDir, "status")
            if (!statusFile.isFile) return emptySet()
            val statusText = try {
                statusFile.readText(Charsets.UTF_8)
            } catch (e: Exception) {
                return emptySet()
            }
            val infoDir = File(dpkgDir, "info")
            val owned = HashSet<String>()
            for (stanza in statusText.split(Regex("\n[ \t]*\n"))) {
                var pkg: String? = null
                var status: String? = null
                for (line in stanza.lines()) {
                    when {
                        line.startsWith("Package:") ->
                            pkg = line.substringAfter(':').trim()
                        line.startsWith("Status:") ->
                            status = line.substringAfter(':').trim()
                    }
                }
                val name = pkg?.takeIf { it.isNotEmpty() } ?: continue
                val state = status ?: continue
                val live = state.contains("installed") ||
                    state.contains("unpacked") ||
                    state.contains("half-configured") ||
                    state.contains("half-installed") ||
                    state.contains("triggers-")
                if (!live || state.startsWith("deinstall") ||
                    state.startsWith("purge")) continue
                // The plain list, plus a multiarch name:arch
                // list when dpkg wrote one.
                val lists = mutableListOf(File(infoDir, "$name.list"))
                infoDir.listFiles()?.forEach { candidate ->
                    if (candidate.name.startsWith("$name:") &&
                        candidate.name.endsWith(".list")) {
                        lists += candidate
                    }
                }
                for (list in lists) {
                    if (!list.isFile) continue
                    val lines = try {
                        list.readLines(Charsets.UTF_8)
                    } catch (e: Exception) {
                        continue
                    }
                    for (raw in lines) {
                        owned += normaliseOwnedPath(raw, prefix)
                    }
                }
            }
            return owned
        }

        /** One dpkg list entry in prefix relative form, with
         * the usr/ stripped twin kept beside it when the entry
         * was rooted there. Directories, blanks and escapes
         * own nothing. */
        private fun normaliseOwnedPath(raw: String, prefix: File): Set<String> {
            var path = raw.trim()
            if (path.isEmpty() || path.endsWith("/")) return emptySet()
            val prefixPath = prefix.absolutePath.trimEnd('/')
            if (path == prefixPath) return emptySet()
            if (path.startsWith("$prefixPath/")) {
                path = path.removePrefix("$prefixPath/")
            }
            while (path.startsWith("./")) path = path.removePrefix("./")
            path = path.trimStart('/')
            while (path.startsWith("./")) path = path.removePrefix("./")
            // An absolute path into some spelling of this
            // app's files/usr prefix names the tail after it.
            val marker = "files/usr/"
            val at = path.indexOf(marker)
            if (at >= 0) path = path.substring(at + marker.length)
            if (path.isEmpty() || path == "." || path == ".." ||
                path.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
                return emptySet()
            }
            val out = HashSet<String>()
            out += path
            if (path.startsWith("usr/") && path.length > 4) {
                out += path.removePrefix("usr/")
            }
            return out
        }

        /** Parse SYMLINKS.txt: one link per line, in the Termux
         * format "target←linkpath" (the arrow is U+2190), the
         * target exactly as the link should read, the path
         * relative to the prefix. Blank lines are ignored. Pure,
         * so the format is unit-testable off-device. */
        fun parseSymlinks(text: String): List<Pair<String, String>> {
            return text.lines().mapNotNull { line ->
                val t = line.trim()
                if (t.isEmpty()) return@mapNotNull null
                val parts = t.split("←")
                if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
                    return@mapNotNull null
                }
                parts[0] to parts[1]
            }
        }
    }
}
