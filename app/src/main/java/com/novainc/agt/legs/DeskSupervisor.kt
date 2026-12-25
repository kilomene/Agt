package com.novainc.agt.legs

import android.content.Context
import android.system.Os
import com.novainc.agt.core.AgtConfig
import com.novainc.agt.core.AgtStore
import com.novainc.agt.core.DeviceArch
import com.novainc.agt.core.RamTier
import com.novainc.agt.core.ResidualCounters
import com.novainc.agt.linux.NativeLinux
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * The desk's keep: the supervisor that installs the NovaBase
 * bundle inside the app, starts it as a native process, and keeps
 * it alive for the life of the foreground service.
 *
 * The bundle code is versioned (bundles/<version> under the desk
 * root) and extracted from the APK asset after a sha256 pin check,
 * the same discipline as the Linux bootstrap. The desk's DATA is
 * not in the versioned bundle directory: pb_data and the superuser
 * secret live directly under the desk root in the app's files
 * area, and the running bundle reaches its data through a pb_data
 * symlink, so a newer bundle replaces the code cleanly and the
 * desk's rows survive the swap.
 *
 * Failure law: the desk is one component under the service, never
 * the service itself. Every failure in here is caught, recorded
 * as the FAILED state with its exact reason in [detail], and
 * retried on a backoff shaped by the phone RAM tier (full
 * profile 1 second doubling to 30, lite gentler and capped at
 * 120 seconds so a small phone is not spun). A desk whose CPU
 * pack is not in the build is UNSUPPORTED, a waiting state
 * with no retry loop, never FAILED. Nothing in this class
 * throws into the service's start path.
 */
