package com.novainc.agt.installs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The add-on candidate writer (deploy platform, item 21's
 * missing door): the addon_candidates_set job's validation
 * and the registry file it writes. A candidate list is all
 * or nothing: every entry needs a non blank id, version
 * and https url and a sha256 of exactly 64 hex characters,
 * an id may appear only once, and one bad entry refuses
 * the whole write and changes nothing on disk. An empty
 * list is valid and clears the registry. What the writer
 * stores is exactly what the signed job sent, and a file
 * the writer produces parses through the real candidate
 * parser into the same candidates.
 */
class AddonCandidatesTest {

    private val shaA = "a".repeat(64)
    private val shaB = "0123456789abcdef".repeat(4)

    private fun entry(
        id: String = "playwright",
        version: String = "0.1.13",
        url: String = "https://example.com/playwright.zip",
        sha256: String = shaA
    ) = AddonCandidateEntry(id, version, url, sha256)

    private fun store(): Pair<AddonCandidatesStore, File> {
        val dir = Files.createTempDirectory("addon-candidates").toFile()
        val file = File(dir, "candidates.json")
        return AddonCandidatesStore(file) to file
    }

    // ---- validation -------------------------------------------

    @Test
    fun aValidListPasses() {
        assertNull(AddonCandidates.validate(listOf(entry())))
        assertNull(
            AddonCandidates.validate(
                listOf(
                    entry(),
                    entry(
                        id = "xfce", version = "0.1.19",
                        url = "https://example.com/xfce.zip",
                        sha256 = shaB
                    )
                )
            )
        )
    }

    @Test
    fun anEmptyListIsValidAndClears() {
        assertNull(AddonCandidates.validate(emptyList()))
    }

    @Test
    fun aBlankIdIsRefused() {
        val problem = AddonCandidates.validate(listOf(entry(id = "  ")))
        assertEquals("candidate 1: id is blank", problem)
    }

    @Test
    fun aBlankVersionIsRefused() {
        val problem = AddonCandidates.validate(listOf(entry(version = "")))
        assertEquals("candidate playwright: version is blank", problem)
    }

    @Test
    fun aBlankUrlIsRefused() {
        val problem = AddonCandidates.validate(listOf(entry(url = "")))
        assertEquals("candidate playwright: url is blank", problem)
    }

    @Test
    fun aNonHttpsUrlIsRefused() {
        val problem = AddonCandidates.validate(
            listOf(entry(url = "http://example.com/playwright.zip"))
        )
        assertEquals("candidate playwright: url is not an https url", problem)
    }

    @Test
    fun anUnparseableUrlIsRefused() {
        val problem = AddonCandidates.validate(
            listOf(entry(url = "not a url"))
        )
        assertEquals("candidate playwright: url is not an https url", problem)
    }

    @Test
    fun anHttpsUrlWithoutAHostIsRefused() {
        val problem = AddonCandidates.validate(
            listOf(entry(url = "https:///playwright.zip"))
        )
        assertEquals("candidate playwright: url is not an https url", problem)
    }

    @Test
    fun aShortSha256IsRefused() {
        val problem = AddonCandidates.validate(
            listOf(entry(sha256 = "a".repeat(63)))
        )
        assertEquals(
            "candidate playwright: sha256 must be exactly 64 hex characters",
            problem
        )
    }

    @Test
    fun aLongSha256IsRefused() {
        val problem = AddonCandidates.validate(
            listOf(entry(sha256 = "a".repeat(65)))
        )
        assertEquals(
            "candidate playwright: sha256 must be exactly 64 hex characters",
            problem
        )
    }

    @Test
    fun aNonHexSha256IsRefused() {
        val problem = AddonCandidates.validate(
            listOf(entry(sha256 = "g".repeat(64)))
        )
        assertEquals(
            "candidate playwright: sha256 must be exactly 64 hex characters",
            problem
        )
    }

    @Test
    fun anUppercaseHexSha256Passes() {
        assertNull(
            AddonCandidates.validate(
                listOf(entry(sha256 = "ABCDEF0123456789".repeat(4)))
            )
        )
    }

    @Test
    fun aDuplicateIdIsRefused() {
        val problem = AddonCandidates.validate(
            listOf(entry(), entry(version = "0.1.14"))
        )
        assertEquals("duplicate candidate id playwright", problem)
    }

    @Test
    fun oneBadEntryRefusesTheWholeList() {
        val problem = AddonCandidates.validate(
            listOf(
                entry(),
                entry(id = "xfce", url = "http://example.com/xfce.zip")
            )
        )
        assertEquals("candidate xfce: url is not an https url", problem)
    }

    // ---- the file ----------------------------------------------

    @Test
    fun aWrittenFileParsesThroughTheRealParser() {
        val (store, file) = store()
        val entries = listOf(
            entry(),
            entry(
                id = "xfce", version = "0.1.19",
                url = "https://example.com/xfce.zip", sha256 = shaB
            )
        )
        store.replace(entries)
        val parsed = AddonCandidates.parse(file.readText())
        assertEquals(
            mapOf(
                "playwright" to AddonCandidate("0.1.13",
                    "https://example.com/playwright.zip", shaA),
                "xfce" to AddonCandidate("0.1.19",
                    "https://example.com/xfce.zip", shaB)
            ),
            parsed
        )
        assertEquals(entries, store.read())
    }

    @Test
    fun aSecondWriteFullyReplacesTheFirst() {
        val (store, file) = store()
        store.replace(listOf(entry(), entry(id = "xfce")))
        store.replace(listOf(entry(id = "browser", version = "2.0")))
        assertEquals(
            listOf(entry(id = "browser", version = "2.0")),
            store.read()
        )
        val parsed = AddonCandidates.parse(file.readText())
        assertEquals(setOf("browser"), parsed.keys)
    }

    @Test
    fun anEmptyWriteClearsTheRegistry() {
        val (store, file) = store()
        store.replace(listOf(entry()))
        store.replace(emptyList())
        assertEquals(emptyList<AddonCandidateEntry>(), store.read())
        assertTrue(AddonCandidates.parse(file.readText()).isEmpty())
    }

    @Test
    fun aDamagedExistingFileReadsAsNoCandidates() {
        val (store, file) = store()
        file.writeText("{not json at all")
        assertEquals(emptyList<AddonCandidateEntry>(), store.read())
    }

    @Test
    fun aWriteReplacesADamagedFileCleanly() {
        val (store, file) = store()
        file.writeText("garbage{{{")
        store.replace(listOf(entry()))
        assertEquals(listOf(entry()), store.read())
        assertEquals(
            mapOf(
                "playwright" to AddonCandidate("0.1.13",
                    "https://example.com/playwright.zip", shaA)
            ),
            AddonCandidates.parse(file.readText())
        )
    }

    @Test
    fun aMissingFileReadsAsNoCandidates() {
        val (store, _) = store()
        assertEquals(emptyList<AddonCandidateEntry>(), store.read())
    }

    @Test
    fun theListResultCarriesTheStoredCandidates() {
        val entries = listOf(entry())
        val result = AddonCandidates.resultJson(entries)
        assertEquals(1, result.get("count").asInt)
        val arr = result.getAsJsonArray("addons")
        assertEquals(1, arr.size())
        val obj = arr[0].asJsonObject
        assertEquals("playwright", obj.get("id").asString)
        assertEquals("0.1.13", obj.get("version").asString)
        assertEquals(
            "https://example.com/playwright.zip", obj.get("url").asString
        )
        assertEquals(shaA, obj.get("sha256").asString)
    }
}
