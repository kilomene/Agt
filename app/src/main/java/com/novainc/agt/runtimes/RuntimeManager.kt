package com.novainc.agt.runtimes

import com.novainc.agt.installs.InstallProgress
import com.novainc.agt.installs.InstallProgressSink
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Runtime provisioning (deploy platform, item 13): the engine
 * that installs and manages the runtimes deployments need, so a
 * project whose language the bootstrap does not carry is no
 * longer stuck. RuntimeDetector names the runtime a project
 * needs; this manager is how the host comes to have it.
 *
 * The mechanism is the add-on system's, because it is the
 * proven one on this host: a payload arrives per install as a
 * URL plus its sha256 pin through the signed job plane, the pin
 * is the trust (the URL is transport only), the download is
 * hashed as it streams and the pin is checked BEFORE anything
 * is unpacked, and a failed check installs nothing. There is
 * deliberately no built-in registry of download addresses: a
 * payload is adopted one runtime at a time by the main agent
 * supplying its URL and pin, and each payload earns its place
 * by answering its version probe on this host's native layer.
 *
 * Layout, all under the app's files directory and deliberately
 * OUTSIDE the bootstrap prefix (files/usr), for the add-on
 * system's reason: a bootstrap reinstall deletes the prefix
 * whole, and provisioned runtimes must survive it:
 *   files/runtimes/<name>/      one directory per runtime, the
 *                               payload tree as unpacked (its
 *                               bin/ and lib/ at the tree root)
 *   files/runtimes/registry.json  the records (RuntimeRecords)
 *   files/runtimes/.staging/    downloads, unpack and swap
 *                               scratch; never scanned as a
 *                               runtime (NativeLinux joins only
 *                               catalog names into the path)
 * NativeLinux.environment() puts every installed runtime's bin
 * on PATH and its lib on LD_LIBRARY_PATH, so the console,
 * deployments and command jobs reach a provisioned runtime by
 * its bare name with no extra wiring.
 *
 * Install is staged and gated, so a bad payload can never cost
 * a working runtime: fetch and verify the pin, unpack into
 * staging, probe the STAGED tree through the native layer, and
 * only when the probe answers swap the staged tree into place
 * and write the record. Any failure before the swap leaves the
 * previous install, files and record alike, exactly as it was.
 * The record's version is the probe's own answer, never a
 * version string the payload claimed for itself.
 *
 * The seams are lambdas so the whole engine runs in JVM unit
 * tests: [runner] executes one command line through the native
 * layer with extra environment over the base environment
 * [baseEnv] supplies (in production, NativeLinux.runOneShot
 * over NativeLinux.environment), and [fetch] downloads a URL to
 * a file and returns the sha256 of what landed (in production,
 * RuntimeDownloads.fetch). No Android types appear here.
 */