class DeskSupervisor(
    val deskRoot: File,
    private val installer: BundleInstaller,
    private val firstStartSetup: FirstStartSetup,
    private val processStarter: ProcessStarter,
    private val healthProbe: () -> Boolean,
    private val setupVerifier: () -> Boolean,
    private val dataLinker: (bundleDir: File, dataDir: File) -> Unit =
        { bundleDir, dataDir -> linkDataDir(bundleDir, dataDir) },
    private val supervisorScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val monitorDelayMs: Long = 5_000L,
    private val monitorDelayProvider: (() -> Long)? = null,
    private val initialBackoffMs: Long = 1_000L,
    private val maxBackoffMs: Long = 30_000L,
    private val healthTimeoutMs: Long = 15_000L,
    private val healthPollMs: Long = 100L,
    private val healthEveryCycles: Int = 6,
    private val healthEveryCyclesProvider: (() -> Int)? = null,
    private val healthFailureLimit: Int = 3,
    private val stableRunMs: Long = 60_000L,
    val baseUrl: String = AgtConfig.DESK_BASE_URL,
    private val credentialsStore: DeskCredentialsStore = DeskCredentialsStore(deskRoot),
    /** First start prerequisite: null when ready, else the
     * waiting reason in words. Only consulted before the setup
     * marker exists, because only the first start setup needs
     * the Linux bootstrap shell (it sources the secret file so
     * the password never rides a command line); the desk server
     * itself execs directly and needs no shell. On a fresh
     * phone the desk supervisor starts before the bootstrap
     * install finishes, and without this gate that race read as
     * a cryptic desk failure instead of a named wait. */
    private val firstStartPrerequisite: () -> String? = { null },
    /** Why the desk cannot run on this phone in this
     * build, or null when it can. Arm64 and armv7 desk
     * bundles ship per CPU; x86_64 has no desk build, and
     * an armv7 build whose desk-armv7.bundle asset CI did
     * not stage waits for that pack. Either way the
     * supervisor reports UNSUPPORTED once and starts no
     * retry loop. Waiting cannot produce a desk binary
     * that is not in the APK, and the core shell, dashboard
     * and fleet pairing must not pay battery for it. */
    private val unsupportedReason: () -> String? = { null }
) {
    enum class State {
        STOPPED, STARTING, RUNNING, FAILED,
        /** No desk pack for this CPU in this build. A plain
         * waiting state, never an error. */
        UNSUPPORTED
    }

    /** Retry and monitor pacing for one RAM tier. */
    data class RetryProfile(
        val initialBackoffMs: Long,
        val maxBackoffMs: Long,
        val monitorDelayLitMs: Long,
        val monitorDelayDarkMs: Long
    )

    fun interface BundleInstaller {
        /** Ensure the pinned bundle is extracted; return its dir. */
        fun ensureBundle(): File
    }

    fun interface FirstStartSetup {
        /** Create the desk superuser from the stored secret.
         * Returns true when the setup command landed. */
        fun run(bundleDir: File, dataDir: File): Boolean
    }

    fun interface ProcessStarter {
        fun start(bundleDir: File, dataDir: File, logFile: File): DeskProcess
    }

    interface DeskProcess {
        fun isAlive(): Boolean
        fun destroy()
        fun pid(): Long = 0L
    }

    val dataDir: File = File(deskRoot, "pb_data")
    val credentialsFile: File get() = credentialsStore.file
    private val setupMarker = File(deskRoot, ".desk-setup-complete")
    private val migrationMarker = File(deskRoot, ".novabase-desk-migrated")
    private val preMigrationBackup = File(deskRoot, "pb_data.pre-novabase-backup")
    /** Safety copy of pb_data taken before a newer desk bundle
     * first opens existing desk data, named for the bundle it
     * guards. It is never overwritten, and the previous bundle
     * directory is left in place beside the new one, so rollback
     * is reinstalling the previous APK, which points back at the
     * previous bundle, with this copy held if the data itself
     * ever needs restoring. */
    private val preUpgradeBackup = File(
        deskRoot,
        "pb_data.pre-" + AgtConfig.DESK_BUNDLE_VERSION + "-backup"
    )
    private val logFile = File(deskRoot, "desk.log")

    private val _state = MutableStateFlow(State.STOPPED)
    val state: StateFlow<State> = _state

    /** The most recent supervise failure in the desk's own
     * words, or null while the desk is up. A desk that cannot
     * start must never fail silently again: the state word
     * alone (the first desk builds) left the owner and Phoenix
     * both blind, so the failure itself is carried here for
     * the Settings screen to show. Cleared the moment the
     * desk reaches RUNNING. */
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError

    /** The exact supervisor detail for the legs card: the
     * failure reason while FAILED, the waiting reason while
     * UNSUPPORTED or gated on first start, null while the
     * desk is up. Same flow as [lastError], named for the
     * detail slot every leg exposes. */
    val detail: StateFlow<String?> = _lastError

    @Volatile
    private var desired: Boolean = false

    private var monitorJob: Job? = null
    private var process: DeskProcess? = null

    /** The desk superuser credentials, read from the secret file
     * the first start setup generated. Null until setup has run;
     * the value is never logged anywhere. */
    fun credentials(): NovaBaseLeg.Credentials? = credentialsStore.load()

    /** The live desk pid for CPU counters, or zero. */
    fun processPid(): Long {
        val proc = process ?: return 0L
        return if (proc.isAlive()) proc.pid() else 0L
    }

    /** Begin supervising the desk. Idempotent, non blocking, and
     * never throws: a desk that cannot start reports FAILED and
     * retries on its backoff while the service runs on. */
    fun start() {
        try {
            val unsupported = try {
                unsupportedReason()
            } catch (e: Exception) {
                null
            }
            if (unsupported != null) {
                desired = false
                _state.value = State.UNSUPPORTED
                _lastError.value = unsupported
                return
            }
            if (monitorJob?.isActive == true) return
            desired = true
            monitorJob = supervisorScope.launch { supervise() }
        } catch (e: Exception) {
            _state.value = State.FAILED
        }
    }

    /** End supervision and stop the desk process. The data stays:
     * stopping the desk never deletes its rows or its secret. */
    fun stop() {
        desired = false
        monitorJob?.cancel()
        monitorJob = null
        try {
            process?.destroy()
        } catch (e: Exception) {
        }
        process = null
        _state.value = State.STOPPED
    }

    private suspend fun supervise() {
        var backoffMs = initialBackoffMs
        var monitorCycle = 0
        var healthFailures = 0
        var runningSinceMs = 0L
        while (currentCoroutineContext().isActive && desired) {
            try {
                val live = process
                if (live != null && live.isAlive()) {
                    monitorCycle++
                    // Periodic health after start, not
                    // only at start. A desk process can
                    // stay alive while wedged, and alive
                    // alone must not read as running
                    // forever. The probe rides every few
                    // monitor cycles so the dark cost
                    // stays small, failures are counted,
                    // state moves truthfully, and a wedged
                    // desk is restarted on the backoff.
                    val healthEvery = (
                        healthEveryCyclesProvider?.invoke()
                            ?: healthEveryCycles
                        ).coerceAtLeast(1)
                    if (monitorCycle % healthEvery == 0) {
                        val healthy = try {
                            healthProbe()
                        } catch (e: Exception) {
                            false
                        }
                        if (healthy) {
                            healthFailures = 0
                            _state.value = State.RUNNING
                            _lastError.value = null
                        } else {
                            healthFailures++
                            _lastError.value =
                                "desk health probe failing ($healthFailures)"
                            if (healthFailures >= healthFailureLimit) {
                                healthFailures = 0
                                runningSinceMs = 0L
                                throw IllegalStateException(
                                    "desk alive but wedged, health probe failed " +
                                        "$healthFailureLimit times"
                                )
                            }
                        }
                    } else if (healthFailures == 0) {
                        _state.value = State.RUNNING
                        _lastError.value = null
                    }
                    // Backoff resets only after a stable
                    // healthy run, never at spawn and
                    // never merely for being alive.
                    if (runningSinceMs > 0L && healthFailures == 0 &&
                        System.currentTimeMillis() - runningSinceMs >= stableRunMs
                    ) {
                        backoffMs = initialBackoffMs
                    }
                    ResidualCounters.record("loop.deskMonitor")
                    delay(monitorDelayProvider?.invoke() ?: monitorDelayMs)
                    continue
                }
                runningSinceMs = 0L
                healthFailures = 0
                process = null
                _state.value = State.STARTING
                val bundleDir = installer.ensureBundle()
                dataDir.mkdirs()
                dataLinker(bundleDir, dataDir)
                if (!setupMarker.exists()) {
                    val waiting = try {
                        firstStartPrerequisite()
                    } catch (e: Exception) {
                        null
                    }
                    if (waiting != null) {
                        // A named wait, not a failure: the
                        // state stays STARTING, the reason is
                        // carried in words, and the loop
                        // re-asks after the initial backoff
                        // without burning the failure backoff.
                        _state.value = State.STARTING
                        _lastError.value = waiting
                        delay(initialBackoffMs)
                        continue
                    }
                }
                if (!setupMarker.exists()) {
                    // Uninitialized, or a first setup that
                    // failed before its proof landed: setup
                    // runs, repairing over the preserved
                    // identity and data. A desk with its
                    // marker present never reaches this, so
                    // its existing superuser is untouched.
                    if (!firstStartSetup.run(bundleDir, dataDir)) {
                        throw IllegalStateException("desk first start setup failed")
                    }
                }
                backupBeforeNovaBaseMigration()
                backupBeforeBundleUpgrade()
                process = processStarter.start(bundleDir, dataDir, logFile)
                if (!waitHealthy()) {
                    throw IllegalStateException("desk did not become healthy")
                }
                if (setupProofNeeded()) {
                    // First start and every bundle upgrade both
                    // earn the same proof: health alone is not
                    // enough, the desk collections must answer
                    // under the stored secret before the markers
                    // advance to this bundle version. A marker
                    // still naming the previous bundle keeps the
                    // proof owed, so a failed upgrade retries the
                    // proof instead of reading as complete.
                    if (!setupVerifier()) {
                        throw IllegalStateException(
                            "desk collections missing after NovaBase setup, " +
                                "backups kept at " +
                                preMigrationBackup.name + " and " +
                                preUpgradeBackup.name
                        )
                    }
                    setupMarker.writeText(
                        AgtConfig.DESK_BUNDLE_VERSION + "\n"
                    )
                    migrationMarker.writeText(
                        AgtConfig.DESK_BUNDLE_VERSION + "\n"
                    )
                }
                _state.value = State.RUNNING
                _lastError.value = null
                // Spawn success alone does not reset the
                // backoff. The stable run check above
                // earns the reset after real uptime.
                runningSinceMs = System.currentTimeMillis()
                healthFailures = 0
                delay(monitorDelayProvider?.invoke() ?: monitorDelayMs)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _lastError.value = e.message ?: e.javaClass.simpleName
                _state.value = State.FAILED
                try {
                    process?.destroy()
                } catch (ignored: Exception) {
                }
                process = null
                if (!desired) break
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(maxBackoffMs)
            }
        }
    }

    /**
     * One time safety copy before NovaBase first opens an
     * existing PocketBase desk data directory. The copy is the
     * rollback road: restore it over pb_data and the old desk
     * data stands exactly as it was. Fresh installs have no
     * data.db yet and skip the copy. An existing backup is
     * never overwritten.
     */
    private fun backupBeforeNovaBaseMigration() {
        if (migrationMarker.exists()) return
        val dataDb = File(dataDir, "data.db")
        if (!dataDb.isFile || dataDb.length() == 0L) return
        if (preMigrationBackup.exists()) return
        val staging = File(deskRoot, ".pb_data-backup-staging")
        staging.deleteRecursively()
        dataDir.copyRecursively(staging, overwrite = true)
        val copiedDb = File(staging, "data.db")
        if (!copiedDb.isFile || copiedDb.length() != dataDb.length()) {
            staging.deleteRecursively()
            throw IllegalStateException(
                "desk pre migration backup copy did not verify"
            )
        }
        if (!staging.renameTo(preMigrationBackup)) {
            staging.copyRecursively(preMigrationBackup, overwrite = true)
            staging.deleteRecursively()
        }
    }

    /** The bundle version a marker records, or null when the
     * marker is absent or unreadable. */
    private fun markerVersion(marker: File): String? {
        if (!marker.exists()) return null
        return try {
            marker.readText().trim().takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
    }

    /** Setup proof is owed on first start and on every bundle
     * upgrade: either marker missing, or either marker still
     * naming a bundle other than the one now installed. */
    private fun setupProofNeeded(): Boolean =
        markerVersion(setupMarker) != AgtConfig.DESK_BUNDLE_VERSION ||
            markerVersion(migrationMarker) != AgtConfig.DESK_BUNDLE_VERSION

    /**
     * One time safety copy before a newer desk bundle first
     * opens existing desk data. The copy is taken before the
     * new binary starts, verified by its data.db size, and
     * never overwritten, so the exact pre upgrade rows survive
     * whatever the new bundle does. Fresh installs have no
     * data.db yet and skip the copy, and a desk already proven
     * on this bundle skips it too.
     */
    private fun backupBeforeBundleUpgrade() {
        if (!setupProofNeeded()) return
        val dataDb = File(dataDir, "data.db")
        if (!dataDb.isFile || dataDb.length() == 0L) return
        if (preUpgradeBackup.exists()) return
        val staging = File(deskRoot, ".pb_data-upgrade-backup-staging")
        staging.deleteRecursively()
        dataDir.copyRecursively(staging, overwrite = true)
        val copiedDb = File(staging, "data.db")
        if (!copiedDb.isFile || copiedDb.length() != dataDb.length()) {
            staging.deleteRecursively()
            throw IllegalStateException(
                "desk pre upgrade backup copy did not verify"
            )
        }
        if (!staging.renameTo(preUpgradeBackup)) {
            staging.copyRecursively(preUpgradeBackup, overwrite = true)
            staging.deleteRecursively()
        }
    }

    private suspend fun waitHealthy(): Boolean {
        val deadline = System.currentTimeMillis() + healthTimeoutMs
        while (System.currentTimeMillis() <= deadline) {
            if (process?.isAlive() != true) return false
            if (healthProbe()) return true
            delay(healthPollMs)
        }
        return false
    }

    companion object {
        /**
         * Retry pacing by RAM tier. Full keeps the long
         * standing shape exactly. Lite starts gentler,
         * caps the failure backoff at 120 seconds, and
         * monitors less often, because every desk restart
         * attempt and health wake costs a small phone real
         * battery and memory churn. Small sits between.
         */
        fun retryProfileForTier(tier: RamTier): RetryProfile =
            when (tier) {
                RamTier.LITE -> RetryProfile(
                    initialBackoffMs = 5_000L,
                    maxBackoffMs = 120_000L,
                    monitorDelayLitMs = 15_000L,
                    monitorDelayDarkMs = 300_000L
                )
                RamTier.SMALL -> RetryProfile(
                    initialBackoffMs = 2_000L,
                    maxBackoffMs = 60_000L,
                    monitorDelayLitMs = 10_000L,
                    monitorDelayDarkMs = 240_000L
                )
                RamTier.FULL -> RetryProfile(
                    initialBackoffMs = 1_000L,
                    maxBackoffMs = 30_000L,
                    monitorDelayLitMs = 5_000L,
                    monitorDelayDarkMs = 180_000L
                )
            }

        /**
         * The desk process environment, one source for every
         * road that runs the desk binary: Android mode on, the
         * NovaBase v0.1.10 quiet profile on, and one Go
         * scheduler thread. hooksPool and hooksWatch ride the
         * serve argv in NativeProvisioning.deskServeCommand.
         * Together they are the screen off CPU diet for the
         * desk, and the bundle start script sets the same
         * values so a shell start runs identically.
         */
        fun deskEnvironment(): Map<String, String> = mapOf(
            "NOVABASE_ANDROID" to "1",
            "NOVABASE_QUIET" to "1",
            "GOMAXPROCS" to "1"
        )

        /**
         * Point a bundle directory's pb_data at the persistent
         * data directory. JVM implementation (the unit tests run
         * it); production passes the android.system.Os variant
         * from create(), the same symlink call the Linux
         * bootstrap installer uses.
         */
        fun linkDataDir(bundleDir: File, dataDir: File) {
            val link = File(bundleDir, "pb_data")
            val linkPath = link.toPath()
            if (java.nio.file.Files.isSymbolicLink(linkPath)) {
                val target = java.nio.file.Files.readSymbolicLink(linkPath)
                if (File(bundleDir, target.toString()).canonicalFile ==
                    dataDir.canonicalFile || target.toFile().canonicalFile ==
                    dataDir.canonicalFile
                ) {
                    return
                }
                java.nio.file.Files.delete(linkPath)
            } else if (link.exists()) {
                // A real directory where the link belongs (a bundle
                // extracted over an older layout): keep any rows it
                // holds by moving them into the data dir, then make
                // room for the link.
                if (link.isDirectory && (dataDir.list()?.isEmpty() != false)) {
                    link.copyRecursively(dataDir, overwrite = true)
                }
                link.deleteRecursively()
            }
            java.nio.file.Files.createSymbolicLink(linkPath, dataDir.toPath())
        }

        private fun linkDataDirWithOs(bundleDir: File, dataDir: File) {
            val link = File(bundleDir, "pb_data")
            try {
                val target = Os.readlink(link.absolutePath)
                if (target == dataDir.absolutePath) return
                Os.remove(link.absolutePath)
            } catch (e: Exception) {
                if (link.exists()) {
                    if (link.isDirectory &&
                        (dataDir.list()?.isEmpty() != false)
                    ) {
                        link.copyRecursively(dataDir, overwrite = true)
                    }
                    link.deleteRecursively()
                }
            }
            Os.symlink(dataDir.absolutePath, link.absolutePath)
        }

        /** Production wiring: the desk bundle asset for
         * this phone CPU from the app assets, the setup and
         * the server process through the app native Linux
         * machinery, health and collection checks through a
         * raw desk client that answers to the stored secret.
         * Retry pacing comes from the detected RAM tier, so
         * a lite phone retries gentler than the owner phone.
         * Armv7 is supported when its desk-armv7.bundle
         * asset is present in the APK; when CI did not stage
         * it, or on x86_64 where no desk build ships, the
         * supervisor waits UNSUPPORTED in plain words. */
        fun create(context: Context, linux: NativeLinux): DeskSupervisor {
            val app = context.applicationContext
            val root = File(app.filesDir, "desk")
            val credentialsStore = DeskCredentialsStore(
                root,
                deviceIdProvider = {
                    // The same persisted device id the runtime
                    // mints, through the same store and lock,
                    // so a fresh desk derives its node local
                    // superuser email from the one node
                    // identity. Consulted only when a secret
                    // is first minted or repaired. A proven
                    // desk never reaches it.
                    AgtStore(app).updateSettings { s ->
                        if (s.deviceId.isNotEmpty()) {
                            s
                        } else {
                            s.copy(
                                deviceId = "agt-" +
                                    UUID.randomUUID()
                                        .toString().take(8)
                            )
                        }
                    }.deviceId
                }
            )
            val arch = DeviceArch.select(
                android.os.Build.SUPPORTED_ABIS?.toList()
                    ?: emptyList()
            )
            // Bundle selection by CPU, never a guess: arm64
            // desk.bundle with its pin unchanged, armv7
            // desk-armv7.bundle with its own pin slot. An
            // unsupported CPU never reaches the installer
            // (unsupportedReason below gates start), so the
            // arm64 fallback names only keep construction
            // total.
            val bundleAsset = arch?.deskBundleAsset
                ?: AgtConfig.DESK_BUNDLE_ASSET
            val installer = AssetDeskBundleInstaller(
                openBundle = { app.assets.open(bundleAsset) },
                deskRoot = root,
                version = AgtConfig.DESK_BUNDLE_VERSION,
                sha256 = arch?.deskBundleSha256
                    ?: AgtConfig.DESK_BUNDLE_SHA256,
                expectedElfMachine = arch?.elfMachine
                    ?: NativeProvisioning.ELF_MACHINE_AARCH64,
                expectedElfName = when (arch) {
                    DeviceArch.ARMV7 -> "armeabi-v7a"
                    else -> "AArch64"
                }
            )
            val tier = try {
                linux.detectedDevice().tier
            } catch (e: Exception) {
                RamTier.FULL
            }
            val retry = retryProfileForTier(tier)
            val rawClient = NovaBaseLeg(
                baseUrl = AgtConfig.DESK_BASE_URL,
                credentialProvider = { credentialsStore.load() },
                availability = { true }
            )
            return DeskSupervisor(
                deskRoot = root,
                installer = installer,
                firstStartSetup = NativeDeskFirstStartSetup(linux, credentialsStore),
                processStarter = NativeDeskProcessStarter(),
                healthProbe = { rawClient.health() },
                setupVerifier = { rawClient.verifyCollections() },
                dataLinker = { bundleDir, dataDir ->
                    linkDataDirWithOs(bundleDir, dataDir)
                },
                credentialsStore = credentialsStore,
                monitorDelayMs = retry.monitorDelayLitMs,
                initialBackoffMs = retry.initialBackoffMs,
                maxBackoffMs = retry.maxBackoffMs,
                monitorDelayProvider = {
                    val pm = app
                        .getSystemService(Context.POWER_SERVICE)
                        as? android.os.PowerManager
                    val lit = pm?.isInteractive ?: true
                    if (lit) {
                        retry.monitorDelayLitMs
                    } else {
                        com.novainc.agt.core.CadencePolicy
                            .alignedDelayMs(
                                System.currentTimeMillis(),
                                retry.monitorDelayDarkMs,
                                5_500L
                            )
                    }
                },
                healthEveryCyclesProvider = {
                    val pm = app
                        .getSystemService(Context.POWER_SERVICE)
                        as? android.os.PowerManager
                    if (pm?.isInteractive ?: true) 6 else 2
                },
                firstStartPrerequisite = {
                    if (linux.isInstalled()) {
                        null
                    } else {
                        "waiting for the Linux bootstrap " +
                            "to install before first desk setup"
                    }
                },
                unsupportedReason = {
                    val asset = arch?.deskBundleAsset
                    when {
                        arch == null ->
                            "NovaBase desk cannot run on this " +
                                "phone architecture. AGT installs " +
                                "on " +
                                DeviceArch.INSTALLABLE_ABIS
                                    .joinToString(", ") + "."
                        asset == null ->
                            arch.notShippedMessage("NovaBase desk")
                                ?: "NovaBase desk for " + arch.abi +
                                " is not shipped in this build yet."
                        !assetPresent(app, asset) ->
                            if (arch == DeviceArch.ARMV7) {
                                "Waiting for the armv7 NovaBase " +
                                    "desk pack in this build. " +
                                    "The core shell, dashboard " +
                                    "and fleet pairing work " +
                                    "meanwhile."
                            } else {
                                "NovaBase desk bundle is " +
                                    "missing from this build."
                            }
                        else -> null
                    }
                }
            )
        }

        /** True when [asset] sits at the APK assets root.
         * Listing names only, the bundle bytes are never
         * opened just to answer presence. */
        private fun assetPresent(
            context: Context,
            asset: String
        ): Boolean = try {
            context.assets.list("")?.contains(asset) == true
        } catch (e: Exception) {
            false
        }
    }
}

/**
 * The desk superuser secret: generated once on first start into
 * .superuser-secret under the desk root, in NB_EMAIL and NB_PASS
 * lines, with the legacy PocketBase desk PB_EMAIL and PB_PASS
 * lines still read, owner readable only as far as the platform
 * allows, and never printed or logged.
 *
 * Identity law: a sound stored email and password are the desk
 * identity and are returned exactly as stored, with the file
 * left byte for byte untouched. That is what makes repair of a
 * failed first setup idempotent (the same superuser is upserted
 * again, never rotated) and keeps a proven desk, whose setup
 * never reruns at all, completely untouched. Only a missing or
 * unsound half is generated: a fresh email is derived
 * deterministically from the persisted device id on the node
 * local agt.local domain, and a fresh password is generated and
 * stored here, the existing setup code road. There is no owner
 * email field in settings or pairing to prefer, so the device
 * id road is the one taken.
 */
class DeskCredentialsStore(
    private val root: File,
    private val deviceIdProvider: () -> String = { "" }
) {
    val file: File = File(root, ".superuser-secret")

    /** The four stored lines as found. [email] and [password]
     * are the identity halves worth keeping: the first valid
     * email of the NB then PB lines, the first present password
     * likewise, blank lines counting as absent. [shellEmail]
     * and [shellPassword] are what the setup shell expansion
     * would pick, NB when non blank else PB, with no validity
     * judgement. When the two views disagree the file is
     * normalised on repair so the shell and the client can
     * never read different identities from one secret. */
    private data class Parsed(
        val nbEmail: String?,
        val pbEmail: String?,
        val nbPassword: String?,
        val pbPassword: String?
    ) {
        val email: String? =
            listOf(nbEmail, pbEmail)
                .firstOrNull { it != null && isValidEmail(it) }
                ?: nbEmail ?: pbEmail
        val password: String? = nbPassword ?: pbPassword
        val shellEmail: String? = nbEmail ?: pbEmail
        val shellPassword: String? = nbPassword ?: pbPassword
    }

    @Synchronized
    fun load(): NovaBaseLeg.Credentials? {
        val parsed = parse() ?: return null
        val email = parsed.email
            ?.takeIf { isValidEmail(it) } ?: return null
        val password = parsed.password
            ?.takeIf { it.isNotEmpty() } ?: return null
        return NovaBaseLeg.Credentials(email, password)
    }

    private fun parse(): Parsed? {
        if (!file.exists()) return null
        return try {
            var nbEmail: String? = null
            var pbEmail: String? = null
            var nbPassword: String? = null
            var pbPassword: String? = null
            file.readLines().forEach { line ->
                val t = line.trim()
                    .removePrefix("export ").trimStart()
                when {
                    t.startsWith("NB_EMAIL=") ->
                        nbEmail = secretValue(t, "NB_EMAIL=")
                    t.startsWith("PB_EMAIL=") ->
                        pbEmail = secretValue(t, "PB_EMAIL=")
                    t.startsWith("NB_PASS=") ->
                        nbPassword = secretValue(t, "NB_PASS=")
                    t.startsWith("PB_PASS=") ->
                        pbPassword = secretValue(t, "PB_PASS=")
                }
            }
            Parsed(nbEmail, pbEmail, nbPassword, pbPassword)
        } catch (e: Exception) {
            null
        }
    }

    /** One stored value, blank counting as absent, with one
     * pair of matching quotes removed so this reader agrees
     * with the shell that sources the same file. */
    private fun secretValue(line: String, prefix: String): String? {
        var value = line.removePrefix(prefix).trim()
        if (value.length >= 2 &&
            ((value.first() == '"' && value.last() == '"') ||
                (value.first() == '\'' && value.last() == '\''))
        ) {
            value = value.substring(1, value.length - 1).trim()
        }
        return value.takeIf { it.isNotEmpty() }
    }

    /** Load the secret, generating only the missing or unsound
     * half when the desk is uninitialized or its first setup
     * failed. A sound stored identity is preserved exactly and
     * its file is not rewritten, so rerunning setup upserts the
     * same superuser and never overwrites an existing one with
     * a new identity. The generation is the only place a fresh
     * password ever exists outside the file and the desk's own
     * account store. */
    @Synchronized
    fun ensure(): NovaBaseLeg.Credentials {
        val parsed = parse()
        val email = parsed?.email?.takeIf { isValidEmail(it) }
        val password = parsed?.password
            ?.takeIf { it.isNotEmpty() }
        if (parsed != null && email != null && password != null &&
            parsed.shellEmail == email &&
            parsed.shellPassword == password
        ) {
            return NovaBaseLeg.Credentials(email, password)
        }
        root.mkdirs()
        val creds = NovaBaseLeg.Credentials(
            email ?: deskEmailForDevice(deviceIdOrBlank()),
            password ?: generatePassword()
        )
        writeSecret(creds)
        return creds
    }

    private fun deviceIdOrBlank(): String = try {
        deviceIdProvider()
    } catch (e: Exception) {
        ""
    }

    private fun generatePassword(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun writeSecret(creds: NovaBaseLeg.Credentials) {
        val tmp = File(root, ".superuser-secret.tmp")
        tmp.delete()
        tmp.createNewFile()
        // Owner only before any secret bytes land, not after.
        restrictToOwner(tmp)
        tmp.writeText(
            "NB_EMAIL=${creds.email}\n" +
                "NB_PASS=${creds.password}\n"
        )
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
        restrictToOwner(file)
    }

    private fun restrictToOwner(f: File) {
        try {
            f.setReadable(false, false)
            f.setWritable(false, false)
            f.setReadable(true, true)
            f.setWritable(true, true)
            f.setExecutable(false, false)
        } catch (e: Exception) {
        }
    }

    companion object {
        /** The long standing desk identity on a phone whose
         * device id cannot be read. Still a valid node local
         * address, so setup never fails for want of an id. */
        const val FALLBACK_EMAIL = "desk@agt.local"

        private val EMAIL_SHAPE = Regex(
            """^[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}$"""
        )

        fun isValidEmail(email: String): Boolean =
            EMAIL_SHAPE.matches(email)

        /** The fresh desk superuser email for one node: the
         * persisted device id folded into a valid local part
         * on the agt.local domain. Deterministic, so a repair
         * that must mint an email mints the same one again,
         * and node local, so it names no outside mailbox and
         * needs no owner address. */
        fun deskEmailForDevice(deviceId: String): String {
            val local = deviceId.lowercase()
                .replace(Regex("[^a-z0-9]+"), ".")
                .trim('.')
                .take(48)
                .trimEnd('.')
            return if (local.isEmpty()) {
                FALLBACK_EMAIL
            } else {
                "desk.$local@agt.local"
            }
        }
    }
}

/**
 * Extract the desk bundle asset into bundles/<version> under the
 * desk root, staged first and swapped into place, exactly the
 * Linux bootstrap's install shape. When [sha256] is a real
 * 64 hex pin, the asset bytes are verified against it before
 * a single file lands. While the armv7 pin still reads the
 * pending placeholder, no pin is claimed: the zip structure
 * must parse, carry a novabase entry, and that binary must be
 * an ELF for [expectedElfMachine] (the phone CPU), proved
 * before the swap. The bundle rides inside the signed APK
 * either way. An existing extraction whose marker carries
 * the same version and pin value is trusted as installed
 * after the same ELF proof, so filling the real pin later
 * forces one clean re-extract.
 */
class AssetDeskBundleInstaller(
    private val openBundle: () -> InputStream,
    private val deskRoot: File,
    private val version: String,
    private val sha256: String,
    private val expectedElfMachine: Int =
        NativeProvisioning.ELF_MACHINE_AARCH64,
    private val expectedElfName: String = "AArch64"
) : DeskSupervisor.BundleInstaller {

    override fun ensureBundle(): File {
        val bundlesRoot = File(deskRoot, "bundles").apply { mkdirs() }
        val target = File(bundlesRoot, version.replace(Regex("[^A-Za-z0-9._-]"), "_"))
        val marker = File(target, MARKER)
        if (marker.exists() && File(target, "novabase").exists()) {
            val recorded = try { marker.readText() } catch (e: Exception) { "" }
            if (recorded.contains(version) && recorded.contains(sha256)) {
                // Trusted extraction, untrusted exec bit: a
                // backup restore or a copied files tree can
                // land the binary without it, and the desk then
                // fails to start on an install that reads as
                // complete. Prove the architecture and repair
                // the bit in place instead of re-extracting.
                proveDeskBinary(File(target, "novabase"))
                return target
            }
        }
        val assetBytes = openBundle().use { it.readBytes() }
        if (isSha256Pin(sha256)) {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(assetBytes)
                .joinToString("") { "%02x".format(it) }
            if (digest != sha256.lowercase()) {
                throw IllegalStateException(
                    "desk bundle checksum mismatch: the packaged " +
                        "desk does not match its pin"
                )
            }
        }
        val staging = File(bundlesRoot, ".staging-" + UUID.randomUUID().toString())
        staging.mkdirs()
        try {
            var entryCount = 0
            var sawNovabase = false
            ZipInputStream(assetBytes.inputStream()).use { zip ->
                val buffer = ByteArray(8192)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entryCount++
                    if (entry.name == "novabase") sawNovabase = true
                    val out = File(staging, entry.name)
                    check(
                        out.canonicalPath == staging.canonicalPath ||
                            out.canonicalPath.startsWith(
                                staging.canonicalPath + File.separator
                            )
                    ) { "desk bundle entry escapes its root: ${entry.name}" }
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        out.outputStream().use { stream ->
                            while (true) {
                                val n = zip.read(buffer)
                                if (n < 0) break
                                stream.write(buffer, 0, n)
                            }
                        }
                        if (entry.name == "novabase" || entry.name.endsWith(".sh")) {
                            out.setExecutable(true, false)
                        }
                    }
                    zip.closeEntry()
                }
            }
            // Zip structure proof, the half that stands even
            // while the armv7 pin is pending: a readable zip
            // carrying the desk binary, never an empty or
            // foreign asset swapped in as installed.
            if (entryCount == 0) {
                throw IllegalStateException(
                    "desk bundle is not a readable zip bundle"
                )
            }
            if (!sawNovabase) {
                throw IllegalStateException(
                    "novabase binary missing from the desk bundle"
                )
            }
            // The bundle pin proves the bytes when one is
            // held; this proves the extracted desk can
            // actually run on this phone CPU before it is
            // swapped into place as installed.
            proveDeskBinary(File(staging, "novabase"))
            File(staging, MARKER).writeText("$version\n$sha256\n")
            target.deleteRecursively()
            if (!staging.renameTo(target)) {
                staging.copyRecursively(target, overwrite = true)
                staging.deleteRecursively()
            }
            return target
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw e
        }
    }

    /** Prove the extracted desk binary: present, non empty,
     * really an ELF for this phone CPU, and executable,
     * repairing the exec bit when the file is otherwise
     * sound. Anything else throws in exact words so the
     * supervisor reports the true fault instead of a bare
     * failed start. */
    private fun proveDeskBinary(binary: File) {
        if (!binary.isFile || binary.length() == 0L) {
            throw IllegalStateException(
                "novabase binary missing from the desk bundle"
            )
        }
        val machine = NativeProvisioning.elfMachine(binary)
        if (machine != expectedElfMachine) {
            throw IllegalStateException(
                "novabase binary in the desk bundle is not an " +
                    expectedElfName + " ELF" +
                    (machine?.let {
                        " (ELF machine $it, wanted " +
                            expectedElfMachine + ")"
                    } ?: "")
            )
        }
        if (!binary.canExecute()) {
            binary.setExecutable(true, false)
        }
        if (!binary.canExecute()) {
            throw IllegalStateException(
                "novabase binary in the desk bundle is not executable"
            )
        }
    }

    companion object {
        const val MARKER = ".agt-desk-bundle"

        /** True only for a real sha256 pin: 64 hex chars.
         * The pending placeholder and any other value mean
         * no pin is held and none is claimed. */
        fun isSha256Pin(value: String): Boolean =
            value.length == 64 &&
                value.all { it in '0'..'9' || it in 'a'..'f' ||
                    it in 'A'..'F' }
    }
}

