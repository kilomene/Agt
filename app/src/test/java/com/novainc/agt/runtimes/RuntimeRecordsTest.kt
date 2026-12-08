package com.novainc.agt.runtimes

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Runtime provisioning (deploy platform, item 13): the pure
 * rules: the catalog vocabulary (RuntimeDetector's names, no
 * others), the per-runtime version probes, the version string
 * a probe's output yields, the registry's round trip, and the
 * tolerance a damaged registry is read with.
 */
class RuntimeRecordsTest {

    private fun record(
        name: String = "node",
        version: String = "v20.11.0",
        sha256: String = "a".repeat(64)
    ) = InstalledRuntime(
        name = name,
        version = version,
        sourceUrl = "https://example.test/$name.zip",
        sha256 = sha256,
        installedAt = 1_700_000_000_000L,
        installedBy = "phoenix"
    )

    @Test
    fun catalogVocabularyIsRuntimeDetectors() {
        assertEquals(
            listOf(
                "node", "bun", "deno", "python", "go", "php",
                "ruby", "rust", "java"
            ),
            RuntimeCatalog.NAMES
        )
        for (name in RuntimeCatalog.NAMES) {
            assertTrue(name, RuntimeCatalog.isKnown(name))
            assertTrue(name, RuntimeCatalog.probeFor(name) != null)
        }
        assertFalse(RuntimeCatalog.isKnown("cobol"))
        assertFalse(RuntimeCatalog.isKnown(""))
        assertFalse(RuntimeCatalog.isKnown("node/../../evil"))
        assertNull(RuntimeCatalog.probeFor("cobol"))
    }

    @Test
    fun probeCommandsMatchEachRuntimesConvention() {
        assertEquals("node", RuntimeCatalog.probeFor("node")!!.binary)
        assertEquals("node --version", RuntimeCatalog.probeFor("node")!!.command())
        // The runtime name is python; the binary is python3.
        assertEquals("python3", RuntimeCatalog.probeFor("python")!!.binary)
        assertEquals("python3 --version", RuntimeCatalog.probeFor("python")!!.command())
        // Go's version call has no dashes.
        assertEquals("go version", RuntimeCatalog.probeFor("go")!!.command())
        // Rust answers through its compiler binary.
        assertEquals("rustc", RuntimeCatalog.probeFor("rust")!!.binary)
        assertEquals("java --version", RuntimeCatalog.probeFor("java")!!.command())
    }

    @Test
    fun parseVersionTakesTheFirstNonBlankLine() {
        assertEquals("v20.11.0", RuntimeCatalog.parseVersion("v20.11.0\n"))
        assertEquals(
            "PHP 8.3.0 (cli)",
            RuntimeCatalog.parseVersion("\n\nPHP 8.3.0 (cli)\nCopyright line\n")
        )
        assertEquals(
            "go version go1.22.0 linux/arm64",
            RuntimeCatalog.parseVersion("go version go1.22.0 linux/arm64\n")
        )
        assertEquals("", RuntimeCatalog.parseVersion(""))
        assertEquals("", RuntimeCatalog.parseVersion("  \n \n"))
    }

    @Test
    fun registryRoundTrips() {
        val records = listOf(
            record(),
            record(name = "go", version = "go version go1.22.0 linux/arm64")
        )
        val parsed = RuntimeRecords.parseRegistry(
            RuntimeRecords.registryToJson(records)
        )
        assertEquals(records, parsed)
    }

    @Test
    fun damagedRegistryReadsAsEmpty() {
        assertEquals(emptyList<InstalledRuntime>(), RuntimeRecords.parseRegistry(""))
        assertEquals(
            emptyList<InstalledRuntime>(),
            RuntimeRecords.parseRegistry("not json at all")
        )
        assertEquals(
            emptyList<InstalledRuntime>(),
            RuntimeRecords.parseRegistry("{}")
        )
        assertEquals(
            emptyList<InstalledRuntime>(),
            RuntimeRecords.parseRegistry("""{"runtimes": 42}""")
        )
    }

    @Test
    fun registrySkipsRecordsThatWouldNotValidate() {
        val good = JsonObject().apply {
            addProperty("name", "node")
            addProperty("version", "v20.11.0")
            addProperty("sourceUrl", "https://example.test/node.zip")
            addProperty("sha256", "a".repeat(64))
            addProperty("installedAt", 5L)
            addProperty("installedBy", "phoenix")
        }
        val unknownName = JsonObject().apply {
            addProperty("name", "cobol")
            addProperty("version", "1.0")
            addProperty("sha256", "b".repeat(64))
        }
        val blankVersion = JsonObject().apply {
            addProperty("name", "go")
            addProperty("version", "")
            addProperty("sha256", "c".repeat(64))
        }
        val arr = JsonArray()
        arr.add(unknownName)
        arr.add(good)
        arr.add(blankVersion)
        arr.add(good) // a duplicate name keeps only the first
        val root = JsonObject()
        root.add("runtimes", arr)
        val parsed = RuntimeRecords.parseRegistry(Gson().toJson(root))
        assertEquals(1, parsed.size)
        assertEquals("node", parsed[0].name)
        assertEquals(5L, parsed[0].installedAt)
    }

    @Test
    fun symlinksParseInTheSharedFormat() {
        val parsed = RuntimeRecords.parseSymlinks(
            "node←bin/nodejs\n\nnot a link line\n←no-target\nno-path←\n"
        )
        assertEquals(listOf("node" to "bin/nodejs"), parsed)
    }
}
