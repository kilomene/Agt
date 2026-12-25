package com.novainc.agt.legs

import com.novainc.agt.core.AgtConfig
import com.novainc.agt.core.RamTier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * The desk supervisor's lifecycle, driven with fakes: the bundle
 * installer, the first start setup, the server process, health
 * and collection verification are all stand ins, so what is under
 * test is the supervision itself: setup runs exactly once across
 * restarts, a dead desk process is restarted, and a desk that
 * cannot start reports FAILED without anything throwing into the
 * caller (the foreground service's start path).
 */
class DeskSupervisorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeProcess : DeskSupervisor.DeskProcess {
        @Volatile
        var alive: Boolean = true
        val destroys = AtomicInteger(0)
        override fun isAlive(): Boolean = alive
        override fun destroy() {
            destroys.incrementAndGet()
            alive = false
        }
    }

    private class FakeStarter : DeskSupervisor.ProcessStarter {
        val processes = mutableListOf<FakeProcess>()
        @Volatile
        var fail: Boolean = false

        override fun start(
            bundleDir: File,
            dataDir: File,
            logFile: File
        ): DeskSupervisor.DeskProcess {
            if (fail) throw IllegalStateException("process would not start")
            val proc = FakeProcess()
            synchronized(processes) { processes.add(proc) }
            return proc
        }

        fun count(): Int = synchronized(processes) { processes.size }
        fun last(): FakeProcess = synchronized(processes) { processes.last() }
    }

    private fun waitUntil(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(10)
        }
        throw AssertionError("timed out waiting for: $what")
    }

    private fun newSupervisor(
        scope: CoroutineScope,
        installer: DeskSupervisor.BundleInstaller,
        starter: FakeStarter,
        setupCalls: AtomicInteger,
        verifierCalls: AtomicInteger
    ): DeskSupervisor {
        val root = File(tmp.root, "desk-" + System.nanoTime())
        return DeskSupervisor(
            deskRoot = root,
            installer = installer,
            firstStartSetup = DeskSupervisor.FirstStartSetup { _, _ ->
                setupCalls.incrementAndGet()
                true
            },
            processStarter = starter,
            healthProbe = { true },
            setupVerifier = {
                verifierCalls.incrementAndGet()
                true
            },
            dataLinker = { _, _ -> },
            supervisorScope = scope,
            monitorDelayMs = 20,
            initialBackoffMs = 10,
            maxBackoffMs = 20,
            healthTimeoutMs = 1_000,
            healthPollMs = 5
        )
    }

    private fun okInstaller(root: File): DeskSupervisor.BundleInstaller =
        DeskSupervisor.BundleInstaller {
            File(root, "bundle").apply { mkdirs() }
        }

    @Test
    fun deadDeskIsRestartedAndSetupRunsExactlyOnce() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starter = FakeStarter()
        val setupCalls = AtomicInteger(0)
        val verifierCalls = AtomicInteger(0)
        val supervisor = newSupervisor(
            scope, okInstaller(tmp.root), starter, setupCalls, verifierCalls
        )
        try {
            supervisor.start()
            waitUntil("desk running") {
                starter.count() >= 1 &&
                    supervisor.state.value == DeskSupervisor.State.RUNNING
            }
            assertEquals(1, setupCalls.get())
            assertEquals(1, verifierCalls.get())

            // The desk process dies: the supervisor restarts it,
            // and the first start setup does NOT run again.
            starter.last().alive = false
            waitUntil("desk restarted") {
                starter.count() >= 2 &&
                    supervisor.state.value == DeskSupervisor.State.RUNNING
            }
            assertEquals(1, setupCalls.get())
            assertEquals(1, verifierCalls.get())
        } finally {
            supervisor.stop()
            scope.cancel()
        }
    }

    @Test
    fun failingBundleInstallReportsFailedAndNeverThrows() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starter = FakeStarter()
        val setupCalls = AtomicInteger(0)
        val verifierCalls = AtomicInteger(0)
        val supervisor = newSupervisor(
            scope,
            DeskSupervisor.BundleInstaller {
                throw IllegalStateException("bundle asset unreadable")
            },
            starter, setupCalls, verifierCalls
        )
        try {
            // The service's start path calls this and carries on:
            // the proof it was not taken down is that the lines
            // after the call run at all.
            supervisor.start()
            var serviceContinued = true
            assertTrue(serviceContinued)
            waitUntil("desk failed state reported") {
                supervisor.state.value == DeskSupervisor.State.FAILED
            }
            assertEquals(0, starter.count())
        } finally {
            supervisor.stop()
            scope.cancel()
        }
    }

    @Test
    fun unhealthyDeskReportsItsFailureInWords() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starter = FakeStarter()
        val root = File(tmp.root, "desk-" + System.nanoTime())
        val supervisor = DeskSupervisor(
            deskRoot = root,
            installer = okInstaller(root),
            firstStartSetup = DeskSupervisor.FirstStartSetup { _, _ -> true },
            processStarter = starter,
            healthProbe = { false },
            setupVerifier = { true },
            dataLinker = { _, _ -> },
            supervisorScope = scope,
            monitorDelayMs = 20,
            initialBackoffMs = 10,
            maxBackoffMs = 20,
            healthTimeoutMs = 200,
            healthPollMs = 5
        )
        try {
            supervisor.start()
            waitUntil("desk failed state reported") {
                supervisor.state.value == DeskSupervisor.State.FAILED
            }
            // The failure must travel in words, never as a bare
            // state: a silent desk failure is what left the
            // first desk builds blind on the real phone.
            assertEquals(
                "desk did not become healthy",
                supervisor.lastError.value
            )
        } finally {
            supervisor.stop()
            scope.cancel()
        }
    }

    @Test
    fun failingProcessStartReportsFailedAndNeverThrows() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starter = FakeStarter().apply { fail = true }
        val setupCalls = AtomicInteger(0)
        val verifierCalls = AtomicInteger(0)
        val supervisor = newSupervisor(
            scope, okInstaller(tmp.root), starter, setupCalls, verifierCalls
        )
        try {
            supervisor.start()
            waitUntil("desk failed state reported") {
                supervisor.state.value == DeskSupervisor.State.FAILED
            }
            // Setup never completed (no server ever came up), so
            // its marker was never written and a later retry runs
            // it again: exactly once applies to a setup that
            // actually landed, not to attempts that failed.
            assertEquals(0, verifierCalls.get())
        } finally {
            supervisor.stop()
            scope.cancel()
        }
    }

    @Test
    fun stopDestroysTheDeskProcessAndKeepsTheData() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starter = FakeStarter()
        val setupCalls = AtomicInteger(0)
        val verifierCalls = AtomicInteger(0)
        val supervisor = newSupervisor(
            scope, okInstaller(tmp.root), starter, setupCalls, verifierCalls
        )
        try {
            supervisor.start()
            waitUntil("desk running") {
                starter.count() >= 1 &&
                    supervisor.state.value == DeskSupervisor.State.RUNNING
            }
            supervisor.stop()
            assertEquals(DeskSupervisor.State.STOPPED, supervisor.state.value)
            assertTrue(starter.last().destroys.get() >= 1)
            assertTrue(supervisor.dataDir.exists())
        } finally {
            supervisor.stop()
            scope.cancel()
        }
    }

    @Test
    fun wedgedDeskIsRestartedByPeriodicHealth() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starter = FakeStarter()
        val healthy = java.util.concurrent.atomic.AtomicBoolean(true)
        val root = File(tmp.root, "desk-wedged-" + System.nanoTime())
        val supervisor = DeskSupervisor(
            deskRoot = root,
            installer = okInstaller(root),
            firstStartSetup = DeskSupervisor.FirstStartSetup { _, _ -> true },
            processStarter = starter,
            healthProbe = { healthy.get() },
            setupVerifier = { true },
            dataLinker = { _, _ -> },
            supervisorScope = scope,
            monitorDelayMs = 20,
            initialBackoffMs = 10,
            maxBackoffMs = 20,
            healthTimeoutMs = 1_000,
            healthPollMs = 5,
            healthEveryCycles = 1,
            healthFailureLimit = 3,
            stableRunMs = 60_000
        )
        try {
            supervisor.start()
            waitUntil("desk running") {
                starter.count() >= 1 &&
                    supervisor.state.value == DeskSupervisor.State.RUNNING
            }
            // Alive but wedged: health turns false while
            // the process stays alive. The periodic probe
            // must notice, move state truthfully and
            // restart the desk. The replacement starts
            // healthy again so the restart can land.
            healthy.set(false)
            waitUntil("wedged desk destroyed") {
                starter.last().destroys.get() >= 1
            }
            healthy.set(true)
            waitUntil("desk restarted after wedge") {
                starter.count() >= 2 &&
                    supervisor.state.value == DeskSupervisor.State.RUNNING
            }
        } finally {
            supervisor.stop()
            scope.cancel()
        }
    }

    @Test
    fun freshInstallWaitsForBootstrapInWordsThenStarts() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starter = FakeStarter()
        val setupCalls = AtomicInteger(0)
        val bootstrapReady =
            java.util.concurrent.atomic.AtomicBoolean(false)
        val root = File(tmp.root, "desk-fresh-" + System.nanoTime())
        val supervisor = DeskSupervisor(
            deskRoot = root,
            installer = okInstaller(root),
            firstStartSetup = DeskSupervisor.FirstStartSetup { _, _ ->
                setupCalls.incrementAndGet()
                true
            },
            processStarter = starter,
            healthProbe = { true },
            setupVerifier = { true },
            dataLinker = { _, _ -> },
            supervisorScope = scope,
            monitorDelayMs = 20,
            initialBackoffMs = 10,
            maxBackoffMs = 20,
            healthTimeoutMs = 1_000,
            healthPollMs = 5,
            firstStartPrerequisite = {
                if (bootstrapReady.get()) {
                    null
                } else {
                    "waiting for the built in Linux bootstrap " +
                        "to install before first desk setup"
                }
            }
        )
        try {
            supervisor.start()
            // The fresh phone race: the desk starts before the
            // bootstrap install lands. That is a named wait in
            // STARTING, never a FAILED desk, and neither setup
            // nor the server is attempted early.
            waitUntil("desk waiting in words") {
                supervisor.state.value ==
                    DeskSupervisor.State.STARTING &&
                    (supervisor.lastError.value ?: "")
                        .contains("waiting for the built in Linux")
            }
            assertEquals(0, setupCalls.get())
            assertEquals(0, starter.count())
            bootstrapReady.set(true)
            waitUntil("desk running after bootstrap") {
                starter.count() >= 1 &&
                    supervisor.state.value ==
                    DeskSupervisor.State.RUNNING
            }
            assertEquals(1, setupCalls.get())
        } finally {
            supervisor.stop()
            scope.cancel()
        }
    }

    @Test
    fun bundleUpgradeBacksUpDataAndReprovesSetup() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starter = FakeStarter()
        val setupCalls = AtomicInteger(0)
        val verifierCalls = AtomicInteger(0)
        val root = File(tmp.root, "desk-upgrade-" + System.nanoTime())
        // The previous bundle's proven desk: markers naming the
        // old bundle and live rows in pb_data.
        val dataDir = File(root, "pb_data").apply { mkdirs() }
        File(dataDir, "data.db").writeText("desk rows before upgrade")
        File(root, ".desk-setup-complete")
            .writeText("novabase-0.1.9-desk-v1\n")
        File(root, ".novabase-desk-migrated")
            .writeText("novabase-0.1.9-desk-v1\n")
        val supervisor = DeskSupervisor(
            deskRoot = root,
            installer = okInstaller(root),
            firstStartSetup = DeskSupervisor.FirstStartSetup { _, _ ->
                setupCalls.incrementAndGet()
                true
            },
            processStarter = starter,
            healthProbe = { true },
            setupVerifier = {
                verifierCalls.incrementAndGet()
                true
            },
            dataLinker = { _, _ -> },
            supervisorScope = scope,
            monitorDelayMs = 20,
            initialBackoffMs = 10,
            maxBackoffMs = 20,
            healthTimeoutMs = 1_000,
            healthPollMs = 5
        )
        try {
            supervisor.start()
            waitUntil("upgraded desk running") {
                starter.count() >= 1 &&
                    supervisor.state.value == DeskSupervisor.State.RUNNING
            }
            // No first start setup on an upgrade, the superuser
            // already exists, but the collection proof runs
            // again and only then do the markers advance.
            assertEquals(0, setupCalls.get())
            assertEquals(1, verifierCalls.get())
            assertEquals(
                AgtConfig.DESK_BUNDLE_VERSION,
                File(root, ".desk-setup-complete").readText().trim()
            )
            assertEquals(
                AgtConfig.DESK_BUNDLE_VERSION,
                File(root, ".novabase-desk-migrated").readText().trim()
            )
            // The pre upgrade rows stand copied aside, the
            // rollback road if the new bundle ever misbehaves.
            val backup = File(
                root,
                "pb_data.pre-" + AgtConfig.DESK_BUNDLE_VERSION + "-backup"
            )
            assertEquals(
                "desk rows before upgrade",
                File(backup, "data.db").readText()
            )
            // A restart on the proven bundle owes no new proof
            // and takes no second backup over the first.
            starter.last().alive = false
            waitUntil("upgraded desk restarted") {
                starter.count() >= 2 &&
                    supervisor.state.value == DeskSupervisor.State.RUNNING
            }
            assertEquals(1, verifierCalls.get())
        } finally {
            supervisor.stop()
            scope.cancel()
        }
    }

    @Test
    fun deskEnvironmentCarriesQuietProfile() {
        val env = DeskSupervisor.deskEnvironment()
        assertEquals("1", env["NOVABASE_ANDROID"])
        assertEquals("1", env["NOVABASE_QUIET"])
        assertEquals("1", env["GOMAXPROCS"])
        assertEquals(3, env.size)
    }

    private fun elfBytes(machine: Int): ByteArray {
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

    private fun bundleBytes(machine: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("novabase"))
            zip.write(elfBytes(machine))
            zip.closeEntry()
            zip.putNextEntry(java.util.zip.ZipEntry("start.sh"))
            zip.write("#!/bin/sh\n".toByteArray())
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun freshBundleExtractsExecutableAndRepairsExecBit() {
        val root = File(tmp.root, "desk-bundle-" + System.nanoTime())
        val bytes = bundleBytes(183)
        val installer = AssetDeskBundleInstaller(
            openBundle = { bytes.inputStream() },
            deskRoot = root,
            version = "test-v1",
            sha256 = sha256Hex(bytes)
        )
        val dir = installer.ensureBundle()
        val binary = File(dir, "novabase")
        assertTrue(binary.isFile)
        assertTrue(binary.canExecute())
        // A restored files tree can lose the exec bit while the
        // marker still reads installed: the next ensure repairs
        // it in place instead of failing the desk start.
        binary.setExecutable(false, false)
        assertTrue(!binary.canExecute())
        installer.ensureBundle()
        assertTrue(binary.canExecute())
    }

    @Test
    fun wrongArchitectureBundleIsRefusedInWords() {
        val root = File(tmp.root, "desk-wrong-" + System.nanoTime())
        val bytes = bundleBytes(62)
        val installer = AssetDeskBundleInstaller(
            openBundle = { bytes.inputStream() },
            deskRoot = root,
            version = "test-v1",
            sha256 = sha256Hex(bytes)
        )
        try {
            installer.ensureBundle()
            throw AssertionError("wrong architecture bundle installed")
        } catch (e: IllegalStateException) {
            assertTrue(
                (e.message ?: "").contains("not an AArch64 ELF")
            )
        }
    }

    @Test
    fun unsupportedDeskWaitsUnsupportedNeverFailed() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val root = File(tmp.root, "desk-unsupported-" + System.nanoTime())
        val installerCalls = AtomicInteger(0)
        val reason = "Waiting for the armv7 NovaBase desk pack " +
            "in this build."
        val supervisor = DeskSupervisor(
            deskRoot = root,
            installer = DeskSupervisor.BundleInstaller {
                installerCalls.incrementAndGet()
                root
            },
            firstStartSetup = DeskSupervisor.FirstStartSetup { _, _ -> true },
            processStarter = FakeStarter(),
            healthProbe = { true },
            setupVerifier = { true },
            dataLinker = { _, _ -> },
            supervisorScope = scope,
            unsupportedReason = { reason }
        )
        try {
            supervisor.start()
            assertEquals(
                DeskSupervisor.State.UNSUPPORTED,
                supervisor.state.value
            )
            assertEquals(reason, supervisor.detail.value)
            assertEquals(reason, supervisor.lastError.value)
            // No retry loop and no bundle touch while waiting.
            Thread.sleep(60)
            assertEquals(0, installerCalls.get())
            assertEquals(
                DeskSupervisor.State.UNSUPPORTED,
                supervisor.state.value
            )
        } finally {
            supervisor.stop()
            scope.cancel()
        }
    }

    @Test
    fun retryProfileFollowsRamTier() {
        val lite = DeskSupervisor.retryProfileForTier(RamTier.LITE)
        assertEquals(120_000L, lite.maxBackoffMs)
        assertTrue(lite.initialBackoffMs > 1_000L)
        assertTrue(lite.monitorDelayLitMs > 5_000L)
        assertTrue(lite.monitorDelayDarkMs > 180_000L)

        val small = DeskSupervisor.retryProfileForTier(RamTier.SMALL)
        assertEquals(60_000L, small.maxBackoffMs)

        // Full profile keeps the long standing shape.
        val full = DeskSupervisor.retryProfileForTier(RamTier.FULL)
        assertEquals(1_000L, full.initialBackoffMs)
        assertEquals(30_000L, full.maxBackoffMs)
        assertEquals(5_000L, full.monitorDelayLitMs)
        assertEquals(180_000L, full.monitorDelayDarkMs)
    }

    @Test
    fun armv7BundleWithPendingPinVerifiesElfMachine() {
        // The shipped armv7 pin is a real sha256 now. The
        // pending pin road stays covered by passing the
        // placeholder explicitly: installer claims no pin,
        // zip structure plus the novabase ELF machine for
        // armeabi-v7a carry it.
        assertTrue(
            AssetDeskBundleInstaller.isSha256Pin(
                AgtConfig.DESK_BUNDLE_ARMV7_SHA256
            )
        )
        assertTrue(
            !AssetDeskBundleInstaller.isSha256Pin("PENDING_CI_PIN")
        )
        assertTrue(
            AssetDeskBundleInstaller.isSha256Pin(
                AgtConfig.DESK_BUNDLE_SHA256
            )
        )
        val root = File(tmp.root, "desk-armv7-" + System.nanoTime())
        val bytes = bundleBytes(40)
        val installer = AssetDeskBundleInstaller(
            openBundle = { bytes.inputStream() },
            deskRoot = root,
            version = "test-armv7-v1",
            sha256 = "PENDING_CI_PIN",
            expectedElfMachine = 40,
            expectedElfName = "armeabi-v7a"
        )
        val dir = installer.ensureBundle()
        assertTrue(File(dir, "novabase").canExecute())
        // Second ensure trusts the marker and re-proves ELF.
        assertEquals(dir, installer.ensureBundle())
    }

    @Test
    fun armv7BundleWithArm64BinaryIsRefusedInWords() {
        val root = File(tmp.root, "desk-armv7-wrong-" + System.nanoTime())
        val bytes = bundleBytes(183)
        val installer = AssetDeskBundleInstaller(
            openBundle = { bytes.inputStream() },
            deskRoot = root,
            version = "test-armv7-v1",
            sha256 = "PENDING_CI_PIN",
            expectedElfMachine = 40,
            expectedElfName = "armeabi-v7a"
        )
        try {
            installer.ensureBundle()
            throw AssertionError("arm64 desk installed on armv7")
        } catch (e: IllegalStateException) {
            assertTrue(
                (e.message ?: "")
                    .contains("not an armeabi-v7a ELF")
            )
            assertTrue(
                (e.message ?: "").contains("wanted 40")
            )
        }
    }

    @Test
    fun pendingPinStillRefusesNonZipAndMissingNovabase() {
        val root = File(tmp.root, "desk-notzip-" + System.nanoTime())
        val notZip = AssetDeskBundleInstaller(
            openBundle = { "not a zip".byteInputStream() },
            deskRoot = root,
            version = "test-armv7-v1",
            sha256 = "PENDING_CI_PIN",
            expectedElfMachine = 40,
            expectedElfName = "armeabi-v7a"
        )
        try {
            notZip.ensureBundle()
            throw AssertionError("non zip desk bundle installed")
        } catch (e: IllegalStateException) {
            assertTrue(
                (e.message ?: "").contains("not a readable zip")
            )
        }

        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("start.sh"))
            zip.write("#!/bin/sh\n".toByteArray())
            zip.closeEntry()
        }
        val noBinary = AssetDeskBundleInstaller(
            openBundle = { out.toByteArray().inputStream() },
            deskRoot = File(tmp.root, "desk-nobin-" + System.nanoTime()),
            version = "test-armv7-v1",
            sha256 = "PENDING_CI_PIN",
            expectedElfMachine = 40,
            expectedElfName = "armeabi-v7a"
        )
        try {
            noBinary.ensureBundle()
            throw AssertionError("desk bundle without novabase installed")
        } catch (e: IllegalStateException) {
            assertTrue(
                (e.message ?: "").contains("novabase binary missing")
            )
        }
    }

    @Test
    fun realPinMismatchStillRefusesArmv7Bundle() {
        val root = File(tmp.root, "desk-armv7-pin-" + System.nanoTime())
        val bytes = bundleBytes(40)
        val installer = AssetDeskBundleInstaller(
            openBundle = { bytes.inputStream() },
            deskRoot = root,
            version = "test-armv7-v1",
            // A real shaped pin that is not this bundle pin.
            sha256 = "0".repeat(64),
            expectedElfMachine = 40,
            expectedElfName = "armeabi-v7a"
        )
        try {
            installer.ensureBundle()
            throw AssertionError("pin mismatched desk bundle installed")
        } catch (e: IllegalStateException) {
            assertTrue(
                (e.message ?: "").contains("checksum mismatch")
            )
        }
    }

    private fun secretStore(
        name: String,
        deviceId: String = "agt-1a2b3c4d",
        secret: String? = null
    ): Pair<File, DeskCredentialsStore> {
        val root = File(tmp.root, name + "-" + System.nanoTime())
            .apply { mkdirs() }
        if (secret != null) {
            File(root, ".superuser-secret").writeText(secret)
        }
        return root to DeskCredentialsStore(root) { deviceId }
    }

    @Test
    fun freshSecretMintsDeterministicDeviceEmailOnce() {
        val (root, store) = secretStore("desk-fresh-secret")
        val creds = store.ensure()
        // Node local, derived from the persisted device id,
        // and the same derivation every time it is asked.
        assertEquals("desk.agt.1a2b3c4d@agt.local", creds.email)
        assertEquals(
            creds.email,
            DeskCredentialsStore.deskEmailForDevice("agt-1a2b3c4d")
        )
        assertTrue(DeskCredentialsStore.isValidEmail(creds.email))
        // The existing generated password road: 32 random
        // bytes as hex, stored owner side in NB lines only.
        assertEquals(64, creds.password.length)
        assertTrue(creds.password.all { it in '0'..'9' || it in 'a'..'f' })
        val stored = File(root, ".superuser-secret").readText()
        assertEquals(
            "NB_EMAIL=${creds.email}\nNB_PASS=${creds.password}\n",
            stored
        )
        assertEquals(creds, store.load())
        // Idempotent: a second ensure, as a setup retry runs,
        // returns the same identity and rewrites nothing.
        assertEquals(creds, store.ensure())
        assertEquals(
            stored,
            File(root, ".superuser-secret").readText()
        )
    }

    @Test
    fun deskEmailFallsBackAndSanitises() {
        assertEquals(
            "desk@agt.local",
            DeskCredentialsStore.deskEmailForDevice("")
        )
        assertEquals(
            "desk@agt.local",
            DeskCredentialsStore.deskEmailForDevice("  --  ")
        )
        val folded = DeskCredentialsStore
            .deskEmailForDevice("AGT_9F8E 7D6C")
        assertEquals("desk.agt.9f8e.7d6c@agt.local", folded)
        assertTrue(DeskCredentialsStore.isValidEmail(folded))
        assertTrue(
            DeskCredentialsStore.isValidEmail("desk@agt.local")
        )
        assertTrue(!DeskCredentialsStore.isValidEmail(""))
        assertTrue(!DeskCredentialsStore.isValidEmail("desk@"))
        assertTrue(!DeskCredentialsStore.isValidEmail("not an email"))
    }

    @Test
    fun failedFreshSetupSecretIsPreservedExactlyOnRepair() {
        // The fresh phone state after the failed first setup:
        // a sound NB secret already minted, setup never landed.
        // Repair must upsert this identity, not mint a new one,
        // whatever device id derivation would say today.
        val secret = "NB_EMAIL=desk@agt.local\n" +
            "NB_PASS=0123456789abcdef0123456789abcdef\n"
        val (root, store) = secretStore(
            "desk-failed-secret", secret = secret
        )
        val creds = store.ensure()
        assertEquals("desk@agt.local", creds.email)
        assertEquals(
            "0123456789abcdef0123456789abcdef", creds.password
        )
        assertEquals(
            secret,
            File(root, ".superuser-secret").readText()
        )
        assertEquals(creds, store.ensure())
        assertEquals(
            secret,
            File(root, ".superuser-secret").readText()
        )
    }

    @Test
    fun legacySecretIsPreservedExactly() {
        // The upgraded phone shape: PB lines only. Load and
        // ensure read the same identity and rewrite nothing.
        val secret = "PB_EMAIL=desk@agt.local\n" +
            "PB_PASS=fedcba9876543210fedcba9876543210\n"
        val (root, store) = secretStore(
            "desk-legacy-secret", secret = secret
        )
        val creds = store.ensure()
        assertEquals("desk@agt.local", creds.email)
        assertEquals(
            "fedcba9876543210fedcba9876543210", creds.password
        )
        assertEquals(creds, store.load())
        assertEquals(
            secret,
            File(root, ".superuser-secret").readText()
        )
    }

    @Test
    fun blankNbLinesFallBackToLegacyIdentity() {
        val secret = "NB_EMAIL=\nNB_PASS=\n" +
            "PB_EMAIL=desk@agt.local\n" +
            "PB_PASS=aaaaaaaabbbbbbbbccccccccdddddddd\n"
        val (root, store) = secretStore(
            "desk-blank-nb-secret", secret = secret
        )
        val creds = store.ensure()
        assertEquals("desk@agt.local", creds.email)
        assertEquals(
            "aaaaaaaabbbbbbbbccccccccdddddddd", creds.password
        )
        // The shell expansion picks the same identity from
        // this file, so repair leaves the file alone.
        assertEquals(
            secret,
            File(root, ".superuser-secret").readText()
        )
    }

    @Test
    fun unsoundEmailRepairsAroundPreservedPassword() {
        val secret = "NB_EMAIL=not-an-email\n" +
            "NB_PASS=11112222333344445555666677778888\n"
        val (root, store) = secretStore(
            "desk-bad-email-secret", secret = secret
        )
        val creds = store.ensure()
        assertEquals("desk.agt.1a2b3c4d@agt.local", creds.email)
        assertEquals(
            "11112222333344445555666677778888", creds.password
        )
        assertEquals(creds, store.load())
        // Repaired once, then stable: the next ensure is a
        // no write return of the same identity.
        val repaired = File(root, ".superuser-secret").readText()
        assertEquals(creds, store.ensure())
        assertEquals(
            repaired,
            File(root, ".superuser-secret").readText()
        )
    }

    @Test
    fun validEmailSurvivesMissingPassword() {
        val secret = "NB_EMAIL=owner.desk@agt.local\n"
        val (root, store) = secretStore(
            "desk-no-pass-secret", secret = secret
        )
        val creds = store.ensure()
        assertEquals("owner.desk@agt.local", creds.email)
        assertEquals(64, creds.password.length)
        assertEquals(creds, store.load())
        assertEquals(creds, store.ensure())
        assertTrue(
            File(root, ".superuser-secret").readText()
                .startsWith("NB_EMAIL=owner.desk@agt.local\n")
        )
    }

    @Test
    fun invalidNbLineDoesNotShadowValidLegacyIdentity() {
        // The shell would pick the invalid NB line, so repair
        // normalises the file around the valid legacy identity
        // and its password instead of minting over either.
        val secret = "NB_EMAIL=broken\n" +
            "PB_EMAIL=desk@agt.local\n" +
            "PB_PASS=99998888777766665555444433332222\n"
        val (root, store) = secretStore(
            "desk-shadowed-secret", secret = secret
        )
        val creds = store.ensure()
        assertEquals("desk@agt.local", creds.email)
        assertEquals(
            "99998888777766665555444433332222", creds.password
        )
        assertEquals(
            "NB_EMAIL=desk@agt.local\n" +
                "NB_PASS=99998888777766665555444433332222\n",
            File(root, ".superuser-secret").readText()
        )
        assertEquals(creds, store.ensure())
    }

    @Test
    fun superuserUpsertReadsFreshLegacyAndMixedSecrets() {
        // The root regression, run through a real shell with a
        // stand in binary capturing its arguments: the fresh
        // NB only secret is the shape that expanded to an empty
        // email before, and every shape must now hand the CLI
        // the stored email, the stored password and the data
        // dir, in that order.
        val shapes = listOf(
            Triple(
                "NB_EMAIL=desk.agt.1a2b3c4d@agt.local\n" +
                    "NB_PASS=freshpassfreshpass\n",
                "desk.agt.1a2b3c4d@agt.local",
                "freshpassfreshpass"
            ),
            Triple(
                "PB_EMAIL=desk@agt.local\n" +
                    "PB_PASS=legacypasslegacypass\n",
                "desk@agt.local",
                "legacypasslegacypass"
            ),
            Triple(
                "NB_EMAIL=\nNB_PASS=\n" +
                    "PB_EMAIL=desk@agt.local\n" +
                    "PB_PASS=legacypasslegacypass\n",
                "desk@agt.local",
                "legacypasslegacypass"
            ),
            Triple(
                "NB_EMAIL=desk.agt.1a2b3c4d@agt.local\n" +
                    "PB_PASS=legacypasslegacypass\n",
                "desk.agt.1a2b3c4d@agt.local",
                "legacypasslegacypass"
            )
        )
        for ((secret, email, password) in shapes) {
            val dir = File(
                tmp.root, "desk-upsert-" + System.nanoTime()
            ).apply { mkdirs() }
            val secretFile = File(dir, ".superuser-secret")
                .apply { writeText(secret) }
            val capture = File(dir, "args.txt")
            val bin = File(dir, "novabase").apply {
                writeText(
                    "#!/bin/sh\n" +
                        "printf '%s\\n' \"\$@\" > '" +
                        capture.absolutePath + "'\n"
                )
                setExecutable(true)
            }
            val dataDir = File(dir, "pb_data")
            val builder = ProcessBuilder(
                "/bin/sh", "-c",
                NativeDeskFirstStartSetup.UPSERT_COMMAND
            )
            // Hermetic, as the production one shot shell is:
            // no inherited NB or PB value may stand in for a
            // line the secret file does not carry.
            builder.environment().remove("NB_EMAIL")
            builder.environment().remove("NB_PASS")
            builder.environment().remove("PB_EMAIL")
            builder.environment().remove("PB_PASS")
            builder.environment()["DESK_SECRET_FILE"] =
                secretFile.absolutePath
            builder.environment()["DESK_BIN"] = bin.absolutePath
            builder.environment()["DESK_DATA_DIR"] =
                dataDir.absolutePath
            val proc = builder.start()
            assertEquals(0, proc.waitFor())
            assertEquals(
                listOf(
                    "superuser", "upsert", email, password,
                    "--dir=" + dataDir.absolutePath
                ),
                capture.readLines()
            )
        }
    }

    @Test
    fun failedSetupReportsExactStateThenRepairsInPlace() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starter = FakeStarter()
        val setupCalls = AtomicInteger(0)
        val setupFails =
            java.util.concurrent.atomic.AtomicBoolean(true)
        val root = File(tmp.root, "desk-repair-" + System.nanoTime())
        // The failed fresh desk as found: data the failed
        // attempt already created, a sound stored secret, and
        // no setup marker. Repair keeps all of it.
        val dataDir = File(root, "pb_data").apply { mkdirs() }
        File(dataDir, "data.db").writeText("failed desk rows")
        val secret = "NB_EMAIL=desk@agt.local\n" +
            "NB_PASS=0123456789abcdef0123456789abcdef\n"
        File(root, ".superuser-secret").writeText(secret)
        val failure = "desk first start setup failed (exit 1): " +
            "missing or invalid email address"
        val supervisor = DeskSupervisor(
            deskRoot = root,
            installer = okInstaller(root),
            firstStartSetup = DeskSupervisor.FirstStartSetup { _, _ ->
                setupCalls.incrementAndGet()
                if (setupFails.get()) {
                    throw IllegalStateException(failure)
                }
                true
            },
            processStarter = starter,
            healthProbe = { true },
            setupVerifier = { true },
            dataLinker = { _, _ -> },
            supervisorScope = scope,
            monitorDelayMs = 20,
            initialBackoffMs = 200,
            maxBackoffMs = 200,
            healthTimeoutMs = 1_000,
            healthPollMs = 5
        )
        try {
            supervisor.start()
            // Exact health state while setup cannot land:
            // FAILED, the failure in words, no marker, and
            // neither data nor secret touched by the retries.
            waitUntil("desk failed with exact detail") {
                supervisor.state.value ==
                    DeskSupervisor.State.FAILED &&
                    supervisor.lastError.value == failure
            }
            assertTrue(
                !File(root, ".desk-setup-complete").exists()
            )
            assertEquals(
                "failed desk rows",
                File(dataDir, "data.db").readText()
            )
            assertEquals(
                secret,
                File(root, ".superuser-secret").readText()
            )
            setupFails.set(false)
            waitUntil("desk repaired and running") {
                starter.count() >= 1 &&
                    supervisor.state.value ==
                    DeskSupervisor.State.RUNNING
            }
            // Running means the detail cleared, the marker
            // landed at this bundle, and identity and data
            // survived the repair exactly.
            assertEquals(null, supervisor.lastError.value)
            assertEquals(
                AgtConfig.DESK_BUNDLE_VERSION,
                File(root, ".desk-setup-complete")
                    .readText().trim()
            )
            assertTrue(setupCalls.get() >= 2)
            assertEquals(
                "failed desk rows",
                File(dataDir, "data.db").readText()
            )
            assertEquals(
                secret,
                File(root, ".superuser-secret").readText()
            )
        } finally {
            supervisor.stop()
            scope.cancel()
        }
    }

    @Test
    fun provenDeskNeverRerunsSetupOrTouchesSecret() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val starter = FakeStarter()
        val setupCalls = AtomicInteger(0)
        val verifierCalls = AtomicInteger(0)
        val root = File(tmp.root, "desk-proven-" + System.nanoTime())
        val dataDir = File(root, "pb_data").apply { mkdirs() }
        File(dataDir, "data.db").writeText("proven desk rows")
        File(root, ".desk-setup-complete")
            .writeText(AgtConfig.DESK_BUNDLE_VERSION + "\n")
        File(root, ".novabase-desk-migrated")
            .writeText(AgtConfig.DESK_BUNDLE_VERSION + "\n")
        val secret = "PB_EMAIL=desk@agt.local\n" +
            "PB_PASS=fedcba9876543210fedcba9876543210\n"
        File(root, ".superuser-secret").writeText(secret)
        val supervisor = DeskSupervisor(
            deskRoot = root,
            installer = okInstaller(root),
            firstStartSetup = DeskSupervisor.FirstStartSetup { _, _ ->
                setupCalls.incrementAndGet()
                true
            },
            processStarter = starter,
            healthProbe = { true },
            setupVerifier = {
                verifierCalls.incrementAndGet()
                true
            },
            dataLinker = { _, _ -> },
            supervisorScope = scope,
            monitorDelayMs = 20,
            initialBackoffMs = 10,
            maxBackoffMs = 20,
            healthTimeoutMs = 1_000,
            healthPollMs = 5
        )
        try {
            supervisor.start()
            waitUntil("proven desk running") {
                starter.count() >= 1 &&
                    supervisor.state.value ==
                    DeskSupervisor.State.RUNNING
            }
            Thread.sleep(60)
            // The existing desk road in full: no setup, no
            // reproof, secret and rows byte for byte as found.
            assertEquals(0, setupCalls.get())
            assertEquals(0, verifierCalls.get())
            assertEquals(null, supervisor.lastError.value)
            assertEquals(
                secret,
                File(root, ".superuser-secret").readText()
            )
            assertEquals(
                "proven desk rows",
                File(dataDir, "data.db").readText()
            )
        } finally {
            supervisor.stop()
            scope.cancel()
        }
    }
}