/**
 * First start setup through the native shell, the stage 1
 * setup.sh steps owned by the app as stage 2 planned: the secret
 * file is sourced by the shell, so the password itself never
 * appears in the command string, and the NovaBase CLI creates
 * (or refreshes) the superuser against the persistent data dir.
 * The boot and collection verification half of setup.sh is the
 * supervisor's own health and verify pass after the server starts.
 *
 * The variable names are the whole fresh desk fault this class
 * once carried: a secret minted by this app, and by the bundle
 * setup.sh, carries NB_EMAIL and NB_PASS lines only, while the
 * upsert read the legacy PB_EMAIL and PB_PASS names alone. On a
 * phone upgraded from the PocketBase desk the legacy lines were
 * still in the file and setup worked. On a fresh phone both
 * arguments expanded empty and the CLI refused with a missing
 * or invalid email address, every retry, with the desk data and
 * the sound stored secret sitting right there. The expansion
 * below mirrors setup.sh exactly, NB first with PB as the
 * legacy fallback, blank counting as absent, so fresh, legacy
 * and mixed secret files all upsert the one stored identity.
 * The supervisor runs this only while the setup marker is
 * absent, so a proven desk and its superuser are never touched,
 * and upsert of the preserved identity makes repair of a failed
 * first setup idempotent over whatever data the failed attempt
 * already created.
 */
