package com.novainc.agt.runtimes

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * Runtime provisioning (deploy platform, item 13): the pure
 * rules of the runtimes record: which runtimes this host knows
 * how to provision, how each one answers a version probe, and
 * how the registry file reads and writes. No Android, no
 * filesystem: RuntimeManager owns the disk and the processes,
 * this object owns the format and the vocabulary, and the unit
 * tests exercise the exact code the manager depends on.
 *
 * The vocabulary is RuntimeDetector's: the detector names the
 * runtime a project needs (node, bun, deno, python, go, php,
 * ruby, rust, java) and this catalog is what the host can hold
 * for those names. A name outside the catalog is not a runtime
 * this host provisions, and every door refuses it.
 *
 * One registry record per installed runtime lives in
 * files/runtimes/registry.json, in the add-on registry's shape:
 * {"runtimes": [ <record>, ... ]}. A record carries the name,
 * the version AS PROBED on this host at install time (never a
 * version the payload merely claimed), where the payload came
 * from, the sha256 pin it verified against, when it landed and
 * whose verified signature installed it. The registry is the
 * state a timeline reads; the live presence of a runtime is
 * always the manager's probe, never the record alone.
 */
data class InstalledRuntime(
    val name: String,
    val version: String,
    val sourceUrl: String,
    val sha256: String,
    val installedAt: Long,
    val installedBy: String
)

object RuntimeCatalog {

    /** How one runtime answers "what version are you": the
     * binary name a payload must place under its bin/ and the
     * arguments of its version call. The output's first line is
     * the version string the record carries. */
    data class Probe(val binary: String, val args: List<String>) {
        /** The probe as one shell command line. The binary is a
         * bare name on purpose: it resolves through the PATH the
         * manager composes (the runtime's own bin first), which
         * is what "runnable on the native layer path" means. */
        fun command(): String =
            (listOf(binary) + args).joinToString(" ")
    }

    private val PROBES: Map<String, Probe> = linkedMapOf(
        "node" to Probe("node", listOf("--version")),
        "bun" to Probe("bun", listOf("--version")),
        "deno" to Probe("deno", listOf("--version")),
        // The Python ecosystem's binary is python3 (the
        // bootstrap's own interpreter carries the same name);
        // the runtime NAME stays "python", RuntimeDetector's
        // word for it.
        "python" to Probe("python3", listOf("--version")),
        "go" to Probe("go", listOf("version")),
        "php" to Probe("php", listOf("--version")),
        "ruby" to Probe("ruby", listOf("--version")),
        // Rust's version answer comes from the compiler binary;
        // cargo rides the same payload.
        "rust" to Probe("rustc", listOf("--version")),
        "java" to Probe("java", listOf("--version"))
    )

    /** Every runtime name this host can provision, in the
     * catalog's stable order. */
    val NAMES: List<String> = PROBES.keys.toList()

    /** True when [name] is a runtime this host provisions. The
     * name is also a directory name under files/runtimes, so
     * this closed vocabulary is the path discipline too: no
     * name outside it ever becomes a path. */
    fun isKnown(name: String): Boolean = PROBES.containsKey(name)

    /** The version probe for one runtime, or null for a name
     * outside the catalog. */
    fun probeFor(name: String): Probe? = PROBES[name]

    /**
     * The version string in a probe's output: its first
     * non-blank line, trimmed and bounded. A probe that printed
     * nothing usable yields an empty string, which every caller
     * treats as no answer. (Go prints "go version go1.22.0 ...",
     * PHP a long banner whose first line carries the version:
     * the first line is the honest common shape.)
     */
    fun parseVersion(output: String): String {
        for (line in output.lines()) {
            val t = line.trim()
            if (t.isNotEmpty()) return t.take(MAX_VERSION_CHARS)
        }
        return ""
    }

    private const val MAX_VERSION_CHARS = 120
}

object RuntimeRecords {

    /** One record as JSON: the stored fields only. Live
     * presence is never a stored field: the record says what
     * was proven at install, and a listing that wants presence
     * adds it from the manager's probe at that moment, so a
     * runtime whose files were lost never coasts on its
     * paperwork. */
    fun recordToJson(rec: InstalledRuntime): JsonObject {
        val obj = JsonObject()
        obj.addProperty("name", rec.name)
        obj.addProperty("version", rec.version)
        obj.addProperty("sourceUrl", rec.sourceUrl)
        obj.addProperty("sha256", rec.sha256)
        obj.addProperty("installedAt", rec.installedAt)
        obj.addProperty("installedBy", rec.installedBy)
        return obj
    }

    /** The registry file's full text for a set of records. */
    fun registryToJson(list: List<InstalledRuntime>): String {
        val arr = JsonArray()
        for (rec in list) arr.add(recordToJson(rec))
        val root = JsonObject()
        root.add("runtimes", arr)
        return Gson().toJson(root)
    }

    /**
     * Read a registry file's text. A missing, empty, or damaged
     * registry reads as no runtimes installed: the registry is a
     * listing, never a lock, and a torn read must not wedge the
     * system (the add-on registry's rule, kept). Records that
     * would not validate are skipped, so one bad record cannot
     * hide the rest: the name must be in the catalog and the
     * version and pin must be present, because a record without
     * them could not have come from a verified install.
     */
    fun parseRegistry(text: String): List<InstalledRuntime> {
        if (text.isBlank()) return emptyList()
        val root = try {
            Gson().fromJson(text, JsonObject::class.java)
        } catch (e: Exception) {
            return emptyList()
        } ?: return emptyList()
        val arr = root.get("runtimes")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return emptyList()
        val out = mutableListOf<InstalledRuntime>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            val name = str(obj, "name")
            val version = str(obj, "version")
            val sha256 = str(obj, "sha256")
            if (!RuntimeCatalog.isKnown(name)) continue
            if (version.isBlank() || sha256.isBlank()) continue
            if (out.any { it.name == name }) continue
            val at = obj.get("installedAt")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asLong ?: 0L
            out.add(
                InstalledRuntime(
                    name = name,
                    version = version,
                    sourceUrl = str(obj, "sourceUrl"),
                    sha256 = sha256,
                    installedAt = at,
                    installedBy = str(obj, "installedBy")
                )
            )
        }
        return out
    }

    private fun str(obj: JsonObject, key: String): String {
        val el = obj.get(key) ?: return ""
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isString) el.asString else ""
    }

    /**
     * Parse SYMLINKS.txt in the bootstrap's and the add-ons'
     * shared format: one link per line, "target←linkpath" (the
     * arrow is U+2190), the target exactly as the link should
     * read, the path relative to the tree being unpacked. A zip
     * cannot store a symlink, so a runtime payload whose tree
     * needs links (a versioned binary under several names, the
     * usual shape) carries them in this file. Blank and
     * malformed lines are ignored. The parser is duplicated
     * here from NativeLinux.parseSymlinks on purpose, the same
     * reason the add-on console tool carries its own copy of
     * its format: this package stays free of Android types so
     * the whole provisioning engine is unit-testable on the
     * JVM, and the format is small and frozen.
     */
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
