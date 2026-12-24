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
}