class NativeDeskFirstStartSetup(
    private val linux: NativeLinux,
    private val credentialsStore: DeskCredentialsStore
) : DeskSupervisor.FirstStartSetup {

    companion object {
        /** Source the secret, then upsert the stored identity.
         * Named apart so the exact expansion is unit tested
         * against fresh, legacy and mixed secret files with a
         * stand in binary capturing its arguments. */
        const val UPSERT_COMMAND =
            ". \"\$DESK_SECRET_FILE\" && " +
                "\"\$DESK_BIN\" superuser upsert " +
                "\"\${NB_EMAIL:-\$PB_EMAIL}\" " +
                "\"\${NB_PASS:-\$PB_PASS}\" " +
                "--dir=\"\$DESK_DATA_DIR\""
    }

    override fun run(bundleDir: File, dataDir: File): Boolean {
        credentialsStore.ensure()
        dataDir.mkdirs()
        val result = linux.runOneShot(
            UPSERT_COMMAND,
            workdir = bundleDir.absolutePath,
            env = DeskSupervisor.deskEnvironment() + mapOf(
                "DESK_SECRET_FILE" to credentialsStore.file.absolutePath,
                "DESK_BIN" to File(bundleDir, "novabase").absolutePath,
                "DESK_DATA_DIR" to dataDir.absolutePath
            ),
            timeoutSec = 30
        )
        if (result.exitCode != 0) {
            // The failure travels in words: exit code plus the
            // tail of stderr. The secret is sourced by the
            // shell and never appears in the command string, so
            // nothing secret can ride this message.
            val tail = (result.stderr + result.stdout)
                .replace(Regex("\\s+"), " ").trim().takeLast(300)
            throw IllegalStateException(
                "desk first start setup failed (exit " +
                    "${result.exitCode})" +
                    if (tail.isNotEmpty()) ": $tail" else ""
            )
        }
        return true
    }
}