class RuntimeManager(
    private val rootDir: File,
    private val runner: (command: String, extraEnv: Map<String, String>) -> ProbeResult,
    private val fetch: (url: String, dest: File) -> String,
    private val baseEnv: () -> Map<String, String>,
    /** Installation progress (deploy platform, item 20): the
     * sink installs report their stages into, or null when no
     * progress store is wired. Observational only: an install
     * behaves identically either way, and the fetch seam
     * reports no byte counts, so a runtime install's percent
     * is its step percent alone, never an invented byte one. */
    private val progress: InstallProgressSink? = null,
    /** The expanded size cap unpack() enforces, in bytes. A
     * constructor seam only so unit tests can hold the cap
     * down to fixture sizes; production always takes the
     * default, [MAX_EXPANDED_BYTES]. */
    private val maxExpandedBytes: Long = MAX_EXPANDED_BYTES
) {

    /** One probe's outcome: the process exit code and its
     * combined output (a version answer may ride either stream:
     * older java prints its version to stderr). */
    data class ProbeResult(val exitCode: Int, val output: String)

    companion object {
        /**
         * The most bytes a payload zip may expand to during
         * unpack, counted as the bytes land. The download cap
         * in [RuntimeDownloads] bounds the COMPRESSED payload
         * at 1 GiB; a zip's expanded size is a different number
         * and was unbounded, so a small signed payload could
         * expand without limit into staging (a zip bomb costs
         * the phone its storage). Twice the download cap is
         * room for every honest runtime tree, whose libraries
         * compress well, and a hard stop for anything else.
         */
        const val MAX_EXPANDED_BYTES: Long = 2_147_483_648L
    }

    private val registryFile: File = File(rootDir, "registry.json")
    private val stagingDir: File = File(rootDir, ".staging")
    private val lock = Any()

    /** The registry, read fresh from disk on every call (the
     * add-on registry's rule): a cached copy would answer with
     * yesterday's list. */
    fun list(): List<InstalledRuntime> = synchronized(lock) { readRegistry() }

    private fun readRegistry(): List<InstalledRuntime> {
        val text = try {
            if (registryFile.exists()) registryFile.readText() else ""
        } catch (e: Exception) {
            ""
        }
        return RuntimeRecords.parseRegistry(text)
    }

    private fun writeRegistry(list: List<InstalledRuntime>) {
        rootDir.mkdirs()
        val text = RuntimeRecords.registryToJson(list)
        val tmp = File(rootDir, "registry.json.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(registryFile)) {
            registryFile.writeText(text)
            tmp.delete()
        }
    }

    /** One runtime's install directory. Callers pass catalog
     * names only; the name is validated before any path is
     * built from it, here and at every public door. */
    fun runtimeDir(name: String): File {
        require(RuntimeCatalog.isKnown(name)) { "unknown runtime: $name" }
        return File(rootDir, name)
    }

    /**
     * Is this runtime present and runnable on the native layer
     * path right now: its tree is on disk with the probe binary
     * in place, and the binary answers its version probe
     * through the native layer. The registry alone never makes
     * a runtime present: presence is a probe, not paperwork.
     */
    fun isPresent(name: String): Boolean = probeInstalled(name) != null

    /**
     * The version the installed runtime answers with, probed
     * live, or null when the runtime is absent, its probe
     * binary is missing, or the probe does not answer. The
     * probe runs the binary by its bare name through a PATH
     * composed of this runtime's bin ahead of the native
     * layer's own path, with its lib ahead of the native
     * layer's library path: the same resolution a deployment
     * process gets from NativeLinux.environment().
     */
    fun probeInstalled(name: String): String? {
        val probe = RuntimeCatalog.probeFor(name) ?: return null
        val dir = File(rootDir, name)
        if (!File(File(dir, "bin"), probe.binary).isFile) return null
        return probeTree(dir, probe)
    }

    /** Probe one unpacked tree (an installed runtime, or a
     * staged one on its way in): the version string it answers,
     * or null when it does not answer. */
    private fun probeTree(tree: File, probe: RuntimeCatalog.Probe): String? {
        val binDir = File(tree, "bin")
        if (!File(binDir, probe.binary).isFile) return null
        val base = baseEnv()
        val extra = LinkedHashMap<String, String>()
        extra["PATH"] = binDir.absolutePath +
            (base["PATH"]?.takeIf { it.isNotEmpty() }?.let { ":$it" } ?: "")
        val libDir = File(tree, "lib")
        if (libDir.isDirectory) {
            extra["LD_LIBRARY_PATH"] = libDir.absolutePath +
                (base["LD_LIBRARY_PATH"]?.takeIf { it.isNotEmpty() }
                    ?.let { ":$it" } ?: "")
        }
        val result = try {
            runner(probe.command(), extra)
        } catch (e: Exception) {
            return null
        }
        if (result.exitCode != 0) return null
        return RuntimeCatalog.parseVersion(result.output).ifEmpty { null }
    }

    /**
     * Install one runtime from a payload: fetch [url] verifying
     * it against the [sha256] pin before anything is unpacked,
     * unpack into staging, probe the staged tree, and only then
     * swap it into place and record the install. Reinstalling
     * over an existing runtime replaces it under exactly the
     * same gate: the new tree is fully verified and probed
     * before the old one is touched, and a failure anywhere
     * before the swap leaves the old runtime, files and record,
     * untouched. Throws IllegalStateException with the refusal
     * reason on any failure; nothing is installed in that case.
     */
    fun install(
        name: String,
        url: String,
        sha256: String,
        installedBy: String
    ): InstalledRuntime {
        if (!RuntimeCatalog.isKnown(name)) {
            throw IllegalStateException("unknown runtime: $name")
        }
        if (url.isBlank()) throw IllegalStateException("runtime payload url missing")
        if (sha256.isBlank()) throw IllegalStateException("runtime payload sha256 missing")
        val probe = RuntimeCatalog.probeFor(name)!!
        // Progress (item 20): the record opens once the
        // request itself is valid, under this path's declared
        // stages. The stage variable tracks where the install
        // stands so the catch records a failure at its stage;
        // every failure still propagates exactly as before.
        val pid = progress?.begin(
            InstallProgress.KIND_RUNTIME, name, name,
            InstallProgress.RUNTIME_STAGES, installedBy
        ) ?: ""
        var stage = "download"
        try {
            synchronized(lock) {
            rootDir.mkdirs()
            stagingDir.mkdirs()
            val scratch = File(stagingDir, "$name.zip")
            val stageTree = File(stagingDir, name)
            val backupTree = File(stagingDir, "$name.old")
            try {
                progress?.stageStart(pid, "download")
                // The pin is checked against what actually
                // landed, before a single entry is unpacked:
                // a swapped or corrupted download fails here in
                // the open (the add-on door's discipline).
                val landed = try {
                    fetch(url, scratch)
                } catch (e: Exception) {
                    throw IllegalStateException(
                        "runtime payload download failed: ${e.message}"
                    )
                }
                progress?.stageDone(pid, "download")
                stage = "verify"
                progress?.stageStart(pid, "verify")
                if (!landed.equals(sha256.trim(), ignoreCase = true)) {
                    throw IllegalStateException(
                        "sha256 mismatch: the payload does not match the pin"
                    )
                }
                progress?.stageDone(pid, "verify")
                stage = "unpack"
                progress?.stageStart(pid, "unpack")
                stageTree.deleteRecursively()
                try {
                    unpack(scratch, stageTree)
                } catch (e: Exception) {
                    throw IllegalStateException(
                        "runtime payload did not unpack: ${e.message}"
                    )
                }
                if (!File(File(stageTree, "bin"), probe.binary).isFile) {
                    throw IllegalStateException(
                        "payload has no bin/${probe.binary}: " +
                            "not a $name runtime payload"
                    )
                }
                progress?.stageDone(pid, "unpack")
                stage = "probe"
                progress?.stageStart(pid, "probe")
                // The gate the whole install turns on: the
                // staged tree must answer its version probe
                // through the native layer before it may call
                // itself installed, and the answer is the
                // version the record will carry.
                val version = probeTree(stageTree, probe)
                    ?: throw IllegalStateException(
                        "the $name payload did not answer its version probe"
                    )
                progress?.stageDone(pid, "probe")
                stage = "place"
                progress?.stageStart(pid, "place")
                // Swap: the old tree steps aside, the staged
                // tree takes its place, and only a landed swap
                // earns the registry record. A failed swap puts
                // the old tree back before the failure
                // propagates.
                val target = File(rootDir, name)
                backupTree.deleteRecursively()
                var backedUp = false
                try {
                    if (target.exists()) {
                        if (!target.renameTo(backupTree)) {
                            target.copyRecursively(backupTree, overwrite = true)
                            target.deleteRecursively()
                        }
                        backedUp = true
                    }
                    if (!stageTree.renameTo(target)) {
                        stageTree.copyRecursively(target, overwrite = true)
                        stageTree.deleteRecursively()
                    }
                } catch (e: Exception) {
                    if (backedUp && backupTree.exists()) {
                        target.deleteRecursively()
                        backupTree.renameTo(target)
                    }
                    throw IllegalStateException(
                        "runtime install swap failed: ${e.message}"
                    )
                }
                backupTree.deleteRecursively()
                val record = InstalledRuntime(
                    name = name,
                    version = version,
                    sourceUrl = url,
                    sha256 = sha256.trim().lowercase(),
                    installedAt = System.currentTimeMillis(),
                    installedBy = installedBy
                )
                writeRegistry(readRegistry().filter { it.name != name } + record)
                progress?.stageDone(pid, "place")
                progress?.finish(pid)
                return record
            } finally {
                scratch.delete()
                stageTree.deleteRecursively()
                backupTree.deleteRecursively()
            }
            }
        } catch (e: Exception) {
            progress?.fail(pid, stage, e.message ?: "runtime install failed")
            throw e
        }
    }

    /**
     * Unpack one payload zip into [dest] with the bootstrap
     * installer's discipline: no entry may escape the tree,
     * SYMLINKS.txt carries the links a zip cannot store, and
     * bin/ and lib/ files get their exec bits. The payload's
     * root is the runtime tree's root: bin/<binary> must sit at
     * the top, which install() checks before probing.
     *
     * The expanded size is capped at [maxExpandedBytes],
     * counted as the bytes actually land (SYMLINKS.txt counts
     * too): the download cap bounds the compressed payload,
     * but only this counter bounds what it expands INTO, and
     * an entry whose zip header declares a size past the cap
     * on its own is refused before a byte of it is written.
     * The refusal is an IllegalStateException like every other
     * unpack failure, so install() wraps it the same way and
     * its finally block clears the staging scratch, leaving
     * any previous install untouched.
     */
    private fun unpack(zipFile: File, dest: File) {
        dest.mkdirs()
        val symlinks = mutableListOf<Pair<String, String>>()
        var expandedBytes = 0L
        fun countChunk(n: Int, entryName: String) {
            if (expandedBytes + n > maxExpandedBytes) {
                throw IllegalStateException(
                    "payload expanded past the size limit of " +
                        "$maxExpandedBytes bytes at entry $entryName"
                )
            }
            expandedBytes += n
        }
        ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
            val buffer = ByteArray(8192)
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "SYMLINKS.txt") {
                    val collected = java.io.ByteArrayOutputStream()
                    while (true) {
                        val n = zip.read(buffer)
                        if (n < 0) break
                        countChunk(n, entry.name)
                        collected.write(buffer, 0, n)
                    }
                    val text = collected.toByteArray()
                        .toString(Charsets.UTF_8)
                    symlinks += RuntimeRecords.parseSymlinks(text)
                } else if (entry.isDirectory) {
                    File(dest, entry.name).mkdirs()
                } else {
                    if (entry.size > maxExpandedBytes) {
                        throw IllegalStateException(
                            "payload entry ${entry.name} declares " +
                                "${entry.size} bytes, past the expanded " +
                                "size limit of $maxExpandedBytes bytes"
                        )
                    }
                    val target = File(dest, entry.name)
                    check(target.canonicalPath.startsWith(dest.canonicalPath)) {
                        "payload entry escapes the runtime directory: ${entry.name}"
                    }
                    target.parentFile?.mkdirs()
                    target.outputStream().use { out ->
                        while (true) {
                            val n = zip.read(buffer)
                            if (n < 0) break
                            countChunk(n, entry.name)
                            out.write(buffer, 0, n)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
        for ((linkTarget, linkPath) in symlinks) {
            val link = File(dest, linkPath)
            if (!link.canonicalPath.startsWith(dest.canonicalPath)) continue
            link.parentFile?.mkdirs()
            try {
                Files.createSymbolicLink(
                    link.toPath(), java.nio.file.Paths.get(linkTarget)
                )
            } catch (e: Exception) { }
        }
        dest.walkTopDown().forEach { f ->
            if (f.isFile) {
                val rel = f.relativeTo(dest).path
                if (rel.startsWith("bin/") || rel.startsWith("lib/")) {
                    try {
                        f.setExecutable(true, false)
                        f.setReadable(true, false)
                    } catch (e: Exception) { }
                }
            }
        }
    }

    /**
     * Remove one runtime whole: its directory and its registry
     * record, plus any staging scratch a crashed install left
     * under its name. A name with no record and no directory is
     * refused (false), never silently succeeded; a name outside
     * the catalog is refused the same way, so no path is ever
     * built from an unvalidated name.
     */
    fun remove(name: String): Boolean {
        if (!RuntimeCatalog.isKnown(name)) return false
        synchronized(lock) {
            val records = readRegistry()
            val dir = File(rootDir, name)
            File(stagingDir, name).deleteRecursively()
            File(stagingDir, "$name.old").deleteRecursively()
            File(stagingDir, "$name.zip").delete()
            if (records.none { it.name == name } && !dir.isDirectory) return false
            dir.deleteRecursively()
            writeRegistry(records.filter { it.name != name })
            return true
        }
    }
}

/**
 * The production fetch for RuntimeManager: stream a payload URL
 * to a file, hashing as it lands, and return the sha256 hex of
 * what arrived. The manager compares the return against the
 * signed pin before anything is unpacked, so this function
 * never judges trustworthiness itself; it only refuses
 * transport failures and payloads past the size cap. The
 * add-on download's shape, kept so both payload doors behave
 * alike.
 */
object RuntimeDownloads {

    /** The largest payload the install door will fetch: the
     * add-on package cap, generous for a language runtime,
     * small enough that a wrong URL cannot fill the phone. */
    const val MAX_PAYLOAD_BYTES: Long = 1_073_741_824L

    fun fetch(url: String, dest: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 30_000
        conn.readTimeout = 180_000
        conn.instanceFollowRedirects = true
        conn.connect()
        if (conn.responseCode !in 200..299) {
            throw IllegalStateException("download failed: HTTP ${conn.responseCode}")
        }
        var total = 0L
        conn.inputStream.use { input ->
            dest.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                    out.write(buf, 0, n)
                    total += n
                    if (total > MAX_PAYLOAD_BYTES) {
                        throw IllegalStateException("runtime payload too large")
                    }
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