/**
 * The desk server process, execed directly from the bundle
 * binary with the start.sh arguments owned by the app
 * (NativeProvisioning.deskServeCommand), logging to the desk log
 * beside its data through the same bounded rotating sink every
 * native process uses. It deliberately does not ride the Linux
 * bootstrap shell: the desk binary is a static executable
 * for this phone CPU, and on a fresh phone the bootstrap
 * install is the
 * one thing still in flight when the desk first starts, so a
 * bash dependency here turned that ordinary race into a failed
 * desk. Only the first start setup still uses the shell, to
 * source the secret file, and the supervisor gates that one
 * step on the bootstrap being installed.
 */
class NativeDeskProcessStarter : DeskSupervisor.ProcessStarter {
    override fun start(
        bundleDir: File,
        dataDir: File,
        logFile: File
    ): DeskSupervisor.DeskProcess {
        logFile.parentFile?.mkdirs()
        dataDir.mkdirs()
        val pb = ProcessBuilder(
            NativeProvisioning.deskServeCommand(bundleDir, dataDir)
        )
        pb.directory(bundleDir)
        pb.environment()["HOME"] = dataDir.absolutePath
        // Android mode, the v0.1.10 quiet profile and one Go
        // scheduler thread, from the one shared source.
        // hooksPool and hooksWatch already ride the serve
        // argv. Screen off CPU budget.
        pb.environment().putAll(DeskSupervisor.deskEnvironment())
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.PIPE)
        val proc = pb.start()
        val sink = com.novainc.agt.linux.RotatingLogSink(
            logFile, com.novainc.agt.core.AgentQuotas.maxLogBytes
        )
        com.novainc.agt.linux.BoundedPump.guardedThread("agt-desk-log") {
            try {
                com.novainc.agt.linux.BoundedPump.pumpLines(
                    proc.inputStream
                ) { line -> sink.writeLine(line) }
            } finally {
                sink.close()
            }
        }
        return object : DeskSupervisor.DeskProcess {
            override fun pid(): Long =
                com.novainc.agt.linux.ProcessGuard.pidOf(proc)
            override fun isAlive(): Boolean = proc.isAlive
            override fun destroy() {
                try {
                    proc.destroy()
                    if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                        proc.destroyForcibly()
                    }
                } catch (e: Exception) {
                }
            }
        }
    }
}
